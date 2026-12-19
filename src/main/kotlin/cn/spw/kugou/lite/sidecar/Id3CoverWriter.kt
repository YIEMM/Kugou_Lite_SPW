package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * ID3v2 标签写入器 —— 给缓存的 mp3 补上**内嵌封面**（APIC）与歌词（USLT）。
 *
 * ## 为什么必须写进音频文件
 *
 * 宿主播放条/播放页的封面**不走**图片加载器，而是：
 *
 * ```
 * PlaybackService.refreshCurrentCover
 *   → TagParser.readImage(path, w, h)
 * ```
 *
 * 它要求 `Files.exists(path)`，读的是**本地音频文件的内嵌图**。
 * 这是 SPW_connect_Moe 网易云插件踩了很久才定案的结论（他们的
 * `PlaybarCover` 注释原文）：
 *
 * > 该函数要求 `Files.exists(path)` 且读的是**本地音频文件的内嵌图** ——
 * > 而本插件的 `Track.path` 恒为 `http://127.0.0.1:17788/...`，所以必然抛
 * > `IllegalArgumentException(Failed requirement.)` ⇒ 播放条永远是 ♪ 占位符。
 *
 * 我们比他们有利：**音频本来就是本地文件**（见 [AudioCache]），
 * 所以只要把封面写进 ID3 的 APIC 帧，播放条就会自动显示 —— 不需要反射投递位图。
 *
 * ## 为什么新写的标签用 ID3v2.3 而不是 2.4
 *
 * 2.3 兼容性最好（Windows 资源管理器、各类播放器、JAudioTagger 都稳定支持）。
 * 宿主用的是 JAudioTagger（`TagParser` 内部有 `JAudioTagFileKey`），
 * 它对 2.3 的 APIC 支持最成熟。
 *
 * **但文件里原有什么版本，重写后就还是什么版本**（2026-12-12 起，见 [walk]）：
 * v2.4 的帧长、标志位语义与 v2.3 不同，拿 v2.3 的格式把 v2.4 的帧原样抄过去，
 * 抄过去的就是一堆错位的字节。保持版本不变，原帧只需要原样保留。
 *
 * ## 只**追加**，不动已有帧
 *
 * 已有的 TIT2 / TPE1 等由酷狗自带，要保留。流程是：
 * 1. 按原标签的版本把帧逐个解析出来（还原 unsync、跳过扩展头、页脚不算音频）；
 * 2. 能解析的帧 + 新帧，按同一版本重新编码成一个干净的标签；
 * 3. 标签之后的音频原样接回去。
 *
 * **v2.2 是例外**（2026-12-19 起）：它的帧头是 3 字符帧名 + 3 字节帧长，没有 4 + 4 的格式可用。
 * 需要写封面或歌词时，先把整个标签升到 v2.3（[upgradeV22ToV23]：帧名换 4 字符、PIC 换 APIC），
 * 再走 v2.3 的写入路径；自带 PIC 的 v2.2 文件本来就算「已有封面」，不会被改写。
 *
 * 其余解析不了的版本（未知的 v2.x）**整个跳过、一个字节都不改**：拿 4 + 4 的格式去读只能
 * 得到乱码帧，重写等于把用户的标签抹掉。没有内嵌封面只是少一张图，标签没了是丢数据。
 *
 * ## 写入方式：临时文件 + 整体替换（2026-12-13）
 *
 * 2026-12-13 之前是就地重写：整首歌读进内存 → 把原文件截成 0 → 顺序写回。这几步中间进程被杀
 * （用户关播放器、崩溃）或者磁盘写满，留下的是半截 mp3 —— 它以 `ID3` 开头、已写部分够 8KB
 * 就能过 `isPlausibleAudio`，从此是一份永久的坏缓存。现在原文件只以只读方式打开，新内容写进
 * 同目录的临时文件，写完再整体替换（[replaceByMove]）；任何一步失败，原文件都是原来那一份。
 * 与 [FlacTagWriter] 同一套做法。代价：宿主正开着这个文件时替换会被拒（Windows 的覆盖改名
 * 要求对方允许共享删除），这时如实报失败，下次缓存命中再补。音频按 64KB 分段拷贝，不再整首进内存。
 */
object Id3CoverWriter {

    private const val TAG = "id3"

    /** 封面图过大时跳过：播放条只需要缩略图，几十 KB 足够。 */
    private const val MAX_COVER_BYTES = 2 * 1024 * 1024

    /** 临时文件的后缀（`<文件名>.<线程号>-<纳秒戳>.id3tmp`）。AudioCache 启动清扫按它回收写到一半的残留。 */
    internal const val TMP_SUFFIX = ".id3tmp"

    /** 仅供测试：换掉「整体替换」这一步（模拟宿主正开着文件、改名被拒）。 */
    @Volatile
    internal var replaceForTest: ((File, File) -> Boolean)? = null

    /** 仅供测试：临时文件的标签写完、开始拷音频之前调用（模拟拷到一半磁盘满）。 */
    @Volatile
    internal var beforeAudioCopyForTest: (() -> Unit)? = null

    // 标签头标志位。0x80 / 0x40 三个版本里含义相同；0x10（页脚）只有 v2.4 有，
    // 在 v2.2 里 0x40 是「整标签压缩」—— 所以读扩展头时要先排除 v2.2。
    private const val FLAG_UNSYNC = 0x80
    private const val FLAG_EXTENDED = 0x40
    private const val FLAG_FOOTER = 0x10

    /** v2.4 帧标志（第 2 个标志字节）。 */
    private const val V24_FRAME_UNSYNC = 0x02
    private const val V24_FRAME_ENCRYPTED = 0x04
    private const val V24_FRAME_COMPRESSED = 0x08

    /** v2.3 帧标志（第 2 个标志字节）。 */
    private const val V23_FRAME_ENCRYPTED = 0x40
    private const val V23_FRAME_COMPRESSED = 0x80

    private const val FF = 0xFF.toByte()

    /** 「这个版本不支持写入」每个文件只记一次日志：同一首歌会被多个线程反复触达。 */
    private val unsupportedLogged = ConcurrentHashMap.newKeySet<String>()

    /**
     * 文件里是否已有可读的 APIC（封面）帧。
     *
     * 供调用方在写之前判断，避免每次播放都重写整个音频文件 ——
     * 那是「播放到 1 秒卡一下」的直接原因。
     *
     * v2.2 的封面帧叫 `PIC`，同样算「已有」；版本认不出来、帧被压缩 / 加密
     * （宿主读不出）都返回 false。
     */
    fun hasApicFrame(audioFile: File): Boolean {
        if (!audioFile.isFile || audioFile.length() < 10) return false
        return try {
            RandomAccessFile(audioFile, "r").use { raf ->
                val header = readHeader(raf) ?: return false
                if (!readable(header)) return false
                hasFrame(parse(raf, header), "APIC")
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 把封面写入 mp3 的 APIC 帧。
     *
     * 幂等：文件里已有 APIC 帧时直接返回 true，不重复写。
     *
     * @param audioFile 本地 mp3（或其他支持 ID3 的格式）
     * @param coverBytes 封面图片字节（JPEG / PNG）
     * @param mimeType 图片 MIME，如 `image/jpeg`
     * @return 成功写入或已存在返回 true；标签版本不支持写入（未知的 v2.x，或 v2.2 标签
     *         带压缩标志升不了级）返回 false，此时文件原样不动
     */
    fun writeCover(audioFile: File, coverBytes: ByteArray, mimeType: String): Boolean {
        if (!audioFile.isFile || audioFile.length() == 0L) return false
        if (coverBytes.isEmpty() || coverBytes.size > MAX_COVER_BYTES) {
            Diag.warn(TAG, "封面尺寸不合适（${coverBytes.size} 字节），跳过")
            return false
        }

        return try {
            // 每文件一把锁：读原文件、写临时文件、整体替换是三步，两个线程同时做会互相覆盖
            // （见 MetadataFileLock）。原文件只以只读方式打开，任何一步失败它都还是原来那一份。
            MetadataFileLock.withLock(audioFile) {
                when (val plan = coverPlan(audioFile, coverBytes, mimeType)) {
                    is Plan.Done -> plan.result
                    is Plan.Write -> commit(audioFile, plan)
                }
            }
        } catch (e: Exception) {
            Diag.warn(TAG, "写入封面失败：${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 读完原文件之后的打算：要么不用改文件（[Plan.Done]），要么要写一个新标签（[Plan.Write]）。
     *
     * 分成「读」和「写」两步、中间**把原文件的句柄关掉**是必须的：替换之前只要还留着句柄，
     * Windows 上的覆盖改名就会被拒（2026-12-13 第一版就是这么红的）。
     */
    private sealed class Plan private constructor() {
        class Done(val result: Boolean) : Plan()

        /** [tag] 是新标签；[audioStart] 是音频在原文件里的起点；[log] 是写成之后才记的那句话。 */
        class Write(val tag: ByteArray, val audioStart: Long, val log: String) : Plan()
    }

    /** 只读打开 [audioFile] 读一遍，算出要写什么；返回时句柄已经关了。 */
    private fun coverPlan(audioFile: File, cover: ByteArray, mime: String): Plan =
        RandomAccessFile(audioFile, "r").use { raf ->
            val header = readHeader(raf)
            if (header == null) {
                // 文件没有 ID3 标签：新建一个只含 APIC 的标签，原文件整个都是音频
                Plan.Write(freshTag(cover, mime), 0L, "已新建 ID3 标签并写入封面（${cover.size} 字节）")
            } else if (!writable(header)) {
                logUnsupported(audioFile, header, "封面")
                Plan.Done(false)
            } else {
                // v2.2：先整标签升到 v2.3，再按 v2.3 的规矩往下走（见 upgradeV22ToV23）。
                // 升不了（压缩标志等）就照旧放弃，原文件不动。
                val parsed = upgraded(raf, header, audioFile) ?: return@use Plan.Done(false)
                // 已有 APIC 就不重复写（避免每次播放都重写文件）
                if (hasFrame(parsed, "APIC")) {
                    Plan.Done(true)
                } else {
                    val tag = buildTag(parsed, parsed.frames + parseFrame(buildApicFrame(cover, mime)))
                    Plan.Write(
                        tag,
                        parsed.audioStart,
                        "已写入封面帧（${cover.size} 字节，v2.${parsed.header.majorVersion}，保留原帧 ${parsed.frames.size} 个）",
                    )
                }
            }
        }

    /** 把打算落地：临时文件 + 整体替换，成功才记日志。 */
    private fun commit(audioFile: File, plan: Plan.Write): Boolean {
        val ok = replaceAtomically(audioFile, plan.tag, plan.audioStart)
        if (ok) Diag.info(TAG, plan.log)
        return ok
    }

    /** 已解析的 ID3v2 头信息。 */
    private data class Header(
        val majorVersion: Int,
        /** 标签区总大小（不含 10 字节头，也不含 v2.4 的页脚）。 */
        val tagSize: Int,
        /** 原标签的 flags。 */
        val flags: Int,
    )

    /**
     * 一个帧：帧名、两个标志字节、**还原 unsync 之后**的帧体。
     *
     * 帧体对写入器是不透明的：压缩 / 加密 / 带数据长度指示的帧原样保留，
     * 不解压也不解密 —— 只要边界与标志对得上，重新编码后宿主读到的就是原样。
     */
    private class Frame(val id: String, val flag0: Int, val flag1: Int, val body: ByteArray)

    /** 一次解析的结果。 */
    private class Parsed(
        val header: Header,
        val frames: List<Frame>,
        /** 音频数据的起点：标签区之后，v2.4 带页脚时还要再跳过 10 字节。 */
        val audioStart: Long,
    )

    private fun readable(header: Header): Boolean = header.majorVersion in 2..4

    /** v2.2 也能写：先经 [upgradeV22ToV23] 升到 v2.3 再走 v2.3 的路径。 */
    private fun writable(header: Header): Boolean =
        header.majorVersion == 2 || header.majorVersion == 3 || header.majorVersion == 4

    private fun readHeader(raf: RandomAccessFile): Header? {
        if (raf.length() < 10) return null
        raf.seek(0)
        val head = ByteArray(10)
        raf.readFully(head)
        if (head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != '3'.code.toByte()) {
            return null
        }
        val major = head[3].toInt() and 0xFF
        // syncsafe integer：每字节只用低 7 位
        val size = syncsafe(head, 6)
        val flags = head[5].toInt() and 0xFF
        return Header(major, size, flags)
    }

    /**
     * 解析标签：帧区起点（跳过扩展头）、帧列表、音频起点。
     *
     * 声明的标签长度可能大于文件（截断）：以文件为准。
     */
    private fun parse(raf: RandomAccessFile, header: Header): Parsed {
        val major = header.majorVersion
        val tagEnd = minOf(10L + header.tagSize, raf.length())
        var start = 10L
        if (major != 2 && header.flags and FLAG_EXTENDED != 0) {
            // 扩展头长度 4 字节：v2.3 的数值**不含自身**且是大端，v2.4 的**含自身**且是
            // syncsafe（与 AudioTags.readId3 同一口径）。读不到就当没有，交给帧遍历去停。
            val ext = ByteArray(4)
            raf.seek(10)
            if (raf.read(ext) == 4) {
                start += if (major == 3) 4L + be32(ext, 0) else syncsafe(ext, 0).toLong()
            }
        }
        start = start.coerceAtMost(tagEnd)
        val region = ByteArray((tagEnd - start).toInt())
        if (region.isNotEmpty()) {
            raf.seek(start)
            raf.readFully(region)
        }
        val audioStart = 10L + header.tagSize +
            if (major == 4 && header.flags and FLAG_FOOTER != 0) 10L else 0L
        return Parsed(header, walk(region, major, header.flags), audioStart)
    }

    /**
     * 逐帧遍历帧区。
     *
     * ## v2.4 的帧长有两种写法，都认
     *
     * 规范写法是 syncsafe（每字节只用低 7 位），但有的工具写 v2.4 头、帧长却按
     * v2.3 的大端写。长度 ≥ 128 时两种读法不同，读错了后面的帧全部错位。
     *
     * 所以两种读法各走一遍，取**能正常走到帧区结尾**（停在填充或末尾）的那一种；
     * 都走不通（原标签本身错位，见 [buildTag] 里的真机案例）就按规范读 ——
     * 规范读法至少保证不越过声明长度。
     *
     * 遇到以下情况立即停止（与宿主解析器行为一致）：
     * - 填充字节（全 0）
     * - 越界
     * - 帧名不是可打印 ASCII
     */
    private fun walk(region: ByteArray, major: Int, tagFlags: Int): List<Frame> {
        // v2.3 的 unsync 是标签级标志，作用于整个帧区 —— **连帧头和帧长字段一起做**，
        // 帧长记录的是还原之后的长度。所以必须先把整段还原，再按帧长切；
        // 逐帧还原会错位（帧体里有 FF 00 时原样字节比帧长多）。
        val data = if (major == 3 && tagFlags and FLAG_UNSYNC != 0) deUnsync(region) else region
        if (major != 4) return walkWith(data, major, tagFlags, syncsafeSizes = false).frames
        val bySpec = walkWith(data, major, tagFlags, syncsafeSizes = true)
        if (bySpec.clean) return bySpec.frames
        val plain = walkWith(data, major, tagFlags, syncsafeSizes = false)
        return if (plain.clean) plain.frames else bySpec.frames
    }

    private class Walk(
        val frames: List<Frame>,
        /** 是否正常走到帧区结尾（填充或末尾），而不是被一个读不通的帧打断。 */
        val clean: Boolean,
    )

    private fun walkWith(region: ByteArray, major: Int, tagFlags: Int, syncsafeSizes: Boolean): Walk {
        val hdr = if (major == 2) 6 else 10
        // v2.2 的帧头是「3 字符帧名 + 3 字节帧长」，v2.3 起才是「4 字符帧名 + 4 字节帧长 + 2 字节标志」
        val idLen = if (major == 2) 3 else 4
        // v2.4：unsync 标志在帧上，标签级标志只是「所有帧都做了」的简写，帧长字段不参与。
        // v2.3 的标签级 unsync 在 walk() 里已经整段还原过了，这里按普通帧切。
        val allFramesUnsynced = major == 4 && tagFlags and FLAG_UNSYNC != 0
        val out = ArrayList<Frame>()
        var pos = 0
        while (pos + hdr <= region.size) {
            // 填充字节表示帧区结束
            if (region[pos] == 0.toByte()) return Walk(out, clean = true)

            // 帧名必须全是可打印 ASCII
            if (!validId(region, pos, idLen)) break
            val id = String(region, pos, idLen, Charsets.ISO_8859_1)

            var flag0 = 0
            var flag1 = 0
            val size: Int
            if (major == 2) {
                size = be24(region, pos + idLen)
            } else {
                size = if (syncsafeSizes) {
                    val allSevenBit = (0 until 4).all { region[pos + idLen + it].toInt() and 0x80 == 0 }
                    if (allSevenBit) syncsafe(region, pos + idLen) else -1
                } else {
                    be32(region, pos + idLen)
                }
                if (size < 0) break
                flag0 = region[pos + idLen + 4].toInt() and 0xFF
                flag1 = region[pos + idLen + 5].toInt() and 0xFF
            }

            val bodyEnd = pos + hdr + size
            if (bodyEnd > region.size) break

            var body = region.copyOfRange(pos + hdr, bodyEnd)
            if (allFramesUnsynced || (major == 4 && flag1 and V24_FRAME_UNSYNC != 0)) {
                body = deUnsync(body)
                flag1 = flag1 and V24_FRAME_UNSYNC.inv()
            }
            out.add(Frame(id, flag0, flag1, body))
            pos = bodyEnd
            if (pos == region.size) return Walk(out, clean = true)
        }
        return Walk(out, clean = false)
    }

    /** unsynchronisation 的逆变换：把每个 `FF 00` 还原成 `FF`。 */
    private fun deUnsync(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(src.size)
        var i = 0
        while (i < src.size) {
            val b = src[i]
            out.write(b.toInt())
            i += if (b == FF && i + 1 < src.size && src[i + 1] == 0.toByte()) 2 else 1
        }
        return out.toByteArray()
    }

    /** 帧名必须全是可打印 ASCII（与宿主解析器的容错口径一致，不卡死在 A-Z0-9）。 */
    private fun validId(b: ByteArray, pos: Int, len: Int): Boolean {
        for (i in 0 until len) {
            val c = b[pos + i].toInt() and 0xFF
            if (c < 0x20 || c > 0x7E) return false
        }
        return true
    }

    /**
     * 标签里是否已有可读的 [frameId] 帧。
     *
     * ## 必须逐帧遍历，不能整个标签区搜字节
     *
     * 早期实现直接 `buf.find(id)`，会在两种情况下误判：
     * 1. **填充之后的帧**：旧实现把新帧写到了尾部填充后面，
     *    宿主的 jaudiotagger 扫到填充就停，读不到 —— 但我们自己
     *    整区搜索却「找到」了，于是误以为已存在，跳过重写。
     * 2. 帧内容里恰好出现相同四字节。
     *
     * 被压缩 / 加密的帧宿主解不开，不算「已有」（封面会再写一个可读的）。
     * v2.2 的封面帧叫 `PIC`，查 APIC 时一并认。
     */
    private fun hasFrame(parsed: Parsed, frameId: String): Boolean {
        val major = parsed.header.majorVersion
        return parsed.frames.any { frame ->
            val sameName = frame.id == frameId || (frameId == "APIC" && major == 2 && frame.id == "PIC")
            val readable = when (major) {
                4 -> frame.flag1 and (V24_FRAME_COMPRESSED or V24_FRAME_ENCRYPTED) == 0
                2 -> true
                else -> frame.flag1 and (V23_FRAME_COMPRESSED or V23_FRAME_ENCRYPTED) == 0
            }
            sameName && readable
        }
    }

    /** 文件没有 ID3 标签时新建的标签：v2.3，只含 APIC。原文件整个都是音频，由 [replaceAtomically] 原样接在后面。 */
    private fun freshTag(cover: ByteArray, mime: String): ByteArray {
        val apic = buildApicFrame(cover, mime)
        val total = apic.size
        val out = ByteArray(10 + total)
        // "ID3" + version 2.3.0 + flags 0 + syncsafe size
        out[0] = 'I'.code.toByte(); out[1] = 'D'.code.toByte(); out[2] = '3'.code.toByte()
        out[3] = 3; out[4] = 0; out[5] = 0
        out[6] = ((total shr 21) and 0x7F).toByte()
        out[7] = ((total shr 14) and 0x7F).toByte()
        out[8] = ((total shr 7) and 0x7F).toByte()
        out[9] = (total and 0x7F).toByte()
        System.arraycopy(apic, 0, out, 10, apic.size)
        return out
    }

    /**
     * 在已有标签末尾追加 APIC 帧，并更新标签大小。
     *
     * ## 必须用「重建」而不是「拼接」
     *
     * 真机踩坑（关键）：酷狗返回的部分 mp3 自带**损坏的 ID3 标签** ——
     * 实测某首歌的 TALB 帧声明 size=59，但实际内容占 60 字节，
     * 于是所有后续帧的解析整体偏移 1 字节：
     *
     * ```
     * 期望: ...ver.>APIC<size>...
     * 实际: ...ver.>A|PIC<size>...   ← APIC 的首字母 A 被上一帧吞掉
     * ```
     *
     * 在这类坏标签后直接拼接新帧，结果一定是错位的：写进去的 APIC
     * 会被解析成 `PIC`，size 也读成天文数字（实测 22 MB）。
     *
     * 所以这里**不信任原标签的帧结构**，改为：
     * 1. 把原标签里的帧**逐个重新解析并规范化**（能解析的保留，解析不了的丢弃）
     * 2. 用规范的帧重新拼一个干净的标签
     * 3. 追加新帧
     *
     * 这样无论原标签是否损坏，输出都是合法的。
     *
     * ## 标志位要与内容一致
     *
     * 扩展头、页脚不保留，unsync 已经还原 —— 对应的标签标志位必须清掉，
     * 否则读取方会去找不存在的东西。其余标志（v2.3 的实验位等）原样保留。
     *
     * 只产出标签本身，不碰文件；音频由 [replaceAtomically] 原样接在后面。
     */
    private fun buildTag(parsed: Parsed, frames: List<Frame>): ByteArray {
        val header = parsed.header
        val major = header.majorVersion
        val encoded = frames.map { encodeFrame(it, major) }
        val tagSize = encoded.sumOf { it.size }

        var clear = FLAG_UNSYNC or FLAG_EXTENDED
        if (major == 4) clear = clear or FLAG_FOOTER
        val flags = header.flags and clear.inv()

        val tag = ByteArray(10 + tagSize)
        tag[0] = 'I'.code.toByte(); tag[1] = 'D'.code.toByte(); tag[2] = '3'.code.toByte()
        tag[3] = major.toByte(); tag[4] = 0
        tag[5] = flags.toByte()
        tag[6] = ((tagSize shr 21) and 0x7F).toByte()
        tag[7] = ((tagSize shr 14) and 0x7F).toByte()
        tag[8] = ((tagSize shr 7) and 0x7F).toByte()
        tag[9] = (tagSize and 0x7F).toByte()
        var at = 10
        for (f in encoded) {
            System.arraycopy(f, 0, tag, at, f.size)
            at += f.size
        }
        return tag
    }

    /**
     * 把「新标签 + 从 [audioStart] 起的原音频」写进同目录的临时文件，写完再整体替换 [audioFile]。
     *
     * 原文件从头到尾只读。返回 false 表示没换成 —— 此刻磁盘上仍是原来那一份：
     * 替换被拒（宿主正开着这个文件，见 [replaceByMove]）或者中途出错。任何路径都不留临时文件。
     */
    private fun replaceAtomically(audioFile: File, tag: ByteArray, audioStart: Long): Boolean {
        // 临时文件名每次唯一：同一个目录里可能还有别的文件正在写标签
        val tmp = File(
            audioFile.parentFile,
            audioFile.name + "." + Thread.currentThread().id + "-" + System.nanoTime() + TMP_SUFFIX,
        )
        try {
            BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                out.write(tag)
                beforeAudioCopyForTest?.invoke()
                // 音频数据原样复制（按 64KB 分段，不把整首歌读进内存）
                RandomAccessFile(audioFile, "r").use { src ->
                    src.seek(audioStart)
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            val moved = replaceForTest?.invoke(tmp, audioFile) ?: replaceByMove(tmp, audioFile)
            if (!moved) {
                // 这里**不删目标**：它可能正被宿主读着（见 replaceByMove）。如实报失败，
                // 文件原封不动 —— 下次缓存命中时 ensureMetadata 会再补。
                Diag.warn(TAG, "写回失败（改名被拒，文件保持原样；宿主可能正开着它）：${audioFile.name}")
            }
            return moved
        } finally {
            // 成功时临时文件已经改名成了目标；失败 / 异常时把它清掉
            if (tmp.exists()) tmp.delete()
        }
    }

    /** 一个帧按 [major] 版本的帧头格式编码（10 字节头 + 帧体）。 */
    private fun encodeFrame(frame: Frame, major: Int): ByteArray {
        val size = if (major == 4) syncsafeBytes(frame.body.size) else be32Bytes(frame.body.size)
        val out = ByteArray(10 + frame.body.size)
        frame.id.toByteArray(Charsets.ISO_8859_1).copyInto(out, 0)
        size.copyInto(out, 4)
        out[8] = frame.flag0.toByte()
        out[9] = frame.flag1.toByte()
        frame.body.copyInto(out, 10)
        return out
    }

    /** 把一段「10 字节头 + 帧体」的新建帧字节拆成 [Frame]（v2.3 格式，无标志）。 */
    private fun parseFrame(raw: ByteArray): Frame =
        Frame(
            id = String(raw, 0, 4, Charsets.ISO_8859_1),
            flag0 = raw[8].toInt() and 0xFF,
            flag1 = raw[9].toInt() and 0xFF,
            body = raw.copyOfRange(10, raw.size),
        )

    /**
     * 构造 ID3v2.3 APIC 帧。
     *
     * 帧结构：
     * ```
     * 'APIC' + size(4, 大端) + flags(2) + encoding(1)
     *   + MIME(ASCII, 0 结尾) + pictureType(1) + description(0 结尾)
     *   + pictureData
     * ```
     * APIC 的帧体格式在 v2.3 与 v2.4 里完全一样，所以 v2.4 标签里可以直接复用。
     */
    private fun buildApicFrame(cover: ByteArray, mime: String): ByteArray {
        val mimeBytes = mime.toByteArray(Charsets.ISO_8859_1)
        // encoding(1) + mime + 0 + type(1) + desc(0)
        val bodySize = 1 + mimeBytes.size + 1 + 1 + 1 + cover.size
        val frame = ByteArray(10 + bodySize)

        frame[0] = 'A'.code.toByte()
        frame[1] = 'P'.code.toByte()
        frame[2] = 'I'.code.toByte()
        frame[3] = 'C'.code.toByte()
        putBe32(frame, 4, bodySize)
        // flags
        frame[8] = 0; frame[9] = 0

        var pos = 10
        frame[pos++] = 0                       // encoding: ISO-8859-1
        System.arraycopy(mimeBytes, 0, frame, pos, mimeBytes.size)
        pos += mimeBytes.size
        frame[pos++] = 0                       // MIME 结束
        frame[pos++] = 3                       // picture type 3 = front cover
        frame[pos++] = 0                       // description 空串结束
        System.arraycopy(cover, 0, frame, pos, cover.size)
        return frame
    }

    /**
     * 解析标签；源是 v2.2 时先把整标签升到 v2.3（[upgradeV22ToV23]），调用方按 v2.3 的规矩往下走。
     *
     * 只在**需要写**封面 / 歌词时才走到这里：`hasApicFrame` 把 v2.2 自带的 PIC 算作「已有封面」，
     * 所以自带封面的 v2.2 文件永远不会被改写（幂等）。返回时句柄已经关了。
     *
     * @return v2.3 / v2.4 的解析结果；v2.2 标签升不了（带压缩标志、头损坏）时 null —— 调用方放弃，原文件不动
     */
    private fun upgraded(raf: RandomAccessFile, header: Header, audioFile: File): Parsed? {
        if (header.majorVersion != 2) return parse(raf, header)
        return try {
            // 纯函数：输入是标签本身的字节（10 字节头 + 帧区 + 填充），与文件读写无关，便于单测
            val region = ByteArray(10 + header.tagSize)
            raf.seek(0)
            raf.readFully(region)
            // 音频起点按【原 v2.2 标签】算：升级会丢帧，新标签比原标签短，拿新标签的长度当起点
            // 就会从原标签中间开始拷音频（帧头字节的 55 54 54… 混进音频开头）
            parseTag(upgradeV22ToV23(region), audioStart = 10L + header.tagSize)
        } catch (e: Exception) {
            Diag.warn(TAG, "ID3v2.2 标签升不到 v2.3，放弃写入：${e.javaClass.simpleName}: ${e.message}（${audioFile.name}）")
            null
        }
    }

    /** 把一个已经成形的 v2.3 标签（[upgradeV22ToV23] 的产物）再解析成帧，供 buildTag 追加新帧。 */
    private fun parseTag(tag: ByteArray, audioStart: Long): Parsed {
        val head = Header(3, syncsafe(tag, 6), 0)
        return Parsed(head, walk(tag.copyOfRange(10, tag.size), 3, 0), audioStart)
    }

    /**
     * ID3v2.2 → ID3v2.3 的整标签升级（纯函数）。
     *
     * ## 为什么是「整标签升级」
     *
     * v2.2 的封面帧叫 `PIC`，帧头是 3 字符帧名 + 3 字节帧长。往 v2.2 文件里写封面只有两条路：
     * 按 v2.2 的帧格式追加一个 PIC，或者「保留 v2.2 标签 + 另加一个 v2.3 标签」—— 后者文件里
     * 会出现两个 ID3 头，宿主的 jaudiotagger 只读第一个，新写的等于没写。所以选整标签升级：
     * 帧名按对照表换成 4 字符，帧体布局相同的原样保留，PIC 的「3 字符图片格式」换成 MIME。
     *
     * ## v2.2 标志位
     *
     * v2.2 只有 0x40（整标签压缩）这一个有定义的标志位，而且规范没给解压方法 → 抛
     * [IllegalArgumentException]，调用方放弃、原文件不动。
     *
     * ## 丢弃的帧
     *
     * 对照表里没有的帧、数值字段宽度在两版之间变了的帧**丢弃并记一条 DEBUG**，
     * 不抛异常、不中止 —— 少一帧比整首歌写不进封面强。
     *
     * @param bytes 标签字节：`ID3` + 版本(2) + 标志(1) + 大小(4, syncsafe) + 帧区 + 填充
     * @return 合法的 v2.3 标签（10 字节头 + 帧，无填充）
     * @throws IllegalArgumentException 入参不是 v2.2 标签，或带压缩标志
     */
    internal fun upgradeV22ToV23(bytes: ByteArray): ByteArray {
        if (bytes.size < 10 || String(bytes, 0, 3, Charsets.ISO_8859_1) != "ID3" || (bytes[3].toInt() and 0xFF) != 2) {
            throw IllegalArgumentException("不是 ID3v2.2 标签")
        }
        val flags = bytes[5].toInt() and 0xFF
        // v2.2 的 0x40 是「整标签压缩」，规范没有定义解压方法
        if (flags and 0x40 != 0) throw IllegalArgumentException("ID3v2.2 标签带压缩标志（0x40），无法升级")
        val declared = syncsafe(bytes, 6)
        // 以实际字节为准：声明长度超出输入的部分（截断的标签）不当成帧
        val bodyEnd = minOf(10 + declared, bytes.size)
        val out = ArrayList<Frame>()
        var pos = 10
        while (pos + 6 <= bodyEnd) {
            if (bytes[pos] == 0.toByte()) break
            if (!validId(bytes, pos, 3)) break
            val id = String(bytes, pos, 3, Charsets.ISO_8859_1)
            val size = be24(bytes, pos + 3)
            val end = pos + 6 + size
            if (end > bodyEnd) break
            val frameBody = bytes.copyOfRange(pos + 6, end)
            val mapped = when (id) {
                "PIC" -> picToApic(frameBody)
                // 帧体布局与 v2.3 不同、不能原样搬的：丢弃（见函数注释）
                "BUF", "EQU", "ETC", "MLL", "STC", "REV", "CRM", "IPL", "POP" -> null
                else -> V22_TO_V23[id]?.let { Frame(it, 0, 0, frameBody) }
            }
            if (mapped == null) {
                Diag.debug(TAG, "ID3v2.2 → v2.3 升级：帧 $id 无法转换，已丢弃")
            } else {
                out += mapped
            }
            pos = end
        }
        return buildTag(Parsed(Header(3, 0, 0), out, 0L), out)
    }

    /**
     * v2.2 的 PIC 帧体转成 v2.3 的 APIC 帧体。
     *
     * PIC：encoding(1) + 图片格式(3，如 "JPG") + 图片类型(1) + 描述 + 图片数据
     * APIC：encoding(1) + MIME(0 结尾) + 图片类型(1) + 描述 + 图片数据
     *
     * 描述的终止符宽度取决于 encoding：ISO-8859-1 是 1 个 0，UTF-16 是 2 个 0，所以按对应步长去找。
     * 按错步长找只会把切点挪到别的位置，而「描述 + 终止符 + 图片」是同一段字节原样重排，
     * 输出逐字节相同（变异自检实测：这个变异不可杀）。步长只影响日志里字段的拆分，不影响产物。
     *
     * @return APIC 帧；帧体畸形（描述没有终止符）时 null（调用方丢弃该帧）
     */
    private fun picToApic(pic: ByteArray): Frame? {
        // encoding(1) + 格式(3) + 类型(1) + 至少一个终止符
        if (pic.size < 6) return null
        val encoding = pic[0].toInt() and 0xFF
        if (encoding != 0 && encoding != 1) return null
        val format = String(pic, 1, 3, Charsets.ISO_8859_1)
        val mime = when (format.uppercase()) {
            "JPG" -> "image/jpeg"
            "PNG" -> "image/png"
            // 其他格式：规范写的是 3 字符的文件扩展名，直接拼成 MIME
            else -> "image/" + format.lowercase()
        }
        var at = 5
        val term = if (encoding == 1) 2 else 1
        while (at + term <= pic.size) {
            val zero = (0 until term).all { pic[at + it] == 0.toByte() }
            if (zero) break
            at += term;
        }
        if (at + term > pic.size) return null
        val description = pic.copyOfRange(5, at)
        // 描述后面的终止符原样带过去：宽度由同一个 encoding 决定，两版一致。
        // 第一版漏算了它 —— 帧体少 1 字节而声明长度按「体长度」写，结果音频的第一字节被当成帧体读走。
        val terminator = pic.copyOfRange(at, at + term)
        val image = pic.copyOfRange(at + term, pic.size)
        val mimeBytes = mime.toByteArray(Charsets.ISO_8859_1)
        val body = ByteArray(1 + mimeBytes.size + 1 + 1 + description.size + terminator.size + image.size)
        body[0] = encoding.toByte()
        mimeBytes.copyInto(body, 1)
        var p = 1 + mimeBytes.size
        body[p++] = 0
        body[p++] = pic[4]
        description.copyInto(body, p)
        p += description.size
        terminator.copyInto(body, p)
        p += terminator.size
        image.copyInto(body, p)
        return Frame("APIC", 0, 0, body)
    }

    /**
     * v2.2 的 3 字符帧名 → v2.3 的 4 字符帧名。只列**帧体可以原样搬**的。
     *
     * 依据是实证而不是推测（2026-12-19）：对每个 v2.2 帧，用宿主自带的解析器
     * （jaudiotagger 3.0.1）做它自己的转换 —— `new ID3v23Frame(ID3v22Frame)` —— 再比对帧体原始字节。
     * 表里的帧宿主转换后帧体逐字节相同；URL 帧（WAF→WOAF 等）在 v2.2 里带 1 字节 encoding，
     * 宿主转换时也保留，所以原样搬是对的。
     *
     * 不在表里的一律丢弃，各有各的原因：
     * - BUF / RVA / ETC / MLL / STC / REV / EQU / CRA / SLT / CRM：宿主解析这些帧时直接抛异常；
     * - POPM：v2.2 的播放次数是定长 4 字节、v2.3 是变长，宿主转换时会去掉前导 0，原样搬是错的；
     * - IPLS：宿主转换时会在末尾补一个终止符，布局不同。
     */
    private val V22_TO_V23: Map<String, String> = mapOf(
        "TT1" to "TIT1", "TT2" to "TIT2", "TT3" to "TIT3",
        "TP1" to "TPE1", "TP2" to "TPE2", "TP3" to "TPE3", "TP4" to "TPE4",
        "TAL" to "TALB", "TRK" to "TRCK", "TRC" to "TSRC", "TPA" to "TPOS",
        "TPB" to "TPUB", "TCO" to "TCON", "TYE" to "TYER", "TCP" to "TCMP", "TPS" to "TSST",
        "TDA" to "TDAT", "TOR" to "TORY", "TRD" to "TRDA", "TMT" to "TMED", "TIM" to "TIME",
        "TFT" to "TFLT", "TBP" to "TBPM", "TCM" to "TCOM", "TCR" to "TCOP", "TXT" to "TEXT",
        "TLA" to "TLAN", "TKE" to "TKEY", "TLE" to "TLEN", "TDY" to "TDLY", "TSI" to "TSIZ",
        "TOA" to "TOPE", "TOF" to "TOFN", "TOL" to "TOLY", "TOT" to "TOAL",
        "TSS" to "TSSE", "TEN" to "TENC", "TXX" to "TXXX", "GP1" to "GRP1",
        "MVI" to "MVIN", "MVN" to "MVNM",
        "TST" to "TSOT", "TSP" to "TSOP", "TSA" to "TSOA", "TS2" to "TSO2", "TSC" to "TSOC",
        "COM" to "COMM", "ULT" to "USLT", "CNT" to "PCNT",
        "GEO" to "GEOB", "UFI" to "UFID", "MCI" to "MCDI", "LNK" to "LINK", "CRA" to "AENC", "RVA" to "RVAD",
        "WAF" to "WOAF", "WAR" to "WOAR", "WAS" to "WOAS", "WCM" to "WCOM", "WCP" to "WCOP",
        "WPB" to "WPUB", "WRS" to "WORS", "WXX" to "WXXX",
    )

    /** 按图片头判断 MIME。 */
    fun detectMime(bytes: ByteArray): String = when {
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
        bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
        else -> "image/jpeg"
    }

    private fun logUnsupported(file: File, header: Header, what: String) {
        if (unsupportedLogged.add(file.absolutePath)) {
            Diag.info(TAG, "ID3v2.${header.majorVersion} 标签暂不支持写入${what}，原标签保持不动：${file.name}")
        }
    }

    // ---------------------------------------------------------------- 字节工具

    private fun syncsafe(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0x7F) shl 21) or ((b[i + 1].toInt() and 0x7F) shl 14) or
            ((b[i + 2].toInt() and 0x7F) shl 7) or (b[i + 3].toInt() and 0x7F)

    private fun syncsafeBytes(n: Int): ByteArray = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte(),
    )

    private fun be32(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or
            ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)

    private fun be24(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 16) or ((b[i + 1].toInt() and 0xFF) shl 8) or (b[i + 2].toInt() and 0xFF)

    private fun putBe32(target: ByteArray, at: Int, n: Int) {
        be32Bytes(n).copyInto(target, at)
    }

    private fun be32Bytes(n: Int): ByteArray = byteArrayOf(
        ((n ushr 24) and 0xFF).toByte(), ((n ushr 16) and 0xFF).toByte(),
        ((n ushr 8) and 0xFF).toByte(), (n and 0xFF).toByte(),
    )

    // ================================================================ 歌词

    /**
     * 把歌词写入 ID3v2 的 **USLT**（Unsynchronised lyrics）帧。
     *
     * ## 为什么要写进音频文件
     *
     * 宿主加载歌词走官方扩展点 `PlaybackExtensionPoint.onBeforeLoadLyrics`，
     * 但那需要插件注册 PF4J 扩展。更省事且对「本地文件」天然有效的做法是：
     * 把歌词作为**内嵌元数据**写进音频文件，宿主自己的 tag 解析会读到。
     *
     * 这也符合用户的要求「歌词内嵌元数据」。
     *
     * ## USLT 帧结构（ID3v2.3 / 2.4 相同）
     *
     * ```
     * 'USLT' + size(4) + flags(2)
     *   + encoding(1) + language(3, 如 "chi"/"eng") + descriptor(0 结尾) + lyrics
     * ```
     *
     * 用 UTF-16（encoding=1）存歌词：中文歌词用 ISO-8859-1 会乱码。
     * 帧长按目标标签的版本编码（v2.3 大端、v2.4 syncsafe）。
     *
     * 与 [writeCover] 共用每文件一把锁：两者都在重写同一个文件。
     */
    fun writeLyrics(audioFile: File, lyrics: String, language: String = "chi"): Boolean {
        if (!audioFile.isFile || lyrics.isBlank()) return false
        return try {
            MetadataFileLock.withLock(audioFile) {
                when (val plan = lyricsPlan(audioFile, lyrics, language)) {
                    is Plan.Done -> plan.result
                    is Plan.Write -> commit(audioFile, plan)
                }
            }
        } catch (e: Exception) {
            Diag.warn(TAG, "写入歌词失败：${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /** 只读打开 [audioFile] 读一遍，算出歌词帧要怎么写；返回时句柄已经关了。 */
    private fun lyricsPlan(audioFile: File, lyrics: String, language: String): Plan =
        RandomAccessFile(audioFile, "r").use { raf ->
            val header = readHeader(raf)
            when {
                header == null -> Plan.Done(false)
                !writable(header) -> {
                    logUnsupported(audioFile, header, "歌词")
                    Plan.Done(false)
                }
                else -> {
                    val parsed = upgraded(raf, header, audioFile) ?: return@use Plan.Done(false)
                    // 已有歌词就不重复写
                    if (hasFrame(parsed, "USLT")) {
                        Plan.Done(true)
                    } else {
                        val tag = buildTag(parsed, parsed.frames + parseFrame(buildUsltFrame(lyrics, language)))
                        Plan.Write(
                            tag,
                            parsed.audioStart,
                            "已写入歌词帧（v2.${header.majorVersion}，保留原帧 ${parsed.frames.size} 个）",
                        )
                    }
                }
            }
        }

    private fun buildUsltFrame(lyrics: String, language: String): ByteArray {
        // UTF-16 带 BOM（encoding=1）
        val text = lyrics.toByteArray(Charsets.UTF_16)
        val lang = language.padEnd(3).take(3).toByteArray(Charsets.ISO_8859_1)
        // encoding(1) + lang(3) + descriptor 终止符(2, UTF-16 空串) + lyrics
        val bodySize = 1 + 3 + 2 + text.size
        val frame = ByteArray(10 + bodySize)
        frame[0] = 'U'.code.toByte()
        frame[1] = 'S'.code.toByte()
        frame[2] = 'L'.code.toByte()
        frame[3] = 'T'.code.toByte()
        putBe32(frame, 4, bodySize)
        frame[8] = 0; frame[9] = 0

        var pos = 10
        frame[pos++] = 1                    // encoding: UTF-16 with BOM
        System.arraycopy(lang, 0, frame, pos, 3); pos += 3
        frame[pos++] = 0; frame[pos++] = 0  // descriptor 空串（UTF-16 的 \0\0）
        System.arraycopy(text, 0, frame, pos, text.size)
        return frame
    }
}
