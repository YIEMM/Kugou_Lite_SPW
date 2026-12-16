package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 「切到未知曲目」的日志去重（交接文档 HANDOFF-bugfix 2.5 节，第一轮修的，一直没有用例守着）。
 *
 * 以前每 700ms 一条 WARN：不认识的曲目（宿主队列里不是我们登记的）一直播，日志就一直刷。
 * 规则：同一首只记第一条；换了一首才再记。
 */
class TrackWatcherUnknownTrackLogTest {

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    @BeforeTest
    fun setUp() {
        WatcherTestSupport.stopIdle()
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.takeoverEnabled = true
    }

    @AfterTest
    fun tearDown() {
        // 先等轮询线程退出，再拆桩（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.ensureSidecarForTest = null
    }

    private fun item(id: String) = FakeItem(
        "PiscesMediaItem(id='$id', title='歌', artist='歌手', album='', albumArtist='', path='')",
    )

    private fun hostQueue(id: String) {
        val items = listOf(item(id))
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, 0)) }
    }

    @Test
    fun `切到不认识的曲目：同一首只记一条日志，换了一首才再记`() {
        val base = TrackWatcher.unknownLogCountForTest()
        // 登记过队列就不会走重启接管，不认识的曲目只会落到「切到未知曲目」那一条
        TrackWatcher.updateQueue(
            listOf(
                Song(
                    fileName = "歌", title = "歌", singer = "歌手", hash = "8A1516CDE6354A097E7F5393BCC4F13A",
                    durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
                ),
            ),
        )
        hostQueue("kugou-unknown1")
        TrackWatcher.start()
        val polls = TrackWatcher.pollCountForTest()
        WatcherTestSupport.await("再轮询 4 轮") { TrackWatcher.pollCountForTest() >= polls + 4 }

        assertEquals(1, TrackWatcher.unknownLogCountForTest() - base, "同一首每 700ms 一条会刷屏")
        assertEquals("kugou-unknown1", TrackWatcher.lastUnknownForTest())

        hostQueue("kugou-unknown2")
        WatcherTestSupport.await("换了一首") { TrackWatcher.lastUnknownForTest() == "kugou-unknown2" }
        assertEquals(2, TrackWatcher.unknownLogCountForTest() - base, "换了另一首不认识的，要再记一条")
    }
}
