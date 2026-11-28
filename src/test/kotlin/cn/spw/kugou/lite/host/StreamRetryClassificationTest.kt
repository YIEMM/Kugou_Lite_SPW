package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals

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
}
