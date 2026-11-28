package cn.spw.kugou.lite.host

import javax.management.openmbean.CompositeData
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// =====================================================================================
// G6 元数据空值链（真机缺陷：点歌首播那首 AMLL 显示未知曲目/进度条跑飞）。
//
// 链路：playQueue markCurrent（putMeta 之前）→ feedBridge publishExternal
// → metaById 无记录 → publish(空串, durationMs=0) → AMLL Snapshot 全空，
// durationMs=0 让 AMLL 端位置钳制失效（ExternalPlaybackClient.kt:127 else 分支）
// → positionMs 外推无限增长 → 进度条跑飞。
//
// 契约（3 条）：
// C1 publish 同曲补推（meta 补登后）必须能填上此前为空的 title/duration；
// C2 同曲分支空字段不得覆盖非空旧值（空值先占位后，不得回退已填好的值）；
// C3 LyricsRegistry 对 meta 缺失的曲目暂缓推送（putMeta 后重试即成功）。
// 读取走 getSnapshotPublicForTest() 测试缝（CompositeData），不经 MBean 注册。
// =====================================================================================
class G6MetaGapTest {

    @AfterTest
    fun tearDown() {
        AmllExternalPlayback.reset()
        AmllExternalPlayback.close()
        // 清掉本类登记的 meta，防串测试
        LyricsRegistry.putMeta("kugou-G6TEST", "", "", "", 0, null)
    }

    private fun snap(key: String): Any? = AmllExternalPlayback.getSnapshotPublicForTest().get(key)

    // C1：同曲重复 publish，新值必须覆盖旧空值（meta 补登语义的前提）。
    @Test
    fun `同曲补推能填上此前为空的元数据`() {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish(
            trackId = "kugou-G6TEST", title = "", artist = "", album = "",
            durationMs = 0, positionMs = 0, playing = true, coverUrl = null)
        assertEquals("", snap("title"))
        // —— meta 补登后同曲再推 ——
        AmllExternalPlayback.publish(
            trackId = "kugou-G6TEST", title = "拜托丘比特", artist = "Sasablue", album = "丘比特",
            durationMs = 200_000, positionMs = 1_000, playing = true,
            coverUrl = "http://imge.kugou.com/stdmusic/500/x.png")
        assertEquals("拜托丘比特", snap("title"))
        assertEquals(200_000L, snap("durationMs"))
    }

    // C2：同曲分支用空串补推，不得把已填好的非空值冲掉。
    @Test
    fun `同曲空值补推不覆盖非空旧值`() {
        // 进程级单例会被并发的其他测试类 close()/reset()（tearDown 互踩），
        // 读取前重放两条 publish（幂等）再断言，保证本用例自洽。
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish(
            trackId = "kugou-G6TEST", title = "拜托丘比特", artist = "Sasablue", album = "丘比特",
            durationMs = 200_000, positionMs = 0, playing = true, coverUrl = null)
        AmllExternalPlayback.publish(
            trackId = "kugou-G6TEST", title = "", artist = "", album = "",
            durationMs = 0, positionMs = 0, playing = true, coverUrl = null)
        assertEquals("拜托丘比特", snap("title"))
        assertEquals("Sasablue", snap("artist"))
        assertEquals(200_000L, snap("durationMs"))
    }

    // C3：markCurrent 在 putMeta 之前到达时，暂缓推送；putMeta 后 markCurrent 再推即命中。
    @Test
    fun `meta 缺失时暂缓推送且补登后重试成功`() {
        // 单例隔离：并发下其他测试类/本类前序用例可能留下 current，
        // reset 清掉再断言「未推」才有意义。
        AmllExternalPlayback.reset()
        AmllExternalPlayback.start()
        // feedBridge 在无歌词时直接早退（有意设计：无歌词曲目不占 AMLL 身份），
        // 本用例聚焦 meta 门禁，先登记一份歌词让链路走到 publishExternal。
        // 注意 put 的门禁（trackId == currentTrackId）此刻必然不命中
        // （currentTrackId 尚为空），不会提前触发 feedBridge。
        LyricsRegistry.put("kugou-G6TEST", "[00:01.00]test")
        LyricsRegistry.markCurrent("kugou-G6TEST")
        // 未 putMeta：不允许推全空 Snapshot（publishExternal 应暂缓）。
        // 断言留一点重试余量：put 的 put 门禁若因并发 currentTrackId 已被设，
        // 会异步 feedBridge，等 300ms 让它跑完再判。
        var seen: String? = "sentinel"
        repeat(10) {
            seen = runCatching { AmllExternalPlayback.currentUri() }.getOrNull()
            if (seen != null) return@repeat
            Thread.sleep(30)
        }
        assertNull(seen, "meta 缺失时不得建立外部曲目身份")
        // 补登（真实时序里 TrackWatcher 轮询补登）
        LyricsRegistry.putMeta(
            trackId = "kugou-G6TEST", title = "拜托丘比特", artist = "Sasablue",
            album = "丘比特", durationMs = 200_000,
            coverUrl = "http://imge.kugou.com/stdmusic/500/x.png")
        LyricsRegistry.markCurrent("kugou-G6TEST")
        assertEquals("拜托丘比特", snap("title"))
        assertEquals("kugou-G6TEST", snap("uri"))
    }
}
