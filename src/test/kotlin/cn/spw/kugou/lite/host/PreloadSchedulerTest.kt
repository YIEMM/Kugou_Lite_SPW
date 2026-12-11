package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// =====================================================================================
// G10 预载调度器（TDD）：切歌时按 PreloadPolicy 窗口串行预载队列曲目。
// 三条审查红线：开关关 → 零下载调用；已缓存跳过；single-flight（同一时刻
// 至多 1 首在载，绝不并发轰带宽）。全部经注入桩验证，不触网。
// =====================================================================================
class PreloadSchedulerTest {

    private fun song(hash: String, title: String = "t$hash") =
        Song(
            fileName = "s - $title", title = title, singer = "s", hash = hash,
            durationSec = 200, imageUrl = null, fileSize = 0L, payType = 0, albumName = null,
        )

    @AfterTest
    fun 归还桩() {
        PreloadScheduler.resetForTest()
        cn.spw.kugou.lite.sidecar.Settings.resetForTest()
    }

    /** 搭一个 10 首队列、当前在第 3 首（下标 2）的桩环境，返回下载计数器。 */
    private fun stubEnv(cachedHashes: Set<String> = emptySet()): AtomicInteger {
        val list = (0 until 10).map { song("H$it") }
        val downloads = AtomicInteger(0)
        PreloadScheduler.queueForTest = { list }
        PreloadScheduler.cachedProbeForTest = { it.hash in cachedHashes }
        PreloadScheduler.downloadForTest = { downloads.incrementAndGet(); true }
        // 同步 runner：trigger 立即跑完任务（代际逻辑仍生效）
        PreloadScheduler.workerForTest = { it.run() }
        return downloads
    }

    @Test
    fun `每下好一首就回填一次队列地址`() {
        // 预载只把文件放进缓存、不回填队列地址，是「切歌必提示未载入歌曲」的根因。
        // 每首下完立刻回填：一批十几首，限速时要几分钟，用户一切歌这批就作废，
        // 等到批末才回填等于大多数字时候不回填。
        val backfills = AtomicInteger(0)
        cn.spw.kugou.lite.sidecar.Settings.setPreload(true, 7)
        val downloads = stubEnv()
        PreloadScheduler.backfillForTest = { backfills.incrementAndGet() }
        PreloadScheduler.trigger("kugou-H2")
        assertTrue(downloads.get() > 0, "前置条件：这批确实下了东西")
        assertEquals(downloads.get(), backfills.get(), "下了几首就回填几次")
    }

    @Test
    fun `回填抛异常不影响预载本身`() {
        cn.spw.kugou.lite.sidecar.Settings.setPreload(true, 7)
        val downloads = stubEnv()
        PreloadScheduler.backfillForTest = { error("回填炸了") }
        PreloadScheduler.trigger("kugou-H2")
        assertTrue(downloads.get() > 0, "下载照常完成")
    }

    @Test
    fun `开关关闭时零下载调用`() {
        cn.spw.kugou.lite.sidecar.Settings.setPreload(false, 7)
        val downloads = stubEnv()
        PreloadScheduler.trigger("kugou-H2")
        assertEquals(0, downloads.get(), "开关关必须零下载")
    }

    @Test
    fun `数量配置控制向后预载`() {
        // 必须选「前向充足」的位置（前向 15 首 ≥ forward=7）：PreloadPolicy 在
        // 前向不足时会回退为向后 15 首——那是算法的正确行为，不该在这里测。
        val list = (0 until 30).map { song("H$it") }
        val downloads = AtomicInteger(0)
        PreloadScheduler.queueForTest = { list }
        PreloadScheduler.cachedProbeForTest = { false }
        PreloadScheduler.downloadForTest = { downloads.incrementAndGet(); true }
        PreloadScheduler.workerForTest = { it.run() }
        cn.spw.kugou.lite.sidecar.Settings.setPreload(true, 2)
        PreloadScheduler.trigger("kugou-H15")
        // 用户可配的是**向后**数（用户原话「后 7 首可调」）；向前固定 7 首。
        // count=2 → 向后 2 + 向前 7 = 9 次下载。
        assertEquals(9, downloads.get(), "count=2 → 向后 2 首 + 向前固定 7 首")
    }

    @Test
    fun `已缓存曲目跳过下载`() {
        cn.spw.kugou.lite.sidecar.Settings.setPreload(true, 7)
        val downloads = stubEnv(cachedHashes = setOf("H3", "H4"))
        PreloadScheduler.trigger("kugou-H2")
        assertEquals(5, downloads.get(), "已缓存的 H3/H4 跳过，其余 5 首下载")
    }

    @Test
    fun `未知曲目零动作`() {
        cn.spw.kugou.lite.sidecar.Settings.setPreload(true, 7)
        val downloads = stubEnv()
        PreloadScheduler.trigger("kugou-UNKNOWN")
        assertEquals(0, downloads.get(), "当前曲不在队列时不预载")
    }

    @Test
    fun `数量为 0 等效关闭`() {
        cn.spw.kugou.lite.sidecar.Settings.setPreload(true, 0)
        val downloads = stubEnv()
        PreloadScheduler.trigger("kugou-H2")
        assertEquals(0, downloads.get(), "count=0 不预载")
    }

    @Test
    fun `预载任务串行执行不并发`() {
        cn.spw.kugou.lite.sidecar.Settings.setPreload(true, 7)
        val list = (0 until 10).map { song("H$it") }
        val concurrent = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        PreloadScheduler.queueForTest = { list }
        PreloadScheduler.cachedProbeForTest = { false }
        PreloadScheduler.downloadForTest = {
            val now = concurrent.incrementAndGet()
            maxConcurrent.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            Thread.sleep(5)  // 制造重叠窗口
            concurrent.decrementAndGet()
            true
        }
        // 模拟真实单线程执行器：逐个 run（串行）
        PreloadScheduler.workerForTest = { it.run() }
        PreloadScheduler.trigger("kugou-H2")
        assertTrue(maxConcurrent.get() <= 1, "同一时刻至多 1 首在载（single-flight）")
    }
}
