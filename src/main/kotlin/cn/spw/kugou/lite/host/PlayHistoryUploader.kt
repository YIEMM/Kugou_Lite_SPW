package cn.spw.kugou.lite.host

import java.io.File

/**
 * 播放历史列表上传判定器（`/youth/playhistory/upload` → 兜底 `/playhistory/upload`），
 * 对齐 MD3Music `PlayHistorySyncService`。
 *
 * 规格：
 * - 播放期间仅累计真实播放时长（暂停不计），记录本段首次 playing 的 `otSec`（秒级）与 `userId`；
 * - **切歌、单曲循环重开（`restartSegment=true`）或 [flush] 时结账上一段**：
 *   - 累计真实播放 `< minUploadMs`（15s）直接丢弃（快速切歌不刷历史）；
 *   - 账号不一致（`seg.userId != currentUid`）直接丢弃（防切号串账）；
 *   - 达标则写入当前用户的待补传队列（按 `mxid + otSec` 去重、上限 200 条溢出丢最旧），
 *     可选按 `userid` 持久化到磁盘，随后串行尝试上传；
 * - **串行补传与退避**：
 *   - `flushPending()` 按 FIFO 逐条上传，遇首条失败即停止并按指数退避（2s/4s/8s/15s 封顶）推迟下次重试；
 *   - 失败保留原始 `otSec` 与累计时长，不丢失记录；
 * - [reset] 仅重置活跃段与退避态（代际递增防在途竞态），**绝不清空已持久化的待补传队列**。
 */
class PlayHistoryUploader(
    /** 上传阈值（毫秒）。MD3 minUploadMs = 15_000。 */
    private val minUploadMs: Long = 15_000L,
    /** 上传通道（生产为 KugouApi.uploadPlayHistory；测试注入 mock）。true = 成功。 */
    private val uploadFn: (mxid: String, otSec: Long, playedMs: Long) -> Boolean,
    /** 时钟（可注入：退避与 ot 判定纯逻辑化）。 */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** 当前登录账号 ID 提供器（用于防切号串账与按账号分文件持久化）。 */
    private val userIdProvider: () -> String = { "" },
    /** 持久化目录（生产为 Diag.dataDir；单测传 null 走纯内存或传临时目录测落盘）。 */
    private val persistenceDir: File? = null,
    /** 待补传队列上限（MD3 `_maxPending = 200`）。 */
    private val pendingMax: Int = 200,
) {
    /** 一次采样/结账的结果：UPLOADED = 本拍有上传成功；DROPPED = 积压溢出丢了最旧一条。 */
    enum class Result { IDLE, UPLOADED, DROPPED }

    private class Segment(
        val trackId: String,
        val mxid: String,
        val otSec: Long,
        val userId: String,
    ) {
        var accumulatedMs: Long = 0L
    }

    private data class PendingItem(
        val trackId: String,
        val mxid: String,
        val otSec: Long,
        val playedMs: Long,
        val userId: String,
    )

    private val stateLock = Any()

    /** 会话代际：reset() 递增；在途网络上传返回后若代际变化则作废状态回写。 */
    private var generation = 0L

    /** 当前活跃播放段。 */
    @Volatile
    private var current: Segment? = null

    /** 当前已加载到内存的待补传队列对应的 userId（null = 尚未加载）。 */
    private var loadedUserId: String? = null

    /** 当前用户的待补传队列（FIFO，按 mxid+otSec 去重，上限 pendingMax）。 */
    private val pending = ArrayDeque<PendingItem>()

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var nextAttemptAtMs = 0L

    @Volatile
    private var lastSampleAttemptFailed = false

    @Volatile
    private var lastFailedTrackIdValue: String? = null

    @Volatile
    private var lastUploadedTrackIdValue: String? = null

    fun inBackoff(): Boolean = consecutiveFailures > 0

    fun lastSampleAttemptFailed(): Boolean = lastSampleAttemptFailed

    fun lastFailedTrackId(): String? = lastFailedTrackIdValue

    fun lastUploadedTrackId(): String? = lastUploadedTrackIdValue

    fun pendingCount(): Int = synchronized(stateLock) {
        ensureLoadedLocked(userIdProvider())
        pending.size
    }

    /**
     * 会话重置：递增代际并清空内存活跃段与退避态。
     * 注意：与旧实现不同，**保留持久化待补传队列**（待下次联网/启动继续补传）。
     * 若 `clearPendingForTest = true` 才清空内存待补传队列。
     */
    fun reset(clearPendingForTest: Boolean = false) {
        synchronized(stateLock) {
            generation++
            current = null
            if (clearPendingForTest) {
                pending.clear()
                loadedUserId?.let { savePendingLocked(it) }
            }
            consecutiveFailures = 0
            nextAttemptAtMs = 0L
            lastSampleAttemptFailed = false
            lastFailedTrackIdValue = null
            lastUploadedTrackIdValue = null
        }
    }

    /**
     * 喂入一次播放采样。
     *
     * @param restartSegment 为 true 表示同曲重播（单曲循环），先结账上一段再开新段。
     */
    fun onSample(
        trackId: String,
        mxid: String,
        playing: Boolean,
        deltaMs: Long,
        restartSegment: Boolean = false,
    ): Result {
        val uid = userIdProvider()
        var dropped = false
        val gen = synchronized(stateLock) {
            lastSampleAttemptFailed = false
            lastFailedTrackIdValue = null
            lastUploadedTrackIdValue = null
            ensureLoadedLocked(uid)
            val cur = current
            if (cur != null && (cur.trackId != trackId || restartSegment)) {
                // 切歌/重播：结账上一段，满足阈值且账号一致则入队等待串行上传
                if (cur.accumulatedMs >= minUploadMs && cur.userId == uid) {
                    if (enqueueLocked(PendingItem(cur.trackId, cur.mxid, cur.otSec, cur.accumulatedMs, cur.userId), uid)) {
                        dropped = true
                    }
                }
                current = null
            }
            if (current == null && playing) {
                current = Segment(trackId, mxid, clock() / 1000L, uid)
            }
            if (playing && deltaMs > 0L) {
                current?.let { seg ->
                    if (seg.trackId == trackId) {
                        seg.accumulatedMs += deltaMs
                    }
                }
            }
            generation
        }

        val uploaded = drainPending(gen, uid)
        return when {
            uploaded -> Result.UPLOADED
            dropped -> Result.DROPPED
            else -> Result.IDLE
        }
    }

    /**
     * 显式结账当前活跃段并尝试补传队列（如停止播放、插件卸载前调用）。
     */
    fun flush(): Result {
        val uid = userIdProvider()
        var dropped = false
        val gen = synchronized(stateLock) {
            lastSampleAttemptFailed = false
            lastFailedTrackIdValue = null
            lastUploadedTrackIdValue = null
            ensureLoadedLocked(uid)
            val cur = current
            if (cur != null) {
                if (cur.accumulatedMs >= minUploadMs && cur.userId == uid) {
                    if (enqueueLocked(PendingItem(cur.trackId, cur.mxid, cur.otSec, cur.accumulatedMs, cur.userId), uid)) {
                        dropped = true
                    }
                }
                current = null
            }
            generation
        }
        val uploaded = drainPending(gen, uid)
        return when {
            uploaded -> Result.UPLOADED
            dropped -> Result.DROPPED
            else -> Result.IDLE
        }
    }

    /** 串行刷出当前用户的待补传队列，遇首条失败即停并进入指数退避。 */
    private fun drainPending(gen: Long, uid: String): Boolean {
        var uploadedAny = false
        while (true) {
            val head = synchronized(stateLock) {
                if (generation != gen) return uploadedAny
                ensureLoadedLocked(uid)
                if (pending.isEmpty()) return uploadedAny
                if (clock() < nextAttemptAtMs) return uploadedAny
                pending.first()
            }
            val ok = runCatching { uploadFn(head.mxid, head.otSec, head.playedMs) }.getOrDefault(false)
            synchronized(stateLock) {
                if (generation != gen) return uploadedAny
                if (ok) {
                    // 仅当队头仍是同一条时移除并持久化
                    if (pending.firstOrNull() == head) {
                        pending.removeFirst()
                    } else {
                        pending.remove(head)
                    }
                    savePendingLocked(uid)
                    consecutiveFailures = 0
                    nextAttemptAtMs = 0L
                    lastUploadedTrackIdValue = head.trackId
                    uploadedAny = true
                } else {
                    consecutiveFailures++
                    nextAttemptAtMs = clock() + backoffMs()
                    lastSampleAttemptFailed = true
                    lastFailedTrackIdValue = head.trackId
                    return uploadedAny
                }
            }
        }
    }

    /** 按 `mxid + otSec` 去重入队，超出 `pendingMax` 丢弃最旧一条，并立即持久化。 */
    private fun enqueueLocked(item: PendingItem, uid: String): Boolean {
        // 已有相同 mxid + otSec 时更新为最新播放时长（去重）
        val existingIdx = pending.indexOfFirst { it.mxid == item.mxid && it.otSec == item.otSec }
        if (existingIdx >= 0) {
            pending[existingIdx] = item
            savePendingLocked(uid)
            return false
        }
        var dropped = false
        while (pending.size >= pendingMax) {
            if (pending.removeFirstOrNull() == null) break
            dropped = true
        }
        pending.addLast(item)
        savePendingLocked(uid)
        return dropped
    }

    private fun ensureLoadedLocked(uid: String) {
        if (loadedUserId == uid) return
        loadedUserId = uid
        pending.clear()
        val file = pendingFileFor(uid) ?: return
        if (!file.isFile) return
        runCatching {
            file.readLines(Charsets.UTF_8).forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty()) return@forEach
                val parts = line.split('\t')
                if (parts.size < 3) return@forEach
                val mxid = parts[0]
                val otSec = parts[1].toLongOrNull() ?: return@forEach
                val playedMs = parts[2].toLongOrNull() ?: minUploadMs
                val trackId = parts.getOrNull(3).orEmpty().ifBlank { "kugou-$mxid" }
                if (mxid.isNotBlank() && pending.none { it.mxid == mxid && it.otSec == otSec }) {
                    if (pending.size >= pendingMax) pending.removeFirstOrNull()
                    pending.addLast(PendingItem(trackId, mxid, otSec, playedMs, uid))
                }
            }
        }
    }

    private fun savePendingLocked(uid: String) {
        val file = pendingFileFor(uid) ?: return
        runCatching {
            file.parentFile?.mkdirs()
            if (pending.isEmpty()) {
                if (file.exists()) file.delete()
                return
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val content = buildString {
                for (item in pending) {
                    append(item.mxid).append('\t')
                        .append(item.otSec).append('\t')
                        .append(item.playedMs).append('\t')
                        .append(item.trackId).append('\n')
                }
            }
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun pendingFileFor(uid: String): File? {
        val dir = persistenceDir ?: return null
        val safeUid = uid.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { "anon" }
        return File(dir, "play_history_pending_$safeUid.tsv")
    }

    private fun backoffMs(): Long =
        (2000L shl (consecutiveFailures - 1).coerceAtMost(4)).coerceAtMost(15_000L)
}
