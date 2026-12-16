package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 整体重建宿主队列之后把当前曲目恢复原样（2026-12-12，交接文档三轮 X2 / F1）。
 *
 * ## 缺陷本体
 *
 * 宿主处理 `setPlaybackQueue` 时固定重载当前曲目：位置回到 0、播放状态被清。
 * - `removeFromQueue` 重建之后调的是 `prepare()`，而它在播放器层就是 `seek(0)`、不起播：
 *   刚点的歌被按停在 0 秒（真机日志一停 6–25 秒）；
 * - 追加队列（`appendToQueue`）重建之后什么都不补：播到一半的歌从 0 秒重来，`isPlaying` 变 false。
 *
 * ## 规则
 *
 * 重建 → 位置播过一小段就 `seekTo` → 原来在播就 `play`（**不调 prepare**）→
 * 过 0.6 / 1.2 / 2.0 / 3.2 秒各复查一次：位置还落在目标前面就再补一次 seek（连带着补 play）。
 * 复查需要，是因为宿主的挂起 seek 可能被丢弃（它记的是曲目实例，重建后实例换了）。
 *
 * 复查**不**无条件补 play：位置已经到位却没在播，分不清是「重建把它停了」还是「用户自己按了暂停」，
 * 后者补上去就是把用户的暂停顶掉。所以只有位置落后（重建的损失还没补回来）才是证据；
 * 刚起播的那一场没有位置可对，只在第一次复查补一次。
 */
class QueueRebuildResumeTest {

    private class Item(val id: String) {
        override fun toString(): String = id
    }

    private class Harness(val ctrl: Any) {
        val ops = HostQueueOps(ctrl)
        val scheduled = ArrayList<Pair<Long, Runnable>>()
        var observe: () -> QueueObservation = { QueueObservation(sameTrack = true, positionMs = null, hostPlaying = null) }
        fun rebuild(scene: QueueResumePolicy.Scene?) = QueueRebuildResume.rebuild(
            ops, listOf(Item("a"), Item("b"), Item("c")), startIndex = 1, scene = scene,
            schedule = { delayMs, task -> scheduled += delayMs to task },
            observe = { observe() },
        )
        fun runAllRechecks() = scheduled.forEach { it.second.run() }
    }

    private fun scene(positionMs: Long, wasPlaying: Boolean) =
        QueueResumePolicy.Scene("kugou-A", positionMs, wasPlaying)

    private fun callsOf(h: Harness): List<String> = (h.ctrl as FakeHostController).calls

    @Test
    fun `歌中途且在播：重建后 seek 回原位置并起播，不调 prepare`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(30_000L, wasPlaying = true))
        assertEquals(listOf("set:3:1", "seek:30000", "play"), callsOf(h))
    }

    @Test
    fun `刚起播且在播：重建后只起播，不 seek`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(500L, wasPlaying = true))
        assertEquals(listOf("set:3:1", "play"), callsOf(h))
    }

    @Test
    fun `原来暂停在歌中途：只 seek 不起播，不能替用户放歌`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(30_000L, wasPlaying = false))
        assertEquals(listOf("set:3:1", "seek:30000"), callsOf(h))
    }

    @Test
    fun `读不到当前曲目时只重建，不乱动播放`() {
        val h = Harness(FakeHostController())
        h.rebuild(null)
        assertEquals(listOf("set:3:1"), callsOf(h))
        assertTrue(h.scheduled.isEmpty(), "没有现场就没有复查")
    }

    @Test
    fun `重建后按 0_6 1_2 2_0 3_2 秒各安排一次复查`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(30_000L, wasPlaying = true))
        assertEquals(QueueRebuildResume.RECHECK_DELAYS_MS.toList(), h.scheduled.map { it.first })
    }

    @Test
    fun `复查发现 seek 没生效：再补一次 seek，宿主没在播也补 play`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(13_485L, wasPlaying = true))
        // 真机 14:43 那一次：重建后位置回到一百多毫秒，isPlaying=false
        h.observe = { QueueObservation(sameTrack = true, positionMs = 127L, hostPlaying = false) }
        h.scheduled.first().second.run()
        assertEquals(listOf("set:3:1", "seek:13485", "play", "seek:13485", "play"), callsOf(h))
    }

    @Test
    fun `已经恢复到位之后剩下的复查什么都不做`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(13_485L, wasPlaying = true))
        val afterRebuild = callsOf(h).toList()
        h.observe = { QueueObservation(sameTrack = true, positionMs = 15_000L, hostPlaying = true) }
        h.runAllRechecks()
        assertEquals(afterRebuild, callsOf(h))
    }

    @Test
    fun `复查时已经切到别的歌：不再碰它`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(13_485L, wasPlaying = true))
        val afterRebuild = callsOf(h).toList()
        h.observe = { QueueObservation(sameTrack = false, positionMs = 127L, hostPlaying = false) }
        h.runAllRechecks()
        assertEquals(afterRebuild, callsOf(h), "别的歌停在开头是正常的，不能把它 seek 走")
    }

    @Test
    fun `已经恢复位置但宿主没在播：不再补 play（分不清是不是用户自己按了暂停）`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(30_000L, wasPlaying = true))
        val afterRebuild = callsOf(h).toList()
        h.observe = { QueueObservation(sameTrack = true, positionMs = 30_200L, hostPlaying = false) }
        h.runAllRechecks()
        assertEquals(afterRebuild, callsOf(h), "位置已经到位：这时候没在播，多半是用户按了暂停")
    }

    @Test
    fun `刚起播的那一场：只在第一次复查补一次 play`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(500L, wasPlaying = true))
        // 重建后宿主没自己续播，位置也还在开头（没有位置可对）
        h.observe = { QueueObservation(sameTrack = true, positionMs = 620L, hostPlaying = false) }
        h.runAllRechecks()
        assertEquals(listOf("set:3:1", "play", "play"), callsOf(h), "之后的复查不再补：再往后就没法排除是用户按了暂停")
    }

    @Test
    fun `宿主连 setPlaybackQueue 都没有：什么都不做`() {
        val ctrl = NoSetQueueHostController()
        QueueRebuildResume.rebuild(
            HostQueueOps(ctrl), listOf(Item("a")), startIndex = 0, scene(30_000L, wasPlaying = true),
            schedule = { _, _ -> }, observe = { QueueObservation(true, null, null) },
        )
        assertTrue(ctrl.calls.isEmpty(), "队列都没换，没有可恢复的")
    }

    @Test
    fun `读不到位置时复查不乱 seek`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(30_000L, wasPlaying = true))
        val afterRebuild = callsOf(h).toList()
        h.observe = { QueueObservation(sameTrack = true, positionMs = null, hostPlaying = true) }
        h.runAllRechecks()
        assertEquals(afterRebuild, callsOf(h))
    }

    @Test
    fun `没有 seekTo 的旧宿主：至少保证原来在播的重新起播`() {
        val ctrl = LegacyHostController()
        val h = Harness(ctrl)
        h.rebuild(scene(30_000L, wasPlaying = true))
        assertEquals(listOf("set:3:1", "play"), ctrl.calls)
        // 复查时位置对不上也没法 seek（没有这个方法），只补 play
        h.observe = { QueueObservation(sameTrack = true, positionMs = 127L, hostPlaying = false) }
        h.scheduled.first().second.run()
        assertEquals(listOf("set:3:1", "play", "play"), ctrl.calls)
    }

    @Test
    fun `原来暂停的复查时也不起播`() {
        val h = Harness(FakeHostController())
        h.rebuild(scene(30_000L, wasPlaying = false))
        h.observe = { QueueObservation(sameTrack = true, positionMs = 127L, hostPlaying = false) }
        h.runAllRechecks()
        assertEquals(listOf("set:3:1", "seek:30000", "seek:30000", "seek:30000", "seek:30000", "seek:30000"), callsOf(h))
    }
}
