package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.host.StreamRetryPolicy.RetryClass
import cn.spw.kugou.lite.sidecar.StreamInfo
import java.io.File

/**
 * 后台补齐队列地址时处理单独一首（2026-12-12，交接文档三轮 N5）。
 *
 * 把 [PlaybackBridge] 补齐线程循环体里「取流 → 取词 → 落盘」这一段抽出来，
 * 网络、磁盘、宿主全部由调用方以 lambda 传入，所以不需要宿主类就能单测
 * （见 `QueueFillEntryTest`）。
 *
 * ## 失败了怎么办
 *
 * 以前是「取不到地址就剔除」。可线上 4 次真实剔除里有 3 次的文案是
 * 「取流疑似被频控（稍后自动重试）」—— 自己都说了稍后能重试，却把歌从队列里删了，
 * 用户看到的是歌单莫名少歌。
 *
 * 现在与切歌补流的重试判定对齐（[StreamRetryPolicy.classify]）：
 * - **确定性失败**（无版权 / 会员 / 缺取流标识）：重试同路必败，当场剔除；
 * - 其余取不到地址的（频控、边车没起来、没留下文案）：留着占位，
 *   切到它时由切歌监听按补流重试处理；
 * - 过程中抛异常（取流、落盘）：同上，不剔除。
 */
internal object QueueFillEntry {

    /** 补一首的结果。 */
    sealed class Result {
        /** 补好了：[path] 是交给宿主队列项的地址（本地文件；落盘没成功时是直链）。 */
        data class Filled(val path: String) : Result()

        /** 确定性失败：从队列里剔除。 */
        data class Dead(val reason: String) : Result()

        /** 临时失败：留着占位，切到它时再按补流重试。 */
        data class Kept(val reason: String) : Result()
    }

    /**
     * @param streamUrl 取流（返回 null 表示失败，原因看 [lastError]）
     * @param lastError 取流失败时 `KugouApi.lastError` 的文案；在 [streamUrl] 之后调用
     * @param lyric 取歌词
     * @param ensureLocal 落盘（音频 + 封面 + 逐字歌词）；返回 null 表示没落成本地文件
     */
    fun fill(
        streamUrl: () -> StreamInfo?,
        lastError: () -> String?,
        lyric: () -> String?,
        ensureLocal: (StreamInfo, String?) -> File?,
    ): Result = try {
        val stream = streamUrl()
        if (stream == null) {
            val reason = lastError()
            // 判不了（没有文案）或者临时失败：都不剔除
            if (reason.isNullOrBlank() || StreamRetryPolicy.classify(reason) == RetryClass.TRANSIENT) {
                Result.Kept(reason ?: "未知原因")
            } else {
                Result.Dead(reason)
            }
        } else {
            val lrc = runCatching(lyric).getOrNull()
            val local = ensureLocal(stream, lrc)
            Result.Filled(local?.absolutePath ?: stream.url)
        }
    } catch (t: Throwable) {
        Result.Kept(t.javaClass.simpleName)
    }
}
