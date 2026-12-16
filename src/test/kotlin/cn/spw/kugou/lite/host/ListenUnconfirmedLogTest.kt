package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 「播放历史上报未确认成功」这条日志说的是不是实话（TDD，2026-12-13）。
 *
 * 交接文档（HANDOFF-B1-paging 775–779 行）记着：时长还没攒够、这一拍根本没发上报的曲目，
 * 也会打一条「未确认成功（保留累计值…重试）」。这里把那条时序摆出来：一首真失败过，
 * 另一首被永久跳过把日志门复位，第三首才刚开始播。
 */
class ListenUnconfirmedLogTest {

    /** 模拟宿主的队列状态（与 TrackWatcherTakeoverTest 同款）。 */
    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashX = "8A1516CDE6354A097E7F5393BCC4F13C"
    private val hashY = "4787B1D00DAF2B4B60DBA61270D20D20"
    private val hashZ = "15701079EA2CBC2FD3FCD9B8A22D58D8"

    /** 宿主此刻停在的曲目（用例里切）。 */
    private var current = "kugou-$hashX"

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
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, items.indexOfFirst { _ -> true })) }
        TrackWatcher.playHistoryUploaderForTest = PlayHistoryUploader(uploadFn = { _, _, _ -> true })
        // 上报任务在调用线程上直跑：时序确定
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

    /** 「宿主」换到 [id]。 */
    private fun switchTo(id: String) {
        current = id
        val items = listOf(item(id))
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, 0)) }
    }

    /** [ids] 为空串 = 两个上报 id 都没有的曲目（恢复出来的 hash 型）。 */
    private fun song(hash: String, ids: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
        albumAudioId = ids, mixSongId = ids,
    )

    @Test
    fun `这一拍没发上报的曲目，不打「未确认成功」`() {
        val attempts = AtomicInteger()
        TrackWatcher.listenReporterForTest = ListenReporter(
            thresholdSec = 1,
            reportFn = { _, _ -> attempts.incrementAndGet() > 1 }, // 第一次失败
            startFn = { true },
        )
        switchTo("kugou-$hashX")
        TrackWatcher.updateQueue(
            listOf(song(hashX, "1001"), song(hashY, "1002"), song(hashZ, "")),
            startIndex = 0,
        )
        val before = TrackWatcher.unconfirmedLogCountForTest()

        // X：攒够了、真的发了、失败 —— 这一条是如实的
        TrackWatcher.feedListenReporter(1_000L)
        TrackWatcher.feedListenReporter(1_700L)
        TrackWatcher.feedListenReporter(2_400L)
        assertEquals(1, attempts.get())
        assertEquals(before + 1, TrackWatcher.unconfirmedLogCountForTest(), "真发过且失败的那一次要记")

        // Z：没有有效 id，永久跳过（终态）—— 日志门因此复位
        switchTo("kugou-$hashZ")
        TrackWatcher.feedListenReporter(3_100L)

        // Y：才开始播，时长没攒够，这一拍什么都没发
        switchTo("kugou-$hashY")
        TrackWatcher.feedListenReporter(3_800L)
        assertEquals(1, attempts.get(), "Y 这一拍不该发上报")
        assertEquals(
            before + 1,
            TrackWatcher.unconfirmedLogCountForTest(),
            "Y 这一拍没发过上报，说它「未确认成功、保留累计值重试」是误导",
        )
    }
}
