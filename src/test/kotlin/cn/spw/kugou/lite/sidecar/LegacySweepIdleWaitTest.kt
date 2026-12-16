package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.host.TrackWatcher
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
 * 启动后那一轮旧缓存扫描：本进程还没登记过任何队列时，「宿主队列是空的」不能当成
 * 「用户没有队列」（TDD，2026-12-13，交接文档 HANDOFF-bugfix §3.6 的残余问题）。
 *
 * ## 缺陷本体
 *
 * 上一轮的改法是「队列空就 3 秒后再看，最多 10 次（约 30 秒）」，看满就照常改名。
 * 这个 30 秒是按一次真机日志（宿主 14 秒恢复队列）猜出来的：宿主恢复得比它晚的话，
 * 旧文件照样先被改名，恢复出来的当前曲目变成「文件已不在」，重新下载。
 *
 * 从插件这边分不出「用户没有队列」和「宿主还没恢复」，但分得出「本进程登记过队列没有」：
 * 本进程一次队列都没登记过，宿主就随时可能把上次的队列恢复出来，这时不该改名；
 * 登记过之后宿主队列是已知的，才按原来的上限处理。
 */
class LegacySweepIdleWaitTest {

    private lateinit var dir: File

    private fun setUp(): File {
        Settings.resetForTest()
        val base = Files.createTempDirectory("kugou-cache-idle").toFile()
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
    fun `上限_没登记过队列时放宽，登记过或读不到时维持原样`() {
        assertTrue(
            AudioCache.startupSweepMaxEmptyChecks(registeredHere = false) > AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS,
            "一次队列都没登记过，宿主随时可能恢复上次的队列：不能只看原来那 30 秒",
        )
        assertEquals(AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS, AudioCache.startupSweepMaxEmptyChecks(registeredHere = true))
        assertEquals(AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS, AudioCache.startupSweepMaxEmptyChecks(registeredHere = null))
    }

    @Test
    fun `间隔_前面几次照旧，过了原来的次数就放慢`() {
        assertEquals(AudioCache.STARTUP_SWEEP_RECHECK_MS, AudioCache.startupSweepRecheckDelayMs(0))
        assertEquals(AudioCache.STARTUP_SWEEP_RECHECK_MS, AudioCache.startupSweepRecheckDelayMs(AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS - 1))
        assertEquals(AudioCache.STARTUP_SWEEP_IDLE_RECHECK_MS, AudioCache.startupSweepRecheckDelayMs(AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS))
        assertTrue(AudioCache.STARTUP_SWEEP_IDLE_RECHECK_MS > AudioCache.STARTUP_SWEEP_RECHECK_MS)
    }

    @Test
    fun `宽上限与放慢后的间隔都是有界的`() {
        // 约 10 分钟：比原来宽二十倍，但真没有队列的用户、只读模式下登记永远不会发生，不能永远不改名
        val idleChecks = AudioCache.startupSweepMaxEmptyChecks(registeredHere = false)
        assertTrue(idleChecks in 11..120, "宽上限 = $idleChecks")
        assertTrue(AudioCache.STARTUP_SWEEP_IDLE_RECHECK_MS in 10_000L..120_000L)
        val worstMs = AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS * AudioCache.STARTUP_SWEEP_RECHECK_MS +
            (idleChecks - AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS) * AudioCache.STARTUP_SWEEP_IDLE_RECHECK_MS
        assertTrue(worstMs in 120_000L..1_800_000L, "最长空等 = $worstMs 毫秒")
    }

    @Test
    fun `默认来源_读的是本进程登记的队列`() {
        // 生产环境没有别的装配：这一路信息直接读 TrackWatcher 手里的登记队列。
        // 动的是宿主监听的全局状态：用完 stop() 还原成「没起过」的样子。
        val song = Song(
            fileName = "t - s", title = "t", singer = "s", hash = "", durationSec = 0, imageUrl = null,
            fileSize = 0, payType = 0, albumName = null, albumAudioId = "IDLE",
        )
        AudioCache.hostQueueRegisteredForTest = null
        try {
            TrackWatcher.stop()
            assertEquals(false, AudioCache.hostQueueRegisteredHere(), "一次都没登记过：false，而不是「不知道」")
            TrackWatcher.updateQueue(listOf(song))
            assertEquals(true, AudioCache.hostQueueRegisteredHere(), "登记过队列之后是 true")
        } finally {
            TrackWatcher.stop()
        }
        assertEquals(false, AudioCache.hostQueueRegisteredHere(), "停止时清空登记，下次启动重新算")
    }

    // ------------------------------------------------------------ 接线

    @Test
    fun `启动首轮_本进程还没登记过队列_看满原来的次数队列还是空的也不改名`() {
        setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
        AudioCache.hostQueueRegisteredForTest = { false }
        val again = ArrayList<Int>()
        AudioCache.sweepRescheduleForTest = { again += it }

        val r = AudioCache.runLegacySweep(waitForHostQueue = true, emptyChecks = AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS)

        assertNull(r, "宿主随时可能把上次的队列恢复出来，这时改名会让恢复出来的队列指向不存在的文件")
        assertTrue(File(dir, name).isFile)
        assertFalse(File(dir, "小夜子 - Akie秋绘.mp3").exists())
        assertEquals(listOf(AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS + 1), again, "接着等，并记上已经空等了几轮")
    }

    @Test
    fun `启动首轮_没登记过队列时空看满宽上限才照常扫`() {
        // 真没有队列的用户：不能因为「可能还没恢复」就永远不改名
        setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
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
        assertFalse(File(dir, name).exists())
        assertTrue(File(dir, "小夜子 - Akie秋绘.mp3").isFile)
    }

    @Test
    fun `启动首轮_登记过队列后空队列按原来的上限扫`() {
        // 宿主队列是插件自己建的，空就是真的空：不让用户多等
        setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
        AudioCache.hostQueueRegisteredForTest = { true }
        val again = ArrayList<Int>()
        AudioCache.sweepRescheduleForTest = { again += it }

        val r = AudioCache.runLegacySweep(waitForHostQueue = true, emptyChecks = AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS)

        assertNotNull(r)
        assertEquals(1, r.renamed)
        assertTrue(again.isEmpty())
        assertFalse(File(dir, name).exists())
    }

    @Test
    fun `启动首轮_登记信息读不到时按原来的上限`() {
        setUp()
        val name = legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
        AudioCache.hostQueueRegisteredForTest = { null }
        val again = ArrayList<Int>()
        AudioCache.sweepRescheduleForTest = { again += it }

        val r = AudioCache.runLegacySweep(waitForHostQueue = true, emptyChecks = AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS)

        assertNotNull(r)
        assertEquals(1, r.renamed)
        assertTrue(again.isEmpty())
        assertFalse(File(dir, name).exists())
    }

    @Test
    fun `启动首轮_空看的前几次还是 3 秒一次，之后放慢`() {
        setUp()
        legacySong()
        AudioCache.hostQueuePaths = { emptySet() }
        AudioCache.hostQueueRegisteredForTest = { false }
        AudioCache.sweepRescheduleForTest = { }

        assertNull(AudioCache.runLegacySweep(waitForHostQueue = true, emptyChecks = AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS - 1))
        assertEquals(AudioCache.STARTUP_SWEEP_RECHECK_MS, AudioCache.sweepRescheduleDelayForTest, "还在原来的次数以内：间隔不变")

        assertNull(AudioCache.runLegacySweep(waitForHostQueue = true, emptyChecks = AudioCache.STARTUP_SWEEP_MAX_EMPTY_CHECKS))
        assertEquals(AudioCache.STARTUP_SWEEP_IDLE_RECHECK_MS, AudioCache.sweepRescheduleDelayForTest, "过了原来的次数：放慢")
    }
}
