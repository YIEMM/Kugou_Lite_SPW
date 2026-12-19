package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.StreamInfo
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 阻塞过之后、动宿主之前的那道检查（交接文档 HANDOFF-bugfix §2.6 第 10 项，三轮补用例）。
 *
 * 切歌处理里有三处会阻塞 —— 补元数据（取词）、下载、给恢复的队列项下载 —— 停顿期间插件可能被停用
 * （宿主正在卸载它，`TrackWatcher.stop` 已经把登记清空了）。做完再去绑宿主音源就晚了：
 * 轻则把刚停掉的会话又搅起来，重则在卸载途中调宿主。所以三处阻塞之后都要先问一句
 * 「监听还活着吗」（`roundAlive`），不活就到此为止。
 *
 * 二轮加检查时这三处只有读代码的把握，没有专用用例（当时没法把 `AudioCache.ensureLocal` 换掉）。
 * 这里把网络、磁盘、宿主全部换成桩，让阻塞点真的停住，再在停住期间停监听。
 */
class TrackWatcherStopDuringBlockTest {

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashA = "8A1516CDE6354A097E7F5393BCC4F13A"
    private val hashB = "4787B1D00DAF2B4B60DBA61270D20D20"

    private val stream = StreamInfo("https://cdn.example/b.mp3", emptyList(), 128_000, 0, "mp3", 0)

    private var tmpFile: File? = null

    /** 阻塞点：进去后发信号，等放行。停监听会中断轮询线程，中断要吞掉 —— 这一轮本来就该跑完才测得到检查。 */
    private class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        fun hold() {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                // 见上
            }
        }
    }

    @BeforeTest
    fun setUp() {
        WatcherTestSupport.stopIdle()
        resetSeams()
        TrackWatcher.takeoverEnabled = true
    }

    @AfterTest
    fun tearDown() {
        // 先等轮询线程退出，再拆桩（见 WatcherTestSupport）
        WatcherTestSupport.stopIdle()
        resetSeams()
        tmpFile?.delete()
    }

    private fun resetSeams() {
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sidecarAvailableForTest = null
        TrackWatcher.cachedFileForTest = null
        TrackWatcher.backfillMetadataForTest = null
        TrackWatcher.streamUrlForTest = null
        TrackWatcher.lyricForTest = null
        TrackWatcher.ensureLocalForTest = null
        TrackWatcher.bindForTest = null
        TrackWatcher.beforeLyricsRegistryWriteForTest = null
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

    /** 一个存在着的本地文件（冒充缓存命中 / 下载结果），用例结束删除。 */
    private fun newFile(): File =
        File.createTempFile("kugou-stop", ".mp3").also { it.writeBytes(ByteArray(16)); tmpFile = it }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    /** 停在阻塞点上的时候停监听、放行，等在途的那一轮跑完。 */
    private fun stopWhileBlocked(gate: Gate) {
        if (!gate.entered.await(5, TimeUnit.SECONDS)) {
            assertTrue(false, "监听应当已经停在阻塞点上；诊断：\n${diagnostics()}")
        }
        val running = TrackWatcher.startedLoopGenerationsForTest - TrackWatcher.endedLoopGenerationsForTest
        assertTrue(running.isNotEmpty(), "应当有一轮在途")

        TrackWatcher.stop()
        gate.release.countDown()
        await("在途的那一轮结束") { TrackWatcher.endedLoopGenerationsForTest.containsAll(running) }
    }

    /** 监听没按预期动作时，把它此刻的状态和轮询线程的栈打出来。 */
    private fun diagnostics(): String = buildString {
        appendLine("polls=${TrackWatcher.pollCountForTest()} started=${TrackWatcher.startedLoopGenerationsForTest} ended=${TrackWatcher.endedLoopGenerationsForTest}")
        appendLine("current=${TrackWatcher.currentTrackId()} handled=${TrackWatcher.currentHandledForTest()} unknown=${TrackWatcher.lastUnknownForTest()} snapshot=${TrackWatcher.snapshot().size}")
        Thread.getAllStackTraces().forEach { (t, st) ->
            if (t.name == "kugou-lite-watch") {
                appendLine("thread $t state=${t.state}")
                st.take(40).forEach { appendLine("    at $it") }
            }
        }
    }

    @Test
    fun `命中本地缓存、补元数据的途中监听停了：不再去绑定宿主`() {
        val file = newFile()
        val gate = Gate()
        TrackWatcher.ensureSidecarForTest = { false }
        TrackWatcher.cachedFileForTest = { file }
        TrackWatcher.backfillMetadataForTest = { _, _ -> gate.hold() }
        val binds = CopyOnWriteArrayList<String>()
        TrackWatcher.bindForTest = { _, id, _ -> binds += id; true }

        val items = listOf(item("kugou-$hashA"), item("kugou-$hashB"))
        hostQueue(items, 0)
        TrackWatcher.updateQueue(listOf(song(hashA), song(hashB)), startIndex = 0)
        // 宿主切到 B：命中缓存 → 补元数据（停在这里）
        hostQueue(items, 1)
        TrackWatcher.start()

        stopWhileBlocked(gate)
        assertTrue(binds.isEmpty(), "监听都停了还去动宿主：$binds")
    }

    @Test
    fun `下载的途中监听停了：不再去绑定宿主`() {
        val file = newFile()
        val gate = Gate()
        TrackWatcher.ensureSidecarForTest = { true }
        TrackWatcher.cachedFileForTest = { null }
        TrackWatcher.streamUrlForTest = { stream }
        TrackWatcher.lyricForTest = { null }
        TrackWatcher.ensureLocalForTest = { _, _, _ -> gate.hold(); file }
        val binds = CopyOnWriteArrayList<String>()
        TrackWatcher.bindForTest = { _, id, _ -> binds += id; true }

        val items = listOf(item("kugou-$hashA"), item("kugou-$hashB"))
        hostQueue(items, 0)
        TrackWatcher.updateQueue(listOf(song(hashA), song(hashB)), startIndex = 0)
        // 宿主切到 B：没缓存 → 取流 → 下载（停在这里）
        hostQueue(items, 1)
        TrackWatcher.start()

        stopWhileBlocked(gate)
        assertTrue(binds.isEmpty(), "监听都停了还去动宿主：$binds")
    }

    @Test
    fun `给恢复的队列项下载的途中监听停了：不再去绑定宿主`() {
        val file = newFile()
        val gate = Gate()
        TrackWatcher.ensureSidecarForTest = { true }
        TrackWatcher.hostPlayingOverrideForTest = { true }
        TrackWatcher.streamUrlForTest = { stream }
        TrackWatcher.lyricForTest = { null }
        TrackWatcher.ensureLocalForTest = { _, _, _ -> gate.hold(); file }
        val binds = CopyOnWriteArrayList<String>()
        TrackWatcher.bindForTest = { _, id, _ -> binds += id; true }

        // 重启后宿主停在恢复出来的 B 上，而 B 是空占位：接管后要取流、下载（停在这里）
        hostQueue(listOf(item("kugou-$hashA"), item("kugou-$hashB")), 1)
        TrackWatcher.start()

        stopWhileBlocked(gate)
        assertTrue(binds.isEmpty(), "监听都停了还去动宿主：$binds")
    }

    @Test
    fun `补歌词途中监听停了：旧轮次不得把歌词写进登记表`() {
        val hash = "7A7A7A7A7A7A7A7A7A7A7A7A7A7A7A7A"
        val trackId = "kugou-$hash"
        LyricsRegistry.remove(trackId)
        val gate = Gate()
        TrackWatcher.ensureSidecarForTest = { true }
        TrackWatcher.sidecarRunningForTest = { true }
        TrackWatcher.hostPlayingOverrideForTest = { false }
        TrackWatcher.lyricForTest = { gate.hold(); "[00:01.00]旧会话歌词" }
        hostQueue(listOf(item(trackId)), 0)
        TrackWatcher.updateQueue(listOf(song(hash)), startIndex = 0)
        try {
            TrackWatcher.start()
            stopWhileBlocked(gate)
            assertEquals(null, LyricsRegistry.get(trackId), "停用后在途旧轮次不得再写歌词登记（否则会污染下一会话）")
        } finally {
            LyricsRegistry.remove(trackId)
            TrackWatcher.sidecarRunningForTest = null
        }
    }

    @Test
    fun `停用时在途轮次不得再写元信息与当前曲目指针`() {
        val hash = "6B6B6B6B6B6B6B6B6B6B6B6B6B6B6B6B"
        val trackId = "kugou-$hash"
        val keep = "kugou-KEEP-OTHER-SESSION"
        LyricsRegistry.remove(trackId)
        LyricsRegistry.remove(keep)
        LyricsRegistry.markCurrent(keep)
        val gate = Gate()
        TrackWatcher.beforeLyricsRegistryWriteForTest = { gate.hold() }
        TrackWatcher.ensureSidecarForTest = { true }
        TrackWatcher.sidecarRunningForTest = { true }
        TrackWatcher.hostPlayingOverrideForTest = { false }
        TrackWatcher.lyricForTest = { "[00:01.00]不应落到旧轮次" }
        hostQueue(listOf(item(trackId)), 0)
        TrackWatcher.updateQueue(listOf(song(hash)), startIndex = 0)
        try {
            TrackWatcher.start()
            stopWhileBlocked(gate)
            assertEquals(keep, LyricsRegistry.currentTrackId, "停用后旧轮次不得改当前曲目指针")
            assertEquals(null, LyricsRegistry.get(trackId), "旧轮次也不得继续写歌词")
            assertEquals(null, LyricsRegistry.metaTitleForTest(trackId), "停用后旧轮次不得补写元信息")
        } finally {
            TrackWatcher.beforeLyricsRegistryWriteForTest = null
            TrackWatcher.sidecarRunningForTest = null
            LyricsRegistry.remove(trackId)
            LyricsRegistry.remove(keep)
        }
    }

    /** 同上，取回来是空的：旧轮次也不得把「这首没有歌词」的判定留给下一个会话（否则那边一问就按无歌词返回）。 */
    @Test
    fun `补歌词取回是空的途中监听停了：旧轮次不得写「无歌词」判定`() {
        val hash = "7C7C7C7C7C7C7C7C7C7C7C7C7C7C7C7C"
        val trackId = "kugou-$hash"
        LyricsRegistry.remove(trackId)
        val gate = Gate()
        TrackWatcher.ensureSidecarForTest = { true }
        TrackWatcher.sidecarRunningForTest = { true }
        TrackWatcher.hostPlayingOverrideForTest = { false }
        TrackWatcher.lyricForTest = { gate.hold(); null }
        hostQueue(listOf(item(trackId)), 0)
        TrackWatcher.updateQueue(listOf(song(hash)), startIndex = 0)
        try {
            TrackWatcher.start()
            stopWhileBlocked(gate)
            assertFalse(LyricsRegistry.noLyricsContainsForTest(trackId), "停用后在途旧轮次不得写「无歌词」判定（否则会污染下一会话）")
        } finally {
            LyricsRegistry.remove(trackId)
            TrackWatcher.sidecarRunningForTest = null
        }
    }

    /** 同上，走的是「接管恢复的队列 → 给空占位的当前曲目补地址」那条路：取词之后同样有一句写登记表。 */
    @Test
    fun `给恢复的队列项取词的途中监听停了：不得把歌词写进登记表`() {
        val file = newFile()
        val trackId = "kugou-$hashB"
        LyricsRegistry.remove(trackId)
        val gate = Gate()
        TrackWatcher.ensureSidecarForTest = { true }
        TrackWatcher.hostPlayingOverrideForTest = { false }
        TrackWatcher.streamUrlForTest = { stream }
        TrackWatcher.lyricForTest = { gate.hold(); "[00:01.00]旧会话歌词" }
        TrackWatcher.ensureLocalForTest = { _, _, _ -> file }
        try {
            // 宿主重启后停在恢复出来的 B 上，而 B 是空占位：接管后要取流、取词（停在这里）
            hostQueue(listOf(item("kugou-$hashA"), item(trackId)), 1)
            TrackWatcher.start()

            stopWhileBlocked(gate)
            assertEquals(null, LyricsRegistry.get(trackId), "停用后在途旧轮次不得再写歌词登记（否则会污染下一会话）")
        } finally {
            LyricsRegistry.remove(trackId)
        }
    }

    /**
     * 残余类：旧一轮在 stop() 清空 lyricsTried **之后**才把这一首记成「试过」。
     *
     * 后果是下一会话的：重新启用后同一首被当成「已经试过取词」而永远不补 —— 正是 N3 当初修的「整首没歌词」。
     * 所以这里不停在取词上，而是停在取词**之前**的 ensureSidecar 里，停用后放行，再启用新会话看它还取不取。
     *
     * 踩坑：新会话必须**重新登记队列**（stop 会清空它）。不登记的话这一首是「未知曲目」，走的是接管 →
     * 空占位补地址那条路，根本不经过 ensureLyricsEventually —— 用例会因为路径不对而红，证明不了任何事。
     */
    @Test
    fun `停用后才走到取词前的旧轮次：不得登记「试过」、也不得再去取词`() {
        val hash = "7D7D7D7D7D7D7D7D7D7D7D7D7D7D7D7D"
        val trackId = "kugou-$hash"
        LyricsRegistry.remove(trackId)
        val gate = Gate()
        // 旧一轮停在这里（取词之前）。放行后它返回 true，旧一轮接着往下走。
        var holdOnce = true
        TrackWatcher.ensureSidecarForTest = {
            if (holdOnce) {
                holdOnce = false
                gate.hold()
            }
            true
        }
        TrackWatcher.sidecarRunningForTest = { true }
        TrackWatcher.hostPlayingOverrideForTest = { false }
        val lyricRequests = AtomicInteger()
        TrackWatcher.lyricForTest = { lyricRequests.incrementAndGet(); "[00:01.00]词" }
        hostQueue(listOf(item(trackId)), 0)
        TrackWatcher.updateQueue(listOf(song(hash)), startIndex = 0)
        try {
            TrackWatcher.start()
            // 走到「试过」登记之前就停用：这一轮不许把这一首记成试过
            stopWhileBlocked(gate)
            assertEquals(0, lyricRequests.get(), "停用后才放行的旧一轮不许再去取词")

            // 立刻重新启用（新会话）：与真实场景一致 —— 重新登记同一条队列，宿主还停在原来那一首上
            TrackWatcher.updateQueue(listOf(song(hash)), startIndex = 0)
            TrackWatcher.start()
            await("新会话补取歌词") { lyricRequests.get() >= 1 }
            assertEquals("[00:01.00]词", LyricsRegistry.get(trackId), "旧一轮留下的「试过」登记不许让新会话以为这首取过了")
        } finally {
            LyricsRegistry.remove(trackId)
            TrackWatcher.sidecarRunningForTest = null
        }
    }
}
