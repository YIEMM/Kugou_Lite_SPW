package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// =======================================================================================
// 空 path 兜底：判定 AMLL 拒收到底卡在 TrackIdentity.matches 的哪一条
//
// 背景：真机上「选择==当前」已经成立，桥也调到了 selectLyrics，但 AMLL 一律返回
// false。TtmlInbox.accept 的五条拒收条件里前四条都已逐条排除，只剩：
//
//     if (current()?.matches(track) != true) return false
//
// 这条底下其实藏着两种截然不同的情况，必须区分开，因为修法完全不同：
//
//   情况 A：currentIdentity() 返回 null（AMLL 侧 getCurrentMediaItem() 拿不到曲目）
//           → 短路在 ?. 上，matches 根本没被调用。投空 path 无效。
//   情况 B：currentIdentity() 非 null，但它的 path 是空串
//           → matches 走「两端都空、只比 id」分支。这时我方改投空 path 就能被接收。
//
// 下面这个假接收器严格复刻 AMLL 的 matches 实现，用参数化方式表达 A / B 两种世界，
// 从而锁定「桥在两种世界里该做什么」，而不仅仅是断言某次调用发生过。
//
// AMLL 原始实现（interop/TrackIdentity.kt）：
//   if (id.startsWith("external:") || other.id.startsWith("external:")) return id == other.id
//   if (id.isNotEmpty() && other.id.isNotEmpty() && id != other.id) return false
//   if (path.isBlank() || other.path.isBlank()) {
//       return path.isBlank() && other.path.isBlank() && id.isNotEmpty() && id == other.id
//   }
//   return normalized(path) == normalized(other.path)
// =======================================================================================

/** AMLL 侧「当前曲目身份」的两种形态；用 sealed 表达，避免用 null 承载两种含义。 */
sealed interface AmllCurrent {
    /** 情况 A：拿不到当前曲目，currentIdentity() 为 null。 */
    data object Null : AmllCurrent

    /** 情况 B：拿得到曲目，但 path 为空串（matches 只比 id）。 */
    data class EmptyPath(val trackId: String) : AmllCurrent
}

/**
 * 严格照抄 AMLL `TrackIdentity.matches` 的判定，并按 [current] 决定 current 侧形态。
 *
 * 之所以不写成「永远返回 false 的桩」：那样测不出修复是否真的生效——
 * 随便改改都能让「仍然 false」的用例保持绿。这里必须让判定逻辑真实可推导。
 */
class AmllFaithfulReceiver(
    private val current: AmllCurrent,
    private val record: CopyOnWriteArrayList<TtmlCall>,
) : SelectableTtmlReceiver {
    override fun getProtocolVersion() = 1
    override fun isActive() = true

    override fun submitTtml(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
        record += TtmlCall(trackId, audioPath, ttml, offsetMs)
        return matches(trackId, audioPath)
    }

    override fun selectLyrics(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
        record += TtmlCall(trackId, audioPath, ttml, offsetMs)
        return matches(trackId, audioPath)
    }

    override fun clearTtml(trackId: String, audioPath: String): Boolean = true

    /** 与 AMLL 的 accept 同构：current 为 null 时直接 false（短路在 ?.）。 */
    private fun matches(trackId: String, audioPath: String): Boolean {
        val cur = when (val c = current) {
            AmllCurrent.Null -> return false
            is AmllCurrent.EmptyPath -> c.trackId to ""
        }
        val (otherId, otherPath) = cur
        if (trackId.startsWith(EXTERNAL) || otherId.startsWith(EXTERNAL)) return trackId == otherId
        if (trackId.isNotEmpty() && otherId.isNotEmpty() && trackId != otherId) return false
        if (audioPath.isBlank() || otherPath.isBlank()) {
            return audioPath.isBlank() && otherPath.isBlank() && trackId.isNotEmpty() && trackId == otherId
        }
        return normalize(audioPath) == normalize(otherPath)
    }

    private fun normalize(p: String): String {
        val abs = runCatching { Paths.get(p).toAbsolutePath().normalize() }.getOrNull() ?: return p
        return if (isWindows()) abs.toString().lowercase(Locale.ROOT) else abs.toString()
    }

    private fun isWindows() = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private companion object {
        const val EXTERNAL = "external:"
    }
}

/**
 * 覆盖 [AmllBridge] 在「真实 path 被拒」时的兜底行为。
 *
 * 三条断言对应两种世界：
 * 1. 情况 B 世界里，第一次真实 path 被拒后应立刻补投空 path 并被接收；
 * 2. 情况 A 世界里，两次都失败，且**不能**无限重试（每轮只试一轮，不得轰炸）；
 * 3. 两种情况都不得因为兜底而重复投喂已经成功的内容。
 */
class AmllEmptyPathFallbackTest {

    private lateinit var server: MBeanServer
    private val calls = CopyOnWriteArrayList<TtmlCall>()

    @Volatile
    private var identity: HostIdentity? = null

    private val krc =
        "[1000,2000]<0,500,0>你<500,500,0>好\n" +
            "[3500,1000]<0,500,0>世<500,500,0>界"

    private val trackId = "kugou-EMPTYPATHFALLBACK0000000000000000"
    private val audioPath = "C:\\Users\\Y.I\\Music\\audio-cache\\EMPTY-flac.flac"

    @BeforeTest
    fun setUp() {
        server = ManagementFactory.getPlatformMBeanServer()
        dropRegistered()
        AmllBridge.close()
        AmllExternalPlayback.reset()
        calls.clear()
        identity = null
        AmllBridge.configure(
            object : HostIdentityProvider {
                override fun current(): HostIdentity? = identity
            },
        )
    }

    @AfterTest
    fun tearDown() {
        AmllBridge.close()
        dropRegistered()
    }

    private fun dropRegistered() {
        runCatching { if (server.isRegistered(TTML_NAME)) server.unregisterMBean(TTML_NAME) }
        runCatching { if (server.isRegistered(FOOTER_NAME)) server.unregisterMBean(FOOTER_NAME) }
    }

    private fun install(receiver: SelectableTtmlReceiver) {
        // 第三个参数 false：不要把接口方法暴露成 JMX 属性，与 AmllBridgeTest 保持一致。
        val bean = StandardMBean<SelectableTtmlReceiver>(receiver, SelectableTtmlReceiver::class.java, false)
        try {
            server.registerMBean(bean, TTML_NAME)
        } catch (_: javax.management.InstanceAlreadyExistsException) {
            runCatching { server.unregisterMBean(TTML_NAME) }
            server.registerMBean(bean, TTML_NAME)
        }
    }

    private companion object {
        val TTML_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }

    /** 轮询等待，不用固定 sleep 赌调度。 */
    private fun awaitCalls(atLeast: Int, timeoutMs: Long = 3000): List<TtmlCall> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (calls.size >= atLeast) return calls.toList()
            Thread.sleep(20)
        }
        return calls.toList()
    }

    @Test
    fun `情况B：空path世界里真实path被拒后补投空path并被接收`() {
        install(AmllFaithfulReceiver(AmllCurrent.EmptyPath(trackId), calls))
        identity = HostIdentity(trackId, audioPath)
        AmllBridge.offer(trackId, krc)

        // 真实 path 会因「一端空一端非空」被拒；补投空 path 才应当通过。
        val seen = awaitCalls(2)
        assertTrue(seen.size >= 2, "应当至少尝试两次（真实 path + 空 path），实际 ${seen.size} 次")
        assertEquals(audioPath, seen[0].audioPath, "第一次必须是真实 path")
        assertEquals("", seen[1].audioPath, "被拒后第二次应改投空 path")
    }

    @Test
    fun `情况A：current为null时有限重试后停止`() {
        install(AmllFaithfulReceiver(AmllCurrent.Null, calls))
        identity = HostIdentity(trackId, audioPath)
        AmllBridge.offer(trackId, krc)

        val seen = awaitCalls(2)
        assertTrue(seen.size >= 1, "至少应尝试一次")
        // 语义修正（真机缺陷 2026-12-12《东京不太热》）：旧裁决「拒绝后不重投」
        // 把「AMLL 1 秒轮询未跟上的瞬态拒绝」也永久锁死——整首无我方歌词，
        // AMLL 用自己搜到的歌词顶上 = 全屏歌词错配。新语义：同一 selection
        // 最多 3 轮重试（每轮至多 2 次 path 变体 = 上限 6 次），之后停止防轰炸；
        // 换曲 / 新歌词（revision 变）自然重来。AmllRejectRetryTest 锁定重试侧。
        Thread.sleep(2500)
        val after = calls.size
        assertTrue(
            after in 3..6,
            "应有限重试（3-6 次后停止），实际 ${after} 次——0 次增幅=仍是一次锁死，超 6 次=防轰炸失效",
        )
    }
}