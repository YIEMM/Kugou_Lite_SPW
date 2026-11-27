package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Properties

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
}
