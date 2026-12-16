package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 点歌流程「把歌交给宿主 → 登记队列」之间的空档（TDD，2026-12-12，交接文档 HANDOFF-bugfix §4）。
 *
 * ## 缺陷本体
 *
 * 点歌流程是「取流 → 下载 → 建宿主队列 → 登记队列」。建队那一步宿主就换到了点选的歌，
 * 而登记是下一步才做的。中间这几毫秒里切歌监听若恰好轮询到，读到的当前曲目就是点选的那首：
 *
 * - 它恰好在**旧**登记的队列里（同一个歌单里换歌，最常见）：被当成「切到了另一首」，
 *   走完整条绑定链 —— 更新队列项（打断刚开始的播放）、补 play、延迟补 play。用户听到的
 *   就是「点歌后卡一下 / 从头再来一下」；
 * - 它不在旧队列里：记一条「切到未知曲目」的告警（无害，但是假告警）。
 *
 * `TrackWatcher.updateQueue` 的注释早就写过这件事（「监听启动后如果又对同一首重做一遍，
 * 就会在播放开始约 1 秒内触发一次整文件重写」），当时的解法是登记时把起始曲目预标成
 * 「已处理」—— 可那只管得住登记**之后**，管不住建队到登记之间的空档。
 *
 * 怎么测：与 [TrackWatcherTakeoverTest] 同一套桩（宿主队列状态、读当前曲目），不需要宿主类。
 */
class TrackWatcherPickWindowTest {

    private class FakeQueueState(val items: List<Any>, val index: Int)
    private class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashA = "8A1516CDE6354A097E7F5393BCC4F13C"
    private val hashB = "4787B1D00DAF2B4B60DBA61270D20D20"

    private var savedReporter: ListenReporter? = null
    private var savedUploader: PlayHistoryUploader? = null
    private var tmpFile: File? = null

    @BeforeTest
    fun setUp() {
        TrackWatcher.loopIterationHookForTest = null
        WatcherTestSupport.stopIdle()
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        savedReporter = TrackWatcher.listenReporterForTest
        savedUploader = TrackWatcher.playHistoryUploaderForTest
        TrackWatcher.listenReporterForTest = null
        TrackWatcher.playHistoryUploaderForTest = null
        PlaybackBridge.clearRegisteredPathsForTest()
    }

    @AfterTest
    fun tearDown() {
        TrackWatcher.loopIterationHookForTest = null
        WatcherTestSupport.stopIdle()
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        TrackWatcher.listenReporterForTest = savedReporter
        TrackWatcher.playHistoryUploaderForTest = savedUploader
        PlaybackBridge.clearRegisteredPathsForTest()
        tmpFile?.delete()
    }

    private fun item(id: String, path: String = "") = FakeItem(
        "PiscesMediaItem(id='$id', title='歌 $id', artist='歌手', album='', albumArtist='', path='$path')",
    )

    private fun song(hash: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    private val a = "kugou-$hashA"
    private val b = "kugou-$hashB"

    /** 让「宿主」报告这条队列，当前下标为 [index]。 */
    private fun hostQueue(items: List<Any>, index: Int) {
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    /** 跑满 [rounds] 轮轮询（等到第 rounds + 1 轮开始，前 rounds 轮一定已经处理完）。 */
    private fun runRounds(rounds: Int) {
        val seen = AtomicInteger()
        val done = CountDownLatch(1)
        TrackWatcher.loopIterationHookForTest = { if (seen.incrementAndGet() > rounds) done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS), "轮询没有继续跑")
    }

    /**
     * 让轮询线程停在**下一轮的开头**（钩子里），返回放行的函数。
     *
     * 停住期间测试线程再改宿主队列、按守卫，就不会跟轮询抢时间。不这么做的话，「宿主已换、
     * 守卫还没按上」的空档真的会被轮询撞上：这一批变异验证里就偶发过一次
     * （M4b 那一轮，与本变异无关，记录成 `[B, B, B]` 而不是 `[A, B, B]`）。
     */
    private fun parkNextRound(): () -> Unit {
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        TrackWatcher.loopIterationHookForTest = {
            parked.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        assertTrue(parked.await(5, TimeUnit.SECONDS), "轮询没有继续跑")
        return { release.countDown() }
    }

    /**
     * 场景：登记队列 [A, B]，宿主在 A。用户在**同一个歌单**里点了 B —— 建队之后宿主换到 B，
     * 但点歌流程还没登记。[pickBlock] 拿到的是放行函数：调它轮询才继续。
     * 返回之后监听把谁记成「处理过的曲目」。
     */
    private fun handledAfterHostSwitchedToB(pickBlock: ((resume: () -> Unit) -> Unit)): String? {
        val items = listOf(item(a, path = File.createTempFile("kugou-pick", ".mp3").also { tmpFile = it }.absolutePath), item(b))
        hostQueue(items, 0)
        TrackWatcher.updateQueue(listOf(song(hashA), song(hashB)), startIndex = 0)
        TrackWatcher.start()
        runRounds(1)

        val resume = parkNextRound()
        // 点歌流程走到了「建宿主队列」：宿主已经换到 B（轮询正停在下一轮开头）
        hostQueue(items, 1)
        pickBlock(resume)
        return TrackWatcher.currentHandledForTest()
    }

    @Test
    fun `没有点歌守卫时_点选的那首会被当成切歌重做一遍`() {
        // 这条是「缺陷确实存在」的对照：不守卫的话，监听把 B 当成一次切歌处理掉了
        val handled = handledAfterHostSwitchedToB { resume ->
            resume()
            runRounds(2)
        }

        assertEquals(b, handled, "不守卫时监听会把点选的那首记成「刚处理过的切歌」")
    }

    @Test
    fun `点歌流程把歌交给宿主之后、登记之前，监听不碰点选的那首`() {
        var registered: String? = null
        val handled = handledAfterHostSwitchedToB { resume ->
            TrackWatcher.duringPick(b) {
                resume()
                runRounds(2)
                assertEquals(a, TrackWatcher.currentHandledForTest(), "登记之前不能被当成切歌")
                // 点歌流程的最后一步：登记新队列（起始曲目预标成已处理）
                TrackWatcher.updateQueue(listOf(song(hashA), song(hashB)), startIndex = 1)
                registered = TrackWatcher.currentHandledForTest()
            }
        }

        assertEquals(b, registered)
        assertEquals(b, handled, "登记之后处理记录就是点选的那首，下一轮按「同一曲目」正常早退")
    }

    @Test
    fun `点歌流程中途抛异常时守卫也会撤掉，不会一直按着`() {
        val items = listOf(item(a), item(b))
        hostQueue(items, 0)
        TrackWatcher.updateQueue(listOf(song(hashA), song(hashB)), startIndex = 0)
        TrackWatcher.start()
        runRounds(1)

        hostQueue(items, 1)
        runCatching {
            TrackWatcher.duringPick(b) { throw IllegalStateException("建队失败") }
        }

        // 守卫撤掉之后，B 照常被当成切歌处理（点歌失败了，监听得自己接管）
        runRounds(2)
        assertEquals(b, TrackWatcher.currentHandledForTest())
    }

    @Test
    fun `守卫只管点选的那首，别的曲目照常处理`() {
        // 点的是 B，但宿主此刻切到了别的歌（比如用户手快又点了一下下一首）
        val items = listOf(item(a), item(b))
        hostQueue(items, 0)
        TrackWatcher.updateQueue(listOf(song(hashA), song(hashB)), startIndex = 0)
        TrackWatcher.start()
        runRounds(1)

        // 每轮开头记下「此刻的处理记录」。第一轮先停住：等宿主换到 B、守卫按住 A 之后再放行，
        // 所以记到的第一项一定是 A（那一轮还没处理），第二项起一定是 B（那一轮已经处理完）。
        val seen = CopyOnWriteArrayList<String>()
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val n = AtomicInteger()
        TrackWatcher.loopIterationHookForTest = {
            if (n.incrementAndGet() == 1) {
                parked.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            seen += TrackWatcher.currentHandledForTest() ?: ""
            if (n.get() > 2) done.countDown()
        }
        assertTrue(parked.await(5, TimeUnit.SECONDS), "轮询没有继续跑")

        hostQueue(items, 1)
        TrackWatcher.duringPick(a) {
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "轮询没有继续跑")
        }

        assertEquals(listOf(a, b, b), seen, "宿主已经换到 B，而按住的是 A：B 照常被当成切歌处理")
    }

    @Test
    fun `两个点歌流程交错退出时守卫不会留下没人撤的旧值`() {
        // 先后点了两首不同的歌（防抖只拦同一首），两个流程的空档叠在一起：
        // 流程 1 按住 A → 流程 2 按住 B → 流程 1 先结束 → 流程 2 后结束。
        val items = listOf(item(a), item(b))
        hostQueue(items, 1)
        TrackWatcher.updateQueue(listOf(song(hashA), song(hashB)), startIndex = 1)
        TrackWatcher.start()
        runRounds(1)

        val started1 = CountDownLatch(1)
        val started2 = CountDownLatch(1)
        val release1 = CountDownLatch(1)
        val release2 = CountDownLatch(1)
        val flow1 = Thread {
            TrackWatcher.duringPick(a) {
                started1.countDown()
                release1.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        val flow2 = Thread {
            TrackWatcher.duringPick(b) {
                started2.countDown()
                release2.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        flow1.start()
        assertTrue(started1.await(5, TimeUnit.SECONDS))
        flow2.start()
        assertTrue(started2.await(5, TimeUnit.SECONDS))
        release1.countDown()
        flow1.join(5_000)
        release2.countDown()
        flow2.join(5_000)

        // 两个流程都结束了：宿主切到 A 时必须照常处理（守卫若残留了 A，这首就永远没人补音源）
        hostQueue(items, 0)
        runRounds(2)
        assertEquals(a, TrackWatcher.currentHandledForTest(), "流程都结束了，A 不能还被按着")
    }
}
