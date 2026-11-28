package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import javax.management.openmbean.CompositeData
import javax.management.openmbean.CompositeDataSupport
import javax.management.openmbean.CompositeType
import javax.management.openmbean.OpenType
import javax.management.openmbean.SimpleType

/**
 * 把本插件的播放状态以 AMLL「External Playback」协议推送出去。
 *
 * ## 为什么需要这个东西
 *
 * 真机实测（5 次点歌，kugou-lite.log 实证）：AMLL 对每一次 selectLyrics 都返回 false，
 * 且改投空 path 也一样拒：
 *
 *     AMLL 拒绝真实 path 与空 path（selectLyrics）：id=kugou-347B...（两条都拒）
 *
 * 根因不在 TTML、不在 path 比较，而在 AMLL 取不到「当前曲目」：它调
 * WorkshopApi.playback.getCurrentMediaItem()，而该 API 在 PF4J 插件环境里返回 null，
 * 于是 TtmlInbox.accept 里 current()?.matches(track) != true 恒成立 —— 直接拒收。
 *
 * AMLL 作者留了正规后门：ExternalPlaybackClient 每轮扫描
 *
 *     dev.gaboron.spw:type=ExternalPlayback,version=1,*
 *
 * 读 ProtocolVersion 与 Snapshot。只要有人注册这个 MBean 并推状态，
 * AmllRuntime 里 externalTrack 就非空，它会**优先用我们推的曲目**，
 * 完全绕开那条返回 null 的宿主 API。
 *
 * ## 身份对齐的关键
 *
 * AMLL 在外部模式下算出的身份是 TrackIdentity(trackId, "") —— path 恒为空。
 * 而 TrackIdentity.matches 的规则是「两端 path 都为空 → 只比 id」。
 * 因此只要我们提交 TTML 时用的 trackId 与 computeTrackId 算出的值一致，就能精确匹配。
 *
 * ## 协议要点（读 AMLL 源码反推，官方文档未随包分发）
 *
 * - ProtocolVersion 必须是 1，否则整条来源被忽略；
 * - Snapshot 是 CompositeData，缺字段会被当成空值处理；
 * - provider / sessionId / uri 任一为空 → AMLL 直接丢弃整个快照；
 * - updatedAtNanos 与当前时间差超过 15 秒 → 视为过期丢弃（所以要持续推）。
 */
internal object AmllExternalPlayback {

    private const val TAG = "amll-ext"

    /** provider 名；同时用于 ObjectName 的 key，必须唯一且稳定。 */
    const val PROVIDER = "cn.spw.kugou.lite"

    private val server: MBeanServer get() = ManagementFactory.getPlatformMBeanServer()

    private val name: ObjectName by lazy {
        ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=$PROVIDER")
    }

    private val trackRevision = AtomicLong(0)
    private val revision = AtomicLong(0)

    @Volatile
    private var registered = false

    /**
     * 总开关（对应设置项「AMLL适配」）。
     *
     * ## 为什么门闩必须落在本对象内部
     *
     * 本对象的注册入口不止「插件启动」一处：publish() 内部会 start()，而
     * [LyricsRegistry] 每次切歌都会调 publish。也就是说「不再注册」不能只靠
     * 调用方自觉 —— 用户关掉「AMLL适配」后，若外部只调 close()，下一次切歌
     * publish 又会把 MBean 挂回来，AMLL 立刻退回外部播放模式（用户反馈过：
     * 歌词能显示，但封面 / 进度 / 播放控制 / 播放列表全异常）。
     *
     * 所以关闸放在这里，start() 与 publish() 两个入口都要检查。
     *
     * ## 为什么 close() 不改它
     *
     * close() 只负责注销（插件卸载也会调它），「用户是否允许接线」是另一件事；
     * 混在一起会让 close() 意外把开关永久关死，下次 publish 再也救不回来。
     */
    @Volatile
    private var enabled = true

    /** 当前曲目快照；null 表示没在播，此时 active=false。 */
    @Volatile
    private var current: Track? = null

    private data class Track(
        val uri: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val positionMs: Long,
        val playing: Boolean,
        val activatedAtNanos: Long,
    )

    /** sessionId：进程内稳定即可（AMLL 只要求非空且一致）。 */
    private val sessionId: String by lazy { "kugou-lite-${ProcessHandle.current().pid()}" }

    /** 注册 MBean。重复调用安全；失败只记日志，绝不影响宿主。 */
    fun start() {
        // 总开关关着就绝不注册：publish() 也会走到这里，所以这道检查是
        // 「关闭后一次都不再注册」的最后一道闸。
        if (!enabled) return
        // 不能只信 registered 标志：MBean 可能被外部（或测试 tearDown）注销，
        // 此时标志仍为 true，会导致后续永远注册不上且不自知。
        if (registered && runCatching { server.isRegistered(name) }.getOrDefault(false)) return
        try {
            val bean = StandardMBean(Receiver(), ExternalPlaybackMBean::class.java, false)
            if (server.isRegistered(name)) server.unregisterMBean(name)
            server.registerMBean(bean, name)
            registered = true
            Diag.debug(TAG, "外部播放源已注册：${name.canonicalName}")
            // 注册后复核一次：setEnabled(false) 若恰好在这期间插进来，它的
            // close() 跑在 registerMBean 之前（那时我们还没挂上），注销不到我们。
            // 不补这一刀，漏网的 MBean 会让 AMLL 一直停在外部播放模式。
            if (!enabled) close()
        } catch (e: Exception) {
            // 注册失败绝不影响宿主：只是 AMLL 那边继续走它原来的（会失败）路径。
            Diag.debug(TAG, "注册外部播放源失败（忽略）：${e.message}")
        }
    }

    /** 推送当前曲目。同一首歌只更新进度；换歌才抬 trackRevision。 */
    fun publish(
        trackId: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        positionMs: Long,
        playing: Boolean,
    ) {
        if (trackId.isBlank()) return
        // 总开关关着，连快照都不更新：留着 current 会让 currentExternalTrackId()
        // 依旧返回外部身份，AmllBridge 提交 TTML 时就会用 external 形态 ——
        // 而 AMLL 那边并没有这条外部曲目，提交必然被拒（等于把歌词也一起废掉）。
        if (!enabled) return
        start()
        val previous = current
        // 换歌才抬 trackRevision：AMLL 靠它判断「是否同一首」，
        // 每次进度更新都抬会让它把同一首歌当成新歌反复重载歌词。
        if (previous?.uri != trackId) {
            trackRevision.incrementAndGet()
            current = Track(
                uri = trackId, title = title, artist = artist, album = album,
                durationMs = durationMs.coerceAtLeast(0), positionMs = positionMs.coerceAtLeast(0),
                playing = playing, activatedAtNanos = System.nanoTime(),
            )
        } else {
            current = previous.copy(
                title = title, artist = artist, album = album,
                durationMs = durationMs.coerceAtLeast(0), positionMs = positionMs.coerceAtLeast(0),
                playing = playing,
            )
        }
        revision.incrementAndGet()
    }

    /** 停止推送（没在播 / 插件卸载）。AMLL 会退回宿主原生曲目。 */
    fun clear() {
        current = null
        revision.incrementAndGet()
    }

    /**
     * 清空当前曲目与计数器（不注销 MBean）。
     *
     * 给测试做隔离用：这是个进程级单例，若不显式清理，一个测试类推送的曲目
     * 会污染另一个测试类对「提交身份」的断言。
     *
     * 同时把总开关复位为 true：同样是进程级单例，某个用例关掉开关后若不还原，
     * 后面所有测试类的 publish/start 都会静默失效，排查起来极费劲。
     */
    internal fun reset() {
        enabled = true
        current = null
        trackRevision.set(0)
        revision.set(0)
    }

    /**
     * 设置总开关（对应设置页「AMLL适配」）。
     *
     * - false：立即关闸，并把已注册的 MBean 注销掉，让 AMLL 退回原生界面；
     *   用户反馈过只关桥不注销时的副作用 —— 歌词能显示了，但封面 / 进度 /
     *   播放控制 / 播放列表全都被外部播放源接管而异常。
     * - true：只放开闸门，**不**在这里注册 —— 注册留给下一次 publish
     *   （有曲目要推时才该占住 AMLL 的外部播放位置），避免插件刚启动、
     *   还没播任何歌就抢走 AMLL 的界面控制权。
     *
     * close() 内部不改 enabled，所以「关 → 开」不会被粘死。
     */
    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) close()
        Diag.info(TAG, "AMLL 外部播放源已${if (value) "启用（等下次推送时注册）" else "停用并注销"}")
    }

    /** 注销 MBean。插件卸载 / 关闭「AMLL适配」时调用，避免留下悬空来源。 */
    fun close() {
        current = null
        runCatching { if (server.isRegistered(name)) server.unregisterMBean(name) }
        registered = false
    }

    /**
     * 按 AMLL 的算法算出 external trackId：
     *
     *     "external:" + [endpoint, provider, sessionId, trackRevision, uri]
     *                  .joinToString("") { "${it.length}:$it" }
     *
     * 必须逐字符一致 —— 这是我们提交 TTML 时该用的 trackId。
     */
    fun computeTrackId(
        endpoint: String,
        provider: String,
        sessionId: String,
        trackRevision: Long,
        uri: String,
    ): String {
        val parts = listOf(endpoint, provider, sessionId, trackRevision.toString(), uri)
        return "external:" + parts.joinToString("") { "${it.length}:$it" }
    }

    /** 当前推送的原始 trackId（如 kugou-xxx）；未推送时为 null。 */
    fun currentUri(): String? = current?.uri

    /** 当前该用的 external trackId；未推送曲目时为 null。 */
    fun currentExternalTrackId(): String? {
        val track = current ?: return null
        return computeTrackId(
            endpoint = name.canonicalName,
            provider = PROVIDER,
            sessionId = sessionId,
            trackRevision = trackRevision.get(),
            uri = track.uri,
        )
    }

    private val SNAPSHOT_KEYS = arrayOf(
        "active", "provider", "sessionId", "revision", "trackRevision",
        "uri", "title", "artist", "album", "coverUrl",
        "durationMs", "positionMs", "sampledAtNanos", "playing",
        "activatedAtNanos", "updatedAtNanos", "volumePercent", "playbackSpeed",
    )

    private val SNAPSHOT_TYPES: Array<OpenType<*>> = arrayOf(
        SimpleType.BOOLEAN, SimpleType.STRING, SimpleType.STRING, SimpleType.LONG, SimpleType.LONG,
        SimpleType.STRING, SimpleType.STRING, SimpleType.STRING, SimpleType.STRING, SimpleType.STRING,
        SimpleType.LONG, SimpleType.LONG, SimpleType.LONG, SimpleType.BOOLEAN,
        SimpleType.LONG, SimpleType.LONG, SimpleType.INTEGER, SimpleType.DOUBLE,
    )

    private val snapshotType: CompositeType by lazy {
        try {
            CompositeType("ExternalPlaybackSnapshot", "Kugou Lite 外部播放快照", SNAPSHOT_KEYS, SNAPSHOT_KEYS, SNAPSHOT_TYPES)
        } catch (_: Exception) {
            // 平台 MBeanServer 上同结构类型可能已被注册（重复 start / 并发）——
            // 复用它，否则每轮都会抛。
            server.getMBeanInfo(name).attributes // 触发一次读取，失败则抛给上层
            CompositeType("ExternalPlaybackSnapshot", "Kugou Lite 外部播放快照", SNAPSHOT_KEYS, SNAPSHOT_KEYS, SNAPSHOT_TYPES)
        }
    }

    /** 构造 AMLL 能解析的 Snapshot。字段名必须与 ExternalPlaybackClient 读的一致。 */
    private fun snapshotData(): CompositeData {
        val track = current
        val values = arrayOf<Any?>(
            track != null,                  // active
            PROVIDER,                       // provider
            sessionId,                      // sessionId
            revision.get(),                 // revision
            trackRevision.get(),            // trackRevision
            track?.uri ?: "",               // uri
            track?.title ?: "",             // title
            track?.artist ?: "",            // artist
            track?.album ?: "",             // album
            "",                             // coverUrl
            track?.durationMs ?: 0L,        // durationMs
            track?.positionMs ?: 0L,        // positionMs
            System.nanoTime(),              // sampledAtNanos
            track?.playing ?: false,        // playing
            track?.activatedAtNanos ?: 0L,  // activatedAtNanos
            System.nanoTime(),              // updatedAtNanos（>15s 丢弃）
            100,                            // volumePercent
            1.0,                            // playbackSpeed
        )
        return CompositeDataSupport(snapshotType, SNAPSHOT_KEYS, values)
    }

    /**
     * MBean 接口。
     *
     * 除了两个只读属性，还必须提供 seekTo —— 否则 AMLL 会把播放跳转当成
     * 「外部音源未接受跳转」直接报错（真机截图确认）。原因见 AmllRuntime.seekCurrent：
     *
     *     val track = externalTrack
     *     if (track == null) WorkshopApi.playback.seekTo(target)   // 宿主自己跳
     *     else check(external.seek(track, target))                // 转给外部源
     *
     * 一旦我们注册了这个 MBean，externalTrack 就非空，AMLL 不再自己跳，
     * 而是调我们的 seekTo；不实现就必然抛异常。所以我们把它转回宿主。
     */
    interface ExternalPlaybackMBean {
        fun getProtocolVersion(): Int
        fun getSnapshot(): CompositeData

        /** AMLL 优先用这个签名（SEEK_SIGNATURE = [String, long]）。 */
        fun seekTo(uri: String, positionMs: Long): Boolean
    }

    private class Receiver : ExternalPlaybackMBean {
        override fun getProtocolVersion(): Int = 1
        override fun getSnapshot(): CompositeData = snapshotData()

        override fun seekTo(uri: String, positionMs: Long): Boolean = runCatching {
            // 只接受「当前正在推的那首」：AMLL 可能因为时序错位把上一首的跳转发过来，
            // 盲目跳到别的曲目位置会打断用户正在听的歌。
            if (uri != current?.uri) return false
            WorkshopApi.playback.seekTo(positionMs.coerceAtLeast(0))
            true
        }.getOrElse {
            Diag.debug(TAG, "转发跳转失败（忽略）：${it.message}")
            false
        }
    }
}

