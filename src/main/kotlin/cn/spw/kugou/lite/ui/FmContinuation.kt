package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.atomic.AtomicBoolean

internal class FmContinuation(
    private val loadBatch: () -> List<Song>,
    private val snapshot: () -> List<Song> = { TrackWatcher.snapshot() },
    private val currentTrackId: () -> String = { TrackWatcher.currentTrackId() },
    private val appendWatcher: (List<Song>) -> Unit = { TrackWatcher.appendToQueue(it) },
    private val appendHost: (List<Song>, String) -> Unit = { all, cur ->
        PlaybackBridge.appendToQueue(all, cur, resolveStream = { KugouApi.streamUrl(it) }, silent = true)
    },
    private val onAppended: (List<Song>) -> Unit = {},
) {

    private val inFlight = AtomicBoolean(false)

    /**
     * 触发一次续拉（带并发锁，避免界面提前预拉与播尾回调重复请求）。
     *
     * @param syncHostQueue 是否同步追加到宿主播放队列（仅预览刷新 `DiscoverSession.fm` 时可传 false）。
     * @return 实际追加的曲目；空列表 = 没有新歌（全部听过/接口失败/已在拉取中）。
     */
    fun extend(syncHostQueue: Boolean = true): List<Song> {
        if (!inFlight.compareAndSet(false, true)) return emptyList()
        return try {
            val fresh = loadBatch()
            if (fresh.isEmpty()) {
                Diag.info("[discover] FM 续播：本批全听过，停止续拉")
                return emptyList()
            }
            if (syncHostQueue) {
                // 先登记（监听器要知道新歌、后续 snapshot 也要含它们），
                // 再用「当前登记队列」重建宿主队列 —— 顺序不能反。
                appendWatcher(fresh)
                appendHost(snapshot(), currentTrackId())
                Diag.info("[discover] FM 续播：追加 ${fresh.size} 首（登记队列共 ${snapshot().size} 首）")
            }
            onAppended(fresh)
            fresh
        } finally {
            inFlight.set(false)
        }
    }

    companion object {
        /** 把增量歌曲静默合并进 [DiscoverSession.fm]（不重置为 Loading，杜绝界面回弹闪烁）。 */
        fun mergeIntoDiscoverSession(fresh: List<Song>) {
            if (fresh.isEmpty()) return
            val latest = (DiscoverSession.fm.value as? Async.Success)?.value.orEmpty()
            val seen = latest.mapTo(HashSet()) { it.hash }
            val added = fresh.filter { it.hash.isNotBlank() && seen.add(it.hash) }
            if (added.isNotEmpty()) {
                DiscoverSession.fm.value = Async.Success(latest + added)
            }
        }
    }
}
