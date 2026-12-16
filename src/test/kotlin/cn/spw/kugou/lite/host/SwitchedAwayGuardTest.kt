package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 重建音源之前要确认「宿主还停在这一首上」（TDD，2026-12-12，交接文档 HANDOFF-bugfix §4）。
 *
 * ## 缺陷本体
 *
 * 切歌监听处理一次切歌要经过：预取歌词 → 命中缓存 / 取流 + 下载 → 更新队列项 → 重建音源。
 * 慢的时候这几步加起来有好几秒，而这期间轮询线程是被占着的 —— 用户此刻点了别的歌
 * （或又切了一首），监听察觉不到，等它做完手上的活，会把**旧曲目**的音源重建出来，
 * 把用户刚点的那首顶掉。
 *
 * 真机日志（旧包，17:12）：`17:12:49.939 检测到切歌「银河与星斗」` → `17:12:53.811 用户点了
 * 另一首、新队列已建好` → `17:12:54.601 旧曲目的「已补启动播放」才落地`。那次只是补 play，
 * 无伤；同一条路径换成「重建音源」就是放错歌。
 *
 * 文件里有封面可重读时 [CoverRefreshWaiter] 的等待自带这道检查；没有封面、或者纯直链
 * （没有本地文件）时不走那条等待，以前就没人管。判定见 [switchedAway]。
 */
class SwitchedAwayGuardTest {

    private val x = "kugou-8A1516CDE6354A097E7F5393BCC4F13C"
    private val y = "kugou-4787B1D00DAF2B4B60DBA61270D20D20"

    @Test
    fun `宿主已经停在别的曲目上时算切走了`() {
        assertTrue(switchedAway(hostTrackId = y, expectedTrackId = x))
    }

    @Test
    fun `宿主还停在这一首上时不算`() {
        assertFalse(switchedAway(hostTrackId = x, expectedTrackId = x))
    }

    @Test
    fun `读不到当前曲目时不算切走`() {
        // 读不到只说明这一刻宿主状态拿不到；当成切走会把本该做的重建丢掉，表现为切过去没声音。
        // 与 CoverRefreshGate 的「id 读不到不等于切歌」同一条口径。
        assertFalse(switchedAway(hostTrackId = null, expectedTrackId = x))
        assertFalse(switchedAway(hostTrackId = "", expectedTrackId = x))
    }

    @Test
    fun `与 CoverRefreshGate 的取消判定是同一条口径`() {
        // 等待那条路（有封面可重读）靠 gate 的第 1 条规则取消；两条路口径必须一致，
        // 否则同一时刻「有封面的歌取消、没封面的歌照常重建」
        val gate = CoverRefreshGate(timeoutMs = 600L)
        for (host in listOf(null, "", y, x)) {
            val decision = gate.decide(nowMs = 0L, hostTrackId = host, hostPath = "", expectedTrackId = x, expectedPath = "/p")
            val gateCancelled = decision == CoverRefreshGate.Decision.CANCEL
            assertEquals(switchedAway(host, x), gateCancelled, "host=$host")
        }
    }
}
