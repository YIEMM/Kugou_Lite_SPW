package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.AfterTest

/**
 * 设置页新增项的存储测试：启动页（startupTab）与调试日志开关（logDebug）。
 * TDD——先锁定 load/save 往返与默认值行为。
 */
class SettingsNewKeysTest {

    /** startupTab 合法值解析：未知值回退 home。 */
    @Test
    fun startupTabParsesKnownValues() {
        assertEquals("home", Settings.startupTabFrom("home"))
        assertEquals("discover", Settings.startupTabFrom("discover"))
        assertEquals("home", Settings.startupTabFrom("garbage"))
        assertEquals("home", Settings.startupTabFrom(null))
    }

    /** logDebug 布尔解析：默认 false，非法值回退。 */
    @Test
    fun logDebugParsesBooleans() {
        assertFalse(Settings.logDebugFrom(null))
        assertTrue(Settings.logDebugFrom("true"))
        assertFalse(Settings.logDebugFrom("false"))
        assertFalse(Settings.logDebugFrom("xxx"))
    }

    /** 保存/加载往返：两个新键写入 properties 后读回一致。 */
    @Test
    fun roundTripThroughProperties() {
        val props = Properties()
        props.setProperty("startupTab", "discover")
        props.setProperty("logDebug", "true")
        assertEquals("discover", Settings.startupTabFrom(props.getProperty("startupTab")))
        assertTrue(Settings.logDebugFrom(props.getProperty("logDebug")))
    }

    /**
     * logDebug 变更必须推送到 Diag.debugEnabled（调试日志真正生效的开关）。
     * Diag 不能反向 import sidecar（依赖方向 sidecar → diag），
     * 所以由 Settings 在 setter 里推送。
     */
    @Test
    fun setLogDebug推送到Diag开关() {
        Settings.setLogDebug(true)
        assertTrue(Diag.debugEnabled)
        Settings.setLogDebug(false)
        assertFalse(Diag.debugEnabled)
    }

    /** L2 全局清态：每个测试结束后把 Settings 单例恢复出厂，不给后续测试留坑。 */
    @AfterTest
    fun 归还Settings单例状态() {
        Settings.resetForTest()
    }

    /**
     * TDD 先锁 resetForTest 的行为：reset 后全部字段回默认、file 置空——
     * 之后任何 set* 都只是内存态（save 遇 file=null 是 no-op），不得落盘。
     */
    @Test
    fun resetForTest恢复默认且持久化noOp() {
        val dir = Files.createTempDirectory("spw-settings-reset").toFile()
        try {
            Settings.configure(dir)
            Settings.setStartupTab("search")
            Settings.setLogDebug(true)
            assertTrue(File(dir, "settings.properties").isFile, "前提：正常 configure 下 set* 会落盘")

            Settings.resetForTest()

            assertEquals("home", Settings.startupTab)
            assertEquals(Settings.Quality.AUTO, Settings.quality)
            assertEquals(1, Settings.cacheLimitGb)
            assertEquals("", Settings.cacheDirOverride)
            assertEquals(6, Settings.coverRateVisible)
            assertEquals(2, Settings.coverRateInvisible)
            assertFalse(Settings.logDebug)
            assertFalse(Diag.debugEnabled, "reset 必须同步关掉 Diag 的调试日志推送")

            // file 已置空：模拟审计场景——测试结束临时目录整体被删，若 file 仍
            // 指向它，save() 会 mkdirs 复活整个目录树；reset 后只能是内存态
            dir.deleteRecursively()
            Settings.setStartupTab("welfare")
            assertFalse(dir.exists(), "reset 后 set* 不得复活已删除的临时目录")
        } finally {
            Settings.resetForTest()
            dir.deleteRecursively()
        }
    }
}
