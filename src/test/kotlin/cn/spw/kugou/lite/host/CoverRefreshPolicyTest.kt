package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 首次播放「没有封面、没有歌词」的判定（用户反馈）。
 *
 * ## 现场
 *
 * 用户反馈：播放 Overdose 时没有封面、没有歌词；**先放别的歌再回来放它就正常**。
 * 日志显示首次切歌时封面帧与 .lrc 都是刚写进去的：
 *
 * ```
 * 21:57:25.287 [cache] 已缓存 D7E890…-128.mp3（3080 KB）
 * 21:57:25.331 [id3]   已写入封面帧（80220 字节）
 * 21:57:25.339 [cache] 已写入逐字歌词（7782 字符）
 * 21:57:25.341 [play]  已更新队列项「Overdose」path=本地
 * 21:57:25.343 [play]  已重建音频源并播放「Overdose」
 * ```
 *
 * 也就是说：**写入磁盘没问题，但宿主是在写入完成「之前/同时」开始读的**。
 * 宿主的封面链路是 `PlaybackService.refreshCurrentCover`
 * → `TagParser.readImage(path)`。这里是首次播放：封面帧还没落盘宿主就读了，
 * 读早了就停在 ♪ 占位，所以要显式重读。第二次播放时帧早已落盘，切歌那次
 * 读取直接成功 —— 所以才出现「第二次播放就正常」。
 *
 * 注意不是「读不到就一直占位、等下一次切歌才重读」：单独切歌时通常没事，
 * 快速连切时才会一直占位，成因是宿主的命令排队（见下方 `coverAction` 一节）。
 *
 * 参考实现 Salt-Extend-Online 的 `PlaybackCoverRefresh` 印证了这一点：
 * 写完 artwork 后必须在 **UI 线程**显式调 `refreshCurrentCover()`。
 *
 * ## 判定
 *
 * 只在「元数据本次被写入」时才需要刷新：
 * - 首次下载并写入封面/歌词 → 需要刷新
 * - 命中完整缓存、无需写入 → 不需要（避免每次切歌都重解码封面）
 *
 * 以上是 `shouldRefresh` 的判定；切歌时对封面要管到哪一步，见下方 `coverAction` 一节。
 */
class CoverRefreshPolicyTest {

    @Test
    fun `首次写入封面后需要刷新`() {
        assertTrue(CoverRefreshPolicy.shouldRefresh(coverWritten = true, lyricsWritten = false))
    }

    @Test
    fun `首次写入歌词后需要刷新`() {
        assertTrue(CoverRefreshPolicy.shouldRefresh(coverWritten = false, lyricsWritten = true))
    }

    @Test
    fun `两者都写入时需要刷新`() {
        assertTrue(CoverRefreshPolicy.shouldRefresh(coverWritten = true, lyricsWritten = true))
    }

    @Test
    fun `命中完整缓存不刷新`() {
        assertFalse(CoverRefreshPolicy.shouldRefresh(coverWritten = false, lyricsWritten = false))
    }

    @Test
    fun `同一首在冷却期内不重复刷新`() {
        val p = CoverRefreshPolicy.Cooldown(cooldownMs = 5_000)
        assertTrue(p.shouldRefresh("kugou-A", nowMs = 0), "首次写入应刷新")
        assertFalse(p.shouldRefresh("kugou-A", nowMs = 2_000), "冷却期内不重复刷新")
        assertTrue(p.shouldRefresh("kugou-B", nowMs = 2_500), "换曲目立刻放行")
        assertTrue(p.shouldRefresh("kugou-A", nowMs = 6_000), "冷却过后允许再次刷新")
    }

    // ---------------------------------------------------------------------
    // 切歌时对封面要管到哪一步（coverAction / followUp / shouldWaitForHostApply）
    //
    // 真机与宿主 1.20.0 字节码（2026-12-05）的结论：宿主每收到一次重读都会播一次
    // 「切歌」过渡动画；它只在非托管加载时自己读封面。地址从空占位补上时插件要重建
    // 音源，那是托管加载、宿主不读 —— 所以先等宿主应用队列项、再重建、最后由插件
    // 直接重读。地址变了或近期写过元数据没有重建，宿主可能自己读到，只需事后探测
    // （宿主没有封面才重读）。地址和文件都没变就什么都不做。
    // ---------------------------------------------------------------------

    @Test
    fun `切歌前是空占位时先等宿主应用再重建`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.REBUILD_AND_REFRESH_COVER,
            CoverRefreshPolicy.coverAction(pathWasBlank = true, pathChanged = true, msSinceMetadataWrite = null),
        )
    }

    @Test
    fun `空占位时即使刚写过元数据也走同一条路`() {
        // 空占位的前提下「先等宿主应用再重建」是必须的，与元数据写没写无关
        assertEquals(
            CoverRefreshPolicy.CoverAction.REBUILD_AND_REFRESH_COVER,
            CoverRefreshPolicy.coverAction(pathWasBlank = true, pathChanged = true, msSinceMetadataWrite = 0L),
        )
    }

    @Test
    fun `地址变化时事后探测封面`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.ENSURE_COVER,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = true, msSinceMetadataWrite = 60_000L),
        )
    }

    @Test
    fun `地址变化时即使没有写入记录也事后探测`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.ENSURE_COVER,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = true, msSinceMetadataWrite = null),
        )
    }

    @Test
    fun `地址不变且 3 秒前写过元数据时事后探测`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.ENSURE_COVER,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = false, msSinceMetadataWrite = 3_000L),
        )
    }

    @Test
    fun `地址不变且上次写入在 15 秒前时什么都不做`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.NONE,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = false, msSinceMetadataWrite = 15_000L),
        )
    }

    @Test
    fun `地址不变且上次写入在 60 秒前时什么都不做`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.NONE,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = false, msSinceMetadataWrite = 60_000L),
        )
    }

    @Test
    fun `地址不变且没有写入记录时什么都不做`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.NONE,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = false, msSinceMetadataWrite = null),
        )
    }

    @Test
    fun `地址不变且写入间隔为负时什么都不做`() {
        assertEquals(
            CoverRefreshPolicy.CoverAction.NONE,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = false, msSinceMetadataWrite = -1L),
        )
    }

    @Test
    fun `边界：地址不变且恰好 10 秒前有写入仍探测`() {
        // 这个时间戳是全局的，任何曲目的写入都会刷新它，所以它只决定「要不要去检查」
        val window = CoverRefreshPolicy.RECENT_METADATA_WRITE_WINDOW_MS
        assertEquals(10_000L, window)
        assertEquals(
            CoverRefreshPolicy.CoverAction.ENSURE_COVER,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = false, msSinceMetadataWrite = window),
        )
        assertEquals(
            CoverRefreshPolicy.CoverAction.NONE,
            CoverRefreshPolicy.coverAction(pathWasBlank = false, pathChanged = false, msSinceMetadataWrite = window + 1),
        )
    }

    // ---- 重建/补 play 之后做什么（followUp）----
    //
    // 宿主 1.20.0 字节码：插件重建音源是「托管加载」，宿主在 onLoaded 里跳过封面读取
    // （managed == true 时直接 return）。所以重建之后探针等不到宿主自读，只会白等到
    // 截止；若上一首的封面还留在 imageBitmapOwner 里，探针还会判「已有封面」而永不
    // 重读、显示错封面。重建之后必须由插件直接重读。

    @Test
    fun `重建音源之后直接重读封面，不走探针`() {
        assertEquals(
            CoverRefreshPolicy.FollowUp.REFRESH_NOW,
            CoverRefreshPolicy.followUp(CoverRefreshPolicy.CoverAction.REBUILD_AND_REFRESH_COVER, coverRefreshable = true),
        )
    }

    @Test
    fun `只探测不重建时事后探测封面`() {
        // 没有重建音源：宿主可能自己读到，立刻重读会和它重复发射、多一次过渡动画
        assertEquals(
            CoverRefreshPolicy.FollowUp.PROBE,
            CoverRefreshPolicy.followUp(CoverRefreshPolicy.CoverAction.ENSURE_COVER, coverRefreshable = true),
        )
    }

    @Test
    fun `不需要管封面时之后什么都不做`() {
        assertEquals(
            CoverRefreshPolicy.FollowUp.NOTHING,
            CoverRefreshPolicy.followUp(CoverRefreshPolicy.CoverAction.NONE, coverRefreshable = true),
        )
    }

    @Test
    fun `文件没有封面帧时之后什么都不做`() {
        // 重读也读不出图，只会多一次动画
        for (action in CoverRefreshPolicy.CoverAction.entries) {
            assertEquals(
                CoverRefreshPolicy.FollowUp.NOTHING,
                CoverRefreshPolicy.followUp(action, coverRefreshable = false),
                "$action",
            )
        }
    }

    // ---- 重建之前等不等宿主应用队列项（shouldWaitForHostApply）----
    //
    // 等是为了插件自己那次重读能读到已应用的队列项（refreshCurrentCover 读的是
    // player.currentMediaItem）；重建本身不依赖这次等待。

    @Test
    fun `重建后要重读封面时才等宿主应用队列项`() {
        assertTrue(
            CoverRefreshPolicy.shouldWaitForHostApply(
                itemSent = true,
                action = CoverRefreshPolicy.CoverAction.REBUILD_AND_REFRESH_COVER,
                coverRefreshable = true,
            ),
        )
    }

    @Test
    fun `没有封面可重读时不等`() {
        assertFalse(
            CoverRefreshPolicy.shouldWaitForHostApply(
                itemSent = true,
                action = CoverRefreshPolicy.CoverAction.REBUILD_AND_REFRESH_COVER,
                coverRefreshable = false,
            ),
            "不等也能正常起播；白等只是让起播晚 100–200ms",
        )
    }

    @Test
    fun `没有队列项可等时不等`() {
        assertFalse(
            CoverRefreshPolicy.shouldWaitForHostApply(
                itemSent = false,
                action = CoverRefreshPolicy.CoverAction.REBUILD_AND_REFRESH_COVER,
                coverRefreshable = true,
            ),
        )
    }

    @Test
    fun `只探测不重建时不用等`() {
        assertFalse(
            CoverRefreshPolicy.shouldWaitForHostApply(
                itemSent = true,
                action = CoverRefreshPolicy.CoverAction.ENSURE_COVER,
                coverRefreshable = true,
            ),
        )
        assertFalse(
            CoverRefreshPolicy.shouldWaitForHostApply(
                itemSent = true,
                action = CoverRefreshPolicy.CoverAction.NONE,
                coverRefreshable = true,
            ),
        )
    }
}
