package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 下载完整性判定（TDD，用户报告：下载一半就停止导致文件损坏无法播放）。
 *
 * ## 为什么需要这层判定
 *
 * [AudioCache.download] 早期只判 `total > 0` —— 只要读到了字节就算成功。
 * 网络中断时 HTTP 连接断在半路，`input.read` 返回 -1（EOF），循环正常 break，
 * total 是「已收到的那部分」> 0 → 判定成功 → 写进缓存。
 *
 * 而 [AudioCache.isPlausibleAudio] 只查「≥8KB + 容器魔数」，截断的 mp3 完全满足
 * （头 12 字节是正常的 ID3/帧同步）。于是：**半截文件被当作完整缓存永久命中**，
 * 播放到断点就停，且因为 isPlausibleAudio 为 true 永不重下——用户只能手动清缓存。
 *
 * 判据：HTTP 响应带 Content-Length 时，实际收到字节数必须与它相等；
 * 服务端未给长度（chunked / -1）时无法校验，退回「至少要有内容」。
 */
class DownloadIntegrityTest {

    @Test
    fun `长度一致视为完整`() {
        assertTrue(AudioCache.downloadLooksComplete(received = 5_000_000, contentLength = 5_000_000))
    }

    @Test
    fun `收到少于声明长度视为截断`() {
        assertFalse(AudioCache.downloadLooksComplete(received = 800_000, contentLength = 5_000_000))
    }

    @Test
    fun `收到多于声明长度也判不完整`() {
        // 理论上不该发生；发生了说明链路有问题（代理注入/长度错），宁可重下
        assertFalse(AudioCache.downloadLooksComplete(received = 5_000_001, contentLength = 5_000_000))
    }

    @Test
    fun `服务端未给长度时只要求有内容`() {
        assertTrue(AudioCache.downloadLooksComplete(received = 1, contentLength = -1))
        assertTrue(AudioCache.downloadLooksComplete(received = 5_000_000, contentLength = -1))
    }

    @Test
    fun `服务端未给长度且收到零字节视为失败`() {
        assertFalse(AudioCache.downloadLooksComplete(received = 0, contentLength = -1))
    }

    @Test
    fun `声明长度为零时按未给长度处理`() {
        // 部分 CDN 对 HEAD/GET 回 0，不能因此判所有下载都失败
        assertTrue(AudioCache.downloadLooksComplete(received = 4_000_000, contentLength = 0))
        assertFalse(AudioCache.downloadLooksComplete(received = 0, contentLength = 0))
    }

    @Test
    fun `恰好为零字节无论有何声明都失败`() {
        assertFalse(AudioCache.downloadLooksComplete(received = 0, contentLength = 5_000_000))
    }
}
