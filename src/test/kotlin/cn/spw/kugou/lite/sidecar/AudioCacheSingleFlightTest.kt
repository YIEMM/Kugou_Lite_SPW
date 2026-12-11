package cn.spw.kugou.lite.sidecar

import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 音频缓存并发下载安全（真机缺陷 2026-11-28 21:52 案）。
 *
 * ## 缺陷现场
 *
 * 同一首歌被点两次（Compose 重复回调）→ 两个线程并发 [AudioCache.ensureLocal]
 * 同一首歌。part/target 路径共用，旧实现的收尾块是：
 *
 *     if (!part.renameTo(target)) { target.delete(); part.renameTo(target) }
 *
 * 线程 A 已把完好文件改名到 target 并打印「已缓存」；线程 B 随后 rename 失败
 * （Windows 下目标已存在必失败）→ **target.delete() 把 A 的完好缓存删了**
 * → B 自己的 part 也没了，rename 再失败 → 返回 null →「本地缓存失败，回退
 * HTTP 直链」；A 接着的 FLAC 元数据写入目标文件报「系统找不到指定的文件」。
 * 同目录 .lrc 是独立文件所以总能写成功——这正是日志里「lrc 成功、flac 找不到」
 * 矛盾的来源。宿主拿 HTTP 直链（酷狗 CDN 时效/防盗链）播放失败静默跳歌，
 * 用户看到的就是「整首播不出来」。
 *
 * ## 契约
 *
 * 1. [AudioCache.finalizeDownload]：目标已存在且完好时**必须复用**，绝不允许
 *    删除对端的完好缓存；只有目标本身坏掉才允许覆盖。
 * 2. [AudioCache.awaitPeerDownload]：单飞等待——同首歌的后来者等先到者落盘，
 *    复用其结果，不重复下载 24MB。
 */
class AudioCacheSingleFlightTest {

    /** 建一套全新的缓存目录并返回 audio-cache 子目录。 */
    private fun newCacheDir(): File {
        val base = Files.createTempDirectory("kugou-cache-sf").toFile()
        AudioCache.configure(base)
        return File(base, "audio-cache")
    }

    /** 造一个「看起来是完整音频」的 FLAC 文件（fLaC 魔数 + 越过无损体积下限）。 */
    private fun writePlausibleFlac(f: File, seed: Byte) {
        // 2026-12-11 起无损容器有 1MB 命中下限（MIN_LOSSLESS_BYTES），
        // 夹具必须填到下限以上，否则会被「截断无损」判据正确拒绝
        val data = ByteArray((AudioCache.MIN_LOSSLESS_BYTES + 16L * 1024L).toInt()) { i ->
            if (i < 4) "fLaC"[i].code.toByte() else seed
        }
        f.writeBytes(data)
    }

    @Test
    fun `目标已存在且完好时收尾必须复用而不删除`() {
        val cacheDir = newCacheDir()
        val target = File(cacheDir, "H-flac.flac")
        writePlausibleFlac(target, 1)
        val original = target.readBytes()
        // 模拟线程 B：自己的 part 是残留（rename 到已存在目标在 Windows 必失败）
        val part = File(cacheDir, "H-flac.flac.b.part")
        part.writeBytes(ByteArray(1024))

        val result = AudioCache.finalizeDownload(part, target)

        assertNotNull(result, "对端已有完好缓存时必须复用它，而不是返回 null")
        assertEquals(original.size.toLong(), result.length(), "复用的目标文件内容不得被破坏")
        assertTrue(target.isFile, "目标文件必须仍然存在（旧实现会把它删掉）")
    }

    @Test
    fun `目标坏掉时收尾允许用本线程的 part 覆盖`() {
        val cacheDir = newCacheDir()
        // 目标是 3 字节垃圾（N05：不可能是有效音频）
        val target = File(cacheDir, "H2-flac.flac")
        target.writeBytes(byteArrayOf(0x66, 0x4c, 0x61))
        val part = File(cacheDir, "H2-flac.flac.b.part")
        writePlausibleFlac(part, 2)

        val result = AudioCache.finalizeDownload(part, target)

        assertNotNull(result, "目标坏掉时应用本线程的 part 覆盖")
        assertTrue(AudioCache.isPlausibleAudioForTest(target), "覆盖后目标必须是完好音频")
    }

    @Test
    fun `单飞等待能复用先到者的落盘结果`() {
        val cacheDir = newCacheDir()
        val target = File(cacheDir, "H3-flac.flac")
        // 模拟对端：150ms 后落盘并退出单飞
        thread {
            Thread.sleep(150)
            writePlausibleFlac(target, 3)
            AudioCache.releaseInFlightForTest(target.name)
        }
        AudioCache.acquireInFlightForTest(target.name)
        val result = AudioCache.awaitPeerDownload(target, timeoutMs = 5_000)
        AudioCache.releaseInFlightForTest(target.name)

        assertNotNull(result, "对端落盘后等待者必须拿到同一份文件")
        assertTrue(AudioCache.isPlausibleAudioForTest(target))
    }

    @Test
    fun `对端超时未落盘时等待者返回 null 而不是无限等`() {
        val cacheDir = newCacheDir()
        val target = File(cacheDir, "H4-flac.flac")
        AudioCache.acquireInFlightForTest(target.name)
        val start = System.currentTimeMillis()
        val result = AudioCache.awaitPeerDownload(target, timeoutMs = 400)
        val elapsed = System.currentTimeMillis() - start
        AudioCache.releaseInFlightForTest(target.name)

        assertNull(result, "对端一直没落盘必须超时返回 null")
        // 超时上限必须生效
        assertTrue(elapsed < 3_000, "超时上限必须生效")
    }

    // ---------------------------------------------------------------- R-1（审查）

    /**
     * 测试缝 release 的释放语义（二轮审查改名如实描述）：
     * releaseInFlightForTest 是【无条件释放】——「仅持锁者可释放」的 R-1 语义
     * 不在这个缝里，而在生产路径的 owner 句柄上：ensureLocal 只在
     * acquire 返回 true（持锁成功）时才会在 finally 里调 release，
     * 等待超时的接手者根本拿不到 release 调用（走接手下载路径）。
     * 本用例如实锁定缝行为：无条件释放 + 释放后可重新持锁。
     */
    @Test
    fun `测试缝release无条件释放后可重新持锁`() {
        val key = "r1-owner-key.mp3"
        assertTrue(AudioCache.acquireInFlightForTest(key), "先到者持锁")
        // 后来者 acquire=false（锁被占）
        assertEquals(false, AudioCache.acquireInFlightForTest(key))
        // 缝无条件释放 → 锁归零 → 可重新持锁（如实描述，不假装「锁仍在」）
        AudioCache.releaseInFlightForTest(key)
        assertTrue(AudioCache.acquireInFlightForTest(key), "释放后锁归零，可重新持锁")
        AudioCache.releaseInFlightForTest(key)
    }
}