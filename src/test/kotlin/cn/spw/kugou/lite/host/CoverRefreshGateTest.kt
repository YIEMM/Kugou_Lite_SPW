package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.host.CoverRefreshGate.Decision
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 「宿主把新地址用上了没有」的状态机（TDD，第二轮；4b 更正了它的用途）。
 *
 * ## 背景
 *
 * 第一轮只解决了「要不要重读」：地址由插件补上时，补完**立刻**调
 * `refreshCurrentCover()`。真机把它证伪了：日志里有「已请求宿主重读封面」，
 * 宿主底栏和 SMTC 仍是 ♪ 占位图。
 *
 * 反汇编宿主 1.20.0 查实：`updateMediaItems` 只是往命令通道里投一条**异步命令**，
 * 处理到它时才把新地址换进 `player.currentMediaItem`；而 `refreshCurrentCover()`
 * 读的正是 `player.currentMediaItem`。立刻去读，命令还在排队 → 读到旧对象
 * （path 是空占位）→ 没封面，之后没人再触发重读 → 永久占位。
 *
 * ## 判定
 *
 * 有界地等「宿主队列里的当前曲目已是本曲、且 path 等于刚下发的地址」，连续两次
 * 满足才放行；期间已切歌则取消；到上限也放行（不再等）。
 *
 * 现在的用途：地址从空占位补上时，插件重建音源之后要自己重读封面（重建是托管
 * 加载，宿主不读）。先等宿主把队列项用上，再重建、再重读，那次重读才读得到新
 * 地址。阻塞式的用法见 `CoverRefreshWaiter`。
 *
 * 时间全部由用例传入（nowMs），不读系统时钟、不 sleep。
 */
class CoverRefreshGateTest {

    private val track = "kugou-A"
    private val path = """D:\cache\a-128.mp3"""

    /** 期望值固定，让用例只关注「时刻」与「宿主此刻的读数」。 */
    private fun CoverRefreshGate.read(
        nowMs: Long,
        hostTrackId: String?,
        hostPath: String?,
    ): Decision = decide(
        nowMs = nowMs,
        hostTrackId = hostTrackId,
        hostPath = hostPath,
        expectedTrackId = track,
        expectedPath = path,
    )

    @Test
    fun `宿主一上来读到的就是新地址时，第一次仍等待、下一次仍满足才重读`() {
        val g = CoverRefreshGate()
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, path), "第一次满足：再多等一个轮询周期")
        assertEquals(Decision.REFRESH_NOW, g.read(HOST_APPLY_POLL_MS, track, path), "连续第二次满足：重读")
    }

    @Test
    fun `地址还没被宿主应用时一直等待，到超时那次才兜底重读`() {
        // 默认超时；每 100ms 轮询一次，path 一直是空占位
        val g = CoverRefreshGate()
        var now = 0L
        while (now < HOST_APPLY_TIMEOUT_MS - 1) {
            assertEquals(Decision.KEEP_WAITING, g.read(now, track, ""), "t=$now 还没到超时，不该兜底")
            now += HOST_APPLY_POLL_MS
        }
        assertEquals(Decision.KEEP_WAITING, g.read(HOST_APPLY_TIMEOUT_MS - 1, track, ""))
        assertEquals(Decision.REFRESH_NOW, g.read(HOST_APPLY_TIMEOUT_MS, track, ""))
    }

    @Test
    fun `已切到另一首时取消，不再重读`() {
        val g = CoverRefreshGate()
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, ""))
        assertEquals(Decision.CANCEL, g.read(100, "kugou-B", ""))
    }

    @Test
    fun `读不到当前曲目时不算切歌，继续等待`() {
        val g = CoverRefreshGate()
        assertEquals(Decision.KEEP_WAITING, g.read(0, null, null))
        assertEquals(Decision.KEEP_WAITING, g.read(100, "", ""))
        // path 看着对了也不算：id 读不到就无法确认「当前就是这一首」
        assertEquals(Decision.KEEP_WAITING, g.read(200, null, path))
        assertEquals(Decision.KEEP_WAITING, g.read(300, "", path))
    }

    @Test
    fun `只满足过一次又不满足时不触发，要重新连续满足两次`() {
        val g = CoverRefreshGate(timeoutMs = 1_000)
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, path), "第一次满足")
        assertEquals(Decision.KEEP_WAITING, g.read(100, track, ""), "又不满足了：不触发")
        assertEquals(Decision.KEEP_WAITING, g.read(200, track, path), "重新算第一次满足")
        assertEquals(Decision.REFRESH_NOW, g.read(300, track, path), "重新连续第二次满足：重读")
    }

    @Test
    fun `超时边界：差一毫秒继续等，恰好到点兜底重读`() {
        val g = CoverRefreshGate(timeoutMs = 1_000)
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, ""), "首次调用记起点")
        assertEquals(Decision.KEEP_WAITING, g.read(999, track, ""))
        assertEquals(Decision.REFRESH_NOW, g.read(1_000, track, ""))
    }

    @Test
    fun `超时从第一次判定的时刻算起，而不是从 0 算起`() {
        val g = CoverRefreshGate(timeoutMs = 1_000)
        assertEquals(Decision.KEEP_WAITING, g.read(5_000, track, ""), "首次调用记起点")
        assertEquals(Decision.KEEP_WAITING, g.read(5_999, track, ""))
        assertEquals(Decision.REFRESH_NOW, g.read(6_000, track, ""))
    }

    @Test
    fun `超时那一刻已经切歌时是取消，而不是兜底重读`() {
        val g = CoverRefreshGate(timeoutMs = 1_000)
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, ""))
        assertEquals(Decision.CANCEL, g.read(1_000, "kugou-B", path))
    }

    @Test
    fun `超时后才第一次满足时仍多等一个周期，下一次必触发`() {
        val g = CoverRefreshGate(timeoutMs = 1_000)
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, ""))
        assertEquals(Decision.KEEP_WAITING, g.read(1_000, track, path), "超时后才第一次满足：仍多等一个周期")
        assertEquals(Decision.REFRESH_NOW, g.read(1_100, track, path))
    }

    @Test
    fun `超时后第一次满足、下一次又不满足时下一次兜底重读，不会无限等下去`() {
        val g = CoverRefreshGate(timeoutMs = 1_000)
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, ""))
        assertEquals(Decision.KEEP_WAITING, g.read(1_000, track, path))
        assertEquals(Decision.REFRESH_NOW, g.read(1_100, track, ""), "已过超时且不再满足：兜底重读，不能再等")
    }

    @Test
    fun `满足过一次之后切歌：取消，不重读`() {
        val g = CoverRefreshGate()
        assertEquals(Decision.KEEP_WAITING, g.read(0, track, path))
        assertEquals(Decision.CANCEL, g.read(100, "kugou-B", path))
    }

    @Test
    fun `常量：轮询 100 毫秒、超时 600 毫秒`() {
        // 轮询间隔由真机验证方（lead）指定，改它要连同真机日志一起改。
        // 超时上限 2026-12-12 由 2500ms 翻为 600ms：线上日志 79 次等待里 77 次
        // 不超过 171ms，原先的上限只在两次宿主卡顿时有意义，却让那两次多白等近两秒。
        // 理由与取舍见 CoverRefreshGate.kt 里 HOST_APPLY_TIMEOUT_MS 的注释。
        assertEquals(100L, HOST_APPLY_POLL_MS)
        assertEquals(600L, HOST_APPLY_TIMEOUT_MS)
    }
}
