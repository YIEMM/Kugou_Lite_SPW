package cn.spw.kugou.lite.host

/**
 * 播放历史列表上传判定器（/playhistory/upload）——纯逻辑，无 Android 依赖，可单测。
 *
 * ## 为什么需要它（2026-12-06 根因更正）
 *
 * 用户报「上报成功但播放历史里看不到，只能看见 MD3Music 上报的」。此前诊断成
 * 「只发 end 没发 start」，装机后真机证伪：end 首次成功（12:05:18）的歌在
 * 12:06 / 12:40 两次刷新的历史页里都没有。真正的分工（MD3
 * `play_history_sync_service.dart` 头注释写明，酷狗官方协议本就多条并存）：
 *
 * - `/playhistory/upload`（本判定器）：**播放历史列表的写入口** →
 *   rust `/playhistory/v1/upload_songs`，与历史页读的 `/playhistory/v1/get_songs`
 *   同源（user.rs handle_history）。CSCC start/end 对这条列表**没有作用**；
 * - `/user/listen/report`（ListenReporter，CSCC start/end）：真实播放时长记账
 *   （听歌等级），不动历史列表；
 * - 30s 心跳 d_sec/diff_sec：等级差量（本插件未接）。
 *
 * 规格（对照 MD3 PlayHistorySyncService 的实证参数）：
 * - 累计真实播放 ≥ [minUploadMs]（15s，MD3 同款）才上传，快速切歌不上历史；
 * - `ot` = 本段**第一次播放采样**的时刻（秒级；服务端要求秒，传毫秒会报错）；
 *   失败重试保留原始 ot——历史记录的是「什么时候播的」，不是重试时间；
 * - `mxid` 由调用方解析（MD3 传 albumAudioId，实证能进历史）；本类不做校验；
 * - 切歌先结账上一段（≥15s 未传则补传；不足 15s 直接丢弃，与 MD3 一致）；
 * - 失败按指数退避（2s/4s/8s/15s 封顶，通道级，与 ListenReporter 同策略）；
 *   同段成功后不再重传；
 * - 结账失败进积压队列（上限 8，溢出丢最旧并经 [Result.DROPPED] 告知调用方），
 *   退避放行后每次采样补传一条（暂停采样也放行——补传不依赖正在播放）；
 * - [reset] 清空全部状态（切歌监听会话重启时调用）。
 *
 * 为什么不用定时器：与 ListenReporter 同理，复用 TrackWatcher 的进度轮询心跳，
 * 避免双时钟漂移；deltaMs≤0（暂停/原地）天然不累计。
 */
class PlayHistoryUploader(
    /** 上传阈值（毫秒）。MD3 minUploadMs = 15_000。 */
    private val minUploadMs: Long = 15_000,
    /** 上传通道（生产为 KugouApi.uploadPlayHistory；测试注入 mock）。true = 成功。 */
    private val uploadFn: (mxid: String, otSec: Long, playedMs: Long) -> Boolean,
    /** 时钟（可注入：退避判定纯逻辑化，测试推进虚拟时间不真等）。 */
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** 一次采样的结果：UPLOADED = 本采样有上传成功；DROPPED = 积压溢出丢了最旧一段。 */
    enum class Result { IDLE, UPLOADED, DROPPED }

    /** 积压队列上限：超出丢最旧（防接口长时间故障时无限膨胀）。 */
    private val pendingMax = 8

    private class Segment(val trackId: String, val mxid: String, val otSec: Long) {
        var accumulatedMs = 0L
        var uploaded = false
    }

    /** 当前播放段（null = 尚未有播放采样）。2026-12-17：@Volatile，允许 stop 线程 reset 与上报线程 onSample 并发。 */
    @Volatile
    private var current: Segment? = null

    /** 结账失败的待补传段（FIFO，丢最旧）。2026-12-17：改用并发队列——reset() 可能在 onSample() 上传途中清空。 */
    private val pending = java.util.concurrent.ConcurrentLinkedDeque<Segment>()

    /** 连续失败次数（成功即清零）。退避按通道算——与 ListenReporter 同粒度。 */
    @Volatile
    private var consecutiveFailures = 0


    /** 下一次允许尝试的最早时刻（毫秒纪元）；0 = 立即可试。 */
    @Volatile
    private var nextAttemptAtMs = 0L

    /** 是否处于「真实失败后的退避态」。未达阈值的静默**不是**失败（误导日志修复的判定依据）。 */
    fun inBackoff(): Boolean = consecutiveFailures > 0

    /** 最近一次 [onSample] 是否真的发起了上传且失败（未达阈值/退避窗口内没发都不算）。 */
    @Volatile private var lastSampleAttemptFailed = false
    /** 最近一次失败段自己的 trackId（切歌结账上一段失败时，与当前采样曲目不同）。 */
    @Volatile private var lastFailedTrackIdValue: String? = null

    /** 仅描述[onSample]这一拍：类似 ListenReporter.lastSampleFailed，避免拿通道退避态当本拍结论。 */
    fun lastSampleAttemptFailed(): Boolean = lastSampleAttemptFailed

    /** 本拍真实失败的段所属曲目；没有失败为 null。日志必须用它，不能用当前采样曲目。 */
    fun lastFailedTrackId(): String? = lastFailedTrackIdValue


    /** 保护 reset() 与 onSample() 的状态提交；上传网络调用必须在锁外，避免 stop 等网络超时。 */
    private val stateLock = Any()

    /** 会话代际：reset() 递增；在途 onSample 上传返回后发现代际变了就整拍作废。受 [stateLock] 保护。 */
    private var generation = 0L

    private enum class Attempt { UPLOADED, FAILED, SKIPPED, STALE }

    /** 会话重启：清空当前段、积压与退避态。 */
    fun reset() {
        synchronized(stateLock) {
            // 先抬代际：在途 onSample 的网络上传返回后据此丢弃旧段，不许改新会话的计数/退避。
            generation++
            current = null
            pending.clear()
            consecutiveFailures = 0
            nextAttemptAtMs = 0L
            lastSampleAttemptFailed = false
            lastFailedTrackIdValue = null
        }
    }

    /**
     * 喂一次播放采样。返回 [Result] 供调用方打日志（UPLOADED/DROPPED 各至多一条）。
     * [mxid] 必须是有效数字串（调用方已按 Song 层解析）；本类不做校验。
     *
     * 2026-12-18 修复 reset/onSample 竞态：旧实现在 uploadFn 阻塞期间被 reset() 后，
     * 上传失败会继续改下一会话的 consecutiveFailures/nextAttemptAtMs，并把旧拍的 deltaMs
     * 加到新会话的 current（真机协议：stop→start 后旧一拍污染新段）。现在每拍开头记下代际，
     * 所有网络上传在锁外进行；返回后锁内复核代际，不是同一代就立刻返回 IDLE，既不加时长也不动退避。
     */
    fun onSample(trackId: String, mxid: String, playing: Boolean, deltaMs: Long): Result {
        val gen = synchronized(stateLock) {
            // 每一拍先清：只有本拍真的发过且失败才置真（日志按这个说真话）
            lastSampleAttemptFailed = false
            lastFailedTrackIdValue = null
            generation
        }
        var uploaded = false
        var dropped = false

        val cur = synchronized(stateLock) { if (generation != gen) return Result.IDLE; current }
        if (cur == null || cur.trackId != trackId) {
            // 切歌：先结账上一段（MD3 同序——先结账再开新段），再登记新段
            if (cur != null && !cur.uploaded && cur.accumulatedMs >= minUploadMs) {
                when (attemptUpload(cur, gen)) {
                    Attempt.UPLOADED -> uploaded = true
                    Attempt.FAILED, Attempt.SKIPPED -> synchronized(stateLock) {
                        if (generation != gen) return Result.IDLE
                        if (enqueueLocked(cur)) dropped = true
                    }
                    Attempt.STALE -> return Result.IDLE
                }
            }
            // 不足 15s 的上一段直接丢弃：快速切歌扫过不刷历史（MD3 同款）
            synchronized(stateLock) {
                if (generation != gen) return Result.IDLE
                current = Segment(trackId, mxid, clock() / 1000)
            }
        }
        // 积压补传：退避放行时每次采样最多一条（成功说明网络可用，下轮继续）
        val head = synchronized(stateLock) { if (generation != gen) return Result.IDLE; pending.peekFirst() }
        if (head != null) {
            val due = synchronized(stateLock) { if (generation != gen) return Result.IDLE; clock() >= nextAttemptAtMs }
            if (due) {
                val ok = uploadFn(head.mxid, head.otSec, head.accumulatedMs)
                synchronized(stateLock) {
                    if (generation != gen) return Result.IDLE
                    if (ok) {
                        pending.remove(head)
                        consecutiveFailures = 0
                        nextAttemptAtMs = 0L
                        uploaded = true
                    } else {
                        consecutiveFailures++
                        nextAttemptAtMs = clock() + backoffMs()
                    }
                }
            }
        }

        if (playing && deltaMs > 0) {
            val seg = synchronized(stateLock) { if (generation != gen) return Result.IDLE; current } ?: return Result.IDLE
            val shouldUpload = synchronized(stateLock) {
                if (generation != gen) return Result.IDLE
                seg.accumulatedMs += deltaMs
                !seg.uploaded && seg.accumulatedMs >= minUploadMs
            }
            if (shouldUpload) {
                when (attemptUpload(seg, gen)) {
                    Attempt.UPLOADED -> uploaded = true
                    Attempt.STALE -> return Result.IDLE
                    Attempt.FAILED, Attempt.SKIPPED -> {}
                }
            }
        }
        return when {
            uploaded -> Result.UPLOADED
            dropped -> Result.DROPPED
            else -> Result.IDLE
        }
    }

    /**
     * 尝试上传一段；退避窗口内直接跳过（时长不受影响，攒够后再按窗口放行）。
     * 返回值区分「退避跳过」「真实失败」「代际过期」：只有前两者不能入积压/不能继续累计。
     */
    private fun attemptUpload(seg: Segment, gen: Long): Attempt {
        val now = clock()
        synchronized(stateLock) {
            if (generation != gen) return Attempt.STALE
            if (now < nextAttemptAtMs) return Attempt.SKIPPED
        }
        val ok = uploadFn(seg.mxid, seg.otSec, seg.accumulatedMs)
        synchronized(stateLock) {
            if (generation != gen) return Attempt.STALE
            if (ok) {
                seg.uploaded = true
                consecutiveFailures = 0
                nextAttemptAtMs = 0L
                return Attempt.UPLOADED
            }
            // 失败：指数退避推迟下次尝试（2s→4s→8s→15s 封顶），与 ListenReporter 同策略
            consecutiveFailures++
            nextAttemptAtMs = clock() + backoffMs()
            lastSampleAttemptFailed = true
            lastFailedTrackIdValue = seg.trackId
            return Attempt.FAILED
        }
    }

    /** 段入积压队列；满了丢最旧。返回是否发生了丢弃。调用方必须持有 [stateLock]。 */
    private fun enqueueLocked(seg: Segment): Boolean {
        var dropped = false
        while (pending.size >= pendingMax) {
            if (pending.pollFirst() == null) break
            dropped = true
        }
        pending.addLast(seg)
        return dropped
    }

    private fun backoffMs(): Long =
        (2000L shl (consecutiveFailures - 1).coerceAtMost(4)).coerceAtMost(15_000L)
}
