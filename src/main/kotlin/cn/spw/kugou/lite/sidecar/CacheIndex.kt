package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.util.Locale

/**
 * 缓存索引：「键 + 标签 → 文件名」的持久对照表，落在缓存目录的 [FILE_NAME] 里。
 *
 * ## 为什么必须有它
 *
 * 文件名改成了「曲名 - 歌手」（见 [displayBase]），但查找不能靠曲名算：
 * 同一首歌在不同接口里的曲名/歌手写法可能不同，按曲名拼路径会时准时不准 ——
 * 不准就重新下载，磁盘里堆重复文件（BUG-07 的变种）。
 *
 * 所以缓存的身份没变：音频仍是「哈希 + 请求音质」（BUG-08 的语义不变），
 * 文件名只是它的显示名，由索引维护。反过来（淘汰时由文件名找哈希）也靠它。
 * 封面缩略图（按封面网址的键）也用它，标签留空。
 *
 * ## 契约（本轮固化）
 *
 * - 每次改动立刻落盘（先写临时文件再原子替换），进程被杀最多丢一次改动；
 * - 文件不存在、行残缺都不抛，按「没有」处理；
 * - 文件名反查与主干归属不分大小写（Windows 文件系统如此）；
 * - [allocate] 分配主干时绝不撞名，规则见该函数。
 *
 * 索引丢了不会丢歌：找不到就重新下载、重新起名（旧文件成了未登记的同名文件，
 * 新文件会让位，见 [allocate] 的 `takenOnDisk`）。
 */
internal class CacheIndex private constructor(private val file: File) {

    /** 一条登记：键 `key` 在标签 `tag` 下的文件叫 `<stem>.<ext>`。 */
    data class Entry(val key: String, val tag: String, val stem: String, val ext: String) {
        val fileName: String get() = "$stem.$ext"

        /** 去掉 `[标签]` 后的主干。同一首歌的各个音质共用它。 */
        val base: String get() = if (tag.isBlank()) stem else stem.removeSuffix(" [$tag]")
    }

    private val lock = Any()

    /** `key|tag` → 条目（登记先后次序）。键与标签只有字母数字下划线，`|` 不会撞。 */
    private val byId = LinkedHashMap<String, Entry>()

    /** 主干（小写） → 拥有它的键。一个主干只属于一首歌：歌词 sidecar 按主干共用。 */
    private val byStem = HashMap<String, String>()

    /** 文件名（小写） → 条目。 */
    private val byFile = HashMap<String, Entry>()

    // ------------------------------------------------------------ 读

    fun find(key: String, tag: String): Entry? = synchronized(lock) { byId[id(key, tag)] }

    fun entriesOf(key: String): List<Entry> = synchronized(lock) {
        byId.values.filter { it.key == key }
    }

    fun findByFile(fileName: String): Entry? = synchronized(lock) { byFile[fileName.lowercase(Locale.ROOT)] }

    /** 单次加锁拍出「文件名(小写) → Entry」快照，供缓存列表批量构建零锁查询。 */
    fun snapshotByFile(): Map<String, Entry> = synchronized(lock) { HashMap(byFile) }

    fun ownerOfStem(stem: String): String? = synchronized(lock) { byStem[stem.lowercase(Locale.ROOT)] }

    fun all(): List<Entry> = synchronized(lock) { byId.values.toList() }

    // ------------------------------------------------------------ 写

    fun put(key: String, tag: String, stem: String, ext: String) = synchronized(lock) {
        findLocked(key, tag)?.let { unregisterLocked(it) }
        registerLocked(Entry(key, tag, stem, ext))
        persistLocked()
    }

    fun remove(key: String, tag: String) = synchronized(lock) {
        findLocked(key, tag)?.let {
            unregisterLocked(it)
            persistLocked()
        }
    }

    fun clear() = synchronized(lock) {
        byId.clear()
        byStem.clear()
        byFile.clear()
        persistLocked()
    }

    /**
     * 给「键 + 标签 + 扩展名」安排一个文件名并登记。
     *
     * 规则（按先后次序取第一个不撞的）：
     *
     * 1. 已有同键同标签同扩展名的条目 → 原样返回（并发下载同一首时双方拿到同一个目标）；
     * 2. 主干沿用这首歌已有的；没有才按 [idealBase] 起，被别的歌占用就加 `[哈希前 8 位]`，
     *   再不行加 `[完整哈希]`，最后退回哈希本身；
     * 3. 条目主干：光杆；**同一扩展名**已被同歌别的条目占用才加 `[标签]`
     *   （不同扩展名不撞文件，各用光杆主干，歌词 sidecar 因此共用）；
     * 4. 任何候选只要磁盘上有未登记的同名文件（`takenOnDisk`）也让位 ——
     *    那可能是索引丢失前的旧文件，不能想当然地当成同一首歌复用。
     *
     * `takenOnDisk(stem, ext)`：`ext == null` 表示「任意扩展名」（起主干时用）。
     * 同键同标签的旧条目扩展名不同时被顶掉（请求 flac 这次真拿到了 flac）。
     */
    fun allocate(
        key: String,
        tag: String,
        ext: String,
        idealBase: String,
        takenOnDisk: (stem: String, ext: String?) -> Boolean = { _, _ -> false },
    ): Entry = synchronized(lock) {
        findLocked(key, tag)?.let { if (it.ext == ext) return it }
        val base = baseOfLocked(key) ?: allocateBaseLocked(key, idealBase, takenOnDisk)
        val short = key.take(8)
        val candidates = buildList {
            add(base)
            if (tag.isNotBlank()) add(entryStem(base, tag))
            if (base != key) {
                add(entryStem(base, short))
                if (tag.isNotBlank()) add("$base [$tag $short]")
                add(entryStem(base, key))
            }
            add(key)
        }
        findLocked(key, tag)?.let { unregisterLocked(it) }
        for (c in candidates) {
            if (stemConflictsLocked(c, ext, key, tag)) continue
            if (takenOnDisk(c, ext)) continue
            return registerLocked(Entry(key, tag, c, ext)).also { persistLocked() }
        }
        // 理论上到不了（最后一个候选是哈希本身，只有它也在磁盘上被占才会落到这里）：
        // 硬用哈希，宁可覆盖也不让下载失败。
        registerLocked(Entry(key, tag, key, ext)).also { persistLocked() }
    }

    // ------------------------------------------------------------ 内部

    private fun id(key: String, tag: String) = "$key|$tag"

    private fun findLocked(key: String, tag: String): Entry? = byId[id(key, tag)]

    private fun baseOfLocked(key: String): String? = byId.values.firstOrNull { it.key == key }?.base

    /** 起一个只属于这首歌的主干。 */
    private fun allocateBaseLocked(
        key: String,
        ideal: String,
        takenOnDisk: (stem: String, ext: String?) -> Boolean,
    ): String {
        val candidates = listOf(ideal, entryStem(ideal, key.take(8)), "$ideal [$key]", key)
        return candidates.firstOrNull { c ->
            val owner = byStem[c.lowercase(Locale.ROOT)]
            (owner == null || owner == key) && !takenOnDisk(c, null)
        } ?: key
    }

    /** 主干 `stem` 配扩展名 `ext` 是否已被别的条目占用。 */
    private fun stemConflictsLocked(stem: String, ext: String, key: String, tag: String): Boolean {
        val owner = byStem[stem.lowercase(Locale.ROOT)]
        if (owner != null && owner != key) return true
        return byId.values.any {
            it.stem.equals(stem, ignoreCase = true) &&
                it.ext.equals(ext, ignoreCase = true) &&
                !(it.key == key && it.tag == tag)
        }
    }

    private fun registerLocked(e: Entry): Entry {
        byId[id(e.key, e.tag)] = e
        byStem[e.stem.lowercase(Locale.ROOT)] = e.key
        byFile[e.fileName.lowercase(Locale.ROOT)] = e
        return e
    }

    private fun unregisterLocked(e: Entry) {
        byId.remove(id(e.key, e.tag))
        // 同一首歌的别的条目可能还用着同一个主干（mp3 与 flac 共用光杆主干）：
        // 没有别的条目占着才撤归属
        if (byId.values.none { it.stem.equals(e.stem, ignoreCase = true) }) {
            byStem.remove(e.stem.lowercase(Locale.ROOT))
        }
        val fileLower = e.fileName.lowercase(Locale.ROOT)
        val twin = byId.values.firstOrNull { it.fileName.equals(e.fileName, ignoreCase = true) }
        if (twin != null) byFile[fileLower] = twin else byFile.remove(fileLower)
    }

    /** 全量重写索引文件（原子）。失败只记日志：索引是加速层，下次改动会再写。 */
    private fun persistLocked() {
        try {
            file.absoluteFile.parentFile?.mkdirs()
            val tmp = File(file.absoluteFile.parentFile, file.name + ".tmp")
            val text = byId.values.joinToString("\n") { "${it.key}\t${it.tag}\t${it.stem}\t${it.ext}" }
            tmp.writeText(if (text.isEmpty()) "" else text + "\n", Charsets.UTF_8)
            if (!replaceByMove(tmp, file) && !tmp.renameTo(file)) {
                tmp.delete()
                Diag.warn(TAG, "写缓存索引失败：改名不成 ${tmp.name} -> ${file.name}")
            }
        } catch (t: Throwable) {
            Diag.warn(TAG, "写缓存索引失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun loadLocked() {
        byId.clear()
        byStem.clear()
        byFile.clear()
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        for (line in lines) {
            val p = line.split('\t')
            if (p.size != 4 || p[0].isBlank() || p[2].isBlank() || p[3].isBlank()) continue
            registerLocked(Entry(p[0], p[1], p[2], p[3]))
        }
    }

    companion object {
        const val TAG = "cache-index"

        /** 索引文件名（在各自的缓存目录里）。 */
        const val FILE_NAME = "index.tsv"

        /** 打开（必要时读取）目录里的索引。文件不存在就是空索引，第一次写入时才创建。 */
        fun open(dir: File): CacheIndex {
            val idx = CacheIndex(File(dir, FILE_NAME))
            synchronized(idx.lock) { idx.loadLocked() }
            return idx
        }
    }
}
