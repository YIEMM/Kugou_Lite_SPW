package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 启动后那一轮旧缓存扫描要等宿主把上次的队列恢复出来（TDD，2026-12-12，交接文档 HANDOFF-bugfix §3.6）。
 *
 * ## 缺陷本体
 *
 * 插件启动后排一轮旧缓存扫描，把 `<哈希>-<音质>` 的旧文件按内嵌标签改成「曲名 - 歌手」。
 * 扫描靠「宿主队列里各项的本地路径」做豁免：宿主重启后恢复的队列记着旧的哈希文件名，
 * 改了名那些队列项就指向不存在的文件。
 *
 * 豁免名单读自宿主的队列状态。**读得到状态、但队列是空的**有两种可能：用户本来就没有队列，
 * 或者宿主还没把上次的队列恢复出来 —— 从插件这边分不出来。以前只对「读不到状态」才推迟，
 * 队列是空的就照常扫：宿主恢复得比扫描晚（启动慢、机器卡）的话，被引用的旧文件全被改了名。
 */
class LegacySweepStartupTest {

    private lateinit var dir: File

    private fun setUp(): File {
        Settings.resetForTest()
        val base = Files.createTempDirectory("kugou-cache-sweep").toFile()
        AudioCache.configure(base)
        dir = File(base, "audio-cache")
        return dir
    }

    @AfterTest
    fun cleanUp() {
        AudioCache.hostQueuePaths = null
        AudioCache.sweepRescheduleForTest = null
        AudioCache.sweepRescheduleDelayForTest = null
        AudioCache.hostQueueRegisteredForTest = null
        Settings.resetForTest()
    }

    /** 一份带内嵌标签的旧命名缓存；返回它的文件名。 */
    private fun legacySong(key: String = "A"): String {
        val name = cacheName(key, Settings.requestQuality(), "mp3")
        TestAudio.write(dir, name, TestAudio.mp3("小夜子", "Akie秋绘"))
        return name
    }

    // ------------------------------------------------------------ 纯判定

    @Test
    fun `判定_读不到队列状态不动也不重排`() {
        assertEquals(
            AudioCache.StartupSweepDecision.SKIP_UNREADABLE,
            AudioCache.startupSweepDecision(queuePaths = null, emptyChecks = 0, maxEmptyChecks = 10),
        )
    }

    @Test
    fun `判定_队列是空的且还没看满次数就再等一等`() {
        assertEquals(
            AudioCache.StartupSweepDecision.WAIT_FOR_QUEUE,
            AudioCache.startupSweepDecision(queuePaths = emptySet(), emptyChecks = 0, maxEmptyChecks = 3),
        )
        assertEquals(
            AudioCache.StartupSweepDecision.WAIT_FOR_QUEUE,
            AudioCache.startupSweepDecision(queuePaths = emptySet(), emptyChecks = 2, maxEmptyChecks = 3),
        )
    }

    @Test
    fun `判定_队列是空的但已看满次数就照常扫`() {
        assertEquals(
            AudioCache.StartupSweepDecision.SWEEP,
            AudioCache.startupSweepDecision(queuePaths = emptySet(), emptyChecks = 3, maxEmptyChecks = 3),
        )
        // 不等（换队列后排的扫描）：宿主队列此刻是已知的，空就是真的空
        assertEquals(
            AudioCache.StartupSweepDecision.SWEEP,
            AudioCache.startupSweepDecision(queuePaths = emptySet(), emptyChecks = 0, maxEmptyChecks = 0),
        )
    }

    @Test
    fun `判定_队列里有东西就照常扫`() {
        assertEquals(
            AudioCache.StartupSweepDecision.SWEEP,
            AudioCache.startupSweepDecision(queuePaths = setOf("""d:\cache\a.mp3"""), emptyChecks = 0, maxEmptyChecks = 10),
        )
    }

    // ------------------------------------------------------------ 接线

    @Test
    fun `启动首轮_队列还是空的时候不改名，要求稍后再看`() {
        val d = setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
        val again = ArrayList<Int>()
        AudioCache.sweepRescheduleForTest = { again += it }

        assertNull(AudioCache.runLegacySweep(waitForHostQueue = true))

        assertTrue(File(d, name).isFile, "宿主可能还没恢复队列，这时改名会让恢复出来的队列指向不存在的文件")
        assertFalse(File(d, "小夜子 - Akie秋绘.mp3").exists())
        assertEquals(listOf(1), again, "应当要求重排一次，并且记上已经空等了一轮")
    }

    @Test
    fun `长扫描期间宿主队列换了：每个文件改名之前重新读取保护名单`() {
        val d = setUp()
        val first = legacySong("A")
        val second = legacySong("B")
        var reads = 0
        AudioCache.hostQueuePaths = {
            reads++
            // 首读是启动判定（空）；之后扫描到第二个文件时，B 已被新队列引用。
            if (reads >= 3) setOf(normalizeCachePath(File(d, second))) else emptySet()
        }
        val r = AudioCache.runLegacySweep()
        assertNotNull(r)
        assertEquals(1, r.renamed, "A 不在保护名单，应改名")
        assertEquals(1, r.protectedCount, "B 在最新保护名单里，必须保留旧名")
        assertTrue(File(d, second).isFile, "B 仍被宿主队列引用，不能改名")
        assertFalse(File(d, first).exists(), "A 已收编改名")
        assertTrue(reads >= 3, "扫描每个文件之前都要重读名单，实际读取 $reads 次")
    }

    @Test
    fun `启动首轮_队列出现了就按它的名单扫`() {

        val d = setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { setOf(normalizeCachePath(File(d, name))) }

        val r = AudioCache.runLegacySweep(waitForHostQueue = true, emptyChecks = 4)

        assertNotNull(r)
        assertEquals(1, r.protectedCount, "恢复出来的队列正引用着它，不动")
        assertEquals(0, r.renamed)
        assertTrue(File(d, name).isFile)
    }

    @Test
    fun `启动首轮_看满次数队列还是空的就照常扫`() {
        // 用户本来就没有队列：不能因为「可能还没恢复」就永远不改名
        val d = setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
        // 2026-12-13 改的是输入、不是断言：本进程没登记过队列时上限放宽了
        // （见 LegacySweepIdleWaitTest），「看满次数」的次数改从 startupSweepMaxEmptyChecks 取。
        AudioCache.hostQueueRegisteredForTest = { false }
        val again = ArrayList<Int>()
        AudioCache.sweepRescheduleForTest = { again += it }

        val r = AudioCache.runLegacySweep(
            waitForHostQueue = true,
            emptyChecks = AudioCache.startupSweepMaxEmptyChecks(registeredHere = false),
        )

        assertNotNull(r)
        assertEquals(1, r.renamed)
        assertTrue(again.isEmpty(), "已经看满了，不再重排")
        assertFalse(File(d, name).exists())
        assertTrue(File(d, "小夜子 - Akie秋绘.mp3").isFile)
    }

    @Test
    fun `启动首轮_读不到队列状态时不改名也不重排`() {
        val d = setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { null }
        val again = ArrayList<Int>()
        AudioCache.sweepRescheduleForTest = { again += it }

        assertNull(AudioCache.runLegacySweep(waitForHostQueue = true))

        assertTrue(File(d, name).isFile)
        assertTrue(again.isEmpty())
    }

    @Test
    fun `换队列后排的扫描不等_那时宿主队列是已知的`() {
        val d = setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
        val again = ArrayList<Int>()
        AudioCache.sweepRescheduleForTest = { again += it }

        val r = AudioCache.runLegacySweep()

        assertNotNull(r)
        assertEquals(1, r.renamed)
        assertTrue(again.isEmpty())
        assertFalse(File(d, name).exists())
    }

    @Test
    fun `重排间隔与次数是有上限的`() {
        // 10 次 × 3 秒：真机日志里宿主 10 秒内就恢复了队列（01:37:12 启动 → 01:37:26 读到 30 首），
        // 留出三倍以上的余量；同时保证没有队列的用户最多晚 30 秒改名，不会永远不改
        assertTrue(AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS in 1..20)
        assertTrue(AudioCache.STARTUP_SWEEP_RECHECK_MS in 1_000L..10_000L)
    }
}
