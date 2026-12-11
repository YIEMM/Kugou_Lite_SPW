package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 音频缓存的命名与命中规则（BUG-07 / BUG-08 / BUG-36）。
 *
 * ## 三个缺陷
 *
 * 1. **BUG-07**：`localFileOrNull` 只拼 `<key>.mp3`，而 `ensureLocal` 会按返回的
 *    容器写 `<key>.flac`。于是无损缓存**写了但永远查不到**，每次播放都重新下载。
 * 2. **BUG-08**：音质档位不在缓存键里。设置从「标准」切到「无损」后，
 *    仍然命中之前那份 128k 文件 —— 用户听不出任何区别，还以为无损没生效。
 * 3. **BUG-36**：`key` 直接进文件名。上游 hash 万一含 `/` 或 `..`，
 *    就能把文件写到缓存目录之外。
 *
 * ## 契约（本轮固化）
 *
 * ```text
 * 缓存身份 = <净化后的 key> + <请求音质>      （BUG-08：音质是身份的一部分）
 * 文件名   = 曲名 - 歌手.<容器扩展名>          （经 CacheIndex 对照，2026-12-05 起）
 * 查找顺序 = 索引里登记的 → 旧命名 <key>-<音质>.<ext> 逐个容器扩展名（找到就收编改名）
 * 音质键   = Settings.requestQuality()（用户**请求**的档位，不是服务端实际给的）
 * ```
 *
 * 为什么用「请求的音质」而不是「实际返回的音质」：`resolveQualityChain()` 会回退
 * （请求 flac 拿到 320 是常态）。若按实际档位登记，下次请求 flac 就查不到，
 * 又变成重复下载。按请求档位登记，一次请求 → 一个稳定键。
 */
class AudioCacheQualityTest {

    private fun song(hash: String = "H", albumAudioId: String = "") = Song(
        fileName = "x",
        title = "x",
        singer = "",
        hash = hash,
        durationSec = 0,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
        albumAudioId = albumAudioId,
    )

    /** 建一套全新的缓存目录并返回 `audio-cache` 子目录。 */
    private fun newCacheDir(): File {
        val base = Files.createTempDirectory("kugou-cache-q").toFile()
        AudioCache.configure(base)
        return File(base, "audio-cache").apply { mkdirs() }
    }

    /**
     * 真机缺陷 2026-12-11：《我撕裂我的身体 (0.8降速版)》缓存只有 30KB。
     *
     * ## 为什么会落盘
     *
     * 走 sidecar 流式响应的下载没有 HTTP Content-Length（conn.contentLengthLong=-1），
     * 旧 [downloadLooksComplete] 在这种情况下退回「至少有内容」→ 30KB 截断 FLAC 判完整；
     * 而 fLaC 魔数 + ≥8KB 又能让 isPlausibleAudio 通过 → **永久坏缓存**。
     *
     * ## 修复后契约
     *
     * 1. 下载完整性以「响应头长度优先，否则取流接口声明的 fileSize」为基准，
     *    两边都没有时退回「至少有内容」（不把 chunked 正常下载判死）。
     * 2. 无损容器（flac/wav）命中校验加体积下限 [AudioCache.MIN_LOSSLESS_BYTES]：
     *    30 秒以上的无损不可能小于 1MB；低于下限视为截断缓存，作废重下。
     */
    @Test
    fun `无长度声明时下载完整性以取流声明为准（截断 FLAC 不得判完整）`() {
        // 30KB 的 part，取流接口声明了 30MB：必须判不完整（先红：旧实现 contentLength<=0 直接 true）
        assertFalse(AudioCache.downloadLooksCompleteForTest(30_166L, -1L, 31_457_280L))
        // 两边都没有长度：保持旧行为，不能把 chunked 正常下载判死
        assertTrue(AudioCache.downloadLooksCompleteForTest(30_166L, -1L, 0L))
        assertTrue(AudioCache.downloadLooksCompleteForTest(30_166L, -1L, -1L))
        // 响应头仍在时行为不变：严格相等
        assertTrue(AudioCache.downloadLooksCompleteForTest(1_000L, 1_000L, 999_999L))
        assertFalse(AudioCache.downloadLooksCompleteForTest(999L, 1_000L, 1_000L))
        // 声明为 0 的取流值等同「没有声明」
        assertFalse(AudioCache.downloadLooksCompleteForTest(30_166L, -1L, 31_457_280L))
    }

    @Test
    fun `截断的 FLAC 缓存不得命中（无损容器体积下限）`() {
        val dir = newCacheDir()
        // 真机坏缓存的同款形态：fLaC 魔数开头、总共 30KB
        val truncated = File(dir, "截断 - 测试.flac").apply {
            outputStream().use { out ->
                out.write(byteArrayOf(0x66, 0x4C, 0x61, 0x43)) // fLaC
                out.write(ByteArray(30_000))
            }
        }
        // 旧判据（≥8KB + 魔数）会放行 → 先红
        assertFalse(AudioCache.isPlausibleAudioForTest(truncated), "30KB 截断 FLAC 不应命中缓存")
        // 正常体积的无损不受影响
        val healthy = File(dir, "健康 - 测试.flac").apply {
            outputStream().use { out ->
                out.write(byteArrayOf(0x66, 0x4C, 0x61, 0x43))
                out.write(ByteArray((AudioCache.MIN_LOSSLESS_BYTES + 1024L).toInt()))
            }
        }
        assertTrue(AudioCache.isPlausibleAudioForTest(healthy))
        // 有损容器（mp3）不受新下限影响：8KB + ID3 仍然合法（短铃声/试听片段）
        val smallMp3 = File(dir, "短 - 测试.mp3").apply {
            outputStream().use { out ->
                out.write("ID3".toByteArray())
                out.write(ByteArray(10_000))
            }
        }
        assertTrue(AudioCache.isPlausibleAudioForTest(smallMp3))
    }

    /**
     * 临时切换音质，结束后复位。
     *
     * `Settings.quality` 是 private + 公开 setter（setter 会落盘），所以只能走
     * [Settings.setQuality]；复位时用 [Settings.Quality.from] 反推原档位
     * —— `AUTO` 与 `STANDARD` 的 `requestQuality()` 都是 `128`，
     * 对缓存键而言等价，复位成 STANDARD 不影响语义。
     */
    private fun withQuality(quality: Settings.Quality, block: () -> Unit) {
        val old = Settings.Quality.from(Settings.requestQuality())
        Settings.setQuality(quality)
        try {
            block()
        } finally {
            Settings.setQuality(old)
        }
    }

    /**
     * 造一个「看起来是完整音频」的占位缓存文件。
     *
     * 必须带正确的容器魔数且体积够大：N05 修复后 AudioCache 会校验文件头，
     * 32 字节的垃圾文件不再被当作有效缓存（这正是要防的场景）。
     * 这里按扩展名写入对应魔数，保持测试语义（测的是「命中/不命中」，不是校验器）。
     */
    private fun put(dir: File, name: String): File =
        File(dir, name).apply {
            parentFile?.mkdirs()
            val magic = when {
                name.endsWith(".flac") -> "fLaC".toByteArray(Charsets.ISO_8859_1)
                name.endsWith(".mp3") -> byteArrayOf(
                    'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 0,
                )
                name.endsWith(".ogg") -> "OggS".toByteArray(Charsets.ISO_8859_1)
                name.endsWith(".m4a") -> byteArrayOf(0, 0, 0, 32) + "ftyp".toByteArray(Charsets.ISO_8859_1)
                name.endsWith(".wav") -> "RIFF".toByteArray(Charsets.ISO_8859_1)
                else -> ByteArray(0)
            }
            // 填充体积越过体积下限：有损容器 16KB（越过 MIN_AUDIO_BYTES），
            // 无损容器按 2026-12-11 新增的 MIN_LOSSLESS_BYTES 填 1MB+16KB ——
            // 否则夹具本身会被「截断无损」判据拒绝，测试语义（测命中/不命中）就变了
            val pad = if (name.endsWith(".flac") || name.endsWith(".wav")) {
                (AudioCache.MIN_LOSSLESS_BYTES + 16L * 1024L).toInt()
            } else {
                16 * 1024
            }
            writeBytes(magic + ByteArray(pad))
        }

    // ------------------------------------------------------------------

    @Test
    fun `FLAC 缓存能被命中`() {
        val dir = newCacheDir()
        put(dir, "H-128.flac")

        withQuality(Settings.Quality.STANDARD) {
            val hit = AudioCache.localFileOrNull(song("H"))
            assertNotNull(hit, "同目录下的 .flac 必须被识别，否则无损每次都重下")
            assertTrue(hit.name.endsWith(".flac"), "实际命中：${hit.name}")
        }
    }

    @Test
    fun `切换音质后不复用旧音质缓存`() {
        val dir = newCacheDir()
        put(dir, "H-128.mp3")

        withQuality(Settings.Quality.STANDARD) {
            assertNotNull(AudioCache.localFileOrNull(song("H")), "标准档应命中 128k")
        }
        withQuality(Settings.Quality.HIGH) {
            assertNull(
                AudioCache.localFileOrNull(song("H")),
                "切到 320k 后不能再复用 128k 文件，否则用户切了音质却听不出变化",
            )
        }
        withQuality(Settings.Quality.LOSSLESS) {
            assertNull(AudioCache.localFileOrNull(song("H")), "切到无损后同理")
        }
    }

    @Test
    fun `同一首歌不同音质可并存`() {
        val dir = newCacheDir()
        put(dir, "H-128.mp3")
        put(dir, "H-flac.flac")

        // 命中时旧命名被收编成「曲名 - 歌手」（这首歌的曲名是 x、没有歌手）；
        // 扩展名不同不撞文件，两档各用光杆主干
        withQuality(Settings.Quality.STANDARD) {
            val hit = AudioCache.localFileOrNull(song("H"))
            assertNotNull(hit)
            assertEquals("x.mp3", hit.name)
        }
        withQuality(Settings.Quality.LOSSLESS) {
            val hit = AudioCache.localFileOrNull(song("H"))
            assertNotNull(hit)
            assertEquals("x.flac", hit.name)
        }
        assertTrue(File(dir, "x.mp3").isFile && File(dir, "x.flac").isFile, "两档都在")
    }

    @Test
    fun `无音质后缀的旧缓存不再命中`() {
        // 更早的旧命名 `<key>.mp3` 无法判断音质，继续命中就等于让 BUG-08 复活。
        // 这条行为是**有意的**：旧文件由用户「清除缓存」回收。
        val dir = newCacheDir()
        put(dir, "H.mp3")

        withQuality(Settings.Quality.STANDARD) {
            assertNull(AudioCache.localFileOrNull(song("H")), "旧命名不得命中")
            assertTrue(File(dir, "H.mp3").isFile, "不认它，但也不动它")
        }
    }

    @Test
    fun `缓存键会净化路径字符`() {
        // 上游 hash 万一带 ../，必须被净化后再进文件名。
        val stem = cacheStemOf("../../etc/passwd", "")
        assertNotNull(stem)
        assertFalse(stem.contains('/'), "不得含路径分隔符：$stem")
        assertFalse(stem.contains('\\'), "不得含反斜杠：$stem")
        assertFalse(stem.contains(".."), "不得保留上跳段：$stem")
        assertTrue(stem.isNotBlank())
    }

    @Test
    fun `缓存文件名把音质与容器都写进名字`() {
        assertEquals("ABC-128.mp3", cacheName("ABC", "128", "mp3"))
        assertEquals("ABC-flac.flac", cacheName("ABC", "flac", "FLAC"))
        // 音质为空时按标准档兜底，避免出现 `ABC-.mp3` 这种无法复现的名字
        assertEquals("ABC-128.mp3", cacheName("ABC", "", ""))
    }
}
