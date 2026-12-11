package cn.spw.kugou.lite.sidecar

import java.io.File
import java.io.RandomAccessFile

/**
 * 读音频文件内嵌的标题 / 歌手（旧缓存迁移用）。
 *
 * ## 为什么需要
 *
 * 旧缓存文件名只有哈希，没有曲名歌手。要按「曲名 - 歌手」改名（见 [displayBase]），
 * 得先知道这首歌是谁。酷狗 CDN 下发的文件自带 ID3（TIT2 / TPE1）或 FLAC
 * Vorbis Comment（TITLE / ARTIST）。2026-12-05 实测本机缓存：mp3 409 个里
 * 349 个有标题（UTF-16 编码为主，7 个 UTF-8），60 个没有；flac 95 个里 71 个有。
 * 有标签的可以在启动时直接改名，没有的等播到那首歌（那时插件知道曲名歌手）再改。
 *
 * ## 只读标签，不整文件读入
 *
 * 无损文件几十 MB，这个判断每次迁移都要对全目录做一遍，所以只读 ID3 标签区
 * 与 FLAC 的块头（同 EmbeddedCover 的做法），不碰音频数据。
 *
 * 任何读不了的情况（非 ID3、unsynchronisation、截断、空白值）都返回 null，绝不抛：
 * 迁移跑在后台，一个坏文件不该中断整轮。
 */
internal object AudioTags {

    data class TitleArtist(val title: String, val artist: String)

    fun readTitleArtist(file: File): TitleArtist? = try {
        if (!file.isFile || file.length() < 10L) {
            null
        } else {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(4)
                if (raf.read(magic) != 4) {
                    null
                } else {
                    // 读的是 4 字节：ID3 的 magic 只有 3 个字符，第 4 个是版本号
                    when {
                        String(magic, 0, 3, Charsets.US_ASCII) == "ID3" -> readId3(raf, file.length())
                        String(magic, Charsets.US_ASCII) == "fLaC" -> readFlac(raf, file.length())
                        else -> null
                    }
                }
            }
        }
    } catch (t: Throwable) {
        null
    }

    // ------------------------------------------------------------ ID3v2

    /** 文件指针已停在 `ID3` 之后。 */
    private fun readId3(raf: RandomAccessFile, fileLength: Long): TitleArtist? {
        // 调用方为了同时认 fLaC 读了 4 字节，而 ID3 的 magic 只有 3 个：
        // 第 4 个字节已经是版本号，先退回去
        raf.seek(3L)
        // 版本 2 字节 + 标志 1 字节 + 标签长度 4 字节（synchsafe）
        val head = ByteArray(7)
        if (raf.read(head) != 7) return null
        val major = head[0].toInt() and 0xFF
        if (major !in 2..4) return null
        val flags = head[2].toInt() and 0xFF
        // unsynchronisation：整段标签的 FF 00 要还原成 FF 才能读帧长，不支持就不读
        if (flags and 0x80 != 0) return null
        val size = synchsafe(head, 3)
        // 声明的长度可能大于文件（截断）：以文件为准
        val tagEnd = minOf(10L + size, fileLength)
        var pos = 10L
        val v22 = major == 2
        // 扩展头：v3 的长度不含自身那 4 字节，v4 的含
        if (flags and 0x40 != 0 && !v22) {
            val ext = ByteArray(4)
            if (raf.read(ext) != 4) return null
            pos += if (major == 3) 4L + be32(ext, 0) else synchsafe(ext, 0).toLong()
        }
        if (pos >= tagEnd) return null
        val body = ByteArray((tagEnd - pos).toInt())
        raf.seek(pos)
        raf.readFully(body)

        val hdrLen = if (v22) 6 else 10
        var title: String? = null
        var artist: String? = null
        var p = 0
        while (p + hdrLen <= body.size) {
            if (v22) {
                if (body[p].toInt() == 0) break // 填充区
                val id = String(body, p, 3, Charsets.ISO_8859_1)
                val len = ((body[p + 3].toInt() and 0xFF) shl 16) or
                    ((body[p + 4].toInt() and 0xFF) shl 8) or (body[p + 5].toInt() and 0xFF)
                val frameEnd = p + hdrLen + len
                if (frameEnd > body.size) break
                val text = decodeText(body.copyOfRange(p + hdrLen, frameEnd))
                if (text != null) {
                    if (id == "TT2" && title == null) title = text
                    if (id == "TP1" && artist == null) artist = text
                }
                p = frameEnd
            } else {
                if (body[p].toInt() == 0) break // 填充区
                val id = String(body, p, 4, Charsets.ISO_8859_1)
                val len = if (major == 4) synchsafe(body, p + 4) else be32(body, p + 4)
                val frameFlags = body[p + 9].toInt() and 0xFF
                val frameEnd = p + hdrLen + len
                if (frameEnd > body.size) break
                // 压缩 / 加密 / 帧内 unsync 的帧解不开，跳过：
                // v2.4 是 0x08 / 0x04 / 0x02，v2.3 是 0x80 / 0x40
                val unreadable = (major == 4 && frameFlags and 0x0E != 0) || (major == 3 && frameFlags and 0xC0 != 0)
                // v2.4 的数据长度指示（0x01）：帧体先让出 4 字节
                val dataStart = p + hdrLen + if (major == 4 && frameFlags and 0x01 != 0) 4 else 0
                if (!unreadable && dataStart <= frameEnd) {
                    val text = decodeText(body.copyOfRange(dataStart, frameEnd))
                    if (id == "TIT2" && title == null) title = text
                    if (id == "TPE1" && artist == null) artist = text
                }
                p = frameEnd
            }
        }
        return pair(title, artist)
    }

    /** 文本帧的帧体 → 文本；空值返回 null。 */
    private fun decodeText(frame: ByteArray): String? {
        if (frame.isEmpty()) return null
        val enc = frame[0].toInt() and 0xFF
        val bytes = frame.copyOfRange(1, frame.size)
        val raw = when (enc) {
            0 -> String(bytes, Charsets.ISO_8859_1)
            1 -> String(bytes, Charsets.UTF_16)
            2 -> String(bytes, Charsets.UTF_16BE)
            else -> String(bytes, Charsets.UTF_8)
        }
        // 列表用 NUL 分隔：只取第一项；顺手去掉混进来的 BOM
        val cut = raw.indexOf(0.toChar())
        val first = if (cut >= 0) raw.substring(0, cut) else raw
        return first.filterNot { it.code == 0xFEFF }.trim()
    }

    private fun synchsafe(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0x7F) shl 21) or ((b[i + 1].toInt() and 0x7F) shl 14) or
            ((b[i + 2].toInt() and 0x7F) shl 7) or (b[i + 3].toInt() and 0x7F)

    private fun be32(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or
            ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)

    // ------------------------------------------------------------ FLAC

    /** 文件指针已停在 `fLaC` 之后：逐块找 VORBIS_COMMENT。 */
    private fun readFlac(raf: RandomAccessFile, fileLength: Long): TitleArtist? {
        var pos = 4L
        val header = ByteArray(4)
        while (pos + 4 <= fileLength) {
            raf.seek(pos)
            if (raf.read(header) != 4) return null
            val type = header[0].toInt() and 0x7F
            val len = ((header[1].toInt() and 0xFF) shl 16) or
                ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
            val dataStart = pos + 4
            if (dataStart + len > fileLength) return null
            if (type == 4) {
                val data = ByteArray(len)
                raf.seek(dataStart)
                raf.readFully(data)
                val fields = runCatching { FlacTagReader.parseVorbisComment(FlacBlock(4, true, data)) }
                    .getOrDefault(emptyMap())
                return pair(fields["TITLE"], fields["ARTIST"])
            }
            if (header[0].toInt() and 0x80 != 0) return null
            pos = dataStart + len
        }
        return null
    }

    /** 标题与歌手**都有**才算；空白值当没有。 */
    private fun pair(title: String?, artist: String?): TitleArtist? {
        val t = title?.trim().orEmpty()
        val a = artist?.trim().orEmpty()
        return if (t.isNotEmpty() && a.isNotEmpty()) TitleArtist(t, a) else null
    }
}
