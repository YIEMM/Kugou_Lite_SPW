package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * HANDOFF-bugfix §14 P2 的两项残余（2026-12-19，r11 T-B）：
 *
 * - **(a)** 补全在途标记 `enrichInFlight` 不分代际：停用后马上启用、又重新接管同一首时，旧会话的补全任务
 *   跑完会把新会话刚加上的在途标记摘掉 → 新会话的采样看到「不在途」，排一个带空 id 的上报任务，
 *   把这首永久标成「跳过」→ 该会话漏报；
 * - **(f)** 采样信任规则看 `lastPolledId`：「切到本地曲目 / 读不到当前曲目」早退之后切回同一首酷狗歌，
 *   回来的第一轮被误当成「不是第一眼」，≤700ms 的旧进度被采信。
 *
 * 两项在第七轮（HANDOFF §17.5，2026-12-17）已修。本文件是它们的**回归锁**：当时 (a) 没有专用用例，
 * (f) 只锁了「切到本地曲目」那条早退，「读不到当前曲目」那条没有用例。
 *
 * 写法与同目录 `TrackWatcherTakeoverTest` 的「补全信息」一组用例一致：宿主队列用 `queueStateOverrideForTest` 桩，
 * 上报分发器换成用例自己掌握的队列，搜索用 `enrichSearchForTest` 桩掉（单测里起不了边车）。
 */
class TrackWatcherEnrichSampleTest {

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashA = "8A1516CDE6354A097E7F5393BCC4F13C"
    private val hashB = "4787B1D00DAF2B4B60DBA61270D20D20"
    private val idB = "kugou-$hashB"

    private var savedReporter: ListenReporter? = null
    private var savedUploader: PlayHistoryUploader? = null
    private var savedTakeover = true
    private var tmpFile: File? = null

    @BeforeTest
    fun setUp() {
        // 停监听要等轮询线程真的退出：否则上一个用例在途的那一轮会调到本用例的桩（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        resetSeams()
        savedReporter = TrackWatcher.listenReporterForTest
        savedUploader = TrackWatcher.playHistoryUploaderForTest
        savedTakeover = TrackWatcher.takeoverEnabled
        TrackWatcher.takeoverEnabled = true
        TrackWatcher.listenReporterForTest = null
        TrackWatcher.playHistoryUploaderForTest = null
        TrackWatcher.useDefaultReportDispatchForTest()
        // 地址登记表是进程级的：清掉别的用例留下的，否则「已有登记就不覆盖」会读到旧地址
        PlaybackBridge.clearRegisteredPathsForTest()
    }

    @AfterTest
    fun tearDown() {
        // 先等轮询线程退出，再拆桩（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        resetSeams()
        TrackWatcher.useDefaultReportDispatchForTest()
        TrackWatcher.listenReporterForTest = savedReporter
        TrackWatcher.playHistoryUploaderForTest = savedUploader
        TrackWatcher.takeoverEnabled = savedTakeover
        PlaybackBridge.clearRegisteredPathsForTest()
        tmpFile?.delete()
    }

    private fun resetSeams() {
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sidecarAvailableForTest = null
        TrackWatcher.sampleProgressForTest = null
        TrackWatcher.enrichSearchForTest = null
    }

    private fun item(id: String, title: String = "歌 $id", artist: String = "歌手", path: String = "") = FakeItem(
        "PiscesMediaItem(id='$id', title='$title', artist='$artist', album='', albumArtist='', path='$path')",
    )

    /** 让「宿主」报告这条队列，当前下标为 [index]。 */
    private fun hostQueue(items: List<Any>, index: Int) {
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    /** 宿主此刻读不到当前曲目（队列状态还没有值）。 */
    private fun hostTrackUnreadable() {
        TrackWatcher.queueStateOverrideForTest = { null }
    }

    /** 一个存在着的本地文件（冒充「地址可用」的当前曲目），用例结束删除。 */
    private fun existingFile(): File =
        File.createTempFile("kugou-enrich", ".mp3").also { it.writeBytes(ByteArray(16)); tmpFile = it }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    /**
     * 打开上报：采样入口只在**两条通道都配了**的时候才往下走（生产里它们由同一个开关一起重建），
     * 只挂一条的话采样直接早退，走不到补全那一步。
     */
    private fun enableReporting(started: MutableList<String>? = null): ListenReporter {
        val reporter = ListenReporter(
            thresholdSec = 10,
            reportFn = { _, _ -> true },
            startFn = { started?.add(it); true },
        )
        TrackWatcher.listenReporterForTest = reporter
        TrackWatcher.playHistoryUploaderForTest = PlayHistoryUploader(uploadFn = { _, _, _ -> true })
        return reporter
    }

    /** 接口里搜出来的一首完整曲目（与 hashB 是同一首）。 */
    private fun foundSong() = Song(
        fileName = "歌 - 歌手",
        title = "歌",
        singer = "歌手",
        hash = hashB,
        durationSec = 245,
        imageUrl = "http://img/{size}/a.jpg",
        fileSize = 1_000_000,
        payType = 0,
        albumName = null,
        albumAudioId = "966846",
        mixSongId = "966846",
    )

    /** 恢复出来的 hash 型队列（B 是当前曲目、地址可用），接管完成后登记了两首。 */
    private fun restoredQueueWithCurrentB() {
        hostQueue(
            listOf(
                item("kugou-$hashA"),
                item(idB, title = "回る空うさぎ", artist = "日向电工", path = existingFile().absolutePath),
            ),
            1,
        )
        TrackWatcher.start()
        await("接管完成") { TrackWatcher.snapshot().size == 2 }
    }

    // ------------------------------------------------------------ (a) 在途标记按代际摘

    /**
     * (a) 的时序：停用 → 立刻启用 → 重新接管同一首。旧会话的补全任务这时才跑完，它的收尾不能把
     * 新会话刚加上的在途标记摘掉。
     *
     * 摘掉的后果（真机 12-12 21:27:22 同款）：新会话里「补全在途」的那一拍被当成普通采样，排了一个
     * 带空 id 的上报任务；等它轮到时补全已经做完、待补名单里没有它了 → 落进「跳过」分支，
     * 这首歌在本会话内永久不上报。
     */
    @Test
    fun `(a) 停用后立刻启用并重新接管同一首：旧会话的补全任务不能摘掉新会话的在途标记`() {
        val queued = CopyOnWriteArrayList<Runnable>()
        TrackWatcher.reportDispatch = { queued += it }
        TrackWatcher.enrichSearchForTest = { listOf(foundSong()) }

        // ---- 会话 1：接管，B 进入待补名单；第一拍采样把它派出去（补全任务排队、在途）
        restoredQueueWithCurrentB()
        // 旧会话的判定器：只用来让采样往下走到补全那一步，对它的结局不作断言
        enableReporting()
        TrackWatcher.feedListenReporter(1_000L)
        TrackWatcher.feedListenReporter(1_700L)
        assertEquals(1, queued.size, "这一拍安排的是补全")
        val oldEnrichTask = queued.removeAt(0)

        // ---- 停用，马上启用：新会话重新接管同一条队列，B 再次进入待补名单
        WatcherTestSupport.stopIdle()
        assertTrue(TrackWatcher.snapshot().isEmpty(), "停用后登记应已清空")
        TrackWatcher.feedListenReporter(1_000L) // 会话之间进度归零：只重置采样基准，不产生任务
        TrackWatcher.start()
        await("新会话重新接管") { TrackWatcher.snapshot().size == 2 }

        // ---- 会话 2：B 又被派出去补全 —— 这是**新会话**的在途标记
        val started2 = CopyOnWriteArrayList<String>()
        val reporter2 = enableReporting(started2)
        TrackWatcher.feedListenReporter(1_000L)
        TrackWatcher.feedListenReporter(1_700L)
        assertEquals(1, queued.size, "新会话这一拍安排的也应是补全")
        val newEnrichTask = queued.removeAt(0)

        // ---- 旧会话的补全任务这才跑完（搜索早就有结果，只是排队排在后面）
        oldEnrichTask.run()

        // 新会话的补全仍在途：这一拍不能排任何上报任务
        TrackWatcher.feedListenReporter(2_400L)
        assertEquals(0, queued.size, "旧会话的补全任务跑完，把新会话的在途标记摘掉了")

        // ---- 新会话的补全跑完，之后的采样照常上报
        newEnrichTask.run()
        TrackWatcher.feedListenReporter(3_100L)
        assertEquals(1, queued.size, "补全之后的采样应排上报")
        queued.removeAt(0).run()
        assertEquals(listOf("966846"), started2, "新会话里这首歌要正常上报，不能被标成「跳过」")
        assertFalse(reporter2.inBackoff(), "上报走的是成功分支，不该留下退避态")
    }

    // ------------------------------------------------------------ (f) 采样归属：读不到当前曲目

    /**
     * (f)「读不到当前曲目」那条早退：在播 B 时宿主一度读不到当前曲目（切换/尚未恢复），再读回同一首 B。
     * 回来的第一轮采样可能是上一项的残留（320163ms），不能因为 `lastPolledId` 还等于 B 就采信它。
     *
     * 「切到本地曲目」那条早退由 `TrackWatcherSampledPositionTest` 锁着，这里补另一条。
     */
    @Test
    fun `(f) 读不到当前曲目再读回同一首：回来后的第一轮采样不算信任`() {
        val returnFirst = java.util.concurrent.atomic.AtomicBoolean(false)
        TrackWatcher.sampleProgressForTest = {
            if (TrackWatcher.currentTrackId() == idB) {
                if (returnFirst.compareAndSet(true, false)) 320_163L else 300L
            } else {
                300L
            }
        }
        TrackWatcher.ensureSidecarForTest = { false }
        TrackWatcher.restoredFillForTest = { _, _, _ -> true }
        val rounds = java.util.concurrent.atomic.AtomicInteger(0)
        TrackWatcher.loopIterationHookForTest = { rounds.incrementAndGet() }
        hostQueue(
            listOf(
                item("kugou-$hashA"),
                item(idB, path = existingFile().absolutePath),
            ),
            1,
        )
        TrackWatcher.start()
        await("B 的采样先被采信") { TrackWatcher.sampledPositionOf(idB) == 300L }

        // 宿主读不到当前曲目：至少让两轮轮询走进「读不到」早退分支
        val unreadableBase = rounds.get()
        hostTrackUnreadable()
        await("读不到的轮次已处理") { rounds.get() >= unreadableBase + 2 }

        // 读回同一首 B：回来的第一轮采样故意报上一项残留的 320163ms
        returnFirst.set(true)
        val backBase = rounds.get()
        hostQueue(
            listOf(
                item("kugou-$hashA"),
                item(idB, path = existingFile().absolutePath),
            ),
            1,
        )
        val sawStale = java.util.concurrent.atomic.AtomicBoolean(false)
        val deadline = System.currentTimeMillis() + 20_000
        while (rounds.get() < backBase + 3) {
            if (TrackWatcher.sampledPositionOf(idB) == 320_163L) sawStale.set(true)
            assertTrue(System.currentTimeMillis() < deadline, "等待读回 B 的轮次超时")
            Thread.sleep(10)
        }
        if (TrackWatcher.sampledPositionOf(idB) == 320_163L) sawStale.set(true)
        assertFalse(sawStale.get(), "读回同一首的第一轮采样可能是上一项残留的 320163ms，不能被采信")
        await("回来后的第二轮采样被采信") { TrackWatcher.sampledPositionOf(idB) == 300L }
    }
}
