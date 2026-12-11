package cn.spw.kugou.lite.sidecar

/**
 * 缓存文件的显示名：`<曲名> - <歌手>`（用户需求 2026-12-05）。
 *
 * ## 为什么改
 *
 * 用户有歌词显示软件，要按歌名在缓存目录里找文件。旧命名 `<hash>-<音质>.<ext>`
 * 对人和对第三方软件都不透明。新命名下一首歌是一组同主干的文件：
 *
 * ```text
 * 曲名 - 歌手.flac     音频
 * 曲名 - 歌手.lrc      歌词（宿主按「同名 .lrc」读，所以必须与音频同主干）
 * 曲名 - 歌手.krc      逐字歌词原文（排查用）
 * 曲名 - 歌手.jpg      封面（写进音频标签用的那份字节）
 * ```
 *
 * ## 显示名只是「显示」，身份仍是哈希
 *
 * 同一首歌在不同接口里的曲名/歌手写法可能不同，所以查找不走文件名，
 * 走 [CacheIndex]（哈希 + 音质 → 文件名）。这里只负责把名字起得合法、好看。
 *
 * ## 同一个主干放不下时加方括号后缀
 *
 * - 同一首歌缓存了两个**同为 mp3** 的音质：第二个是 `曲名 - 歌手 [128].mp3`
 *   （不同扩展名不撞文件，各用光杆主干）；
 * - 不同歌但曲名歌手完全一样：后来的加 `[哈希前 8 位]`。
 * 分配规则见 [CacheIndex.allocate]，这里只提供拼法（[entryStem]）。
 */

/** 主干长度上限（UTF-16 单元）。 */
internal const val MAX_BASE_UNITS = 120

/**
 * Windows 文件名里不允许的字符 → 对应全角。
 *
 * 换成全角而不是下划线：`ハロ／ハワユ` 看着还是那个标题，下划线版（`ハロ_ハワユ`）
 * 对人、对按歌名搜索的软件都更难认。全角字符在文件名里完全合法。
 */
private val FULLWIDTH: Map<Char, Char> = mapOf(
    '/' to '／', '\\' to '＼', ':' to '：', '*' to '＊', '?' to '？',
    '"' to '＂', '<' to '＜', '>' to '＞', '|' to '｜',
)

/** 保留设备名（不分大小写）。整段主干恰好是它才需要处理。 */
private val RESERVED_NAME = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]|CONIN\\$|CONOUT\\$)")

/** 把一段文本变成可以进文件名的样子：非法字符换全角，控制字符换空格。 */
internal fun sanitizeFileText(raw: String): String {
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
        sb.append(
            when {
                FULLWIDTH.containsKey(ch) -> FULLWIDTH.getValue(ch)
                ch.code < 0x20 || ch.code == 0x7F -> ' '
                else -> ch
            },
        )
    }
    return sb.toString()
}

/** 曲名 / 歌手各自的一段：去首尾空白与末尾的点（Windows 会悄悄吃掉末尾的点）。 */
private fun namePart(raw: String): String = sanitizeFileText(raw).trim().trimEnd(' ', '.')

/** 截到上限；不劈开代理对（半个代理对在写盘时会变成乱码或抛异常）。 */
internal fun limitBase(base: String): String {
    var s = base.trim().trimEnd(' ', '.')
    if (s.length > MAX_BASE_UNITS) {
        var end = MAX_BASE_UNITS
        if (s[end - 1].isHighSurrogate()) end--
        s = s.substring(0, end).trimEnd(' ', '.')
    }
    return s
}

/**
 * 文件名主干：`曲名 - 歌手`。
 *
 * - 歌手为空：只用曲名（不留悬空的 ` - `）；
 * - 曲名为空：只用歌手；
 * - 都为空：退回 [fallback]（净化后的哈希）。
 */
internal fun displayBase(title: String, artist: String, fallback: String): String {
    val f = sanitizeCacheKey(fallback)
    val t = namePart(title)
    val a = namePart(artist)
    val base = when {
        t.isNotEmpty() && a.isNotEmpty() -> "$t - $a"
        t.isNotEmpty() -> t
        a.isNotEmpty() -> a
        else -> f
    }
    val limited = limitBase(base)
    return if (RESERVED_NAME.matches(limited)) "_$limited" else limited
}

/** 条目主干：光杆，或带 `[标签]`（同一扩展名已被同歌别的音质占用时）。 */
internal fun entryStem(base: String, tag: String?): String =
    if (tag.isNullOrBlank()) base else "$base [$tag]"

/** 旧命名 `<key>-<quality>.<ext>` 拆开后的三段。 */
internal data class LegacyName(val key: String, val quality: String, val ext: String)

/**
 * 认旧命名 `<key>-<quality>.<ext>`（如 `003AF465…-320.mp3`）；不是就返回 null。
 *
 * 判据：扩展名是已知音频容器、`-` 之前是净化过的键（只有字母数字下划线，
 * 不可能有空白 —— 所以 `夏空 - 高桥优.flac` 不会被误认成旧命名）。
 *
 * 注意曲名恰好是 `ABC-128` 且没有歌手的文件会被误判：调用方必须先问
 * [CacheIndex.findByFile]，索引里有就不是旧文件。
 */
internal fun parseLegacyAudioName(name: String): LegacyName? {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) return null
    val ext = name.substring(dot + 1).lowercase()
    if (ext !in CACHE_AUDIO_EXTS) return null
    val stem = name.substring(0, dot)
    val dash = stem.lastIndexOf('-')
    if (dash <= 0 || dash == stem.length - 1) return null
    val key = stem.substring(0, dash)
    val quality = stem.substring(dash + 1)
    fun plain(s: String) = s.isNotEmpty() && s.all { it.isLetterOrDigit() || it == '_' }
    if (!plain(key) || !plain(quality)) return null
    return LegacyName(key, quality, ext)
}

/** 旧命名的拼法（与 [cacheName] 同一个函数，留个名字给读代码的人）。 */
internal fun legacyAudioName(key: String, quality: String, ext: String): String = cacheName(key, quality, ext)

/** 音质高低：迁移旧缓存时高音质拿光杆主干，同扩展名的低音质加标签。 */
internal fun qualityRank(quality: String): Int = when (quality) {
    "flac" -> 10_000
    else -> quality.toIntOrNull() ?: 0
}

/** 按文件头判断封面文件的扩展名；认不出来保留原来的 `.img`。 */
internal fun imageExt(bytes: ByteArray): String {
    fun u(i: Int) = bytes[i].toInt() and 0xFF
    /** 从 [i] 起的字节是否恰好是 ASCII 串 [s]。 */
    fun ascii(i: Int, s: String) = bytes.size >= i + s.length && s.indices.all { k -> u(i + k) == s[k].code }
    return when {
        bytes.size >= 3 && u(0) == 0xFF && u(1) == 0xD8 && u(2) == 0xFF -> "jpg"
        ascii(1, "PNG") -> "png"
        ascii(0, "GIF8") -> "gif"
        ascii(0, "RIFF") && ascii(8, "WEBP") -> "webp"
        else -> "img"
    }
}

/** 歌词 sidecar 的扩展名（小写）。 */
internal val CACHE_LYRIC_EXTS: Set<String> = setOf("lrc", "krc")

/** 封面文件的扩展名（小写）。`img` 是旧命名与认不出格式时的兜底。 */
internal val CACHE_COVER_EXTS: Set<String> = setOf("jpg", "jpeg", "png", "gif", "webp", "img")

/** 与音频同主干、同生共死的全部 sidecar：歌词 + 封面。 */
internal val CACHE_SIDECAR_EXTS: Set<String> = CACHE_LYRIC_EXTS + CACHE_COVER_EXTS
