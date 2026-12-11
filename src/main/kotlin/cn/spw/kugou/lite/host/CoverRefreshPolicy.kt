package cn.spw.kugou.lite.host

/**
 * 「切歌时要不要管封面、管到哪一步」的判定。
 *
 * ## 为什么需要
 *
 * 用户反馈：播放某首歌时**没有封面、没有歌词**，但先放别的歌再回来放它就正常。
 *
 * 真机日志（2026-11-14 21:57 Overdose）表明写入是成功的：
 *
 * ```
 * 21:57:25.287 [cache] 已缓存 …-128.mp3（3080 KB）
 * 21:57:25.331 [id3]   已写入封面帧（80220 字节）
 * 21:57:25.339 [cache] 已写入逐字歌词（7782 字符）
 * 21:57:25.343 [play]  已重建音频源并播放「Overdose」
 * ```
 *
 * 而宿主的封面链路是：
 *
 * ```
 * PlaybackService.refreshCurrentCover → TagParser.readImage(path, w, h)
 * ```
 *
 * 宿主在切歌那一刻按队列项的地址读一次文件。这里说的是首次播放：APIC 帧
 * 还没落盘宿主就读了（或读取早于写入完成），读早了就拿不到封面、停在
 * ♪ 占位，所以要显式请它重读。第二次播放时帧早已落盘，切歌那次读取直接
 * 成功 —— 这就是「第二次播放就正常」。
 *
 * ## 宿主什么时候自己读封面（宿主 1.20.0 字节码，2026-12-05）
 *
 * - `PlaybackService$onPlayerSet$1.onLoaded(item)`：
 *   `managed = sourceSwitchObserver?.onLoaded(item) == true` → `lyricsLoader.onLoaded(item, managed)`
 *   → 协程 `applyReplayGain(item); if (managed) return; updateImageBitmap(item); updateJMTC(item)`。
 *   **托管加载（managed == true）时，宿主跳过封面读取。**
 * - `MusicVideoAudioSwitcher.onLoaded(item)` 返回 `lastManagedLoad == sourceKey(item)`。
 *   插件重建音源（`setPlaybackAudioSource` → `switcher.select` → `createLoadPlan`）的三个
 *   子路径 —— 换项、同路径未 READY、同路径已 READY —— 键都匹配，全是托管加载。
 * - 所以只有**非托管加载**（普通切歌：宿主自己选的队列项）宿主才自己读封面。
 *   `updateCurrentPlayerMediaItem(item)` 只换对象不重载，也不读封面。
 * - `refreshCurrentCover()` 读的是 `player.currentMediaItem` 的 path，不依赖加载状态。
 *   宿主内它的调用方只有 `PlaybackController`（给插件用）和手动重读。
 * - 它每重读一次，都经 `PlaybackMonitorKt.updateImageBitmap` 向 UI 发一条新的封面内容
 *   （`mutableImageBitmap.tryEmit(PlaybackCoverContent(key, owner))`），UI 因此播一次
 *   「切歌」过渡动画。
 *
 * ## 两条路径
 *
 * - **地址从空占位补上**（[CoverAction.REBUILD_AND_REFRESH_COVER]）：插件必须重建音源，
 *   这是托管加载，宿主不读封面 → 重建之后**由插件直接重读**，不走探针
 *   （见 [followUp]）。重读之前先等宿主应用队列项（[CoverRefreshWaiter]），
 *   否则读到的还是空占位。
 * - **地址变了、或近期写过元数据**（[CoverAction.ENSURE_COVER]）：没有重建音源，
 *   宿主自己那次读取可能成功 → 不立刻重读（否则重复发射、多一次过渡动画），
 *   按 [CoverEnsurePlan] 探测，宿主确实没有封面才兜底重读。
 * - **其余**（[CoverAction.NONE]）：什么都不做。
 *
 * ## 只在真的写了元数据时才需要去检查
 *
 * 命中完整缓存、地址没变、近期也没有元数据写入时不需要检查，否则每次切歌都要
 * 重解码封面（浪费且会闪）。这是 [shouldRefresh] 的口径。
 */
internal object CoverRefreshPolicy {

    /**
     * 本次切歌是否写入了封面/歌词（从而需要通知宿主重读）。
     */
    fun shouldRefresh(coverWritten: Boolean, lyricsWritten: Boolean): Boolean =
        coverWritten || lyricsWritten

    /**
     * 「元数据刚写过」的窗口（毫秒）。
     *
     * 它只是「要不要去检查宿主封面」的触发条件，真正重不重读由 [CoverEnsurePlan]
     * 按宿主实际有没有封面决定 —— 因为这个时间戳是全局的，任何曲目的写入都会
     * 刷新它（预载、缓存别的歌都算），单看它判断必然误触发。
     */
    const val RECENT_METADATA_WRITE_WINDOW_MS = 10_000L

    /** 切歌时对封面要做的事。 */
    enum class CoverAction {
        /** 什么都不做：地址没变，近期也没有元数据写入。 */
        NONE,

        /** 地址已下发但没有重建音源：探测宿主封面，宿主没有才兜底重读。 */
        ENSURE_COVER,

        /**
         * 地址是从空占位补上的：先等宿主应用队列项，再重建音源，然后由插件直接重读封面。
         * 重建是托管加载，宿主在 `onLoaded` 里不读封面，所以不走探针。
         */
        REBUILD_AND_REFRESH_COVER,
    }

    /**
     * 判定这次切歌对封面要做哪一步。
     *
     * - **地址原来是空占位** → [CoverAction.REBUILD_AND_REFRESH_COVER]。宿主切歌那次
     *   读的是空地址，必然没有封面；接下来插件必须重建音源，而重建是托管加载，
     *   宿主在 `onLoaded` 里不读封面 —— 这次封面只能由插件重读。
     *   地址变没变、元数据写没写都不改变这一点。
     * - **地址变了**（原来就有，只是换了一个）→ [CoverAction.ENSURE_COVER]。没有重建
     *   音源，宿主有没有重新读到封面并不确定，交给探针判断。
     * - **地址没变、近期写过元数据** → [CoverAction.ENSURE_COVER]。APIC 帧可能是
     *   宿主读过之后才落盘的，同样交给探针判断。
     * - **其余** → [CoverAction.NONE]。宿主切歌那次读的已经是完整文件，再去碰封面
     *   只会多一次过渡动画。
     *
     * [RECENT_METADATA_WRITE_WINDOW_MS] 误触发的代价只是几次只读探测，不会多一次
     * 重读 —— 这正是把「要不要检查」和「要不要重读」分开的原因。
     *
     * @param pathWasBlank 切歌前该曲目在宿主队列里的地址是不是空占位
     * @param pathChanged 这次下发的地址与切歌前队列里的地址是否不同
     * @param msSinceMetadataWrite 距上次元数据写入的毫秒数；null 与负数都按「无记录」处理
     */
    fun coverAction(
        pathWasBlank: Boolean,
        pathChanged: Boolean,
        msSinceMetadataWrite: Long?,
    ): CoverAction {
        if (pathWasBlank) return CoverAction.REBUILD_AND_REFRESH_COVER
        if (pathChanged) return CoverAction.ENSURE_COVER
        val ms = msSinceMetadataWrite ?: return CoverAction.NONE
        return if (ms in 0..RECENT_METADATA_WRITE_WINDOW_MS) CoverAction.ENSURE_COVER else CoverAction.NONE
    }

    /** 重建/补 play 之后，对封面还要做什么。 */
    enum class FollowUp {
        /** 什么都不做。 */
        NOTHING,

        /** 立刻请宿主重读一次（重建音源之后）。 */
        REFRESH_NOW,

        /** 探测宿主封面，宿主确实没有才兜底重读。 */
        PROBE,
    }

    /**
     * 重建/补 play 之后对封面还要做什么。
     *
     * - [CoverAction.REBUILD_AND_REFRESH_COVER] → [FollowUp.REFRESH_NOW]。重建是托管
     *   加载，宿主不读封面。走探针只会白等到截止（平白晚几百毫秒）；更糟的是，
     *   空占位那次加载若没有把宿主的 `imageBitmapOwner` 置空，字段里还是上一首的
     *   封面，探针会判「已有封面」→ 永不重读 → 显示错封面。所以不走探针，直接重读。
     * - [CoverAction.ENSURE_COVER] → [FollowUp.PROBE]。宿主自己那次读取可能马上就来，
     *   立刻重读会和它重复发射、多一次过渡动画。
     * - [CoverAction.NONE] → [FollowUp.NOTHING]。
     * - 文件没有封面帧（[coverRefreshable] 为 false）→ 一律 [FollowUp.NOTHING]：
     *   重读也读不出图，只会多一次动画。
     *
     * @param coverRefreshable 文件里有没有封面帧（且是本地文件）；没有就什么都不做
     */
    fun followUp(action: CoverAction, coverRefreshable: Boolean): FollowUp {
        if (!coverRefreshable) return FollowUp.NOTHING
        return when (action) {
            CoverAction.NONE -> FollowUp.NOTHING
            CoverAction.ENSURE_COVER -> FollowUp.PROBE
            CoverAction.REBUILD_AND_REFRESH_COVER -> FollowUp.REFRESH_NOW
        }
    }

    /**
     * 重建音源之前要不要等宿主应用队列项。
     *
     * 只有「重建之后要由插件重读封面」时才等。等的不是宿主自读（托管加载它不读），
     * 而是宿主把新地址换进播放器的当前对象，好让**插件那次重读**读得到 ——
     * `refreshCurrentCover()` 读的是 `player.currentMediaItem`，抢在前面重读会读到
     * 空占位：重读落空，还要吃 5 秒冷却。
     *
     * 没有封面可重读就不等：重建本身不依赖这次等待（三个子路径都是托管加载，
     * 不等也能正常起播），白等只是让起播晚 100–200ms。
     * 没有队列项可等（[itemSent] 为 false）时也不等。
     *
     * @param itemSent 这次有没有把队列项下发给宿主
     * @param coverRefreshable 文件里有没有封面帧
     */
    fun shouldWaitForHostApply(itemSent: Boolean, action: CoverAction, coverRefreshable: Boolean): Boolean =
        itemSent && followUp(action, coverRefreshable) == FollowUp.REFRESH_NOW

    /**
     * 封面刷新的冷却。
     *
     * 写入后的短时间内多次切歌可能反复触发重读，导致封面闪烁；
     * 同一首曲目在 [cooldownMs] 内只刷新一次。
     */
    class Cooldown(private val cooldownMs: Long = 5_000L) {
        private var lastId: String? = null
        private var lastAtMs: Long = 0L

        fun shouldRefresh(trackId: String, nowMs: Long): Boolean {
            if (trackId == lastId && nowMs - lastAtMs < cooldownMs) return false
            lastId = trackId
            lastAtMs = nowMs
            return true
        }

        fun reset() {
            lastId = null
            lastAtMs = 0L
        }
    }
}
