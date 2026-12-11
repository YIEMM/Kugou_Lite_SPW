package cn.spw.kugou.lite.host

/** 缓冲条要显示什么。 */
internal sealed interface BufferShow {
    /** 不显示。 */
    data object None : BufferShow

    /** 正在下载：显示百分比。 */
    data class Downloading(val fraction: Float) : BufferShow

    /** 等宿主起播 / 播到一半停住：显示来回滑动。 */
    data object Waiting : BufferShow
}

/**
 * 「当前这首歌是不是卡住了、缓冲条该显示什么」的判定。
 *
 * ## 为什么需要
 *
 * 用户要求（2026-12-05）：当前歌曲卡住时，在宿主底部播放栏的进度线上显示缓冲条。
 * 「卡住」有两种，来源不同：
 *
 * - **插件在下载**：酷狗的歌是插件先下完再交给宿主播的。下载期间进度是准的（字节数比），
 *   显示百分比。
 * - **宿主没在出声**：分两种表现。切歌后一直没开播；或者播到一半停住 —— 后者宿主
 *   仍报告「在播放」，但播放位置不走了。
 *
 * ## 怎么判「没在出声」
 *
 * 只凭 `isPlaying == false` 不行：用户手动暂停也是 false。区别在于**这首歌开播过没有**：
 *
 * - 还没开播过 + 没在播（或位置不走）→ 卡住；
 * - 开播过之后 + 没在播 → 用户暂停，不管；
 * - 开播过之后 + 说在播但位置连续几轮不动 → 卡住。
 *
 * 「位置不走」要连续 [stallPolls] 轮才算：一轮不动可能只是采样落在同一毫秒区间，
 * 或者用户刚好拖到某个位置后的一瞬。
 *
 * ## 宽限期
 *
 * 切歌后的头 [showAfterMs] 毫秒什么都不显示：正常切歌本来就要一两百毫秒才出声，
 * 每次切歌都闪一下缓冲条比没有还糟。
 *
 * ## 查不到的状态
 *
 * `isPlaying` 为 null（老宿主 / 调用失败）时不凭它下结论，只看位置；位置也读不到就
 * 什么都不显示 —— 宁可少显示，不能把正常的歌标成卡住。
 *
 * 所有方法只在切歌监听线程与下载线程上调用，字段用 `@Volatile` / 同步保护。
 */
internal class BufferDetector(
    private val showAfterMs: Long = 800L,
    private val stallPolls: Int = 2,
) {

    private class TrackState {
        /** 这首歌开播过没有（见过一次 `isPlaying == true`）。 */
        var everPlayed = false

        /** 上一轮的播放位置；null 表示还没有基准。 */
        var lastPosition: Long? = null

        /** 位置连续不动的轮数。 */
        var stalledPolls = 0
    }

    private val state = TrackState()

    /** 当前曲目的下载进度（0..1）；null 表示没在下载。 */
    @Volatile
    private var download: Float? = null

    @Volatile
    private var downloadTrackId: String? = null

    @Volatile
    private var currentTrackId: String? = null

    /** 下载线程：报一次进度。只记**当前曲目**的，别的歌在后台下不该显示到当前这首上。 */
    fun onDownload(trackId: String, fraction: Float) {
        downloadTrackId = trackId
        download = fraction.coerceIn(0f, 1f)
    }

    /** 下载线程：下载结束（成功、失败都算）。 */
    fun onDownloadEnd(trackId: String) {
        if (downloadTrackId == trackId) {
            download = null
            downloadTrackId = null
        }
    }

    /**
     * 切歌监听线程：每轮轮询问一次。
     *
     * @param sinceSwitchMs 距检测到切歌过了多久；不足 [showAfterMs] 一律不显示
     * @param isPlaying 宿主是否在播放；null 表示查不到
     * @param positionMs 宿主当前的播放位置；null 表示读不到
     */
    fun onPoll(trackId: String, sinceSwitchMs: Long, isPlaying: Boolean?, positionMs: Long?): BufferShow {
        if (currentTrackId != trackId) {
            // 换歌：上一首的「开播过 / 位置不动」都不能带过来
            currentTrackId = trackId
            state.everPlayed = false
            state.lastPosition = null
            state.stalledPolls = 0
            if (downloadTrackId != trackId) download = null
        }

        // 位置有没有在走
        val last = state.lastPosition
        state.lastPosition = positionMs
        val moving = if (positionMs == null || last == null) true else positionMs != last
        state.stalledPolls = if (moving) 0 else state.stalledPolls + 1
        val stalled = positionMs != null && state.stalledPolls >= stallPolls
        if (isPlaying == true) state.everPlayed = true

        if (sinceSwitchMs < showAfterMs) return BufferShow.None

        download?.takeIf { downloadTrackId == trackId }?.let { return BufferShow.Downloading(it) }

        val stuck = when {
            // 没开播过：没在播（且查得到）或位置不走，都算卡住
            !state.everPlayed -> isPlaying == false || stalled
            // 开播过：只有「说在播但位置不走」才算卡住；没在播是用户暂停
            else -> isPlaying == true && stalled
        }
        return if (stuck) BufferShow.Waiting else BufferShow.None
    }

    /** 监听停止 / 当前不是酷狗的歌：清空。 */
    fun reset() {
        currentTrackId = null
        state.everPlayed = false
        state.lastPosition = null
        state.stalledPolls = 0
    }
}
