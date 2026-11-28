package cn.spw.kugou.lite.host

/**
 * G19 重绑冷却判定（纯函数，真机 2026-11-29 02:29「小星球RE」案例）。
 *
 * 旧实现只看「该曲目上次绑定时间」：30s 内切走又切回时被当成「同曲重复
 * 检测」拦截，回跳曲目不执行 putMeta/markCurrent——AMLL 歌词选择滞留上一
 * 首（日志每 500ms 一条「暂不提交：选择=旧 当前=新」），播放中但整首无
 * 歌词。语义收窄：冷却只拦「同一首的持续播放重复检测」（宿主内部状态
 * 抖振）；曲目与上次处理的**不同**（快速连切、30s 内回跳）一律完整重绑；
 * 补流重试不受限。
 */
internal object RebindPolicy {

    /** 同曲重复绑定的冷却窗口（与 TrackWatcher.REBIND_COOLDOWN_MS 同值）。 */
    const val REBIND_COOLDOWN_MS = 30_000L

    /**
     * 是否应跳过本次绑定。
     *
     * @param currentId 本次检测到的当前曲目
     * @param previouslyHandledId 上次处理的曲目（null = 启动后首次，不拦）
     * @param lastBoundAtMs currentId 上次完成绑定的时间戳（0 = 从未绑定）
     * @param nowMs 当前时间戳
     * @param retrying 是否补流重试路径（重试永远不拦）
     * @param cooldownMs 同曲冷却窗口
     */
    fun shouldSkip(
        currentId: String,
        previouslyHandledId: String?,
        lastBoundAtMs: Long,
        nowMs: Long,
        retrying: Boolean,
        cooldownMs: Long = REBIND_COOLDOWN_MS,
    ): Boolean {
        if (retrying) return false
        if (previouslyHandledId == null) return false
        // 曲目与上次处理的不同：即便 30s 内回跳也必须完整重绑（本案病灶）
        if (currentId != previouslyHandledId) return false
        return nowMs - lastBoundAtMs < cooldownMs
    }
}
