package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.DiscoverApi

/** 发现页区块「请求失败」交给界面的文案（界面会显示成「加载失败：<这句>」）。 */
internal const val DISCOVER_SECTION_FAILED_MESSAGE = "加载失败，请稍后重试"

/**
 * 发现页区块的请求结果 → 交给界面的列表（纯函数，带单测）。
 *
 * ## 为什么要有这一层（2026-12-13）
 *
 * [DiscoverApi.SectionResult.failed] 把「接口没成功」和「确实没有内容」分开了，但界面拿的
 * 仍然只是列表：以前失败被折成空列表，发现页三个区块（每日推荐 / 新歌速递 / 新碟上架）
 * 遇到网络抖动就整块折叠，既没有提示也没有重试入口。
 *
 * ## 规则
 *
 * - 成功：原样返回列表（空列表 = 确实没有，沿用界面既有的折叠 / 登录引导）。
 * - 失败且原因是未登录：也返回空列表 —— 界面既有的登录引导（「去登录」/「需要登录酷狗账号」）
 *   认的就是「成功的空列表」，口径不变；这种情况重试没有意义，不该显示成网络故障。
 * - 其它失败：抛异常，由 `MutableAsyncState.load` 包成失败态，界面显示「加载失败 + 点击重试」。
 *
 * @throws IllegalStateException 失败且不是未登录
 */
internal fun <T> discoverSectionList(result: DiscoverApi.SectionResult<T>): List<T> {
    if (result.failed && !result.needsLogin) error(DISCOVER_SECTION_FAILED_MESSAGE)
    return result.items
}
