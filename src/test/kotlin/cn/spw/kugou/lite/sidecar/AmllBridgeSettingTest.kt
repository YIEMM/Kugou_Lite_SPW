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
 * 设置页新增项：AMLL 桥开关（amllBridge）。
 *
 * TDD（R16）——先锁定「默认 true / 非法值回退 true / 能持久化」三件事，
 * 再让 [Settings] 落实现。与 [SettingsNewKeysTest] 同一风格。
 *
 * ## 为什么这里专门测「非法值回退 true」
 *
 * 这不是对称设计：logDebug 的非法值回退 false（安全侧 = 少打日志），
 * 而 amllBridge 回退 **true**（安全侧 = 保持默认能力）。写反了会让用户
 * 手改一下配置文件就静默失去逐字歌词，且日志里看不出原因。
 */
class AmllBridgeSettingTest {

    /** 默认值必须是 true：没装 AMLL 时是廉价 no-op，装上就该直接能用。 */
    @Test
    fun `默认开启`() {
        Settings.resetForTest()
        assertTrue(Settings.amllBridge, "amllBridge 默认必须为 true")
    }

    /**
     * 解析：只有明确的 false 才关；null（老配置文件没有这一项）与乱写值都回退 true。
     */
    @Test
    fun `解析非法值回退true`() {
        assertTrue(Settings.amllBridgeFrom(null), "null 回退 true（老配置文件缺项不得等于关闭）")
        assertTrue(Settings.amllBridgeFrom(""), "空串回退 true")
        assertTrue(Settings.amllBridgeFrom("true"))
        assertTrue(Settings.amllBridgeFrom("TRUE"), "大小写不敏感")
        assertTrue(Settings.amllBridgeFrom("xxx"), "乱写值回退 true，不得静默关闭默认能力")
        assertTrue(Settings.amllBridgeFrom("1"), "非 false 一律 true")
        assertFalse(Settings.amllBridgeFrom("false"))
        assertFalse(Settings.amllBridgeFrom("  FALSE  "), "去空白 + 大小写不敏感")
    }

    /** setter 只改内存态，不抛异常（未 configure 时不可落盘，也不得崩）。 */
    @Test
    fun `setter可关闭且可再开启`() {
        Settings.resetForTest()
        Settings.setAmllBridge(false)
        assertFalse(Settings.amllBridge)
        Settings.setAmllBridge(true)
        assertTrue(Settings.amllBridge)
    }

    /**
     * 持久化往返：configure 到临时目录 → set 成 false → 重新 configure 读回 false。
     */
    @Test
    fun `持久化往返`() {
        val dir = Files.createTempDirectory("spw-settings-amll").toFile()
        try {
            Settings.configure(dir)
            assertTrue(Settings.amllBridge, "新配置文件（无该项）应载入默认 true")

            Settings.setAmllBridge(false)
            val file = File(dir, "settings.properties")
            assertTrue(file.isFile, "前提：configure 后 set* 会落盘")

            // 从磁盘读出的 properties 里必须是 false
            val props = Properties()
            file.reader(Charsets.UTF_8).use { props.load(it) }
            assertEquals("false", props.getProperty("amllBridge"), "键名必须是 amllBridge")

            // 重新 configure：load 必须把 false 读回来
            Settings.configure(dir)
            assertFalse(Settings.amllBridge, "load 必须读回持久化的 false")
        } finally {
            Settings.resetForTest()
            dir.deleteRecursively()
        }
    }

    /** reset 必须把开关恢复默认 true（与各字段默认值同步维护）。 */
    @Test
    fun `reset恢复默认true`() {
        Settings.setAmllBridge(false)
        assertFalse(Settings.amllBridge)
        Settings.resetForTest()
        assertTrue(Settings.amllBridge, "resetForTest 必须恢复默认 true")
    }

    /** L2 全局清态：每个测试结束后把 Settings 单例恢复出厂，不给后续测试留坑。 */
    @AfterTest
    fun 归还Settings单例状态() {
        Settings.resetForTest()
    }
}
