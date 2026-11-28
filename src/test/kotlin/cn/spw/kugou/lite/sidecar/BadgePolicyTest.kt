package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * G16 列表自动标注——声明字段 → 标签枚举的纯函数判定。
 *
 * 背景（用户反馈）：播放链路的版权排除已生效，但列表标签要点击探测后才有。
 * 根因：badge 数据源只有 noCopyrightHashes（点击取流失败才回填）。
 * 修法：列表渲染时用声明字段（payType/mediaPrivilege/displayFlag）直接判，
 * 零网络请求；探测结果（probed）优先级更高，点击后照旧回写修正。
 *
 * 【红线】不做列表加载期批量探测——media_privilege 与实际可播性无相关性
 * （Models.kt playabilityOf 反证表：privilege=8 有真无版权也有真能播），
 * 声明字段只敢标「疑似」，宁可漏标不误标；批量探测必触发频控。
 */
class BadgePolicyTest {

    @org.junit.jupiter.api.Test
    fun `声明字段只认payType非0为付费`() {
        assertEquals(BadgePolicy.Badge.PAID, BadgePolicy.badgeOf(payType = 1, mediaPrivilege = 0, displayFlag = 1))
        assertEquals(BadgePolicy.Badge.NONE, BadgePolicy.badgeOf(payType = 0, mediaPrivilege = 0, displayFlag = 1))
        assertNull(BadgePolicy.badgeText(BadgePolicy.Badge.NONE))
    }

    @org.junit.jupiter.api.Test
    fun `privilege非0不再产出受限标签`() {
        // 真机复测（G16 误报修复）：privilege=8 既有真无版权也有真能播（playabilityOf
        // 反证表），media_privilege 与实际可播性无相关性——声明字段撑不起「受限」
        // 结论（R7 未验证不标）。收藏页 44-51 首几乎全标「受限」即是此规则误报。
        assertEquals(BadgePolicy.Badge.NONE, BadgePolicy.badgeOf(payType = 0, mediaPrivilege = 5, displayFlag = 1))
        assertEquals(BadgePolicy.Badge.NONE, BadgePolicy.badgeOf(payType = 0, mediaPrivilege = 8, displayFlag = 1))
        assertEquals(BadgePolicy.Badge.NONE, BadgePolicy.badgeOf(payType = 0, mediaPrivilege = 10, displayFlag = 1))
    }

    @org.junit.jupiter.api.Test
    fun `displayFlag为0也不再产出受限标签`() {
        // 同上：display=0 与不可播的相关性未经真机验证，宁缺毋滥
        assertEquals(BadgePolicy.Badge.NONE, BadgePolicy.badgeOf(payType = 0, mediaPrivilege = 0, displayFlag = 0))
    }

    @org.junit.jupiter.api.Test
    fun `受限优先于付费规则已随受限删除`() {
        // privilege!=0 且 payType!=0：只剩付费标注（受限枚举已废）
        assertEquals(BadgePolicy.Badge.PAID, BadgePolicy.badgeOf(payType = 2, mediaPrivilege = 5, displayFlag = 1))
    }

    @org.junit.jupiter.api.Test
    fun `探测结果仍然生效`() {
        // NoCopyright 探测 → 无版权（唯一可靠来源）
        assertEquals(
            BadgePolicy.Badge.NO_COPYRIGHT,
            BadgePolicy.effectiveBadge(declared = BadgePolicy.Badge.NONE, probed = cn.spw.kugou.lite.sidecar.Playability.NoCopyright),
        )
        // Ok 探测 → 不标（声明已不产出受限，此路径退化为 NONE）
        assertEquals(
            BadgePolicy.Badge.NONE,
            BadgePolicy.effectiveBadge(declared = BadgePolicy.Badge.NONE, probed = cn.spw.kugou.lite.sidecar.Playability.Ok),
        )
        // Unknown 探测 → 不标（原「回退声明受限值」的路径随受限删除一并废除）
        assertEquals(
            BadgePolicy.Badge.NONE,
            BadgePolicy.effectiveBadge(declared = BadgePolicy.Badge.NONE, probed = cn.spw.kugou.lite.sidecar.Playability.Unknown),
        )
    }

    @org.junit.jupiter.api.Test
    fun `badgeText映射`() {
        assertEquals("无版权", BadgePolicy.badgeText(BadgePolicy.Badge.NO_COPYRIGHT))
        assertEquals("付费", BadgePolicy.badgeText(BadgePolicy.Badge.PAID))
        assertNull(BadgePolicy.badgeText(BadgePolicy.Badge.NONE))
    }
}
