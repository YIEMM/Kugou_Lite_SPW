package cn.spw.kugou.lite.host

/**
 * G19 重绑判定（纯函数）。
 *
 * 演进史（R15，两轮真机案例）：
 * - 旧实现：30s 冷却只看「该曲目上次绑定时间」——把「切走又切回」误拦
 *   （2026-11-29 02:29「小星球RE」，回跳曲目 AMLL 歌词全空）。
 * - G19 收窄：曲目与上次处理的**不同**（快速连切、30s 内回跳）一律完整重绑。
 * - 本次（2026-11-29 11:27「光年之外」）：30s 窗口过期后，同曲持续播放的
 *   每次轮询都放行 → 假阳性「检测到切歌」+ 完整重绑链（歌词抢跑/预载重复）
 *   + 「跳过同曲重复绑定」日志每 700ms 一条刷屏（每分钟 ~85 条）。
 *   窗口语义已无意义，废除：同曲（currentId == previouslyHandledId）恒早退，
 *   补流重试路径不受限；「切走再切回」仍由 currentId != previous 分流放行
 *   （G19 语义不变）。
 */
internal object RebindPolicy {

    /**
     * 是否应跳过本次绑定。
     *
     * @param currentId 本次检测到的当前曲目
     * @param previouslyHandledId 上次处理的曲目（null = 启动后首次，不拦）
     * @param lastBoundAtMs （保留参数，窗口废除后不再参与判定）
     * @param nowMs （保留参数，窗口废除后不再参与判定）
     * @param retrying 是否补流重试路径（重试永远不拦）
     */
    fun shouldSkip(
        currentId: String,
        previouslyHandledId: String?,
        lastBoundAtMs: Long,
        nowMs: Long,
        retrying: Boolean,
    ): Boolean {
        if (retrying) return false
        if (previouslyHandledId == null) return false
        // 同曲持续播放：恒早退。切走再切回（previous != current）不进此分支。
        return currentId == previouslyHandledId
    }
}
