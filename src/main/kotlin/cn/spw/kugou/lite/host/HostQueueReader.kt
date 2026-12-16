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

    /** 宿主队列里每一项的 id（按队列顺序）；读不到返回 null。 */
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
