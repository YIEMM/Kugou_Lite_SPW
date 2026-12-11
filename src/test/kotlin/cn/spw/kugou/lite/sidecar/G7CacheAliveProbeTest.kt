package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * G7 三件套②回归锁定：缓存「登记在、文件没了」必须判定失效。
 *
 * TrackWatcher 快路径靠 [AudioCache.localFileOrNull] 命中缓存跳过取流；
 * 文件被删后它必须返回 null（→ 落慢路径现场重取流），绝不能把死路径
 * 喂给宿主。isPlausibleAudio 的 isFile 校验是这条链路的守门员。
 */
class G7CacheAliveProbeTest {

    private fun song(hash: String) = Song(
        fileName = "s - $hash", title = "t$hash", singer = "s", hash = hash,
        durationSec = 200, imageUrl = null, fileSize = 0L, payType = 0, albumName = null,
    )

    @Test
    fun `文件被删后命中探测必须失效`(@TempDir dir: File) {
        // 封闭态：机器真实设置文件可能已把音质档设为非默认（320/flac），
        // 不复位的话本测试的文件名口径会随环境漂移（run4 曾因此假失败）。
        Settings.resetForTest()
        AudioCache.configure(dir)
        val s = song("G7ALIVE")
        // configure 的语义是「在 baseDir 下建 audio-cache 子目录」（与生产数据目录
        // 同构），所以探测目录是 audioDirForTest() —— 文件必须写进那里，写在
        // @TempDir 根下只会空探测（首版踩坑：assertNotNull 永远失败）。
        val cacheDir = AudioCache.audioDirForTest()!!
        // 与生产探测同口径：localFileOrNull 按 Settings.requestQuality() 拼名，
        // 测试文件名也必须用它（机器配置可能把默认档设成 320/flac）。
        val f = File(cacheDir, cacheName("G7ALIVE", Settings.requestQuality(), "mp3"))
        // ID3 头 + ≥8KB：过 isPlausibleAudio 校验的最小完整文件
        f.writeBytes(byteArrayOf(0x49, 0x44, 0x33) + ByteArray(9_000))
        val hit = AudioCache.localFileOrNull(s)
        assertNotNull(hit, "文件在时应命中")
        // 命中时旧命名的文件被收编改名为曲名，所以要删的是命中返回的那个文件
        assertTrue(hit!!.delete(), "删除测试文件失败：${hit.name}")
        assertNull(AudioCache.localFileOrNull(s), "文件被删后必须失效走现场重取流，而不是把死路径喂给宿主")
    }
}
