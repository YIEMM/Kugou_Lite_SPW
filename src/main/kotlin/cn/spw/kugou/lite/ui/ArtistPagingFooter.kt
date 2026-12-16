package cn.spw.kugou.lite.ui

/**
 * 歌手页续拉页脚在**某一页失败**时显示的文案（纯函数，带单测）。
 *
 * ## 为什么失败提示要带「点击重试」（2026-12-13）
 *
 * 歌手页没有「加载更多」按钮，续拉是后台自动进行的，失败后只剩页脚一行字。
 * 以前失败同时把 hasMore 清掉，这行字就成了终态：列表停在半截，只能退出重进。
 * 现在失败的页不算「翻过」（见 [detailPageAfterFailedMore]），hasMore 保持真，
 * 这行字同时就是重试入口 —— 点下去请求的还是刚才失败的那一页。
 *
 * @param loaded 已经加载的条数
 * @param unit 条数单位（「首」/「张」）
 * @param loadError 失败原因
 * @param hasMore 失败之后是否还算有下一页；为假时不承诺重试（点了也不会发请求）
 */
internal fun artistMoreFailedHint(loaded: Int, unit: String, loadError: String, hasMore: Boolean): String {
    val base = "已加载 $loaded $unit，后续加载失败：$loadError"
    return if (hasMore) "$base，点击重试" else base
}
