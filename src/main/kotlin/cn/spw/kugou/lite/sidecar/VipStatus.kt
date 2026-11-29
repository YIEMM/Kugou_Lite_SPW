package cn.spw.kugou.lite.sidecar

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 会员状态展示辅助（移植自 MD3 lib/modules/user/vip_status.dart，上游测试先例
 * test/modules/user/vip_status_test.dart）。
 *
 * 酷狗 `/user/vip/detail` 响应结构：`data.busi_vip[]` 为各业务线会员，每项含
 * product_type（"tvip"=畅听 / "svip"=概念）、is_vip（0/1）、vip_begin_time、
 * vip_end_time。通信与签名全部在 rust 边车（user.rs 的 handle_vip_detail，
 * 路由 /user/vip/detail），本对象只做**纯展示逻辑**、不碰网络，便于单测
 * （R17：Kotlin 层不发酷狗请求；R16：测试先于实现）。
 */
object VipStatus {

    /**
     * 从 busi_vip 列表里找到指定 [productType] 且已开通（is_vip==1）的会员项。
     *
     * ## 为什么必须取「最晚到期」而不是第一条（根因）
     *
     * 同一业务线可能同时存在**多条**已开通记录——例如每日签到领取的 1 天
     * 畅听会员与购买的长期畅听会员会在 busi_vip 里各占一条。取数组第一条
     * 会把签到领的短期会员当成最终状态展示（MD3 上游真机案例：账号购买的
     * 畅听 VIP 有效期至 2027-09-22，用户中心却显示「23小时后到期」）。
     * 因此必须遍历全部匹配项，取 vip_end_time **最晚**的一条——它才是该
     * 业务线当前生效的最终权益。
     *
     * @param busiVipNode 响应里 `data.busi_vip` 的原始 JSON 节点（JsonLite 树）；
     *   null / 缺失 / 非数组都视为空。
     * @return 匹配的会员项；找不到返回 null。所有匹配项的 vip_end_time 均无法
     *   解析时退回第一个匹配项（MD3「首个匹配项先占位」语义，避免整条记录
     *   被格式问题抹掉）。
     */
    fun findActiveBusiVip(busiVipNode: Any?, productType: String): Map<String, Any?>? {
        val list = JsonLite.asArray(busiVipNode) ?: return null
        var best: Map<String, Any?>? = null
        var bestEnd: LocalDateTime? = null
        for (item in list) {
            val b = JsonLite.asObject(item) ?: continue
            if (JsonLite.asInt(b["is_vip"]) != 1) continue
            if (JsonLite.asString(b["product_type"]) != productType) continue
            val end = parseVipEndTime(b["vip_end_time"])
            if (best == null) {
                // 首个匹配项先占位（其 vip_end_time 可能缺失或无法解析）
                best = b
                bestEnd = end
            } else if (end != null && (bestEnd == null || end.isAfter(bestEnd))) {
                best = b
                bestEnd = end
            }
        }
        return best
    }

    /**
     * 解析 vip_end_time（接口返回形如 "2027-09-22 00:00:00"）。
     * 空值或解析失败返回 null；纯日期串（"2027-09-22"）按当天零点处理，
     * 对齐 Dart DateTime.tryParse 的宽松语义。
     */
    private fun parseVipEndTime(value: Any?): LocalDateTime? {
        val s = JsonLite.asString(value)?.trim()
        if (s.isNullOrEmpty()) return null
        val iso = s.replaceFirst(' ', 'T')
        val dt = runCatching { LocalDateTime.parse(iso) }.getOrNull()
        if (dt != null) return dt
        return runCatching { LocalDate.parse(iso).atStartOfDay() }.getOrNull()
    }

    /**
     * 相对到期时间文案（MD3 formatVipExpireText / EchoMusic getVipExpireText）。
     *
     * @param endTime 形如 "2026-08-16 10:30:00"；无值或解析失败返回 null。
     * @param now 当前时间，默认取系统时钟；单测注入固定值避免真实时钟抖动。
     */
    fun formatVipExpireText(endTime: String?, now: LocalDateTime = LocalDateTime.now()): String? {
        if (endTime.isNullOrEmpty()) return null
        val expire = parseVipEndTime(endTime) ?: return null
        val diff = Duration.between(now, expire)
        if (diff.isNegative) return "已过期"
        val days = diff.toDays()
        val hours = diff.toHours()
        val minutes = diff.toMinutes()
        return when {
            days > 365 -> "${days / 365}年后到期"
            days > 30 -> "${days / 30}个月后到期"
            days > 0 -> "${days}天后到期"
            hours > 0 -> "${hours}小时后到期"
            minutes > 0 -> "${minutes}分钟后到期"
            else -> "即将到期"
        }
    }

    /**
     * 精确时间格式化 `yyyy-MM-dd HH:mm`（MD3 formatVipDateTime / EchoMusic
     * formatVipDate）。空值返回 "--"；非法输入原样返回字符串。
     * Locale.ROOT（N19）：避免默认 Locale 产出非 ASCII 数字。
     */
    fun formatVipDateTime(value: Any?): String {
        val s = JsonLite.asString(value)?.trim()
        if (s.isNullOrEmpty()) return "--"
        val d = parseVipEndTime(s) ?: return s
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).format(d)
    }
}
