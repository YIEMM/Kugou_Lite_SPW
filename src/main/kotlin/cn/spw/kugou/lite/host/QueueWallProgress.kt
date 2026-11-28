package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag

/**
 * 队列拼贴墙（G18）的只读进度与播放态采样。
 *
 * ## 为什么独立成类而不是复用 TrackWatcher 的采样
 *
 * TrackWatcher 的 Pisces 采样（B-2）服务于 AMLL 外部源快照，采样值写进它
 * 自己的 @Volatile 状态并在切歌时重置（lastSeenPositionMs/engineDurationMs）。
 * 拼贴墙只需要「此刻 position/duration/isPlaying」的瞬时读数，混用会把
 * 两条链路的冷却与基准互相污染。所以这里按同一套反射特征（R18-R22）
 * 另起一份**只读**采样：句柄按类缓存（R21），失败一次性记日志并降级
 * 返回 null（R22），UI 侧拿 null 就隐藏进度条，绝不猜。
 *
 * ## 反射目标（均经 javap/源码证实未混淆）
 *
 * - `PlaybackMonitor.INSTANCE.getLyricsTime(): StateFlow<Long>` —— 歌词轴位置
 * - `PlaybackController.INSTANCE.getPlaybackSpeed(): float` —— 速度（>0 视作播放中）；
 *   TrackStartPolicy 真机审计确认 `play()/pause()` 在同一单例上
 * - `PiscesMediaMonitor.getProgress().value` —— 引擎层 (position, duration)（B-2 同款特征探测，
 *   toString 模板 "Progress(position=…, duration=…)"）
 */
object QueueWallProgress {

    private const val TAG = "queuewall"

    /** StateFlow.getValue 句柄（按实现类缓存，同 TrackWatcher.stateFlowValueMethod 的判等失效）。 */
    @Volatile
    private var flowValueClass: Class<*>? = null

    @Volatile
    private var flowValueMethod: java.lang.reflect.Method? = null

    /** 失败只报一次，防 500ms 轮询刷屏（R22）。 */
    @Volatile
    private var positionReported = false

    @Volatile
    private var playingReported = false

    private fun stateFlowValue(flow: Any): java.lang.reflect.Method {
        val cls = flow.javaClass
        val cached = flowValueMethod
        if (cached != null && flowValueClass === cls) return cached
        val found = cls.getMethod("getValue")
        found.isAccessible = true
        flowValueClass = cls
        flowValueMethod = found
        return found
    }

    /** PlaybackMonitor 单例 + getLyricsTime 句柄缓存（实例判等失效，R21）。 */
    private val monitorCache = SingletonMethodCache(
        className = "com.xuncorp.voxzen.service.PlaybackMonitor",
        instanceFieldName = "INSTANCE",
        methodName = "getLyricsTime",
        loader = QueueWallProgress::class.java.classLoader,
    )

    /** PlaybackController 单例 + getPlaybackSpeed 句柄缓存。 */
    private val speedCache = SingletonMethodCache(
        className = "com.xuncorp.voxzen.service.PlaybackController",
        instanceFieldName = "INSTANCE",
        methodName = "getPlaybackSpeed",
        loader = QueueWallProgress::class.java.classLoader,
    )

    /** PlaybackController 的 prepare/play 句柄（展开卡播放/暂停键用，与 PlaybackBridge 同一目标）。 */
    @Volatile
    private var pauseMethod: java.lang.reflect.Method? = null

    @Volatile
    private var playMethod: java.lang.reflect.Method? = null

    @Volatile
    private var transportLookupDone = false

    /**
     * 当前播放位置（毫秒）；优先引擎层 Progress.position，降级歌词轴。
     * 读不到返回 null（UI 隐藏进度条，不猜 0）。
     */
    fun positionMs(): Long? = try {
        // 引擎层优先（B-2 同款特征探测复用 TrackWatcher 的私有实现不可行——包私有，
        // 这里独立走一遍同样的判据：返回 StateFlow 且 value.toString 以 Progress( 开头）
        readPiscesPosition() ?: run {
            val (monitor, method) = monitorCache.resolve()
            val flow = method.invoke(monitor) ?: return@run null
            (stateFlowValue(flow).invoke(flow) as? Long)?.coerceAtLeast(0)
        }
    } catch (t: Throwable) {
        if (!positionReported) {
            positionReported = true
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "读取播放位置失败（拼贴墙进度条隐藏）：${cause.javaClass.simpleName}: ${cause.message}")
        }
        null
    }

    /**
     * 引擎总时长（毫秒）；读不到返回 null。与 [positionMs] 同源（Progress.duration）。
     */
    fun durationMs(): Long? {
        val p = readPiscesPair() ?: return null
        return p.second.takeIf { it > 0 }
    }

    /** 位置 + 时长一次取回（避免两次反射），无引擎层时 (position, null)。 */
    fun positionAndDuration(): Pair<Long, Long?>? {
        readPiscesPair()?.let { (pos, dur) -> return pos to dur.takeIf { it > 0 } }
        val pos = positionMs() ?: return null
        return pos to null
    }

    /**
     * 是否正在播放：按速度 > 0 判定（与 TrackWatcher.feedListenReporter 的
     * 「位置推进即播放」语义一致，但这里是瞬时读数）。
     * 读不到返回 null（UI 显示中性图标，不猜状态）。
     */
    fun isPlaying(): Boolean? = try {
        val (ctrl, method) = speedCache.resolve()
        val speed = method.invoke(ctrl) as? Float
        speed?.takeIf { it.isFinite() }?.let { it > 0f }
    } catch (t: Throwable) {
        if (!playingReported) {
            playingReported = true
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "读取播放速度失败（拼贴墙按钮显示中性态）：${cause.javaClass.simpleName}")
        }
        null
    }

    /**
     * 播放/暂停切换（展开卡内的播放键）。
     *
     * 直接用 PlaybackController 的 pause()/play()（与 PlaybackBridge 缓存的是同一批
     * 未混淆方法；这里独立解析一份，避免触碰桥的控制器生命周期字段）。
     * 正在播 → pause；已暂停 → play。判定用 [isPlaying]，读不到时按「暂停 → play」处理。
     *
     * @return true = 已发出指令；false = 反射不可用（按钮降级隐藏）
     */
    fun togglePlayPause(): Boolean = try {
        if (!transportLookupDone) lookupTransport()
        val ctrl = speedCache.resolve().first
        val playing = isPlaying() ?: false
        if (playing) pauseMethod!!.invoke(ctrl) else playMethod!!.invoke(ctrl)
        true
    } catch (t: Throwable) {
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        Diag.warn(TAG, "播放/暂停指令失败：${cause.javaClass.simpleName}: ${cause.message}")
        false
    }

    /** 一次性解析 pause/play 句柄（未混淆方法名，R18/R20）。 */
    private fun lookupTransport() {
        val cls = Class.forName("com.xuncorp.voxzen.service.PlaybackController", true, QueueWallProgress::class.java.classLoader)
        pauseMethod = cls.getMethod("pause").apply { isAccessible = true }
        playMethod = cls.getMethod("play").apply { isAccessible = true }
        transportLookupDone = true
    }

    // ------------------------------------------------ 引擎层 Progress（B-2 同款特征）

    /** PiscesMediaMonitor 的 (字段, 方法) 句柄，一次解析缓存。 */
    @Volatile
    private var piscesHandle: Pair<java.lang.reflect.Field, java.lang.reflect.Method>? = null

    @Volatile
    private var piscesFailed = false

    /** 读 Progress 的 position 字段（毫秒）；特征不符/宿主不可用返回 null。 */
    private fun readPiscesPosition(): Long? = readPiscesPair()?.first

    /**
     * 读 Progress 的 (position, duration)。
     *
     * 判据与 TrackWatcher.readPiscesProgress 一致（R20）：类前缀 com.xuncorp.pisces.、
     * 简单名含 PiscesMediaMonitor、无参方法返回 StateFlow 且 value 的 toString
     * 以 "Progress(" 开头；long 字段按「变化=position、恒定=duration」需要双采样，
     * 这里是**单次读数**，改按字段语义排序：值较小者视作 position（进度总在总长之内）。
     */
    private fun readPiscesPair(): Pair<Long, Long>? {
        if (piscesFailed) return null
        return try {
            val (field, method) = piscesHandle ?: findPisces().also {
                if (it == null) {
                    piscesFailed = true
                    Diag.info(TAG, "Pisces 引擎层不可用（拼贴墙进度走歌词轴）")
                }
            } ?: return null
            piscesHandle = field to method
            val monitor = field.get(null) ?: return null
            val flow = method.invoke(monitor) ?: return null
            val progress = stateFlowValue(flow).invoke(flow) ?: return null
            val longs = progress.javaClass.declaredFields
                .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Long::class.javaPrimitiveType }
                .map { f ->
                    f.isAccessible = true
                    (f.get(progress) as? Long) ?: 0L
                }
            when (longs.size) {
                2 -> {
                    val a = longs[0]; val b = longs[1]
                    // duration ≥ position 恒成立；取较大者为 duration
                    if (a >= b) b to a else a to b
                }
                else -> null
            }
        } catch (t: Throwable) {
            piscesFailed = true
            null
        }
    }

    /** 特征探测 PiscesMediaMonitor（判据注释见 [readPiscesPair]）。 */
    private fun findPisces(): Pair<java.lang.reflect.Field, java.lang.reflect.Method>? = runCatching {
        val loader = QueueWallProgress::class.java.classLoader
        val cls = listOf(
            "com.xuncorp.pisces.PiscesMediaMonitor",
            "com.xuncorp.pisces.core.PiscesMediaMonitor",
            "com.xuncorp.pisces.service.PiscesMediaMonitor",
        ).firstNotNullOfOrNull { fqn -> runCatching { loader.loadClass(fqn) }.getOrNull() } ?: return null
        val instField = cls.declaredFields.firstOrNull { f ->
            java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == cls
        } ?: return null
        val method = cls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 0 && runCatching {
                m.isAccessible = true
                val flow = m.invoke(instField.get(null)) ?: return@runCatching false
                val v = stateFlowValue(flow).invoke(flow) ?: return@runCatching false
                v.toString().startsWith("Progress(")
            }.getOrDefault(false)
        } ?: return null
        instField.isAccessible = true
        method.isAccessible = true
        instField to method
    }.getOrNull()
}
