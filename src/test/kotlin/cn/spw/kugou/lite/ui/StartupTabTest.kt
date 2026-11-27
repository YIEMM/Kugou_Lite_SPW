package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Settings
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 启动页（startupTab 设置键）UI 接入测试。
 *
 * 存储层解析在 sidecar/SettingsNewKeysTest；这里锁定 UI 层的映射
 * （字符串 → KugouLiteTab）与应用行为（打开页面时导航到目标子页）。
 */
class StartupTabTest {

    /** L2 全局清态：setStartupTab 会触发 save()，若 file 指向已删除的临时目录会 mkdirs 复活它。 */
    @AfterTest
    fun 归还Settings单例状态() {
        Settings.resetForTest()
    }

    /** 映射：合法枚举名（小写）→ 对应子页。 */
    @Test
    fun `合法枚举名映射到对应子页`() {
        assertEquals(KugouLiteTab.Search, startupTabFromRaw("search"))
        assertEquals(KugouLiteTab.CacheManage, startupTabFromRaw("cachemanage"))
        assertEquals(KugouLiteTab.Welfare, startupTabFromRaw("welfare"))
        assertEquals(KugouLiteTab.DiscoverEditor, startupTabFromRaw("discovereditor"))
    }

    /** 别名 discover 与 home 都落在主页（发现页就是主页）。 */
    @Test
    fun `discover别名等同home`() {
        assertEquals(KugouLiteTab.Home, startupTabFromRaw("home"))
        assertEquals(KugouLiteTab.Home, startupTabFromRaw("discover"))
    }

    /** 防御：存储层已归一化，但 UI 层再兜底一次，未知值不崩。 */
    @Test
    fun `未知值兜底回home`() {
        assertEquals(KugouLiteTab.Home, startupTabFromRaw("garbage"))
        assertEquals(KugouLiteTab.Home, startupTabFromRaw(""))
    }

    /**
     * 穷举守护：每个枚举名的小写都能映射回自身。
     * Settings 的合法集合与 UI 层 when 映射是两处手写清单（sidecar 禁止反向
     * import ui），新增/改名枚举值漏同步时这条测试先红。
     */
    @Test
    fun `映射穷举覆盖全部子页枚举`() {
        for (tab in KugouLiteTab.entries) {
            assertEquals(tab, startupTabFromRaw(tab.name.lowercase()), "枚举 ${tab.name} 的启动页映射缺失")
        }
    }

    /** 应用行为：startupTab=search 时打开页面导航到搜索页。 */
    @Test
    fun `applyStartupTab导航到配置的子页`() {
        PageNav.reset()
        Settings.setStartupTab("search")
        assertTrue(applyStartupTab())
        assertEquals(KugouLiteTab.Search, PageNav.tab)
    }

    /** 应用行为：startupTab=home 时不跳转（保持 Home，返回 false）。 */
    @Test
    fun `applyStartupTab为home时不跳转`() {
        PageNav.reset()
        Settings.setStartupTab("home")
        assertFalse(applyStartupTab())
        assertEquals(KugouLiteTab.Home, PageNav.tab)
    }
}
