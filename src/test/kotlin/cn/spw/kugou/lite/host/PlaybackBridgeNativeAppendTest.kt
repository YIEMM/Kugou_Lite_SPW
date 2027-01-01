package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.ui.FmContinuation
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 追加歌曲时走宿主自己的「加到队尾」（`addToPlayNext(AtQueueEnd, 曲目…)`），不再整条重建
 * （2026-12-13，四轮）。
 *
 * ## 为什么要这样
 *
 * `setPlaybackQueue(List, int)` 是整体替换：只要重建，正在播的歌就从 0 秒重来（见 [QueueSyncPolicy]）。
 * 上一轮做的「播开了就等下次切歌再重建」只是权宜 —— 重建那一刻新歌往往已经出声了。
 * 宿主 1.20.0 自己就有加到队尾的入口（`javap` 核对，见 [HostQueueOps.appendToQueueEnd]）：
 * 不动当前下标、不重载播放器，只发布一次队列状态；队列原本是空的才会起播。
 *
 * ## 这里验证的是接线
 *
 * - 开关开着、宿主有这个能力：直接交给宿主，不 `setPlaybackQueue`、不 seek、不碰 play；
 * - 宿主的命令是**异步**生效的，所以发出之后要有界地读回核对（见 [QueueNativeAppend]）；
 * - 核对不到才退回原来的办法（立刻重建 / 登记到下次切歌），且**不重复追加**；
 * - 核对期间队列换了（用户点歌、监听停止）就不再补同步；
 * - 之前登记、还没同步的追加，随原生追加生效一起算数；
 * - 原生追加不换队列：队列代际不变。
 *
 * 假控制器照真宿主的样子写：`addToPlayNext` 返回时队列**还没变**，另一条线程晚一点才加进去。
 */
class PlaybackBridgeNativeAppendTest {

    /** 交给假控制器的队列项：宿主按 id 认队列项，这里只要打印得出 id。 */
    private class Item(val id: String) {
        override fun toString(): String = id
    }

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    /** 「宿主」当前停在这条队列的第 [index] 项上（传不带前缀的短 id）。 */
    private fun FakeHostQueue.contains(vararg shortIds: String) {
        ids = shortIds.map { "kugou-$it" }
    }

    /** 原生追加生效之后桥接层会去补新歌的地址：用它当「已确认生效」的信号。 */
    private lateinit var filled: CountDownLatch

    private fun song(hash: String) = Song(
        fileName = "歌 $hash", title = "歌 $hash", singer = "歌手", hash = hash,
        durationSec = 180, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    private val a = song("A")
    private val b = song("B")
    private val c = song("C")
    private val d = song("D")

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
        PlaybackBridge.nativeAppendEnabled = true
        filled = CountDownLatch(1)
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
        PlaybackBridge.nativeAppendEnabled = true
    }

    /** 把桥接到假控制器与假宿主队列上；建队列项、查缓存、后台补齐换成不碰磁盘与网络的桩。 */
    private fun host(ctrl: Any, queue: FakeHostQueue) {
        PlaybackBridge.controllerForTest = ctrl
        PlaybackBridge.mediaItemFactoryForTest = { _, id, _ -> Item(id) }
        PlaybackBridge.cachedPathForTest = { null }
        PlaybackBridge.queueFillForTest = { _, _ -> filled.countDown() }
        PlaybackBridge.hostPlayingForTest = { true }
        // 「读回宿主队列」与切歌监听读的是同一个假队列
        PlaybackBridge.hostQueueIdsForTest = { queue.ids }
        TrackWatcher.queueStateOverrideForTest = {
            val items = queue.ids.map { id ->
                FakeItem("PiscesMediaItem(id='$id', title='歌', artist='歌手', album='', albumArtist='', path='')")
            }
            Pair<List<*>?, Any>(items, FakeQueueState(items, queue.index))
        }
    }

    /** 「当前曲目播到 [positionMs]，宿主队列后面有没有下一首」——退回旧路径时判定同步时机用。 */
    private fun playingAt(positionMs: Long?, hostHasNext: Boolean?) {
        TrackWatcher.sampledPositionForTest = { positionMs }
        TrackWatcher.hostHasNextForTest = { hostHasNext }
    }

    private fun append(songs: List<Song>, current: String = "kugou-B") =
        PlaybackBridge.appendToQueue(songs, currentTrackId = current, resolveStream = { null })

    private fun await(what: String, latch: CountDownLatch) {
        assertTrue(latch.await(5, TimeUnit.SECONDS), "等待超时：$what")
    }

    /** 核对改成由用例排着跑：按排上的先后把任务一个个跑掉（跑的过程中又排上的也跑）。 */
    private fun drain(scheduled: List<Pair<Long, Runnable>>) {
        var i = 0
        while (i < scheduled.size) {
            scheduled[i].second.run()
            i++
        }
    }

    // ------------------------------------------------------------------ 首选路径：交给宿主，不重建

    @Test
    fun `播到一半追加：交给宿主加到队尾，不重建、不 seek、不碰 play`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        // 真机 17:29:03 那次：播到 298.5 秒时详情页「加载第 N 页」
        playingAt(positionMs = 298_500L, hostHasNext = true)

        assertTrue(append(listOf(a, b, c, d)))

        await("原生追加生效", filled)
        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "只在队尾加一首；set / seek / play 一个都不该有")
        assertEquals(listOf("A", "B", "C", "D"), queue.ids.map { it.removePrefix("kugou-") }, "宿主队列的队尾多出了新歌")
        assertEquals(1, queue.index, "当前下标不动")
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest(), "宿主已经收进去了，不需要再等切歌同步")
    }

    @Test
    fun `刚起播时追加也走原生：不再为了追加把刚出声的歌重载一遍`() {
        val queue = FakeHostQueue().apply { contains("A", "B"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        playingAt(positionMs = 500L, hostHasNext = false)

        assertTrue(append(listOf(a, b, c)))

        await("原生追加生效", filled)
        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "以前这里是「现在重建 + play」，歌从头再来")
    }

    @Test
    fun `已经在宿主队列里的歌不重复交给宿主（宿主按 id 认，重复的会被挪到队尾）`() {
        // 宿主里三首的顺序和列表不一样（用户拖动过）
        val queue = FakeHostQueue().apply { contains("A", "C", "B"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        playingAt(positionMs = 30_000L, hostHasNext = true)

        assertTrue(append(listOf(a, b, c, d)))

        await("原生追加生效", filled)
        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "只交宿主队列里没有的那一首")
        assertEquals(listOf("kugou-A", "kugou-C", "kugou-B", "kugou-D"), queue.ids, "宿主队列里原有的歌原地不动")
    }

    @Test
    fun `要追加的歌宿主队列里都已经有：不重建也不登记`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        playingAt(positionMs = 30_000L, hostHasNext = true)

        assertTrue(append(listOf(a, b, c)))

        assertEquals(emptyList(), ctrl.calls, "三首宿主队列里都有了：什么都不用交")
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `原生追加不换队列：队列代际不变`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        val epochBefore = PlaybackBridge.queueEpochForTest()
        playingAt(positionMs = 30_000L, hostHasNext = true)

        append(listOf(a, b, c, d))
        await("原生追加生效", filled)

        assertEquals(epochBefore, PlaybackBridge.queueEpochForTest(), "原生追加只是在原队列后面加歌，之前派出去的补地址令牌不该作废")
        // 对照：真的换了队列，代际才往前走
        TrackWatcher.updateQueue(listOf(a, b, c, d), startIndex = 1)
        assertNotEquals(epochBefore, PlaybackBridge.queueEpochForTest())
    }

    @Test
    fun `之前登记、还没同步的追加：随原生追加一起生效，登记清掉`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        playingAt(positionMs = 30_000L, hostHasNext = true)
        // 第一次：宿主还没解析出能力时走的老办法 —— 播开了，先登记
        PlaybackBridge.nativeAppendEnabled = false
        assertTrue(append(listOf(a, b, c, d)))
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest())
        PlaybackBridge.nativeAppendEnabled = true

        // 第二次（比如又翻了一页）：宿主队列里缺的还是那一首，原生补上
        assertTrue(append(listOf(a, b, c, d)))

        await("原生追加生效", filled)
        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls)
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest(), "宿主队列已经有了，不必再等切歌重建")
    }

    // ------------------------------------------------------------------ FM 续流与详情页翻页：不再重建

    @Test
    fun `FM 续流走原生追加：新歌刚出声就续下一批，不再触发队列重建`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        // 续拉发生在切歌处理里：新歌已出声约 1 秒
        playingAt(positionMs = 1_000L, hostHasNext = true)
        val fm = FmContinuation(
            loadBatch = { listOf(d) },
            snapshot = { TrackWatcher.snapshot() },
            currentTrackId = { TrackWatcher.currentTrackId() },
        )

        assertEquals(listOf(d), fm.extend())

        // FM 续播走 silent = true：跳过原生队尾弹窗，也绝不重建队列；宿主后面还有歌时登记为下次切歌同步
        assertEquals(emptyList(), ctrl.calls, "静默续播不弹原生队尾提示，也不触发 set / play 队列重建")
        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest(), "宿主后面还有歌，应登记等下次切歌同步")
        assertEquals(listOf("A", "B", "C", "D"), TrackWatcher.snapshot().map { it.hash })
    }

    @Test
    fun `详情页翻页追加走原生追加：播到 298 秒翻页，歌不再从头再来`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        TrackWatcher.updateQueue(listOf(a, b, c), startIndex = 1)
        playingAt(positionMs = 298_500L, hostHasNext = true)

        // DetailPage 的顺序：先登记新歌，再把完整列表交给桥接层
        TrackWatcher.appendToQueue(listOf(d))
        assertTrue(PlaybackBridge.appendToQueue(listOf(a, b, c, d), currentTrackId = "kugou-B", resolveStream = { null }))

        await("原生追加生效", filled)
        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "真机上这一下是「已重建播放队列」+ 歌从 0 秒重来")
    }

    // ------------------------------------------------------------------ 事后核对不到：退回旧路径，不重复追加

    @Test
    fun `宿主迟迟没收进去：不重复追加，播开的登记到下次切歌`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        queue.applyAfterMs = null
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        val scheduled = CopyOnWriteArrayList<Pair<Long, Runnable>>()
        PlaybackBridge.scheduleForTest = { delayMs, task -> scheduled += delayMs to task }
        playingAt(positionMs = 320_163L, hostHasNext = true)

        assertTrue(append(listOf(a, b, c, d)))
        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "刚发出时队列还没变，不能立刻判失败")
        assertEquals(1, scheduled.size, "发出后只排下一拍的那一次读回，不阻塞调用方")

        drain(scheduled)
        assertEquals(QueueNativeAppend.VERIFY_DELAYS_MS.drop(1).size, scheduled.size, "总共只读回这么几次就放弃")

        assertTrue(PlaybackBridge.hasPendingQueueSyncForTest(), "宿主没把歌收进去：退回原来的办法")
        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "不重复追加，也不现在重建（那会让歌从头再来）")
    }

    @Test
    fun `宿主没收进去且后面没歌了：退回立刻重建并恢复现场，只追加过一次`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        queue.applyAfterMs = null
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        val scheduled = CopyOnWriteArrayList<Pair<Long, Runnable>>()
        PlaybackBridge.scheduleForTest = { delayMs, task -> scheduled += delayMs to task }
        playingAt(positionMs = 30_000L, hostHasNext = false)

        assertTrue(append(listOf(a, b, c, d)))
        drain(scheduled)

        assertEquals(
            listOf("add:AtQueueEnd:1", "set:4:1", "seek:30000", "play"),
            ctrl.calls.take(4),
            "退回原来的办法：现在重建，把进度补回去",
        )
        assertEquals(1, ctrl.calls.count { it.startsWith("add:") }, "核对不过也不重复追加")
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `核对期间队列被换掉：不再拿旧列表去补同步`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        queue.applyAfterMs = null
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        val scheduled = CopyOnWriteArrayList<Pair<Long, Runnable>>()
        PlaybackBridge.scheduleForTest = { delayMs, task -> scheduled += delayMs to task }
        playingAt(positionMs = 30_000L, hostHasNext = false)
        assertTrue(append(listOf(a, b, c, d)))

        // 用户点了别的歌：整条队列换了
        TrackWatcher.updateQueue(listOf(d), startIndex = 0)
        drain(scheduled)

        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "新队列自己是完整的，旧列表不能再拿去重建")
        assertFalse(PlaybackBridge.hasPendingQueueSyncForTest())
    }

    @Test
    fun `核对期间监听停了：不再补同步`() {
        val queue = FakeHostQueue().apply { contains("A", "B", "C"); index = 1 }
        queue.applyAfterMs = null
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        val scheduled = CopyOnWriteArrayList<Pair<Long, Runnable>>()
        PlaybackBridge.scheduleForTest = { delayMs, task -> scheduled += delayMs to task }
        playingAt(positionMs = 30_000L, hostHasNext = false)
        assertTrue(append(listOf(a, b, c, d)))

        WatcherTestSupport.stopIdle()
        drain(scheduled)

        assertEquals(listOf("add:AtQueueEnd:1"), ctrl.calls, "监听都停了，不能再动宿主队列")
    }

    // ------------------------------------------------------------------ 用不了原生追加：照旧走老路径

    @Test
    fun `开关关着：照旧走老路径，不调 addToPlayNext`() {
        val queue = FakeHostQueue().apply { contains("A", "B"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        PlaybackBridge.nativeAppendEnabled = false
        playingAt(positionMs = 500L, hostHasNext = false)

        assertTrue(append(listOf(a, b, c)))

        assertEquals(listOf("set:3:1", "play"), ctrl.calls, "回到上一轮的行为（不喜欢宿主每追加一次弹提示时用）")
    }

    @Test
    fun `宿主没有 addToPlayNext：照旧走老路径`() {
        val queue = FakeHostQueue().apply { contains("A", "B"); index = 1 }
        val ctrl = FakeHostController()
        host(ctrl, queue)
        playingAt(positionMs = 500L, hostHasNext = false)

        assertTrue(append(listOf(a, b, c)))

        assertEquals(listOf("set:3:1", "play"), ctrl.calls)
    }

    @Test
    fun `宿主的模式枚举里没有 AtQueueEnd：不盲调，照旧走老路径`() {
        val queue = FakeHostQueue().apply { contains("A", "B"); index = 1 }
        val ctrl = NoQueueEndHostController()
        host(ctrl, queue)
        playingAt(positionMs = 500L, hostHasNext = false)

        assertTrue(append(listOf(a, b, c)))

        assertEquals(emptyList(), ctrl.calls.filter { it.startsWith("add:") }, "不知道会插到哪儿，不能调")
        assertEquals("set:3:1", ctrl.calls.first())
    }

    @Test
    fun `宿主的 addToPlayNext 抛异常：照旧走老路径`() {
        val queue = FakeHostQueue().apply { contains("A", "B"); index = 1 }
        val ctrl = ThrowingAddHostController()
        host(ctrl, queue)
        playingAt(positionMs = 500L, hostHasNext = false)

        assertTrue(append(listOf(a, b, c)))

        assertEquals(listOf("add:attempt", "set:3:1", "play"), ctrl.calls)
    }

    @Test
    fun `读不到宿主队列：不盲追加，照旧走老路径`() {
        val queue = FakeHostQueue().apply { contains("A", "B"); index = 1 }
        val ctrl = NativeHostController(queue)
        host(ctrl, queue)
        PlaybackBridge.hostQueueIdsForTest = { null }
        playingAt(positionMs = 500L, hostHasNext = false)

        assertTrue(append(listOf(a, b, c)))

        assertEquals(listOf("set:3:1", "play"), ctrl.calls, "不知道宿主队列里已有什么，交多了会被挪到队尾")
    }

    // ------------------------------------------------------------------ HostQueueOps：解析与调用

    @Test
    fun `HostQueueOps：按方法名和枚举常量名解析，不认混淆后的类名`() {
        val queue = FakeHostQueue().apply { contains("A") }
        val ctrl = NativeHostController(queue)
        val ops = HostQueueOps(ctrl)

        assertTrue(ops.canAppendToQueue)
        assertTrue(ops.appendToQueueEnd(listOf(Item("kugou-X"), Item("kugou-Y"))))

        assertEquals(listOf("add:AtQueueEnd:2"), ctrl.calls, "模式取的是名字叫 AtQueueEnd 的那个常量")
    }

    @Test
    fun `HostQueueOps：宿主抛异常时如实返回失败，不往上抛`() {
        val ops = HostQueueOps(ThrowingAddHostController())

        assertTrue(ops.canAppendToQueue)
        assertFalse(ops.appendToQueueEnd(listOf(Item("kugou-X"))))
    }

    @Test
    fun `HostQueueOps：没有可加的项时不调宿主`() {
        val queue = FakeHostQueue().apply { contains("A") }
        val ctrl = NativeHostController(queue)

        assertFalse(HostQueueOps(ctrl).appendToQueueEnd(emptyList()))
        assertEquals(emptyList(), ctrl.calls)
    }
}

/** 假的宿主队列。真宿主的命令是异步生效的：这里也由另一条线程、晚一点才把歌加进去。 */
internal class FakeHostQueue {
    @Volatile
    var ids: List<String> = emptyList()

    @Volatile
    var index = 0

    /** 收到追加之后隔多久才真的加进队列；null = 永远不加（宿主没把歌收进去）。 */
    @Volatile
    var applyAfterMs: Long? = 0L

    fun appendLater(added: List<String>) {
        val delay = applyAfterMs ?: return
        Thread({
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                // 这个线程不被谁中断；真被中断也照常往下走
            }
            ids = ids + added
        }, "kugou-test-host-queue").apply { isDaemon = true }.start()
    }
}

/** 宿主自己的「加到队列」模式枚举：真宿主上字段名被混淆了，只有枚举常量的名字（name）留着。 */
internal enum class AddPosition { AfterCurrent, AfterLastAdded, AtQueueEnd }

/** 有 `addToPlayNext` 的宿主：方法形状照宿主 1.20.0 抄（第一个参数是模式枚举，第二个是变长数组）。 */
internal class NativeHostController(private val queue: FakeHostQueue) {
    val calls = CopyOnWriteArrayList<String>()

    fun addToPlayNext(mode: AddPosition, vararg items: Any) {
        calls += "add:${mode.name}:${items.size}"
        queue.appendLater(items.map { it.toString() })
    }

    fun setPlaybackQueue(items: List<Any>, index: Int) {
        calls += "set:${items.size}:$index"
    }

    fun removeMediaItems(vararg items: Any) {
        calls += "remove"
    }

    fun seekTo(position: Long) {
        calls += "seek:$position"
    }

    fun play() {
        calls += "play"
    }

    fun prepare() {
        calls += "prepare"
    }
}

/** 模式枚举里没有 `AtQueueEnd` 的宿主（别的版本）。 */
internal class NoQueueEndHostController {
    val calls = CopyOnWriteArrayList<String>()

    enum class OddPosition { BeforeCurrent }

    fun addToPlayNext(mode: OddPosition, vararg items: Any) {
        calls += "add:${mode.name}:${items.size}"
    }

    fun setPlaybackQueue(items: List<Any>, index: Int) {
        calls += "set:${items.size}:$index"
    }

    fun seekTo(position: Long) {
        calls += "seek:$position"
    }

    fun play() {
        calls += "play"
    }

    fun prepare() {
        calls += "prepare"
    }
}

/** 调 `addToPlayNext` 就抛异常的宿主。 */
internal class ThrowingAddHostController {
    val calls = CopyOnWriteArrayList<String>()

    fun addToPlayNext(mode: AddPosition, vararg items: Any) {
        calls += "add:attempt"
        throw IllegalStateException("boom")
    }

    fun setPlaybackQueue(items: List<Any>, index: Int) {
        calls += "set:${items.size}:$index"
    }

    fun seekTo(position: Long) {
        calls += "seek:$position"
    }

    fun play() {
        calls += "play"
    }

    fun prepare() {
        calls += "prepare"
    }
}
