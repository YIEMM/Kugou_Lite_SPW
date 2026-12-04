package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 歌手页「一次拉全」分页判定的回归测试（P1）。
 *
 * ## 要防的事
 *
 * 1. `/artist/audios` 早期**不返回 total**，只能靠「本批是否拉满」判断，
 *    一旦判错，第 31 首之后永远不加载（界面看上去只有 30 首）。
 * 2. 服务端可能**少回**（版权屏蔽占位被过滤成 30 → 28），此时「没拉满」
 *    不代表到底，有 total 就必须按 total 判。
 * 3. 没有任何停止条件时，循环会一直请求空页 —— 空批必须无条件停。
 * 4. 头部歌手 1000+ 首，必须靠页上限兜住，否则一串请求会触发频控。
 */
class ArtistPagingTest {

    // ---------------------------------------------------------------- 有 total

    /** total 恰好等于一页：拉满 30 条且 total=30 → 已经全了，不要再请求。 */
    @Test
    fun `total 恰好拉满一页时不再续拉`() {
        assertFalse(
            artistSongsHasMore(loadedCount = 30, pageSize = 30, lastBatchSize = 30, total = 30),
        )
    }

    /** total 超出一页：30/31 → 还差 1 首，必须继续。 */
    @Test
    fun `total 超出一页时必须续拉`() {
        assertTrue(
            artistSongsHasMore(loadedCount = 30, pageSize = 30, lastBatchSize = 30, total = 31),
        )
    }

    /** 大 total：第一页 30 / 总计 1247（头部歌手），继续。 */
    @Test
    fun `total 远大于已加载时继续`() {
        assertTrue(
            artistSongsHasMore(loadedCount = 30, pageSize = 30, lastBatchSize = 30, total = 1247),
        )
    }

    /** 服务端本页少回（28 < 30）但 total=100 → **不能**因为没拉满就停。 */
    @Test
    fun `有 total 时本页少回也要续拉`() {
        assertTrue(
            artistSongsHasMore(loadedCount = 28, pageSize = 30, lastBatchSize = 28, total = 100),
        )
    }

    /** 最后一页不满：已加载 100 / total 100，即便本批只有 10 条也停。 */
    @Test
    fun `已加载达到 total 时停下`() {
        assertFalse(
            artistSongsHasMore(loadedCount = 100, pageSize = 30, lastBatchSize = 10, total = 100),
        )
    }

    /** total 为 0 视为未知，退回「本批是否拉满」判据。 */
    @Test
    fun `total 为 0 时退回满页判据`() {
        assertTrue(
            artistSongsHasMore(loadedCount = 30, pageSize = 30, lastBatchSize = 30, total = 0),
        )
    }

    // ------------------------------------------------------------- total 未知

    /** total 未知且本批拉满 → 保守认为还有下一页。 */
    @Test
    fun `total 未知且本批满页时续拉`() {
        assertTrue(
            artistSongsHasMore(loadedCount = 30, pageSize = 30, lastBatchSize = 30, total = null),
        )
    }

    /** total 未知且本批不满 → 视为到底。 */
    @Test
    fun `total 未知且本批不满页时停下`() {
        assertFalse(
            artistSongsHasMore(loadedCount = 12, pageSize = 30, lastBatchSize = 12, total = null),
        )
    }

    // ---------------------------------------------------------------- 停止条件

    /** 空批：无条件停（防死循环）。 */
    @Test
    fun `空批立即停止`() {
        assertFalse(
            artistSongsHasMore(loadedCount = 60, pageSize = 30, lastBatchSize = 0, total = 500),
        )
        assertFalse(
            artistSongsHasMore(loadedCount = 60, pageSize = 30, lastBatchSize = 0, total = null),
        )
    }

    // ------------------------------------------------------------ 异常值/负数

    /** 负数 total（脏数据）按未知处理，不能让判定变成 true 无限拉。 */
    @Test
    fun `负数 total 按未知处理`() {
        // 负数 total + 不满页 → 停
        assertFalse(
            artistSongsHasMore(loadedCount = 12, pageSize = 30, lastBatchSize = 12, total = -1),
        )
        // 负数 total + 满页 → 仍然按保守判据继续（下次空批会自然停）
        assertTrue(
            artistSongsHasMore(loadedCount = 30, pageSize = 30, lastBatchSize = 30, total = -1),
        )
    }

    /** pageSize 非法（0 / 负数）时直接停，避免除零与死循环。 */
    @Test
    fun `非法 pageSize 直接停止`() {
        assertFalse(
            artistSongsHasMore(loadedCount = 30, pageSize = 0, lastBatchSize = 30, total = 100),
        )
        assertFalse(
            artistSongsHasMore(loadedCount = 30, pageSize = -30, lastBatchSize = 30, total = 100),
        )
    }

    /** 负数 lastBatchSize（理论上不该出现）视为空批，停。 */
    @Test
    fun `负数批次大小视为空批`() {
        assertFalse(
            artistSongsHasMore(loadedCount = 30, pageSize = 30, lastBatchSize = -5, total = 100),
        )
    }

    /** loadedCount 为负（脏数据）时保守停。 */
    @Test
    fun `负数已加载数保守停止`() {
        assertFalse(
            artistSongsHasMore(loadedCount = -1, pageSize = 30, lastBatchSize = 30, total = 100),
        )
    }

    // ------------------------------------------------------------- 页上限保护

    /** 上限内继续。 */
    @Test
    fun `未达上限时允许继续翻页`() {
        assertTrue(shouldContinueArtistPaging(pageIndex = 1, maxPages = ARTIST_MAX_PAGES))
        assertTrue(shouldContinueArtistPaging(pageIndex = ARTIST_MAX_PAGES - 1, maxPages = ARTIST_MAX_PAGES))
    }

    /** 达到上限立即停 —— 头部歌手 1000+ 首也只拉 10 页，避免频控与卡顿。 */
    @Test
    fun `达到页上限时停止`() {
        assertFalse(shouldContinueArtistPaging(pageIndex = ARTIST_MAX_PAGES, maxPages = ARTIST_MAX_PAGES))
        assertFalse(shouldContinueArtistPaging(pageIndex = ARTIST_MAX_PAGES + 5, maxPages = ARTIST_MAX_PAGES))
    }

    /** 上限本身异常（0 / 负数）时不允许翻页。 */
    @Test
    fun `非法页上限时停止`() {
        assertFalse(shouldContinueArtistPaging(pageIndex = 1, maxPages = 0))
        assertFalse(shouldContinueArtistPaging(pageIndex = 1, maxPages = -1))
    }

    /** pageIndex 非法（0 / 负数）时不允许翻页。 */
    @Test
    fun `非法页码时停止`() {
        assertFalse(shouldContinueArtistPaging(pageIndex = 0, maxPages = 10))
        assertFalse(shouldContinueArtistPaging(pageIndex = -3, maxPages = 10))
    }

    // ------------------------------------------------------------ 剩余数量提示

    /** total 已知：给出精确剩余数（用于「正在加载剩余 N 首…」）。 */
    @Test
    fun `total 已知时给出剩余数`() {
        assertEquals(17, artistRemainingHint(loadedCount = 30, total = 47))
    }

    /** total 未知 / 已拉满：不显示剩余数（不要瞎猜）。 */
    @Test
    fun `total 未知或已拉满时无剩余数`() {
        assertNull(artistRemainingHint(loadedCount = 30, total = null))
        assertNull(artistRemainingHint(loadedCount = 30, total = 0))
        assertNull(artistRemainingHint(loadedCount = 30, total = 30))
        assertNull(artistRemainingHint(loadedCount = 40, total = 30))
    }
}
