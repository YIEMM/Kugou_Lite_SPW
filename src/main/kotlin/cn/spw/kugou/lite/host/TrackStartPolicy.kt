package cn.spw.kugou.lite.host

/**
 * 切歌之后「要不要主动启动播放」的判定。
 *
 * ## 为什么需要它
 *
 * 宿主的 `next()` / `previous()` 只移动**队列索引**，并不会因为队列项的
 * path 变成了有效本地文件就自动加载音频。真机证据（2026-11-14 21:09）：
 *
 * ```
 * 21:09:11.372 [watch] 检测到切歌：「ハロ/ハワユ」
 * 21:09:11.380 [watch] 命中本地缓存，跳过取流
 * 21:09:11.385 [play]  已更新队列项「ハロ/ハワユ」path=本地
 * ```
 *
 * 之后没有任何音频活动：播放栏停在 ♪ 占位、▶ 未播放、进度 0 秒。
 * 即 `updateMediaItems` 只改元数据，**不触发加载与播放**。
 *
 * 参考实现 Salt-Extend-Online 的 `SaltPlaybackStartBindings` 在播放器
 * 加载完成回调里再 `play()` 一次，印证这是宿主侧共性行为。
 *
 * ## 为什么区分「重建」与「只补 play」
 *
 * 早期在 `setPlaybackQueue` 之后又 `setPlaybackAudioSource + prepare + play`，
 * 同一首被加载两次 → 播 0.3 秒后跳回 0 秒（用户说的「抖动」）。
 *
 * 所以只在宿主**没有机会成功加载**时才重建音频源：
 *
 * | 情形 | 宿主侧状态 | 动作 |
 * | --- | --- | --- |
 * | path 原来是空占位，现在补上了 | 加载过但失败 | [Action.RebindAndPlay] |
 * | path 一直是有效本地文件 | 已加载，只是未开播 | [Action.PlayOnly] |
 * | 仍无可用地址 | 无法播放 | [Action.None] |
 */
/** 重建音频源后，等待多久再补一次 play（毫秒）。 */
/**
 * 400ms 的依据：宿主从 setAudioSource 到可播放的实测窗口在百毫秒级；
 * 太短（<200ms）宿主可能还没建好解码器，补的 play 又被吞；
 * 太长（>2s）用户能明显感到停顿。
 */
internal const val TRACK_START_DELAYED_PLAY_MS = 400L

/** PlayOnly 路径的补 play 基准（毫秒）。没有换源，宿主无需重载，可更早补。 */
internal const val TRACK_START_DELAYED_PLAY_PLAYONLY_MS = 200L

/** 最多补几次 play。1 次足够覆盖绝大多数加载抖动；再多说明宿主真出问题，不该继续打扰。 */
internal const val TRACK_START_MAX_DELAYED_PLAYS = 2

/**
 * 重建音频源之后是否需要「延迟补一次 play」。
 *
 * 用户报告：某首歌卡住不动（进度条不走），切到别的歌再切回来就正常。
 * 日志显示卡住那首走 RebindAndPlay（pause→setAudioSource→prepare→play 同步连发），
 * 正常那些走 PlayOnly（只补 play）——差别就在这里。
 *
 * setAudioSource 换源后宿主需要**异步**加载新文件，同一个同步块里立刻 play
 * 可能落在「源切换中」的空档被吞掉；而 PlaybackBridge 只反射到 7 个动作方法，
 * **没有任何 onLoaded/Listener 可挂**，所以只能用「延时补 play」把
 * 「用户手动切走再切回」这个恢复动作自动化。
 */
internal fun trackStartNeedsDelayedPlay(action: TrackStartPolicy.Action): Boolean =
    action == TrackStartPolicy.Action.RebindAndPlay || action == TrackStartPolicy.Action.PlayOnly

/**
 * 第 [attempt] 次延迟补 play 该等多久（attempt 从 1 开始）。
 *
 * 递增给宿主更多加载时间（400 → 800 → 1200…），但封顶在 4 倍基准，
 * 避免指数爆炸把「补 play」变成「迟到几十秒的乱播」。
 */
internal fun trackStartDelayedPlayDelay(
    attempt: Int,
    action: TrackStartPolicy.Action = TrackStartPolicy.Action.RebindAndPlay,
): Long {
    val n = if (attempt < 1) 1 else attempt
    // PlayOnly 没有换源，宿主不需要重新加载文件 —— 等太久反而像卡顿，起点取 200ms；
    // RebindAndPlay 要等 setAudioSource 的异步加载，起点取 400ms。
    val base = if (action == TrackStartPolicy.Action.PlayOnly) {
        TRACK_START_DELAYED_PLAY_PLAYONLY_MS
    } else {
        TRACK_START_DELAYED_PLAY_MS
    }
    val raw = base * n
    return raw.coerceAtMost(base * 4)
}

internal object TrackStartPolicy {

    /** 切歌后要让宿主做什么。 */
    enum class Action {
        /** 既无本地文件也无流地址：什么都做不了。 */
        None,

        /** 宿主已加载过该 path，只补一次 `play()`。 */
        PlayOnly,

        /** path 刚从空占位补齐：必须重建音频源再播放。 */
        RebindAndPlay,
    }

    /**
     * 决定本次切歌的启动动作。
     *
     * @param hadValidPath 切歌发生时，该曲目在宿主队列里**是否已经**有可用地址
     * @param hasPlayablePath 我们现在是否已经拿到了可用地址
     */
    fun decide(hadValidPath: Boolean, hasPlayablePath: Boolean = true): Action {
        if (!hasPlayablePath) return Action.None
        return if (hadValidPath) Action.PlayOnly else Action.RebindAndPlay
    }

    /**
     * 每个动作具体要做哪几步。
     *
     * ## 为什么单独抽出来
     *
     * 用户反馈「加载有缓存的歌曲时会加载 2 次」：缓存命中走了 PlayOnly，
     * 而它当时调了 `prepare()`。宿主切到该曲目时**已经加载过**（path
     * 一直有效），再 prepare 一次就是第二次加载 —— 表现为重复加载、
     * 进度被重置。
     *
     * 参考实现 Salt-Extend-Online 的 SaltPlaybackStartBindings 只在
     * onLoaded 回调里补 play()，从不调 prepare()。
     *
     * 所以「要不要 prepare」由本函数显式声明，调用方不再自己决定：
     *
     * | 动作 | 重建源 | prepare | play |
     * | --- | --- | --- | --- |
     * | [Action.None] | 否 | 否 | 否 |
     * | [Action.PlayOnly] | 否 | **否** | 是 |
     * | [Action.RebindAndPlay] | 是 | 是 | 是 |
     *
     * ## `startPlayback = false`：补上地址但不起播
     *
     * 接管宿主重启后恢复的队列时，当前曲目可能是空占位（重启前来不及补地址）。
     * 补上地址之后要**等用户自己点播放** —— 用户没有要求出声，插件不能替他
     * 把歌放出来。这时只做「换源 + prepare」，让宿主把文件加载好、停在 0 秒：
     *
     * | 动作 | 重建源 | prepare | play |
     * | --- | --- | --- | --- |
     * | [Action.RebindAndPlay] | 是 | 是 | **否** |
     * | [Action.PlayOnly] | 否 | 否 | 否 |
     *
     * `setPlaybackAudioSource` 的 `playWhenReady` 实参同步传 false。宿主 1.20.0
     * 反汇编查实（`MusicVideoAudioSwitcher.finishSourceSwitch`）：该参数为 false 时
     * 只会在「正在播」的情况下暂停，绝不会起播。
     */
    fun plan(action: Action, startPlayback: Boolean = true): Plan = when (action) {
        Action.None -> Plan(rebuildSource = false, prepare = false, play = false)
        Action.PlayOnly -> Plan(rebuildSource = false, prepare = false, play = startPlayback)
        Action.RebindAndPlay -> Plan(rebuildSource = true, prepare = true, play = startPlayback)
    }

    /**
     * 一次切歌要执行的具体步骤。
     *
     * @param rebuildSource 是否重设 `setPlaybackAudioSource`
     * @param prepare 是否调 `prepare()` —— 只有换源后才需要
     * @param play 是否调 `play()`
     */
    data class Plan(
        val rebuildSource: Boolean,
        val prepare: Boolean,
        val play: Boolean,
    )

    /**
     * 同一曲目的启动冷却。
     *
     * 宿主在切歌瞬间可能多次上报同一个 id（内部状态抖动、快速连点），
     * 每次启动都会打断刚开始的播放。冷却保证「一首歌只主动启动一次」。
     */
    class Cooldown(private val cooldownMs: Long = 3_000L) {
        private var lastId: String? = null
        private var lastAtMs: Long = 0L

        fun shouldStart(trackId: String, nowMs: Long): Boolean {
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

/**
 * 延迟补 play 之前，判断「这一次到底要不要补」。
 *
 * ## 为什么要这个判定
 *
 * 早期补 play 是**盲补**：切歌后无条件到点再 play() 一次，靠次数上限（2 次）兜底。
 * 盲补的副作用是：宿主本来就在正常播放时，多出来的 play() 会打断刚开始的播放，
 * 用户感知为「卡一下」。
 *
 * 宿主 1.20.0 起有 `Playback.isPlaying()`（`@SinceApi("1.20.0", "0.1.0-dev24")`），
 * 可以直接问「现在在不在播」，只在真的没播时才补。
 *
 * ## 三条规则
 *
 * 1. **已切歌 → 不补**。用户主动切走了，对旧曲目补 play 会把新歌打断，比不补更糟。
 * 2. **在播放 → 不补**。宿主已经播上了，多补一次只会打断。
 * 3. **未播放 或 状态未知 → 补**。未播放正是卡住的情形；状态未知（老宿主没有
 *    isPlaying、或调用抛异常）时不能因为「不知道」就放弃，否则等于把「卡住」问题退回去。
 *
 * @param isPlaying 宿主当前是否在播放；null 表示查不到（老宿主/调用失败）
 * @param sameTrack 目标曲目是否仍是当前曲目
 */
internal fun shouldDelayedPlay(isPlaying: Boolean?, sameTrack: Boolean = true): Boolean {
    if (!sameTrack) return false
    return isPlaying != true
}
/**
 * 切歌那一刻，这一项在宿主队列里的地址。
 *
 * ## 为什么要快照
 *
 * [PlaybackBridge.rebindCurrent] 原先在**执行时**才读 `lastQueuedPath[trackId]`，把它当成
 * 「切歌时这一项的地址」。可是从检测到切歌到执行重绑之间有几十毫秒到几秒
 * （命中缓存要补元数据；没命中要下载，还可能等后台补齐线程的并发下载），这段时间里
 * 补齐线程完全可能刚好下完这首、把有效地址登记进去。于是判定看到的是「地址一直有效」
 * → 只补 play；而宿主切歌那次加载的其实是空占位，从来没加载成功 → 补 play 无效，静音。
 *
 * 真机案例（2026-12-05 13:53「夏空」）：全日志 226 次「只补 play」里静音 1 次，就是它。
 * 每文件锁加上之后补齐线程与等待方不再互相删文件，这个窗口只会更容易撞上。
 *
 * 所以地址要在检测到切歌的那一刻，从宿主队列状态里读出来（[TrackWatcher]），
 * 之后判定只认这份快照。
 */
internal data class SwitchPathSnapshot(
    val trackId: String,
    /** 宿主队列里这一项当时的地址；空串表示空占位。 */
    val pathAtSwitch: String,
)

/**
 * 重绑之前，这一项「切歌时」的地址。
 *
 * 快照存在且就是当前曲目 → 用快照。其余情况（没有快照：读不到宿主队列状态；或快照是
 * 别的曲目的：快照与重绑之间又切过歌）→ 退回 `lastQueuedPath`，也就是旧做法。
 * 返回值非空即「切歌时地址有效」，[PlaybackBridge.rebindCurrent] 的启动判定与封面判定都只用它。
 *
 * @param registeredPath `lastQueuedPath[trackId]`，可能为 null
 */
internal fun pathBeforeRebind(
    snapshot: SwitchPathSnapshot?,
    trackId: String,
    registeredPath: String?,
): String =
    if (snapshot != null && snapshot.trackId == trackId) snapshot.pathAtSwitch else registeredPath.orEmpty()

/**
 * 「切歌时这一项的地址」现在还算不算有效。
 *
 * ## 为什么不能只看非空
 *
 * 旧缓存改名（改成「曲名 - 歌手」）、LRU 淘汰之后，宿主队列里记的还是旧路径 ——
 * 尤其是宿主重启后恢复的队列：它记的是上一次运行时的文件名。字符串非空，
 * 文件却已经不在了。这时按「地址有效」只补 play，宿主去加载一个不存在的文件，
 * 整首静音；按空占位处理（重建音源）才能播出来。
 *
 * 接管恢复的队列之前，这条路径几乎走不到（队列一登记就被重建了）；现在要走。
 *
 * - 空串：空占位，无效；
 * - http(s) 直链：本地校验不了，沿用 [QueueIndexPolicy.isUsablePath] 的口径按有效处理
 *   （过期由宿主加载失败后的正路兜底）；
 * - 本地路径：文件在才有效。
 *
 * @param fileExists 本地文件存在性探针（生产传 `File::isFile`，测试注入桩）
 */
internal fun switchPathIsUsable(path: String, fileExists: (String) -> Boolean): Boolean {
    val p = path.trim()
    if (p.isEmpty()) return false
    if (p.startsWith("http://", ignoreCase = true) || p.startsWith("https://", ignoreCase = true)) return true
    return fileExists(p)
}

/**
 * 重建音源之前：宿主是不是已经停在别的曲目上了。
 *
 * ## 为什么要查
 *
 * 切歌监听处理一次切歌要经过「预取歌词 → 命中缓存 / 取流 + 下载 → 更新队列项 → 重建音源」，
 * 慢的时候好几秒，而这期间轮询线程被占着 —— 用户此刻点了别的歌（或者又切了一首），
 * 监听察觉不到；等手上的活做完，重建出来的是**旧曲目**的音源，把用户刚点的那首顶掉。
 *
 * 文件里有封面可重读时，等待宿主应用队列项的那段（[CoverRefreshWaiter]）自带这道检查
 * （[CoverRefreshGate.decide] 的第 1 条）；没有封面、或者纯直链（没有本地文件）时不走那条等待，
 * 以前就没人管。真机日志里有过一次这样的迟到重绑（17:12:49 检测到切歌 → 17:12:53 用户点了
 * 另一首 → 17:12:54 旧曲目的重绑才落地），那次只是补 play；换成重建音源就是放错歌。
 *
 * ## 口径
 *
 * 与 [CoverRefreshGate.decide] 第 1 条完全一致：**读不到当前曲目不算切走** ——
 * 读不到只说明这一刻宿主状态拿不到，当成切走会把本该做的重建丢掉（切过去没声音）。
 *
 * @param hostTrackId 宿主此刻的当前曲目 id；null 或空串表示读不到
 * @param expectedTrackId 我们正在为之重建的曲目 id
 */
internal fun switchedAway(hostTrackId: String?, expectedTrackId: String): Boolean =
    !hostTrackId.isNullOrEmpty() && hostTrackId != expectedTrackId

/** 延迟补 play 到点后要做的事。 */
internal enum class DelayedPlayDecision {
    /** 照常补一次 play。 */
    PLAY,

    /** 前面的补 play 都没起效：改为重建音频源。 */
    REBUILD,

    /** 什么都不做（已切歌，或宿主已在播放）。 */
    SKIP,
}

/**
 * 延迟补 play 到点后：补 play、重建音源、还是什么都不做。
 *
 * 前两条规则见 [shouldDelayedPlay]（已切歌不补；在播放不补）。
 *
 * 第三条是兜底升级：走的是只补 play（[TrackStartPolicy.Action.PlayOnly]），而且已经是最后一次
 * 补 play，宿主**明确**没在播 —— 说明前面几次 play 都被吞了，宿主手里根本没有加载好的音频。
 * 再补一次还是没用，改为重建音频源。
 *
 * 只在最后一次升级：前面的次数仍按原样补 play，绝大多数卡顿一次 play 就够，重建会打断
 * 已经正常开始的播放。只在 [isPlaying] 明确为 false 时升级：状态未知（null）时按老规矩
 * 「未知则补」，不能因为不知道就重建 —— 万一宿主其实在播，重建就是用户说的「抖动」。
 * 已经重建过的（[TrackStartPolicy.Action.RebindAndPlay]）不重复重建。
 *
 * @param isPlaying 宿主当前是否在播放；null 表示查不到
 * @param sameTrack 目标曲目是否仍是当前曲目
 * @param isLastAttempt 这是不是最后一次延迟补 play
 */
internal fun decideDelayedPlay(
    isPlaying: Boolean?,
    sameTrack: Boolean,
    isLastAttempt: Boolean,
    action: TrackStartPolicy.Action,
): DelayedPlayDecision = when {
    !sameTrack -> DelayedPlayDecision.SKIP
    isPlaying == true -> DelayedPlayDecision.SKIP
    isLastAttempt && action == TrackStartPolicy.Action.PlayOnly && isPlaying == false ->
        DelayedPlayDecision.REBUILD
    else -> DelayedPlayDecision.PLAY
}
