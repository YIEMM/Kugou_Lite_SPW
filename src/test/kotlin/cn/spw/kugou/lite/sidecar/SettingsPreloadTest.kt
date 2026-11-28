package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.test.AfterTest

// =====================================================================================
// G10 预载设置键：preloadAhead（开关，默认 true——用户主动要的功能）与
// preloadAheadCount（向后预载数 0..20，默认 7；0 = 等效关闭）。
// 非法值一律回退默认（弱网用户可关、可调小，绝不因脏数据崩）。
// =====================================================================================
class SettingsPreloadTest {

    @Test
    fun `开关解析默认开`() {
        assertTrue(Settings.preloadAheadFrom(null), "无配置默认开")
        assertTrue(Settings.preloadAheadFrom("true"))
        assertFalse(Settings.preloadAheadFrom("false"))
        assertTrue(Settings.preloadAheadFrom("garbage"), "非法值回退默认（开）")
    }

    @Test
    fun `数量解析夹在 0 到 20`() {
        assertEquals(7, Settings.preloadAheadCountFrom(null), "默认 7")
        assertEquals(0, Settings.preloadAheadCountFrom("0"), "0 = 关闭")
        assertEquals(20, Settings.preloadAheadCountFrom("20"), "上限 20")
        assertEquals(20, Settings.preloadAheadCountFrom("99"), "超限夹到 20")
        assertEquals(7, Settings.preloadAheadCountFrom("abc"), "非数字回退默认")
        assertEquals(0, Settings.preloadAheadCountFrom("-3"), "负数夹到 0")
    }

    @Test
    fun `setter 往返与 reset`() {
        Settings.resetForTest()
        Settings.setPreload(false, 3)
        assertFalse(Settings.preloadAhead)
        assertEquals(3, Settings.preloadAheadCount)
        Settings.resetForTest()
        assertTrue(Settings.preloadAhead)
        assertEquals(7, Settings.preloadAheadCount)
    }

    @AfterTest
    fun 归还Settings单例状态() {
        Settings.resetForTest()
    }
}
