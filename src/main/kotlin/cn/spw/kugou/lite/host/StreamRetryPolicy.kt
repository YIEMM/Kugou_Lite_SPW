package cn.spw.kugou.lite.host

/**
 * 切歌补流失败的重试策略（BUG-05）。
 *
 * ## 为什么需要它
 *
 * 补流失败时，失败曲目仍是宿主的「当前曲目」，而 `TrackWatcher.pollOnce`
 * 的 `currentId == previous` 早退意味着**永远不会再处理它** —— 用户听到
 * 持续静音，只能手动切歌。审计里写的是「30 秒内不重试」，实际是「永不重试」。
 *
 * 本类把重试判定抽成纯状态机，便于单测：
 *
 * - **延迟触发**：失败后等 `delayMs` 再试（立即重试大概率还是失败，
 *   且会打爆取流接口）；
 * - **次数上限**：`maxRetries` 次后放弃（放弃后由调用方打日志，
 *   等用户手动切歌；`exhausted()` 让调用方知道该清理/提示了）；
 * - **曲目作废**：当前曲目变成别的歌，旧的重试状态无意义。
 *
 * 全程不碰时钟与线程：时间由调用方（轮询循环）传入，状态只是普通字段。
 *
 * @param delayMs 失败到首次重试的间隔（之后每次失败同样顺延）
 * @param maxRetries 最多重试次数
 */
internal class StreamRetryPolicy(
    private val delayMs: Long = 5_000L,
    private val maxRetries: Int = MAX_RETRIES,
) {
    companion object {
        /** 重试次数上限（G11：确定性失败按此置满直接放弃）。 */
        const val MAX_RETRIES = 3

        /**
         * 补流失败分类（审查 ②：纯函数，可测）。
         *
         * DETERMINISTIC：真版权/会员/缺标识——重试同路必败，判死不浪费时间
         *   （G-4/G11，真机「5:20AM」案 3 次重试 3 次同路）。
         * TRANSIENT：网络/频控——重试冷却后可恢复。
         *
         * ⚠️ 「频控」必须归 TRANSIENT：酷狗连续取流会让 status=3 全量返回
         *（KugouApi.probePlayability 注释自证，4 秒 20 次即触发），表现为
         * 文案「疑似被频控」。若误判成版权，弱网/连续切歌下整张歌单被判死，
         * 行为比旧版（3 次重试冷却恢复）退化。
         */
        fun classify(err: String): RetryClass = when {
            err.contains("频控") -> RetryClass.TRANSIENT
            err.contains("版权") || err.contains("会员") || err.contains("取流标识") ->
                RetryClass.DETERMINISTIC
            else -> RetryClass.TRANSIENT
        }

        /** 这次失败的文案是不是「边车没起来」造成的（见 [onFailure] 的 waitForSidecar）。 */
        fun sidecarDown(err: String): Boolean = err.startsWith(cn.spw.kugou.lite.sidecar.KugouApi.SIDECAR_DOWN_ERROR)
    }

    /** 补流失败类别（见 [classify]）。 */
    enum class RetryClass { DETERMINISTIC, TRANSIENT }

    /** 待重试的曲目 id；null = 无待重试。 */
    @Volatile
    private var pendingId: String? = null

    /** 下次允许重试的时间戳（毫秒）。 */
    @Volatile
    private var nextAtMs: Long = 0L

    /** 已执行的重试次数（针对 [pendingId]）。 */
    @Volatile
    private var attempted: Int = 0

    /** 待重试的失败是不是在等边车（边车没起来）。见 [onFailure] 的 waitForSidecar。 */
    @Volatile
    private var waitingForSidecar = false

    /**
     * 补流失败时登记。同一曲目反复失败则只顺延时间、累计次数。
     *
     * @param waitForSidecar 这次的失败是「边车没起来」造成的。它不是这首曲目的毛病：
     *   不占用重试次数，不会被 [exhausted] 判为放弃，重试要等边车可用（[dueRetry]）。
     *   按普通失败处理的话，三次重试全落在边车 30 秒启动冷却里（每 5 秒一次，20 秒内耗尽），
     *   一次都没真正取到流就「用尽，放弃」，这首歌之后一直静音（2026-12-12，交接文档 HANDOFF-bugfix §2.5）。
     */
    fun onFailure(trackId: String, nowMs: Long, waitForSidecar: Boolean = false) {
        if (pendingId != trackId || waitForSidecar) attempted = 0
        pendingId = trackId
        waitingForSidecar = waitForSidecar
        nextAtMs = nowMs + delayMs
    }

    /** 补流成功 / 登记新队列 / 停止监听时清除。 */
    fun onResolved() {
        pendingId = null
        nextAtMs = 0L
        attempted = 0
        waitingForSidecar = false
    }

    /**
     * 当前曲目此刻是否应重试。
     *
     * 只读判定（不自增次数）；调用方决定重试后须跟一次 [markAttempted]。
     *
     * @param sidecarAvailable 边车此刻能不能用（在跑，或上次启动失败的冷却已过）。
     *   只对「等边车」的失败有意义：边车不可用之前重试也是白试，一可用就到点
     *   （起停边车自有 30 秒冷却，不会因此被打爆）。
     */
    fun dueRetry(trackId: String, nowMs: Long, sidecarAvailable: Boolean = true): Boolean {
        val id = pendingId ?: return false
        if (id != trackId) return false
        if (waitingForSidecar) return sidecarAvailable && attempted < maxRetries
        if (nowMs < nextAtMs) return false
        return attempted < maxRetries
    }

    /** 记一次已发生的重试。 */
    fun markAttempted() {
        attempted++
    }

    /** 这首曲目的待重试失败是不是在等边车。 */
    fun isWaitingForSidecar(trackId: String): Boolean =
        pendingId == trackId && waitingForSidecar

    /**
     * 重试次数是否已用尽（且冷却已过）。调用方据此打「放弃」日志并 [onResolved]。
     *
     * 等边车的失败永远不算用尽：边车总会有起来的时候，起来了就该接着补。
     */
    fun exhausted(trackId: String, nowMs: Long): Boolean {
        val id = pendingId ?: return false
        if (id != trackId) return false
        if (waitingForSidecar) return false
        if (nowMs < nextAtMs) return false
        return attempted >= maxRetries
    }

    /** 仅供测试观测：当前曲目已重试的次数。 */
    fun attemptCount(trackId: String): Int =
        if (pendingId == trackId) attempted else 0
}
