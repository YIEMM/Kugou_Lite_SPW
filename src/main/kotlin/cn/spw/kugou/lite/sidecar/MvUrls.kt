package cn.spw.kugou.lite.sidecar

/** MV 详情里界面要用的字段。 */
data class MvDetail(
    val videoId: String,
    /** MV 标题；接口没给时 null，界面回退成「歌手 - 歌名」的 MV。 */
    val title: String?,
    /** 时长（秒），0 表示未知。 */
    val durationSec: Int,
)

/**
 * /video/url 与 /video/detail 的解析 —— 纯逻辑，不触网。
 *
 * ## 两个必须写进代码注释的坑（都有测试钉死）
 *
 * 1. **响应 key 是 hash 的小写形式**。原样拿 hash 去查会 miss，只能退到「取第一个」，
 *    而「第一个」在多片源时未必是用户选的那一档。所以先按小写精确查，再兜底。
 * 2. **MV CDN 只支持 http**。fsmvpc.tx.kugou.com 这类域名没有 https，
 *    任何「顺手升级成 https 更安全」的改写都会让 libmpv 直接 source error。
 *    这里刻意原样返回，不做任何 scheme 归一。
 */
object MvUrls {

    /**
     * 取首个可用播放地址。优先按 [hash] 小写精确命中，其次取 data 里的第一条。
     *
     * @return null 表示拿不到可播地址 —— 调用方应显示「取地址失败」而不是空播放器
     */
    fun first(body: Map<String, Any?>?, hash: String): String? {
        val urls = all(body, hash)
        return urls.firstOrNull()
    }

    /**
     * 收集该 [hash] 的全部可用地址（主地址 + url + play_url + 备用列表），去重保序。
     *
     * 备用地址交给上层做「主地址失败再试下一个」，这里只负责收集。
     */
    fun all(body: Map<String, Any?>?, hash: String): List<String> {
        val data = JsonLite.asObject(body?.get("data")) ?: return emptyList()

        val entry = JsonLite.asObject(data[hash.lowercase()])
            ?: data.values.firstNotNullOfOrNull { JsonLite.asObject(it) }
            ?: return emptyList()

        val out = mutableListOf<String>()
        fun add(value: Any?) {
            val t = JsonLite.asString(value)?.trim() ?: return
            if (!t.startsWith("http://") && !t.startsWith("https://")) return
            if (!out.contains(t)) out += t
        }

        add(entry["downurl"])
        add(entry["url"])
        add(entry["play_url"])
        JsonLite.asArray(entry["backupdownurl"])?.forEach { add(it) }
        return out
    }

    /**
     * 解析 /video/detail 响应。
     *
     * 响应形状：data 可能是数组（取首项）或对象，也可能没有 data 直接是详情本身。
     */
    fun detail(body: Map<String, Any?>?, videoId: String): MvDetail {
        val root = body ?: return MvDetail(videoId, null, 0)
        val data = root["data"]
        val node = when {
            data is List<*> -> JsonLite.asObject(data.firstOrNull())
            data is Map<*, *> -> JsonLite.asObject(data)
            else -> root
        } ?: root

        val title = JsonLite.asString(node["title"])?.trim()?.takeIf { it.isNotEmpty() }
        return MvDetail(
            videoId = videoId,
            title = title,
            durationSec = durationSeconds(node),
        )
    }

    /**
     * 时长归一成秒：timelength 是毫秒，duration 可能是秒。
     *
     * 先看 duration（秒），没有再看 timelength（毫秒）。
     */
    private fun durationSeconds(node: Map<String, Any?>): Int {
        val duration = JsonLite.asInt(node["duration"], 0)
        if (duration > 0) return duration
        val millis = JsonLite.asLong(node["timelength"], 0L)
        if (millis <= 0L) return 0
        return (millis / 1000L).toInt()
    }
}
