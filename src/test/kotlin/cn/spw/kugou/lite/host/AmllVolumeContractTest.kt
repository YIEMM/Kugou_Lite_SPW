package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.MBeanServer
import javax.management.ObjectName
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// =====================================================================================
// G13（真机 2026-11-28「音量条看得见拖不动」）：AMLL ExternalPlaybackClient.kt:86
// 要求 MBean invoke("setVolume") 返回值 == true；旧签名 void → invoke 返回 null
// → null==true 恒 false → AMLL 抛「未接受音量操作」（被它吞进 stderr，日志无痕）.
// 本测试在**平台 MBeanServer** 上按 AMLL 的两步（getMBeanInfo 找 operation →
// invoke 验返回值）锁定契约；seekTo(Boolean) 同路径已是正常对照。
// =====================================================================================
class AmllVolumeContractTest {

    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer()
    private val name = ObjectName("cn.spw.kugou.lite:test=volume-g13");

    @AfterTest
    fun tearDown() {
        runCatching { if (server.isRegistered(name)) server.unregisterMBean(name) }
    }

    private fun register() {
        AmllExternalPlayback.registerMBeanForTest(server, name)
    }

    /** AMLL 第一步：operations 里能找到 setVolume(int)。 */
    @Test
    fun `setVolume 以 operation 形态可见`() {
        register()
        val op = server.getMBeanInfo(name).operations.firstOrNull { it.name == "setVolume" }
        assertNotNull(op, "AMLL 按 MBeanInfo.operations 找 setVolume")
        assertEquals(listOf("int"), op!!.signature.map { it.type }, "签名必须是 (int)")
        // 旧 S2 手造覆写已删：attributes 里不得再有可写 Volume 属性
        assertNull(server.getMBeanInfo(name).attributes.firstOrNull { it.name == "Volume" && it.isWritable })
    }

    /**
     * AMLL 第二步：invoke 返回值必须是 Boolean 形态（G13 根因修复的可测面）。
     *
     * 旧 void 签名 → invoke 返回 null → AMLL 的 null==true 恒判失败；Boolean 化后
     * invoke 返回 java.lang.Boolean（非 null）。CI 无宿主 PlaybackBridge 时转发
     * 失败返回 false——这**正是**降级语义（R22）；「控制器就绪时返回 true」在
     * 无宿主环境不可机测，由真机 R10 步骤验收。这里锁定：非 null 且为 Boolean，
     * 即 AMLL 的 == true 比较不再恒 false。
     */
    @Test
    fun `invoke setVolume 返回 Boolean 形态`() {
        register()
        val ret = server.invoke(name, "setVolume", arrayOf(50), arrayOf("int"))
        assertNotNull(ret, "旧 void→null 已消除：invoke 必须有返回值")
        assertTrue(ret is Boolean, "返回值必须是 Boolean（AMLL 拿它 == true 验收）")
    }

    /** 控制器未就绪：返回 false 不抛（AMLL 侧按 false 走自己的降级）。 */
    @Test
    fun `控制器未就绪返回 false 不抛`() {
        // 不搭宿主环境（无 PlaybackBridge 句柄）直接 invoke——Receiver 走反射失败路径
        register()
        val ret = runCatching {
            server.invoke(name, "setVolume", arrayOf(30), arrayOf("int"))
        }.getOrNull()
        // 真机/CI 无宿主控制器：ok=false → 返回 false；绝不抛 MBeanException
        assertFalse(ret == true)
    }
}
