package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 外部平台歌单导入（POST /import/playlist）。
 *
 * 对接 Rust 边车 `modules/import_playlist.rs`，支持：
 * - 提交外部歌单分享链接（网易云 / QQ 音乐 / 酷我等，由酷狗云端解析）
 * - 查询云端导入任务列表与匹配进度
 */
object ImportPlaylistApi {

    private const val TAG = "import_playlist"

    private val URL_REGEX = Regex("https?://[^\\s\"'<>，。！？、；：（）【】]+")

    data class ImportTask(
        val id: String,
        val name: String,
        val status: Int,
        val statusText: String,
        val totalCount: Int,
        val successCount: Int,
        val missedCount: Int,
        val createTime: String = "",
    )

    data class SubmitResult(
        val ok: Boolean,
        val taskId: String = "",
        val message: String = "",
    )

    fun extractUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return URL_REGEX.find(trimmed)?.value?.trimEnd('.', ',', ';', ')', ']', '}') ?: trimmed
    }

    fun addLinkTask(rawInput: String, source: Int = 3): SubmitResult {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return SubmitResult(false, message = "请先登录酷狗账号")
        }
        val url = extractUrl(rawInput)
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return SubmitResult(false, message = "请输入有效的 http/https 歌单分享链接")
        }
        val resp = KugouApi.postJsonAllowBizError(
            "/import/playlist",
            mapOf(
                "operation" to "add_task",
                "task_type" to "0",
                "url" to url,
                "source" to source.toString(),
            ),
        ) ?: return SubmitResult(false, message = KugouApi.lastError ?: "网络异常，请稍后重试")

        val root = JsonLite.asObject(resp.body)
        val status = intOrNull(root?.get("status")) ?: -1
        val errCode = intOrNull(root?.get("error_code"))
            ?: intOrNull(root?.get("errcode"))
            ?: intOrNull(root?.get("err_code"))
            ?: 0
        val ok = (status == 1 || resp.httpStatus in 200..299) && errCode == 0
        val dataObj = JsonLite.asObject(root?.get("data"))
        val taskId = JsonLite.asString(dataObj?.get("id"))
            ?: JsonLite.asString(dataObj?.get("task_id"))
            ?: JsonLite.asString(dataObj?.get("taskid"))
            ?: ""
        val msg = JsonLite.asString(root?.get("error_msg"))
            ?: JsonLite.asString(root?.get("errmsg"))
            ?: JsonLite.asString(root?.get("error"))
            ?: if (ok) "导入任务已提交，酷狗云端正在解析匹配" else "提交失败（错误码 $errCode）"
        Diag.info(TAG, "提交外部歌单导入：ok=$ok code=$errCode taskId=$taskId")
        return SubmitResult(ok, taskId, msg)
    }

    fun queryTasks(page: Int = 1, pageSize: Int = 20): List<ImportTask>? {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return null
        }
        val resp = KugouApi.postJsonAllowBizError(
            "/import/playlist",
            mapOf(
                "operation" to "query_task",
                "page" to page.coerceAtLeast(1).toString(),
                "pagesize" to pageSize.coerceIn(1, 50).toString(),
                "show_missed" to "1",
            ),
        ) ?: return null

        val root = JsonLite.asObject(resp.body) ?: return emptyList()
        val dataObj = JsonLite.asObject(root["data"]) ?: root
        val rawList = JsonLite.asArray(dataObj["list"])
            ?: JsonLite.asArray(dataObj["tasks"])
            ?: JsonLite.asArray(dataObj["info"])
            ?: JsonLite.asArray(root["list"])
            ?: emptyList()

        return rawList.mapNotNull { item ->
            val m = JsonLite.asObject(item) ?: return@mapNotNull null
            val id = firstNonBlank(m, "id", "task_id", "taskid", "listid")
            val name = firstNonBlank(m, "list_name", "name", "title", "url")
                .ifBlank { if (id.isNotBlank()) "导入任务 #$id" else "外部歌单导入" }
            val status = intOrNull(m["status"])
                ?: intOrNull(m["state"])
                ?: intOrNull(m["task_status"])
                ?: 0
            val total = intOrNull(m["total_num"])
                ?: intOrNull(m["total"])
                ?: intOrNull(m["song_count"])
                ?: 0
            val success = intOrNull(m["success_num"])
                ?: intOrNull(m["match_num"])
                ?: intOrNull(m["matched_count"])
                ?: 0
            val missed = intOrNull(m["missed_num"])
                ?: intOrNull(m["fail_num"])
                ?: (total - success).coerceAtLeast(0)
            val createTime = firstNonBlank(m, "create_time", "add_time", "created_at")
            ImportTask(
                id = id.ifBlank { name },
                name = name,
                status = status,
                statusText = mapStatusText(status, firstNonBlank(m, "status_msg", "msg")),
                totalCount = total.coerceAtLeast(0),
                successCount = success.coerceAtLeast(0),
                missedCount = missed.coerceAtLeast(0),
                createTime = createTime,
            )
        }
    }

    private fun mapStatusText(status: Int, fallback: String): String {
        if (fallback.isNotBlank()) return fallback
        return when (status) {
            0 -> "排队中"
            1 -> "解析导入中"
            2, 200 -> "已完成"
            3, -1 -> "导入失败"
            else -> "处理中 ($status)"
        }
    }

    private fun intOrNull(v: Any?): Int? =
        if (v == null) null else JsonLite.asInt(v, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }

    private fun firstNonBlank(map: Map<String, Any?>, vararg keys: String): String {
        for (k in keys) {
            val v = JsonLite.asString(map[k])?.trim().orEmpty()
            if (v.isNotEmpty() && v != "0") return v
        }
        return ""
    }
}
