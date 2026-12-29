package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 听歌识曲 API（`/extras/pcm-process` + `/audio/match`）。
 *
 * 严格遵循 R17：指纹识别请求一律发给本地 Rust 边车，不在 Kotlin 层直接请求酷狗域名。
 * PCM 预处理（降采样、静音检测、DC 去除、增益归一化）优先走 Rust `/extras/pcm-process`，
 * 失败时自动回退到本文件的纯 Kotlin 等价实现（与 `pcm.rs` / `recognition_utils.dart` 同算法）。
 */
object RecognizeApi {

    private const val TAG = "recognize"
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 15_000

    /** 目标采样率（酷狗指纹服务要求 8000 Hz 16-bit LE mono PCM）。 */
    const val TARGET_SAMPLE_RATE = 8000

    /** 静音检测阈值（未增益前的最大振幅低于此值跳过识别，与上游一致）。 */
    const val SILENCE_AMPLITUDE_THRESHOLD = 30

    /** 增益归一化目标振幅（与上游 `pcm.rs` TARGET_AMPLITUDE=25000 一致）。 */
    const val TARGET_AMPLITUDE = 25000

    /** 预处理后的 PCM。 */
    data class PcmProcessResult(
        val pcm: ByteArray,
        val maxAmplitude: Int,
    )

    /** 识别命中的歌曲。 */
    data class MatchResult(
        val songs: List<Song>,
        val errorMessage: String? = null,
    )

    // ============================================================ 纯函数 PCM 处理

    /** 计算 16-bit 小端 PCM 的最大振幅（静音检测用）。 */
    internal fun computeMaxAmplitude(pcm: ByteArray): Int {
        var max = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            val a = abs(s)
            if (a > max) max = a
            i += 2
        }
        return max
    }

    /** 均值抗混叠降采样（fromHz → toHz，16-bit 小端 mono PCM）。 */
    internal fun downsamplePcm(input: ByteArray, fromHz: Int, toHz: Int): ByteArray {
        if (input.isEmpty() || fromHz <= 0 || toHz <= 0 || fromHz == toHz) return input
        val inputSamples = input.size / 2
        val ratio = fromHz.toDouble() / toHz.toDouble()
        val outputSamples = (inputSamples * toHz.toDouble() / fromHz.toDouble()).roundToInt()
        if (outputSamples <= 0) return ByteArray(0)

        val output = ByteArray(outputSamples * 2)
        val halfWindow = ceil(ratio).toInt() / 2

        for (i in 0 until outputSamples) {
            val center = (i * ratio).toInt()
            var sum = 0L
            var count = 0
            for (j in -halfWindow..halfWindow) {
                val idx = center + j
                if (idx in 0 until inputSamples) {
                    val b = idx * 2
                    val sample = ((input[b].toInt() and 0xFF) or (input[b + 1].toInt() shl 8)).toShort().toInt()
                    sum += sample
                    count++
                }
            }
            val avg = if (count > 0) (sum / count).toInt().coerceIn(-32768, 32767) else 0
            output[i * 2] = (avg and 0xFF).toByte()
            output[i * 2 + 1] = ((avg shr 8) and 0xFF).toByte()
        }
        return output
    }

    /** DC 去除 + 增益归一化（放大到目标振幅；已足够响时原样返回）。 */
    internal fun normalizeGain(input: ByteArray, targetAmplitude: Int = TARGET_AMPLITUDE): ByteArray {
        if (input.size < 2) return input
        val sampleCount = input.size / 2
        var sum = 0L
        for (i in 0 until sampleCount) {
            val b = i * 2
            val s = ((input[b].toInt() and 0xFF) or (input[b + 1].toInt() shl 8)).toShort().toInt()
            sum += s
        }
        val dc = (sum.toDouble() / sampleCount).roundToInt()

        var adjustedMax = 0
        for (i in 0 until sampleCount) {
            val b = i * 2
            val s = ((input[b].toInt() and 0xFF) or (input[b + 1].toInt() shl 8)).toShort().toInt() - dc
            val a = abs(s)
            if (a > adjustedMax) adjustedMax = a
        }
        if (adjustedMax < 1) return input

        val gain = targetAmplitude.toDouble() / adjustedMax.toDouble()
        if (gain <= 1.0) return input

        val output = ByteArray(input.size)
        for (i in 0 until sampleCount) {
            val b = i * 2
            val s = ((input[b].toInt() and 0xFF) or (input[b + 1].toInt() shl 8)).toShort().toInt() - dc
            val amp = (s * gain).roundToInt().coerceIn(-32768, 32767)
            output[b] = (amp and 0xFF).toByte()
            output[b + 1] = ((amp shr 8) and 0xFF).toByte()
        }
        return output
    }

    /** 本地 Kotlin 兜底预处理。 */
    internal fun processPcmLocal(input: ByteArray, fromHz: Int, toHz: Int = TARGET_SAMPLE_RATE): PcmProcessResult {
        val down = downsamplePcm(input, fromHz, toHz)
        val maxAmp = computeMaxAmplitude(down)
        val norm = normalizeGain(down, TARGET_AMPLITUDE)
        return PcmProcessResult(norm, maxAmp)
    }

    // ============================================================ 响应解析

    /**
     * 解析 `/audio/match` 响应为可播放的 [Song] 列表。
     *
     * 酷狗指纹接口返回的字段命名在不同版本间略有差异，做多候选兼容：
     * - 歌名：`songname` / `name` / `audio_name`
     * - 歌手：`singername` / `author_name` / `singer`
     * - 专辑：`album_name` / `album`
     * - hash：`hash` / `filehash` / `audio_hash`
     * - 时长：`duration`（秒） / `timelength`（毫秒）
     */
    internal fun parseMatchResponse(json: Any?): List<Song> {
        val obj = JsonLite.asObject(json) ?: return emptyList()
        val dataNode = obj["data"] ?: return emptyList()
        val items = when (dataNode) {
            is List<*> -> dataNode
            is Map<*, *> -> {
                val listArr = JsonLite.asArray(dataNode["list"]).orEmpty()
                val infoArr = JsonLite.asArray(dataNode["info"]).orEmpty()
                listArr.ifEmpty { infoArr }.ifEmpty { listOf(dataNode) }
            }
            else -> emptyList()
        }
        return items.mapNotNull { item ->
            val m = JsonLite.asObject(item) ?: return@mapNotNull null
            val rawName = firstNonBlank(m, "songname", "song_name", "name", "SongName", "audio_name")
                ?: return@mapNotNull null
            val hash = firstNonBlank(m, "hash", "FileHash", "file_hash", "filehash", "audio_hash").orEmpty()
            val singer = firstNonBlank(m, "singername", "singer_name", "SingerName", "author_name", "singer").orEmpty()
            val album = firstNonBlank(m, "album_name", "album")
            val albumId = firstNonBlank(m, "album_id").orEmpty()
            val albumAudioId = firstNonBlank(m, "album_audio_id", "MixSongID", "mixsongid").orEmpty()
            val durationSec = JsonLite.asInt(m["duration"]).takeIf { it > 0 }
                ?: (JsonLite.asInt(m["timelength"]).takeIf { it > 0 }?.div(1000) ?: 0)
            // 对齐 MD3 recognition_utils.dart extractCoverUrl：imgurl / sizable_cover / union_cover / trans_param.union_cover
            val transParam = JsonLite.asObject(m["trans_param"])
            val cover = (firstNonBlank(m, "imgurl", "sizable_cover", "union_cover", "img", "cover", "image")
                ?: transParam?.let { firstNonBlank(it, "union_cover", "sizable_cover") })
                ?.replace("{size}", "480")
            Song(
                fileName = if (singer.isNotBlank()) "$singer - $rawName" else rawName,
                title = rawName,
                singer = singer,
                hash = hash,
                durationSec = durationSec,
                imageUrl = cover,
                fileSize = 0L,
                payType = 0,
                albumName = album,
                albumAudioId = albumAudioId,
                albumId = albumId,
            )
        }.filter { it.hash.isNotBlank() || it.albumAudioId.isNotBlank() || it.title.isNotBlank() }
    }

    /**
     * 补全识曲结果的完整播放信息（hash / 封面 / 专辑 / 时长）。
     *
     * 酷狗 `/audio/match` 经常只返回 `album_audio_id` 而缺少 `hash`、`imageUrl` 或 `durationSec`，
     * 直接交给宿主播放会导致取流key退化成 `album_audio_id`、无封面、无歌词、AMLL 无法匹配。
     * 这里按 MD3 `playRecognizedSong` 同款策略：用「歌手 歌名」检索前 5 条，优先匹配 `albumAudioId`，
     * 否则取第一条，把缺失字段补齐。
     */
    fun enrichSongs(songs: List<Song>): List<Song> {
        if (songs.isEmpty()) return songs
        return songs.mapIndexed { idx, song ->
            // 默认优先补全前 5 条，避免批量搜索触发频控
            if (idx >= 5) return@mapIndexed song
            val needsEnrich = song.hash.isBlank() || song.imageUrl.isNullOrBlank() || song.durationSec <= 0
            if (!needsEnrich) return@mapIndexed song
            enrichOne(song)
        }
    }

    fun enrichOne(song: Song): Song {
        val query = listOf(song.singer.trim(), song.title.trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (query.isBlank()) return song
        val candidates = runCatching { KugouApi.search(query, page = 1, pageSize = 5) }.getOrNull()?.songs.orEmpty()
        if (candidates.isEmpty()) return song
        val matched = if (song.albumAudioId.isNotBlank()) {
            candidates.firstOrNull { it.albumAudioId == song.albumAudioId } ?: candidates.first()
        } else {
            candidates.first()
        }
        return mergeRecognizedWithSearch(song, matched)
    }

    /** 纯函数：用搜索结果补全识曲结果的缺失字段（优先保留有效的 hash 以确保歌词与 AMLL 匹配）。 */
    internal fun mergeRecognizedWithSearch(recognized: Song, matched: Song): Song {
        val finalHash = recognized.hash.ifBlank { matched.hash }
        val finalAlbumAudioId = recognized.albumAudioId.ifBlank { matched.albumAudioId }
        val finalImage = recognized.imageUrl?.takeIf { it.isNotBlank() } ?: matched.imageUrl
        val finalAlbum = recognized.albumName?.takeIf { it.isNotBlank() } ?: matched.albumName
        val finalDuration = if (recognized.durationSec > 0) recognized.durationSec else matched.durationSec
        val finalAlbumId = recognized.albumId.ifBlank { matched.albumId }
        return matched.copy(
            hash = finalHash,
            title = recognized.title.ifBlank { matched.title },
            singer = recognized.singer.ifBlank { matched.singer },
            fileName = recognized.fileName.ifBlank { matched.fileName },
            durationSec = finalDuration,
            imageUrl = finalImage,
            albumName = finalAlbum,
            albumAudioId = finalAlbumAudioId,
            albumId = finalAlbumId,
        )
    }

    private fun firstNonBlank(map: Map<String, Any?>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k -> JsonLite.asString(map[k])?.takeIf { it.isNotBlank() } }

    // ============================================================ 网络调用

    /** 预处理 PCM：优先 Rust 边车 `/extras/pcm-process`，失败回退本地 Kotlin 实现。 */
    fun processPcm(input: ByteArray, fromHz: Int, toHz: Int = TARGET_SAMPLE_RATE): PcmProcessResult {
        val base = SidecarManager.baseUrl
        if (base != null && input.isNotEmpty()) {
            var conn: HttpURLConnection? = null
            try {
                val url = "$base/extras/pcm-process?fromHz=$fromHz&toHz=$toHz"
                conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/octet-stream")
                    setRequestProperty("x-apicache-bypass", "1")
                }
                conn.outputStream.use { it.write(input) }
                if (conn.responseCode in 200..299) {
                    val out = conn.inputStream.use { it.readBytes() }
                    val maxAmp = conn.getHeaderField("X-Max-Amplitude")?.toIntOrNull() ?: computeMaxAmplitude(out)
                    if (out.isNotEmpty()) return PcmProcessResult(out, maxAmp)
                }
            } catch (e: IOException) {
                Diag.warn(TAG, "Rust pcm-process 不可用，回退本地实现：${e.message}")
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        return processPcmLocal(input, fromHz, toHz)
    }

    /** 发送 8kHz 16-bit LE mono PCM 到边车 `/audio/match` 进行听歌识曲。 */
    fun matchAudio(pcm16Le8kMono: ByteArray): MatchResult {
        if (pcm16Le8kMono.isEmpty()) return MatchResult(emptyList(), "音频数据为空")
        val base = SidecarManager.ensureStarted() ?: return MatchResult(emptyList(), "边车未就绪，请稍后重试")

        var conn: HttpURLConnection? = null
        return try {
            val query = buildString {
                append("timestamp=").append(System.currentTimeMillis())
                AuthStore.userId?.takeIf { it.isNotBlank() }?.let { append("&userid=").append(it) }
                AuthStore.token?.takeIf { it.isNotBlank() }?.let { append("&token=").append(it) }
            }
            val url = "$base/audio/match?$query"
            conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("x-apicache-bypass", "1")
                setRequestProperty("User-Agent", "KugouLite-SPW")
            }
            conn.outputStream.use { it.write(pcm16Le8kMono) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = runCatching { JsonLite.parse(raw) }.getOrNull()
            val songs = parseMatchResponse(json)
            if (songs.isNotEmpty()) {
                Diag.info(TAG, "听歌识曲命中 ${songs.size} 首：首项=${songs.first().title} - ${songs.first().singer}")
                MatchResult(songs)
            } else {
                MatchResult(emptyList(), null)
            }
        } catch (e: IOException) {
            Diag.warn(TAG, "听歌识曲网络错误：${e.message}")
            MatchResult(emptyList(), "识别请求失败：${e.message}")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
