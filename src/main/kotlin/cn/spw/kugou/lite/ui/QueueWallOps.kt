package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.trackIdOf

/**
 * 队列拼贴墙（G18）的数据层动作：追加 / 插入下一首 / 移除。
 *
 * ## 与既有链路的关系（复用，不重造）
 *
 * - **队列真相源**是 [TrackWatcher] 的登记列表（BUG-02 的结论：宿主队列重建
 *   必须以它为准，否则续拉追加的批次会丢）。本类的追加/移除全部围绕它。
 * - **宿主队列重建**走 [PlaybackBridge.appendToQueue]（整体替换语义、
 *   不打断当前播放，N13 的 path 策略保住正在播的音频源）。
 * - **跳播**不在这里 —— UI 侧直接调 [playSongsFromQueue]（取流→下载→建队
 *   →播放的完整链路，与歌单/搜索页一致）。
 *
 * ## 依赖注入（FmContinuation 同款）
 *
 * 全部依赖走构造参数（默认指向真实单例），单测用假件模拟「登记 → 重建」
 * 的调用顺序与幂等性，不需要真机。
 *
 * @param snapshot 当前登记队列（默认 [TrackWatcher.snapshot]）
 * @param currentTrackId 当前播放曲目 id（默认 [TrackWatcher.currentTrackId]）
 * @param dropWatcher 从监听登记里剔除曲目（默认 [TrackWatcher.dropFromQueue]）
 * @param appendWatcher 把新歌登记进监听（默认 [TrackWatcher.appendToQueue]）
 * @param rebuildHost 用完整列表重建宿主播放队列（默认 [PlaybackBridge.appendToQueue]），
 *        返回 false 表示宿主侧失败（监听端已改动，调用方据实提示）
 */
internal class QueueWallOps(
    private val snapshot: () -> List<Song> = { TrackWatcher.snapshot() },
    private val currentTrackId: () -> String = { TrackWatcher.currentTrackId() },
    private val dropWatcher: (List<Song>) -> List<Song> = { TrackWatcher.dropFromQueue(it) },
    private val appendWatcher: (List<Song>) -> Unit = { TrackWatcher.appendToQueue(it) },
    private val rebuildHost: (List<Song>, String) -> Boolean = { all, cur ->
        PlaybackBridge.appendToQueue(all, cur, resolveStream = { KugouApi.streamUrl(it) })
    },
) {

    /**
     * 追加到队列末尾（不改当前播放）。
     *
     * 顺序与 FmContinuation.extend 一致：**先登记监听、再重建宿主**——
     * 监听端不知道新歌的话，切到它时会被当「未知曲目」跳过补流（N10）。
     *
     * @return true = 已追加；false = 已在队列里（拒绝重复）
     */
    fun appendToEnd(song: Song): Boolean = insertAt(snapshot().size, song, "追加")

    /**
     * 插入为「下一首」（当前曲之后；没有正在播放时退化为追加）。
     *
     * 下标映射由纯函数 [insertNextIndex] 给出，这里只做登记与重建。
     *
     * @return true = 已插入；false = 已在队列里（拒绝重复）
     */
    fun insertAsNext(song: Song): Boolean {
        val cur = currentTrackId()
        val target = insertNextIndex(snapshot().map { trackIdOf(it) }, cur)
        return insertAt(target, song, "插入下一首")
    }

    /** 统一的「登记 + 重建」；重复歌在入口拒绝，不触碰任何一侧。 */
    private fun insertAt(index: Int, song: Song, action: String): Boolean {
        val existing = snapshot()
        val newId = trackIdOf(song)
        if (existing.any { trackIdOf(it) == newId }) {
            Diag.info("[queuewall] $action 拒绝：「${song.title}」已在队列中")
            return false
        }
        // 宿主列表 = 登记列表 + 新歌插到目标位（登记端按尾部追加登记，查表按 id 不受影响）
        val rebuilt = buildList {
            addAll(existing)
            add(index.coerceIn(0, existing.size), song)
        }
        appendWatcher(listOf(song))
        val cur = currentTrackId()
        val ok = rebuildHost(rebuilt, cur)
        if (ok) {
            Diag.info("[queuewall] $action「${song.title}」成功（队列 ${existing.size} → ${rebuilt.size} 首，当前保持「${cur}」）")
        } else {
            Diag.warn("[queuewall] $action「${song.title}」宿主队列重建失败（监听端已登记，重试或切歌后自愈）")
        }
        return ok
    }

    /**
     * 移除指定队列位置的曲目（正在播放的拒绝）。
     *
     * @param queueIndex 瓷砖的队列下标（0-based，来自 QueueWallTile.queueIndex）
     * @return true = 已移除；false = 越界 / 是当前播放曲 / 宿主重建失败
     */
    fun removeAt(queueIndex: Int): Boolean {
        val existing = snapshot()
        val target = existing.getOrNull(queueIndex) ?: run {
            Diag.info("[queuewall] 移除拒绝：下标 $queueIndex 越界（队列 ${existing.size} 首）")
            return false
        }
        val targetId = trackIdOf(target)
        if (targetId == currentTrackId()) {
            Diag.info("[queuewall] 移除拒绝：「${target.title}」正在播放")
            return false
        }
        // 与 PlaybackBridge.removeFromQueue 配套：监听端先剔除（返回剩余列表），
        // 宿主用同一份剩余列表重建，两侧下标一致不错位。
        val remaining = dropWatcher(listOf(target))
        val cur = currentTrackId()
        val ok = rebuildHost(remaining, cur)
        if (ok) {
            Diag.info("[queuewall] 已移除「${target.title}」（队列 ${existing.size} → ${remaining.size} 首）")
        } else {
            Diag.warn("[queuewall] 移除「${target.title}」宿主队列重建失败（监听端已剔除）")
        }
        return ok
    }
}
