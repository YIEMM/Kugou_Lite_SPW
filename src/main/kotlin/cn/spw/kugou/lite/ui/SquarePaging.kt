package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.SquareApi
import cn.spw.kugou.lite.sidecar.SquarePlaylist

/**
 * 歌单广场「加载更多」的回包还能不能落到列表上。
 *
 * ## 为什么第一页之外的请求要自己防迟到（2026-12-12）
 *
 * 第一页走 `MutableAsyncState.load`，自带请求代号（BUG-13），迟到的旧回包会被丢弃。
 * 「加载更多」是手动追加，走的是裸 `ApiExec.run`，没有任何保护。两个真实场景：
 *
 * - 用户点了「加载更多」马上切 Tab：旧分类的第 2 页后到，被追加到**新分类**的
 *   列表后面 —— 上面是 A 的歌单，下面一半是 B 的；
 * - 回包到达前用户又切了回来：列表已重拉第一页，旧第 2 页这时才到，拼在后面，
 *   出现重复的歌单。
 *
 * 于是每次重新拉第一页（进页面 / 切 Tab）都换一个令牌，「加载更多」的回包
 * 只有令牌还一致时才落地。
 */
internal fun squareLoadMoreApplies(requestToken: Int, currentToken: Int): Boolean =
    requestToken == currentToken

/**
 * 把新的一页接到已有列表后面，按歌单 id 去重（已有的保持原位）。
 *
 * 上游翻页途中榜单顺序会变，相邻两页可能含同一个歌单；不去重网格里会出现两张一样的卡。
 */
internal fun appendSquarePage(loaded: List<SquarePlaylist>, page: SquareApi.SquarePage): List<SquarePlaylist> {
    if (page.items.isEmpty()) return loaded
    val seen = loaded.mapTo(HashSet()) { it.collectionId }
    return loaded + page.items.filter { seen.add(it.collectionId) }
}
