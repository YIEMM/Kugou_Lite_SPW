package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.assertEquals

/**
 * 设置页「AMLL适配」总开关（键 amllBridge）。
 *
 * TDD（R16）——先锁定「默认关 / 只有明确 true 才开 / 能持久化」三件事，
 * 再让 [Settings] 落实现。与 [SettingsNewKeysTest] 同一风格。
 *
 * ## 为什么默认关，且非法值也回退关（R23）
 *
 * 这个开关管的不只是歌词投喂，还包括"/外部播放源"——
 * 一旦注册 ExternalPlayback MBean，AMLL 会整体进入外部播放模式，
 * 界面（封面 / 进度 / 播放控制 / 播放列表）全部改由插件驱动。
 * 真机反馈过：歌词能显示了，但界面是残的。
 *
 * 所以它不是"装上就该开"的增强项，而是"默认不改变别人的播放器行为"的
 * 主动选择：出厂关闭，用户想要增强时自己打开。
 *
 * 同理，非法值 / 缺项一律回退 **false**：任何解析歧义都退回"不影响界面"这一侧，
 * 与 logDebug 同向（安全侧 = 少打日志 / 少改行为）。
 */
class AmllBridgeSettingTest {

    /** 出厂默认必须是 false：不改变 AMLL 原生界面。 */
    @Test
    fun `默认关闭`() {
        Settings.resetForTest()
        assertFalse(Settings.amllBridge, "amllBridge 默认必须为 false（R23：AMLL 兼容默认全关）")
    }

    /**
     * 解析：只有明确写 true 才算开；null（老配置文件没有这一项）与乱写值都回退 false。
     *
     * 注意 null 的语义：老配置文件里没有这个键，等价于"用户从没开过"，
     * 不能因为"曾经默认是 true"就替他打开 —— 那会让升级用户被动改变界面。
     */
    @Test
    fun `解析只有明确true才开`() {
        assertFalse(Settings.amllBridgeFrom(null), "null 回退 false（老配置缺项不等于开启）")
        assertFalse(Settings.amllBridgeFrom(""), "空串回退 false")
        assertTrue(Settings.amllBridgeFrom("true"))
        assertTrue(Settings.amllBridgeFrom("TRUE"), "大小写不敏感")
        assertTrue(Settings.amllBridgeFrom("  True  "), "去空白 + 大小写不敏感")
        assertFalse(Settings.amllBridgeFrom("xxx"), "乱写值回退 false，不得静默接管 AMLL 界面")
        assertFalse(Settings.amllBridgeFrom("1"), "非 true 一律 false")
        assertFalse(Settings.amllBridgeFrom("false"))
        assertFalse(Settings.amllBridgeFrom("  FALSE  "), "去空白 + 大小写不敏感")
    }

    /** setter 只改内存态，不抛异常（未 configure 时不可落盘，也不得崩）。 */
    @Test
    fun `setter可开启且可再关闭`() {
        Settings.resetForTest()
        Settings.setAmllBridge(true)
        assertTrue(Settings.amllBridge)
        Settings.setAmllBridge(false)
        assertFalse(Settings.amllBridge)
    }

    /**
     * 持久化往返：configure 到临时目录 → 默认 false → set 成 true 落盘 → 重新 configure 读回 true。
     */
    @Test
    fun `持久化往返`() {
        val dir = Files.createTempDirectory("spw-settings-amll").toFile()
        try {
            Settings.configure(dir)
            assertFalse(Settings.amllBridge, "新配置文件（无该项）应载入默认 false")

            Settings.setAmllBridge(true)
            val file = File(dir, "settings.properties")
            assertTrue(file.isFile, "前提：configure 后 set* 会落盘")

            // 从磁盘读出的 properties 里必须是 true
            val props = Properties()
            file.reader(Charsets.UTF_8).use { props.load(it) }
            assertEquals("true", props.getProperty("amllBridge"), "键名必须是 amllBridge")

            // 重新 configure：load 必须把 true 读回来
            Settings.configure(dir)
            assertTrue(Settings.amllBridge, "load 必须读回持久化的 true")
        } finally {
            Settings.resetForTest()
            dir.deleteRecursively()
        }
    }

    /** reset 必须把开关恢复默认 false（与各字段默认值同步维护）。 */
    @Test
    fun `reset恢复默认关闭`() {
        Settings.setAmllBridge(true)
        assertTrue(Settings.amllBridge)
        Settings.resetForTest()
        assertFalse(Settings.amllBridge, "resetForTest 必须恢复默认 false")
    }

    /** L2 全局清态：每个测试结束后把 Settings 单例恢复出厂，不给后续测试留坑。 */
    @AfterTest
    fun 归还Settings单例状态() {
        Settings.resetForTest()
    }
}
