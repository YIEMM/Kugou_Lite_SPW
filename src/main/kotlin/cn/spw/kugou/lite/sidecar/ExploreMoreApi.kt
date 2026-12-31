package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 场景音乐 / 主题歌单 / IP 专区 API 客户端。
 *
 * 全部走 Rust 边车既有路由（scene、theme、ip 系列接口），本层只做参数转发与防御性 JSON 解析。
 */
object ExploreMoreApi {

    private const val TAG = "explore_more"

    data class SceneItem(
        val id: String,
        val name: String,
        val subtitle: String = "",
        val coverUrl: String? = null,
    )

    data class ThemeItem(
        val id: String,
        val name: String,
        val subtitle: String = "",
        val coverUrl: String? = null,
    )

    data class IpZoneItem(
        val id: String,
        val name: String,
        val subtitle: String = "",
        val coverUrl: String? = null,
    )

    fun fetchScenes(): List<SceneItem>? {
        val root = KugouApi.getRaw("/scene/lists") ?: return null
        val obj = JsonLite.asObject(root) ?: return emptyList()
        val data = obj["data"]
        val rawList = extractSceneNodes(data)
        return rawList.mapNotNull { item ->
            val m = JsonLite.asObject(item) ?: return@mapNotNull null
            val id = firstNonBlank(m, "scene_id", "id", "tag_id")
            val name = firstNonBlank(m, "name", "scene_name", "title")
            if (id.isBlank() || name.isBlank()) return@mapNotNull null
            val sub = firstNonBlank(m, "desc", "intro", "subtitle", "sub_title")
            val cover = normalizeCover(firstNonBlank(m, "pic", "img", "icon", "cover", "img_url", "sizable_cover"))
            SceneItem(id = id, name = name, subtitle = sub, coverUrl = cover)
        }.distinctBy { it.id }
    }

    private fun extractSceneNodes(data: Any?): List<Any?> {
        if (data is List<*>) return data
        val d = JsonLite.asObject(data) ?: return emptyList()
        val direct = JsonLite.asArray(d["list"])
            ?: JsonLite.asArray(d["info"])
            ?: JsonLite.asArray(d["scenes"])
            ?: JsonLite.asArray(d["scene_list"])
        if (!direct.isNullOrEmpty()) return direct
        val merged = ArrayList<Any?>()
        for (v in d.values) {
            if (v is List<*>) {
                for (elem in v) {
                    val em = JsonLite.asObject(elem)
                    val sub = em?.let {
                        JsonLite.asArray(it["list"]) ?: JsonLite.asArray(it["scenes"]) ?: JsonLite.asArray(it["items"])
                    }
                    if (!sub.isNullOrEmpty()) merged.addAll(sub) else merged.add(elem)
                }
            }
        }
        return merged
    }

    fun fetchSceneSongs(sceneId: String, page: Int = 1, pageSize: Int = 30): List<Song>? {
        if (sceneId.isBlank()) return emptyList()
        val root = KugouApi.getRaw(
            "/scene/audio/list",
            mapOf(
                "id" to sceneId,
                "page" to page.coerceAtLeast(1).toString(),
                "pagesize" to pageSize.coerceIn(1, 50).toString(),
            ),
        ) ?: return null
        return parseSongsFromAny(root)
    }

    fun fetchThemePlaylists(): List<ThemeItem>? {
        val root = KugouApi.getRaw("/theme/playlist") ?: return null
        val obj = JsonLite.asObject(root) ?: return emptyList()
        val dataObj = JsonLite.asObject(obj["data"]) ?: obj
        val rawList = JsonLite.asArray(dataObj["theme_list"])
            ?: JsonLite.asArray(dataObj["list"])
            ?: JsonLite.asArray(dataObj["info"])
            ?: JsonLite.asArray(obj["data"])
            ?: emptyList()
        return rawList.mapNotNull { item ->
            val m = JsonLite.asObject(item) ?: return@mapNotNull null
            val id = firstNonBlank(m, "theme_id", "id")
            val name = firstNonBlank(m, "title", "theme_name", "name")
            if (id.isBlank() || name.isBlank()) return@mapNotNull null
            val sub = firstNonBlank(m, "desc", "intro", "subtitle", "recommend_reason")
            val cover = normalizeCover(firstNonBlank(m, "pic", "img", "cover", "img_url", "sizable_cover"))
            ThemeItem(id = id, name = name, subtitle = sub, coverUrl = cover)
        }.distinctBy { it.id }
    }

    fun fetchThemeTracks(themeId: String): List<Song>? {
        if (themeId.isBlank()) return emptyList()
        val root = KugouApi.getRaw("/theme/playlist/track", mapOf("theme_id" to themeId)) ?: return null
        return parseSongsFromAny(root)
    }

    fun fetchIpZones(): List<IpZoneItem>? {
        val root = KugouApi.getRaw("/ip/zone") ?: return null
        val obj = JsonLite.asObject(root) ?: return emptyList()
        val dataObj = JsonLite.asObject(obj["data"]) ?: obj
        val rawList = JsonLite.asArray(dataObj["list"])
            ?: JsonLite.asArray(dataObj["info"])
            ?: emptyList()
        return rawList.mapNotNull { item ->
            val m = JsonLite.asObject(item) ?: return@mapNotNull null
            val id = firstNonBlank(m, "ip_id", "id")
            val name = firstNonBlank(m, "name", "title", "ip_name")
            if (id.isBlank() || name.isBlank()) return@mapNotNull null
            val sub = firstNonBlank(m, "desc", "intro", "subtitle")
            val cover = normalizeCover(firstNonBlank(m, "pic", "img", "img_url", "cover", "sizable_cover"))
            IpZoneItem(id = id, name = name, subtitle = sub, coverUrl = cover)
        }.distinctBy { it.id }
    }

    fun fetchIpPlaylists(ipId: String, page: Int = 1, pageSize: Int = 30): List<SquarePlaylist>? {
        if (ipId.isBlank()) return emptyList()
        val root = KugouApi.getRaw(
            "/ip/playlist",
            mapOf(
                "id" to ipId,
                "page" to page.coerceAtLeast(1).toString(),
                "pagesize" to pageSize.coerceIn(1, 50).toString(),
            ),
        ) ?: return null
        val obj = JsonLite.asObject(root) ?: return emptyList()
        val dataObj = JsonLite.asObject(obj["data"]) ?: obj
        val rawList = JsonLite.asArray(dataObj["info"])
            ?: JsonLite.asArray(dataObj["list"])
            ?: JsonLite.asArray(dataObj["special_list"])
            ?: emptyList()
        return rawList.mapNotNull { item ->
            val m = JsonLite.asObject(item) ?: return@mapNotNull null
            val gid = firstNonBlank(m, "global_collection_id", "specialid", "listid", "id")
            val name = firstNonBlank(m, "specialname", "name", "title")
            if (gid.isBlank() || name.isBlank()) return@mapNotNull null
            val cover = normalizeCover(firstNonBlank(m, "imgurl", "pic", "img", "cover", "sizable_cover"))
            val playCount = longOrNull(m["playcount"])
                ?: longOrNull(m["play_count"])
                ?: 0L
            SquarePlaylist(
                name = name,
                coverUrl = cover,
                playCount = playCount,
                collectionId = gid,
            )
        }
    }

    private fun parseSongsFromAny(root: Any?): List<Song> {
        val obj = JsonLite.asObject(root) ?: return emptyList()
        val dataObj = JsonLite.asObject(obj["data"]) ?: obj
        val rawList = JsonLite.asArray(dataObj["song_list"])
            ?: JsonLite.asArray(dataObj["audio_list"])
            ?: JsonLite.asArray(dataObj["list"])
            ?: JsonLite.asArray(dataObj["info"])
            ?: JsonLite.asArray(obj["data"])
            ?: emptyList()
        val out = ArrayList<Song>(rawList.size)
        for (raw in rawList) {
            val m = JsonLite.asObject(raw) ?: continue
            val base = JsonLite.asObject(m["base"])
            val audioInfo = JsonLite.asObject(m["audio_info"])
            val albumInfo = JsonLite.asObject(m["album_info"])

            val hash = firstNonBlank(audioInfo ?: m, "hash", "hash_128", "audio_hash", "filehash")
                .ifBlank { firstNonBlank(m, "hash", "audio_hash", "filehash") }
            val title = firstNonBlank(base ?: m, "songname", "audio_name", "name", "filename")
                .ifBlank { firstNonBlank(m, "songname", "audio_name", "name", "filename") }
            if (hash.isBlank() || title.isBlank()) continue

            val singer = firstNonBlank(base ?: m, "author_name", "singername", "singer")
                .ifBlank { firstNonBlank(m, "author_name", "singername", "singer") }
            val albumAudioId = firstNonBlank(base ?: m, "album_audio_id", "mixsongid", "audio_id")
                .ifBlank { firstNonBlank(m, "album_audio_id", "mixsongid", "audio_id") }
            val mixSongId = firstNonBlank(m, "mixsongid", "album_audio_id")
                .ifBlank { albumAudioId }
            val albumId = firstNonBlank(albumInfo ?: m, "album_id", "id")
                .ifBlank { firstNonBlank(m, "album_id") }
            val albumName = firstNonBlank(albumInfo ?: m, "album_name", "name")
                .ifBlank { firstNonBlank(m, "album_name", "remark") }
            val cover = normalizeCover(
                firstNonBlank(albumInfo ?: m, "sizable_cover", "cover", "img", "pic")
                    .ifBlank { firstNonBlank(m, "sizable_cover", "union_cover", "cover", "img", "pic") },
            )
            val durationMs = longOrNull(audioInfo?.get("duration"))
                ?: longOrNull(m["timelength"])
                ?: longOrNull(m["duration"])
                ?: 0L
            val durationSec = if (durationMs > 10000L) (durationMs / 1000L).toInt() else durationMs.toInt()
            val displaySinger = singer.ifBlank { "未知歌手" }

            out.add(
                Song(
                    fileName = "$displaySinger - $title",
                    title = title,
                    singer = displaySinger,
                    hash = hash,
                    durationSec = durationSec.coerceAtLeast(0),
                    imageUrl = cover,
                    fileSize = 0L,
                    payType = 0,
                    albumName = albumName.ifBlank { null },
                    albumAudioId = albumAudioId,
                    albumId = albumId,
                    mixSongId = mixSongId,
                ),
            )
        }
        Diag.info(TAG, "解析扩展曲目列表：${out.size} 首")
        return out
    }

    private fun longOrNull(v: Any?): Long? =
        if (v == null) null else JsonLite.asLong(v, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }

    private fun normalizeCover(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        return s.replace("http://", "https://")
    }

    private fun firstNonBlank(map: Map<String, Any?>, vararg keys: String): String {
        for (k in keys) {
            val v = JsonLite.asString(map[k])?.trim().orEmpty()
            if (v.isNotEmpty() && v != "0") return v
        }
        return ""
    }
}
