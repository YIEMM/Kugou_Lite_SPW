package cn.spw.kugou.lite.sidecar

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * VipStatus 纯函数测试（语义对照 MD3 test/modules/user/vip_status_test.dart）。
 *
 * TDD：先于实现编写，锁定「同业务线多条已开通记录取 vip_end_time 最晚」的
 * 正确行为——旧取第一条的写法会把签到领的 1 天会员当成最终状态展示
 * （根因见 VipStatus.kt 的 R15 注释）。
 */
class VipStatusTest {

    /** 固定「当前时间」，避免真实时钟毫秒截断导致的边界抖动（MD3 测试踩过的坑）。 */
    private val now: LocalDateTime = LocalDateTime.of(2026, 11, 29, 12, 0, 0)

    /** 构造一条 busi_vip 记录（数字字段用 Double 模拟 JsonLite 真实解析产物）。 */
    private fun vipItem(type: String, isVip: Int, endTime: String): Map<String, Any?> = mapOf(
        "product_type" to type,
        "is_vip" to isVip.toDouble(),
        "vip_begin_time" to "2026-08-01 00:00:00",
        "vip_end_time" to endTime,
    )

    // ---------------------------------------------------- findActiveBusiVip

    @Test
    fun `null 列表返回 null`() {
        assertNull(VipStatus.findActiveBusiVip(null, "tvip"))
    }

    @Test
    fun `空列表返回 null`() {
        assertNull(VipStatus.findActiveBusiVip(emptyList<Any?>(), "tvip"))
    }

    @Test
    fun `tvip 与 svip 都开通时分别命中各自项`() {
        val tvip = vipItem("tvip", 1, "2027-09-22 00:00:00")
        val svip = vipItem("svip", 1, "2026-12-31 00:00:00")
        val list = listOf<Any?>(tvip, svip)
        assertSame(tvip, VipStatus.findActiveBusiVip(list, "tvip"))
        assertSame(svip, VipStatus.findActiveBusiVip(list, "svip"))
    }

    @Test
    fun `仅开通另一业务线时返回 null`() {
        val onlyTvip = listOf<Any?>(vipItem("tvip", 1, "2027-09-22 00:00:00"))
        assertNull(VipStatus.findActiveBusiVip(onlyTvip, "svip"))
        val onlySvip = listOf<Any?>(vipItem("svip", 1, "2027-09-22 00:00:00"))
        assertNull(VipStatus.findActiveBusiVip(onlySvip, "tvip"))
    }

    @Test
    fun `is_vip 为 0 视为未开通`() {
        val list = listOf<Any?>(vipItem("tvip", 0, "2027-09-22 00:00:00"))
        assertNull(VipStatus.findActiveBusiVip(list, "tvip"))
    }

    @Test
    fun `未知 product_type 不命中`() {
        val list = listOf<Any?>(vipItem("dvip", 1, "2027-09-22 00:00:00"))
        assertNull(VipStatus.findActiveBusiVip(list, "tvip"))
        assertNull(VipStatus.findActiveBusiVip(list, "svip"))
    }

    @Test
    fun `同业务线多条记录取最晚到期的一条（顺序无关）`() {
        // 真实 bug 场景：签到领的短期会员排在购买记录之前，取第一条会错
        val dayVip = vipItem("tvip", 1, "2026-11-30 10:00:00")   // 1 天后到期（签到领取）
        val yearVip = vipItem("tvip", 1, "2027-10-22 00:00:00")  // 长期会员（购买）
        assertSame(yearVip, VipStatus.findActiveBusiVip(listOf<Any?>(dayVip, yearVip), "tvip"))
        assertSame(yearVip, VipStatus.findActiveBusiVip(listOf<Any?>(yearVip, dayVip), "tvip"))
    }

    @Test
    fun `is_vip 为 0 的更晚记录不参与最晚比较`() {
        val stale = vipItem("tvip", 0, "2028-01-01 00:00:00")
        val active = vipItem("tvip", 1, "2026-12-29 00:00:00")
        assertSame(active, VipStatus.findActiveBusiVip(listOf<Any?>(stale, active), "tvip"))
    }

    @Test
    fun `到期时间均无法解析时退回第一个匹配项`() {
        val first = vipItem("tvip", 1, "")
        val second = vipItem("tvip", 1, "not-a-date")
        assertSame(first, VipStatus.findActiveBusiVip(listOf<Any?>(first, second), "tvip"))
    }

    @Test
    fun `真实响应结构 data-busi_vip 树可直接消费`() {
        // rust 边车 /user/vip/detail 的实际返回形状：is_vip 经 JsonLite 解析成 Double
        val json = JsonLite.parse(
            """
            {"status":1,"data":{"is_vip":1,"busi_vip":[
              {"product_type":"tvip","is_vip":1.0,"vip_end_time":"2026-11-30 10:00:00"},
              {"product_type":"tvip","is_vip":1.0,"vip_end_time":"2027-09-22 00:00:00"},
              {"product_type":"svip","is_vip":1.0,"vip_end_time":"2026-12-31 00:00:00"}
            ]}}
            """.trimIndent()
        )
        val busi = JsonLite.dig(json, "data", "busi_vip")
        val tvip = VipStatus.findActiveBusiVip(busi, "tvip")
        assertEquals("2027-09-22 00:00:00", JsonLite.asString(tvip?.get("vip_end_time")))
        val svip = VipStatus.findActiveBusiVip(busi, "svip")
        assertEquals("2026-12-31 00:00:00", JsonLite.asString(svip?.get("vip_end_time")))
    }

    // ---------------------------------------------------- formatVipExpireText

    @Test
    fun `到期文案 null 空串 非法串返回 null`() {
        assertNull(VipStatus.formatVipExpireText(null, now))
        assertNull(VipStatus.formatVipExpireText("", now))
        assertNull(VipStatus.formatVipExpireText("not-a-date", now))
    }

    @Test
    fun `已过期返回 已过期`() {
        assertEquals("已过期", VipStatus.formatVipExpireText("2026-11-28 12:00:00", now))
    }

    @Test
    fun `5天后到期`() {
        assertEquals("5天后到期", VipStatus.formatVipExpireText("2026-12-04 18:00:00", now))
    }

    @Test
    fun `超过30天按月取整`() {
        assertEquals("1个月后到期", VipStatus.formatVipExpireText("2027-01-08 12:00:00", now))
    }

    @Test
    fun `超过365天按年取整`() {
        assertEquals("1年后到期", VipStatus.formatVipExpireText("2028-01-02 12:00:00", now))
    }

    @Test
    fun `3小时后到期`() {
        assertEquals("3小时后到期", VipStatus.formatVipExpireText("2026-11-29 15:10:00", now))
    }

    @Test
    fun `30分钟后到期`() {
        assertEquals("30分钟后到期", VipStatus.formatVipExpireText("2026-11-29 12:30:20", now))
    }

    @Test
    fun `不足1分钟返回 即将到期`() {
        assertEquals("即将到期", VipStatus.formatVipExpireText("2026-11-29 12:00:30", now))
    }

    // ---------------------------------------------------- formatVipDateTime

    @Test
    fun `精确时间格式化为 yyyy-MM-dd HH-mm`() {
        assertEquals("2026-08-15 10:30", VipStatus.formatVipDateTime("2026-08-15 10:30:00"))
    }

    @Test
    fun `纯日期串按零点格式化`() {
        assertEquals("2027-09-22 00:00", VipStatus.formatVipDateTime("2027-09-22"))
    }

    @Test
    fun `空值返回占位符`() {
        assertEquals("--", VipStatus.formatVipDateTime(null))
        assertEquals("--", VipStatus.formatVipDateTime(""))
    }

    @Test
    fun `非法输入原样返回`() {
        assertEquals("非法", VipStatus.formatVipDateTime("非法"))
    }
}
