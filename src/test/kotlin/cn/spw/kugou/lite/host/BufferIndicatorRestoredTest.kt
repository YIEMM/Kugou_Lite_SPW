package cn.spw.kugou.lite.host

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 接管恢复的队列之后，缓冲条不能把「停着等用户点播放」当成「卡住」（TDD，2026-12-12）。
 *
 * ## 缺陷本体
 *
 * 缓冲条的判定是「切歌后过了一会儿还没开播，就是卡住」。这对切歌成立：用户要听，
 * 却没声音。但监听改为插件一启动就跑之后，恢复出来的队列还没播过 —— 用户只是
 * 还没点播放。不区分的话，每次启动 SPW 播放栏都会挂一条「等待」。
 */
class BufferIndicatorRestoredTest {

    private fun poll(trackId: String, isPlaying: Boolean, positionMs: Long) {
        // 距切歌的时间给足：默认 800ms 的宽限期之后才会判定「卡住」
        BufferIndicator.poll(trackId, sinceSwitchMs = 5_000, isPlaying = isPlaying, positionMs = positionMs)
    }

    @AfterTest
    fun tearDown() {
        BufferIndicator.clear()
    }

    @Test
    fun `没开播过的曲目默认会被当成卡住`() {
        poll("kugou-R1", isPlaying = false, positionMs = 0L)
        assertEquals(BufferShow.Waiting, BufferIndicator.show.value)
    }

    @Test
    fun `接管来的曲目停着等用户点播放，不算卡住`() {
        BufferIndicator.restoredIdle("kugou-R2")
        poll("kugou-R2", isPlaying = false, positionMs = 0L)
        poll("kugou-R2", isPlaying = false, positionMs = 0L)
        assertEquals(BufferShow.None, BufferIndicator.show.value)
    }

    @Test
    fun `接管来的曲目查不到播放状态时也不算卡住`() {
        BufferIndicator.restoredIdle("kugou-R3")
        BufferIndicator.poll("kugou-R3", sinceSwitchMs = 5_000, isPlaying = null, positionMs = null)
        assertEquals(BufferShow.None, BufferIndicator.show.value)
    }

    @Test
    fun `开播之后撤掉标记，再卡住就是真的卡住`() {
        BufferIndicator.restoredIdle("kugou-R4")
        poll("kugou-R4", isPlaying = true, positionMs = 0L)
        assertEquals(BufferShow.None, BufferIndicator.show.value)

        poll("kugou-R4", isPlaying = true, positionMs = 1_000L)
        poll("kugou-R4", isPlaying = true, positionMs = 1_000L)
        poll("kugou-R4", isPlaying = true, positionMs = 1_000L) // 说在播，位置却连续两轮不走
        assertEquals(BufferShow.Waiting, BufferIndicator.show.value)
    }

    @Test
    fun `换歌之后标记失效`() {
        BufferIndicator.restoredIdle("kugou-R5")
        poll("kugou-R6", isPlaying = false, positionMs = 0L)
        assertEquals(BufferShow.Waiting, BufferIndicator.show.value)
    }

    @Test
    fun `清除之后标记一并清掉`() {
        BufferIndicator.restoredIdle("kugou-R7")
        BufferIndicator.clear()
        poll("kugou-R7", isPlaying = false, positionMs = 0L)
        assertEquals(BufferShow.Waiting, BufferIndicator.show.value)
    }
}
