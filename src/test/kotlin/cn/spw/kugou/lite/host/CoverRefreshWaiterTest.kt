package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.host.CoverRefreshWaiter.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 假读数脚本里的一步：返回宿主队列状态里的 (id, path)，读不到返回 null。 */
private typealias ReadStep = () -> Pair<String, String>?

/**
 * 「等宿主应用队列项」的阻塞等待（TDD，第四轮；4b 更正了等待的目的）。
 *
 * 地址从空占位补上时，插件重建音源之后要自己重读封面（重建是托管加载，宿主
 * 不读）；而 `refreshCurrentCover()` 读的是播放器当前对象，所以要先等宿主
 * 处理完 `updateMediaItems`。这里用假时钟、假休眠、假读数驱动：
 * 时间只由用例推进，不读系统时钟、不真睡。
 */
class CoverRefreshWaiterTest {

    private val track = "kugou-A"
    private val path = """D:\cache\a-128.mp3"""

    /** 假时钟：只在 sleep 时前进，并记下睡了几次、总共多久。 */
    private class FakeClock {
        var now = 0L
        var sleeps = 0
        var sleptMs = 0L

        fun sleep(ms: Long) {
            now += ms
            sleeps++
            sleptMs += ms
        }
    }

    private fun ok(id: String, p: String): ReadStep = { id to p }
    private fun none(): ReadStep = { null }
    private fun boom(): ReadStep = { throw IllegalStateException("反射失败") }

    /** 按顺序吐出给定的读数；用完之后一直重复最后一个。 */
    private fun reads(vararg steps: ReadStep): () -> Pair<String, String>? {
        var i = 0
        return {
            val step = steps[minOf(i, steps.lastIndex)]
            i++
            step()
        }
    }

    private fun await(read: () -> Pair<String, String>?): Pair<Outcome, FakeClock> {
        val clock = FakeClock()
        val outcome = CoverRefreshWaiter().await(
            trackId = track,
            expectedPath = path,
            now = { clock.now },
            sleep = { clock.sleep(it) },
            read = read,
        )
        return outcome to clock
    }

    @Test
    fun `首轮读到的就是新地址时也恰好只休眠一个周期`() {
        // gate 要连续两次匹配才放行：第一次匹配只算确认中，睡一个周期再看一次
        val (outcome, clock) = await(reads(ok(track, path)))
        assertEquals(Outcome.APPLIED, outcome)
        assertEquals(1, clock.sleeps, "只该睡一个周期")
        assertEquals(HOST_APPLY_POLL_MS, clock.now)
    }

    @Test
    fun `若干轮后才匹配时每轮休眠一个周期`() {
        val (outcome, clock) = await(
            reads(none(), none(), ok(track, ""), ok(track, path), ok(track, path)),
        )
        assertEquals(Outcome.APPLIED, outcome)
        assertEquals(4, clock.sleeps)
        assertEquals(4 * HOST_APPLY_POLL_MS, clock.now)
    }

    @Test
    fun `一直不匹配时超时返回且总等待不小于上限`() {
        val (outcome, clock) = await(reads(ok(track, "")))
        assertEquals(Outcome.TIMED_OUT, outcome)
        assertTrue(clock.sleptMs >= HOST_APPLY_TIMEOUT_MS, "实际等待 ${clock.sleptMs}ms")
    }

    @Test
    fun `当前曲目已是别的时立即放弃且不休眠`() {
        val (outcome, clock) = await(reads(ok("kugou-B", path)))
        assertEquals(Outcome.SWITCHED_AWAY, outcome)
        assertEquals(0, clock.sleeps, "发现切歌后不该再睡")
    }

    @Test
    fun `等待中切歌时放弃且不再休眠`() {
        val (outcome, clock) = await(reads(ok(track, ""), ok("kugou-B", "")))
        assertEquals(Outcome.SWITCHED_AWAY, outcome)
        assertEquals(1, clock.sleeps, "只在切歌之前睡过一次")
    }

    @Test
    fun `读不到队列状态时继续等`() {
        // 读不到只算「这一刻没确认」，不是切歌：读 4 次、睡 3 次
        val (outcome, clock) = await(reads(none(), none(), ok(track, path), ok(track, path)))
        assertEquals(Outcome.APPLIED, outcome)
        assertEquals(3, clock.sleeps)
    }

    @Test
    fun `读数抛异常时按读不到处理`() {
        // 一次反射失败不该中断等待：与上一条同样的节奏，读 4 次、睡 3 次
        val (outcome, clock) = await(reads(boom(), boom(), ok(track, path), ok(track, path)))
        assertEquals(Outcome.APPLIED, outcome)
        assertEquals(3, clock.sleeps)
    }
}
