package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag

/**
 * 读宿主播放队列里每一项的 id（2026-12-13，四轮）。原生追加前后各读一次：挑歌、事后核对（见
 * [QueueNativeAppend]）。
 *
 * ## 读法与切歌监听同源
 *
 * `PlaybackController.getPlaybackQueueState()` 返回的 `StateFlow` 就是宿主队列的唯一真相：原生追加
 * 生效时宿主往里发布一次新值（字节码：`Ԫ()`）。取值的三步（单例与方法句柄、`StateFlow.getValue()`、
 * 状态对象的字段表）直接借 `TrackWatcher` 里已经缓存好的那三个句柄（R21），不另起一套；
 * 「取元素最多的那个 List 当完整队列」「从条目里按字段类型挖出 `PiscesMediaItem`、再解析 toString 模板」
 * 也与监听的读法一致（R18–R20：只认编译后不变的特征）。
 *
 * 读不到返回 null，并只警告一次（R22）：调用方据此不盲追加，走原来的重建路径。
 */
internal object HostQueueReader {

    private const val TAG = "play"

    private const val CONTROLLER_CLASS = "com.xuncorp.voxzen.service.PlaybackController"

    private val controllerCache = SingletonMethodCache(
        className = CONTROLLER_CLASS,
        instanceFieldName = "INSTANCE",
        methodName = "getPlaybackQueueState",
        loader = HostQueueReader::class.java.classLoader,
    )

    /** 「读不到宿主队列」只警告一次，免得每次追加刷屏。 */
    @Volatile
    private var failureReported = false

    /** 队列状态 6 字段的形态快照只记录一次，方便核对宿主洗牌队列字段。 */
    @Volatile
    private var shapeLogged = false

    /** 宿主当前真实播放顺序（顺序或随机洗牌后的 trackId 列表）。 */
    internal data class EffectiveQueueOrder(
        val ids: List<String>,
        val isShuffle: Boolean,
        val modeName: String = "",
    )

    /** 宿主队列里每一项的 id（按原队列顺序）；读不到返回 null。 */
    fun readIds(): List<String>? = try {
        val (ctrl, getter) = controllerCache.resolve()
        val flow = getter.invoke(ctrl) ?: return null
        val state = TrackWatcher.stateFlowValueMethod(flow).invoke(flow) ?: return null
        var list: List<*>? = null
        for (f in TrackWatcher.queueStateFields(state)) {
            f.isAccessible = true
            val v = runCatching { f.get(state) }.getOrNull()
            if (v is List<*> && v.isNotEmpty() && (list == null || v.size > list.size)) list = v
        }
        list?.mapNotNull { it?.let(::itemIdOf) }
    } catch (t: Throwable) {
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        if (!failureReported) {
            failureReported = true
            Diag.warn(TAG, "读不到宿主队列（原生追加要用）：${cause.javaClass.simpleName}: ${cause.message}")
        }
        null
    }

    /**
     * 读取宿主当前生效的播放顺序（支持随机播放预判）。
     *
     * Salt Player 的 `PlaybackQueueState` 含两个 `List`、两个 `int`、一个 `Mode` 枚举与一个 `boolean`。
     * 当 `Mode` 为随机（Shuffle / Random）时，宿主内部会维护一份洗牌顺序（可能是第二个曲目列表，
     * 或者是映射到原列表的 `List<Int>` 下标排列）。这里兼容两种形态并按与原序的差异识别洗牌列表。
     */
    fun readEffectiveOrder(fallbackOriginalIds: List<String>? = null): EffectiveQueueOrder? = try {
        val (ctrl, getter) = controllerCache.resolve()
        val flow = getter.invoke(ctrl) ?: return null
        val state = TrackWatcher.stateFlowValueMethod(flow).invoke(flow) ?: return null
        val fields = TrackWatcher.queueStateFields(state)

        val itemLists = ArrayList<List<*>>(2)
        val intLists = ArrayList<List<Int>>(2)
        val ints = ArrayList<Int>(2)
        var modeName = ""

        for (f in fields) {
            f.isAccessible = true
            val v = runCatching { f.get(state) }.getOrNull() ?: continue
            when (v) {
                is Enum<*> -> modeName = v.name
                is Int -> ints.add(v)
                is List<*> -> {
                    if (v.isEmpty()) continue
                    val first = v.firstOrNull { it != null }
                    if (first is Int) {
                        @Suppress("UNCHECKED_CAST")
                        intLists.add(v.filterIsInstance<Int>())
                    } else if (first != null) {
                        itemLists.add(v)
                    }
                }
            }
        }

        if (!shapeLogged && (itemLists.isNotEmpty() || modeName.isNotEmpty())) {
            shapeLogged = true
            val itemDesc = itemLists.joinToString(",") { l ->
                "${l.size}(${l.firstOrNull()?.javaClass?.simpleName ?: "?"})"
            }
            val intListDesc = intLists.joinToString(",") { "${it.size}" }
            Diag.info(
                TAG,
                "宿主队列状态结构：mode=$modeName itemLists=[$itemDesc] intLists=[$intListDesc] ints=$ints",
            )
        }

        val isShuffle = modeName.contains("SHUFFLE", ignoreCase = true) ||
            modeName.contains("RANDOM", ignoreCase = true)

        if (itemLists.isEmpty()) return null

        // 形态 A：一个曲目列表 + 一个洗牌下标排列 List<Int>
        if (isShuffle && intLists.isNotEmpty()) {
            val base = itemLists.maxByOrNull { it.size }!!
            val perm = intLists.firstOrNull { it.size == base.size } ?: intLists.first()
            val mapped = perm.mapNotNull { idx -> base.getOrNull(idx)?.let(::itemIdOf) }
            if (mapped.isNotEmpty()) {
                return EffectiveQueueOrder(ids = mapped, isShuffle = true, modeName = modeName)
            }
        }

        // 形态 B：两个曲目列表（原序 + 洗牌序）
        val idLists = itemLists.map { l -> l.mapNotNull { it?.let(::itemIdOf) } }.filter { it.isNotEmpty() }
        if (idLists.isEmpty()) return null

        val chosen = if (isShuffle && idLists.size >= 2) {
            val orig = fallbackOriginalIds?.takeIf { it.isNotEmpty() }
            if (orig != null) {
                // 优先选与原始歌单顺序不同的那份作为宿主洗牌顺序
                idLists.firstOrNull { it != orig } ?: idLists.last()
            } else {
                idLists.last()
            }
        } else {
            idLists.maxByOrNull { it.size }!!
        }
        EffectiveQueueOrder(ids = chosen, isShuffle = isShuffle, modeName = modeName)
    } catch (t: Throwable) {
        null
    }

    @Volatile
    private var lastLoggedMode: String? = null

    /**
     * 读取宿主当前播放模式并映射为 AMLL ExternalPlayback v1 的规范字符串：
     * `sequential` / `repeatAll` / `repeatOne` / `shuffle`。
     */
    fun readPlaybackMode(): String? = try {
        val (ctrl, getter) = controllerCache.resolve()
        val flow = getter.invoke(ctrl) ?: return null
        val state = TrackWatcher.stateFlowValueMethod(flow).invoke(flow) ?: return null
        val enumVal = TrackWatcher.queueStateFields(state).firstNotNullOfOrNull { f ->
            f.isAccessible = true
            runCatching { f.get(state) as? Enum<*> }.getOrNull()
        } ?: return null
        val mapped = when (enumVal.name) {
            "CircleEnd" -> "sequential"
            "Circle" -> "repeatAll"
            "RepeatOne" -> "repeatOne"
            "Random" -> "shuffle"
            else -> {
                val n = enumVal.name.uppercase()
                when {
                    "RANDOM" in n || "SHUFFLE" in n -> "shuffle"
                    "ONE" in n || "SINGLE" in n -> "repeatOne"
                    "END" in n || "SEQ" in n || "ORDER" in n || "ONCE" in n -> "sequential"
                    "CIRCLE" in n || "ALL" in n || "LOOP" in n || "REPEAT" in n -> "repeatAll"
                    else -> null
                }
            }
        }
        val sig = "${enumVal.name}->$mapped"
        if (lastLoggedMode != sig) {
            lastLoggedMode = sig
            Diag.info(TAG, "播放模式同步读取：$sig")
        }
        mapped
    } catch (_: Throwable) {
        null
    }

    /**
     * 切换宿主播放模式。入参为 AMLL ExternalPlayback v1 的模式下标：
     * `0` = `sequential` (CircleEnd)、`1` = `repeatAll` (Circle)、
     * `2` = `repeatOne` (RepeatOne)、`3` = `shuffle` (Random)。
     */
    fun setPlaybackMode(amllModeIndex: Int): Boolean {
        val targetName = when (amllModeIndex) {
            0 -> "CircleEnd"
            1 -> "Circle"
            2 -> "RepeatOne"
            3 -> "Random"
            else -> return false
        }
        return try {
            val (ctrl, getter) = controllerCache.resolve()
            val flow = getter.invoke(ctrl) ?: return false
            val state = TrackWatcher.stateFlowValueMethod(flow).invoke(flow) ?: return false
            val currentEnum = TrackWatcher.queueStateFields(state).firstNotNullOfOrNull { f ->
                f.isAccessible = true
                runCatching { f.get(state) as? Enum<*> }.getOrNull()
            } ?: run {
                Diag.warn(TAG, "切换播放模式失败（$targetName）：队列状态中未找到枚举字段")
                return false
            }
            val enumClass = currentEnum.declaringJavaClass
            val targetEnum = enumClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == targetName }
                ?: run {
                    val names = enumClass.enumConstants?.joinToString(",") { (it as? Enum<*>)?.name ?: "?" }
                    Diag.warn(TAG, "切换播放模式失败（$targetName）：枚举 ${enumClass.name} 中不存在，候选=[$names]")
                    return false
                }
            val candidates = (ctrl.javaClass.methods.asSequence() + ctrl.javaClass.declaredMethods.asSequence())
                .distinct()
                .filter { m -> !m.isSynthetic && !m.isBridge && m.parameterCount == 1 && m.parameterTypes[0] == enumClass }
                .toList()
            val setter = candidates.firstOrNull { it.name.contains("Mode", ignoreCase = true) || it.name.contains("Repeat", ignoreCase = true) }
                ?: candidates.firstOrNull()
                ?: run {
                    Diag.warn(TAG, "切换播放模式失败（$targetName）：PlaybackController 上未找到接收 ${enumClass.simpleName} 的单参方法")
                    return false
                }
            setter.isAccessible = true
            setter.invoke(ctrl, targetEnum)
            Diag.info(TAG, "已切换宿主播放模式：${currentEnum.name} → $targetName（via ${setter.name}）")
            true
        } catch (t: Throwable) {
            Diag.warn(TAG, "切换宿主播放模式失败（$targetName）：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /** 从队列条目里挖出 `PiscesMediaItem` 的 id：先看自己的 toString 模板，再按字段类型往里找。 */
    private fun itemIdOf(entry: Any, depth: Int = 0): String? {
        if (depth > 3) return null
        runCatching { PiscesItemText.find(entry.toString())?.id?.takeIf { it.isNotBlank() } }
            .getOrNull()?.let { return it }
        for (f in entry.javaClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            val v = runCatching { f.get(entry) }.getOrNull() ?: continue
            if (v is String || v is Number || v is Boolean) continue
            itemIdOf(v, depth + 1)?.let { return it }
        }
        return null
    }
}
