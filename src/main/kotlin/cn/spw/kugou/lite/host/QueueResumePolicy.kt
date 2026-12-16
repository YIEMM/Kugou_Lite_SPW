package cn.spw.kugou.lite.host

/**
 * 不得不重建宿主队列时，怎么把当前曲目恢复原样（2026-12-12，交接文档三轮 X2 / F1）。
 *
 * ## 为什么要恢复
 *
 * 宿主处理 `setPlaybackQueue` 时固定重载当前曲目：位置回到 0、播放状态被清
 * （见 [QueueSyncPolicy] 的说明）。线上日志里重建之后 `isPlaying` 都是 false，宿主不会自己续播。
 *
 * 以前 `removeFromQueue` 重建之后调的是 `prepare()` —— 而宿主的 `prepare()` 在播放器层
 * 就是 `seek(0)`（字节码：`PiscesPlayer.Ϳ(player)` → `player.ԩ(0L)`），不会起播。
 * 于是刚点的歌被按停在开头：真机日志 `14:48:06` 是 `isPlaying=false position=0ms` 一停 6 秒、
 * `17:29:26` 是 `position=8ms` 一停 3 秒以上，直到用户点别的歌。
 *
 * ## 规则
 *
 * - 位置已经播过一小段（≥ [MIN_SEEK_MS]）才值得补 seek；刚起播的不补；
 * - 原来在播就补 play，原来暂停的不补；宿主报不出播放状态时按「在播」处理（宁多播不哑）；
 * - 重建之后过一会儿复查：位置还明显落在目标前面，说明 seek 没生效，再补一次。
 *   宿主的挂起 seek 记的是曲目**实例**，重建后实例换了，它可能被丢弃，不能只发一次就不管。
 * - 复查时**不**无条件补 play，见 [shouldReplay]。
 *
 * 纯判定，不碰宿主；怎么发命令见 [QueueRebuildResume]。
 */
internal object QueueResumePolicy {

    /** 重建前那一刻的播放现场。 */
    data class Scene(
        val trackId: String,
        /** 重建前播到哪里（毫秒）。 */
        val positionMs: Long,
        /** 重建前宿主是不是在播。 */
        val wasPlaying: Boolean,
    )

    /** 位置不到这个数就不补 seek：刚起播的歌重载一遍没什么损失，seek 到几百毫秒反而可能有杂音。 */
    const val MIN_SEEK_MS = 1_500L

    /** 复查时的容差：位置采样比真实进度最多滞后一个多轮询周期。 */
    const val RESEEK_TOLERANCE_MS = 1_500L

    /**
     * 记下重建前的现场。当前曲目读不到就没有可恢复的（返回 null）。
     *
     * @param hostPlaying 宿主此刻是否在播；null = 读不到
     */
    fun scene(trackId: String?, positionMs: Long?, hostPlaying: Boolean?): Scene? {
        val id = trackId.orEmpty()
        if (id.isBlank()) return null
        return Scene(id, positionMs ?: 0L, wasPlaying = hostPlaying != false)
    }

    /** 重建之后要不要补 seek。 */
    fun shouldSeek(scene: Scene): Boolean = scene.positionMs >= MIN_SEEK_MS

    /** 要不要补 play：原来在播、而现在宿主没在播。宿主报不出播放状态（null）时也补。 */
    fun shouldPlay(scene: Scene, hostPlaying: Boolean?): Boolean = scene.wasPlaying && hostPlaying != true

    /**
     * 复查时要不要再补一次 seek：位置读得到，并且还落在目标前面 [RESEEK_TOLERANCE_MS] 之外。
     *
     * @param observedMs 此刻采样到的位置；读不到传 null（无从判断，不补）
     */
    fun needsReseek(scene: Scene, observedMs: Long?): Boolean =
        shouldSeek(scene) && observedMs != null && observedMs < scene.positionMs - RESEEK_TOLERANCE_MS

    /**
     * 复查时要不要再补一次 play。
     *
     * 「原来在播、现在没在播」本身不是理由：位置已经恢复到位却停着，分不清是重建把它停了，
     * 还是用户自己按了暂停 —— 这时补上去就是把用户的暂停顶掉。所以要有证据：
     *
     * - 位置还落在目标前面（[needsReseek]）：重建的损失还没补回来，seek 和 play 一起补；
     * - 这一场本来就没有位置可对（刚起播，[shouldSeek] 为假）：只在**第一次**复查补一次。
     *   再往后同样没法排除是用户按了暂停。
     *
     * @param firstRecheck 这是不是重建之后的第一次复查
     */
    fun shouldReplay(scene: Scene, observedMs: Long?, hostPlaying: Boolean?, firstRecheck: Boolean): Boolean {
        if (!shouldPlay(scene, hostPlaying)) return false
        if (needsReseek(scene, observedMs)) return true
        return !shouldSeek(scene) && firstRecheck
    }
}
