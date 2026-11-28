package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// =====================================================================================
// 预载窗口算法（G10 修订版：双向跟随窗口 + 前向不足回退）。
//
// 需求（用户原话）：「跟随当前正在播放的歌曲，获取播放列表中当前播放的前 7 首
// + 后 7 首（如果前面的歌曲数量不足或已有缓存时，只获取后面的 15 首）」。
//
// 规格要点：
// 1. 以当前下标 i 为中心，向后最多 backward 首（优先，更可能被播到）、
//    向前最多 forward 首，跟随切歌滑动；
// 2. 已缓存/不可播项跳过：不进结果、不计向后窗口占位，但其数量参与
//    「前向不足」回退判定——前向候选 < forward 时向后扩到 fallbackBackward；
// 3. 优先级：先向后、再向前（预载顺序，不是集合顺序）；
// 4. 结果按下标升序返回（下载调度按此顺序，先近后远）。
// =====================================================================================
class PreloadPolicyTest {

    @Test
    fun `双向窗口取前7后7`() {
        // i=10，队列 30 首，全部未缓存
        val idx = PreloadPolicy.windowIndices(
            current = 10, length = 30, backward = 7, forward = 7, fallbackBackward = 15,
            isCached = { false },
        )
        // 向后 11..17（7 首，升序在前）+ 向前 9..3（7 首，升序在后）
        assertEquals((11..17).toList() + (3..9).toList().reversed(), idx)
    }

    @Test
    fun `前向数量不足时向后扩到15`() {
        // i=2：前面只有 0..1 共 2 首 < 7 → 向后扩到 15（3..17），前向仍载 0..1
        val idx = PreloadPolicy.windowIndices(
            current = 2, length = 30, backward = 7, forward = 7, fallbackBackward = 15,
            isCached = { false },
        )
        // 用户原话「只获取后面的15首」：回退时前向整体放弃
        assertEquals((3..17).toList(), idx)
        assertEquals(15, idx.size)
    }

    @Test
    fun `前向全部已缓存时向后扩到15`() {
        // i=5：前面 1..4 全已缓存 → 前向候选 0 < 7 → 向后扩 15
        val idx = PreloadPolicy.windowIndices(
            current = 5, length = 30, backward = 7, forward = 7, fallbackBackward = 15,
            isCached = { it in 1..4 },
        )
        // 6..20 共 15 首；前面全已缓存无候选
        assertEquals((6..20).toList(), idx)
    }

    @Test
    fun `当前是最后一首时只向前`() {
        val idx = PreloadPolicy.windowIndices(
            current = 29, length = 30, backward = 7, forward = 7, fallbackBackward = 15,
            isCached = { false },
        )
        assertEquals((22..28).toList().reversed(), idx)
    }

    @Test
    fun `向后再向前补齐总占位`() {
        // 最后一首且前面很多：前向候选 28 个 >= 7，不触发回退
        val idx = PreloadPolicy.windowIndices(
            current = 29, length = 30, backward = 7, forward = 7, fallbackBackward = 15,
            isCached = { false },
        )
        assertTrue(idx.none { it >= 29 }, "不得包含当前曲目自身")
        assertTrue(idx.none { it < 0 }, "不得越界")
    }

    @Test
    fun `向后数量为0时不预载`() {
        val idx = PreloadPolicy.windowIndices(
            current = 10, length = 30, backward = 0, forward = 7, fallbackBackward = 15,
            isCached = { false },
        )
        assertEquals(emptyList(), idx)
    }

    @Test
    fun `已缓存项不占向后窗口位`() {
        // i=10，11..13 已缓存：向后窗口跨过它们取 14..20（前向候选充足不回退）
        val idx = PreloadPolicy.windowIndices(
            current = 10, length = 30, backward = 7, forward = 7, fallbackBackward = 15,
            isCached = { it in 11..13 },
        )
        assertEquals((14..20).toList(), idx.take(7))
        // 前向照常：9..3 从近到远
        assertEquals((3..9).toList().reversed(), idx.drop(7))
    }
}
