package cn.spw.kugou.lite.sidecar

import java.io.File
import java.io.RandomAccessFile

/**
 * 「音频文件里有没有内嵌封面」的统一入口。
 *
 * ## 为什么需要
 *
 * 封面在文件里的位置因格式而异：MP3 是 ID3v2 的 APIC 帧；FLAC 是 METADATA_BLOCK
 * 链里 type = 6 的 PICTURE 块。只看 `Id3CoverWriter.hasApicFrame` 是不够的 ——
 * 它只认 `ID3` 文件头，对以 `fLaC` 开头的 FLAC 恒为 false。结果是 FLAC 在
 * 「地址由空占位补上」的路径上既不等宿主、也不重读、也不探测封面，而那条路径上
 * 插件重建音源是托管加载、宿主不读封面，封面就永远是占位。
 *
 * ## 怎么读
 *
 * 只读文件头，按块头逐块走 METADATA_BLOCK 链，**不把整个文件读进内存**：
 * 无损曲目动辄几十 MB，而这个判断每次切歌都会用到（重建音源前一次、缓存命中
 * 补元数据前一次），只为回答一个是非题去整文件读入不划算
 * （`FlacTagReader.readBlocks` 就是整文件读入的，所以这里没有复用它；
 * 两边对块链的理解是否一致由 `EmbeddedCoverTest` 对照）。
 *
 * PICTURE 在块链里的位置不固定，必须遍历完：`FlacTagWriter.writeTags` 把缺失的
 * PICTURE 补在末尾，随后若还要补歌词、且原文件没有 VORBIS_COMMENT，歌词块会排在
 * PICTURE **之后**。
 *
 * 任何异常都按「没有封面」处理，不向外抛：调用方在切歌路径上，封面判断失败
 * 不该影响起播。
 */
internal object EmbeddedCover {

    /**
     * FLAC METADATA_BLOCK 的 PICTURE 类型。
     * `FlacTagWriter` 里的同名常量是 private 的，这里自己定义一份。
     */
    private const val FLAC_BLOCK_PICTURE = 6

    /** FLAC 的文件头标记，后面紧跟 METADATA_BLOCK 链。 */
    private const val FLAC_MAGIC = "fLaC"

    /** `fLaC` + 至少一个块头。比这还短的文件两种格式都放不下封面。 */
    private const val MIN_AUDIO_LENGTH = 8L

    fun hasEmbeddedCover(file: File): Boolean {
        return try {
            val magic = readMagic(file) ?: return false
            if (magic == FLAC_MAGIC) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(FLAC_MAGIC.length.toLong())
                    hasFlacPicture(raf, fileLength = file.length())
                }
            } else {
                Id3CoverWriter.hasApicFrame(file)
            }
        } catch (t: Throwable) {
            false
        }
    }

    /** 文件头 4 个字节；不是常规文件、太短、读不出来都返回 null。 */
    private fun readMagic(file: File): String? {
        if (!file.isFile || file.length() < MIN_AUDIO_LENGTH) return null
        return RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            if (raf.read(magic) == 4) String(magic, Charsets.US_ASCII) else null
        }
    }

    /**
     * 文件指针已停在 `fLaC` 之后：逐块读块头找 PICTURE。
     *
     * 块头 4 字节：1 位 last 标志 + 7 位类型 + 24 位块体长度。
     * 块链读到 last 标志为止；块头或块体不完整（文件被截断）就当没有封面 ——
     * 不完整的 PICTURE 块解不出图，重读也没有意义。
     */
    private fun hasFlacPicture(raf: RandomAccessFile, fileLength: Long): Boolean {
        val header = ByteArray(4)
        while (true) {
            if (raf.read(header) != 4) return false
            val first = header[0].toInt() and 0xFF
            val isLast = (first and 0x80) != 0
            val type = first and 0x7F
            val bodyLength = ((header[1].toInt() and 0xFF) shl 16) or
                ((header[2].toInt() and 0xFF) shl 8) or
                (header[3].toInt() and 0xFF)
            val bodyEnd = raf.filePointer + bodyLength
            if (type == FLAC_BLOCK_PICTURE) return bodyEnd <= fileLength
            if (bodyEnd > fileLength) return false
            if (isLast) return false
            raf.seek(bodyEnd)
        }
    }
}
