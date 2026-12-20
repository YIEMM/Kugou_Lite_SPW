package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.AfterTest

/**
 * 弹幕开关（`danmakuEnabled`）的存储测试（T-F）。
 *
 * 锁三件事：默认关（R23 保守默认）、解析只认严格 true、set* 真的落盘并能读回。
 */
class SettingsDanmakuTest {

    @Test
    fun `默认关闭_解析只认严格true`() {
        assertFalse(Settings.danmakuEnabled, "出厂默认必须是关")
        assertFalse(Settings.danmakuEnabledFrom(null), "老配置没有这一项 = 关")
        assertFalse(Settings.danmakuEnabledFrom(""))
        assertFalse(Settings.danmakuEnabledFrom("1"))
        assertFalse(Settings.danmakuEnabledFrom("yes"))
        assertFalse(Settings.danmakuEnabledFrom("false"))
        assertTrue(Settings.danmakuEnabledFrom("true"))
        assertTrue(Settings.danmakuEnabledFrom("  TRUE "))
    }

    @Test
    fun `设置后落盘并能读回`() {
        val dir = Files.createTempDirectory("spw-settings-danmaku").toFile()
        try {
            Settings.configure(dir)
            Settings.setDanmakuEnabled(true)
            val f = File(dir, "settings.properties")
            assertTrue(f.isFile, "set* 必须落盘")
            val props = Properties().also { f.reader(Charsets.UTF_8).use { s -> it.load(s) } }
            assertEquals("true", props.getProperty("danmakuEnabled"))

            // 重新 configure 模拟插件重启
            Settings.resetForTest()
            Settings.configure(dir)
            assertTrue(Settings.danmakuEnabled, "重启后要能读回用户的选择")

            Settings.setDanmakuEnabled(false)
            Settings.resetForTest()
            Settings.configure(dir)
            assertFalse(Settings.danmakuEnabled)
        } finally {
            Settings.resetForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resetForTest把开关归零`() {
        Settings.setDanmakuEnabled(true)
        Settings.resetForTest()
        assertFalse(Settings.danmakuEnabled, "reset 必须回出厂默认")
    }

    @AfterTest
    fun 归还Settings单例状态() {
        Settings.resetForTest()
    }
}
