package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.MBeanServer
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 真机缺陷 2026-12-12 02:57（用户帧报告：全屏歌词显示《越调·天净沙嘲歌者茶茶》，实际在播《东京不太热》）：
 *
 * ```
 * 02:57:35.380 已撤回（上一首）
 * 02:57:35.885 selectLyrics 双拒绝「东京不太热」← 提交早于 AMLL 1 秒 Snapshot 轮询
 * （rejected 毒标记一次锁死 → 整首不再重试 → AMLL 用它自己搜到的歌词顶上 = 错配）
 * 02:58:49 切下一首才恢复提交
 * ```
 *
 * ## 语义修正（本测试锁定）
 *
 * 旧裁决「拒绝后不重投」防的是 500ms 一轮的轰炸（真机 1.5s 打 8 次），
 * 但把「AMLL 1 秒轮询未跟上的瞬态拒绝」也永久锁死了 —— 一首长歌整段无我方歌词。
 * 新语义：**同一 selection 最多重试 3 次**（与既有空 path 兜底合计 2 次调用一轮，
 * 上限 3 轮 = 最多 6 次上游调用，防轰炸仍在）；每次重试是同一份合法提交，不是身份兜底（R5）。
 * AMLL 端 currentIdentity 为 null 的上游缺陷场景：3 轮过后仍拒绝则放弃，等换曲/新歌词。
 */
class AmllRejectRetryTest {

    private lateinit var server: MBeanServer

    @Volatile
    private var identity: HostIdentity? = null

    private val krc =
        "[1000,2000]<0,500,0>你<500,500,0>好\n" +
            "[3500,1000]<0,500,0>世<500,500,0>界"

    /** 恒拒收器：模拟 AMLL 1 秒轮询未跟上 / currentIdentity 短暂为 null。 */
    private class AlwaysRejectReceiver : SelectableTtmlReceiver {
        var calls = 0
        override fun getProtocolVersion() = 1
        override fun isActive() = true
        override fun submitTtml(trackId: String, audioPath: String, ttml: String, offsetMs: Long) = false
        override fun selectLyrics(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
            calls++
            return false
        }
        override fun clearTtml(trackId: String, audioPath: String) = true
    }

    @BeforeTest
    fun setUp() {
        server = ManagementFactory.getPlatformMBeanServer()
        dropRegistered()
        AmllBridge.close()
        identity = null
        LyricsRegistry.markCurrent("")
        AmllExternalPlayback.reset()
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
        identity = null
        LyricsRegistry.markCurrent("")
    }

    private fun dropRegistered() {
        runCatching { if (server.isRegistered(TTML_NAME)) server.unregisterMBean(TTML_NAME) }
        runCatching { if (server.isRegistered(FOOTER_NAME)) server.unregisterMBean(FOOTER_NAME) }
    }

    private fun install(receiver: SelectableTtmlReceiver) {
        if (server.isRegistered(TTML_NAME)) runCatching { server.unregisterMBean(TTML_NAME) }
        server.registerMBean(StandardMBean<SelectableTtmlReceiver>(receiver, SelectableTtmlReceiver::class.java, false), TTML_NAME)
    }

    @Test
    fun `被拒后同版本内容在窗口内自动重试最多三次`() {
        val rx = AlwaysRejectReceiver()
        install(rx)
        val id = "kugou-RETRY-A"
        identity = HostIdentity(id, "/m/retry.flac")
        AmllBridge.offer(id, krc)

        // 真机场景：AMLL 1 秒轮询未跟上 → 第一轮被拒；下一轮（500ms 后）应自动重试，
        // 同一份内容最多尝试 3 次（3 轮 × 每轮至多 2 次 path 变体 = 上限 6 次调用）。
        // 旧实现：1 次被拒即锁死（calls 停在 1-2），后续轮次静默。
        Thread.sleep(2500)
        assertTrue(
            rx.calls >= 3,
            "被拒后必须自动重试（≥3 次尝试，含 path 变体），实际 ${rx.calls} 次——旧实现一次锁死整首无歌词",
        )
        // 防轰炸上限：3 轮重试后停止（每轮最多 2 次 path 变体 + 3 轮 ≈ ≤8 次）
        Thread.sleep(1500)
        assertTrue(rx.calls <= 8, "重试必须有上限（防轰炸），实际 ${rx.calls} 次")
    }

    @Test
    fun `AMLL 恢复接受后重试立即成功`() {
        // 先恒拒，模拟「轮询没跟上」；AMLL 就绪（快照跟上）后，下一轮重试应提交成功
        val rx = FlippableReceiver()
        install(rx)
        val id = "kugou-RETRY-B"
        identity = HostIdentity(id, "/m/b.flac")
        AmllBridge.offer(id, krc)

        // 等到确实被拒过一轮再让 AMLL「就绪」。以前这里是写死的 sleep(1200ms)：worker 的
        // 500ms 节拍从 configure 起算，冷启动时注册 MBean 慢一点，三轮重试预算就可能在这
        // 1.2 秒里全部用完 —— 那时再就绪也没有重试可用，用例时快时慢（2026-12-12 全量首跑失败）。
        await("第一轮被拒") { rx.rejectedCalls >= 2 }
        assertTrue(
            rx.rejectedCalls < 2 * AmllBridge.MAX_REJECT_RETRIES,
            "放行之前重试预算不该用完（每轮至多 2 次调用），实际被拒 ${rx.rejectedCalls} 次",
        )

        // AMLL 就绪
        rx.accept = true
        await("恢复后的重试提交成功") { rx.acceptedCalls >= 1 }
    }

    /** 轮询等到 [what] 成立（worker 500ms 一轮，留足余量）；超时即失败。 */
    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 6_000L
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "等待超时：$what")
            Thread.sleep(20)
        }
    }

    /**
     * 可切换的接收器：先恒拒收，[accept] 置 true 之后接受 —— 模拟 AMLL 的 1 秒轮询跟上、
     * currentIdentity 不再是 null。同一个 MBean 实例，不靠重装换行为。
     */
    private class FlippableReceiver : SelectableTtmlReceiver {
        @Volatile
        var accept = false

        /** 被拒的调用次数。 */
        @Volatile
        var rejectedCalls = 0

        /** 被接受的调用次数。 */
        @Volatile
        var acceptedCalls = 0

        override fun getProtocolVersion() = 1
        override fun isActive() = true
        override fun submitTtml(trackId: String, audioPath: String, ttml: String, offsetMs: Long) = false
        override fun selectLyrics(trackId: String, audioPath: String, ttml: String, offsetMs: Long): Boolean {
            if (!accept) {
                rejectedCalls++
                return false
            }
            acceptedCalls++
            return true
        }
        override fun clearTtml(trackId: String, audioPath: String) = true
    }

    private companion object {
        val TTML_NAME: javax.management.ObjectName =
            javax.management.ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: javax.management.ObjectName =
            javax.management.ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }
}
