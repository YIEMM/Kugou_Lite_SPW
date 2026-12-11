package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * 「当前这首歌是不是卡住了、缓冲条该显示什么」的判定。
 *
 * 用户要求（2026-12-05）：当前歌曲卡住时，在宿主底部播放栏的进度线上显示缓冲条。
 * 「卡住」包括两种：切歌之后一直不出声；播到一半停住。
 */
class BufferDetectorTest {

    private val grace = 800L
    private val d = BufferDetector(showAfterMs = grace, stallPolls = 2)

    private fun poll(sinceSwitch: Long, playing: Boolean?, pos: Long? = null, track: String = "kugou-A") =
        d.onPoll(trackId = track, sinceSwitchMs = sinceSwitch, isPlaying = playing, positionMs = pos)

    @Test
    fun `刚切歌还在宽限期内什么都不显示`() {
        assertEquals(BufferShow.None, poll(sinceSwitch = 100, playing = false))
        assertEquals(BufferShow.None, poll(sinceSwitch = grace - 1, playing = false))
    }

    @Test
    fun `切歌后过了宽限期还没开播显示等待`() {
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = grace, playing = false))
    }

    @Test
    fun `正在播放不显示`() {
        assertEquals(BufferShow.None, poll(sinceSwitch = 5_000, playing = true, pos = 3_000))
    }

    @Test
    fun `开播之后暂停是用户暂停，不显示`() {
        poll(sinceSwitch = 100, playing = true, pos = 1_000)
        poll(sinceSwitch = 50_000, playing = false, pos = 35_000)
        assertEquals(BufferShow.None, poll(sinceSwitch = 60_000, playing = false, pos = 35_000))
    }

    @Test
    fun `播到一半位置连续两轮不动显示等待`() {
        poll(sinceSwitch = 100, playing = true, pos = 10_000)
        assertEquals(BufferShow.None, poll(sinceSwitch = 800, playing = true, pos = 12_400), "位置在走")
        assertEquals(BufferShow.None, poll(sinceSwitch = 1_500, playing = true, pos = 12_400), "才停了一轮")
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = 2_200, playing = true, pos = 12_400), "连续两轮不动")
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = 2_900, playing = true, pos = 12_400), "一直不动一直显示")
    }

    @Test
    fun `位置重新走了就不再显示`() {
        poll(sinceSwitch = 100, playing = true, pos = 10_000)
        poll(sinceSwitch = 800, playing = true, pos = 12_400)
        poll(sinceSwitch = 1_500, playing = true, pos = 12_400)
        poll(sinceSwitch = 2_200, playing = true, pos = 12_400)
        assertEquals(BufferShow.None, poll(sinceSwitch = 2_900, playing = true, pos = 15_100))
    }

    @Test
    fun `播放状态查不到时只看位置`() {
        // 不知道在不在播：不能凭「不知道」就说卡住
        assertEquals(BufferShow.None, poll(sinceSwitch = 5_000, playing = null))
        // 但位置不动是实打实的
        poll(sinceSwitch = 100, playing = null, pos = 10_000)
        poll(sinceSwitch = 800, playing = null, pos = 12_400)
        poll(sinceSwitch = 1_500, playing = null, pos = 12_400)
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = 2_200, playing = null, pos = 12_400))
    }

    @Test
    fun `播放状态查不到且位置也读不到时什么都不显示`() {
        poll(sinceSwitch = 100, playing = null, pos = null)
        assertEquals(BufferShow.None, poll(sinceSwitch = 5_000, playing = null, pos = null))
    }

    @Test
    fun `切歌后说在播但位置一直不动也算卡住`() {
        // 真机有过「播放栏显示在播、进度条不走」的卡住
        poll(sinceSwitch = 100, playing = true, pos = 0)
        poll(sinceSwitch = 800, playing = true, pos = 0)
        poll(sinceSwitch = 1_500, playing = true, pos = 0)
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = 2_200, playing = true, pos = 0))
    }

    @Test
    fun `下载中显示百分比，宽限期后才开始`() {
        d.onDownload("kugou-A", 0.25f)
        assertEquals(BufferShow.None, poll(sinceSwitch = 100, playing = false), "宽限期内不闪一下")
        assertIs<BufferShow.Downloading>(poll(sinceSwitch = 1_000, playing = false)).let {
            assertEquals(0.25f, it.fraction)
        }
        d.onDownload("kugou-A", 0.9f)
        assertIs<BufferShow.Downloading>(poll(sinceSwitch = 1_700, playing = false)).let {
            assertEquals(0.9f, it.fraction)
        }
    }

    @Test
    fun `下载中播放状态查不到也照常显示百分比`() {
        d.onDownload("kugou-A", 0.5f)
        assertIs<BufferShow.Downloading>(poll(sinceSwitch = 1_000, playing = null))
    }

    @Test
    fun `下载结束后不再显示百分比`() {
        d.onDownload("kugou-A", 0.5f)
        poll(sinceSwitch = 1_000, playing = null)
        d.onDownloadEnd("kugou-A")
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = 1_700, playing = false), "下载完了还没播 → 等待")
    }

    @Test
    fun `别的曲目的下载进度不显示到当前曲目上`() {
        d.onDownload("kugou-B", 0.5f)
        assertEquals(BufferShow.None, poll(sinceSwitch = 1_000, playing = null))
    }

    @Test
    fun `换了曲目之后从头算`() {
        poll(sinceSwitch = 100, playing = true, pos = 10_000)
        poll(sinceSwitch = 800, playing = true, pos = 12_400)
        poll(sinceSwitch = 1_500, playing = true, pos = 12_400)
        poll(sinceSwitch = 2_200, playing = true, pos = 12_400)
        // 切到 B：上一首「播过了」「位置不动」的记录都不该带过来
        assertEquals(BufferShow.None, poll(sinceSwitch = 100, playing = false, track = "kugou-B"))
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = grace, playing = false, track = "kugou-B"))
    }

    @Test
    fun `已经显示着时切到宽限期内的新曲目会清掉`() {
        poll(sinceSwitch = 5_000, playing = false)
        assertEquals(BufferShow.Waiting, poll(sinceSwitch = 5_700, playing = false))
        assertEquals(BufferShow.None, poll(sinceSwitch = 0, playing = false, track = "kugou-B"))
    }

    @Test
    fun `进度夹在 0 到 1 之间`() {
        d.onDownload("kugou-A", 1.4f)
        assertIs<BufferShow.Downloading>(poll(sinceSwitch = 1_000, playing = null)).let {
            assertEquals(1f, it.fraction)
        }
        d.onDownload("kugou-A", -0.2f)
        assertIs<BufferShow.Downloading>(poll(sinceSwitch = 1_700, playing = null)).let {
            assertEquals(0f, it.fraction)
        }
    }
}
