package cn.spw.kugou.lite.host

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * 2026-12-17 真机回归：用户点歌后底部播放栏的缓存/缓冲进度条不出现。
 *
 * 现场日志（14:20:18 点「夏天的风」、14:20:25 点「妄想感傷代償連盟」）：
 * `[buffer] 收到下载进度 0%「kugou-…」（已开始 -1ms，当前显示=None → 宽限期内，先不推）`。
 * 根因：点歌流程在旧曲监听线程仍在轮询时就 `begin(新曲)`；旧曲的 `poll(旧曲)` 看到 pendingTrackId
 * 不等于自己便 `end(新曲)`，清掉了宽限期的起点；随后下载回调算出 -1ms 恒被宽限期压制。
 * 旧曲是非酷狗本地文件时，旧的 `BufferIndicator.clear()` 也会一并清掉新点歌的进度。
 */
class BufferIndicatorPickRaceTest {

    @BeforeTest fun setUp() = BufferIndicator.clear()
    @AfterTest fun tearDown() = BufferIndicator.clear()

    @Test
    fun `点歌后旧曲轮询不得结束新曲的宽限期 下载进度必须显示`() {
        val picked = "kugou-PICK-NEW"
        val old = "kugou-OLD-CURRENT"
        BufferIndicator.beginPicked(picked)
        // 旧曲监听线程仍然在跑：它每 700ms 用旧曲 id 轮询一次。
        BufferIndicator.poll(old, sinceSwitchMs = 5_000, isPlaying = true, positionMs = 30_000)
        // 点歌到真正出现下载回调通常超过宽限期（800ms）。
        Thread.sleep(900)
        BufferIndicator.download(picked, 0.58f)
        val shown = BufferIndicator.show.value
        assertIs<BufferShow.Downloading>(shown, "新点歌的下载进度不能被旧曲轮询清掉 pending 后永久压制，实际=$shown")
        assertEquals(0.58f, shown.fraction, "应显示新曲当前下载百分比")
    }

    @Test
    fun `旧曲监听读到本地文件时不得清掉新点歌已经显示的下载进度`() {
        val picked = "kugou-PICK-LOCAL"
        BufferIndicator.beginPicked(picked)
        Thread.sleep(900)
        BufferIndicator.download(picked, 0.3f)
        assertIs<BufferShow.Downloading>(BufferIndicator.show.value)

        // 旧曲是非 kugou 本地曲目：旧监听轮询走非酷狗早退分支。
        BufferIndicator.onNonKugouCurrent()
        val shown = BufferIndicator.show.value
        assertIs<BufferShow.Downloading>(shown, "正在点的新歌下载进度不能被旧曲的「非酷狗当前曲」清理掉，实际=$shown")
        assertEquals(0.3f, shown.fraction)
    }

    @Test
    fun `普通曲目自己的 pending 仍会被其他曲目的轮询结束 保持旧契约`() {
        BufferIndicator.begin("kugou-NORMAL-A")
        // 宽限期内（100ms）且未播放：检测器真实结论仍是 None，避免 Waiting 让旧契约测试失真。
        BufferIndicator.poll("kugou-NORMAL-B", sinceSwitchMs = 100, isPlaying = false, positionMs = 0L)
        Thread.sleep(900)
        BufferIndicator.download("kugou-NORMAL-A", 0.5f)
        assertFalse(BufferIndicator.show.value is BufferShow.Downloading, "非点歌的旧曲 pending 仍要按原语义由别的曲目轮询结束")
    }
}
