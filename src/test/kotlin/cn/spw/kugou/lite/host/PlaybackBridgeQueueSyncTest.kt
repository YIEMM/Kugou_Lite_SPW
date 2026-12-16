package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 追加歌曲时「现在就重建宿主队列」还是「等下次切歌」的接线（2026-12-12，交接文档三轮 X2）。
 *
 * 判定本身在 [QueueSyncPolicyTest]。这里验证的是 [PlaybackBridge] 与 [TrackWatcher] 之间：
 * - 该等的那次追加只登记、不碰宿主；
 * - 登记了的追加在**切歌那一刻**被同步下去，且只同步一次；同一首歌继续播的时候不动它；
 * - 点了新歌（整条队列换掉）之后，还没同步的追加作废。
 *
 * 宿主的 `PlaybackController` 不在单测 classpath 上：同步那一下用
 * [PlaybackBridge.pendingSyncApplierForTest] 顶替，只记录「被要求在切歌时同步了」。
 */
class PlaybackBridgeQueueSyncTest {

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashA = "8A1516CDE6354A097E7F5393BCC4F13A"
    private val hashB = "4787B1D00DAF2B4B60DBA61270D20D20"
    private val hashC = "15701079EA2CBC2FD3FCD9B8A22D58D8"

    private var savedTakeover = true
    private var tmpFile: File? = null

    @BeforeTest
    fun setUp() {
        // 停监听要等轮询线程真的退出（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sampledPositionForTest = null
        TrackWatcher.hostHasNextForTest = null
        PlaybackBridge.resetQueueSyncForTest()
        savedTakeover = TrackWatcher.takeoverEnabled
        TrackWatcher.takeoverEnabled = true
    }

    @AfterTest
    fun tearDown() {
        WatcherTestSupport.stopIdle()
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sampledPositionForTest = null
        TrackWatcher.hostHasNextForTest = null
        PlaybackBridge.resetQueueSyncForTest()
        TrackWatcher.takeoverEnabled = savedTakeover
        tmpFile?.delete()
    }

    private fun item(id: String, path: String = "") = FakeItem(
        "PiscesMediaItem(id='$id', title='歌', artist='歌手', album='', albumArtist='', path='$path')",
    )

    private fun hostQueue(items: List<Any>, index: Int) {
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    private fun song(hash: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    /** 「当前曲目播到 [positionMs]，宿主队列后面有没有下一首」——供追加时判定同步时机。 */
    private fun playingAt(positionMs: Long?, hostHasNext: Boolean?) {
        TrackWatcher.sampledPositionForTest = { positionMs }
        TrackWatcher.hostHasNextForTest = { hostHasNext }
    }

    private fun appendThreeSongs() = PlaybackBridge.appendToQueue(
        allSongs = listOf(song(hashA), song(hashB), song(hashC)),
        currentTrackId = "kugou-$hashB",
        resolveStream = { null },
    )

    @Test
    fun `当前曲目播开且宿主后面还有歌：追加只登记，不碰宿主队列`() {
        playingAt(positionMs = 320_163L, hostHasNext = true)

        assertTrue(appendThreeSongs(), "追加被受理了（只是先不同步）")
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `刚起播时追加照旧立刻同步，不记成等切歌`() {
        playingAt(positionMs = 500L, hostHasNext = true)

        // 单测里没有宿主控制器：立刻同步走不到底，如实返回失败；但不能偷偷记成「等切歌」
        assertFalse(appendThreeSongs())
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `宿主队列后面没歌了：即使播到一半也立刻同步`() {
        playingAt(positionMs = 320_163L, hostHasNext = false)

        assertFalse(appendThreeSongs())
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `切歌时把登记的追加同步下去，只同步一次`() {
        playingAt(positionMs = 30_000L, hostHasNext = true)
        assertTrue(appendThreeSongs())
        val applied = CopyOnWriteArrayList<String>()
        PlaybackBridge.pendingSyncApplierForTest = { applied += it; true }

        assertTrue(PlaybackBridge.applyPendingQueueSync("kugou-$hashA"))
        assertFalse(PlaybackBridge.applyPendingQueueSync("kugou-$hashA"), "同步过一次就不再挂着")
        assertEquals(listOf("kugou-$hashA"), applied)
    }

    @Test
    fun `没有登记过追加时切歌什么都不做`() {
        val applied = CopyOnWriteArrayList<String>()
        PlaybackBridge.pendingSyncApplierForTest = { applied += it; true }

        assertFalse(PlaybackBridge.applyPendingQueueSync("kugou-$hashA"))
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `点了新歌之后还没同步的追加作废`() {
        playingAt(positionMs = 30_000L, hostHasNext = true)
        assertTrue(appendThreeSongs())
        val applied = CopyOnWriteArrayList<String>()
        PlaybackBridge.pendingSyncApplierForTest = { applied += it; true }

        TrackWatcher.updateQueue(listOf(song(hashC)), startIndex = 0)

        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest(), "新队列自己就是完整的，旧的追加没有意义了")
        assertFalse(PlaybackBridge.applyPendingQueueSync("kugou-$hashC"))
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `上一首播放途中登记的追加：同一首歌继续播时不动，切歌那一刻才同步`() {
        // 切歌处理里会去取流：让边车「起不来」，它就地登记失败，不去连网
        TrackWatcher.ensureSidecarForTest = { false }
        val file = File.createTempFile("kugou-sync", ".mp3").also { it.writeBytes(ByteArray(16)); tmpFile = it }
        val items = listOf(item("kugou-$hashA"), item("kugou-$hashB", path = file.absolutePath))
        hostQueue(items, 1)
        TrackWatcher.start()
        await("接管完成") { TrackWatcher.snapshot().size == 2 }

        // B 播到 4 分多钟，详情页翻了一页（真机 00:47:30 那次：位置 320163ms）
        playingAt(positionMs = 320_163L, hostHasNext = true)
        assertTrue(appendThreeSongs())
        val applied = CopyOnWriteArrayList<String>()
        PlaybackBridge.pendingSyncApplierForTest = { applied += it; true }
        val base = TrackWatcher.pollCountForTest()
        await("再轮询 3 轮") { TrackWatcher.pollCountForTest() >= base + 3 }
        assertTrue(applied.isEmpty(), "同一首歌继续播着：不能现在重建宿主队列（会让它从头再来）")

        // 宿主切到 A
        hostQueue(items, 0)
        await("切歌时同步") { applied.isNotEmpty() }
        assertEquals(listOf("kugou-$hashA"), applied, "按新的当前曲目同步")
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `同步完之后同一首歌的后续轮询不再反复同步`() {
        TrackWatcher.ensureSidecarForTest = { false }
        val file = File.createTempFile("kugou-sync", ".mp3").also { it.writeBytes(ByteArray(16)); tmpFile = it }
        val items = listOf(item("kugou-$hashA"), item("kugou-$hashB", path = file.absolutePath))
        hostQueue(items, 1)
        TrackWatcher.start()
        await("接管完成") { TrackWatcher.snapshot().size == 2 }

        playingAt(positionMs = 30_000L, hostHasNext = true)
        assertTrue(appendThreeSongs())
        val applied = AtomicInteger()
        PlaybackBridge.pendingSyncApplierForTest = { applied.incrementAndGet(); true }

        hostQueue(items, 0)
        await("切歌时同步") { applied.get() >= 1 }
        val base = TrackWatcher.pollCountForTest()
        await("再轮询 3 轮") { TrackWatcher.pollCountForTest() >= base + 3 }
        assertEquals(1, applied.get(), "只同步一次")
    }
}
