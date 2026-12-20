package cn.spw.kugou.lite.ui

/**
 * 已购列表的分页状态机（纯逻辑，可单测）。
 *
 * ## 为什么抽出来
 *
 * 这些规则以前散在 Composable 的 if 里，其中「续拉失败」的重试写成了 `page++`：第 3 页
 * 加载失败后点重试会去拉第 4 页，第 3 页永远丢了 —— 违反 HANDOFF §18 / U2 的
 * 「续拉失败页码不动、按钮变重试」。还有「首屏重试时 page=0→1 让 LaunchedEffect 多启动
 * 一轮」「加载中重复触发会同一页拉两遍」两处隐患。抽成纯状态机后由 UserStatsLogicTest 钉死。
 *
 * ## 核心不变量
 *
 * - **[loadedPages] 只在成功时前进**：[nextPageToLoad] = loadedPages + 1，所以失败后页码天然不动；
 * - [phase] 表示「有没有一次请求在飞」：在飞时 [beginLoad] 原样返回，不重复请求；
 * - 首屏失败与续拉失败是两种态（[firstScreenFailed] / [moreFailed]），界面分别给
 *   「加载失败，点击重试」和「第 N 页加载失败，点击重试」。
 *
 * UI 只负责：组合时读状态画界面；事件回调里 `paging = paging.beginLoad()` 然后调接口，
 * 结果回来再 `paging = paging.onPageLoaded(...)` / `onPageFailed(...)`。
 */
internal data class PurchasedPaging<T>(
    /** 已加载、要显示的条目（首屏替换、续页追加）。 */
    val visible: List<T> = emptyList(),
    /** 上游 total；0 = 上游没给（此时不再继续加载，不无限翻）。 */
    val total: Int = 0,
    /** 已成功加载到第几页（0 = 还没有任何一页成功）。 */
    val loadedPages: Int = 0,
    val phase: Phase = Phase.IDLE,
    /** 最近一次首屏失败的原因（界面显示用）。 */
    val error: String? = null,
    /** 最近一次「加载更多」失败（页码不动，等重试）。 */
    val moreFailed: Boolean = false,
    /** 首屏重试计数：UI 用它做 LaunchedEffect 的 key，重试时递增以重新拉第 1 页。 */
    val epoch: Int = 0,
) {
    enum class Phase { IDLE, LOADING_FIRST, LOADING_MORE }

    /** 下一次要请求的页码。失败不改它，所以重试仍是同一页。 */
    val nextPageToLoad: Int get() = loadedPages + 1

    /** 是否显示「加载更多」按钮：空闲、没有待重试的失败、上游给了 total 且还没加载够。 */
    val canLoadMore: Boolean
        get() = phase == Phase.IDLE && !moreFailed && total > 0 && visible.size < total

    val firstScreenFailed: Boolean get() = phase == Phase.IDLE && error != null && loadedPages == 0

    val isEmpty: Boolean get() = phase == Phase.IDLE && loadedPages > 0 && visible.isEmpty()

    /**
     * 发起一次加载。**已在飞时原样返回**（不重复请求）：真机上 Compose 重组 / 连点会让
     * 同一个回调触发两次，没有这道闸就会同一页拉两遍、列表出现重复条目。
     *
     * 「原样返回」指**同一实例**（`===`），UI 的 loadMore() 靠它判断这次没有真的发起；
     * 不要改成 copy 一个值相同的新实例。
     */
    fun beginLoad(): PurchasedPaging<T> {
        if (phase != Phase.IDLE) return this
        // 发起（含失败后的重试）时清掉失败态：界面在飞期间显示「正在加载…」，
        // 不继续显示「加载失败，点击重试」；真失败了 onPageFailed 会再置回来。
        return copy(
            phase = if (loadedPages == 0) Phase.LOADING_FIRST else Phase.LOADING_MORE,
            error = null,
            moreFailed = false,
        )
    }

    /** 一页成功：第 1 页替换、其余追加；页码前进；清掉失败态。 */
    fun onPageLoaded(page: Int, items: List<T>, total: Int): PurchasedPaging<T> {
        // 迟到的旧结果（page 不是当前要加载的那一页）直接丢弃，不污染列表
        if (page != nextPageToLoad) return this
        val merged = if (page <= 1) items else visible + items
        // total 以最新一次为准；上游某一页没带（0）时保留之前的值，不要把已知总数抹掉
        val knownTotal = if (total > 0) total else this.total
        return copy(
            visible = merged,
            total = knownTotal,
            loadedPages = page,
            phase = Phase.IDLE,
            error = null,
            moreFailed = false,
        )
    }

    /** 一页失败：页码不动。首屏失败与续拉失败分别记。 */
    fun onPageFailed(error: String? = null): PurchasedPaging<T> = copy(
        phase = Phase.IDLE,
        // 续拉失败只置标记（界面按 nextPageToLoad 写「第 N 页加载失败」）；首屏失败记原因
        moreFailed = loadedPages > 0,
        error = if (loadedPages > 0) null else (error ?: this.error ?: "加载失败")
    )

    /** 首屏重试：清空数据回到第 1 页，epoch 递增以驱动 effect 重拉。 */
    fun retryFirstScreen(): PurchasedPaging<T> = copy(
        visible = emptyList(),
        total = 0,
        loadedPages = 0,
        phase = Phase.IDLE,
        error = null,
        moreFailed = false,
        epoch = epoch + 1,
    )
}

/** 初始状态（泛型由调用点推断；不做成 val 是为了避免 `PurchasedPaging<Nothing>` 的类型推断坑）。 */
internal fun <T> purchasedPagingInitial(): PurchasedPaging<T> = PurchasedPaging()
