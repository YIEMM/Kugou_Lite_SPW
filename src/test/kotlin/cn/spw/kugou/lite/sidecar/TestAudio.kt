package cn.spw.kugou.lite.sidecar

import java.io.File

/**
 * 测试用的假音频：过得了 `AudioCache.isPlausibleAudio`（容器魔数 + 不小于 8KB），
 * 可以带 ID3 标题 / 歌手标签（旧缓存后台扫描要靠它认歌）。
 */
internal object TestAudio {

    fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    fun synchsafe(v: Int) = byteArrayOf(
        ((v ushr 21) and 0x7F).toByte(), ((v ushr 14) and 0x7F).toByte(), ((v ushr 7) and 0x7F).toByte(), (v and 0x7F).toByte(),
    )

    /** ID3v2.3 文本帧（UTF-16）。 */
    fun textFrame(id: String, text: String): ByteArray {
        val body = byteArrayOf(1) + text.toByteArray(Charsets.UTF_16)
        return id.toByteArray(Charsets.ISO_8859_1) + be32(body.size) + ByteArray(2) + body
    }

    fun id3Tag(vararg frames: ByteArray): ByteArray =
        "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(3, 0, 0) +
            synchsafe(frames.sumOf { it.size }) + frames.flatMap { it.toList() }.toByteArray()

    /** ID3v2.3 标题 / 歌手（可省略）+ 16KB 填充的 mp3。 */
    fun mp3(title: String? = null, artist: String? = null): ByteArray {
        val frames = listOfNotNull(title?.let { textFrame("TIT2", it) }, artist?.let { textFrame("TPE1", it) })
        return id3Tag(*frames.toTypedArray()) + ByteArray(16 * 1024)
    }

    /** 只有魔数的 flac（体积越过 2026-12-11 新增的无损 1MB 命中下限）。 */
    fun flac(): ByteArray = "fLaC".toByteArray(Charsets.ISO_8859_1) + ByteArray((AudioCache.MIN_LOSSLESS_BYTES + 16L * 1024L).toInt())

    /** JPEG 文件头 + 一点数据。 */
    fun jpeg(): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(64)

    fun write(dir: File, name: String, bytes: ByteArray): File = File(dir, name).apply { writeBytes(bytes) }
}
