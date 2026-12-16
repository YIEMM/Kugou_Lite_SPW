package cn.spw.kugou.lite.host

/** 等宿主应用地址期间，每次轮询的间隔（毫秒）。 */
internal const val HOST_APPLY_POLL_MS = 100L

/**
 * 等宿主应用地址的上限（毫秒）；到了还没等到，就不再等，由调用方照常往下走。
 *
 * 2026-12-12 由 2500ms 压到 600ms（交接文档 HANDOFF-2026-12-migration.b1.md 九-15
 * 提出的问题）。依据是线上日志里 79 次「等待宿主应用队列项 Nms」的分布：
 * 最小 100、中位 104、p90 171ms，只有 2 次超过 600ms（一次 2519ms 超时兜底、
 * 一次 2738ms 才匹配）。600ms 对绝大多数切歌仍有三倍以上的余量，而等不到的那几次
 * 少白等将近两秒 —— 那两秒里监听线程被占着，后面的取流、重建音源都得排队。
 *
 * 代价要想清楚：宿主卡顿超过 600ms 的那次切换，插件会提前重建并重读封面，
 * 重读可能落空（封面暂时是占位图）。这仍是「最多等多久」的取舍，不是对错；
 * 真机上要是发现封面偶尔缺，把这里调回去即可。此值未经真机验证。
 */
internal const val HOST_APPLY_TIMEOUT_MS = 600L

/**
 * 「宿主把新地址用上了没有」的状态机 —— 等宿主真的把新地址用上。
 *
 * 「要不要等」由 [CoverRefreshPolicy.shouldWaitForHostApply] 决定（只有「重建之后
 * 要由插件重读封面」时才等），本类只管时机；阻塞式的用法见 [CoverRefreshWaiter]。
 *
 * ## 为什么不能立刻往下走
 *
 * 宿主 1.20.0 反汇编查实（2026-12-05）：
 *
 * - `PlaybackService.updateMediaItems(items...)` 只是
 *   `playbackCommandChannel.trySend(PlaybackCommand.UpdateMediaItems(...))` ——
 *   **异步排队命令**，由 `processPlaybackCommands` 串行消费；`pause()/play()/prepare()`
 *   同样是排队命令。
 * - 处理 `UpdateMediaItems` 时才更新队列列表，并对 id 等于当前曲目的项执行
 *   `updateCurrentPlayerMediaItem(item)`（替换 `player.currentMediaItem`）。
 *   这一步**不触发封面重读**。
 * - `refreshCurrentCover()` 读的是 `player.currentMediaItem`（`displayMediaItem()`），
 *   再用它的 path 调 `TagParser.readImage`。
 *
 * 所以插件 `updateMediaItems` 之后**立刻**调 `refreshCurrentCover()`，只要那条
 * 命令还在排队，宿主读到的就是旧对象（path 还是空占位）→ 没封面、SMTC 被写成
 * 占位；命令处理完之后没人再触发重读 → 永久占位。
 * 快速连切时通道里积压大量 Skip/Pause/Prepare/Play/Update 命令，所以必现；
 * 单独切歌时通道是空的，命令毫秒级处理完，所以「通常没事」。
 *
 * 真机印证：第一版「立刻重读」的日志里有「已请求宿主重读封面」，
 * 宿主底栏和 SMTC 仍是 ♪ 占位图。插件重建音源之后要自己重读封面（重建是托管
 * 加载，宿主不读），同理也必须等那条命令处理完。
 *
 * ## 做法
 *
 * 有界地等「宿主队列里的当前曲目已是本曲、且它的 path 等于刚下发的地址」；
 * 等到了调用方再重建音源、再由插件重读封面，那次重读才读得到新地址。超时则不再等
 * （调用方照常重建并重读，读不到也只能这样）；期间已切歌则放弃。
 *
 * 时刻全部由调用方传入（[nowMs]），不读系统时钟，可以像项目里其它状态机一样
 * 用测试逐步驱动。
 *
 * ## 为什么读队列状态，而不是官方 API 的 path
 *
 * 官方 API（`WorkshopApi.playback().getCurrentMediaItem().getPath()`）在这台
 * 宿主上拿不到 path。2026-12-05 真机：gate 的行为是对的（快速划过的歌都取消、
 * 停留的歌封面都出来了），但每次都是等满超时后的兜底（日志「等待宿主应用
 * 2541ms / 2569ms / 2538ms」），因为 path 条件从未满足。
 *
 * 队列状态在真机上确定可用（`readCurrentTrackId()` 优先读它，AMLL 身份也读它），
 * 时序也正好：宿主处理 `UpdateMediaItems` 命令时，先替换 playbackQueue 列表里的
 * 那一项，紧接着才替换播放器的当前对象。读到队列里的新 path 只说明前一步
 * 完成，「多等一个周期」正好跨过后一步。
 */
internal class CoverRefreshGate(private val timeoutMs: Long = HOST_APPLY_TIMEOUT_MS) {

    /** 一次判定的结果。 */
    enum class Decision {
        /** 可以往下走了：已确认宿主用上了新地址，或等待已超时。 */
        REFRESH_NOW,

        /** 继续等，过一个轮询周期再看。 */
        KEEP_WAITING,

        /** 宿主已经切到别的曲目，放弃这次等待。 */
        CANCEL,
    }

    /**
     * 起点用可空值而不是 0：`nowMs = 0` 是合法时刻（测试从 0 开始计时），
     * 拿 0 当「尚未开始」的哨兵会把第一次调用误判成已超时。
     */
    private var startedAtMs: Long? = null

    /** 上一次调用时「id 与 path 都已匹配」是否成立。 */
    private var matchedLastTime = false

    /**
     * 判定此刻该怎么做。
     *
     * 每个分支的依据：
     *
     * 1. **已切歌 → 取消**。宿主当前曲目已经是另一首，这次等待是为旧曲目排的，
     *    等下去再重建只会打断新曲目，没有意义；新曲目自己的流程会另起一次等待。
     *    它排在超时之前：等到超时才发现人已经走了，不该再往下走。
     * 2. **id 与 path 都匹配 → 再等一个轮询周期**。读数取自队列状态，它比
     *    播放器的当前对象**早一步**更新：宿主处理 `UpdateMediaItems` 命令时，
     *    先替换 playbackQueue 列表里的那一项，紧接着才在主线程替换播放器的
     *    当前对象。只满足一次就重建并重读，插件那次重读仍可能撞上
     *    「队列已新、播放器对象还没换」的空档。所以要**连续两次**都满足才放行，
     *    中途不满足就从头再数。
     * 3. **到上限 → 放行**。等不到（比如这台宿主上 path 永远读不到）也不能
     *    一直阻塞调用方：让它照常重建并重读，读不到也只能这样。
     * 4. **其余 → 继续等**。id 读不到（null/空串）只说明这一刻读不到宿主状态，
     *    不等于切歌；在这里取消会把本该做的重建丢掉。
     *
     * 规则 2 排在规则 3 之前，所以超时后**才第一次**满足时仍会多等一个周期；
     * 但下一次调用必然结束：仍满足 → 放行，不再满足 → 已过上限 → 到上限放行。
     * 也就是说最坏只比上限多等一个周期，不会无限等下去。
     *
     * @param nowMs 当前时刻（毫秒），须单调不减；首次调用的值即为起点
     * @param hostTrackId 宿主此刻的当前曲目 id（调用方读的是队列状态）；null 或空串表示读不到
     * @param hostPath 宿主此刻当前曲目的 path（同样来自队列状态）；null 表示读不到
     * @param expectedTrackId 我们正在为之等待的曲目 id
     * @param expectedPath 刚下发给宿主的地址
     */
    fun decide(
        nowMs: Long,
        hostTrackId: String?,
        hostPath: String?,
        expectedTrackId: String,
        expectedPath: String,
    ): Decision {
        val start = startedAtMs ?: nowMs.also { startedAtMs = it }

        if (!hostTrackId.isNullOrEmpty() && hostTrackId != expectedTrackId) return Decision.CANCEL

        val matched = hostTrackId == expectedTrackId && hostPath == expectedPath
        if (matched && matchedLastTime) return Decision.REFRESH_NOW
        matchedLastTime = matched
        if (matched) return Decision.KEEP_WAITING

        if (nowMs - start >= timeoutMs) return Decision.REFRESH_NOW
        return Decision.KEEP_WAITING
    }
}
