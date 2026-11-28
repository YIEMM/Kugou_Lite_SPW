package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest

import java.io.File

// =====================================================================================
// G15 必须①（二轮审查）：listenReport 开关/阈值必须持久化——这是隐私开关，
// 用户关掉后插件重启被静默重开是不可接受的。save→load 往返锁定。
// =====================================================================================
class SettingsListenReportTest {

    @Test
    fun `开关解析默认开与非法回退`() {
        assertTrue(Settings.listenReportEnabledFrom(null), "无配置默认开")
        assertTrue(Settings.listenReportEnabledFrom("true"))
        assertFalse(Settings.listenReportEnabledFrom("false"))
        assertTrue(Settings.listenReportEnabledFrom("garbage"), "非法回退默认（开）")
    }

    @Test
    fun `阈值解析零放行其余夹域`() {
        assertEquals(60, Settings.listenReportThresholdFrom(null), "默认 60")
        assertEquals(0, Settings.listenReportThresholdFrom("0"), "0=禁用放行")
        assertEquals(10, Settings.listenReportThresholdFrom("3"), "低于下限夹 10")
        assertEquals(300, Settings.listenReportThresholdFrom("999"), "超上限夹 300")
        assertEquals(60, Settings.listenReportThresholdFrom("abc"), "非数字回退默认")
    }

    @Test
    fun `set 后 save 到 load 往返保持`() {
        Settings.resetForTest()
        val dir = createTempDirectory("listen-report-settings").toFile()
        try {
            Settings.configure(dir)
            Settings.setListenReport(enabled = false, thresholdSec = 300)
            assertFalse(Settings.listenReportEnabled)
            assertEquals(300, Settings.listenReportThresholdSec)
            // 模拟「插件重启」：重新 configure 同一目录 → load() 从磁盘恢复
            Settings.configure(dir)
            assertFalse(Settings.listenReportEnabled, "重启后开关必须保持关闭（隐私开关）")
            assertEquals(300, Settings.listenReportThresholdSec, "重启后阈值必须保持")
            // 0=禁用也走完整往返
            Settings.setListenReport(enabled = true, thresholdSec = 0)
            Settings.configure(dir)
            assertTrue(Settings.listenReportEnabled)
            assertEquals(0, Settings.listenReportThresholdSec, "0=禁用同样要持久化")
        } finally {
            dir.deleteRecursively()
            Settings.resetForTest()
        }
    }

    @AfterTest
    fun 归还Settings单例状态() {
        Settings.resetForTest()
    }
}