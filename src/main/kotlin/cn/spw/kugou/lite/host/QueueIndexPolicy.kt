package cn.spw.kugou.lite.host

/**
 * 队列重建时的下标换算与 path 选择（N13）。
 *
 * ## 缺陷一：过滤后下标错位
 *
 * `playQueue` / `appendToQueue` 都按 `songs` 的原下标算 `idx`，但随后
 * 用 `mapIndexed { ... }.filterNotNull()` 建 `items`。一旦中间有条目被过滤
 * 掉，`setQueueList(ctrl, items, idx)` 的 `idx` 就指向**另一首歌** ——
 * 用户看到的是「切歌后播的不是点的那首」，或直接无声。
 *
 * ## 缺陷二：追加时当前曲目 path 恒为空
 *
 * `appendToQueue` 里写的是：
 *
 *     val path = if (i == idx) cachedLocalPath(s) ?: "" else cachedLocalPath(s) ?: ""
 *
 * 两个分支**完全相同**，等于没区分当前曲目。而流式播放的曲目并没有本地
 * 缓存（`cachedLocalPath` 返回 null），于是重建队列后当前项 path 为空串 ——
 * 宿主拿不到音频地址，正在播的歌会静音/重来。
 *
 * 正确做法：当前曲目优先用 [lastQueuedPathOf]（上次入队时宿主真正在用的
 * 地址），缓存路径只作兜底。
 */
object QueueIndexPolicy {

    /**
     * 把「原列表下标」换算成「过滤后列表下标」。
     *
     * @param kept 与 [originalIndex] 同一列表等长，true 表示该条进入了 items
     * @param originalIndex 过滤前的当前曲目下标
     * @return 过滤后的下标；`kept` 全为 false 时返回 0
     */
    fun remap(kept: List<Boolean>, originalIndex: Int): Int {
        if (kept.isEmpty()) return 0
        val from = originalIndex.coerceIn(0, kept.lastIndex)
        val total = kept.count { it }
        if (total == 0) return 0
        // 两种情形是同一个公式：
        // - 当前项被保留 → 它就是「它之前保留了几条」这个下标
        // - 当前项被过滤 → 落到它后面第一个保留项，下标同样是「它之前保留了几条」
        val before = kept.take(from).count { it }
        return before.coerceAtMost(total - 1)
    }

    /**
     * G7-③（纯函数，可单测）：登记在案的队列 path 是否仍可用。
     *
     * 为什么需要：lastQueuedPath 只是「上次入队时宿主在用的字符串」。LRU 淘汰
     * （G7-①只豁免邻位 ±4）可能早已把那个本地文件删掉；不校验就把失效路径
     * 交给宿主，表现为「队列里登记着本地文件，切过去却无声」。http(s) 直链
     * 无法本地校验，一律视为可用（过期由现有重取流路径处理）。
     *
     * @param fileExists 存在性探针（生产传 { File(it).isFile }；测试注入桩）
     */
    fun isUsablePath(path: String?, fileExists: (String) -> Boolean = { true }): Boolean {
        val p = path.orEmpty().trim()
        if (p.isBlank()) return false
        if (isHttp(p)) return true
        return fileExists(p)
    }

    private fun isHttp(path: String): Boolean {
        val lower = path.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    /**
     * 后台补齐队列时，这一项还要不要再去取流（纯函数，可单测）。
     *
     * ## 为什么不能只看「本地有没有缓存」
     *
     * 以前只看缓存。续拉队列（`PlaybackBridge.appendToQueue`）每次都会对当前曲附近
     * 最多 3 首重新走一遍补齐：没有缓存、但队列项本来就有可用地址的（上次补齐时登记的、
     * 或者接管宿主恢复的队列时登记进来的本地文件），照样再取一次流、再取一次歌词。
     * 请求是白发的，还多两次可能撞上频控的机会（交接文档 HANDOFF-bugfix §3.6）。
     *
     * - 有本地缓存：不用补（原先就是这样）；
     * - 没缓存，登记的地址是**本地文件且还在**：不用补；
     * - 没缓存，登记的是 http(s) 直链：照旧补 —— 直链有时效，换成缓存文件才稳妥；
     * - 没缓存，登记的本地文件已经不在（淘汰、改名）：要补。
     *
     * @param registeredPath 上次入队时宿主在用的地址（`PlaybackBridge.lastQueuedPath`），可能为空
     * @param cachedPath 本地缓存路径，没有为 null
     * @param fileExists 本地文件存在性探针（生产传 `File::isFile`，测试注入桩）
     */
    fun needsFill(registeredPath: String?, cachedPath: String?, fileExists: (String) -> Boolean = { true }): Boolean {
        if (cachedPath != null) return false
        val p = registeredPath.orEmpty().trim()
        if (p.isEmpty()) return true
        if (isHttp(p)) return true
        return !fileExists(p)
    }

    /**
     * 重建队列时，第 [index] 项该用什么 path。
     *
     * @param isCurrent 是否是当前正在播放的曲目
     * @param lastQueuedPath 上次入队时宿主在用的地址（可能为空）
     * @param cachedPath 本地缓存路径（可能为 null）
     * @param liveUsable [lastQueuedPath] 是否仍可用（G7-③：本地文件存在性已校验；
     *   默认 true 保持旧语义，调用方校验后传入）
     */
    fun pathFor(
        isCurrent: Boolean,
        lastQueuedPath: String?,
        cachedPath: String?,
        liveUsable: Boolean = true,
    ): String {
        val cached = cachedPath.orEmpty()
        if (!isCurrent) return cached
        // 当前曲目：宿主正在用的地址优先。流式播放时它非空而缓存为空，
        // 用它才能保住正在播的音频源（这是 N13 的静默点）。
        // G7-③：live 地址登记在案但本地文件已被淘汰 → 不可用，回退缓存路径；
        // 缓存也没有就留空——宿主加载失败后由 TrackWatcher 正路重取流绑定，
        // 而不是拿着失效路径无声。
        val live = if (liveUsable) lastQueuedPath.orEmpty() else ""
        return live.ifBlank { cached }
    }
}
