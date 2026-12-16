package cn.spw.kugou.lite.host

/**
 * 追加歌曲时，现在就重建宿主队列，还是等下次切歌（2026-12-12，交接文档三轮 X2）。
 *
 * ## 为什么要挑时机
 *
 * 宿主处理 `setPlaybackQueue` 的命令时固定做两件事：`pendingSeek = null`、重载当前曲目
 * （宿主 1.20.0 字节码，`PlaybackService.processPlaybackCommands` 的 SetPlaybackQueue 分支）。
 * 也就是说**只要整条队列重建，正在播的歌就从 0 秒重来**；重建之后宿主也不会自己续播。
 *
 * 以前详情页每拉一页都立刻重建。线上日志里落到歌曲中途的重建有 4 次，都是详情页
 * 「加载第 N 页」触发的：位置 298.5 秒、13.5 秒、4.2 秒 ×2。每次之后位置回到几百毫秒，
 * `isPlaying` 接着是 false 持续 2–9 秒，直到用户自己点别的歌或重新点播放
 * （`17:29:03`、`14:43:10`、`14:42:54`、`11:24:03`）。
 *
 * ## 规则
 *
 * - 当前曲目刚起播（不到 [MID_SONG_MS]）：重载丢不了几秒，照旧现在同步；
 * - 已经播开、宿主队列后面还有歌：不重建，登记下来等下次切歌再同步
 *   （切歌那一刻当前曲目本来就要从头加载，重建不额外损失什么）；
 * - 已经播开、但宿主队列后面没歌了（或读不到）：现在同步，否则这首播完就断档。
 *   这种情况重建之后由 [QueueResumePolicy] 把进度补回去。
 */
internal object QueueSyncPolicy {

    /** 同步时机。 */
    enum class When {
        /** 现在就重建宿主队列。 */
        NOW,

        /** 先登记，等下次切歌再重建（见 [PlaybackBridge.applyPendingQueueSync]）。 */
        AT_NEXT_SWITCH,
    }

    /** 当前曲目播过这么久之后，重建就必须躲到切歌时机。 */
    const val MID_SONG_MS = 3_000L

    /**
     * @param positionMs 当前曲目的播放位置；读不到传 null（按刚起播处理：宁可现在同步，也不让追加悬着）
     * @param hostHasNext 宿主队列在当前曲目之后还有没有下一项；读不到传 null
     */
    fun decide(positionMs: Long?, hostHasNext: Boolean?): When {
        if (positionMs == null || positionMs < MID_SONG_MS) return When.NOW
        if (hostHasNext != true) return When.NOW
        return When.AT_NEXT_SWITCH
    }
}
