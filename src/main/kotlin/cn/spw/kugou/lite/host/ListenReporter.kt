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
    /** 时钟（可注入：退避判定纯逻辑化，测试推进虚拟时间不真等）。 */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * start 事件通道（2026-12-06）：/user/listen/report 是「开始 + 结束」成对的会话，
     * 只发孤 end 服务端接受但不进播放历史（MD3 的做法是切歌先 start）。
     * 每曲首个播放采样发一次，失败不重试（MD3 同款，等下次 start 重建会话）。
     */
    private val startFn: (mixsongid: String) -> Boolean = { _ -> true },
) {
    /** 同会话已成功上报/永久跳过的曲目（一次性集合，两种终态共用）。 */
    private val reported = HashSet<String>()

    /** 每曲累计真实播放毫秒（暂停不计）。 */
    private val accumulated = HashMap<String, Long>()

    /** 本会话已发过 start 的曲目。 */
    private val started = HashSet<String>()

    /** 连续失败次数（成功或曲目一次性锁定后清零）。退避按通道算——频控是整条 CSCC 通道的事。 */
    private var consecutiveFailures = 0

    /** 下一次允许尝试的最早时刻（毫秒纪元）；0 = 立即可试。 */
    @Volatile
    private var nextAttemptAtMs = 0L

    /** 供测试断言一次性状态。 */
    fun reportedOnce(trackId: String): Boolean = trackId in reported

    /**
     * 是否处于「上报失败后的退避态」（2026-12-06 误导日志修复的判定依据）。
     * 未达阈值的静默**不是**失败——旧调用方拿 `!reportedOnce(id)` 当失败依据，
     * 导致每首歌在时长没攒够时也打一条「未确认成功（保留累计值…重试）」。
     * 只有真实尝试且失败（consecutiveFailures > 0）才算进入重试态。
     */
    fun inBackoff(): Boolean = consecutiveFailures > 0

    /**
     * 上一次 [onSample] 的结局是不是「真的发了、而且失败了」（2026-12-13）。
     *
     * [inBackoff] 是整条通道的状态：一首歌失败之后通道进入退避窗口，这期间别的歌哪怕时长还没攒够、
     * 这一拍什么都没发，[inBackoff] 也为真。调用方拿它当「这一拍上报失败」的依据打日志，
     * 退避期间刚起播的每一首都会得到一条「未确认成功（保留累计值…重试）」，说的不是这一拍的事。
     * 要知道这一拍有没有真的发过、败过，看这里。
     */
    fun lastSampleFailed(): Boolean = lastSampleAttemptFailed

    /** 见 [lastSampleFailed]。只在本对象的上报线程上读写（判定器不做并发防护，与其余字段一致）。 */
    private var lastSampleAttemptFailed = false

    /** 仅供测试：距 nowMs 是否已过退避窗口（生产路径用 System.currentTimeMillis() 自查）。 */
    fun shouldAttemptNow(): Boolean = clock() >= nextAttemptAtMs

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
        // 每一拍先清：没发（未达阈值、退避窗口内）与发成功都不算「这一拍失败」
        lastSampleAttemptFailed = false
        if (thresholdSec <= 0) return false // 0=禁用
        if (trackId in reported) return false
        if (playing && started.add(trackId)) {
            runCatching { startFn(mixsongid) }
        }
        if (playing) {
            val total = (accumulated[trackId] ?: 0L) + deltaMs.coerceAtLeast(0L)
            accumulated[trackId] = total
            if (total >= thresholdSec * 1000L) {
                // G15 打磨：失败退避——真机实测每轮询周期重试一次（700ms），
                // 16 秒 25 发；仓库注释自证酷狗频控 4 秒 20+ 次即整单假失败。
                // 退避窗口内不发起请求（时长照常累计，凑够后再按窗口放行）。
                if (clock() < nextAttemptAtMs) return false
                if (reportFn(mixsongid, total)) {
                    reported.add(trackId)
                    accumulated.remove(trackId)
                    consecutiveFailures = 0
                    nextAttemptAtMs = 0L
                    return true
                }
                // 失败：保留累计值，按指数退避推迟下次尝试（2s→4s→8s→15s 封顶）
                consecutiveFailures++
                val backoffMs = (2000L shl (consecutiveFailures - 1).coerceAtMost(4)).coerceAtMost(15_000L)
                nextAttemptAtMs = clock() + backoffMs
                lastSampleAttemptFailed = true
            }
        }
        return false
    }
}

