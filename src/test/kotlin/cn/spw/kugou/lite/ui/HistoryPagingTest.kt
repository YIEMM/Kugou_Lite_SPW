package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.JsonLite
import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 播放历史「bp 游标翻页」纯逻辑的回归测试（TDD 先行）。
 *
 * ## 锁定四条规则
 *
 * 1. **合并去重键 = 歌曲身份（hash，空则 album_audio_id）+ ot**。翻页边界的服务端窗口
 *    可能重叠，同一条记录只留一份；同一首歌不同 ot 是两次播放，必须都保留。
 *    合并后整体按 ot 降序（服务端不保证时间序），入参不被改写。
 * 2. **到底 / 停拉判定**：没有游标、加载中、上次失败未重试、游标不前进、上一页整页重复、
 *    超页数上限 → 不拉。游标不前进 = 回来的游标与刚请求用的游标相同，再拉还是同一页（死循环）；
 *    整页重复 = 合并后没有新增，游标 A→B→A 震荡时只能靠它停下。
 * 3. **失败页不是空页**：`ExploreApi.parseHistoryPage(null)` 是 failed，UI 据此保留
 *    旧数据、游标不前进（这里只钉住纯逻辑层：失败 → shouldLoadMore 为 false）。
 * 4. **footer 几何判定**：footer 顶部进入视口（含 200px 提前量）即触发，与
 *    SearchPage / DiscoverAutoload 同款；视口高度非法时不触发。
 */
class HistoryPagingTest {

    /** 一条播放记录：`ot` 秒 + 最小 [Song]（只关心 hash / album_audio_id 身份）。 */
    private fun entry(ot: Long, hash: String, albumAudioId: String = "") = ExploreApi.HistoryEntry(
        ot = ot,
        song = Song(
            fileName = hash,
            title = "歌$hash",
            singer = "歌手",
            hash = hash,
            durationSec = 180,
            imageUrl = null,
            fileSize = 0,
            payType = 0,
            albumName = null,
            albumAudioId = albumAudioId,
        ),
    )

    // ------------------------------------------------------------ 合并去重

    @Test
    fun `合并_翻页重叠的同一条记录只留一份`() {
        val existing = listOf(entry(300, "H1"), entry(200, "H2"))
        val incoming = listOf(entry(200, "H2"), entry(100, "H3"))   // H2@200 与第 1 页末尾重叠
        val merged = mergeHistoryEntries(existing, incoming)
        assertEquals(listOf(300L, 200L, 100L), merged.map { it.ot })
        assertEquals(listOf("H1", "H2", "H3"), merged.map { it.song.hash })
    }

    @Test
    fun `合并_同一首歌不同ot是两次播放都保留`() {
        val merged = mergeHistoryEntries(listOf(entry(300, "H1")), listOf(entry(100, "H1")))
        assertEquals(listOf(300L, 100L), merged.map { it.ot })
    }

    @Test
    fun `合并_同一页内的重复也去重`() {
        val merged = mergeHistoryEntries(emptyList(), listOf(entry(300, "H1"), entry(300, "H1"), entry(200, "H2")))
        assertEquals(listOf(300L, 200L), merged.map { it.ot })
    }

    @Test
    fun `合并_hash为空时用albumAudioId做键`() {
        val a = entry(300, "", albumAudioId = "AA1")
        val dup = entry(300, "", albumAudioId = "AA1")
        val other = entry(300, "", albumAudioId = "AA2")
        assertEquals(listOf(a, other), mergeHistoryEntries(listOf(a), listOf(dup, other)))
    }

    @Test
    fun `合并_整体保持ot降序且不改写入参`() {
        // 服务端不保证时间序：第 2 页可能夹带比第 1 页末尾更新的另一条记录。
        // 入参故意用可变列表：实现若就地排序 / 就地去重，这里才抓得到
        val existing = mutableListOf(entry(300, "H1"), entry(100, "H2"))
        val incoming = mutableListOf(entry(200, "H3"))
        val existingBefore = existing.toList()
        val incomingBefore = incoming.toList()
        val merged = mergeHistoryEntries(existing, incoming)
        assertEquals(listOf(300L, 200L, 100L), merged.map { it.ot })
        assertEquals(listOf("H3", "H2"), merged.takeLast(2).map { it.song.hash })
        // 入参未被改写：与调用前的副本逐元素比较（引用 + 顺序）
        assertEquals(existingBefore.size, existing.size)
        existingBefore.indices.forEach { i -> assertSame(existingBefore[i], existing[i]) }
        incomingBefore.indices.forEach { i -> assertSame(incomingBefore[i], incoming[i]) }
    }

    @Test
    fun `合并_稳定排序不打乱同ot的既有顺序`() {
        // 5 条里 3 条同 ot（B / C / E 都是 200），且输入乱序：稳定降序只能是 D, B, C, E, A。
        // 若实现是「升序后反转」之类的不稳定排序，同 ot 组会变成 E, C, B
        val merged = mergeHistoryEntries(
            listOf(entry(100, "A"), entry(200, "B"), entry(200, "C"), entry(300, "D"), entry(200, "E")),
            emptyList(),
        )
        assertEquals(listOf(300L, 200L, 200L, 200L, 100L), merged.map { it.ot })
        assertEquals(listOf("D", "B", "C", "E", "A"), merged.map { it.song.hash })
    }

    @Test
    fun `合并_空入参回空`() {
        assertTrue(mergeHistoryEntries(emptyList(), emptyList()).isEmpty())
    }

    // ------------------------------------------------------------ 跨页同一天

    @Test
    fun `跨页同一天_合并后整体分组不会被拆成两组`() {
        // 以「今天正午」为锚点：第 1 页末尾与第 2 页开头落在同一天
        val zone = java.time.ZoneId.systemDefault()
        val noon = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toEpochSecond()
        val p1 = ExploreApi.parseHistoryPage(JsonLite.parse(
            """{"data":{"bp":"P2","songs":[
                {"ot":${noon - 3600},"info":{"name":"今天11点","hash":"H1"}},
                {"ot":${noon - 86_400},"info":{"name":"昨天12点","hash":"H2"}}]}}""",
        ))
        val p2 = ExploreApi.parseHistoryPage(JsonLite.parse(
            """{"data":{"songs":[
                {"ot":${noon - 7200},"info":{"name":"今天10点","hash":"H3"}},
                {"ot":${noon - 86_400 - 60},"info":{"name":"昨天11点59","hash":"H4"}}]}}""",
        ))

        // 反例：直接拼接两页各自的分组 → 今天 / 昨天 / 今天 / 昨天（4 组）
        val naive = ExploreApi.groupHistoryDays(p1.entries) + ExploreApi.groupHistoryDays(p2.entries)
        assertEquals(4, naive.size)

        val days = ExploreApi.groupHistoryDays(mergeHistoryEntries(p1.entries, p2.entries))
        assertEquals(listOf("今天", "昨天"), days.map { it.label })
        assertEquals(listOf("今天11点", "今天10点"), days[0].songs.map { it.title })
        assertEquals(listOf("昨天12点", "昨天11点59"), days[1].songs.map { it.title })
    }

    // ------------------------------------------------------------ 翻页判定

    @Test
    fun `翻页判定_有游标且空闲就拉`() {
        assertTrue(historyShouldLoadMore("B2", loading = false, failed = false, requestedBp = "B1", pagesLoaded = 2))
        // 首页不带 bp（requestedBp = null）→ 首页回来的游标一定能拉
        assertTrue(historyShouldLoadMore("B1", loading = false, failed = false, requestedBp = null, pagesLoaded = 1))
    }

    @Test
    fun `翻页判定_没有游标就不拉`() {
        assertFalse(historyShouldLoadMore(null, loading = false, failed = false, requestedBp = null, pagesLoaded = 1))
        assertFalse(historyShouldLoadMore("", loading = false, failed = false, requestedBp = null, pagesLoaded = 1))
    }

    @Test
    fun `翻页判定_加载中不重复发`() {
        assertFalse(historyShouldLoadMore("B2", loading = true, failed = false, requestedBp = "B1", pagesLoaded = 2))
    }

    @Test
    fun `翻页判定_上次失败未重试不拉`() {
        // 失败后游标不前进：必须等用户点「点击重试」（failed 清掉）才再发
        assertFalse(historyShouldLoadMore("B2", loading = false, failed = true, requestedBp = "B1", pagesLoaded = 2))
        assertTrue(historyShouldLoadMore("B2", loading = false, failed = false, requestedBp = "B1", pagesLoaded = 2))
    }

    @Test
    fun `翻页判定_游标不前进即停`() {
        // 服务端回的下一页游标 == 刚才请求用的游标 → 再拉还是同一页，死循环
        assertFalse(historyShouldLoadMore("B2", loading = false, failed = false, requestedBp = "B2", pagesLoaded = 2))
        assertTrue(historyShouldLoadMore("B3", loading = false, failed = false, requestedBp = "B2", pagesLoaded = 2))
    }

    @Test
    fun `翻页判定_整页重复即停`() {
        // 上一页回来全是重复（合并后没有新增）：游标 A→B→A 震荡、回显游标的变体
        // 每次都满足 nextBp != requestedBp，光靠「游标不前进」拦不住，会打到页数上限。
        // 停的只是自动翻页：用户重进页面会从首页重新拉
        assertFalse(
            historyShouldLoadMore(
                "A", loading = false, failed = false, requestedBp = "B", pagesLoaded = 3,
                lastPageAddedNothing = true,
            ),
        )
        // 同样的游标参数，上一页有新增 → 照常继续
        assertTrue(
            historyShouldLoadMore(
                "A", loading = false, failed = false, requestedBp = "B", pagesLoaded = 3,
                lastPageAddedNothing = false,
            ),
        )
    }

    @Test
    fun `翻页判定_达到页数上限就停`() {
        assertTrue(
            historyShouldLoadMore("B9", loading = false, failed = false, requestedBp = "B8", pagesLoaded = HISTORY_MAX_PAGES - 1),
        )
        assertFalse(
            historyShouldLoadMore("B9", loading = false, failed = false, requestedBp = "B8", pagesLoaded = HISTORY_MAX_PAGES),
        )
    }

    // ------------------------------------------------------------ footer 几何

    @Test
    fun `footer几何_进入视口含提前量才触发`() {
        assertFalse(historyFooterReached(footerY = 900f, rootHeightPx = 600))   // 视口下方 300px
        assertTrue(historyFooterReached(footerY = 700f, rootHeightPx = 600))    // 视口下方 100px，在 200px 提前量内
        assertTrue(historyFooterReached(footerY = 100f, rootHeightPx = 600))    // 已在视口内
    }

    @Test
    fun `footer几何_视口高度非法不触发`() {
        assertFalse(historyFooterReached(footerY = 100f, rootHeightPx = 0))
        assertFalse(historyFooterReached(footerY = 100f, rootHeightPx = -1))
    }

    @Test
    fun `footer几何_未布局的初值不触发`() {
        assertFalse(historyFooterReached(Float.POSITIVE_INFINITY, rootHeightPx = 600))
    }
}
