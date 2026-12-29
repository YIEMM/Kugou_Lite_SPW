package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * CSCC 上报「未确认」日志纪律测试（对齐 MD3 切歌结账且不重试规范）。
 *
 * 验证：只有真正触发了切歌结账 `end` 且返回失败的那一拍才记录未确认；
 * 刚起播、未发生结账的新曲目绝不误打「未确认」。
 */
class ListenUnconfirmedLogTest {

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashX = "8A1516CDE6354A097E7F5393BCC4F13C"
    private val hashY = "4787B1D00DAF2B4B60DBA61270D20D20"
    private val hashZ = "15701079EA2CBC2FD3FCD9B8A22D58D8"

    private var savedReporter: ListenReporter? = null
    private var savedUploader: PlayHistoryUploader? = null
    private var savedQueueState: (() -> Pair<List<*>?, Any>?)? = null

    @BeforeTest
    fun setUp() {
        WatcherTestSupport.stopIdle()
        savedReporter = TrackWatcher.listenReporterForTest
        savedUploader = TrackWatcher.playHistoryUploaderForTest
        savedQueueState = TrackWatcher.queueStateOverrideForTest
        val items = listOf(item("kugou-$hashX"), item("kugou-$hashY"), item("kugou-$hashZ"))
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, 0)) }
        TrackWatcher.playHistoryUploaderForTest = PlayHistoryUploader(uploadFn = { _, _, _ -> true })
        TrackWatcher.reportDispatch = { it.run() }
    }

    @AfterTest
    fun tearDown() {
        WatcherTestSupport.stopIdle()
        TrackWatcher.listenReporterForTest = savedReporter
        TrackWatcher.playHistoryUploaderForTest = savedUploader
        TrackWatcher.queueStateOverrideForTest = savedQueueState
        TrackWatcher.useDefaultReportDispatchForTest()
    }

    private fun item(id: String) = FakeItem(
        "PiscesMediaItem(id='$id', title='歌', artist='歌手', album='', albumArtist='', path='')",
    )

    private fun switchTo(id: String) {
        val items = listOf(item(id))
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, 0)) }
    }

    private fun song(hash: String, ids: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
        albumAudioId = ids, mixSongId = ids,
    )

    @Test
    fun `这一拍没发上报的曲目，不打「未确认」`() {
        val attempts = AtomicInteger()
        TrackWatcher.listenReporterForTest = ListenReporter(
            thresholdSec = 1,
            reportFn = { _, _ -> attempts.incrementAndGet() > 1 }, // 第一次失败
            startFn = { true },
            userIdProvider = { "u1" },
        )
        switchTo("kugou-$hashX")
        TrackWatcher.updateQueue(
            listOf(song(hashX, "1001"), song(hashY, "1002"), song(hashZ, "")),
            startIndex = 0,
        )
        val before = TrackWatcher.unconfirmedLogCountForTest()

        // X：播满 1.4s（播放中途不发 end）
        TrackWatcher.feedListenReporter(1_000L)
        TrackWatcher.feedListenReporter(1_700L)
        TrackWatcher.feedListenReporter(2_400L)
        assertEquals(0, attempts.get(), "播放中途不发 end")

        // 切到 Y：结账 X（真的发了、失败）—— 记 1 次未确认
        switchTo("kugou-$hashY")
        TrackWatcher.feedListenReporter(500L)
        assertEquals(1, attempts.get(), "切歌应触发 X 的结账 end")
        assertEquals(before + 1, TrackWatcher.unconfirmedLogCountForTest(), "真发过且失败的那一次要记")

        // Y 继续播放（未切歌，不发 end，不重试 X）
        TrackWatcher.feedListenReporter(1_200L)
        assertEquals(1, attempts.get(), "Y 这一拍不该发上报，也不得重试 X")
        assertEquals(
            before + 1,
            TrackWatcher.unconfirmedLogCountForTest(),
            "Y 这一拍没发过上报，不得再打未确认日志",
        )
    }
}
