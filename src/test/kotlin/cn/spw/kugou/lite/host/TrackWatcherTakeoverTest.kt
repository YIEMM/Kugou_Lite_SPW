package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 接管宿主重启后恢复的队列：监听线程里的那一层接线（TDD，2026-12-12）。
 *
 * 纯逻辑（怎么还原曲目、当前曲目要不要补）在 [RestoredQueuePolicyTest]。
 * 这里验证的是接线：监听读到宿主队列之后，登记、选路、补地址、重试、停止清理
 * 这些步骤是不是按预期串起来。
 *
 * ## 怎么测
 *
 * 宿主的 `PlaybackController` 不在单测 classpath 上，所以用
 * [TrackWatcher.queueStateOverrideForTest] 把「读宿主队列状态」换成测试桩
 * （队列条目只需要 `toString` 长得像 `PiscesMediaItem(...)`）；
 * 真正的取流与绑定用 [TrackWatcher.restoredFillForTest] 换掉，只记录「被要求补了哪首、
 * 要不要起播」。
 */
class TrackWatcherTakeoverTest {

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
    private var savedTakeover = true
    private var tmpFile: File? = null

    @BeforeTest
    fun setUp() {
        // 停监听要等轮询线程真的退出：否则上一个用例在途的那一轮会调到本用例的桩（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sidecarAvailableForTest = null
        savedReporter = TrackWatcher.listenReporterForTest
        savedUploader = TrackWatcher.playHistoryUploaderForTest
        savedTakeover = TrackWatcher.takeoverEnabled
        TrackWatcher.listenReporterForTest = null
        TrackWatcher.playHistoryUploaderForTest = null
        TrackWatcher.takeoverEnabled = true
        TrackWatcher.enrichSearchForTest = null
        TrackWatcher.useDefaultReportDispatchForTest()
        // 地址登记表是进程级的：清掉别的用例留下的，否则「已有登记就不覆盖」会读到旧地址
        PlaybackBridge.clearRegisteredPathsForTest()
    }

    @AfterTest
    fun tearDown() {
        // 先等轮询线程退出，再拆桩（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sidecarAvailableForTest = null
        TrackWatcher.enrichSearchForTest = null
        TrackWatcher.useDefaultReportDispatchForTest()
        TrackWatcher.listenReporterForTest = savedReporter
        TrackWatcher.playHistoryUploaderForTest = savedUploader
        TrackWatcher.takeoverEnabled = savedTakeover
        PlaybackBridge.clearRegisteredPathsForTest()
        tmpFile?.delete()
    }

    private fun item(id: String, title: String = "歌 $id", artist: String = "歌手", path: String = "") = FakeItem(
        "PiscesMediaItem(id='$id', title='$title', artist='$artist', album='', albumArtist='', path='$path')",
    )

    /** 让「宿主」报告这条队列，当前下标为 [index]。 */
    private fun hostQueue(items: List<Any>, index: Int) {
        // 桩的形状是（完整队列, 状态对象）：下标由状态对象的 int 字段读出（QueueStateRead.currentIndex）
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    /** 起监听，等到 [until] 成立（一般是「接管把队列登记进来了」）。 */
    private fun startAndWait(until: () -> Boolean) {
        TrackWatcher.start()
        await("接管完成", condition = until)
    }

    private fun existingFile(): File =
        File.createTempFile("kugou-takeover", ".mp3").also { it.writeBytes(ByteArray(16)); tmpFile = it }

    /** 接口给的普通曲目（点歌登记用的那种），没有本地缓存。 */
    private fun plainSong(hash: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    @Test
    fun `恢复的队列被登记，当前曲目有本地地址时不重建也不补地址`() {
        val file = existingFile()
        val fills = CopyOnWriteArrayList<String>()
        TrackWatcher.restoredFillForTest = { _, id, _ -> fills += id; true }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = file.absolutePath), item("kugou-$hashC")), 1)

        startAndWait { TrackWatcher.snapshot().size == 3 }

        assertEquals(listOf(hashA, hashB, hashC), TrackWatcher.snapshot().map { it.hash })
        assertTrue(fills.isEmpty(), "当前曲目本来就能播，不该重建：$fills")
        assertEquals("kugou-$hashB", TrackWatcher.currentHandledForTest())
        assertEquals(file.absolutePath, PlaybackBridge.registeredPathForTest("kugou-$hashB"))
        assertNull(TrackWatcher.restoredPendingForTest())
        assertNull(TrackWatcher.lastUnknownForTest())
    }

    @Test
    fun `登记的是还原出来的曲目，不只是 id`() {
        hostQueue(
            listOf(item("kugou-$hashA", title = "回る空うさぎ", artist = "日向电工"), item("kugou-$hashB", path = existingFile().absolutePath)),
            1,
        )
        startAndWait { TrackWatcher.snapshot().size == 2 }

        val a = TrackWatcher.snapshot().first { it.hash == hashA }
        assertEquals("回る空うさぎ", a.title)
        assertEquals("日向电工", a.singer)
        assertEquals("kugou-$hashA", cn.spw.kugou.lite.sidecar.trackIdOf(a))
    }

    @Test
    fun `当前曲目是空占位时补地址，宿主没在播就不起播`() {
        val fills = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
        TrackWatcher.restoredFillForTest = { song, id, play -> fills += Triple(song.hash, id, play); true }
        TrackWatcher.hostPlayingOverrideForTest = { false }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB")), 1)

        startAndWait { fills.isNotEmpty() }

        assertEquals(Triple(hashB, "kugou-$hashB", false), fills.first(), "用户没有要求出声，补地址不能把歌放出来")
        assertNull(TrackWatcher.restoredPendingForTest(), "补上之后不再挂着")
    }

    @Test
    fun `当前曲目是空占位且宿主正在播时补完接着播`() {
        val fills = CopyOnWriteArrayList<Boolean>()
        TrackWatcher.restoredFillForTest = { _, _, play -> fills += play; true }
        TrackWatcher.hostPlayingOverrideForTest = { true }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB")), 1)

        startAndWait { fills.isNotEmpty() }

        assertEquals(listOf(true), fills)
    }

    @Test
    fun `当前曲目的地址是直链时也补`() {
        // 直链有时效，重启后多半已经失效
        val fills = CopyOnWriteArrayList<String>()
        TrackWatcher.restoredFillForTest = { _, id, _ -> fills += id; true }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = "https://cdn.example/b.mp3")), 1)

        startAndWait { fills.isNotEmpty() }

        assertEquals(listOf("kugou-$hashB"), fills)
    }

    @Test
    fun `补地址失败后留在待重试，停止后清掉`() {
        val nextRound = CountDownLatch(1)
        val rounds = java.util.concurrent.atomic.AtomicInteger()
        TrackWatcher.loopIterationHookForTest = { if (rounds.incrementAndGet() == 2) nextRound.countDown() }
        TrackWatcher.restoredFillForTest = { _, _, _ -> false }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB")), 1)

        TrackWatcher.start()
        assertTrue(nextRound.await(5, TimeUnit.SECONDS), "第二轮轮询没有开始")

        assertEquals("kugou-$hashB", TrackWatcher.restoredPendingForTest())
        assertEquals("kugou-$hashB", TrackWatcher.currentHandledForTest())

        TrackWatcher.stop()
        assertNull(TrackWatcher.restoredPendingForTest())
    }

    @Test
    fun `已经接管过一次之后，再出现不认识的曲目不重新接管`() {
        TrackWatcher.restoredFillForTest = { _, _, _ -> true }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = existingFile().absolutePath)), 1)
        startAndWait { TrackWatcher.snapshot().size == 2 }

        // 宿主队列整个换掉了（比如用户播了别的来源），当前曲目不在登记的队列里
        hostQueue(listOf(item("kugou-$hashC", path = existingFile().absolutePath)), 0)
        await("监听看到新曲目") { TrackWatcher.lastUnknownForTest() == "kugou-$hashC" }

        assertEquals(listOf(hashA, hashB), TrackWatcher.snapshot().map { it.hash })
    }

    @Test
    fun `队列里有认不出的条目时不接管`() {
        hostQueue(listOf(item("kugou-$hashA"), FakeItem("SomethingElse(x=1)")), 0)
        startAndWait { TrackWatcher.lastUnknownForTest() == "kugou-$hashA" }

        assertTrue(TrackWatcher.snapshot().isEmpty())
        assertNull(TrackWatcher.currentHandledForTest())
    }

    // 「当前曲目不在宿主队列里 → 不接管」由 RestoredQueuePolicyTest 覆盖：
    // 监听这一层读到的当前曲目就是从同一条队列里按 id 取出来的，造不出对不上的情形。

    @Test
    fun `总开关关着时不接管`() {
        TrackWatcher.takeoverEnabled = false
        val fills = CopyOnWriteArrayList<String>()
        TrackWatcher.restoredFillForTest = { _, id, _ -> fills += id; true }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB")), 1)

        startAndWait { TrackWatcher.lastUnknownForTest() == "kugou-$hashB" }

        assertTrue(TrackWatcher.snapshot().isEmpty())
        assertTrue(fills.isEmpty())
        assertNull(TrackWatcher.currentHandledForTest())
    }

    @Test
    fun `停止后再启动会重新接管`() {
        // 插件停用再启用：stop 清空登记，start 之后从宿主队列再接管一次
        TrackWatcher.restoredFillForTest = { _, _, _ -> true }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = existingFile().absolutePath)), 1)
        startAndWait { TrackWatcher.snapshot().size == 2 }

        WatcherTestSupport.stopIdle()
        assertTrue(TrackWatcher.snapshot().isEmpty())

        startAndWait { TrackWatcher.snapshot().size == 2 }
        assertEquals("kugou-$hashB", TrackWatcher.currentHandledForTest())
    }

    // ------------------------------------------------------------ 边车没起来（2026-12-12，交接文档 HANDOFF-bugfix §2.5）

    /**
     * 接管时当前曲目是空占位，而边车第一次没起来（开机时启动超时之类）。
     *
     * 改前 [TrackWatcher] 在 `ensureSidecar()` 失败处直接返回，**没有登记重试**。之后每一轮都走
     * 「还没补上地址，到点重试」然后早退 —— 可根本没有「到点」这一说：这首歌一直停在空占位，
     * 用户后来打开插件页、边车起来了也不会补，只能手动切歌。
     */
    @Test
    fun `边车起不来时恢复的队列项不会被放弃，边车可用之后自动补上`() {
        val sidecarUp = java.util.concurrent.atomic.AtomicBoolean(false)
        TrackWatcher.ensureSidecarForTest = { sidecarUp.get() }
        TrackWatcher.sidecarAvailableForTest = { sidecarUp.get() }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB")), 1)

        startAndWait { TrackWatcher.restoredPendingForTest() == "kugou-$hashB" }

        // 边车还没起来：一直挂着，既不放弃也不去白试
        val four = CountDownLatch(1)
        val rounds = java.util.concurrent.atomic.AtomicInteger()
        TrackWatcher.loopIterationHookForTest = { if (rounds.incrementAndGet() == 4) four.countDown() }
        assertTrue(four.await(5, TimeUnit.SECONDS), "轮询没有继续跑")
        assertEquals("kugou-$hashB", TrackWatcher.restoredPendingForTest(), "等边车的失败不会被当成「用尽，放弃」")

        // 边车起来了（用户打开了插件页，或 30 秒冷却后再起成功）：下一轮就补
        val fills = CopyOnWriteArrayList<String>()
        TrackWatcher.restoredFillForTest = { _, id, _ -> fills += id; true }
        sidecarUp.set(true)
        await("边车可用后补地址") { fills.isNotEmpty() }

        assertEquals(listOf("kugou-$hashB"), fills)
        assertNull(TrackWatcher.restoredPendingForTest())
    }

    /**
     * 普通切歌也一样。切到一首没缓存的歌时边车没起来，以前按普通失败算：三次重试（5 秒一次）
     * 全落在边车 30 秒启动冷却里，一次都没真正取到流就「用尽，放弃」，这首歌一直静音。
     * 现在算「等边车」：边车不可用时不重试，一可用就接着补。
     */
    @Test
    fun `普通切歌补流时边车没起来：算等边车，边车一可用就接着补`() {
        val sidecarUp = java.util.concurrent.atomic.AtomicBoolean(false)
        val startAttempts = java.util.concurrent.atomic.AtomicInteger()
        TrackWatcher.ensureSidecarForTest = { startAttempts.incrementAndGet(); sidecarUp.get() }
        TrackWatcher.sidecarAvailableForTest = { sidecarUp.get() }
        val items = listOf(item("kugou-$hashA"), item("kugou-$hashB"))
        hostQueue(items, 0)
        TrackWatcher.updateQueue(listOf(plainSong(hashA), plainSong(hashB)), startIndex = 0)
        // 用户按「下一首」：宿主换到没缓存的 B
        hostQueue(items, 1)

        TrackWatcher.start()
        await("补流失败登记为等边车") { TrackWatcher.waitingForSidecarForTest("kugou-$hashB") }
        val failedAt = System.currentTimeMillis()
        assertEquals(1, startAttempts.get(), "边车没起来：只试过这一次，之后不去白试")

        sidecarUp.set(true)
        await("边车可用后重试") { startAttempts.get() >= 2 }
        // 普通失败要等 5 秒冷却；等边车的失败边车一可用就到点
        assertTrue(System.currentTimeMillis() - failedAt < 4_000, "边车一可用就该重试，不该等满 5 秒冷却")
    }

    /**
     * 读宿主队列可能停顿（反射、查文件）。停顿期间监听停了（插件停用）：这一轮不能再把队列登记进去 ——
     * [TrackWatcher.stop] 刚把它们清空，迟到的登记会让「已停止」的监听手里又攥着一条队列。
     */
    @Test
    fun `读宿主队列的途中监听停了：这一轮不再留下半截登记`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fills = CopyOnWriteArrayList<String>()
        TrackWatcher.restoredFillForTest = { _, id, _ -> fills += id; true }
        val items = listOf(item("kugou-$hashA"), item("kugou-$hashB"))
        TrackWatcher.queueStateOverrideForTest = {
            entered.countDown()
            // [TrackWatcher.stop] 会 interrupt 轮询线程。这一轮必须接着跑完才测得到「提交之前」的那道检查，
            // 所以把中断吞掉、照常等放行（真宿主的反射调用不受中断影响，这里与它对齐）。
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                // 见上
            }
            Pair(items, FakeQueueState(items, 1))
        }
        TrackWatcher.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS), "监听应当已经进到读宿主队列")
        val running = TrackWatcher.startedLoopGenerationsForTest - TrackWatcher.endedLoopGenerationsForTest

        TrackWatcher.stop()
        release.countDown()
        await("在途的那一轮结束") { TrackWatcher.endedLoopGenerationsForTest.containsAll(running) }

        assertTrue(TrackWatcher.snapshot().isEmpty(), "停了之后不该再登记队列")
        assertTrue(fills.isEmpty(), "更不该去补地址：$fills")
        assertNull(TrackWatcher.restoredPendingForTest())
    }

    @Test
    fun `接管之后被点歌取代的旧曲目不会被当成切歌重做一遍`() {
        val fills = CopyOnWriteArrayList<String>()
        TrackWatcher.restoredFillForTest = { _, id, _ -> fills += id; true }
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = existingFile().absolutePath)), 1)
        startAndWait { TrackWatcher.snapshot().size == 2 }

        // 用户在同一个歌单里点了另一首：登记新队列的那一刻，宿主还停在 B
        val picked = Song(
            fileName = "歌", title = "歌", singer = "歌手", hash = hashC,
            durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
        )
        TrackWatcher.updateQueue(listOf(TrackWatcher.snapshot().first { it.hash == hashB }, picked), startIndex = 1)

        val rounds = java.util.concurrent.atomic.AtomicInteger()
        val two = CountDownLatch(1)
        TrackWatcher.loopIterationHookForTest = { if (rounds.incrementAndGet() == 2) two.countDown() }
        assertTrue(two.await(5, TimeUnit.SECONDS))

        // 「旧曲目不动」= 它没有被当成一次切歌走完整条绑定链：处理记录仍是点选的那首。
        // 没有点歌交接时，这里读到的会是旧曲目（监听把 B 当成「切到了另一首」处理掉了）。
        assertEquals("kugou-$hashC", TrackWatcher.currentHandledForTest(), "宿主换过去之前，旧曲目不能被当成切歌重做")
        assertTrue(fills.isEmpty(), "更不该去补地址：$fills")
    }

    // ------------------------------------------------------------ 补全信息（TDD，2026-12-12）

    /** 接口里搜出来的一首完整曲目。 */
    private fun foundSong(hash: String) = Song(
        fileName = "歌 - 歌手",
        title = "歌",
        singer = "歌手",
        hash = hash,
        durationSec = 245,
        imageUrl = "http://img/{size}/a.jpg",
        fileSize = 1_000_000,
        payType = 0,
        albumName = null,
        albumAudioId = "966846",
        mixSongId = "966846",
    )

    @Test
    fun `恢复的曲目缺上报用的 id：按歌名歌手搜一次补上，补之前不上报也不标跳过`() {
        hostQueue(
            listOf(
                item("kugou-$hashA"),
                item("kugou-$hashB", title = "回る空うさぎ", artist = "日向电工", path = existingFile().absolutePath),
            ),
            1,
        )
        startAndWait { TrackWatcher.snapshot().size == 2 }
        val searches = CopyOnWriteArrayList<String>()
        TrackWatcher.enrichSearchForTest = { keyword ->
            searches += keyword
            listOf(foundSong(hashB))
        }
        val started = CopyOnWriteArrayList<String>()
        val reporter = enableReporting(started)
        TrackWatcher.reportDispatch = { it.run() }

        // 进度开始推进：第一次采样只记基准，第二次才会去喂上报
        TrackWatcher.feedListenReporter(1_000L)
        assertTrue(searches.isEmpty())
        TrackWatcher.feedListenReporter(1_700L)

        assertEquals(listOf("回る空うさぎ 日向电工"), searches, "按队列项里记着的歌名歌手搜")
        assertFalse(
            reporter.reportedOnce("kugou-$hashB"),
            "补全之前不能把它永久标成「跳过」—— 那样补齐之后也不再上报",
        )
        assertEquals("966846", TrackWatcher.snapshot().first { it.hash == hashB }.albumAudioId)
        assertEquals("http://img/{size}/a.jpg", TrackWatcher.snapshot().first { it.hash == hashB }.imageUrl)

        // 补全之后的采样照常上报
        TrackWatcher.feedListenReporter(2_400L)
        assertEquals(listOf("966846"), started, "start 事件带的是补出来的 album_audio_id")
        assertEquals(1, searches.size, "同一首只搜一次")
    }

    @Test
    fun `搜不到同一首时补全失败，之后的采样照旧按跳过处理`() {
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = existingFile().absolutePath)), 1)
        startAndWait { TrackWatcher.snapshot().size == 2 }
        val searches = ArrayList<String>()
        TrackWatcher.enrichSearchForTest = { keyword -> searches += keyword; emptyList() }
        val reporter = enableReporting()
        TrackWatcher.reportDispatch = { it.run() }

        TrackWatcher.feedListenReporter(1_000L)
        TrackWatcher.feedListenReporter(1_700L)
        assertEquals(1, searches.size)
        assertFalse(reporter.reportedOnce("kugou-$hashB"), "搜索还没出结果，不标跳过")

        TrackWatcher.feedListenReporter(2_400L)
        assertEquals(1, searches.size, "同一首只搜一次，不反复打接口")
        assertTrue(reporter.reportedOnce("kugou-$hashB"), "确实补不出来：按原样一次性跳过")
    }

    @Test
    fun `点歌换了队列之后，迟到的补全结果不会覆盖新队列里的那首`() {
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = existingFile().absolutePath)), 1)
        startAndWait { TrackWatcher.snapshot().size == 2 }
        enableReporting()
        // 搜索挂起：补全进行到一半时，用户点歌换了队列
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        TrackWatcher.enrichSearchForTest = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            listOf(foundSong(hashB))
        }
        val feeder = Thread {
            TrackWatcher.reportDispatch = { it.run() }
            TrackWatcher.feedListenReporter(1_000L)
            TrackWatcher.feedListenReporter(1_700L)
        }.apply { isDaemon = true }
        feeder.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS), "补全搜索应当已经开始")

        val fresh = foundSong(hashB).copy(title = "新队列里的那一首", albumAudioId = "111")
        TrackWatcher.updateQueue(listOf(fresh), startIndex = 0)
        release.countDown()
        feeder.join(5_000)

        assertEquals("111", TrackWatcher.snapshot().single().albumAudioId, "新队列登记的曲目不能被恢复队列的补全结果顶掉")
    }

    /**
     * 真机 2026-12-12 21:27:22（会话 #66）：「已为恢复的曲目补全信息「帝国少女」」和
     * 「播放历史上报跳过（无有效 mixsongid，本会话不再尝试）」出现在同一毫秒 —— 补全刚做完，这首就被永久标成不上报。
     *
     * 成因：补全任务和上报任务排在同一条单线程上。补全在途时到来的采样看到「已不在待补名单里」，
     * 就按当时还是空的 id 排了一个上报任务在后面；它轮到时把这首标成跳过。
     */
    @Test
    fun `补全还在途时到来的采样不会把这首歌永久标成跳过`() {
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB", path = existingFile().absolutePath)), 1)
        startAndWait { TrackWatcher.snapshot().size == 2 }
        val started = CopyOnWriteArrayList<String>()
        val reporter = enableReporting(started)
        // 搜得到同一首（不设桩的话会去真的起边车搜，单测里起不来，补全就以失败告终）
        TrackWatcher.enrichSearchForTest = { listOf(foundSong(hashB)) }
        // 上报线程是一条先进先出的队列，什么时候跑由本用例决定（真机上补全任务排在前、采样排在后）
        val queued = CopyOnWriteArrayList<Runnable>()
        TrackWatcher.reportDispatch = { queued += it }

        TrackWatcher.feedListenReporter(1_000L)
        TrackWatcher.feedListenReporter(1_700L)
        assertEquals(1, queued.size, "这一拍安排的是补全")

        // 补全还没跑（在途）：这一拍不能排任何上报任务
        TrackWatcher.feedListenReporter(2_400L)
        assertEquals(1, queued.size, "补全在途时的采样带着的还是空 id，排进去只会落进「跳过」分支")
        queued.removeAt(0).run()
        assertFalse(reporter.reportedOnce("kugou-$hashB"), "补全做完了，不能被标成跳过")
        assertTrue(queued.isEmpty())

        // 之后进度继续走：照常上报
        TrackWatcher.feedListenReporter(3_100L)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("966846"), started, "start 事件带的是补出来的 album_audio_id")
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
}
