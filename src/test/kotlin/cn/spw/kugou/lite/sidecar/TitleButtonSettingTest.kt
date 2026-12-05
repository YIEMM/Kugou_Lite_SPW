package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 标题栏按钮的默认可见性（TDD）。
 *
 * ## 为什么默认隐藏
 *
 * 插件有两个入口：
 * 1. **左侧栏「酷狗音乐」**（`SidebarInjection`）——主入口，与「音乐库 / 设置」平级；
 * 2. **标题栏 caption 按钮**（`TitleButtonHook`）——早期的备用入口。
 *
 * 用户反馈（2026-12-05）：标题栏那个按钮默认就该藏起来。理由站得住：
 * - 侧栏入口已经足够显眼，标题栏再多一个图标是**重复入口**；
 * - 标题栏是宿主自己的 chrome（最小化/最大化/关闭 那一行），第三方图标挤进去
 *   会让不熟悉的人以为是播放器自带功能；
 * - 有些用户根本不想要第二个入口。
 *
 * 所以改成**默认隐藏**，想要的人在设置页打开。
 *
 * ## 隐藏 ≠ 不注册
 *
 * 注册 hook 与绘制按钮是两件事。`TitleButtonHook` 仍然注册（代价很小），
 * 只是 `Content` 里在开关关闭时**什么都不画**。这样：
 * - 用户改开关后无需重装插件；
 * - 宿主那边那一行 Row 不受影响（不画就是没有子项，布局不塌）。
 */
class TitleButtonSettingTest {

    @Test
    fun `标题栏按钮默认关闭`() {
        assertFalse(
            Settings.titleButtonFrom(null),
            "键缺失时必须回退 false（默认隐藏），与出厂行为一致"
        )
    }

    @Test
    fun `显式 true 才显示`() {
        assertTrue(Settings.titleButtonFrom("true"), "用户主动打开才显示")
        assertTrue(Settings.titleButtonFrom("TRUE"), "大小写不敏感")
        assertTrue(Settings.titleButtonFrom(" true "), "容忍首尾空白（手改配置文件常见）")
    }

    @Test
    fun `其他值一律回退 false`() {
        for (raw in listOf("", "  ", "false", "0", "yes", "no", "1", "abc")) {
            assertFalse(
                Settings.titleButtonFrom(raw),
                "非 true 一律视为关闭：raw=\"" + raw + "\""
            )
        }
    }

    @Test
    fun `设置键名固定为 titleButton`() {
        // 键名一旦发布就不能改（用户配置文件里已有），这里锁住。
        kotlin.test.assertEquals("titleButton", Settings.KEY_TITLE_BUTTON)
    }
}
