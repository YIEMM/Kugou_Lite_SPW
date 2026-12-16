package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song

/**
 * 宿主重启后恢复的队列：把队列项还原成曲目，并决定当前曲目要不要补地址。
 *
 * ## 背景（交接文档 HANDOFF-2026-12-migration.b1.md 九-11）
 *
 * 切歌监听原本只在点开插件页点歌之后才启动，而且只认**本进程**登记过的队列。
 * SPW 重启后宿主自己恢复了上次的队列，插件这边一无所知：
 *
 * - 当前曲目只是停在那儿，封面歌词全靠文件内嵌的标签；
 * - 队列里其余曲目如果是空占位（重启前来不及补地址），切过去没有声音；
 * - 缓冲条、邻位淘汰豁免、预载，全都因为「队列未登记」而不工作。
 *
 * ## 能还原多少
 *
 * 队列项里只有 id、标题、歌手、专辑、地址这六样（见 [PiscesItemText]）。
 * 取流键靠 id 反推：我们的 id 是 `kugou-<hash 或 album_audio_id>`，
 * 32 位十六进制就是 hash，纯数字就是 album_audio_id（见 [songOf]）。
 * 缓存命中只靠这个键（`AudioCache.localFileOrNull`），所以还原出来的曲目
 * 足以找到本地文件；时长、封面、mixsongid 队列项里没有，留空。
 *
 * 全部是纯函数，不碰宿主也不发请求，可以直接单测。
 */
internal object RestoredQueuePolicy {

    private const val ID_PREFIX = "kugou-"

    private val DIGITS_RE = Regex("[0-9]+")

    /** 接管方案：还原出的曲目、各队列项原本的地址、当前曲目在队列里的下标。 */
    class Plan(
        val songs: List<Song>,
        /** 队列项 id → 它在宿主队列里的地址；空地址不登记。 */
        val paths: Map<String, String>,
        val currentIndex: Int,
    )

    /** 接管那一刻，对当前曲目做什么。 */
    enum class CurrentAction {
        /** 地址可用：只登记元信息，不动音源（宿主正在用的文件一个字节都不碰）。 */
        LEAVE_AS_IS,

        /** 没有可用地址：取流、下载、补上地址。 */
        FILL_PLACEHOLDER,
    }

    /** 队列项 → 曲目；不是我们的曲目（id 不以 `kugou-` 开头）返回 null。 */
    fun songOf(f: PiscesItemText.Fields): Song? {
        if (!f.id.startsWith(ID_PREFIX)) return null
        val raw = f.id.substring(ID_PREFIX.length)
        if (raw.isEmpty()) return null

        // 与 buildTrackId 的顺序相反：hash 非空时用的是 hash，否则才是 album_audio_id。
        val numeric = DIGITS_RE.matches(raw)
        val hash = if (numeric) "" else raw
        val albumAudioId = if (numeric) raw else ""

        // hash 的大小写原样保留：缓存键与 id 都靠它逐字符对上。
        val title = f.title.ifBlank { f.artist.ifBlank { "未知曲目" } }
        return Song(
            fileName = if (f.artist.isBlank()) title else "${f.artist} - $title",
            title = title,
            singer = f.artist,
            hash = hash,
            durationSec = 0,
            imageUrl = null,
            fileSize = 0,
            payType = 0,
            albumName = f.album.ifBlank { null },
            albumAudioId = albumAudioId,
        )
    }

    /**
     * 由整条队列的条目得出接管方案。
     *
     * - **当前曲目按 id 定位**，不信宿主报的下标：队列状态里有两个 List，按「落在
     *   范围内的那个 int」读出来的下标可能属于另一个；
     * - **有一条认不出就整条不接管**：预载、邻位淘汰豁免都按队列下标算，认不全就会错位；
     * - 当前曲目不在队列里（比如播的是别的来源的曲目）不接管。
     *
     * @param enabled 总开关；关着时一律返回 null
     * @return 方案；不该接管时返回 null
     */
    fun plan(entries: List<PiscesItemText.Fields>, currentId: String, enabled: Boolean): Plan? {
        if (!enabled || entries.isEmpty() || currentId.isEmpty()) return null
        val songs = ArrayList<Song>(entries.size)
        val paths = LinkedHashMap<String, String>()
        var currentIndex = -1
        for (f in entries) {
            val song = songOf(f) ?: return null
            if (currentIndex < 0 && f.id == currentId) currentIndex = songs.size
            if (f.path.isNotBlank()) paths[f.id] = f.path
            songs += song
        }
        if (currentIndex < 0) return null
        return Plan(songs, paths, currentIndex)
    }

    /**
     * 当前曲目在宿主队列里的地址还能不能用。
     *
     * - 空占位：宿主根本没有可加载的东西 → 补；
     * - 直链：酷狗 CDN 地址有时效，重启后多半已经失效 → 按空占位补；
     * - 本地文件：文件还在才算可用。旧缓存改名、被淘汰之后，队列里记的还是旧路径。
     *
     * @param fileExists 本地文件存在性探针（生产传 `File::isFile`，测试注入桩）
     */
    fun actionFor(currentPath: String?, fileExists: (String) -> Boolean): CurrentAction {
        val p = currentPath.orEmpty().trim()
        if (p.isEmpty()) return CurrentAction.FILL_PLACEHOLDER
        if (p.startsWith("http://", ignoreCase = true) || p.startsWith("https://", ignoreCase = true)) {
            return CurrentAction.FILL_PLACEHOLDER
        }
        return if (fileExists(p)) CurrentAction.LEAVE_AS_IS else CurrentAction.FILL_PLACEHOLDER
    }

    /**
     * 还原出来的曲目要不要补信息。
     *
     * hash 型的还原曲目没有 mixsongid / album_audio_id（队列项里只有 id、标题、歌手、专辑、地址），
     * 播放历史上报的两条通道都要这两个 id 之一，拿不出就只能跳过；AMLL 的封面直供也是空的。
     * 纯数字 id 的曲目本来就带着 album_audio_id，不缺。
     */
    fun needsEnrichment(song: Song): Boolean =
        song.hash.isNotBlank() && song.mixSongId.isBlank() && song.albumAudioId.isBlank()

    /**
     * 用搜到的完整曲目补齐还原曲目缺的字段。
     *
     * ## 只认同一首
     *
     * 判据是 hash 相同（不分大小写）：同名同歌手可能是翻唱、现场版、另一个音源，补错了就是把
     * 别人的播放记录记到这首头上。搜到的那条自己也得有 id，否则补了等于没补。
     *
     * ## 什么不变
     *
     * 身份相关的字段一个都不动：hash（大小写原样）、标题、歌手、文件名都还是宿主队列里记着的。
     * 队列项 id 由 hash 决定，变了的话登记表、歌词登记、已处理标记全部对不上。
     *
     * @return 补齐后的曲目；不是同一首、搜到的那条没有 id、或者本来就不缺，返回 null
     */
    fun enrich(restored: Song, found: Song): Song? {
        if (!needsEnrichment(restored)) return null
        if (found.hash.isBlank() || !found.hash.equals(restored.hash, ignoreCase = true)) return null
        if (found.albumAudioId.isBlank() && found.mixSongId.isBlank()) return null
        return restored.copy(
            albumAudioId = found.albumAudioId,
            mixSongId = found.mixSongId,
            imageUrl = found.imageUrl,
            durationSec = if (restored.durationSec > 0) restored.durationSec else found.durationSec,
            albumName = restored.albumName ?: found.albumName,
            albumId = found.albumId,
            fileSize = if (restored.fileSize > 0) restored.fileSize else found.fileSize,
            payType = found.payType,
        )
    }
}
