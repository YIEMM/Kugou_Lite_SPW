package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Settings
import cn.spw.kugou.lite.sidecar.Song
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
 * 监听停了（插件停用）之后，预载还要不要接着跑（TDD，2026-12-13）。
 *
 * 预载跑在自己的单线程上，一批十几首，限速时要几分钟。插件停用之后它接着跑的话：
 * 继续为旧队列下载、下完还往宿主队列里回填地址、批末按「队列为空」做配额淘汰。
 * 这些都发生在插件已经被停用之后，所以 [TrackWatcher.stop] 必须让整批作废。
 */
class PreloadSchedulerStopTest {

    private var savedWorker: ((Runnable) -> Unit)? = null
    private var savedProbe: ((Song) -> Boolean)? = null
    private var savedDownload: ((Song) -> Boolean)? = null
    private var savedBackfill: (() -> Unit)? = null
    private var savedQuota: (() -> Unit)? = null
    private var savedAhead = Settings.preloadAhead
    private var savedCount = Settings.preloadAheadCount

    @BeforeTest
    fun setUp() {
        WatcherTestSupport.stopIdle()
        savedWorker = PreloadScheduler.workerForTest
        savedProbe = PreloadScheduler.cachedProbeForTest
        savedDownload = PreloadScheduler.downloadForTest
        savedBackfill = PreloadScheduler.backfillForTest
        savedQuota = PreloadScheduler.quotaMaintenanceForTest
        savedAhead = Settings.preloadAhead
        savedCount = Settings.preloadAheadCount
        Settings.preloadAhead = true
        Settings.preloadAheadCount = 7
        // 一首都没缓存：窗口里的每一首都要下载
        PreloadScheduler.cachedProbeForTest = { false }
    }

    @AfterTest
    fun tearDown() {
        WatcherTestSupport.stopIdle()
        PreloadScheduler.workerForTest = savedWorker
        PreloadScheduler.cachedProbeForTest = savedProbe
        PreloadScheduler.downloadForTest = savedDownload
        PreloadScheduler.backfillForTest = savedBackfill
        PreloadScheduler.quotaMaintenanceForTest = savedQuota
        Settings.preloadAhead = savedAhead
        Settings.preloadAheadCount = savedCount
    }

    private fun song(hash: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    @Test
    fun `监听停了之后，排队中的预载整批不再下载`() {
        val queued = CopyOnWriteArrayList<Runnable>()
        val downloads = CopyOnWriteArrayList<String>()
        val backfills = AtomicInteger()
        PreloadScheduler.workerForTest = { queued += it } // 模拟执行器里还排着
        PreloadScheduler.downloadForTest = { downloads += it.hash; true }
        PreloadScheduler.backfillForTest = { backfills.incrementAndGet() }
        val songs = (1..12).map { song("h$it") }
        TrackWatcher.updateQueue(songs, startIndex = 0)
        val current = "kugou-h1"

        PreloadScheduler.trigger(current)
        assertEquals(1, queued.size, "切歌触发了预载")

        WatcherTestSupport.stopIdle()
        queued.forEach { it.run() } // 执行器这才轮到它

        assertTrue(downloads.isEmpty(), "监听都停了，不该再为旧队列下载：$downloads")
        assertEquals(0, backfills.get(), "更不该往宿主队列里回填地址")
    }

    @Test
    fun `下载途中监听停了：这一首下完就收手，不回填宿主队列，也不接着下载`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val downloads = AtomicInteger()
        val backfills = AtomicInteger()
        PreloadScheduler.downloadForTest = { song ->
            if (downloads.incrementAndGet() == 1) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            true
        }
        PreloadScheduler.backfillForTest = { backfills.incrementAndGet() }
        PreloadScheduler.workerForTest = { task ->
            Thread {
                task.run()
                done.countDown()
            }.apply { isDaemon = true }.start()
        }
        val songs = (1..12).map { song("h$it") }
        TrackWatcher.updateQueue(songs, startIndex = 0)

        PreloadScheduler.trigger("kugou-h1")
        assertTrue(entered.await(5, TimeUnit.SECONDS), "第一首应当正在下载")

        WatcherTestSupport.stopIdle()
        release.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS), "这一批应当已经收尾")

        assertEquals(1, downloads.get(), "正在下载的那一首下完就收手，不再下载后面的")
        assertEquals(0, backfills.get(), "监听停了之后下完的这首不许再回填宿主队列")
    }

    /**
     * 第四轮变异 P2h 存活（2026-12-16）：原来的两条用例停用都发生在下载途中（循环里就被代际守卫挡下），
     * 没覆盖「本批最后一首刚刚下完、循环已经结束，停用发生在批末配额维护之前」。
     * 那一刻如果还去维护，豁免名单是按 stop() 清空后的空队列算的，等于没有邻位保护、可能把正要听的歌淘汰掉。
     * 队列只放两首：窗口里只有 h2 这一首要下，下完后循环自然结束、直达批末守卫。
     */
    @Test
    fun `最后一首下完就停用监听：批末的配额维护也不做`() {
        val quotaRuns = AtomicInteger()
        val downloads = AtomicInteger()
        PreloadScheduler.quotaMaintenanceForTest = { quotaRuns.incrementAndGet() }
        PreloadScheduler.downloadForTest = { downloads.incrementAndGet(); true }
        // 唯一一首下完、回填之前插件停用（TrackWatcher.stop → PreloadScheduler.cancel）
        PreloadScheduler.backfillForTest = { WatcherTestSupport.stopIdle() }
        PreloadScheduler.workerForTest = { it.run() } // 同步跑完这一批
        val songs = (1..2).map { song("h$it") }
        TrackWatcher.updateQueue(songs, startIndex = 0)

        PreloadScheduler.trigger("kugou-h1")

        assertEquals(1, downloads.get(), "这一批只有 h2 要下（当前曲目不在预载窗口里）")
        assertEquals(0, quotaRuns.get(), "监听已经停了：批末不得再按空队列做配额淘汰")
    }
}
