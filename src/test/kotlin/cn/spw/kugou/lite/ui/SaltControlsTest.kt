package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Settings
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 设置页标准行组件（SaltControls.kt）的纯函数与数据结构测试。
 *
 * TDD：先锁定行为再实现。
 * - 启动页选项清单：与存储层合法值、UI 层映射、标签唯一性三边对齐；
 * - 分组标题顺序：页面渲染顺序的唯一事实来源；
 * - 缓存目录流程纯函数：路径归一化 / 同目录判定 / 迁移与删除结果判定。
 */
class SaltControlsTest {

    // ------------------------------------------------------------ 启动页选项

    /**
     * 每个选项的 raw 必须被存储层接受（Settings.startupTabFrom 原样返回）。
     * 三处手写清单（Settings 合法集合、startupTabFromRaw 映射、本清单）里
     * 本清单漏同步或写错时这条先红。
     */
    @Test
    fun `启动页选项的raw都是存储层合法值`() {
        for (o in startupTabOptions) {
            assertEquals(o.raw, Settings.startupTabFrom(o.raw), "选项 ${o.raw} 必须被存储层接受")
        }
    }

    /** 每个选项都要能经 UI 层映射跳到预期子页（用户点了「搜索」就进搜索页）。 */
    @Test
    fun `启动页选项映射到预期子页`() {
        val expected = mapOf(
            "home" to KugouLiteTab.Home,
            "search" to KugouLiteTab.Search,
            "playlists" to KugouLiteTab.Playlists,
            "ranks" to KugouLiteTab.Ranks,
            "daily" to KugouLiteTab.Daily,
            "square" to KugouLiteTab.Square,
            "history" to KugouLiteTab.History,
            "welfare" to KugouLiteTab.Welfare,
            "audiobook" to KugouLiteTab.Audiobook,
            "userstats" to KugouLiteTab.UserStats,
            "recognize" to KugouLiteTab.Recognize,
            "queuelattice" to KugouLiteTab.QueueLattice,
            "settings" to KugouLiteTab.Settings,
        )
        assertEquals(
            expected.keys,
            startupTabOptions.map { it.raw }.toSet(),
            "选项清单与预期不一致（只列用户在意的顶层页）",
        )
        for (o in startupTabOptions) {
            assertEquals(expected[o.raw], startupTabFromRaw(o.raw), "选项 ${o.raw} 的 UI 映射缺失")
        }
    }

    /** 详情类页（歌单详情/区块详情/编辑面板等）不该出现在启动页选择器里。 */
    @Test
    fun `启动页选项不含详情类页面`() {
        val detailPages = setOf(
            "songlist", "discoverdetail", "discovereditor",
            "login", "artist", "album", "cachemanage",
        )
        assertTrue(startupTabOptions.none { it.raw in detailPages }, "详情类页不应出现在启动页选择器")
    }

    /** 标签唯一（用户能区分选项）；主页放首位（默认项在最顺手的位置）。 */
    @Test
    fun `启动页选项标签唯一且主页在首位`() {
        assertEquals(startupTabOptions.size, startupTabOptions.map { it.label }.toSet().size)
        assertEquals("home", startupTabOptions.first().raw)
    }

    /** discover 历史别名显示为主页选项；未知/空白无选中项；大小写与空白容忍。 */
    @Test
    fun `discover别名显示为主页选项`() {
        assertEquals("home", startupTabOptionFor("discover")?.raw)
        assertNull(startupTabOptionFor(null))
        assertNull(startupTabOptionFor("garbage"))
        assertEquals("search", startupTabOptionFor("  SEARCH ")?.raw)
    }

    // ------------------------------------------------------------ 分组结构

    /** 分组标题与顺序即页面渲染顺序；顺序调整必须过测试（视觉回归的低成本守护）。 */
    @Test
    fun `分组标题顺序锁定`() {
        assertEquals(
            listOf("常规", "播放", "存储", "账号", "福利", "关于"),
            SettingsGroups.order,
        )
    }

    @Test
    fun `分组标题无重复`() {
        assertEquals(SettingsGroups.order.size, SettingsGroups.order.toSet().size)
    }

    // ------------------------------------------------------------ 缓存目录纯函数

    /** 选中路径归一化：去首尾空白；空白拒绝（null 由 UI 忽略）。 */
    @Test
    fun `路径归一化`() {
        assertEquals("D:\\Music", normalizePickedDir("  D:\\Music  "))
        assertNull(normalPickedDirBlank())
        assertNull(normalizePickedDir(""))
    }

    /** 归一化拒绝空白输入的辅助（避免同目录判定先于空判被绕过）。 */
    private fun normalPickedDirBlank(): String? = normalizePickedDir("   \t ")

    /** 同目录判定走 canonical 路径：`sub/../cache` 与 `cache` 是同一目录。 */
    @Test
    fun `同目录判定用规范化路径`() {
        val tmp = java.nio.file.Files.createTempDirectory("saltctl").toFile()
        try {
            val a = File(tmp, "cache").absolutePath
            val b = File(tmp, "sub" + File.separatorChar + ".." + File.separatorChar + "cache").absolutePath
            assertTrue(isSameCachePath(a, b), "含 .. 的路径应归一化后判定相等")
            val other = File(tmp, "other").absolutePath
            assertFalse(isSameCachePath(a, other))
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** 目录摘要：未覆盖显示默认目录，已覆盖显示当前目录。 */
    @Test
    fun `目录摘要文案`() {
        assertEquals("默认：C:\\def", cacheDirSummary("", "C:\\def"))
        assertEquals("默认：C:\\def", cacheDirSummary("   ", "C:\\def"))
        assertEquals("当前：D:\\x", cacheDirSummary("D:\\x", "C:\\def"))
    }

    /**
     * 迁移结果判定（R1/F36 审计语义）：
     * - 有迁移且无失败 → 应用新目录；
     * - 有失败 → **不**应用（部分文件还在旧目录，立刻切目录会丢数据），提示可重试；
     * - moved=0 → 异常提示而非假成功，不应用。
     */
    @Test
    fun `迁移结果判定`() {
        val (okText, ok) = migrationOutcome(5, 0)
        assertTrue(ok)
        assertTrue(okText.contains("5"), "成功文案应包含迁移数量")

        val (_, partial) = migrationOutcome(3, 2)
        assertFalse(partial, "有失败项时绝不能应用新目录（R1）")

        val (zeroText, zero) = migrationOutcome(0, 0)
        assertFalse(zero, "moved=0 必须提示异常而不是假成功（R1）")
        assertTrue(zeroText.contains("未迁移"), "moved=0 的文案要点明没有文件被迁移")
    }

    /**
     * 删除结果判定：删除的目标是「旧缓存不再存在」，删到 0 个说明旧目录本来就空，
     * 目标已达成 → 仍应用目录变更（区别于迁移：删除没有「半途丢数据」的风险）。
     */
    @Test
    fun `删除结果判定`() {
        val (t1, a1) = deletionOutcome(7)
        assertTrue(a1)
        assertTrue(t1.contains("7"))

        val (_, a0) = deletionOutcome(0)
        assertTrue(a0, "旧目录为空时删除目标已达成，应应用目录变更")
    }

    // ------------------------------------------------------------ 瀑布流纯函数（用户需求：设置分组卡片自适应 1~2 列）

    /** 列数判定：宽度达到阈值出 2 列，否则（含负数/零宽防御）单列。 */
    @Test
    fun `瀑布流列数按宽度自适应`() {
        assertEquals(1, masonryColumnCount(0, 100))
        assertEquals(1, masonryColumnCount(-1, 100))
        assertEquals(1, masonryColumnCount(99, 100))
        assertEquals(2, masonryColumnCount(100, 100), "恰好达到阈值即出两列")
        assertEquals(2, masonryColumnCount(801, 640))
    }

    /** 分配：空输入返回空；单列全进第 0 列。 */
    @Test
    fun `瀑布流分配_空与单列`() {
        assertEquals(emptyList(), assignMasonryColumns(emptyList(), 2))
        assertEquals(listOf(0, 0, 0), assignMasonryColumns(listOf(1, 2, 3), 1))
    }

    /** 经典瀑布流：每张卡进当前最矮的列（[100,50,30] → 0/1/1，右列 80 仍矮于左列 100）。 */
    @Test
    fun `瀑布流分配_进最矮列`() {
        assertEquals(listOf(0, 1, 1), assignMasonryColumns(listOf(100, 50, 30), 2))
    }

    /** 平局取最左列（两列同高时新卡进左列，保证结果确定性）。 */
    @Test
    fun `瀑布流分配_平局取左`() {
        assertEquals(listOf(0, 1, 0), assignMasonryColumns(listOf(50, 50, 10), 2))
    }

    /** 防御：columns<1 按单列处理，不抛异常；列数多于卡片数时各自占一列。 */
    @Test
    fun `瀑布流分配_防御`() {
        assertEquals(listOf(0, 0), assignMasonryColumns(listOf(1, 2), 0))
        assertEquals(listOf(0, 1), assignMasonryColumns(listOf(10, 20), 5))
    }

    /**
     * 槽内容缩进（用户反馈 2026-11-28：列距要从 32px 压到 ~20px）。
     *
     * 卡片水平边距从调用方挪进 MasonryFlow 统一注入：外缘 16dp（窗口边距不变）、
     * 内缘 10dp（两列列距 = 10+10 = 20px）。**两列的左右 inset 总和必须相等**
     * （16+10 = 10+16 = 26）：测量约束按总 inset 计算，与「卡进哪列」无关，
     * 否则先有鸡还是先有蛋（高度依赖宽度，分配依赖高度）。
     */
    @Test
    fun `瀑布流槽内容缩进`() {
        assertEquals(16, masonryInsetStart(0, 1))
        assertEquals(16, masonryInsetStart(0, 2), "左列外缘=窗口边距 16dp")
        assertEquals(10, masonryInsetStart(1, 2), "右列内缘=10dp（列距 20px）")
        // 右列外缘：槽宽 - 起点 inset - 内容宽 = 16（代入 slotW=1000 验证恒等式）
        assertEquals(16, 1000 - masonryInsetStart(1, 2) - (1000 - masonryContentInset(2)))
        assertEquals(32, masonryContentInset(1), "单列：左右各 16dp，与原布局一致")
        assertEquals(26, masonryContentInset(2), "两列：16+10=10+16，总和相等是测量前提")
    }
}
