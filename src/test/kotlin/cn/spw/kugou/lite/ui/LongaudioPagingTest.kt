package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.LongaudioApi.LongaudioAudio
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 有声书分页 / 章节列表的纯逻辑测试（TDD 先行，T-H）。
 *
 * 判定全部抽成纯函数放在 LongaudioPaging.kt 里，页面只负责编排 —— 与
 * SearchPagingTest / ArtistPagingTest / HistoryPagingTest 同一思路。
 */
class LongaudioPagingTest {

    private fun audio(
        hash: String,
        name: String = "章节",
        albumAudioId: String = "",
        canPlay: Boolean = true,
    ) = LongaudioAudio(
        hash = hash,
        name = name,
        author = "演播人",
        durationSec = 60,
        coverTemplate = null,
        albumAudioId = albumAudioId,
        albumId = "202415911",
        canPlay = canPlay,
    )

    // ------------------------------------------------ 下一页页码

    @Test
    fun `已请求1页则下一页是2`() {
        assertEquals(2, audiobookNextPage(1))
        assertEquals(4, audiobookNextPage(3))
    }

    @Test
    fun `未请求过任何页时下一页是1`() {
        assertEquals(1, audiobookNextPage(0))
        assertEquals(1, audiobookNextPage(-3))
    }

    // ------------------------------------------------ 去重合并

    @Test
    fun `新条目按原顺序追加到尾部`() {
        val merged = mergeDistinctByKey(listOf("A", "B"), listOf("C", "D")) { it }
        assertEquals(listOf("A", "B", "C", "D"), merged)
    }

    @Test
    fun `同键条目只保留首次出现`() {
        val merged = mergeDistinctByKey(listOf("A", "B"), listOf("B", "C")) { it }
        assertEquals(listOf("A", "B", "C"), merged)
    }

    @Test
    fun `键为空的条目无法判重一律保留`() {
        val merged = mergeDistinctByKey(listOf("A"), listOf("X", "Y")) { if (it == "X") "" else it.lowercase() }
        assertEquals(listOf("A", "X", "Y"), merged)
    }

    @Test
    fun `纯函数_不改写入参`() {
        val existing = listOf("A", "B")
        val merged = mergeDistinctByKey(existing, listOf("B", "C")) { it }
        assertEquals(listOf("A", "B"), existing)
        assertEquals(listOf("A", "B", "C"), merged)
    }

    @Test
    fun `空批次原样返回`() {
        val existing = listOf("A")
        assertEquals(existing, mergeDistinctByKey(existing, emptyList()) { it })
    }

    // ------------------------------------------------ 章节行

    @Test
    fun `章节行_过滤付费章节并保持原顺序`() {
        val rows = audiobookChapterRows(
            listOf(audio("H1", "第1集"), audio("H2", "第2集", canPlay = false), audio("H3", "第3集")),
        )
        assertEquals(listOf("第1集", "第3集"), rows.map { it.song.title })
        assertEquals(listOf(1, 3), rows.map { it.ordinal })
    }

    @Test
    fun `章节行_没有取流键的章节不进播放队列`() {
        val rows = audiobookChapterRows(
            listOf(audio("", "有album_audio_id", albumAudioId = "42"), audio("", "两个键都没有")),
        )
        assertEquals(listOf("有album_audio_id"), rows.map { it.song.title })
        assertTrue(rows.single().song.canStream)
    }

    @Test
    fun `章节行_按hash或album_audio_id去重`() {
        val rows = audiobookChapterRows(
            listOf(
                audio("H1", "首次"),
                audio("H1", "重复"),
                audio("", "首次id", albumAudioId = "9"),
                audio("", "同id重复", albumAudioId = "9"),
            ),
        )
        assertEquals(listOf("首次", "首次id"), rows.map { it.song.title })
    }


    @Test
    fun `章节行_hash与album_audio_id互为同一章时也去重`() {
        // 不同页对同一章给出的键可能不同：一页带 hash，另一页只有 album_audio_id。
        // 只按「优先用的那个键」判重会漏掉这种跨键重复，这里要求两种键都登记。
        val rows = audiobookChapterRows(
            listOf(
                audio("H1", "带hash", albumAudioId = "9"),
                audio("", "只有同id", albumAudioId = "9"),
                audio("", "另一章", albumAudioId = "10"),
            ),
        )
        assertEquals(listOf("带hash", "另一章"), rows.map { it.song.title })
    }

    @Test
    fun `章节行_序号是原始列表位置_付费章节占号`() {
        // 第 2、3 章付费被隐藏：可见行显示 1、4 —— 与书的真实章节号一致，缺口由提示说明
        val rows = audiobookChapterRows(
            listOf(audio("H1"), audio("H2", canPlay = false), audio("H3", canPlay = false), audio("H4")),
        )
        assertEquals(listOf(1, 4), rows.map { it.ordinal })
    }

    @Test
    fun `章节行_歌曲字段映射`() {
        val song = audiobookChapterRows(listOf(audio("H1", "第1集"))).single().song
        assertEquals("第1集", song.title)
        assertEquals("演播人", song.singer)
        assertEquals(60, song.durationSec)
        assertEquals("202415911", song.albumId)
        assertEquals("hash=H1", song.streamQuery)
    }

    @Test
    fun `章节行_空列表回空`() {
        assertTrue(audiobookChapterRows(emptyList()).isEmpty())
    }

    // ------------------------------------------------ 该不该发下一页

    @Test
    fun `还有下一页且空闲时允许加载`() {
        assertTrue(audiobookShouldLoadMore(hasMore = true, loading = false, failed = false, pagesLoaded = 1))
    }

    @Test
    fun `无下一页或加载中或上次失败时不重复发`() {
        assertFalse(audiobookShouldLoadMore(hasMore = false, loading = false, failed = false, pagesLoaded = 1))
        assertFalse(audiobookShouldLoadMore(hasMore = true, loading = true, failed = false, pagesLoaded = 1))
        // 失败后等用户点「点击重试」清掉标记再发：不自动重试，否则滚动事件会连环打失败请求
        assertFalse(audiobookShouldLoadMore(hasMore = true, loading = false, failed = true, pagesLoaded = 1))
    }

    @Test
    fun `达到页数上限时停止`() {
        assertTrue(
            audiobookShouldLoadMore(hasMore = true, loading = false, failed = false, pagesLoaded = AUDIOBOOK_MAX_PAGES - 1),
        )
        assertFalse(audiobookShouldLoadMore(hasMore = true, loading = false, failed = false, pagesLoaded = AUDIOBOOK_MAX_PAGES))
        assertFalse(audiobookShouldLoadMore(hasMore = true, loading = false, failed = false, pagesLoaded = AUDIOBOOK_MAX_PAGES + 5))
    }

    @Test
    fun `上限非法时停止`() {
        assertFalse(audiobookShouldLoadMore(hasMore = true, loading = false, failed = false, pagesLoaded = 1, maxPages = 0))
        assertFalse(audiobookShouldLoadMore(hasMore = true, loading = false, failed = false, pagesLoaded = 1, maxPages = -1))
    }

    // ------------------------------------------------ 文案

    @Test
    fun `专辑元信息_作者与集数`() {
        assertEquals("单田芳 · 320 集", audiobookAlbumMeta("单田芳", 320))
        assertEquals("单田芳", audiobookAlbumMeta("单田芳", 0))
        assertEquals("12 集", audiobookAlbumMeta(null, 12))
        assertEquals("", audiobookAlbumMeta(null, 0))
        assertEquals("", audiobookAlbumMeta("  ", 0))
    }

    @Test
    fun `隐藏付费章节提示`() {
        assertNull(audiobookHiddenChapterText(0))
        assertNull(audiobookHiddenChapterText(-2))
        assertEquals("已隐藏 3 个付费章节", audiobookHiddenChapterText(3))
    }
}
