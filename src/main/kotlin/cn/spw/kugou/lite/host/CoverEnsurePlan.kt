package cn.spw.kugou.lite.host

/** 重建/补 play 之后，第一次探测宿主封面状态的时刻（相对那一刻的毫秒数）。 */
internal const val ENSURE_FIRST_CHECK_MS = 400L

/** 之后每次探测的间隔（毫秒）。 */
internal const val ENSURE_POLL_MS = 200L

/** 探测的截止时刻（毫秒）；到这时宿主仍没有封面，才重读一次。 */
internal const val ENSURE_DEADLINE_MS = 600L

/**
 * 「宿主有没有自己读到封面；没有的话什么时候兜底重读」的判定。
 *
 * ## 为什么要探测而不是直接重读
 *
 * 宿主 1.20.0 反汇编查实（2026-12-05）：`refreshCurrentCover()` 每重读一次，都会经
 * `PlaybackMonitorKt.updateImageBitmap` 向 UI 发一条新的封面内容
 * （`mutableImageBitmap.tryEmit(PlaybackCoverContent(key, owner))`），UI 因此播一次
 * 「切歌」过渡动画。所以只在宿主确实没有封面时才重读。
 *
 * ## 探针只管非托管加载
 *
 * 宿主只在非托管加载时自己读封面 —— 普通切歌（宿主自己选的队列项）：
 * `PlaybackService$onPlayerSet$1.onLoaded` → `updateImageBitmap(loadedItem)`。
 * 插件重建音源是托管加载，宿主不读；那条路不走探针，重建之后直接重读
 * （见 [CoverRefreshPolicy.followUp]）。
 *
 * ## 怎么知道宿主有没有封面
 *
 * `updateImageBitmap` 读不到图时把 `PlaybackService.imageBitmapOwner` 置为 null，
 * 读到时非空 —— 所以「有没有封面」是可以直接读出来的。
 *
 * ## 时间表：只探两次
 *
 * 宿主自读在 `onLoaded` 的协程里：先 `applyReplayGain`（只在开启音量均衡时查一次库，
 * 毫秒级），再 `updateImageBitmap`（IO + 解码），正常几百毫秒内完成。太早探测会把
 * 「还没读完」误判成「没有封面」，和宿主那次自读重复发射、多一次过渡动画。
 *
 * 所以 [ENSURE_FIRST_CHECK_MS] = 400 时探第一次，没有封面先不下结论；
 * [ENSURE_DEADLINE_MS] = 600 时探第二次，仍没有才重读 —— 连续两次没封面才重读。
 * 既给宿主自读留足余量，封面确实没出来的路径又只晚 0.6 秒。
 */
internal object CoverEnsurePlan {

    /** 一次探测的结论。 */
    enum class Decision {
        /** 宿主已经有封面，什么都不用做。 */
        SATISFIED,

        /** 还说不准，过一个周期再看。 */
        WAIT,

        /** 到截止宿主仍没有封面：重读一次。 */
        REFRESH,

        /** 已经切到别的曲目，这一轮是为旧曲目排的，什么都不做。 */
        CANCEL,
    }

    /**
     * 判定此刻该怎么做。
     *
     * 顺序的依据：
     *
     * 1. **已切歌 → 取消**，排最前。对别的曲目重读没有意义，等于把新歌的封面
     *    重读一遍、多播一次动画。
     * 2. **宿主有封面 → 满足**，排在截止之前：即使到了截止，只要宿主有封面就不该重读。
     * 3. **到截止 → 重读**。[hostHasNoCover] 为 null（读不到状态）时也走这里：
     *    读不到不等于有封面，放弃重读会让「没有封面」的歌永远没有封面。
     * 4. **其余 → 继续等**，给宿主自己那次读取留出时间。
     *
     * @param elapsedMs 距重建/补 play 的毫秒数
     * @param hostHasNoCover 宿主当前是否没有封面；null 表示读不到状态
     * @param sameTrack 宿主当前曲目是否仍是这一首
     */
    fun decide(elapsedMs: Long, hostHasNoCover: Boolean?, sameTrack: Boolean): Decision {
        if (!sameTrack) return Decision.CANCEL
        if (hostHasNoCover == false) return Decision.SATISFIED
        if (elapsedMs >= ENSURE_DEADLINE_MS) return Decision.REFRESH
        return Decision.WAIT
    }
}
