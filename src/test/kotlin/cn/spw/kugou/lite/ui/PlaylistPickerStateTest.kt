package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 歌单收藏选择器（SDD T3 / T1#1 转正）的纯逻辑测试。
 *
 * ## 为什么把这些逻辑从 Composable 里拎出来
 *
 * 「点收藏按钮 → 勾选歌单 → 提交」的真实危险不在于界面长什么样，而在于
 * **提交哪些写请求**：多一次 add 就是一次上游写操作（有频控、会改用户数据），
 * 多一次 remove 就可能把用户手动放进歌单的歌删掉。这类幂等性判断放在
 * Composable 的 lambda 里既没法测、也没法回归。
 *
 * 因此 [planPlaylistSubmit] 与 [PlaylistPickerState] 是纯函数/纯状态机：
 * 输入「当前曲 + 勾选集合 + 各歌单是否已含此曲」，输出 add/remove 两个清单。
 * UI 只负责发请求。
 *
 * TDD：本文件先于实现落地（红 → 绿）。
 */
class PlaylistPickerStateTest {

    // ---------------------------------------------------------- 提交计划

    /** 什么都没勾、也没有已含的歌单 → 零请求。 */
    @Test
    fun `空选择时零操作`() {
        val plan = planPlaylistSubmit(
            selected = emptySet(),
            containsByList = linkedMapOf("100" to false, "200" to false),
        )
        assertEquals(emptyList(), plan.toAdd)
        assertEquals(emptyList(), plan.toRemove)
        assertTrue(plan.isEmpty, "空选择不应产生任何写请求")
    }

    /** 全选、全部未含 → 每个歌单一次 add。 */
    @Test
    fun `全选且都未含时全部加入`() {
        val plan = planPlaylistSubmit(
            selected = setOf("100", "200", "300"),
            containsByList = linkedMapOf("100" to false, "200" to false, "300" to false),
        )
        assertEquals(listOf("100", "200", "300"), plan.toAdd, "顺序应跟随歌单列表顺序")
        assertEquals(emptyList(), plan.toRemove)
    }

    /** 勾选集合里混着已含（不动）与未含（add）。 */
    @Test
    fun `部分已含时只加未含的`() {
        val plan = planPlaylistSubmit(
            selected = setOf("100", "200"),
            containsByList = linkedMapOf("100" to true, "200" to false),
        )
        assertEquals(listOf("200"), plan.toAdd)
        assertEquals(emptyList(), plan.toRemove, "已含且勾选=不动，不能重复 add")
    }

    /** 全部已含且全部勾选 → 幂等零操作（关键：反复打开弹层再确认不能重复写）。 */
    @Test
    fun `全含且全勾选时幂等零操作`() {
        val plan = planPlaylistSubmit(
            selected = setOf("100", "200"),
            containsByList = linkedMapOf("100" to true, "200" to true),
        )
        assertTrue(plan.isEmpty, "已含且勾选=不动")
        assertEquals(emptyList(), plan.toAdd)
        assertEquals(emptyList(), plan.toRemove)
    }

    /** 一个都不勾、但歌单里有这首 → 取消收藏式 remove。 */
    @Test
    fun `全未勾且全含时全部移除`() {
        val plan = planPlaylistSubmit(
            selected = emptySet(),
            containsByList = linkedMapOf("100" to true, "200" to true),
        )
        assertEquals(listOf("100", "200"), plan.toRemove)
        assertEquals(emptyList(), plan.toAdd)
    }

    /** 未勾且未含 = 不动（不要因为「没勾」就去删一个本来就没有的东西）。 */
    @Test
    fun `未勾且未含时不动`() {
        val plan = planPlaylistSubmit(
            selected = emptySet(),
            containsByList = linkedMapOf("100" to false),
        )
        assertTrue(plan.isEmpty)
    }

    /** 勾选了一个已经不在候选里的 id（歌单被别处删除）→ 忽略，不发请求。 */
    @Test
    fun `勾选集合里多出的id被忽略`() {
        val plan = planPlaylistSubmit(
            selected = setOf("100", "999"),
            containsByList = linkedMapOf("100" to false),
        )
        assertEquals(listOf("100"), plan.toAdd)
        assertEquals(emptyList(), plan.toRemove)
    }

    // ---------------------------------------------------------- 新建名规则

    /** 空/纯空白名不允许提交。 */
    @Test
    fun `空名不通过校验`() {
        for (raw in listOf("", " ", "   \t  ", "\n")) {
            val check = checkPlaylistName(raw)
            assertFalse(check.ok, "「${raw.replace(" ", "␣")}」不该通过校验")
            assertNotNull(check.error)
        }
    }

    /** 前后空白要去掉，中间空白保留。 */
    @Test
    fun `名字去首尾空白`() {
        val check = checkPlaylistName("  我的 歌单  ")
        assertTrue(check.ok)
        assertEquals("我的 歌单", check.name)
    }

    /** 超长名截断到上限，而不是报错（用户粘贴带尾巴的名字时截断比失败友好）。 */
    @Test
    fun `超长名截断到上限`() {
        val raw = "歌".repeat(PlaylistNameRules.MAX_LENGTH + 10)
        val check = checkPlaylistName(raw)
        assertTrue(check.ok)
        assertEquals(PlaylistNameRules.MAX_LENGTH, check.name.length)
    }

    /** 截断不能劈开代理对（emoji 被切成半个字符会显示成方块）。 */
    @Test
    fun `截断不劈开代理对`() {
        // 每个 emoji 占 2 个 UTF-16 code unit，上限为偶数时恰好整段切开；
        // 用必然落在代理对中间的长度验证实现按 code point 截断。
        val raw = "a" + "😀".repeat(PlaylistNameRules.MAX_LENGTH)
        val check = checkPlaylistName(raw)
        assertTrue(check.ok)
        assertFalse(
            check.name.last().isHighSurrogate(),
            "截断后不能以高位代理结尾",
        )
        assertTrue(check.name.length <= PlaylistNameRules.MAX_LENGTH)
    }

    // ---------------------------------------------------------- 状态机

    private fun state() = PlaylistPickerState()

    /** 勾选/取消勾选的往返。 */
    @Test
    fun `勾选可切换`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false))
        s.toggle("100")
        assertEquals(setOf("100"), s.selected)
        s.toggle("100")
        assertEquals(emptySet(), s.selected)
    }

    /** 加载「各歌单是否已含」时应把已含的自动预勾选（打开弹层即看到现状）。 */
    @Test
    fun `加载时已含的歌单自动预勾选`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to true, "200" to false))
        assertEquals(setOf("100"), s.selected)
    }

    /**
     * 新建成功 → 新歌单自动勾选、视为未含（下次提交要 add 当前曲）。
     *
     * 注意 100 没被勾选，按幂等矩阵「未勾且未含=不动」，不应出现在 toAdd 里 ——
     * 这正是「新建不该顺带把歌塞进别的歌单」的防线。
     */
    @Test
    fun `新建后自动勾选并保持未含`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false))
        s.onNameChange("新歌单")
        s.onCreateSuccess("300")
        assertTrue("300" in s.selected, "新建的歌单必须自动勾选")
        val plan = s.plan()
        assertEquals(listOf("300"), plan.toAdd, "只有新歌单需要 add")
        assertFalse("100" in plan.toAdd, "没勾选的歌单不能被顺带加入")
        assertEquals("", s.nameInput, "新建成功后输入框应清空")
    }

    /** 提交失败 → 保留勾选与名字，只记错误（用户重试时不用重新勾）。 */
    @Test
    fun `失败保留选择与名字`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false, "200" to false))
        s.toggle("200")
        s.onNameChange("待建歌单")
        val plan = s.beginSubmit()
        assertNotNull(plan, "有勾选就该允许提交")
        assertTrue(s.submitting)
        s.onSubmitFailure("网络错误")
        assertFalse(s.submitting, "失败后必须解除提交中")
        assertEquals(setOf("200"), s.selected, "失败不能清空勾选")
        assertEquals("待建歌单", s.nameInput, "失败不能清空新建名")
        assertEquals("网络错误", s.lastError)
    }

    /** 提交成功 → 清提交中与错误；勾选保留同步后的状态。 */
    @Test
    fun `成功后清空错误与提交中`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false))
        s.toggle("100")
        s.beginSubmit()
        s.onSubmitFailure("先失败一次")
        s.beginSubmit()
        s.onSubmitSuccess()
        assertFalse(s.submitting)
        assertNull(s.lastError)
        assertEquals("", s.nameInput)
    }

    /** 没有勾选又没有有效名字 → 不能提交（避免发一个必然失败的请求）。 */
    @Test
    fun `无勾选且无有效名字不可提交`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false))
        assertFalse(s.canSubmit)
        assertNull(s.beginSubmit())
        assertFalse(s.submitting)
    }

    /** 名字为空但有勾选 → 允许提交（只是把歌加进已有歌单，不需要建新歌单）。 */
    @Test
    fun `空名但有勾选可提交`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false))
        s.toggle("100")
        assertTrue(s.canSubmit)
        assertEquals(listOf("100"), s.beginSubmit()?.toAdd)
    }

    /** 提交中不允许重复提交（连点确认不能发两遍写请求）。 */
    @Test
    fun `提交中不能重复提交`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false))
        s.toggle("100")
        assertNotNull(s.beginSubmit())
        assertFalse(s.canSubmit)
        assertNull(s.beginSubmit(), "提交中再次 beginSubmit 必须返回 null")
    }

    /** 需要新建时，提交计划之外还要带出「要新建的名字」。 */
    @Test
    fun `要新建时计划里带出新名字`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to false))
        s.onNameChange("  新建歌单  ")
        val plan = s.beginSubmit()
        assertNotNull(plan)
        assertEquals("新建歌单", plan.newName, "名字应已去首尾空白")
        // 第一次提交结算掉，否则 submitting 仍为 true、第二次必然被拒
        s.onSubmitSuccess()
        // 只剩空白名 + 无勾选 → 没有任何可做的事，不应发出请求
        s.onNameChange("   ")
        assertFalse(s.canSubmit, "纯空白名且无勾选不可提交")
        assertNull(s.beginSubmit())
    }

    /** 关闭/重开弹层：reset 必须把状态清干净，不能带着上次的勾选。 */
    @Test
    fun `reset清空全部状态`() {
        val s = state()
        s.loadContains(linkedMapOf("100" to true))
        s.onNameChange("x")
        s.toggle("100")
        s.reset()
        assertEquals(emptySet(), s.selected)
        assertEquals("", s.nameInput)
        assertNull(s.lastError)
        assertTrue(s.contains.isEmpty())
    }
}
