package cn.spw.kugou.lite.ui

/** 详情页「加载更多」之后的分页结论：页码记到哪、还算不算还有下一页。 */
internal data class DetailPageStep(val page: Int, val hasMore: Boolean)

/**
 * 详情页「加载更多」某一页**失败**之后的分页结论（2026-12-13）。
 *
 * ## 为什么失败要单独一支
 *
 * 续拉以前不区分成败：这一页失败（抛异常，或接口回 failed=true 的空页）也照样把页码加一，
 * 再按「这页 0 条」判成到底。一次网络抖动就让歌单 / 榜单在界面上半截结束：
 * 「加载更多」按钮随 hasMore 一起消失，头部还写着「声明 122 首」，用户没有任何办法续拉。
 * 广场页的「加载更多」早就是「失败不算翻过、按钮留着当重试」，这里补齐同一规则。
 *
 * ## 规则
 *
 * 失败的页不算「翻过」：页码停在失败之前，hasMore 保持真 —— 留着的「加载更多」就是重试入口，
 * 点下去请求的还是刚才失败的那一页。成功那一支仍由 [hasMoreAfterPage]（歌单 / 广场 / 专辑）
 * 或榜单自己的判据负责，不经过这里。
 *
 * @param pageBeforeRequest 发这次请求之前已经成功加载到第几页
 */
internal fun detailPageAfterFailedMore(pageBeforeRequest: Int): DetailPageStep =
    DetailPageStep(page = pageBeforeRequest, hasMore = true)
