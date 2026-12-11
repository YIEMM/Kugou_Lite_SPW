package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.host.CoverEnsurePlan.Decision
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 「宿主有没有自己读到封面；没有的话什么时候兜底重读」（TDD，第四轮；4b 把截止提前到 600ms）。
 *
 * 宿主每收到一次 `refreshCurrentCover()` 都会播一次「切歌」过渡动画，所以只在
 * 宿主确实没有封面时才重读。探针只管非托管加载（宿主自己读封面的那种）；
 * 插件重建音源是托管加载，那条路不走探针，重建之后直接重读。
 *
 * 时间全部由用例传入，不读系统时钟。涉及截止的断言故意写字面量：
 * 「只探两次（400、600），连续两次没封面才重读」是这一轮的规格。
 */
class CoverEnsurePlanTest {

    private fun decide(elapsedMs: Long, hostHasNoCover: Boolean?, sameTrack: Boolean = true): Decision =
        CoverEnsurePlan.decide(elapsedMs = elapsedMs, hostHasNoCover = hostHasNoCover, sameTrack = sameTrack)

    @Test
    fun `已切歌时取消`() {
        assertEquals(Decision.CANCEL, decide(400, hostHasNoCover = true, sameTrack = false))
        // 到了截止也一样：对别的曲目重读没有意义
        assertEquals(Decision.CANCEL, decide(600, hostHasNoCover = true, sameTrack = false))
    }

    @Test
    fun `宿主已有封面时满足`() {
        assertEquals(Decision.SATISFIED, decide(0, hostHasNoCover = false))
        assertEquals(Decision.SATISFIED, decide(400, hostHasNoCover = false))
    }

    @Test
    fun `宿主已有封面时即使到了截止也满足`() {
        // 这是第四轮的核心：有封面就不重读，省掉一次过渡动画
        assertEquals(Decision.SATISFIED, decide(600, hostHasNoCover = false))
        assertEquals(Decision.SATISFIED, decide(1_200, hostHasNoCover = false))
    }

    @Test
    fun `第一次探测没有封面时继续等`() {
        // 宿主自读在 onLoaded 的协程里，400ms 时可能还没读完；太早下结论会多一次重读
        assertEquals(Decision.WAIT, decide(400, hostHasNoCover = true))
        assertEquals(Decision.WAIT, decide(599, hostHasNoCover = true))
    }

    @Test
    fun `第二次探测仍没有封面时重读`() {
        // 600ms 仍没有才认为宿主自读没成功：连续两次没封面才重读
        assertEquals(Decision.REFRESH, decide(600, hostHasNoCover = true))
        assertEquals(Decision.REFRESH, decide(1_200, hostHasNoCover = true))
    }

    @Test
    fun `读不到封面状态时第一次继续等、第二次重读`() {
        // 读不到不等于有封面：放弃重读会让「没有封面」的歌永远没有封面
        assertEquals(Decision.WAIT, decide(599, hostHasNoCover = null))
        assertEquals(Decision.REFRESH, decide(600, hostHasNoCover = null))
    }

    @Test
    fun `常量：起点 400、间隔 200、截止 600，只探两次`() {
        assertEquals(400L, ENSURE_FIRST_CHECK_MS)
        assertEquals(200L, ENSURE_POLL_MS)
        assertEquals(600L, ENSURE_DEADLINE_MS)
        // 截止恰好是第一次探测之后一个周期 —— 一共只探两次
        assertEquals(ENSURE_POLL_MS, ENSURE_DEADLINE_MS - ENSURE_FIRST_CHECK_MS)
    }
}
