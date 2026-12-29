package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.Settings
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 监听停了之后，在途的那一轮还许做什么（TDD，2026-12-13）。
 *
 * [TrackWatcher.stop] 只是让循环「下一轮不再开始」，在途的那一轮还会把手上的事做完。
 * 它在读当前曲目、采样、补歌词这些地方都可能停很久；期间插件停用、再启用、重新登记了队列，
 * 这一轮醒来接着往下跑，就会替**新会话**做事：同步新会话登记的追加（重建宿主队列）、触发预载。
 * 这里把那一轮卡在一开始（采样），停用之后把新会话布置好，再放它走，看它动没动。
 */
class TrackWatcherDeadRoundTest {

    /** 模拟宿主的队列状态：非静态字段（队列 + 当前下标），与真宿主按类型认字段的口径一致。 */
    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashA = "8A1516CDE6354A097E7F5393BCC4F13C"
    private val hashB = "4787B1D00DAF2B4B60DBA61270D20D20"
    private val hashC = "15701079EA2CBC2FD3FCD9B8A22D58D8"

    private var savedReporter: ListenReporter? = null
    private var savedUploader: PlayHistoryUploader? = null
    private var savedPreloadWorker: ((Runnable) -> Unit)? = null
    private var savedPreloadDownload: ((Song) -> Boolean)? = null
    private var savedPreloadBackfill: (() -> Unit)? = null
    private var savedPreloadQueue: (() -> List<Song>)? = null
    private var savedPreloadAhead = Settings.preloadAhead
    private var tmpFile: File? = null

    @BeforeTest
    fun setUp() {
        WatcherTestSupport.stopIdle()
        savedReporter = TrackWatcher.listenReporterForTest
        savedUploader = TrackWatcher.playHistoryUploaderForTest
        savedPreloadWorker = PreloadScheduler.workerForTest
        savedPreloadDownload = PreloadScheduler.downloadForTest
        savedPreloadBackfill = PreloadScheduler.backfillForTest
        savedPreloadQueue = PreloadScheduler.queueForTest
        savedPreloadAhead = Settings.preloadAhead
        clearStubs()
        Settings.preloadAhead = true
        TrackWatcher.listenReporterForTest = null
        TrackWatcher.playHistoryUploaderForTest = null
        TrackWatcher.takeoverEnabled = true
        TrackWatcher.useDefaultReportDispatchForTest()
        PlaybackBridge.clearRegisteredPathsForTest()
        PlaybackBridge.resetQueueSyncForTest()
    }

    @AfterTest
    fun tearDown() {
        // 先等轮询线程退出，再拆桩（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        clearStubs()
        TrackWatcher.listenReporterForTest = savedReporter
        TrackWatcher.playHistoryUploaderForTest = savedUploader
        PreloadScheduler.workerForTest = savedPreloadWorker
        PreloadScheduler.downloadForTest = savedPreloadDownload
        PreloadScheduler.backfillForTest = savedPreloadBackfill
        PreloadScheduler.queueForTest = savedPreloadQueue
        Settings.preloadAhead = savedPreloadAhead
        PlaybackBridge.resetQueueSyncForTest()
        tmpFile?.delete()
    }

    private fun clearStubs() {
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.sampleProgressForTest = null
        TrackWatcher.sampledPositionForTest = null
        TrackWatcher.hostHasNextForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        TrackWatcher.sidecarRunningForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.cachedFileForTest = null
        TrackWatcher.backfillMetadataForTest = null
        TrackWatcher.bindForTest = null
        PreloadScheduler.workerForTest = null
        PreloadScheduler.downloadForTest = null
        PreloadScheduler.backfillForTest = null
        PreloadScheduler.queueForTest = null
    }

    private fun item(id: String, path: String = "") = FakeItem(
        "PiscesMediaItem(id='$id', title='歌', artist='歌手', album='', albumArtist='', path='$path')",
    )

    /** 让「宿主」报告这条队列，当前下标为 [index]。 */
    private fun hostQueue(items: List<Any>, index: Int) {
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    /** 接口给的普通曲目（点歌登记用的那种），没有本地缓存。 */
    private fun plainSong(hash: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    /**
     * 登记队列，但登记那一刻不让监听见到宿主停在别的曲目上。
     * 否则 [TrackWatcher.updateQueue] 会进入点歌交接，把当前曲目按住，那一轮根本走不到提交。
     */
    private fun registerWithoutHandover(songs: List<Song>, startIndex: Int) {
        val saved = TrackWatcher.queueStateOverrideForTest
        TrackWatcher.queueStateOverrideForTest = { null }
        try {
            TrackWatcher.updateQueue(songs, startIndex)
        } finally {
            TrackWatcher.queueStateOverrideForTest = saved
        }
    }

    @Test
    fun `监听停了之后，在途的那一轮不再替新会话同步追加、也不再往下处理`() {
        val a = "kugou-$hashA"
        val songs = listOf(plainSong(hashA), plainSong(hashB))
        hostQueue(listOf(item(a), item("kugou-$hashB")), 0)
        registerWithoutHandover(songs, startIndex = 1) // 起始曲目 B 已处理；宿主停在 A，所以对 A 的这一轮是切歌
        assertEquals("kugou-$hashB", TrackWatcher.currentHandledForTest())

        // 这一轮卡在最开头的采样上（等价于被抢占，或者卡在别的慢调用上）
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        TrackWatcher.sampleProgressForTest = {
            entered.countDown()
            // stop() 会 interrupt 轮询线程：把它吞掉接着等，这一轮必须活到 stop 之后
            while (true) {
                try {
                    gate.await(20, TimeUnit.SECONDS)
                    break
                } catch (_: InterruptedException) {
                    // 接着等
                }
            }
            null
        }
        // 其余步骤全部换成不连网、不碰宿主的桩
        TrackWatcher.hostPlayingOverrideForTest = { false }
        TrackWatcher.sidecarRunningForTest = { false }
        TrackWatcher.ensureSidecarForTest = { false }
        TrackWatcher.cachedFileForTest = { File("cached.mp3") }
        TrackWatcher.backfillMetadataForTest = { _, _ -> }
        val applierCalls = AtomicInteger()
        val binds = AtomicInteger()
        val preloadTriggers = AtomicInteger()
        PlaybackBridge.pendingSyncApplierForTest = { applierCalls.incrementAndGet(); true }
        TrackWatcher.bindForTest = { _, _, _ -> binds.incrementAndGet(); true }
        PreloadScheduler.workerForTest = { preloadTriggers.incrementAndGet() }

        TrackWatcher.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS), "那一轮应当已经卡在采样上")
        val gen = TrackWatcher.loopGenerationForTest()

        // 插件停用；随即启用，新会话登记了同一条队列，并且有了一笔「等下次切歌再同步」的追加
        TrackWatcher.stop()
        registerWithoutHandover(songs, startIndex = 1)
        TrackWatcher.sampledPositionForTest = { 30_000L }
        TrackWatcher.hostHasNextForTest = { true }
        assertTrue(PlaybackBridge.appendToQueue(listOf(plainSong(hashC)), a, resolveStream = { null }))
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest(), "新会话应当有一笔登记的追加")
        TrackWatcher.sampledPositionForTest = null

        gate.countDown()
        WatcherTestSupport.await("旧一代循环退出") { TrackWatcher.endedLoopGenerationsForTest.contains(gen) }

        assertEquals(0, applierCalls.get(), "旧会话的那一轮不许替新会话重建宿主队列")
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest(), "登记的追加应当原样留给新会话，下次切歌再同步")
        assertEquals(0, preloadTriggers.get(), "监听停了之后，旧会话的那一轮不许再触发预载")
        assertEquals(0, binds.get(), "监听停了之后，旧会话的那一轮不许再绑宿主")
    }

    @Test
    fun `监听停了之后，在途的接管不再留下半截登记`() {
        val file = File.createTempFile("kugou-deadround", ".mp3").also {
            it.writeBytes(ByteArray(16))
            tmpFile = it
        }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = file.absolutePath)), 1)

        // 这一轮停在「确认监听还活着」之后、提交登记之前
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        TrackWatcher.takeoverCommitHookForTest = {
            entered.countDown()
            // stop() 会 interrupt 轮询线程：把它吞掉接着等，这一轮必须活到 stop 之后
            while (true) {
                try {
                    gate.await(20, TimeUnit.SECONDS)
                    break
                } catch (_: InterruptedException) {
                    // 接着等
                }
            }
        }
        try {
            TrackWatcher.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS), "那一轮应当已经停在提交之前")
            val gen = TrackWatcher.loopGenerationForTest()

            TrackWatcher.stop()
            gate.countDown()
            WatcherTestSupport.await("旧一代循环退出") { TrackWatcher.endedLoopGenerationsForTest.contains(gen) }

            assertTrue(
                TrackWatcher.snapshot().isEmpty(),
                "监听都停了，这一轮不许再回来提交：会在 stop 清空之后留下队列、queueRegistered 和「已处理」",
            )
        } finally {
            gate.countDown()
            TrackWatcher.takeoverCommitHookForTest = null
        }
    }

    @Test
    fun `接管恢复的队列也算换队列：之前登记、还没同步的追加一并作废`() {
        val file = File.createTempFile("kugou-deadround", ".mp3").also {
            it.writeBytes(ByteArray(16))
            tmpFile = it
        }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = file.absolutePath)), 1)

        // 上一段会话留下的追加：宿主停在 B、已经播开，所以只是登记下来等切歌
        TrackWatcher.sampledPositionForTest = { 30_000L }
        TrackWatcher.hostHasNextForTest = { true }
        assertTrue(PlaybackBridge.appendToQueue(listOf(plainSong(hashC)), "kugou-$hashB", resolveStream = { null }))
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest())
        TrackWatcher.sampledPositionForTest = null
        TrackWatcher.hostHasNextForTest = null

        TrackWatcher.start()
        WatcherTestSupport.await("接管完成") { TrackWatcher.snapshot().size == 2 }

        assertEquals(2, TrackWatcher.snapshot().size)
        assertFalse(
            PlaybackBridge.hasPendingQueueSyncForTest(),
            "接管来的队列就是宿主手里那条，没有什么「还没同步的追加」；留着它，下次切歌会拿恢复出来的队列把宿主队列重建一遍",
        )
    }

    /**
     * 第四轮变异 P2c 存活（2026-12-16）：原来的用例只覆盖了「在同步追加之前就停了」，
     * 没覆盖「同步追加做完、还没往下走时停用」。[PlaybackBridge.applyPendingQueueSync] 会重建宿主队列、
     * 查本地文件，可能停顿；期间停用之后再往下走，就会替已经作废的一代触发预载（预载自己的代际这时
     * 还没被作废，因为 cancel() 已随 stop() 走过，但没有新的 trigger 就不会有新一批——旧的这一轮
     * 却会在这里新开一批）。守门的就是 applyPendingQueueSync 之后那一句 roundAlive。
     */
    @Test
    fun `同步登记的追加做完就停用监听：不再触发预载，也不再往下处理`() {
        val a = "kugou-$hashA"
        val songs = listOf(plainSong(hashA), plainSong(hashB))
        hostQueue(listOf(item(a), item("kugou-$hashB")), 0)
        registerWithoutHandover(songs, startIndex = 1) // 起始曲目 B 已处理；宿主停在 A，所以对 A 的这一轮是切歌

        // 上一首播放途中登记的追加：播到 30 秒、后面还有歌 → 记下来等切歌时同步
        TrackWatcher.sampledPositionForTest = { 30_000L }
        TrackWatcher.hostHasNextForTest = { true }
        assertTrue(PlaybackBridge.appendToQueue(listOf(plainSong(hashC)), a, resolveStream = { null }))
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest(), "应当有一笔等切歌同步的追加")
        TrackWatcher.sampledPositionForTest = null
        TrackWatcher.hostHasNextForTest = null

        // 这一轮卡在同步追加的宿主操作里：停用之后才让它返回
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        PlaybackBridge.pendingSyncApplierForTest = {
            entered.countDown()
            // stop() 会 interrupt 轮询线程：吞掉接着等，这一轮必须活到 stop 之后
            while (true) {
                try {
                    gate.await(20, TimeUnit.SECONDS)
                    break
                } catch (_: InterruptedException) {
                    // 接着等
                }
            }
            true
        }
        // 其余步骤全部换成不连网、不碰宿主的桩
        TrackWatcher.hostPlayingOverrideForTest = { false }
        TrackWatcher.sidecarRunningForTest = { false }
        TrackWatcher.ensureSidecarForTest = { false }
        TrackWatcher.cachedFileForTest = { File("cached.mp3") }
        TrackWatcher.backfillMetadataForTest = { _, _ -> }
        val binds = AtomicInteger()
        val preloadTriggers = AtomicInteger()
        TrackWatcher.bindForTest = { _, _, _ -> binds.incrementAndGet(); true }
        // stop() 清空了登记队列：用 queueForTest 让「旧一轮调用 trigger」这件事仍能被观察到
        PreloadScheduler.queueForTest = { songs }
        PreloadScheduler.workerForTest = { preloadTriggers.incrementAndGet() }

        TrackWatcher.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "那一轮应当已经走到同步追加")
            val gen = TrackWatcher.loopGenerationForTest()

            TrackWatcher.stop()
            gate.countDown()
            WatcherTestSupport.await("旧一代循环退出") { TrackWatcher.endedLoopGenerationsForTest.contains(gen) }
        } finally {
            gate.countDown()
            PlaybackBridge.resetQueueSyncForTest()
        }

        assertEquals(0, preloadTriggers.get(), "监听已停：这一轮不许再触发预载")
        assertEquals(0, binds.get(), "监听已停：这一轮不许再绑宿主")
    }
}
