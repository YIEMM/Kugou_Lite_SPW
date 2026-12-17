package cn.spw.kugou.lite.sidecar

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import cn.spw.kugou.lite.diag.Diag

/** 解析出的一个 METADATA_BLOCK。 */
internal class FlacBlock(
    /** 块类型：0=STREAMINFO、4=VORBIS_COMMENT、6=PICTURE。 */
    val type: Int,
    /** 是否是块链的最后一个（头字节最高位）。 */
    val isLast: Boolean,
    /** 块数据（不含 4 字节头）。 */
    val data: ByteArray,
)

/** FLAC PICTURE 块的解析结果。 */
internal class PictureInfo(val mime: String, val data: ByteArray)

/**
 * FLAC 元数据块**只读**解析（[FlacTagWriter] 与单测共用）。
 *
 * 用户反馈「FLAC 无法写入封面与歌词」的排查结论（宿主 TagParser 反汇编确认）：
 * 宿主读 FLAC 封面 = METADATA_BLOCK_PICTURE（type 6）；
 * 读 FLAC 歌词 = Vorbis Comment 的 `LYRICS` / `UNSYNCEDLYRICS` 字段。
 * 本插件此前只写同名 `.lrc` sidecar、封面明确跳过 FLAC —— 这就是缺口。
 */
internal object FlacTagReader {

    /** 读满 [len] 字节；EOF 提前返回 false（与 InputStream.read 的部分读区分开）。 */
    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    /** 跳过 [n] 字节（skip 可以只跳一部分，返回实际跳过数；EOF 停止）。 */
    private fun skipFully(input: InputStream, n: Long): Long {
        var skipped = 0L
        while (skipped < n) {
            val k = input.skip(n - skipped)
            if (k > 0L) {
                skipped += k
            } else if (input.read() < 0) {
                break
            } else {
                skipped++
            }
        }
        return skipped
    }

    /**
     * 解析块链；非 FLAC 文件返回空列表。
     * 2026-12-17（A4/C）：改流式读元数据块。以前 `file.readBytes()` 把全部音频读进内存只为拿元数据，
     * 每首歌写标签时要整文件读两遍（块链一次、audioDataStart 一次）；现在内存只与元数据块大小相关。
     */
    fun readBlocks(file: File): List<FlacBlock> {
        return runCatching {
            file.inputStream().buffered().use { input ->
                val magic = ByteArray(4)
                if (!readFully(input, magic, 4) || String(magic, Charsets.US_ASCII) != "fLaC") return emptyList()
                val blocks = ArrayList<FlacBlock>()
                val h = ByteArray(4)
                while (readFully(input, h, 4)) {
                    val h0 = h[0].toInt() and 0xFF
                    val type = h0 and 0x7F
                    val isLast = (h0 and 0x80) != 0
                    val len = ((h[1].toInt() and 0xFF) shl 16) or
                        ((h[2].toInt() and 0xFF) shl 8) or
                        (h[3].toInt() and 0xFF)
                    val data = ByteArray(len)
                    if (!readFully(input, data, len)) break
                    blocks.add(FlacBlock(type, isLast, data))
                    if (isLast) break
                }
                blocks
            }
        }.getOrElse { emptyList() }
    }

    /** 音频数据在文件中的起点（块链结束处）；流式跳过元数据，不把整个文件读入内存。 */
    fun audioDataStart(file: File): Long {
        return runCatching {
            file.inputStream().buffered().use { input ->
                val magic = ByteArray(4)
                if (!readFully(input, magic, 4) || String(magic, Charsets.US_ASCII) != "fLaC") return 0L
                var pos = 4L
                val h = ByteArray(4)
                while (readFully(input, h, 4)) {
                    val h0 = h[0].toInt() and 0xFF
                    val len = ((h[1].toInt() and 0xFF) shl 16) or
                        ((h[2].toInt() and 0xFF) shl 8) or
                        (h[3].toInt() and 0xFF)
                    pos += 4L + len
                    skipFully(input, len.toLong())
                    if ((h0 and 0x80) != 0) break
                }
                pos.coerceAtMost(file.length())
            }
        }.getOrElse { 0L }
    }

    /** PICTURE 块 → (mime, 图片数据)。 */
    fun parsePicture(block: FlacBlock): PictureInfo {
        val d = block.data
        var p = 0
        fun i32(): Int {
            val v = ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or
                ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)
            p += 4
            return v
        }
        i32() // picture type（3 = front cover）
        val mimeLen = i32()
        val mime = String(d, p, mimeLen, Charsets.US_ASCII)
        p += mimeLen
        val descLen = i32()
        p += descLen // 描述符内容（i32 已跳过长度字段本身）
        p += 16 // width / height / depth / colors
        val dataLen = i32()
        val data = d.copyOfRange(p, p + dataLen)
        return PictureInfo(mime, data)
    }

    /**
     * VORBIS_COMMENT 块 → **原始条目列表**（键保持原大小写、保留重复键）。
     * 2026-12-17（A4/C）：旧实现返回 Map，遇到多个同名 ARTIST / PERFORMER 时后一个覆盖前一个，
     * 写回歌词就永久丢掉其它值；写路径改用本入口做条目级保留与 LYRICS 替换。
     */
    fun parseVorbisCommentEntries(block: FlacBlock): List<Pair<String, String>> {
        val d = block.data
        var p = 0
        // Vorbis Comment 的整数是**小端**（Xiph 规范：little-endian）。
        // 早期这里按大端读，把 vendor 长度 32（字节 20 00 00 00）解析成 536870912，指针飞出块尾。
        fun i32(): Int {
            if (p + 4 > d.size) throw IllegalArgumentException("Vorbis Comment 截断 @$p/${d.size}")
            val v = (d[p].toInt() and 0xFF) or
                ((d[p + 1].toInt() and 0xFF) shl 8) or
                ((d[p + 2].toInt() and 0xFF) shl 16) or
                ((d[p + 3].toInt() and 0xFF) shl 24)
            p += 4
            return v
        }
        val vendorLen = i32()
        if (vendorLen < 0 || p + vendorLen > d.size) return emptyList()
        p += vendorLen
        val count = i32()
        if (count < 0) return emptyList()
        val out = ArrayList<Pair<String, String>>(minOf(count, 10_000))
        repeat(count) {
            val len = i32()
            if (len < 0 || p + len > d.size) return out
            val entry = String(d, p, len, Charsets.UTF_8)
            p += len
            val idx = entry.indexOf('=')
            if (idx > 0) out.add(entry.substring(0, idx) to entry.substring(idx + 1))
        }
        return out
    }

    /** VORBIS_COMMENT 块 → 字段表（键统一大写；同名多值按旧契约后者生效，仅展示/查询用）。 */
    fun parseVorbisComment(block: FlacBlock): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in parseVorbisCommentEntries(block)) out[k.uppercase()] = v
        return out
    }
}

/**
 * 用改名的方式把 [from] 覆盖到 [to]；成功返回 true，失败不动任何文件、不抛。
 *
 * 不用 `File.renameTo`：本机 JDK 25 上它覆盖已存在的目标一律返回 false（与文件名、句柄
 * 无关，2026-12-05 实测），调用方于是落进「改名失败 → 删目标 → 再改名」的回退 ——
 * 平白多一次删除，还有一个目标不存在的空窗；目标被宿主开着时更会删掉正在用的文件。
 */
internal fun replaceByMove(from: File, to: File): Boolean = try {
    java.nio.file.Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    true
} catch (e: java.io.IOException) {
    false
}

/**
 * FLAC 元数据写入：封面（PICTURE 块）与歌词（Vorbis Comment `LYRICS` 字段）。
 *
 * ## 为什么手写而不是用宿主的 JAudioTagger
 *
 * 宿主进程里虽有 `org.jaudiotagger`，但插件是 compileOnly 宿主 API 的
 * 独立构建，没有它的编译期依赖；反射调用整条 JAudioTagger 链路
 * （AudioFileIO → FlacTag → TagField）脆弱且难单测。FLAC 块结构本身
 * 规整（magic + 块链 + 音频），手写解析/重建各 60 行，行为完全可控。
 *
 * ## 写入方式
 *
 * **流式重建**：解析现有块链 → 替换/插入目标块 → 新块链 + 原样复制音频
 * 到临时文件 → rename。幂等：目标块已存在（封面）或字段值相同（歌词）时
 * 不重写文件。
 *
 * ## 并发安全（2026-12-05「夏空不能播放」）
 *
 * 同一文件的写入由 [MetadataFileLock] 串行化；临时文件名每次唯一；改名失败
 * **绝不删除目标文件**，也不留下 `.flactmp`。
 *
 * 旧实现三样都没有：几个线程同时进来共用 `<名>.flactmp`，互相截断对方的临时文件；
 * 后来的改名时临时文件已被先来的拿走，改名失败，回退 `file.delete()` ——
 * 删掉的是刚下好的完好缓存，宿主加载失败，12 秒后才被下一轮补齐重新下载。
 */
object FlacTagWriter {

    /** 仅供测试：临时文件写完、改名之前停一下，用来复现并发写同一文件。 */
    @Volatile
    internal var beforeRenameHookForTest: (() -> Unit)? = null

    private const val TYPE_VORBIS_COMMENT = 4
    private const val TYPE_PICTURE = 6
    private const val VENDOR = "kugou-lite"

    /**
     * 写入封面与/或歌词。
     *
     * @param picture 封面字节（null = 不动封面）
     * @param mime 封面 MIME（picture 非 null 时必填）
     * @param lyrics 歌词文本（null = 不动歌词）
     * @return 是否就绪（无需改动也算成功）；非 FLAC 文件返回 false
     */
    fun writeTags(file: File, picture: ByteArray?, mime: String?, lyrics: String?): Boolean =
        MetadataFileLock.withLock(file) { writeTagsLocked(file, picture, mime, lyrics) }

    /** 已持有 [file] 的锁（见 [writeTags]）。 */
    private fun writeTagsLocked(file: File, picture: ByteArray?, mime: String?, lyrics: String?): Boolean {
        return try {
            val blocks = FlacTagReader.readBlocks(file)
            if (blocks.isEmpty()) return false

            // ---- 幂等判定（在锁里读：等先到的线程写完之后，文件已是最新状态）
            val (needPicture, needLyrics) = whatIsMissing(blocks, picture, lyrics)
            val existingEntries = blocks.firstOrNull { it.type == TYPE_VORBIS_COMMENT }
                ?.let { FlacTagReader.parseVorbisCommentEntries(it) }
                ?: emptyList()
            if (!needPicture && !needLyrics) return true

            // ---- 重建块链：替换已有的 VC/PICTURE，缺失的补到末尾
            data class NewBlock(val type: Int, val data: ByteArray)
            val newBlocks = ArrayList<NewBlock>()
            var vcDone = false
            for (b in blocks) {
                when (b.type) {
                    TYPE_VORBIS_COMMENT -> {
                        // 2026-12-17（A4/C）：条目级写回，只替换/追加 LYRICS；其它键（含重复 ARTIST）原样保留。
                        if (lyrics == null) {
                            newBlocks.add(NewBlock(TYPE_VORBIS_COMMENT, b.data))
                        } else {
                            val merged = existingEntries.filterNot { it.first.equals("LYRICS", ignoreCase = true) } + ("LYRICS" to lyrics)
                            newBlocks.add(NewBlock(TYPE_VORBIS_COMMENT, buildVorbisCommentEntries(merged)))
                        }
                        vcDone = true
                    }

                    // 已有封面且本次不更新 → 原样保留（幂等）
                    TYPE_PICTURE -> newBlocks.add(NewBlock(TYPE_PICTURE, b.data))
                    else -> newBlocks.add(NewBlock(b.type, b.data))
                }
            }
            if (needPicture && picture != null) {
                newBlocks.add(NewBlock(TYPE_PICTURE, buildPicture(picture, mime ?: "image/jpeg")))
            }
            if (needLyrics && !vcDone && lyrics != null) {
                newBlocks.add(NewBlock(TYPE_VORBIS_COMMENT, buildVorbisCommentEntries(listOf("LYRICS" to lyrics))))
            }

            // ---- 流式写临时文件：magic + 块链 + 原样音频
            val audioStart = FlacTagReader.audioDataStart(file)
            // 临时文件名每次唯一：旧实现固定用 <名>.flactmp，并发时几个线程写的是同一个文件。
            // 后缀仍以 .flactmp 结尾 —— AudioCache 启动清扫按它匹配残留。
            val tmp = File(file.parentFile, file.name + "." + Thread.currentThread().id + "-" + System.nanoTime() + ".flactmp")
            try {
            BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                out.write("fLaC".toByteArray(Charsets.US_ASCII))
                newBlocks.forEachIndexed { i, nb ->
                    val last = i == newBlocks.lastIndex
                    out.write(blockHeader(nb.type, nb.data.size, last))
                    out.write(nb.data)
                }
                // 音频数据原样复制（按 64KB 分段，避免 36MB 整块进内存）
                file.inputStream().use { input ->
                    // 2026-12-17（P4/C）：InputStream.skip 允许只跳一部分；单次 skip 可能没跳过元数据块，
                    // 会把 STREAMINFO/标签块当成音频数据再写一遍。循环跳过直到 audioStart 或 EOF。
                    var skipped = 0L
                    while (skipped < audioStart) {
                        val n = input.skip(audioStart - skipped)
                        if (n > 0L) {
                            skipped += n
                        } else if (input.read() < 0) {
                            break
                        } else {
                            skipped++
                        }
                    }
                    val buf = ByteArray(64 * 1024)

                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            beforeRenameHookForTest?.invoke()
            // 旧实现在这里用 renameTo，于是**每次**都掉进「改名失败 → file.delete() → 再改名」
            // （见 [replaceByMove]）。平时只是多删一次；撞上宿主正开着这个文件时，改名被拒而
            // 删除成功（NIO 通道允许共享删除，2026-12-05 探针实测），删掉的就是宿主正在加载的
            // 完好的缓存。
            val moved = replaceByMove(tmp, file)
            if (!moved) {
                // 改名失败的缘故是宿主正开着这个文件（Windows 上覆盖改名要求对方允许共享删除）。
                // 这里**不删目标**，理由见上。
                // 目标已经是要的内容就算成功（别的写入抢先完成了）；否则如实报失败，
                // 临时文件清掉，文件原封不动 —— 下次缓存命中时 ensureMetadata 会再补。
                val (stillPicture, stillLyrics) = whatIsMissing(FlacTagReader.readBlocks(file), picture, lyrics)
                if (!stillPicture && !stillLyrics) {
                    Diag.info("flac", "元数据已由另一次写入补齐，本次无需改写 ${file.name}")
                    return true
                }
                Diag.warn("flac", "元数据写回失败（改名被拒，目标文件保持原样；宿主可能正开着它）：${file.name}")
                return false
            }
            } finally {
                // 成功时临时文件已经改名成了目标；失败 / 异常时把它清掉，任何路径都不留 .flactmp
                if (tmp.exists()) runCatching { tmp.delete() }
            }
            val what = listOfNotNull(
                if (needPicture) "封面" else null,
                if (needLyrics) "歌词" else null,
            ).joinToString(" + ")
            Diag.info("flac", "已写入 FLAC $what ${file.name}")
            true
        } catch (e: Exception) {
            Diag.warn("flac", "FLAC 元数据写入失败（不影响播放）：${e.message}")
            false
        }
    }

    /** 文件里还缺什么：(要不要写封面, 要不要写歌词)。`picture` / `lyrics` 为 null 表示这次不动它。 */
    private fun whatIsMissing(blocks: List<FlacBlock>, picture: ByteArray?, lyrics: String?): Pair<Boolean, Boolean> {
        val hasPicture = blocks.any { it.type == TYPE_PICTURE }
        val existingLyrics = blocks.firstOrNull { it.type == TYPE_VORBIS_COMMENT }
            ?.let { b -> FlacTagReader.parseVorbisCommentEntries(b).lastOrNull { it.first.equals("LYRICS", ignoreCase = true) }?.second }
        return (picture != null && !hasPicture) to (lyrics != null && existingLyrics != lyrics)
    }

    /** 块头 4 字节：1bit last-flag + 7bit type + 24bit length。 */
    private fun blockHeader(type: Int, len: Int, last: Boolean): ByteArray {
        val h = (if (last) 0x80 else 0x00) or (type and 0x7F)
        return byteArrayOf(
            h.toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        )
    }

    /** 构造 PICTURE 块数据（front cover，宽高信息不填——宿主不读它定位）。 */
    fun buildPicture(data: ByteArray, mime: String): ByteArray {
        val desc = ByteArray(0)
        val size = 4 + 4 + mime.length + 4 + desc.size + 16 + 4 + data.size
        val out = ByteBuffer.allocate(size)
        out.putInt(3) // picture type: front cover
        out.putInt(mime.length)
        out.put(mime.toByteArray(Charsets.US_ASCII))
        out.putInt(desc.size)
        out.put(desc)
        out.putInt(0) // width
        out.putInt(0) // height
        out.putInt(0) // depth
        out.putInt(0) // colors
        out.putInt(data.size)
        out.put(data)
        return out.array()
    }

    /** 构造 VORBIS_COMMENT 块数据（vendor 固定，字段键保持传入时的大小写）。 */
    fun buildVorbisComment(fields: Map<String, String>): ByteArray =
        buildVorbisCommentEntries(fields.map { it.key to it.value })

    /** 构造 VORBIS_COMMENT 块数据：条目列表保留重复键（多值 ARTIST 等）。 */
    fun buildVorbisCommentEntries(fields: List<Pair<String, String>>): ByteArray {
        val vendor = VENDOR.toByteArray(Charsets.UTF_8)
        val entries = fields.map { (k, v) -> "$k=$v".toByteArray(Charsets.UTF_8) }

        val size = 4 + vendor.size + 4 + entries.sumOf { 4 + it.size }
        // **必须小端**（Xiph 规范）：ByteBuffer 默认是大端，
        // 早期漏了 order() 导致写出的块长度字段全错，其它软件/宿主读不了。
        val out = ByteBuffer.allocate(size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.putInt(vendor.size)
        out.put(vendor)
        out.putInt(entries.size)
        for (e in entries) {
            out.putInt(e.size)
            out.put(e)
        }
        return out.array()
    }
}
