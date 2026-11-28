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

    /** 补流失败时登记。同一曲目反复失败则只顺延时间、累计次数。 */
    fun onFailure(trackId: String, nowMs: Long) {
        if (pendingId != trackId) {
            pendingId = trackId
            attempted = 0
        }
        nextAtMs = nowMs + delayMs
    }

    /** 补流成功 / 登记新队列 / 停止监听时清除。 */
    fun onResolved() {
        pendingId = null
        nextAtMs = 0L
        attempted = 0
    }

    /**
     * 当前曲目此刻是否应重试。
     *
     * 只读判定（不自增次数）；调用方决定重试后须跟一次 [markAttempted]。
     */
    fun dueRetry(trackId: String, nowMs: Long): Boolean {
        val id = pendingId ?: return false
        if (id != trackId) return false
        if (nowMs < nextAtMs) return false
        return attempted < maxRetries
    }

    /** 记一次已发生的重试。 */
    fun markAttempted() {
        attempted++
    }

    /**
     * 重试次数是否已用尽（且冷却已过）。调用方据此打「放弃」日志并 [onResolved]。
     */
    fun exhausted(trackId: String, nowMs: Long): Boolean {
        val id = pendingId ?: return false
        if (id != trackId) return false
        if (nowMs < nextAtMs) return false
        return attempted >= maxRetries
    }

    /** 仅供测试观测：当前曲目已重试的次数。 */
    fun attemptCount(trackId: String): Int =
        if (pendingId == trackId) attempted else 0
}
