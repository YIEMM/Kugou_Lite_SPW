package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.ListenStatsApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [UserStatsPage] 的纯逻辑测试（第二阶段 T-G）。
 *
 * 页面本身只做组合（不触网、不算业务）；可测的规则全部抽成 internal 顶层函数：
 * - 听歌时长格式化（MD3 _formatTotalDuration 同口径）；
 * - 偏好权重的提交 JSON（MD3 _buildWeightJson / _buildSongLangJson 同口径：选中 100、
 *   未选保持服务端值且 >50 压回 50、服务端没出现过的未选标签不提交；song_lang 固定
 *   标签序 + 未知标签原样保留）；
 * - 官方约束校验（语种不可全部屏蔽；加大 DJ 时不可屏蔽翻唱）；
 * - 月度 VIP 记录的当月过滤（只显示概念版 svip）；
 * - 排行类型文案。
 */
class UserStatsLogicTest {

    // ------------------------------------------------------------ 时长

    @Test
    fun `时长格式化_天小时分`() {
        assertEquals("0 分钟", formatListenDuration(0))
        assertEquals("0 分钟", formatListenDuration(-5))
        assertEquals("5 分钟", formatListenDuration(300))
        assertEquals("1小时3分", formatListenDuration(3600 + 180))
        assertEquals("2天3小时", formatListenDuration(2 * 86400 + 3 * 3600 + 59 * 60))
    }

    // ------------------------------------------------------------ 偏好权重 JSON

    @Test
    fun `语言风格权重_选中100_未选压回50_未知未选不提交`() {
        val server = mapOf("1" to 100, "2" to 80, "9" to 30)
        val json = buildWeightJson(selected = setOf("2", "5"), serverMap = server)
        // 选中 → 100；服务端 >50 的未选压回 50；服务端 ≤50 的保持；5 是新选的要带上；
        // 服务端没有的「未选标签」不提交（官方示例只带选中的 100 与已知降权的 50）
        // 顺序与 MD3 一致：服务端已有键按原序在前，服务端没有的新选中项追加在后
        assertEquals("""{"1":50,"2":100,"9":30,"5":100}""", json)
    }

    @Test
    fun `歌曲推荐强度_固定标签序_未知标签保留`() {
        val server = mapOf("L1" to 100, "S9" to 100, "X7" to 20)
        val current = mutableMapOf("L2" to 0)   // 只改了 L2
        val json = buildSongLangJson(current, server)
        // 固定标签序：已知标签逐个给值（current → server → 50），服务端未知标签原样追加
        assertTrue(json.contains(""""L1":100"""), json)
        assertTrue(json.contains(""""L2":0"""), json)
        assertTrue(json.contains(""""S9":100"""), json)
        assertTrue(json.contains(""""X7":20"""), json)
        assertTrue(json.contains(""""L5":50"""), "未出现的已知标签默认 50")
        // 固定标签序：L1 < L2 < L5 < S9 < X7（未知标签在最后）
        val pos = listOf(json.indexOf(""""L1""""), json.indexOf(""""L2""""), json.indexOf(""""L5""""), json.indexOf(""""S9""""), json.indexOf(""""X7""""))
        assertTrue(pos.zipWithNext().all { (a, b) -> a < b }, "顺序：$pos")
    }

    @Test
    fun `偏好约束_语种不可全部屏蔽`() {
        val allBlocked = SONG_LANG_TAGS.associate { it.first to 0 }
        assertFalse(validateSongLang(allBlocked).isOk)
        assertTrue(validateSongLang(allBlocked).message.contains("语种"), "提示要说清原因")
        // 保留一个语种即可
        val keepOne = allBlocked.toMutableMap().also { it["L1"] = 50 }
        assertTrue(validateSongLang(keepOne).isOk)
    }

    @Test
    fun `偏好约束_加大DJ时不可屏蔽翻唱`() {
        val m = SONG_LANG_TAGS.associate { it.first to 50 }.toMutableMap()
        m["S9"] = 100
        assertTrue(validateSongLang(m).isOk, "只加大 DJ、翻唱默认 → 合法")
        m["T1"] = 0
        assertFalse(validateSongLang(m).isOk)
        assertTrue(validateSongLang(m).message.contains("翻唱"))
        // DJ 默认时屏蔽翻唱是允许的
        m["S9"] = 50
        assertTrue(validateSongLang(m).isOk)
    }

    @Test
    fun `偏好权重默认值_服务端没给的标签视为50`() {
        // 服务端 songLang 为空 → 全部 50；给了的夹紧到 0..100
        val initial = initialSongLang(emptyMap())
        assertEquals(SONG_LANG_TAGS.associate { it.first to 50 }, initial)
        val clamped = initialSongLang(mapOf("L1" to 500, "L2" to -3, "S9" to 100))
        assertEquals(100, clamped["L1"])
        assertEquals(0, clamped["L2"])
        assertEquals(100, clamped["S9"])
        assertEquals(50, clamped["T1"])
    }

    // ------------------------------------------------------------ 月度记录

    @Test
    fun `月度记录_只取当月概念版svp`() {
        val entries = listOf(
            ListenStatsApi.VipRecordEntry("2026-12-01", "svip"),
            ListenStatsApi.VipRecordEntry("2026-12-05", "tvip"),   // 畅听不算打卡（必须独占一天：与 svip 同日的话过滤与否结果相同，变异自检抓到过）
            ListenStatsApi.VipRecordEntry("2026-11-30", "svip"),   // 上个月
            ListenStatsApi.VipRecordEntry("2026-12-07", "svip"),   // 与第一条同日重复
            ListenStatsApi.VipRecordEntry("2026-12-20", "svip"),
        )
        assertEquals(setOf(1, 7, 20), receivedDaysOfMonth(entries, year = 2026, month = 12))
        assertFalse(5 in receivedDaysOfMonth(entries, year = 2026, month = 12), "tvip 那天不算")
        // 换到 11 月看：只有 11-30 的 svip 算
        assertEquals(setOf(30), receivedDaysOfMonth(entries, year = 2026, month = 11))
        assertTrue(receivedDaysOfMonth(emptyList(), 2026, 12).isEmpty())
    }

    // ------------------------------------------------------------ 文案

    @Test
    fun `排行类型文案`() {
        assertEquals(listOf("最近一周", "全部累计"), RANKING_TYPES.map { it.second })
    }
    // ------------------------------------------------------------ 已购分页状态机（PurchasedPaging）
    //
    // HANDOFF §18 / U2：续拉失败**页码不动**、按钮变「第 N 页加载失败，点击重试」；
    // 首屏失败给「加载失败 + 点击重试」。这些规则以前散在 Composable 的 if 里（且重试写成
    // page++，失败那页永远丢了），抽成纯状态机钉死。

    /** 进入页面：要请求的是第 1 页，处于空闲。 */
    @Test
    fun `分页_初始状态请求第1页`() {
        val p = purchasedPagingInitial<String>()
        assertEquals(1, p.nextPageToLoad)
        assertEquals(PurchasedPaging.Phase.IDLE, p.phase)
        assertTrue(p.visible.isEmpty())
        assertFalse(p.canLoadMore, "还没拿到数据，不能触发「加载更多」")
    }

    /** 首屏成功：替换列表、记下 total；还有更多则可继续，要请求的页前进到 2。 */
    @Test
    fun `分页_首屏成功_替换列表并前进`() {
        val p = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, listOf("a", "b"), 5)
        assertEquals(listOf("a", "b"), p.visible)
        assertEquals(5, p.total)
        assertEquals(PurchasedPaging.Phase.IDLE, p.phase)
        assertTrue(p.canLoadMore)
        assertEquals(2, p.nextPageToLoad)
    }

    /** 续页成功：追加而不是替换，页码继续前进。 */
    @Test
    fun `分页_续页成功_追加并前进`() {
        val p = purchasedPagingInitial<String>()
            .beginLoad().onPageLoaded(1, listOf("a", "b"), 6)
            .beginLoad().onPageLoaded(2, listOf("c", "d"), 6)
        assertEquals(listOf("a", "b", "c", "d"), p.visible)
        assertEquals(3, p.nextPageToLoad)
        assertTrue(p.canLoadMore)
        assertEquals(PurchasedPaging.Phase.IDLE, p.phase)
    }

    /**
     * 核心规则：续拉失败后页码**不动**，重试仍请求同一页；成功后才前进。
     * （lead 点名；变异自检抓过早期实现的重试 page++）
     */
    @Test
    fun `分页_续拉失败_页码不动_重试仍请求同一页_成功后才前进`() {
        val before = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, listOf("a", "b"), 10)
        val failed = before.beginLoad().onPageFailed("boom")
        assertEquals(2, failed.nextPageToLoad, "失败后要重拉的仍是第 2 页")
        assertTrue(failed.moreFailed, "按钮应变成「第 2 页加载失败，点击重试」")
        assertEquals(listOf("a", "b"), failed.visible, "已加载的不丢")
        assertFalse(failed.canLoadMore, "失败态下走的是「重试」而不是「加载更多」")
        assertEquals(PurchasedPaging.Phase.IDLE, failed.phase)
        // 重试：仍请求第 2 页
        val retrying = failed.beginLoad()
        assertEquals(2, retrying.nextPageToLoad)
        assertEquals(PurchasedPaging.Phase.LOADING_MORE, retrying.phase)
        assertFalse(retrying.moreFailed, "重试中清除失败标记（按钮变「正在加载…」）")
        // 再失败一次：页码还是 2
        assertEquals(2, retrying.onPageFailed("again").nextPageToLoad)
        // 成功：才前进到第 3 页
        val recovered = retrying.onPageLoaded(2, listOf("c"), 10)
        assertEquals(listOf("a", "b", "c"), recovered.visible)
        assertEquals(3, recovered.nextPageToLoad)
        assertFalse(recovered.moreFailed)
    }

    /**
     * 并发重复触发不重复请求：已在加载中时 beginLoad() 返回原状态（页码、phase 都不变）。
     * 真机上 Compose 重组 / 连点会让同一个回调触发两次，没有这道闸就会同一页拉两遍、列表重复。
     */
    @Test
    fun `分页_加载中重复触发不重复请求`() {
        val loading = purchasedPagingInitial<String>().beginLoad()
        assertEquals(PurchasedPaging.Phase.LOADING_FIRST, loading.phase)
        // 必须是**引用**相等，不能只比值：状态机是值对象，去掉闸后 copy 出来的实例所有字段
        // 都相同、equals 照样过（变异自检抓到过）。UI 的 loadMore() 正是靠 `target === paging`
        // 判断「这次没有真的发起」，所以「原样返回」是契约的一部分。
        assertSame(loading, loading.beginLoad(), "首屏在飞时再触发：原样返回，不重复发起")
        assertEquals(1, loading.nextPageToLoad)

        val more = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, listOf("a"), 9).beginLoad()
        assertEquals(PurchasedPaging.Phase.LOADING_MORE, more.phase)
        assertSame(more, more.beginLoad(), "续页在飞时再触发：原样返回，不重复发起")
        assertEquals(2, more.nextPageToLoad)
        assertFalse(more.canLoadMore, "在飞时「加载更多」按钮不显示")
    }

    /** 边界：到达 total 停；上游没给 total（0）退化为无更多，不无限加载；total 比已加载还小也停。 */
    @Test
    fun `分页_total边界_到达则停_缺失则无更多`() {
        val done = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, listOf("a", "b"), 2)
        assertFalse(done.canLoadMore, "已加载 = total → 到底")
        assertEquals(2, done.nextPageToLoad, "到底后页码停在第 1 页成功态（不再触发）")

        val noTotal = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, listOf("a"), 0)
        assertFalse(noTotal.canLoadMore, "上游没给 total → 无更多，不无限加载")

        val weird = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, listOf("a", "b"), 1)
        assertFalse(weird.canLoadMore, "total 比已加载还小（口径漂移）也不许继续")

        // total 在后到的页面才出现：以最新为准
        val late = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, listOf("a"), 0)
        assertFalse(late.canLoadMore)
        val lateMore = late.beginLoad().onPageLoaded(2, listOf("b"), 99)
        assertEquals(99, lateMore.total)
        assertTrue(lateMore.canLoadMore)
    }

    /** 首屏失败：整块显示失败 + 重试；重试回到干净的第 1 页，并递增 epoch 驱动 effect 重拉。 */
    @Test
    fun `分页_首屏失败_重试从第1页重来`() {
        val failed = purchasedPagingInitial<String>().beginLoad().onPageFailed("boom")
        assertTrue(failed.firstScreenFailed)
        assertFalse(failed.moreFailed, "首屏失败不是「续拉失败」")
        assertEquals("boom", failed.error)
        assertFalse(failed.canLoadMore)
        assertEquals(PurchasedPaging.Phase.IDLE, failed.phase)
        val retried = failed.retryFirstScreen()
        assertEquals(1, retried.nextPageToLoad)
        assertFalse(retried.firstScreenFailed)
        assertEquals(listOf<String>(), retried.visible, "重试首屏清空旧数据（不给半截列表）")
        assertEquals(0, retried.total)
        assertEquals(1, retried.epoch, "epoch 递增，驱动 LaunchedEffect 重新拉首屏")
        assertEquals(PurchasedPaging.Phase.IDLE, retried.phase)
    }

    /**
     * 迟到的旧结果（页码不是当前在等的那一页）被丢弃，不污染列表。
     *
     * 这里也钉住了「首屏重拉不翻倍」在真实时序下的表现：列表已有 2 页、正在等第 3 页时，
     * 一个迟到的第 1 页结果回来 —— 必须丢弃，而不是追加成 [a, b, c, x, y] 或覆盖成 [x, y]。
     * （状态机的不变式：没有页成功过 ⟹ visible 为空，所以「第 1 页结果 vs 非空 visible」
     * 只可能是迟到结果，走丢弃而不是替换分支。）
     */
    @Test
    fun `分页_迟到结果不污染列表`() {
        val twoPages = purchasedPagingInitial<String>()
            .beginLoad().onPageLoaded(1, listOf("a", "b"), 9)
            .beginLoad().onPageLoaded(2, listOf("c"), 9)
        assertEquals(listOf("a", "b", "c"), twoPages.visible)

        val loading3 = twoPages.beginLoad()
        assertEquals(PurchasedPaging.Phase.LOADING_MORE, loading3.phase)
        assertEquals(3, loading3.nextPageToLoad)
        // 迟到的第 1 页结果：页码 1 ≠ 正在等的 3 → 丢弃
        assertSame(loading3, loading3.onPageLoaded(1, listOf("x", "y"), 9), "丢弃 = 原样返回")
        assertEquals(listOf("a", "b", "c"), loading3.visible, "列表不变，不翻倍也不被覆盖")
        assertEquals(3, loading3.nextPageToLoad, "页码不动")
        // 超前的第 4 页同理丢弃
        assertSame(loading3, loading3.onPageLoaded(4, listOf("z"), 9), "丢弃 = 原样返回")
        // 失败的迟到回调也不该把状态改坏：onPageFailed 不带页码，由 UI 的代号比对拦截（见 PagedSection）
    }

    /** 首屏成功但一条都没有：是合法的「没买过」，不是失败。 */
    @Test
    fun `分页_成功但为空_不是失败`() {
        val p = purchasedPagingInitial<String>().beginLoad().onPageLoaded(1, emptyList(), 0)
        assertFalse(p.firstScreenFailed)
        assertTrue(p.isEmpty)
        assertFalse(p.canLoadMore)
    }
}
