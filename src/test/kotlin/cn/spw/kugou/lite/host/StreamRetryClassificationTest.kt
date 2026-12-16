package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import cn.spw.kugou.lite.sidecar.KugouApi

// =====================================================================================
// 补流失败分类（审查 agent-24 ②）：status=3 有两副面孔。
//
// 真机日志链（2026-11-28）：KugouApi probePlayability 注释自证「连续取流触发频控，
// 全部返回 status=3」。TrackWatcher 若把一切 status=3（文案含「版权」）当确定性
// 失败置满判死，弱网/连续切歌下整张歌单被误杀——旧版靠 3 次重试冷却可恢复，
// 行为退化。频控文案（「疑似被频控」）必须归可重试；真版权（有 buy/pkg 标记，
// 文案「版权限制」）与会员/缺标识判死。
// =====================================================================================
class StreamRetryClassificationTest {

    @Test
    fun `频控失败可重试`() {
        assertEquals(
            StreamRetryPolicy.RetryClass.TRANSIENT,
            StreamRetryPolicy.classify("取流疑似被频控（稍后自动重试）"))
    }

    /**
     * 2026-12-12：酷狗风控（「本次请求需要验证」）是瞬态 —— 用户在官方客户端过完验证
     * 即恢复。文案里不能带「会员 / 版权 / 取流标识」这些字眼，否则会被判成确定性失败，
     * 一轮都不会重试；用户过了验证再切回来仍然静音。
     */
    @Test
    fun `风控失败可重试`() {
        assertEquals(
            StreamRetryPolicy.RetryClass.TRANSIENT,
            StreamRetryPolicy.classify(KugouApi.RISK_CONTROL_MESSAGE))
    }

    @Test
    fun `真版权判死`() {
        assertEquals(
            StreamRetryPolicy.RetryClass.DETERMINISTIC,
            StreamRetryPolicy.classify("该曲目受版权限制（可尝试收藏后再播放）"))
    }

    @Test
    fun `会员判死`() {
        assertEquals(
            StreamRetryPolicy.RetryClass.DETERMINISTIC,
            StreamRetryPolicy.classify("该曲目需要酷狗会员"))
    }

    @Test
    fun `网络类错误可重试`() {
        assertEquals(
            StreamRetryPolicy.RetryClass.TRANSIENT,
            StreamRetryPolicy.classify("无可用地址"))
        assertEquals(
            StreamRetryPolicy.RetryClass.TRANSIENT,
            StreamRetryPolicy.classify("未知原因"))
    }

    @Test
    fun `缺流标识判死`() {
        assertEquals(
            StreamRetryPolicy.RetryClass.DETERMINISTIC,
            StreamRetryPolicy.classify("响应缺取流标识"))
    }

    /**
     * 2026-12-12：边车没起来的失败文案（[KugouApi.SIDECAR_DOWN_ERROR]）要被认出来 ——
     * 它是「等边车」，不是曲目自己的问题（见 [StreamRetryPolicyTest] 的「等边车」几条）。
     * 别的失败不能被误认：网络、风控、版权这些跟边车在不在没关系。
     */
    @Test
    fun `边车没起来算等边车，别的失败不算`() {
        assertEquals(StreamRetryPolicy.RetryClass.TRANSIENT, StreamRetryPolicy.classify(KugouApi.SIDECAR_DOWN_ERROR))
        assertTrue(StreamRetryPolicy.sidecarDown(KugouApi.SIDECAR_DOWN_ERROR))
        assertTrue(StreamRetryPolicy.sidecarDown("在线服务未启动：原生库加载失败"), "带原因的完整文案也算")
        for (err in listOf("无可用地址", "未知原因", KugouApi.RISK_CONTROL_MESSAGE, "该曲目需要酷狗会员")) {
            assertFalse(StreamRetryPolicy.sidecarDown(err), err)
        }
    }
}
