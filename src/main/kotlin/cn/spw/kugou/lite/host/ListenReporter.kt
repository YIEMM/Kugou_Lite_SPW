package cn.spw.kugou.lite.host

/**
 * CSCC 真实播放事件上报判定器（`/user/listen/report`，对齐 MD3Music `ListenReportService`）。
 *
 * 三链路分工：
 * 1. [PlayHistoryUploader]（`/youth/playhistory/upload` → 兜底 `/playhistory/upload`）：云端播放历史列表写入口；
 * 2. [ListenReporter]（本类，`/user/listen/report` CSCC `start` + `end`）：真实播放事件记账；
 * 3. [ListeningGradeReporter]（`/user/grade/info` 30s 心跳差量）：听歌等级累计时长。
 *
 * 规格（完全对齐 MD3 `ListenReportService`）：
 * - 每段新播放（切歌 / 单曲循环重开）首个 playing 采样发一次 `start`（失败不阻断后续 `end`）；
 * - 播放期间仅累计真实播放毫秒（暂停不计），**不在播放中途抢先发 `end`**；
 * - 仅在切歌、单曲循环重播或 [flush] 结账时：
 *   - 核验段所属 `userId == 当前 userId`（切号/登出不串账）；
 *   - 累计时长 `>= thresholdSec * 1000L`（默认 15s；0 = 禁用）才发一次 `end(mixsongid, actualPlayedMs)`；
 *   - 不足阈值直接丢弃（快速切歌不上报）；
 * - **不做自动重试**：超时上游也可能已记账，重试会导致重复记账或触发频控；单曲循环/重播会开启新段，不再永久锁死 `trackId`。
 */
class ListenReporter(
    /** 最小有效结账阈值（秒）；默认 15s（MD3 同款）；0 = 完全禁用。 */
    private val thresholdSec: Int = 15,
    /** end 事件上报通道（生产为 KugouApi.reportListenEnd；测试注入 mock）。true = 成功。 */
    private val reportFn: (mixsongid: String, playedMs: Long) -> Boolean,
    /** 时钟（可注入）。 */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** start 事件上报通道（生产为 KugouApi.reportListenStart；测试注入 mock）。 */
    private val startFn: (mixsongid: String) -> Boolean = { _ -> true },
    /** 当前登录账号 ID 提供器（用于段起止账号一致性核验，防切号串账）。 */
    private val userIdProvider: () -> String = { "" },
) {
    private class Segment(
        val trackId: String,
        val mixsongid: String,
        val userId: String,
    ) {
        var accumulatedMs: Long = 0L
        var started: Boolean = false
    }

    /** 不可重试的永久跳过曲目（如缺失有效纯数字 mixsongid 的恢复曲目）。 */
    private val skipped = HashSet<String>()

    /** 每曲成功结账次数（供测试与诊断）。 */
    private val reportedCounts = HashMap<String, Int>()

    /** 当前活跃播放段。 */
    private var current: Segment? = null

    /** 上一次 [onSample] / [flush] 是否真的发起了 end 且返回失败。 */
    private var lastSampleAttemptFailed = false

    /** 上一次结账尝试的曲目 ID 与时长（供日志精确打印「结账的是哪一首」）。 */
    private var lastSettledTrackIdValue: String? = null
    private var lastSettledDurationMsValue: Long = 0L

    /** 供测试断言某曲是否已成功结账过或已被永久跳过。 */
    fun reportedOnce(trackId: String): Boolean =
        (reportedCounts[trackId] ?: 0) > 0 || trackId in skipped

    /** 某曲累计成功上报 `end` 的次数（用于验证单曲循环/重播不会被锁死）。 */
    fun reportedCount(trackId: String): Int = reportedCounts[trackId] ?: 0

    /** 上一次 [onSample] 或 [flush] 是否真的发了 `end` 且失败。 */
    fun lastSampleFailed(): Boolean = lastSampleAttemptFailed

    /** 上一次结账发 `end` 的曲目 ID（切歌结账时为上一首的 trackId）。 */
    fun lastSettledTrackId(): String? = lastSettledTrackIdValue

    /** 上一次结账发 `end` 时上报的真实播放毫秒。 */
    fun lastSettledDurationMs(): Long = lastSettledDurationMsValue

    /** 兼容旧调用方查询：MD3 不做退避重试，恒为 false。 */
    fun inBackoff(): Boolean = false

    /** 兼容旧调用方查询：无退避窗口，恒为 true。 */
    fun shouldAttemptNow(): Boolean = true

    /**
     * 永久跳过某曲目（如缺失有效 mixsongid）。
     * 若当前活跃段是别的曲目，先结账上一段，避免切换至无效曲目时吞掉上一首有效播放。
     * 返回是否首次跳过（供调用方只打一条 INFO 日志）。
     */
    fun skip(trackId: String): Boolean {
        lastSampleAttemptFailed = false
        lastSettledTrackIdValue = null
        lastSettledDurationMsValue = 0L
        val cur = current
        if (cur != null && cur.trackId != trackId) {
            settleCurrent()
        }
        return skipped.add(trackId)
    }

    /**
     * 喂入一次播放采样。
     *
     * @param restartSegment 为 true 表示同一首曲目重新开始播放（例如单曲循环回零），
     *   会先结账上一段再开启全新一段并重新发 `start`。
     * @return 本拍是否完成了某一段的 `end` 成功上报（切歌/重播结账上一段成功时返回 true）。
     */
    fun onSample(
        trackId: String,
        mixsongid: String,
        playing: Boolean,
        deltaMs: Long,
        restartSegment: Boolean = false,
    ): Boolean {
        lastSampleAttemptFailed = false
        lastSettledTrackIdValue = null
        lastSettledDurationMsValue = 0L
        if (thresholdSec <= 0) return false

        var settledOk = false
        val cur = current
        val switching = cur != null && (cur.trackId != trackId || restartSegment)
        if (switching) {
            settledOk = settleCurrent()
        }

        if (trackId in skipped) return settledOk

        val uid = userIdProvider()
        var seg = current
        if (seg == null) {
            if (!playing) return settledOk
            seg = Segment(trackId = trackId, mixsongid = mixsongid, userId = uid)
            current = seg
        }

        if (playing) {
            if (!seg.started) {
                seg.started = true
                runCatching { startFn(seg.mixsongid) }
            }
            seg.accumulatedMs += deltaMs.coerceAtLeast(0L)
        }
        return settledOk
    }

    /**
     * 显式结账当前活跃段（如停止播放、插件卸载、关闭监听时调用）。
     * @return 是否成功上报了一条 `end` 事件。
     */
    fun flush(): Boolean {
        lastSampleAttemptFailed = false
        lastSettledTrackIdValue = null
        lastSettledDurationMsValue = 0L
        if (thresholdSec <= 0) {
            current = null
            return false
        }
        return settleCurrent()
    }

    /** 重置当前活跃段与跳过集（默认不丢弃已完成的结账计数；调用方可先 [flush]）。 */
    fun reset() {
        current = null
        skipped.clear()
        lastSampleAttemptFailed = false
        lastSettledTrackIdValue = null
        lastSettledDurationMsValue = 0L
    }

    private fun settleCurrent(): Boolean {
        val seg = current ?: return false
        current = null
        if (thresholdSec <= 0) return false
        val minMs = thresholdSec * 1000L
        if (seg.accumulatedMs < minMs) return false
        val currentUid = userIdProvider()
        if (seg.userId != currentUid) return false

        lastSettledTrackIdValue = seg.trackId
        lastSettledDurationMsValue = seg.accumulatedMs
        val ok = runCatching { reportFn(seg.mixsongid, seg.accumulatedMs) }.getOrDefault(false)
        if (ok) {
            reportedCounts[seg.trackId] = (reportedCounts[seg.trackId] ?: 0) + 1
            return true
        }
        // MD3 规范：CSCC end 失败不重试（超时可能上游已记账），直接结束本段
        lastSampleAttemptFailed = true
        return false
    }
}
