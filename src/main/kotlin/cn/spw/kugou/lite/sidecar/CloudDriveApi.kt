package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 酷狗音乐云盘 API 客户端（/user/cloud、/user/cloud/url、/user/cloud/del）。
 *
 * 全部经由 Rust 边车（modules/user.rs）转发，本文件仅做参数拼装与防御性解析。
 */
object CloudDriveApi {

    private const val TAG = "cloud_drive"

    data class CloudTrack(
        val fileId: String,
        val kvId: String,
        val hash: String,
        val albumAudioId: String,
        val audioId: String,
        val title: String,
        val singer: String,
        val album: String,
        val sizeBytes: Long,
        val durationSec: Int,
        val ext: String,
        val coverUrl: String? = null,
    ) {
        fun toSong(): Song {
            val displaySinger = singer.ifBlank { "云盘音乐" }
            return Song(
                fileName = "$displaySinger - $title",
                title = title,
                singer = displaySinger,
                hash = hash,
                durationSec = durationSec.coerceAtLeast(0),
                imageUrl = coverUrl,
                fileSize = sizeBytes.coerceAtLeast(0L),
                payType = 0,
                albumName = album.ifBlank { "酷狗云盘" },
                albumAudioId = albumAudioId,
                mixSongId = albumAudioId.ifBlank { audioId },
            )
        }
    }

    data class CloudPage(
        val items: List<CloudTrack>,
        val total: Int,
        val usedBytes: Long = 0L,
        val maxBytes: Long = 0L,
        val failed: Boolean = false,
        val errorMessage: String? = null,
    )

    fun list(page: Int = 1, pageSize: Int = 100): CloudPage {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return CloudPage(emptyList(), 0, failed = true, errorMessage = "请先登录酷狗账号查看云盘")
        }
        val root = KugouApi.getRaw(
            "/user/cloud",
            mapOf(
                "page" to page.coerceAtLeast(1).toString(),
                "pagesize" to pageSize.coerceIn(1, 200).toString(),
            ),
        ) ?: return CloudPage(
            emptyList(),
            0,
            failed = true,
            errorMessage = KugouApi.lastError ?: "加载云盘失败",
        )
        val obj = JsonLite.asObject(root) ?: return CloudPage(emptyList(), 0, failed = true, errorMessage = "加载云盘失败，请稍后重试")
        val dataObj = JsonLite.asObject(obj["data"]) ?: obj
        val rawList = JsonLite.asArray(dataObj["list"])
            ?: JsonLite.asArray(dataObj["info"])
            ?: JsonLite.asArray(dataObj["songs"])
            ?: emptyList()
        val total = intOrNull(dataObj["list_count"])
            ?: intOrNull(dataObj["total"])
            ?: intOrNull(dataObj["count"])
            ?: rawList.size
        val usedBytes = longOrNull(dataObj["used_size"]) ?: longOrNull(dataObj["size"]) ?: 0L
        val maxBytes = longOrNull(dataObj["max_size"]) ?: 0L

        val items = rawList.mapNotNull { raw ->
            val m = JsonLite.asObject(raw) ?: return@mapNotNull null
            val hash = firstNonBlank(m, "hash", "filehash", "audio_hash")
            val fileId = firstNonBlank(m, "fileid", "file_id", "kv_id", "id")
            val kvId = firstNonBlank(m, "kv_id", "kvid").ifBlank { "2" }
            val albumAudioId = firstNonBlank(m, "album_audio_id", "mixsongid")
            val audioId = firstNonBlank(m, "audio_id")
            val rawName = firstNonBlank(m, "name", "filename", "songname", "audio_name")
            if (hash.isBlank() && fileId.isBlank()) return@mapNotNull null

            val parsedTitle: String
            val parsedSinger: String
            val explicitSinger = firstNonBlank(m, "singername", "author_name", "singer")
            if (explicitSinger.isNotBlank()) {
                parsedTitle = rawName.ifBlank { "未命名云盘歌曲" }
                parsedSinger = explicitSinger
            } else if (rawName.contains(" - ")) {
                val parts = rawName.split(" - ", limit = 2)
                parsedSinger = parts[0].trim()
                parsedTitle = parts[1].trim().substringBeforeLast('.')
            } else {
                parsedTitle = rawName.substringBeforeLast('.').ifBlank { "未命名云盘歌曲" }
                parsedSinger = "云盘音乐"
            }

            val sizeBytes = longOrNull(m["filesize"]) ?: longOrNull(m["size"]) ?: 0L
            val durRaw = longOrNull(m["timelength"]) ?: longOrNull(m["duration"]) ?: 0L
            val durSec = if (durRaw > 10000L) (durRaw / 1000L).toInt() else durRaw.toInt()
            val ext = firstNonBlank(m, "extname", "ext", "format").uppercase()
            val cover = firstNonBlank(m, "sizable_cover", "cover", "img", "pic")
                .takeIf { it.isNotBlank() }
                ?.replace("http://", "https://")

            CloudTrack(
                fileId = fileId.ifBlank { hash },
                kvId = kvId,
                hash = hash,
                albumAudioId = albumAudioId,
                audioId = audioId,
                title = parsedTitle,
                singer = parsedSinger,
                album = firstNonBlank(m, "album_name", "album"),
                sizeBytes = sizeBytes,
                durationSec = durSec.coerceAtLeast(0),
                ext = ext,
                coverUrl = cover,
            )
        }
        Diag.info(TAG, "加载酷狗云盘：${items.size} 首（总计 $total）")
        return CloudPage(items, total, usedBytes, maxBytes)
    }

    fun delete(track: CloudTrack): Pair<Boolean, String> {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return false to "请先登录酷狗账号"
        }
        val params = buildMap {
            if (track.fileId.isNotBlank()) put("fileid", track.fileId)
            if (track.hash.isNotBlank()) put("hash", track.hash)
            if (track.albumAudioId.isNotBlank()) put("album_audio_id", track.albumAudioId)
        }
        val resp = KugouApi.getJsonAllowBizError("/user/cloud/del", params, noCache = true)
            ?: return false to (KugouApi.lastError ?: "网络异常")
        val obj = JsonLite.asObject(resp.body)
        val status = intOrNull(obj?.get("status")) ?: -1
        val errCode = intOrNull(obj?.get("error_code"))
            ?: intOrNull(obj?.get("errcode"))
            ?: intOrNull(obj?.get("err_code"))
            ?: 0
        val ok = (status == 1 || resp.httpStatus in 200..299) && errCode == 0
        val msg = JsonLite.asString(obj?.get("error_msg"))
            ?: JsonLite.asString(obj?.get("errmsg"))
            ?: if (ok) "已从云盘删除" else "删除失败（错误码 $errCode）"
        Diag.info(TAG, "删除云盘歌曲「${track.title}」：ok=$ok code=$errCode")
        return ok to msg
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format("%.2f GB", mb / 1024.0)
        } else {
            String.format("%.1f MB", mb)
        }
    }

    private fun intOrNull(v: Any?): Int? =
        if (v == null) null else JsonLite.asInt(v, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }

    private fun longOrNull(v: Any?): Long? =
        if (v == null) null else JsonLite.asLong(v, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }

    private fun firstNonBlank(map: Map<String, Any?>, vararg keys: String): String {
        for (k in keys) {
            val v = JsonLite.asString(map[k])?.trim().orEmpty()
            if (v.isNotEmpty() && v != "0") return v
        }
        return ""
    }
}
