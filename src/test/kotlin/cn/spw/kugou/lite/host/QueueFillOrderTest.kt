package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * G20「未载入歌曲」弹窗收口——纯函数测试。
 *
 * 用户反馈：预载已开启仍弹「未载入歌曲」（能播，弹窗别扭）。宿主在切歌瞬间
 * 立即按队列项 path 加载，path 未就绪即弹窗。三个收口：
 * ①建队同步预解析 startIndex+1（自动连播目标，收益最大，只多 1 次请求）；
 * ②PreloadScheduler 批次顺序 current+1 置顶（windowIndices.backIdx 本身按
 *   current+1 起序——测试验证该既有行为防回归）；
 * ③fillQueuePathsAsync 补齐顺序按「距当前下标的环距」升序（邻位优先，
 *   含前向回跳方向）。
 */
class QueueFillOrderTest {

    // ---------------- ③ 环距排序 ----------------

    @Test
    fun `环距排序邻位优先`() {
        // 当前=3，队列长 10：候选 {4,5,6, 2,1,0} 按环距排序 → 4(1),2(1),5(2),1(2),6(3),0(3)
        val sorted = QueueFillOrder.byRingDistance(current = 3, length = 10, candidates = listOf(4, 5, 6, 2, 1, 0))
        assertEquals(listOf(4, 2, 5, 1, 6, 0), sorted, "环距小的排前；同距时后向（自动连播方向）优先")
    }

    @Test
    fun `环距排序当前曲自身排除`() {
        val sorted = QueueFillOrder.byRingDistance(current = 3, length = 10, candidates = listOf(3, 4, 3, 2))
        assertTrue(3 !in sorted, "当前曲已在播，不参与补齐")
        assertEquals(listOf(4, 2), sorted)
    }

    @Test
    fun `环距排序去重且保序`() {
        val sorted = QueueFillOrder.byRingDistance(current = 0, length = 6, candidates = listOf(1, 5, 1, 4))
        assertEquals(listOf(1, 5, 4), sorted, "重复候选只保留一次")
    }

    @Test
    fun `环距排序单元素与空候选`() {
        assertEquals(emptyList(), QueueFillOrder.byRingDistance(current = 0, length = 0, candidates = listOf(1)))
        assertEquals(listOf(1), QueueFillOrder.byRingDistance(current = 0, length = 5, candidates = listOf(1)))
    }

    // ---------------- ② 批次置顶（既有行为回归锁定） ----------------

    @Test
    fun `预载批次current加1天然置顶`() {
        // windowIndices 的 backIdx 从 current+1 起序 → 批次下载顺序里
        // current+1 永远是第一个未缓存项（当前曲不在批内）
        val w = PreloadPolicy.windowIndices(
            current = 3, length = 12,
            backward = 7, forward = 3, fallbackBackward = 15,
            isCached = { false },
        )
        assertEquals(4, w.first(), "current+1 必须是批次第一首")
        assertTrue(3 !in w, "当前曲（已在播）不在预载批内")
        assertEquals(listOf(4, 5, 6, 7, 8, 9, 10, 2, 1, 0), w, "后向按距离升序在前，前向回跳按距离升序在后")
    }

    @Test
    fun `回退批次也保持current加1置顶`() {
        // 前向可载不足触发 fallback：批次=纯后向，current+1 仍居首
        val w = PreloadPolicy.windowIndices(
            current = 1, length = 5,
            backward = 3, forward = 5, fallbackBackward = 15,
            isCached = { false },
        )
        assertEquals(2, w.first(), "回退批次 current+1 仍置顶")
    }
}
