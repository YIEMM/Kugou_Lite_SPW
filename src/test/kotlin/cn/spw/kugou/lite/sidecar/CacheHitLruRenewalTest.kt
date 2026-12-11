package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 缓存命中续命（F36-R4）测试。
 *
 * ## 修复前的缺陷
 *
 * [CacheQuota.enforce] 按 `lastModified()` 从旧到新淘汰，注释声称
 * 「越久没用越先淘汰」；但缓存命中路径从不改 mtime，`lastModified`
 * 实际上是**下载时间** —— 天天听的歌反而是「最旧」的，最先被淘汰。
 *
 * ## 契约（本轮固化）
 *
 * 命中缓存（[AudioCache.ensureLocal] / [AudioCache.localFileOrNull]）必须把
 * mtime 续命到当前时间。命中过的文件在随后的容量淘汰中应当**存活**，
 * 被淘汰的是真正久未使用的那个。
 *
 * 断言口径：命中**前**记录当前时间 `t0`，命中后断言 `lastModified() >= t0`
 * —— 续命用的是命中内部那一刻的时钟，系统时钟精度下只能保证这个方向。
 */
class CacheHitLruRenewalTest {

    private fun song(hash: String) = Song(
        fileName = "x",
        title = "x",
        singer = "",
        hash = hash,
        durationSec = 0,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
        albumAudioId = "",
    )

    private val stream = StreamInfo(
        url = "",
        backupUrls = emptyList(),
        bitRate = 0,
        fileSize = 0,
        extName = "mp3",
        durationSec = 0,
    )

    /** 造一个「看起来是完整音频」的缓存文件（ID3 头 + 16KB 填充），并把 mtime 拉到指定时刻。 */
    private fun put(dir: File, name: String, mtime: Long): File =
        File(dir, name).apply {
            val magic = byteArrayOf(
                'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
                3, 0, 0, 0, 0, 0, 0,
            )
            writeBytes(magic + ByteArray(16 * 1024))
            assertTrue(setLastModified(mtime), "setLastModified 失败：$name")
        }

    private fun newCacheDir(): File {
        val base = Files.createTempDirectory("kugou-lru").toFile()
        AudioCache.configure(base)
        return File(base, "audio-cache").apply { mkdirs() }
    }

    @Test
    fun `ensureLocal 命中后续命，LRU 淘汰时被命中的文件存活`() {
        val dir = newCacheDir()
        val now = System.currentTimeMillis()
        val day = 24L * 60 * 60 * 1000
        val old = put(dir, "OLD-128.mp3", now - 10 * day)
        val fresh = put(dir, "NEW-128.mp3", now - day)

        // 命中 old（走 ensureLocal 的缓存命中路径，不触发下载）。
        // 命中时旧命名的文件被收编改名为曲名（这首歌曲名是 x）—— 续命的是改名后的那个文件
        val t0 = System.currentTimeMillis()
        val hit = AudioCache.ensureLocal(song("OLD"), stream, lyrics = null)
        assertNotNull(hit, "同一文件应当命中缓存")
        assertEquals("x.mp3", hit.name)
        assertFalse(old.exists(), "旧命名的文件已被改名")

        // 命中即续命：mtime 更新到不早于命中前的记录值
        assertTrue(
            hit.lastModified() >= t0,
            "命中后 mtime 应续命（>= $t0），实际 ${hit.lastModified()}",
        )

        // 续命后 old 比 fresh「新」：超限淘汰应删真正久未使用的 fresh，留下 old
        val removed = CacheQuota.enforce(dir, limitBytes = 32L * 1024)
        assertTrue(removed.none { it.name == hit.name }, "刚被命中的文件不应被淘汰")
        assertTrue(removed.any { it.name == "NEW-128.mp3" }, "应淘汰久未使用的 NEW-128.mp3")
    }

    @Test
    fun `localFileOrNull 命中同样续命`() {
        val dir = newCacheDir()
        val now = System.currentTimeMillis()
        val day = 24L * 60 * 60 * 1000
        val old = put(dir, "OLD-128.mp3", now - 10 * day)
        val fresh = put(dir, "NEW-128.mp3", now - day)

        // 队列预填的命中路径（TrackWatcher.pollOnce 用）
        val t0 = System.currentTimeMillis()
        val hit = AudioCache.localFileOrNull(song("OLD"))
        assertNotNull(hit, "同一文件应当命中缓存")
        assertTrue(
            hit.lastModified() >= t0,
            "队列预填命中也应续命（>= $t0），实际 ${hit.lastModified()}",
        )

        val removed = CacheQuota.enforce(dir, limitBytes = 32L * 1024)
        assertFalse(removed.any { it.name == hit.name }, "刚被命中的文件不应被淘汰")
        assertTrue(removed.any { it.name == "NEW-128.mp3" }, "应淘汰久未使用的 NEW-128.mp3")
    }
}
