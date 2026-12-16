package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.StreamInfo
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * 后台补齐队列地址时「这一首补失败了怎么办」的回归测试（2026-12-12，交接文档三轮 N5）。
 *
 * ## 缺陷本体
 *
 * 补齐线程以前是「取不到地址就剔除」。可线上 4 次真实剔除里有 3 次的文案是
 * 「取流疑似被频控（稍后自动重试）」—— 自己都说了稍后能重试，却把歌从队列里删了，
 * 用户看到的是歌单莫名少歌。
 *
 * ## 规则
 *
 * 与切歌补流的重试判定对齐（[StreamRetryPolicy.classify]）：只有重试也必然失败的
 * 确定性失败（无版权 / 会员 / 缺取流标识）才当场剔除；其余一律留着占位，
 * 切到它时由切歌监听按补流重试处理。
 */
class QueueFillEntryTest {

    private val stream = StreamInfo("https://cdn.example/a.flac", emptyList(), 900_000, 0, "flac", 180)

    private fun fill(
        streamUrl: () -> StreamInfo? = { stream },
        lastError: () -> String? = { null },
        lyric: () -> String? = { null },
        ensureLocal: (StreamInfo, String?) -> File? = { _, _ -> File("""D:\cache\a.flac""") },
    ) = QueueFillEntry.fill(streamUrl, lastError, lyric, ensureLocal)

    @Test
    fun `取流被频控是临时失败，留着占位不剔除`() {
        val r = fill(streamUrl = { null }, lastError = { "取流疑似被频控（稍后自动重试）" })
        assertIs<QueueFillEntry.Result.Kept>(r)
    }

    @Test
    fun `边车没起来是临时失败，留着占位`() {
        val r = fill(streamUrl = { null }, lastError = { "在线服务未启动" })
        assertIs<QueueFillEntry.Result.Kept>(r)
    }

    @Test
    fun `没有留下失败文案时不动队列`() {
        val r = fill(streamUrl = { null }, lastError = { null })
        assertIs<QueueFillEntry.Result.Kept>(r)
    }

    @Test
    fun `取流过程抛异常不剔除`() {
        val r = fill(streamUrl = { throw IllegalStateException("boom") })
        assertIs<QueueFillEntry.Result.Kept>(r)
    }

    @Test
    fun `落盘过程抛异常不剔除`() {
        val r = fill(ensureLocal = { _, _ -> throw java.io.IOException("disk full") })
        assertIs<QueueFillEntry.Result.Kept>(r)
    }

    @Test
    fun `会员曲目是确定性失败，剔除`() {
        val r = fill(streamUrl = { null }, lastError = { "该曲目需要酷狗会员" })
        assertIs<QueueFillEntry.Result.Dead>(r)
        assertEquals("该曲目需要酷狗会员", r.reason)
    }

    @Test
    fun `版权限制是确定性失败，剔除`() {
        val r = fill(streamUrl = { null }, lastError = { "该曲目受版权限制（可尝试收藏后再播放）" })
        assertIs<QueueFillEntry.Result.Dead>(r)
    }

    @Test
    fun `缺取流标识是确定性失败，剔除`() {
        val r = fill(streamUrl = { null }, lastError = { "缺少取流标识" })
        assertIs<QueueFillEntry.Result.Dead>(r)
    }

    @Test
    fun `补齐成功时返回本地文件路径，歌词原样交给落盘`() {
        var gotLyric: String? = "untouched"
        val r = fill(lyric = { "[00:01.00]词" }, ensureLocal = { _, lrc -> gotLyric = lrc; File("""D:\cache\a.flac""") })
        assertEquals(QueueFillEntry.Result.Filled("""D:\cache\a.flac"""), r)
        assertEquals("[00:01.00]词", gotLyric)
    }

    @Test
    fun `落盘没成功时退回直链`() {
        val r = fill(ensureLocal = { _, _ -> null })
        assertEquals(QueueFillEntry.Result.Filled("https://cdn.example/a.flac"), r)
    }

    @Test
    fun `取词失败不影响补齐，按没有歌词处理`() {
        var gotLyric: String? = "untouched"
        val r = fill(lyric = { throw IllegalStateException("lyric down") }, ensureLocal = { _, lrc -> gotLyric = lrc; null })
        assertIs<QueueFillEntry.Result.Filled>(r)
        assertNull(gotLyric)
    }

    @Test
    fun `没取到地址时不去取词也不落盘`() {
        var touched = false
        val r = fill(
            streamUrl = { null },
            lastError = { "取流疑似被频控（稍后自动重试）" },
            lyric = { touched = true; null },
            ensureLocal = { _, _ -> touched = true; null },
        )
        assertIs<QueueFillEntry.Result.Kept>(r)
        assertEquals(false, touched)
    }
}
