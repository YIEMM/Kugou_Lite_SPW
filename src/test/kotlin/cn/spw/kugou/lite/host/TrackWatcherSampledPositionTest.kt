package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * 「播到哪了」的采样归属（2026-12-12，交接文档三轮 X2）。
 *
 * ## 缺陷本体
 *
 * 进度采样每轮轮询一次，但切歌后的**第一轮**，进度 / 歌词轴可能还是上一首的读数。真机日志
 * （00:47:29、21:26:16）：刚切过去那一拍读到的是上一首的 `320163ms` / `7268ms`。
 * 以前没有地方拿这个读数去动宿主，所以没人管；现在要动宿主队列的地方（追加、重建后恢复进度）
 * 靠它判断「播到哪了」，拿错的话会把刚起播的新歌 seek 到上一首的位置。
 *
 * ## 规则
 *
 * 只有这一首**上一轮就已经是当前曲目**时采的样才算它的；切歌后的第一轮只采不认。
 */
class TrackWatcherSampledPositionTest {

    class FakeQueueState(val items: List<Any>, val index: Int)

    class FakeItem(private val text: String) {
        override fun toString(): String = text
    }

    /** 还没记下观察结果时的占位（与「观察到 null」区分）。 */
    private val notSeen = AtomicReference<Long?>(-1L)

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
    }

    private fun resetSeams() {
        TrackWatcher.loopIterationHookForTest = null
        TrackWatcher.queueStateOverrideForTest = null
        TrackWatcher.restoredFillForTest = null
        TrackWatcher.ensureSidecarForTest = null
        TrackWatcher.sampledPositionForTest = null
        TrackWatcher.sampleProgressForTest = null
        TrackWatcher.streamUrlForTest = null
    }

    private fun song(hash: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    private val a = song("8A1516CDE6354A097E7F5393BCC4F13A")
    private val b = song("4787B1D00DAF2B4B60DBA61270D20D20")
    private val idA = "kugou-${a.hash}"
    private val idB = "kugou-${b.hash}"

    private fun hostQueue(index: Int) {
        val items = listOf(a, b).map {
            FakeItem("PiscesMediaItem(id='kugou-${it.hash}', title='歌', artist='歌手', album='', albumArtist='', path='')")
        }
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, index)) }
    }

    /** 让「进度采样」照真机的样子报数：每首歌的头一回报上一首的位置，之后才报自己的 300ms。 */
    private fun staleFirstSample() {
        val seen = ConcurrentHashMap<String, AtomicInteger>()
        TrackWatcher.sampleProgressForTest = {
            val n = seen.computeIfAbsent(TrackWatcher.currentTrackId()) { AtomicInteger() }.incrementAndGet()
            if (n == 1) 320_163L else 300L
        }
    }

    @Test
    fun `切歌后的第一轮不认采样：那时候读到的可能还是上一首的位置`() {
        staleFirstSample()
        TrackWatcher.ensureSidecarForTest = { false }
        TrackWatcher.streamUrlForTest = { null }
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b), startIndex = 1)
        val iteration = AtomicInteger()
        TrackWatcher.loopIterationHookForTest = {
            // 第 2 轮开始之前 = 第 1 轮（这一首的第一眼）刚跑完
            if (iteration.incrementAndGet() == 2) notSeen.set(TrackWatcher.sampledPositionOf(idB))
        }

        TrackWatcher.start()

        await("头一轮跑完") { notSeen.get() != -1L }
        assertNull(notSeen.get(), "头一轮采样报的是 320163ms（上一首的），不能算这一首的进度")
        await("下一轮的采样被采信") { TrackWatcher.sampledPositionOf(idB) == 300L }
    }

    @Test
    fun `切到别的歌：上一首留下的读数不会被当成新歌的进度`() {
        staleFirstSample()
        TrackWatcher.ensureSidecarForTest = { false }
        TrackWatcher.streamUrlForTest = { null }
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b), startIndex = 1)
        TrackWatcher.start()
        await("B 的采样被采信") { TrackWatcher.sampledPositionOf(idB) == 300L }

        // 宿主切到 A：A 的头一回采样报的是 320163ms
        hostQueue(index = 0)
        TrackWatcher.loopIterationHookForTest = {
            if (TrackWatcher.currentHandledForTest() == idA && notSeen.get() == -1L) {
                // 处理完切歌的那一轮刚跑完、下一轮还没开始
                notSeen.set(TrackWatcher.sampledPositionOf(idA))
            }
        }

        await("切到 A 的那一轮跑完") { notSeen.get() != -1L }
        assertNull(notSeen.get(), "新歌刚开始，上一首的 320163ms 不能当成它的进度")
        await("A 的下一轮采样被采信") { TrackWatcher.sampledPositionOf(idA) == 300L }
    }

    /** 切到非酷狗曲目（本地文件）：队列状态里只有这一个条目，当前下标 0。 */
    private fun hostLocalTrack() {
        val items = listOf(FakeItem("PiscesMediaItem(id='localfile-1', title='本地', artist='', album='', albumArtist='', path='C:\\\\x.mp3')"))
        TrackWatcher.queueStateOverrideForTest = { Pair(items, FakeQueueState(items, 0)) }
    }

    /**
     * 2026-12-17（P4，(f)）：在播酷狗曲目 B 时切到本地文件（非酷狗）再切回同一首 B，
     * 回来的第一轮采样仍可能是上一项的残留（320163ms）；不能因为 lastPolledId 还等于 B 就采信它。
     */
    @Test
    fun `切到本地曲目再切回同一首：返回后的第一轮采样不算信任`() {
        val returnFirst = AtomicBoolean(false)
        TrackWatcher.sampleProgressForTest = {
            val cur = TrackWatcher.currentTrackId()
            if (cur == idB) {
                if (returnFirst.compareAndSet(true, false)) 320_163L else 300L
            } else {
                300L
            }
        }
        TrackWatcher.ensureSidecarForTest = { false }
        TrackWatcher.streamUrlForTest = { null }
        hostQueue(index = 1)
        TrackWatcher.updateQueue(listOf(a, b), startIndex = 1)
        val iteration = AtomicInteger(0)
        TrackWatcher.loopIterationHookForTest = { iteration.incrementAndGet() }
        TrackWatcher.start()
        await("B 的采样先被采信") { TrackWatcher.sampledPositionOf(idB) == 300L }

        // 切到本地曲目，至少让两轮轮询走到非酷狗早退分支。
        val localBase = iteration.get()
        hostLocalTrack()
        await("本地曲目的轮次已处理") { iteration.get() >= localBase + 2 }

        // 切回同一首 B：回来的第一轮采样故意报上一项残留的 320163ms。
        returnFirst.set(true)
        val backBase = iteration.get()
        hostQueue(index = 1)
        val sawStale = AtomicBoolean(false)
        val deadline = System.currentTimeMillis() + 20_000
        while (iteration.get() < backBase + 3) {
            if (TrackWatcher.sampledPositionOf(idB) == 320_163L) sawStale.set(true)
            kotlin.test.assertTrue(System.currentTimeMillis() < deadline, "等待切回 B 的轮次超时")
            Thread.sleep(10)
        }
        if (TrackWatcher.sampledPositionOf(idB) == 320_163L) sawStale.set(true)
        assertFalse(sawStale.get(), "切回同一首的第一轮采样可能是上一项残留的 320163ms，不能被采信")
        await("返回后的第二轮采样被采信") { TrackWatcher.sampledPositionOf(idB) == 300L }
    }

    private fun await(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {

        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            kotlin.test.assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }
}
