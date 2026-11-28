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

    @Test
    fun `privilege为0不标任何标签`() {
        // displayFlag=1（正常展示）才与 privilege=0/payType=0 一起构成「干净」
        assertEquals(BadgePolicy.Badge.NONE, BadgePolicy.badgeOf(payType = 0, mediaPrivilege = 0, displayFlag = 1))
        assertNull(BadgePolicy.badgeText(BadgePolicy.Badge.NONE))
    }

    @Test
    fun `privilege非0标疑似受限`() {
        // 实测无版权歌 privilege=5（Models.kt 注释）；8/10 等也存在但与可播性
        // 无相关性——统一标「疑似受限」弱提示，不标死「无版权」
        assertEquals(BadgePolicy.Badge.RESTRICTED, BadgePolicy.badgeOf(0, 5, 0))
        assertEquals(BadgePolicy.Badge.RESTRICTED, BadgePolicy.badgeOf(0, 8, 0))
        assertEquals(BadgePolicy.Badge.RESTRICTED, BadgePolicy.badgeOf(0, 10, 0))
        assertEquals("受限", BadgePolicy.badgeText(BadgePolicy.Badge.RESTRICTED))
    }

    @Test
    fun `displayFlag为0平台不展示也标受限`() {
        assertEquals(BadgePolicy.Badge.RESTRICTED, BadgePolicy.badgeOf(0, 0, 0), "display=0 单独出现即平台不展示 → 受限")
        assertEquals(BadgePolicy.Badge.RESTRICTED, BadgePolicy.badgeOf(0, 8, 0))
    }

    @Test
    fun `payType非0标付费`() {
        // pay_type：0=免费；非 0 通常含付费/会员标记（vip/album 价）
        assertEquals(BadgePolicy.Badge.PAID, BadgePolicy.badgeOf(1, 0, 1))
        assertEquals("付费", BadgePolicy.badgeText(BadgePolicy.Badge.PAID))
    }

    @Test
    fun `受限优先于付费`() {
        // privilege!=0 且 payType!=0：受限提示更影响「能不能听」，优先展示
        assertEquals(BadgePolicy.Badge.RESTRICTED, BadgePolicy.badgeOf(2, 5, 1))
    }

    @Test
    fun `探测结果总是优先于声明字段`() {
        // 声明受限但探测能播（收藏解锁）→ 标签消失（降级修正）
        assertEquals(
            BadgePolicy.Badge.NONE,
            BadgePolicy.effectiveBadge(declared = BadgePolicy.Badge.RESTRICTED, probed = cn.spw.kugou.lite.sidecar.Playability.Ok),
        )
        // 声明无异常但探测无版权 → 标无版权（升级修正）
        assertEquals(
            BadgePolicy.Badge.NO_COPYRIGHT,
            BadgePolicy.effectiveBadge(declared = BadgePolicy.Badge.NONE, probed = cn.spw.kugou.lite.sidecar.Playability.NoCopyright),
        )
        // 探测 Unknown → 用声明值
        assertEquals(
            BadgePolicy.Badge.RESTRICTED,
            BadgePolicy.effectiveBadge(declared = BadgePolicy.Badge.RESTRICTED, probed = cn.spw.kugou.lite.sidecar.Playability.Unknown),
        )
    }

    @Test
    fun `badgeText映射完整`() {
        assertEquals("无版权", BadgePolicy.badgeText(BadgePolicy.Badge.NO_COPYRIGHT))
        assertNull(BadgePolicy.badgeText(BadgePolicy.Badge.NONE))
    }
}
