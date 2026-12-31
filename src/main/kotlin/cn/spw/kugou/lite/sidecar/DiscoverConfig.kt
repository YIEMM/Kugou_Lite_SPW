package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.util.Properties

/**
 * 发现页「编辑」面板的配置持久化。
 *
 * ## 配置内容
 *
 * - 区块顺序与显示开关
 * - 私人 FM 档位下标
 *
 * 布局（列数）不进配置：发现页按可用宽度自动适配列数（见 `ui/DiscoverFlow.kt`），
 * 旧版本写入的 `layout` 键在 [fromProperties] 里作为未知键被忽略。
 *
 * ## 为什么独立成一个文件
 *
 * 编辑面板（UI）与发现页（UI）都要读写同一份配置；把它放在纯数据层，
 * 两边只依赖 [Config]，不各自解析 properties，避免两处漂移。
 *
 * ## 容错原则
 *
 * 配置文件可能被手动编辑、被旧版本写过、或升级后新增了区块。
 * [fromProperties] 一律按「未知 ID 忽略、缺失补末尾、非法值回退默认」处理，
 * 任何解析异常都回退 [default]，绝不抛给组合树。
 */
object DiscoverConfig {

    private const val TAG = "discover-config"
    private const val FILE_NAME = "discover_config.properties"

    /** 发现页普通区块卡片尺寸档位（支持 1~4 栏横向跨列 + 标准/加长纵向两档，支持拖拽右下角圆弧缩放）。 */
    enum class CardSize(
        val code: String,
        val label: String,
        val spanFull: Boolean,
        val tall: Boolean,
        val songCount: Int,
        val albumCount: Int,
        val albumColumns: Int,
        val spanCols: Int = if (spanFull) 4 else 1,
    ) {
        Standard("S", "标准 · 1栏", spanFull = false, tall = false, songCount = 4, albumCount = 3, albumColumns = 3, spanCols = 1),
        Tall("T", "加长 · 1栏", spanFull = false, tall = true, songCount = 7, albumCount = 6, albumColumns = 3, spanCols = 1),
        Span2("2S", "标准 · 2栏", spanFull = false, tall = false, songCount = 6, albumCount = 6, albumColumns = 4, spanCols = 2),
        Span2Tall("2T", "加长 · 2栏", spanFull = false, tall = true, songCount = 10, albumCount = 8, albumColumns = 4, spanCols = 2),
        Span3("3S", "标准 · 3栏", spanFull = false, tall = false, songCount = 9, albumCount = 6, albumColumns = 6, spanCols = 3),
        Span3Tall("3T", "加长 · 3栏", spanFull = false, tall = true, songCount = 12, albumCount = 12, albumColumns = 6, spanCols = 3),
        Wide("W", "宽幅 · 通栏", spanFull = true, tall = false, songCount = 4, albumCount = 6, albumColumns = 6, spanCols = 4),
        Large("L", "大号 · 通栏", spanFull = true, tall = true, songCount = 8, albumCount = 12, albumColumns = 6, spanCols = 4);

        /** 在当前页面总栏数下实际占用的栏数（1..pageColumns）。 */
        fun effectiveSpan(pageColumns: Int): Int {
            val cols = pageColumns.coerceAtLeast(1)
            return if (spanFull) cols else spanCols.coerceIn(1, cols)
        }

        fun next(): CardSize = when (this) {
            Standard -> Tall
            Tall -> Wide
            Wide -> Large
            Large -> Standard
            Span2 -> Span2Tall
            Span2Tall -> Span3
            Span3 -> Span3Tall
            Span3Tall -> Standard
        }

        /** 按当前页面总栏数顺序循环切换有效跨栏与高度档位（轻点缩放手柄时使用）。 */
        fun nextForColumns(pageColumns: Int): CardSize {
            val cycle = when (pageColumns.coerceIn(1, 4)) {
                1 -> listOf(Standard, Tall)
                2 -> listOf(Standard, Tall, Wide, Large)
                3 -> listOf(Standard, Tall, Span2, Span2Tall, Wide, Large)
                else -> listOf(Standard, Tall, Span2, Span2Tall, Span3, Span3Tall, Wide, Large)
            }
            val idx = cycle.indexOf(this)
            return cycle[(idx + 1) % cycle.size]
        }

        companion object {
            fun fromCode(code: String?): CardSize =
                entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: Standard

            fun of(spanFull: Boolean, tall: Boolean): CardSize = when {
                !spanFull && !tall -> Standard
                !spanFull && tall -> Tall
                spanFull && !tall -> Wide
                else -> Large
            }

            fun ofSpan(spanCols: Int, tall: Boolean, pageColumns: Int): CardSize {
                val cols = pageColumns.coerceIn(1, 4)
                val clamped = spanCols.coerceIn(1, cols)
                if (cols > 1 && clamped >= cols) return if (tall) Large else Wide
                return when (clamped) {
                    1 -> if (tall) Tall else Standard
                    2 -> if (tall) Span2Tall else Span2
                    3 -> if (tall) Span3Tall else Span3
                    else -> if (tall) Large else Wide
                }
            }
        }
    }

    /**
     * 二维 Bento 网格中的单个小组件坐标与占用格数。
     *
     * - 4 栏 = 8 格宽；3 栏 = 6 格宽；2 栏 = 8 格宽；1 栏 = 8 格宽。
     * - 标准档位：`1x1` / `2x2` / `2x4` / `4x2` / `4x4` / `8x2` / `8x4`（3 栏下通栏自动夹紧为 `6x2` / `6x4`）。
     */
    data class GridPlacement(
        val col: Int,
        val row: Int,
        val w: Int,
        val h: Int,
    )

    /** 一份配置快照。 */
    data class Config(
        val order: List<String>,
        val hidden: Set<String>,
        val fmStationIndex: Int,
        val cardSizes: Map<String, String> = emptyMap(),
        val columns: Int = 0,
        val gridLayouts: Map<Int, Map<String, GridPlacement>> = emptyMap(),
        val cardCornerDp: Int = DEFAULT_CARD_CORNER_DP,
    ) {
        /** 实际要渲染、要发请求的区块，保持 [order] 的相对顺序。 */
        val visible: List<String> get() = order.filter { it !in hidden }

        fun sizeOf(id: String): CardSize = CardSize.fromCode(cardSizes[id])

        fun withSize(id: String, size: CardSize): Config {
            val next = cardSizes.toMutableMap()
            if (size == CardSize.Standard) next.remove(id) else next[id] = size.code
            return copy(cardSizes = next)
        }

        fun gridLayoutFor(pageColumns: Int): Map<String, GridPlacement> =
            gridLayouts[pageColumns.coerceIn(1, 4)].orEmpty()

        fun withGridLayout(pageColumns: Int, layout: Map<String, GridPlacement>): Config {
            val key = pageColumns.coerceIn(1, 4)
            val next = gridLayouts.toMutableMap()
            next[key] = layout
            return copy(gridLayouts = next)
        }

        /** 把配置序列化成键值映射。 */
        fun toProperties(): Map<String, String> = buildMap {
            put(KEY_ORDER, order.joinToString(","))
            put(KEY_HIDDEN, hidden.joinToString(","))
            put(KEY_FM_STATION, fmStationIndex.toString())
            if (columns in 1..4) {
                put(KEY_COLUMNS, columns.toString())
            }
            if (cardCornerDp != DEFAULT_CARD_CORNER_DP) {
                put(KEY_CARD_CORNER, cardCornerDp.coerceIn(MIN_CARD_CORNER_DP, MAX_CARD_CORNER_DP).toString())
            }
            if (cardSizes.isNotEmpty()) {
                put(
                    KEY_SIZES,
                    cardSizes.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" },
                )
            }
            if (gridLayouts.isNotEmpty()) {
                val encoded = gridLayouts.entries
                    .sortedBy { it.key }
                    .mapNotNull { (cols, map) ->
                        if (map.isEmpty()) return@mapNotNull null
                        val items = map.entries
                            .sortedBy { it.key }
                            .joinToString(";") { (id, p) -> "$id=${p.col}.${p.row}.${p.w}.${p.h}" }
                        "$cols:$items"
                    }
                    .joinToString("|")
                if (encoded.isNotEmpty()) put(KEY_GRID_LAYOUTS, encoded)
            }
        }

        /**
         * 移动区块顺序。
         *
         * @param delta -1 上移 / +1 下移；越界时原样返回
         */
        fun move(id: String, delta: Int): Config {
            val from = order.indexOf(id)
            if (from < 0) return this
            val to = from + delta
            if (to < 0 || to >= order.size) return this
            val next = order.toMutableList()
            val item = next.removeAt(from)
            next.add(to, item)
            return copy(order = next)
        }
    }

    /** 区块 id 固定，顺序即默认顺序。新增区块一律追加末尾，不插入中间。 */
    val SECTION_IDS = listOf(
        "fm",
        "daily",
        "discover",
        "newSongs",
        "newAlbums",
        "recentHistory",
        "listenTop",
        "squarePlaylists",
        "ranks",
        "audiobooks",
        "quickShortcuts",
        "recentPlaylists",
        "myPlaylists",
        "cacheStatus",
    )

    const val DEFAULT_CARD_CORNER_DP = 14
    const val MIN_CARD_CORNER_DP = 0
    const val MAX_CARD_CORNER_DP = 24

    private const val KEY_ORDER = "order"
    private const val KEY_HIDDEN = "hidden"
    private const val KEY_FM_STATION = "fmStationIndex"
    private const val KEY_SIZES = "sizes"
    private const val KEY_COLUMNS = "columns"
    private const val KEY_GRID_LAYOUTS = "gridLayouts"
    private const val KEY_CARD_CORNER = "cardCornerDp"

    private var file: File? = null

    @Volatile
    private var cached: Config? = null

    /** 当前全部已知区块（内置 + 已加载的用户自定义小组件）。 */
    fun allKnownSectionIds(): List<String> = SECTION_IDS + CustomWidgetStore.allIds()

    private fun isAllowedSectionId(id: String): Boolean =
        id in SECTION_IDS || (CustomWidgetStore.isCustomId(id) && CustomWidgetStore.find(id) != null)

    /** 新版默认一屏可见的小组件：私人 FM + 每日推荐 + 最近播放（二栏）。 */
    val DEFAULT_VISIBLE_IDS: Set<String> = setOf("fm", "daily", "recentHistory")

    /** 全量默认配置（保持既有单测语义兼容）。 */
    fun default(): Config = Config(
        order = allKnownSectionIds(),
        hidden = emptySet(),
        fmStationIndex = 0,
        cardSizes = emptyMap(),
        columns = 0,
        gridLayouts = emptyMap(),
    )

    /** 首次运行 / 恢复默认时使用的一屏精简配置：二栏，仅展示私人 FM、每日推荐、最近播放，其余收纳在隐藏抽屉。 */
    fun firstRunDefault(): Config = Config(
        order = allKnownSectionIds(),
        hidden = SECTION_IDS.filterTo(LinkedHashSet()) { it !in DEFAULT_VISIBLE_IDS },
        fmStationIndex = 0,
        cardSizes = mapOf(
            "daily" to CardSize.Tall.code,
            "recentHistory" to CardSize.Tall.code,
        ),
        columns = 2,
        gridLayouts = mapOf(
            2 to mapOf(
                "fm" to GridPlacement(col = 0, row = 0, w = 8, h = 2),
                "daily" to GridPlacement(col = 0, row = 2, w = 4, h = 4),
                "recentHistory" to GridPlacement(col = 4, row = 2, w = 4, h = 4),
            ),
        ),
    )

    /** 把热加载后新增/删除的自定义小组件同步到当前配置中，保留已有排序、隐藏状态与二维网格坐标。 */
    fun syncCustomWidgets(base: Config): Config {
        val known = allKnownSectionIds()
        val knownSet = known.toSet()
        val nextOrder = base.order.filter { it in knownSet }.toMutableList()
        for (id in known) {
            if (id !in nextOrder) nextOrder.add(id)
        }
        val nextHidden = base.hidden.filter { it in knownSet }.toSet()
        val nextSizes = base.cardSizes.filterKeys { it in knownSet }
        val nextGrid = base.gridLayouts.mapValues { (_, map) -> map.filterKeys { it in knownSet } }
            .filterValues { it.isNotEmpty() }
        val updated = base.copy(
            order = nextOrder,
            hidden = nextHidden,
            cardSizes = nextSizes,
            gridLayouts = nextGrid,
        )
        cached = updated
        return updated
    }

    /**
     * 从键值映射还原配置。
     *
     * - 未知的键（包括旧版本的 `layout`）一律忽略
     * - `order` 去未知 ID、去重，再把 [allKnownSectionIds] 里缺的按原顺序补末尾
     * - `hidden` 只保留合法 id
     * - `fmStationIndex` 用 `toIntOrNull()` 解析且必须在 `0..3`
     * - `columns` 合法值 `0..4`（0 = 自动，1..4 = 固定列数）
     */
    fun fromProperties(p: Map<String, String>): Config = try {
        val known = allKnownSectionIds()
        val order = ArrayList<String>()
        for (id in (p[KEY_ORDER] ?: "").split(',')) {
            val trimmed = id.trim()
            if (isAllowedSectionId(trimmed) && trimmed !in order) order.add(trimmed)
        }
        // 新增的内置或自定义区块补到末尾，不重置用户已有的顺序
        for (id in known) {
            if (id !in order) order.add(id)
        }

        val hidden = (p[KEY_HIDDEN] ?: "")
            .split(',')
            .map { it.trim() }
            .filter { isAllowedSectionId(it) }
            .toSet()

        val station = p[KEY_FM_STATION]?.toIntOrNull()?.takeIf { it in 0..3 } ?: 0
        val cols = p[KEY_COLUMNS]?.toIntOrNull()?.takeIf { it in 0..4 } ?: 0
        val cornerDp = p[KEY_CARD_CORNER]?.toIntOrNull()
            ?.coerceIn(MIN_CARD_CORNER_DP, MAX_CARD_CORNER_DP)
            ?: DEFAULT_CARD_CORNER_DP

        val sizes = LinkedHashMap<String, String>()
        for (entry in (p[KEY_SIZES] ?: "").split(',')) {
            val idx = entry.lastIndexOf(':')
            if (idx > 0 && idx < entry.length - 1) {
                val id = entry.substring(0, idx).trim()
                val size = CardSize.fromCode(entry.substring(idx + 1))
                if (isAllowedSectionId(id) && size != CardSize.Standard) {
                    sizes[id] = size.code
                }
            }
        }

        val gridLayouts = LinkedHashMap<Int, Map<String, GridPlacement>>()
        for (group in (p[KEY_GRID_LAYOUTS] ?: "").split('|')) {
            val sep = group.indexOf(':')
            if (sep <= 0 || sep >= group.length - 1) continue
            val colKey = group.substring(0, sep).trim().toIntOrNull()?.takeIf { it in 1..4 } ?: continue
            val map = LinkedHashMap<String, GridPlacement>()
            for (item in group.substring(sep + 1).split(';')) {
                val eq = item.indexOf('=')
                if (eq <= 0 || eq >= item.length - 1) continue
                val id = item.substring(0, eq).trim()
                if (!isAllowedSectionId(id)) continue
                val nums = item.substring(eq + 1).split('.')
                if (nums.size != 4) continue
                val c = nums[0].toIntOrNull() ?: continue
                val r = nums[1].toIntOrNull() ?: continue
                val w = nums[2].toIntOrNull() ?: continue
                val h = nums[3].toIntOrNull() ?: continue
                if (c >= 0 && r >= 0 && w >= 1 && h >= 1) {
                    map[id] = GridPlacement(col = c, row = r, w = w, h = h)
                }
            }
            if (map.isNotEmpty()) gridLayouts[colKey] = map
        }

        Config(
            order = order,
            hidden = hidden,
            fmStationIndex = station,
            cardSizes = sizes,
            columns = cols,
            gridLayouts = gridLayouts,
            cardCornerDp = cornerDp,
        )
    } catch (e: Exception) {
        Diag.warn(TAG, "配置解析失败，使用默认值：${e.message}")
        default()
    }

    /** 绑定插件私有目录并读入配置。 */
    fun configure(dataDir: File) {
        file = File(dataDir, FILE_NAME)
        load()
    }

    /** 读取配置（带内存缓存）。文件不存在时返回默认值。 */
    fun load(): Config {
        cached?.let { return it }
        val f = file
        if (f == null || !f.isFile) {
            cached = firstRunDefault()
            return cached!!
        }
        val props = Properties()
        val c = try {
            f.inputStream().use { props.load(it) }
            val map = props.stringPropertyNames().associateWith { props.getProperty(it).orEmpty() }
            fromProperties(map)
        } catch (e: Exception) {
            Diag.warn(TAG, "读取配置失败，使用默认值：${e.message}")
            firstRunDefault()
        }
        cached = c
        Diag.info(TAG, "已载入：可见=${c.visible.size} 档位=${c.fmStationIndex}")
        return c
    }

    /** 保存配置并更新缓存。 */
    fun save(c: Config) {
        cached = c
        val f = file ?: run {
            Diag.warn(TAG, "未配置数据目录，配置仅保存在内存")
            return
        }
        try {
            f.parentFile?.mkdirs()
            val props = Properties()
            c.toProperties().forEach { (k, v) -> props.setProperty(k, v) }
            // 2026-12-13 起经 NAtomicProps 落盘（先写临时文件再整体替换），写失败时旧文件原样还在
            if (!NAtomicProps.store(f, props, "Kugou Lite discover config")) {
                Diag.warn(TAG, "保存配置失败，磁盘上仍是之前的那一份")
            }
        } catch (e: Exception) {
            Diag.warn(TAG, "保存配置失败：${e.message}")
        }
    }
}
