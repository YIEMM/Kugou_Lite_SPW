package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PlaybackBridge] 换宿主队列的几条路，对着「方法形状与宿主一致」的假控制器走一遍
 * （2026-12-12，交接文档三轮 X2 / F1 / F3）。
 *
 * 判定各有各的用例（[QueueSyncPolicyTest]、[QueueResumePolicyTest]、[QueueRebuildResumeTest]）；
 * 这里验证的是**接线**：桥接层确实按判定发了命令，发给了宿主的哪个方法，有没有多调一个 `prepare()`。
 *
 * ## 线上日志里的证据
 *
 * - 详情页「加载第 N 页」在歌中途重建队列 4 次（位置 298.5 秒、13.5 秒、4.2 秒 ×2）：
 *   正在播的歌从 0 重来，之后 `isPlaying=false` 持续 2–9 秒，直到用户自己点别的歌或重新点播放；
 * - `removeFromQueue`「重建 + prepare」之后：`isPlaying=false position=0ms` 一停 6 秒、
 *   `position=8ms` 一停 3 秒以上 —— 刚点的歌被按停在开头。
 *
 * 真宿主的类不在单测 classpath 上，所以用 [PlaybackBridge.controllerForTest] 顶替控制器。
 */
class PlaybackBridgeHostQueueTest {

    /** 交给假控制器的队列项：宿主按 id 认队列项，这里只要打印得出 id。 */
    private class Item(val id: String) {
        override fun toString(): String = id
    }

    /** 「宿主队列状态」里的条目：监听靠 `PiscesMediaItem` 的 toString 模板认 id。 */
    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private fun song(hash: String) = Song(
        fileName = "歌 $hash", title = "歌 $hash", singer = "歌手", hash = hash,
        durationSec = 180, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    private val a = song("A")
    private val b = song("B")
    private val c = song("C")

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
        PlaybackBridge.resetHostSeamsForTest()
        PlaybackBridge.clearRegisteredPathsForTest()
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
        PlaybackBridge.resetHostSeamsForTest()
        PlaybackBridge.clearRegisteredPathsForTest()
    }

    /** 把桥接到假控制器上；建队列项、查缓存、后台补齐换成不碰磁盘与网络的桩。 */
    private fun host(ctrl: Any, playing: Boolean = true) {
        PlaybackBridge.controllerForTest = ctrl
        PlaybackBridge.mediaItemFactoryForTest = { _, id, _ -> Item(id) }
        PlaybackBridge.cachedPathForTest = { null }
        PlaybackBridge.queueFillForTest = { _, _ -> }
        PlaybackBridge.hostPlayingForTest = { playing }
    }

    /** 「宿主」当前停在这条队列的第 [index] 项上。 */
    private fun hostQueue(index: Int, ids: List<String> = listOf("A", "B", "C")) {
        val items = ids.map {
            FakeItem("PiscesMediaItem(id='kugou-$it', title='歌', artist='歌手', album='', albumArtist='', path='')")
        }
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    /** 「当前曲目播到 [positionMs]，宿主队列后面有没有下一首」——追加时判定同步时机用。 */
    private fun playingAt(positionMs: Long?, hostHasNext: Boolean?) {
        TrackWatcher.sampledPositionForTest = { positionMs }
        TrackWatcher.hostHasNextForTest = { hostHasNext }
    }

    private fun await(what: String, latch: CountDownLatch) {
        assertTrue(latch.await(5, TimeUnit.SECONDS), "等待超时：$what")
    }

    // ------------------------------------------------------------------ X2：追加不再把歌打回开头

    @Test
    fun `播到一半、宿主后面没歌了：现在就重建，seek 回原位置并起播，不调 prepare`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        playingAt(positionMs = 320_163L, hostHasNext = false)

        assertTrue(PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null }))

        assertEquals(listOf("set:3:1", "seek:320163", "play"), ctrl.calls, "重建之后要把现场补回去；prepare 等于 seek(0)，不能调")
    }

    @Test
    fun `刚起播时现在重建：只起播，不 seek`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 1)
        playingAt(positionMs = 500L, hostHasNext = false)

        PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null })

        assertEquals(listOf("set:3:1", "play"), ctrl.calls)
    }

    @Test
    fun `原来暂停着的歌被重建：只 seek 回去，不能替用户放歌`() {
        val ctrl = FakeHostController()
        host(ctrl, playing = false)
        hostQueue(index = 1)
        playingAt(positionMs = 30_000L, hostHasNext = false)

        PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null })

        assertEquals(listOf("set:3:1", "seek:30000"), ctrl.calls)
    }

    @Test
    fun `切歌时同步登记的追加：按登记的队列重建，新歌从头播`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b))
        playingAt(positionMs = 30_000L, hostHasNext = true)
        assertTrue(PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null }))

        // 切歌那一刻。采样还停在上一首的 30 秒：新歌刚开始，不能拿它去 seek
        hostQueue(index = 0)
        assertTrue(PlaybackBridge.applyPendingQueueSync("kugou-A"))

        assertEquals(listOf("set:2:0", "play"), ctrl.calls, "按登记队列重建；没有进度可恢复，只保证接着播")
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `重建后位置没回去：复查时再 seek 一次；已切到别的歌就不碰它`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        val rechecks = CopyOnWriteArrayList<Pair<Long, Runnable>>()
        PlaybackBridge.scheduleForTest = { delayMs, task -> rechecks += delayMs to task }
        playingAt(positionMs = 320_163L, hostHasNext = false)
        PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null })
        assertEquals(QueueRebuildResume.RECHECK_DELAYS_MS.toList(), rechecks.map { it.first })

        // 真机 17:29:03：重建后位置回到几百毫秒，没在播
        TrackWatcher.sampledPositionForTest = { 467L }
        PlaybackBridge.hostPlayingForTest = { false }
        rechecks.first().second.run()
        val expected = listOf("set:3:1", "seek:320163", "play", "seek:320163", "play")
        assertEquals(expected, ctrl.calls)

        // 复查还没跑完，用户切到了别的歌：剩下的复查不能把它 seek 走
        hostQueue(index = 0)
        rechecks.drop(1).forEach { it.second.run() }
        assertEquals(expected, ctrl.calls)
    }

    @Test
    fun `调用方给的当前曲目已经过时：以监听此刻读到的为准`() {
        val ctrl = FakeHostController()
        host(ctrl)
        // 调用方读到「当前是 B」之后、调过来之前，宿主已经切到了 A
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 0)
        playingAt(positionMs = 500L, hostHasNext = false)

        PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null })

        assertEquals(listOf("set:3:0", "play"), ctrl.calls, "按过时的那一首重建，宿主会跳回上一首")
    }

    @Test
    fun `监听停止时登记的追加作废`() {
        host(FakeHostController())
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b))
        playingAt(positionMs = 30_000L, hostHasNext = true)
        assertTrue(PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null }))

        WatcherTestSupport.stopIdle()

        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest(), "监听都停了，不会再有「切歌那一刻」")
    }

    // ------------------------------------------------------------------ F1：剔除不再把当前曲目按停

    @Test
    fun `剔除不可播曲目：宿主能增量删除时只摘掉这几项，正在播的不受影响`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        playingAt(positionMs = 996L, hostHasNext = null)

        PlaybackBridge.removeFromQueue(ctrl, listOf(c))

        assertEquals(listOf("remove:kugou-C"), ctrl.calls, "不重建、不 prepare —— 重建会重载当前曲目，prepare 会把它按停")
        assertEquals(listOf("A", "B"), TrackWatcher.snapshot().map { it.hash }, "登记的队列同步剔除")
    }

    @Test
    fun `旧宿主没有增量删除：回退整体重建，把现场补回去，不调 prepare`() {
        val ctrl = LegacyHostController()
        host(ctrl)
        // 先把句柄解析出来：下面的「不调 prepare」才是对这个假宿主真的 prepare() 说的
        assertTrue(PlaybackBridge.resolveControllerForTest(), "前提：从这个假宿主上解析出了 prepare()/play() 的句柄")
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        playingAt(positionMs = 30_000L, hostHasNext = null)

        PlaybackBridge.removeFromQueue(ctrl, listOf(c))

        assertEquals(listOf("set:2:0", "play"), ctrl.calls, "旧宿主没有 seekTo，至少保证原来在播的重新起播")
    }

    @Test
    fun `增量删除抛异常后回退重建：句柄指向宿主真的 prepare，也不调它`() {
        val ctrl = ThrowingRemoveHostController()
        host(ctrl)
        assertTrue(PlaybackBridge.resolveControllerForTest(), "前提：从这个假宿主上解析出了 prepare()/play() 的句柄")
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        playingAt(positionMs = 30_000L, hostHasNext = null)

        PlaybackBridge.removeFromQueue(ctrl, listOf(c))

        assertEquals(listOf("set:2:0", "seek:30000", "play"), ctrl.calls, "prepare 等于 seek(0)：调了它，歌就被按停在开头")
    }

    @Test
    fun `宿主的增量删除抛异常：回退整体重建并恢复现场`() {
        val ctrl = BrokenRemoveHostController()
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        playingAt(positionMs = 30_000L, hostHasNext = null)

        PlaybackBridge.removeFromQueue(ctrl, listOf(c))

        assertEquals(listOf("set:2:0", "seek:30000", "play"), ctrl.calls)
    }

    @Test
    fun `回退重建时原来暂停的：只 seek 不起播`() {
        val ctrl = BrokenRemoveHostController()
        host(ctrl, playing = false)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        playingAt(positionMs = 30_000L, hostHasNext = null)

        PlaybackBridge.removeFromQueue(ctrl, listOf(c))

        assertEquals(listOf("set:2:0", "seek:30000"), ctrl.calls)
    }

    @Test
    fun `读不到当前曲目：只重建，不乱动播放`() {
        val ctrl = BrokenRemoveHostController()
        host(ctrl)
        // 宿主队列状态读不到（桩没设）
        TrackWatcher.updateQueue(listOf(a, b, c))

        PlaybackBridge.removeFromQueue(ctrl, listOf(c))

        assertEquals(listOf("set:2:0"), ctrl.calls)
    }

    @Test
    fun `旧宿主回退重建且剔除当前曲目：从原队列下一首存活曲目开始`() {
        val ctrl = LegacyHostController()
        host(ctrl)
        assertTrue(PlaybackBridge.resolveControllerForTest())
        hostQueue(index = 1) // 当前在 B
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        playingAt(positionMs = 30_000L, hostHasNext = null)

        PlaybackBridge.removeFromQueue(ctrl, listOf(b))

        assertEquals(listOf("set:2:1", "play"), ctrl.calls, "剔除 B 后应从下一首 C（新列表下标 1）开始，不能回落到队首 A")
        assertEquals(listOf("A", "C"), TrackWatcher.snapshot().map { it.hash })
    }

    @Test
    fun `宿主增量删除与重建都不可用：不先扣掉本地登记队列`() {
        val ctrl = NoSetQueueHostController() // 无 removeMediaItems、无 setPlaybackQueue
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        playingAt(positionMs = 996L, hostHasNext = null)

        PlaybackBridge.removeFromQueue(ctrl, listOf(c))

        assertEquals(listOf("A", "B", "C"), TrackWatcher.snapshot().map { it.hash }, "宿主没有确认移除时，登记队列必须保持原样")
        assertTrue(ctrl.calls.isEmpty(), "没有宿主动作被成功调用，实际=${ctrl.calls}")
    }

    // -------------------------------------------------- 切歌同步与停用不原子（四轮，P1 复查 6.1）


    @Test
    fun `切歌同步登记的追加：动宿主之前监听停了，就不再重建宿主队列`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b))
        playingAt(positionMs = 30_000L, hostHasNext = true)
        assertTrue(PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-B", resolveStream = { null }))
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest(), "前提：追加登记着，等切歌再同步")

        // 领完令牌、还没碰宿主：这一下插件被停用（stop 会清登记、把队列代际往前拨）
        PlaybackBridge.beforeRebuildForTest = { WatcherTestSupport.stopIdle() }

        assertFalse(PlaybackBridge.applyPendingQueueSync("kugou-A"))
        assertEquals(emptyList(), ctrl.calls, "监听都停了，旧会话的那一轮不许再替它重建宿主队列")
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest(), "队列已经换过，作废的追加不再登记回去")
    }

    @Test
    fun `宿主队列刚重建完监听就停了：补地址线程一睁眼就发现自己过期，什么都不登记`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        // 走真实的补齐线程，只把「补单独一首」换成桩
        PlaybackBridge.queueFillForTest = null
        val finished = CountDownLatch(1)
        val fills = CopyOnWriteArrayList<String>()
        PlaybackBridge.fillEntryForTest = { s ->
            fills += s.hash
            QueueFillEntry.Result.Filled("D:\\cache\\${s.hash}.mp3")
        }
        PlaybackBridge.fillFinishedForTest = { finished.countDown() }
        // 队列已经交给宿主、复查任务正在排队的这一刻，插件被停用
        PlaybackBridge.scheduleForTest = { _, _ -> WatcherTestSupport.stopIdle() }
        playingAt(positionMs = 500L, hostHasNext = false)

        assertTrue(PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-A", resolveStream = { null }))
        await("补齐线程结束", finished)

        assertEquals(listOf("set:3:0", "play"), ctrl.calls, "前提：重建发生在停用之前，是合法的")
        assertEquals(1, fills.size, "发现队列换了就停手，剩下的不再取流")
        assertNull(PlaybackBridge.registeredPathForTest("kugou-B"), "监听都停了，旧队列的补齐结果不许登记")
        assertNull(PlaybackBridge.registeredPathForTest("kugou-C"))
    }

    // ------------------------------------------------------------------ F3：旧队列的补地址线程不碰新队列

    /** 让补齐线程停在「补第一首」上：到了发信号，等放行。 */
    private class FillGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        fun hold() {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                // 这个线程不被谁中断；真被中断也照常往下走，断言自会说明
            }
        }
    }

    @Test
    fun `补地址的途中队列被换掉：补完的结果不登记到新队列上，后面的也不再补`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        // 走真实的补齐线程，只把「补单独一首」换成受控的桩
        PlaybackBridge.queueFillForTest = null
        val gate = FillGate()
        val finished = CountDownLatch(1)
        val fills = CopyOnWriteArrayList<String>()
        PlaybackBridge.fillEntryForTest = { s ->
            fills += s.hash
            gate.hold()
            QueueFillEntry.Result.Filled("D:\\cache\\${s.hash}.mp3")
        }
        PlaybackBridge.fillFinishedForTest = { finished.countDown() }
        playingAt(positionMs = 500L, hostHasNext = false)
        PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-A", resolveStream = { null })
        await("补齐开始", gate.entered)

        // 这期间用户重新点了同一个歌单：整条队列换了，曲目还是那几首
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 2)
        gate.release.countDown()
        await("补齐线程结束", finished)

        assertNull(PlaybackBridge.registeredPathForTest("kugou-B"), "旧队列的补齐结果不能算作新队列下发的地址")
        assertNull(PlaybackBridge.registeredPathForTest("kugou-C"))
        assertEquals(1, fills.size, "发现队列换了就停手，剩下的不再取流")
    }

    @Test
    fun `队列没换的时候补齐结果照常登记`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        PlaybackBridge.queueFillForTest = null
        val finished = CountDownLatch(1)
        PlaybackBridge.fillEntryForTest = { s -> QueueFillEntry.Result.Filled("D:\\cache\\${s.hash}.mp3") }
        PlaybackBridge.fillFinishedForTest = { finished.countDown() }
        playingAt(positionMs = 500L, hostHasNext = false)
        PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-A", resolveStream = { null })
        await("补齐线程结束", finished)

        assertEquals("D:\\cache\\B.mp3", PlaybackBridge.registeredPathForTest("kugou-B"))
        assertEquals("D:\\cache\\C.mp3", PlaybackBridge.registeredPathForTest("kugou-C"))
    }

    @Test
    fun `补完到最后要剔除的时候队列被换掉：不从新队列里剔除`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        PlaybackBridge.queueFillForTest = null
        PlaybackBridge.fillEntryForTest = { _ -> QueueFillEntry.Result.Dead("该曲目需要酷狗会员") }
        // 补都补完了、正要剔除：这一刻队列换了（最后一首核对过之后、剔除之前的那一下）
        val gate = FillGate()
        val finished = CountDownLatch(1)
        PlaybackBridge.beforeEvictForTest = { gate.hold() }
        PlaybackBridge.fillFinishedForTest = { finished.countDown() }
        playingAt(positionMs = 500L, hostHasNext = false)
        PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-A", resolveStream = { null })
        await("补齐做完、正要剔除", gate.entered)
        val before = ctrl.calls.toList()

        // 用户重新点了同一个歌单：整条队列换了，曲目还是那几首
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 2)
        gate.release.countDown()
        await("补齐线程结束", finished)

        assertEquals(listOf("A", "B", "C"), TrackWatcher.snapshot().map { it.hash }, "新队列里这几首是接口给的完整曲目，不能被旧队列的判定剔掉")
        assertEquals(before, ctrl.calls, "宿主队列也不能动")
    }

    @Test
    fun `队列没换的时候，不可播的照常从宿主队列里摘掉`() {
        val ctrl = FakeHostController()
        host(ctrl)
        hostQueue(index = 0)
        TrackWatcher.updateQueue(listOf(a, b, c))
        PlaybackBridge.queueFillForTest = null
        val finished = CountDownLatch(1)
        PlaybackBridge.fillEntryForTest = { s ->
            if (s == c) QueueFillEntry.Result.Dead("该曲目需要酷狗会员") else QueueFillEntry.Result.Filled("D:\\cache\\${s.hash}.mp3")
        }
        PlaybackBridge.fillFinishedForTest = { finished.countDown() }
        playingAt(positionMs = 500L, hostHasNext = false)
        val afterRebuild = PlaybackBridge.appendToQueue(listOf(a, b, c), currentTrackId = "kugou-A", resolveStream = { null })
        await("补齐线程结束", finished)
        assertTrue(afterRebuild)

        assertEquals("remove:kugou-C", ctrl.calls.last(), "剔除走的是增量删除")
        assertEquals(listOf("A", "B"), TrackWatcher.snapshot().map { it.hash })
    }
}
