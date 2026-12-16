package cn.spw.kugou.lite.host

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 【防误修】宿主暂停着的时候切到另一首、却一直没出声：缓冲条**应该**显示等待
 * （锁定现有行为，2026-12-13 第四轮复查）。
 *
 * ## 为什么专门锁这一条
 *
 * 第四轮审计曾把它当成缺陷 —— 「宿主暂停时按下一首，新歌没在播是用户的意思，
 * 不该报卡住」，还写了一版按「上一首最后一次采样是暂停」来豁免的实现。复查调用链后撤回：
 *
 * - 切歌监听处理每一次切歌都以 `bindHost(startPlayback = true)` 收尾（快路径与慢路径
 *   都是默认值），也就是插件**总会补起播**（见 `PlaybackBridge.ensurePlaying`：
 *   play + 延时补 play），宿主原本暂停也不例外。所以「暂停着切过去的新歌一直没出声」
 *   只可能是真卡住，正是缓冲条要报的那一种；
 * - 真正「停着等用户点播放」的只有接管恢复的队列（当前曲保持原样 / 补地址后不起播），
 *   那一条已经由 [BufferIndicator.restoredIdle] 豁免，BufferIndicatorRestoredTest 锁着。
 *
 * 按「上一首是暂停的」去豁免，会把暂停之后切歌的真卡住全部藏起来。
 */
class BufferIndicatorPausedSwitchGuardTest {

    private fun poll(trackId: String, isPlaying: Boolean?, positionMs: Long?) {
        // 距切歌的时间给足：默认 800ms 的宽限期之后才会判定「卡住」
        BufferIndicator.poll(trackId, sinceSwitchMs = 5_000, isPlaying = isPlaying, positionMs = positionMs)
    }

    /** 让「上一首」处于「播过、现在暂停」的状态。 */
    private fun previousPaused(trackId: String) {
        poll(trackId, isPlaying = true, positionMs = 1_000L)
        poll(trackId, isPlaying = true, positionMs = 2_000L)
        poll(trackId, isPlaying = false, positionMs = 2_000L)
        assertEquals(BufferShow.None, BufferIndicator.show.value, "前提：播过的歌暂停时不该显示缓冲条")
    }

    @AfterTest
    fun tearDown() {
        BufferIndicator.clear()
    }

    @Test
    fun `宿主暂停着时切到另一首却没出声：照常显示等待`() {
        previousPaused("kugou-A")
        poll("kugou-B", isPlaying = false, positionMs = 0L)
        assertEquals(
            BufferShow.Waiting,
            BufferIndicator.show.value,
            "插件每次切歌都会补起播，没出声就是真卡住 —— 不要按「上一首是暂停的」豁免",
        )
    }
}
