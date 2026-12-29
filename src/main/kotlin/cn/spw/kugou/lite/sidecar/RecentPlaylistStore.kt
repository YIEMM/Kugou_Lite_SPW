package cn.spw.kugou.lite.sidecar

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.util.Properties

/**
 * 历史播放歌单记录（长期原子落盘 + Compose 响应式快照）。
 *
 * - 用户在任意歌单详情页点击「播放全部 / 随机播放」或任意单曲、或在发现页悬停一键播歌单时自动记录；
 * - 按 [playlistId] 去重、最近播放置顶，最多保留 [MAX_ENTRIES] 个；
 * - 经 [NAtomicProps] 同步原子写入 `recent_playlists.properties`，即使立即重启 Salt Player 也不丢失；
 * - [entries] 为 Compose 可观察状态，发现页小组件与「历史播放歌单」独立页面均可 0ms 实时刷新。
 */
object RecentPlaylistStore {

    private const val TAG = "recent-playlists"
    private const val FILE_NAME = "recent_playlists.properties"
    private const val MAX_ENTRIES = 100
    private const val KEY_COUNT = "count"

    data class Entry(
        val playlistId: String,
        val numericListId: String,
        val title: String,
        val coverUrl: String,
        val declaredCount: Int,
        val lastPlayedAtMs: Long,
    )

    private val lock = Any()
    private var file: File? = null

    /** 当前历史播放歌单列表（按最近播放时间倒序）。 */
    var entries: List<Entry> by mutableStateOf(emptyList())
        private set

    /** 绑定插件数据目录并载入已有历史记录。 */
    fun configure(dataDir: File) {
        synchronized(lock) {
            file = File(dataDir, FILE_NAME)
            entries = loadLocked()
            Diag.info(TAG, "已载入历史播放歌单：${entries.size} 条")
        }
    }

    /** 记录一次歌单播放：同 playlistId 去重并置顶，同步原子落盘防重启丢失。 */
    fun record(
        playlistId: String,
        title: String,
        coverUrl: String = "",
        declaredCount: Int = 0,
        numericListId: String = "",
        playedAtMs: Long = System.currentTimeMillis(),
    ) {
        val pid = playlistId.trim()
        val cleanTitle = title.trim()
        if (pid.isEmpty() || cleanTitle.isEmpty()) return

        synchronized(lock) {
            val prev = entries.firstOrNull { it.playlistId == pid }
            val merged = Entry(
                playlistId = pid,
                numericListId = numericListId.trim().ifEmpty { prev?.numericListId.orEmpty() },
                title = cleanTitle,
                coverUrl = coverUrl.trim().ifEmpty { prev?.coverUrl.orEmpty() },
                declaredCount = if (declaredCount > 0) declaredCount else (prev?.declaredCount ?: 0),
                lastPlayedAtMs = playedAtMs,
            )
            val next = ArrayList<Entry>(MAX_ENTRIES)
            next.add(merged)
            for (item in entries) {
                if (item.playlistId != pid && next.size < MAX_ENTRIES) {
                    next.add(item)
                }
            }
            entries = next
            persistLocked(next)
        }
    }

    /** 移除单条历史播放歌单并同步落盘。 */
    fun remove(playlistId: String) {
        val pid = playlistId.trim()
        if (pid.isEmpty()) return
        synchronized(lock) {
            val next = entries.filter { it.playlistId != pid }
            if (next.size == entries.size) return
            entries = next
            persistLocked(next)
        }
    }

    /** 清空全部历史播放歌单并同步落盘。 */
    fun clear() {
        synchronized(lock) {
            entries = emptyList()
            persistLocked(emptyList())
        }
    }

    private fun loadLocked(): List<Entry> {
        val f = file
        if (f == null || !f.isFile) return emptyList()
        return try {
            val props = Properties()
            f.inputStream().use { props.load(it) }
            val count = props.getProperty(KEY_COUNT)?.toIntOrNull()?.coerceIn(0, MAX_ENTRIES) ?: 0
            val list = ArrayList<Entry>(count)
            val seen = HashSet<String>(count)
            for (i in 0 until count) {
                val pid = props.getProperty("p.$i.id")?.trim().orEmpty()
                val title = props.getProperty("p.$i.title")?.trim().orEmpty()
                if (pid.isEmpty() || title.isEmpty() || !seen.add(pid)) continue
                list.add(
                    Entry(
                        playlistId = pid,
                        numericListId = props.getProperty("p.$i.numId")?.trim().orEmpty(),
                        title = title,
                        coverUrl = props.getProperty("p.$i.cover")?.trim().orEmpty(),
                        declaredCount = props.getProperty("p.$i.songs")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        lastPlayedAtMs = props.getProperty("p.$i.ts")?.toLongOrNull() ?: 0L,
                    ),
                )
            }
            list
        } catch (e: Exception) {
            Diag.warn(TAG, "读取历史播放歌单失败：${e.message}")
            emptyList()
        }
    }

    private fun persistLocked(snapshot: List<Entry>) {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val props = Properties()
            props.setProperty(KEY_COUNT, snapshot.size.toString())
            snapshot.forEachIndexed { i, item ->
                props.setProperty("p.$i.id", item.playlistId)
                props.setProperty("p.$i.numId", item.numericListId)
                props.setProperty("p.$i.title", item.title)
                props.setProperty("p.$i.cover", item.coverUrl)
                props.setProperty("p.$i.songs", item.declaredCount.toString())
                props.setProperty("p.$i.ts", item.lastPlayedAtMs.toString())
            }
            if (!NAtomicProps.store(f, props, "Kugou Lite recent playlists")) {
                Diag.warn(TAG, "保存历史播放歌单失败")
            }
        } catch (e: Exception) {
            Diag.warn(TAG, "保存历史播放歌单异常：${e.message}")
        }
    }
}
