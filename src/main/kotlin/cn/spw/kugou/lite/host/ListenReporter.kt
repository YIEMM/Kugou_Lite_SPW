package cn.spw.kugou.lite.host

/**
 * G15 播放历史上报判定器（纯逻辑，无 Android 依赖，可单测）。
 *
 * 规格：累计真实播放时长达到阈值上报一次 end 事件；暂停采样不计时长；
 * 同会话（进程生命周期）同曲只成功上报一次；阈值 0 = 完全禁用；
 * 上报失败不锁一次性，下个采样继续重试（保证最终一致而非漏记）。
 *
 * 为什么不用定时器：进度轮询已在 TrackWatcher.sampleProgress 驱动，
 * 复用同一心跳避免双时钟漂移；playing=false 的采样天然把暂停从时长里剔掉。
 */
class ListenReporter(
    /** 触发阈值（秒）；0 = 禁用。合法域 10..300 由 Settings 侧 coerce。 */
    private val thresholdSec: Int,
    /** 上报通道（生产为 KugouApi end 事件调用；测试注入 mock）。true = 成功。 */
    private val reportFn: (mixsongid: String, playedMs: Long) -> Boolean,
) {
    /** 同会话已成功上报/永久跳过的曲目（一次性集合，两种终态共用）。 */
    private val reported = HashSet<String>()

    /** 每曲累计真实播放毫秒（暂停不计）。 */
    private val accumulated = HashMap<String, Long>()

    /** 供测试断言一次性状态。 */
    fun reportedOnce(trackId: String): Boolean = trackId in reported

    /**
     * 必须②（二轮审查）：永久跳过某曲目（如 album_audio_id 型——纯数字但不是
     * mixsongid，上报必错账）。返回是否首次（供调用方只 INFO 一条，不刷屏）。
     * 与「瞬态网络失败保留重试」严格区分：这是不可重试的终态。
     */
    fun skip(trackId: String): Boolean = reported.add(trackId)

    /**
     * 喂一次采样（播放心跳）。返回是否触发了上报。
     * 暂停（playing=false）不累计时长——「播放时长」按真实播放算（规格原文）。
     * [mixsongid] 必须来自 Song.mixSongId（调用方已解析）；触发上报时用它。
     */
    fun onSample(trackId: String, mixsongid: String, playing: Boolean, deltaMs: Long): Boolean {
        if (thresholdSec <= 0) return false // 0=禁用
        if (trackId in reported) return false
        if (playing) {
            val total = (accumulated[trackId] ?: 0L) + deltaMs.coerceAtLeast(0L)
            accumulated[trackId] = total
            if (total >= thresholdSec * 1000L) {
                if (reportFn(mixsongid, total)) {
                    reported.add(trackId)
                    accumulated.remove(trackId)
                    return true
                }
                // 失败：保留累计值，下次继续凑够即重试
            }
        }
        return false
    }
}