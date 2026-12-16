package cn.spw.kugou.lite.host

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 接管宿主恢复的队列之后，当前曲目的歌词要能补上（2026-12-12，交接文档三轮 N3）。
 *
 * ## 缺陷本体
 *
 * 真机会话 #65 / #66：重启后接着听，接管那一刻边车还没起来，歌词没登记。宿主加载时来问过一次歌词
 * （「宿主查询歌词未命中…等待 1500ms 后仍无」×2）就不再问了，AMLL 那边也一直没有词 ——
 * 这一整首没有歌词，直到切下一首。
 *
 * ## 规则
 *
 * 当前曲目没登记歌词、也没试着取过：边车已经在跑就顺手补一次。边车没在跑时，只有宿主确实在播
 * 这首歌才值得为它把边车起起来（一开机就为它起边车太重）。每首只试一次。
 */
class TrackWatcherRestoredLyricsTest {

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    private val hashA = "8A1516CDE6354A097E7F5393BCC4F13A"
    private val hashB = "4787B1D00DAF2B4B60DBA61270D20D20"

    private var tmpFile: File? = null
    private var savedTakeover = true

    @BeforeTest
    fun setUp() {
        WatcherTestSupport.stopIdle()
        savedTakeover = TrackWatcher.takeoverEnabled
        TrackWatcher.takeoverEnabled = true
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.hostPlayingOverrideForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sidecarAvailableForTest = null
        TrackWatcher.sidecarRunningForTest = null
        TrackWatcher.lyricForTest = null
        TrackWatcher.enrichSearchForTest = null
        TrackWatcher.listenReporterForTest = null
        TrackWatcher.playHistoryUploaderForTest = null
        LyricsRegistry.remove("kugou-$hashB")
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
        TrackWatcher.sidecarRunningForTest = null
        TrackWatcher.lyricForTest = null
        TrackWatcher.enrichSearchForTest = null
        LyricsRegistry.remove("kugou-$hashB")
        TrackWatcher.takeoverEnabled = savedTakeover
        tmpFile?.delete()
    }

    private fun item(id: String, path: String = "") = FakeItem(
        "PiscesMediaItem(id='$id', title='歌', artist='歌手', album='', albumArtist='', path='$path')",
    )

    private fun hostQueue(items: List<Any>, index: Int) {
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    /** 等「宿主」报告这条队列，当前下标为 [index]，当前曲目有本地地址（接管时不重建）。 */
    private fun restoredQueuePlayingB() {
        val file = File.createTempFile("kugou-lyrics", ".mp3").also { it.writeBytes(ByteArray(16)); tmpFile = it }
        val items = listOf(item("kugou-$hashA"), item("kugou-$hashB", path = file.absolutePath))
        hostQueue(items, 1)
        TrackWatcher.start()
        await("接管完成") { TrackWatcher.snapshot().size == 2 }
    }

    /**
     * 再让轮询跑 [rounds] 轮（给「什么都不该发生」留出时间）。
     *
     * 等得比一般用例宽：这里等的是「之后不再发生什么」，慢一点不影响结论。而单测里登记歌词之后
     * 偶尔会停顿几秒（2026-12-13 见过一次 3.7 秒，停在 `LyricsRegistry.put` 写入之后、打日志之前，
     * 与这里验证的逻辑无关），按 5 秒卡会假红。
     */
    private fun passRounds(rounds: Int) {
        val base = TrackWatcher.pollCountForTest()
        await("再轮询 $rounds 轮", timeoutMs = 20_000) { TrackWatcher.pollCountForTest() >= base + rounds }
    }

    @Test
    fun `接管时边车没起来：边车可用之后补取当前曲目的歌词，只取一次`() {
        val sidecarUp = AtomicBoolean(false)
        TrackWatcher.sidecarRunningForTest = { sidecarUp.get() }
        TrackWatcher.ensureSidecarForTest = { sidecarUp.get() }
        TrackWatcher.hostPlayingOverrideForTest = { false }
        val lyricRequests = AtomicInteger()
        TrackWatcher.lyricForTest = { lyricRequests.incrementAndGet(); "[00:01.00]词" }

        restoredQueuePlayingB()
        assertNull(LyricsRegistry.get("kugou-$hashB"), "边车没起来，接管那一刻取不到歌词")
        passRounds(3)
        assertEquals(0, lyricRequests.get(), "宿主没在播、边车也没起来：不为歌词白试")

        // 边车起来了（用户打开了插件页）
        sidecarUp.set(true)
        await("补取歌词") { LyricsRegistry.get("kugou-$hashB") != null }
        passRounds(3)
        assertEquals(1, lyricRequests.get(), "同一首只取一次")
    }

    @Test
    fun `边车一直没起来：宿主一开始播就为这首歌把边车起起来并取词`() {
        TrackWatcher.sidecarRunningForTest = { false }
        val playing = AtomicBoolean(false)
        TrackWatcher.hostPlayingOverrideForTest = { playing.get() }
        val startAttempts = AtomicInteger()
        TrackWatcher.ensureSidecarForTest = { startAttempts.incrementAndGet(); true }
        TrackWatcher.lyricForTest = { "[00:01.00]词" }

        restoredQueuePlayingB()
        passRounds(3)
        assertEquals(0, startAttempts.get(), "没在播就别为歌词专门起边车")
        assertNull(LyricsRegistry.get("kugou-$hashB"))

        playing.set(true)
        await("起播后补取歌词") { LyricsRegistry.get("kugou-$hashB") != null }
        assertEquals(1, startAttempts.get(), "只起一次")
    }

    @Test
    fun `边车起不来时不算试过：之后起得来了再取`() {
        TrackWatcher.sidecarRunningForTest = { true }
        val startAttempts = AtomicInteger()
        // 头两回起不来（真机上刚开机时常见）
        TrackWatcher.ensureSidecarForTest = { startAttempts.incrementAndGet() > 2 }
        TrackWatcher.hostPlayingOverrideForTest = { true }
        val lyricRequests = AtomicInteger()
        TrackWatcher.lyricForTest = { lyricRequests.incrementAndGet(); "[00:01.00]词" }

        restoredQueuePlayingB()
        await("边车起得来了，补取歌词") { LyricsRegistry.get("kugou-$hashB") != null }

        assertEquals(3, startAttempts.get(), "头两回没起来不算试过，不能就此把这首判成「取过了」")
        assertEquals(1, lyricRequests.get())
    }

    @Test
    fun `已经登记过歌词的曲目不再取`() {
        TrackWatcher.sidecarRunningForTest = { true }
        TrackWatcher.ensureSidecarForTest = { true }
        val lyricRequests = AtomicInteger()
        TrackWatcher.lyricForTest = { lyricRequests.incrementAndGet(); "[00:01.00]词" }
        LyricsRegistry.put("kugou-$hashB", "[00:01.00]已有的词")

        restoredQueuePlayingB()
        passRounds(3)

        assertEquals(0, lyricRequests.get())
        assertEquals("[00:01.00]已有的词", LyricsRegistry.get("kugou-$hashB"))
    }

    @Test
    fun `取回来是空的也算试过：不反复打接口`() {
        TrackWatcher.sidecarRunningForTest = { true }
        TrackWatcher.ensureSidecarForTest = { true }
        val lyricRequests = AtomicInteger()
        TrackWatcher.lyricForTest = { lyricRequests.incrementAndGet(); null }

        restoredQueuePlayingB()
        await("试过一次") { lyricRequests.get() >= 1 }
        passRounds(3)

        assertEquals(1, lyricRequests.get(), "确实没有歌词就不再重试")
        assertNull(LyricsRegistry.get("kugou-$hashB"))
        assertTrue(LyricsRegistry.noLyricsContainsForTest("kugou-$hashB"), "明确告知等词的一方：这首没有歌词")
    }
}
