package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.util.Collections

/**
 * 酷狗账号黑名单管理（/blacklist/list、/blacklist）。
 *
 * 支持歌曲（label=song）与歌手（label=singer）两类黑名单的查看、添加与移出。
 * 网络请求全部经由 Rust 边车（modules/blacklist.rs），本文件仅负责参数拼装与防御性解析。
 */
object BlacklistApi {

    private const val TAG = "blacklist"

    enum class Label(val value: String, val displayName: String) {
        Song("song", "歌曲"),
        Singer("singer", "歌手"),
    }

    data class Entry(
        val id: String,
        val name: String,
        val singer: String = "",
        val hash: String = "",
        val mixSongId: String = "",
        val singerId: String = "",
        val label: Label,
    )

    data class PageResult(
        val items: List<Entry>,
        val total: Int,
        val hasMore: Boolean,
        val failed: Boolean = false,
        val errorMessage: String? = null,
    )

    data class ActionResult(
        val ok: Boolean,
        val message: String,
    )

    private val blockedSongHashes: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val blockedSingerIds: MutableSet<String> = Collections.synchronizedSet(HashSet())

    fun isSongBlocked(hash: String): Boolean = hash.isNotBlank() && blockedSongHashes.contains(hash.lowercase())

    fun isSingerBlocked(singerId: String): Boolean = singerId.isNotBlank() && blockedSingerIds.contains(singerId)

    fun list(label: Label, page: Int = 1, pageSize: Int = 50): PageResult {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return PageResult(emptyList(), 0, false, failed = true, errorMessage = "请先登录酷狗账号")
        }
        val root = KugouApi.getRaw(
            "/blacklist/list",
            mapOf(
                "label" to label.value,
                "page" to page.coerceAtLeast(1).toString(),
                "pagesize" to pageSize.coerceIn(1, 500).toString(),
            ),
        ) ?: return PageResult(
            emptyList(),
            0,
            false,
            failed = true,
            errorMessage = KugouApi.lastError ?: "加载黑名单失败",
        )
        val parsed = parsePage(root, label, page, pageSize)
        if (!parsed.failed) {
            if (label == Label.Song) {
                parsed.items.forEach { if (it.hash.isNotBlank()) blockedSongHashes.add(it.hash.lowercase()) }
            } else {
                parsed.items.forEach { if (it.singerId.isNotBlank()) blockedSingerIds.add(it.singerId) }
            }
        }
        return parsed
    }

    fun addSong(song: Song): ActionResult {
        val hash = song.hash.trim()
        if (hash.isBlank()) return ActionResult(false, "缺少歌曲标识")
        val res = edit(
            label = Label.Song,
            isDelete = false,
            params = buildMap {
                put("hash", hash)
                if (song.mixSongId.isNotBlank()) put("mixsongid", song.mixSongId)
                val displayName = song.title.ifBlank { song.fileName }
                if (displayName.isNotBlank()) put("name", displayName)
            },
        )
        if (res.ok) blockedSongHashes.add(hash.lowercase())
        return res
    }

    fun removeSong(hash: String, mixSongId: String = "", name: String = ""): ActionResult {
        val h = hash.trim()
        if (h.isBlank() && mixSongId.isBlank()) return ActionResult(false, "缺少歌曲标识")
        val res = edit(
            label = Label.Song,
            isDelete = true,
            params = buildMap {
                if (h.isNotBlank()) put("hash", h)
                if (mixSongId.isNotBlank()) put("mixsongid", mixSongId)
                if (name.isNotBlank()) put("name", name)
            },
        )
        if (res.ok && h.isNotBlank()) blockedSongHashes.remove(h.lowercase())
        return res
    }

    fun addSinger(singerId: String, name: String): ActionResult {
        val sid = singerId.trim()
        if (sid.isBlank()) return ActionResult(false, "缺少歌手 ID")
        val res = edit(
            label = Label.Singer,
            isDelete = false,
            params = buildMap {
                put("singerid", sid)
                if (name.isNotBlank()) put("name", name.trim())
            },
        )
        if (res.ok) blockedSingerIds.add(sid)
        return res
    }

    fun removeSinger(singerId: String, name: String = ""): ActionResult {
        val sid = singerId.trim()
        if (sid.isBlank()) return ActionResult(false, "缺少歌手 ID")
        val res = edit(
            label = Label.Singer,
            isDelete = true,
            params = buildMap {
                put("singerid", sid)
                if (name.isNotBlank()) put("name", name.trim())
            },
        )
        if (res.ok) blockedSingerIds.remove(sid)
        return res
    }

    private fun edit(label: Label, isDelete: Boolean, params: Map<String, String>): ActionResult {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return ActionResult(false, "请先登录酷狗账号")
        }
        val fullParams = buildMap {
            put("label", label.value)
            put("isDelete", if (isDelete) "1" else "0")
            putAll(params)
        }
        val body = KugouApi.getJsonAllowBizError("/blacklist", fullParams, noCache = true)
            ?: return ActionResult(false, KugouApi.lastError ?: "网络异常，请稍后重试")
        val root = JsonLite.asObject(body.body)
        val status = intOrNull(root?.get("status")) ?: -1
        val errCode = intOrNull(root?.get("error_code"))
            ?: intOrNull(root?.get("errcode"))
            ?: intOrNull(root?.get("err_code"))
            ?: 0
        val ok = (status == 1 || body.httpStatus in 200..299) && errCode == 0
        val msg = JsonLite.asString(root?.get("error_msg"))
            ?: JsonLite.asString(root?.get("errmsg"))
            ?: JsonLite.asString(root?.get("error"))
            ?: if (ok) "" else "操作失败（错误码 $errCode）"
        Diag.info(TAG, "${if (isDelete) "移出" else "加入"}${label.displayName}黑名单：ok=$ok code=$errCode")
        return ActionResult(ok, msg)
    }

    internal fun parsePage(root: Any?, label: Label, page: Int, pageSize: Int): PageResult {
        val obj = JsonLite.asObject(root) ?: return PageResult(emptyList(), 0, false, failed = true, errorMessage = "加载黑名单失败，请稍后重试")
        val dataObj = JsonLite.asObject(obj["data"]) ?: obj
        val rawList = JsonLite.asArray(dataObj["list"])
            ?: JsonLite.asArray(dataObj["info"])
            ?: JsonLite.asArray(dataObj["items"])
            ?: JsonLite.asArray(obj["list"])
            ?: emptyList()
        val total = intOrNull(dataObj["total"])
            ?: intOrNull(dataObj["count"])
            ?: rawList.size
        val entries = rawList.mapNotNull { raw ->
            val m = JsonLite.asObject(raw) ?: return@mapNotNull null
            val hash = firstNonBlank(m, "hash", "audio_hash", "filehash", "item_hash")
            val mixSongId = firstNonBlank(m, "mixsongid", "audio_id", "album_audio_id", "song_id")
            val singerId = firstNonBlank(m, "singerid", "author_id", "singer_id", "id")
            val rawName = firstNonBlank(m, "name", "songname", "filename", "author_name", "singername", "title")
            val singer = firstNonBlank(m, "singername", "author_name", "singer")
            val id = when (label) {
                Label.Song -> hash.ifBlank { mixSongId }.ifBlank { rawName }
                Label.Singer -> singerId.ifBlank { rawName }
            }
            if (id.isBlank() && rawName.isBlank()) return@mapNotNull null
            val displayName = rawName.ifBlank {
                if (label == Label.Song) "未命名歌曲" else "歌手 #$singerId"
            }
            Entry(
                id = id,
                name = displayName,
                singer = if (label == Label.Song) singer else "",
                hash = hash,
                mixSongId = mixSongId,
                singerId = singerId,
                label = label,
            )
        }
        val hasMore = entries.size >= pageSize && (total <= 0 || page * pageSize < total)
        return PageResult(entries, total, hasMore)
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
