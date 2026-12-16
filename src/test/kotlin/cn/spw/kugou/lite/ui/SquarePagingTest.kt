package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.JsonLite
import cn.spw.kugou.lite.sidecar.SquareApi
import cn.spw.kugou.lite.sidecar.SquarePlaylist
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 歌单广场的失败与迟到响应（2026-12-12，交接文档遗留缺陷）。
 *
 * - 请求失败被当成「这个分类暂时没有歌单」，没有重试入口；「加载更多」失败时
 *   连按钮都消失（hasNext 被清掉）；
 * - 「加载更多」的回包迟到后落到别的分类 / 新列表上。
 */
class SquarePagingTest {

    private fun playlist(id: String) = SquarePlaylist(
        name = "歌单$id",
        coverUrl = null,
        playCount = 0,
        collectionId = "collection_$id",
    )

    private fun page(vararg ids: String, hasNext: Boolean = true, failed: Boolean = false) =
        SquareApi.SquarePage(ids.map { playlist(it) }, hasNext, failed)

    // ---------------------------------------------------------------- 失败 ≠ 空

    @Test
    fun `无响应是失败不是空分类`() {
        val page = SquareApi.parsePlaylists(null)
        assertTrue(page.failed)
        assertTrue(page.items.isEmpty())
        assertFalse(page.hasNext)
    }

    @Test
    fun `有响应却没有数据区是失败`() {
        // 上游业务错误（status=0）就是这种形状
        val page = SquareApi.parsePlaylists(JsonLite.parse("""{"status":0,"error_code":30101}"""))
        assertTrue(page.failed)
    }

    @Test
    fun `成功但为空是空分类不是失败`() {
        val page = SquareApi.parsePlaylists(
            JsonLite.parse("""{"status":1,"data":{"special_list":[],"has_next":0}}"""),
        )
        assertFalse(page.failed)
        assertTrue(page.items.isEmpty())
    }

    @Test
    fun `正常响应解析出歌单`() {
        val page = SquareApi.parsePlaylists(
            JsonLite.parse(
                """{"status":1,"data":{"has_next":1,"special_list":[
                   {"specialname":"<em>流行</em>热歌","imgurl":"http://x/1.jpg","play_count":12000,
                    "global_collection_id":"collection_1"}]}}""",
            ),
        )
        assertFalse(page.failed)
        assertEquals(listOf("collection_1"), page.items.map { it.collectionId })
        assertEquals("流行热歌", page.items[0].name)
        assertTrue(page.hasNext)
    }

    @Test
    fun `标签无响应或没有数据区是失败`() {
        assertTrue(SquareApi.parseTagsPage(null).failed)
        assertTrue(SquareApi.parseTagsPage(JsonLite.parse("""{"status":0}""")).failed)
    }

    @Test
    fun `标签成功但为空不算失败`() {
        val page = SquareApi.parseTagsPage(JsonLite.parse("""{"status":1,"data":[]}"""))
        assertFalse(page.failed)
        assertTrue(page.groups.isEmpty())
    }

    // ---------------------------------------------------------------- 迟到的「加载更多」

    @Test
    fun `令牌一致时加载更多的回包才落地`() {
        assertTrue(squareLoadMoreApplies(requestToken = 3, currentToken = 3))
    }

    @Test
    fun `重新拉过第一页之后旧回包丢弃`() {
        // 点「加载更多」（令牌 3）→ 切 Tab 重拉第一页（令牌 4）→ 旧回包到达
        assertFalse(squareLoadMoreApplies(requestToken = 3, currentToken = 4))
    }

    @Test
    fun `追加时按歌单 id 去重且保持原有顺序`() {
        val loaded = listOf(playlist("1"), playlist("2"))
        val merged = appendSquarePage(loaded, page("2", "3"))
        assertEquals(listOf("collection_1", "collection_2", "collection_3"), merged.map { it.collectionId })
    }

    @Test
    fun `空页追加不改变列表`() {
        val loaded = listOf(playlist("1"))
        assertEquals(loaded, appendSquarePage(loaded, page()))
    }
}
