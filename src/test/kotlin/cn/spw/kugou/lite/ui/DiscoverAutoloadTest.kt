package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 刷歌推荐滚动持续加载（G17）纯逻辑测试。
 *
 * 需求原话：「刷歌推荐的歌单列表内加一个新功能，持续加载新歌曲可以吗」。
 *
 * 钉住四条规则：
 * 1. 追加按 hash（缺则 album_audio_id）去重，重复丢弃、新歌贴尾追加（不打断滚动位置）
 * 2. 同一时刻至多 1 个在途请求（controller 状态机，并发下恰有一个胜出）
 * 3. 整批重复/空批先推格重试（最多 3 轮），仍无新增才判干涸停止自动触发
 *    （2026-11-29：旧实现一次定生死 + 首屏消费不记账，导致 G17「滚到底没反应」）
 * 4. 滚动接近末尾判定：footer 顶部进入视口（含少量提前量）即触发
 */
class DiscoverAutoloadTest {

    private fun song(hash: String, albumAudioId: String = "", title: String = "t-$hash") = Song(
        fileName = "x - $title",
        title = title,
        singer = "x",
        hash = hash,
        durationSec = 200,
        imageUrl = null,
        fileSize = 0L,
        payType = 0,
        albumName = null,
        albumAudioId = albumAudioId,
    )

    // ------------------------------------------------------------ 去重键

    @Test
    fun `去重键优先用hash`() {
        assertEquals("h1", discoverSongKey(song("h1", "a1")))
    }

    @Test
    fun `hash为空时去重键退回albumAudioId`() {
        assertEquals("a1", discoverSongKey(song("", "a1")))
    }

    @Test
    fun `两个键都为空时没有去重键`() {
        assertNull(discoverSongKey(song("", "")))
    }

    @Test
    fun `空白hash视同为空并退回albumAudioId`() {
        assertEquals("a1", discoverSongKey(song("  ", "a1")))
    }

    // ------------------------------------------------------------ 追加去重

    @Test
    fun `追加丢弃已存在的hash并把新歌贴到尾部`() {
        val existing = listOf(song("h1"), song("h2"))
        val batch = listOf(song("h2"), song("h3"), song("h4"))
        val merged = discoverAppendBatch(existing, batch)
        assertEquals(listOf("h1", "h2", "h3", "h4"), merged.map { it.hash })
    }

    @Test
    fun `追加批次内部的重复也被丢弃`() {
        val existing = listOf(song("h1"))
        val batch = listOf(song("h9"), song("h9"), song("h8"))
        val merged = discoverAppendBatch(existing, batch)
        assertEquals(listOf("h1", "h9", "h8"), merged.map { it.hash })
    }

    @Test
    fun `hash为空的歌按albumAudioId去重`() {
        val existing = listOf(song("", "a1"))
        val batch = listOf(song("", "a1"), song("", "a2"))
        val merged = discoverAppendBatch(existing, batch)
        assertEquals(listOf("a1", "a2"), merged.map { it.albumAudioId })
    }

    @Test
    fun `没有键的歌不参与去重直接保留`() {
        val existing = listOf(song("", ""))
        val batch = listOf(song("", ""))
        val merged = discoverAppendBatch(existing, batch)
        assertEquals(2, merged.size)
    }

    @Test
    fun `整批重复时返回与原列表等价的内容`() {
        val existing = listOf(song("h1"), song("h2"))
        val merged = discoverAppendBatch(existing, listOf(song("h2"), song("h1")))
        assertEquals(existing.map { it.hash }, merged.map { it.hash })
    }

    @Test
    fun `追加不改写原列表`() {
        val existing = listOf(song("h1"))
        discoverAppendBatch(existing, listOf(song("h2")))
        assertEquals(listOf("h1"), existing.map { it.hash })
    }

    // ------------------------------------------------------------ 触发阈值

    @Test
    fun `最后可见项接近末尾时触发`() {
        assertTrue(discoverShouldAutoload(size = 10, lastVisibleIndex = 7))
        assertTrue(discoverShouldAutoload(size = 4, lastVisibleIndex = 1))
    }

    @Test
    fun `距末尾超过阈值不触发`() {
        assertFalse(discoverShouldAutoload(size = 10, lastVisibleIndex = 6))
    }

    @Test
    fun `空列表不触发`() {
        assertFalse(discoverShouldAutoload(size = 0, lastVisibleIndex = 0))
    }

    @Test
    fun `短列表首屏即算接近末尾`() {
        assertTrue(discoverShouldAutoload(size = 3, lastVisibleIndex = 2))
    }

    @Test
    fun `负下标防御性不触发`() {
        assertFalse(discoverShouldAutoload(size = 10, lastVisibleIndex = -1))
    }

    // ------------------------------------------------------------ footer 几何判定

    @Test
    fun `footer顶部进入视口即接近末尾`() {
        assertTrue(discoverFooterReached(footerY = 600f, rootHeightPx = 800))
        assertTrue(discoverFooterReached(footerY = 100f, rootHeightPx = 800))
    }

    @Test
    fun `footer还在视口下方不触发`() {
        assertFalse(discoverFooterReached(footerY = 900f, rootHeightPx = 800, slackPx = 0f))
    }

    @Test
    fun `提前量让末尾三行左右就能触发`() {
        // 800 + 200（slack）= 1000：footer.top < 1000 就触发
        assertTrue(discoverFooterReached(footerY = 950f, rootHeightPx = 800))
        assertFalse(discoverFooterReached(footerY = 1200f, rootHeightPx = 800))
    }

    @Test
    fun `视口高度非法时不触发`() {
        assertFalse(discoverFooterReached(footerY = 0f, rootHeightPx = 0))
    }

    // ------------------------------------------------------------ 游标推进
    //
    // 2026-11-29 G17 失效修复：旧口径 discoverNextPlayNum(current, batch) = current + batch.size
    // 按「上游批条数」推进，MD3 在 kugou_provider.dart:522-524 明确警告这是反模式——
    // 部分重复批会让游标跑得比实际消费快。新口径按「真正新增数」推进。

    @Test
    fun `游标按新增数推进而非上游批条数`() {
        val existing = listOf(song("h1"), song("h2"))
        val batch = listOf(song("h2"), song("h3"), song("h4")) // 上游 3 条，新增 2 条
        assertEquals(6, discoverNextPlayNum(4, existing, batch), "游标 = 已消费 + 新增数")
    }

    @Test
    fun `全部新增时游标推进数等于批条数`() {
        val existing = listOf(song("h1"))
        val batch = listOf(song("h2"), song("h3"))
        assertEquals(3, discoverNextPlayNum(1, existing, batch))
    }

    @Test
    fun `空批游标不推进`() {
        assertEquals(4, discoverNextPlayNum(4, listOf(song("h1")), emptyList()))
    }

    @Test
    fun `整批重复时游标不推进`() {
        val existing = listOf(song("h1"), song("h2"))
        assertEquals(4, discoverNextPlayNum(4, existing, listOf(song("h2"), song("h1"))))
    }

    // ------------------------------------------------------------ 干涸前的推格重试
    //
    // MD3 口径（kugou_provider.dart:617-624）：整批重复时另推一格（batch.size）重试，
    // 最多 3 轮才判干涸。旧实现一次定生死，配合首屏记账缺失直接把 G17 变成「滚到底没反应」。

    @Test
    fun `整批重复时推一格绕开重复窗口`() {
        assertEquals(7, discoverStaleAdvance(4, 3), "整批重复：游标 += batch.size")
    }

    @Test
    fun `空批干涸重试至少推一格`() {
        assertEquals(5, discoverStaleAdvance(4, 0), "空批：游标至少 += 1")
    }

    @Test
    fun `连续两轮无新增不干涸第三轮干涸`() {
        val c = DiscoverAutoloadController()
        assertFalse(c.noteStale(), "第 1 轮无新增：不干涸")
        assertFalse(c.noteStale(), "第 2 轮无新增：不干涸")
        assertTrue(c.noteStale(), "第 3 轮无新增：干涸")
    }

    @Test
    fun `成功追加后无新增轮次清零`() {
        val c = DiscoverAutoloadController()
        c.noteStale()
        c.noteStale()
        c.noteFresh()
        assertFalse(c.noteStale(), "成功后重新计数")
        assertFalse(c.noteStale())
        assertTrue(c.noteStale())
    }

    @Test
    fun `reset清空无新增轮次`() {
        val c = DiscoverAutoloadController()
        c.noteStale()
        c.noteStale()
        c.reset()
        assertFalse(c.noteStale(), "reset 后重新计数")
    }

    // ------------------------------------------------------------ 在途节流

    @Test
    fun `首次tryBegin成功且结束后可再次发起`() {
        val c = DiscoverAutoloadController()
        assertTrue(c.tryBegin())
        assertEquals(true, c.inFlight.get())
        c.end()
        assertEquals(false, c.inFlight.get())
        assertTrue(c.tryBegin())
        c.end()
    }

    @Test
    fun `在途期间再次tryBegin被拒绝`() {
        val c = DiscoverAutoloadController()
        assertTrue(c.tryBegin())
        assertFalse(c.tryBegin())
        c.end()
    }

    @Test
    fun `并发tryBegin恰有一个胜出`() {
        val c = DiscoverAutoloadController()
        val gate = CountDownLatch(1)
        val winners = AtomicInteger(0)
        val threads = (1..16).map {
            Thread {
                gate.await()
                if (c.tryBegin()) winners.incrementAndGet()
            }.apply { start() }
        }
        gate.countDown()
        threads.forEach { it.join(5_000) }
        assertEquals(1, winners.get())
    }

    @Test
    fun `整批重复标记干涸后不再放行`() {
        val c = DiscoverAutoloadController()
        c.markExhausted()
        assertFalse(c.canTrigger())
        // 干涸不占用在途槽：槽位仍可独立申请，reset 后恢复自动触发
        assertTrue(c.tryBegin())
        c.end()
        c.reset()
        assertTrue(c.canTrigger())
    }

    // ------------------------------------------------------------ 会话字段（DiscoverSession）

    @Test
    fun `会话autoload字段可读写并可清理`() {
        DiscoverSession.autoloadLoading = true
        DiscoverSession.autoloadError = "超时"
        assertEquals(true, DiscoverSession.autoloadLoading)
        assertEquals("超时", DiscoverSession.autoloadError)
        DiscoverSession.autoloadLoading = false
        DiscoverSession.autoloadError = null
        assertNull(DiscoverSession.autoloadError)
        DiscoverSession.autoload.reset()
    }
}
