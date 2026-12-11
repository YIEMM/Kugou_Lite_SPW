package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 切歌后「启动播放」的判定。
 *
 * ## 第一次修复（60c2174）留下的回归
 *
 * 用户反馈：加载有缓存的歌曲时会加载 2 次。
 *
 * 原因：缓存命中时走了 PlayOnly，里面调了 prepare() + play()。
 * 但宿主自己切到该曲目时已经加载过（path 一直有效），再 prepare()
 * 一次就等于第二次加载 —— 表现为重复加载 / 进度重置。
 *
 * 参考实现 Salt-Extend-Online 的 SaltPlaybackStartBindings 只在
 * onLoaded 回调里补 play()，从不调 prepare()，印证了这一点。
 */
class TrackStartPolicyTest {

    @Test
    fun `path 从空到有效时重建音频源并播放`() {
        assertEquals(TrackStartPolicy.Action.RebindAndPlay, TrackStartPolicy.decide(hadValidPath = false))
    }

    @Test
    fun `path 本来就有效时只补 play 不重载`() {
        assertEquals(TrackStartPolicy.Action.PlayOnly, TrackStartPolicy.decide(hadValidPath = true))
    }

    @Test
    fun `没有可播放地址时不启动`() {
        assertEquals(TrackStartPolicy.Action.None, TrackStartPolicy.decide(hadValidPath = false, hasPlayablePath = false))
        assertEquals(TrackStartPolicy.Action.None, TrackStartPolicy.decide(hadValidPath = true, hasPlayablePath = false))
    }

    @Test
    fun `PlayOnly 不得重新 prepare 音频源`() {
        val plan = TrackStartPolicy.plan(TrackStartPolicy.Action.PlayOnly)
        assertFalse(plan.rebuildSource, "不应重建音频源")
        assertFalse(plan.prepare, "不应再 prepare，那会造成第二次加载")
        assertTrue(plan.play, "只需补一次 play")
    }

    @Test
    fun `RebindAndPlay 才需要 prepare`() {
        val plan = TrackStartPolicy.plan(TrackStartPolicy.Action.RebindAndPlay)
        assertTrue(plan.rebuildSource)
        assertTrue(plan.prepare)
        assertTrue(plan.play)
    }

    @Test
    fun `None 什么都不做`() {
        val plan = TrackStartPolicy.plan(TrackStartPolicy.Action.None)
        assertFalse(plan.rebuildSource)
        assertFalse(plan.prepare)
        assertFalse(plan.play)
    }

    @Test
    fun `同一首在冷却期内不重复启动`() {
        val c = TrackStartPolicy.Cooldown(cooldownMs = 3_000)
        assertTrue(c.shouldStart("kugou-A", nowMs = 0), "首次切到该曲应启动")
        assertFalse(c.shouldStart("kugou-A", nowMs = 1_000), "冷却期内不重复启动")
        assertTrue(c.shouldStart("kugou-B", nowMs = 1_200), "换曲目立刻放行")
        assertTrue(c.shouldStart("kugou-A", nowMs = 4_000), "冷却过后允许再次启动")
    }

    @Test
    fun `冷却重置后同一首可立即启动`() {
        val c = TrackStartPolicy.Cooldown(cooldownMs = 3_000)
        assertTrue(c.shouldStart("kugou-A", nowMs = 0))
        assertFalse(c.shouldStart("kugou-A", nowMs = 100))
        c.reset()
        assertTrue(c.shouldStart("kugou-A", nowMs = 200))
    }

    // ---------------------------------------------------------------- 4d：切歌时地址的快照

    @Test
    fun `切歌时的地址取自快照，不看事后登记的地址`() {
        // 检测到切歌时是空占位；重绑执行前补齐线程已把有效地址登记进去
        val snapshot = SwitchPathSnapshot(trackId = "kugou-A", pathAtSwitch = "")
        assertEquals("", pathBeforeRebind(snapshot, "kugou-A", registeredPath = "C:/cache/A.flac"))
    }

    @Test
    fun `快照里地址有效时照实返回`() {
        val snapshot = SwitchPathSnapshot(trackId = "kugou-A", pathAtSwitch = "C:/cache/A.flac")
        assertEquals("C:/cache/A.flac", pathBeforeRebind(snapshot, "kugou-A", registeredPath = "C:/cache/A.flac"))
    }

    @Test
    fun `快照不是当前曲目的时回退到登记值`() {
        val snapshot = SwitchPathSnapshot(trackId = "kugou-B", pathAtSwitch = "")
        assertEquals("C:/cache/A.flac", pathBeforeRebind(snapshot, "kugou-A", registeredPath = "C:/cache/A.flac"))
    }

    @Test
    fun `没有快照时用登记值，登记也为空时按空占位`() {
        assertEquals("C:/cache/A.flac", pathBeforeRebind(null, "kugou-A", registeredPath = "C:/cache/A.flac"))
        assertEquals("", pathBeforeRebind(null, "kugou-A", registeredPath = null))
    }

    @Test
    fun `快照是空占位时启动判定与封面判定走同一条重建路径`() {
        // 两个判定都只吃 pathBeforeRebind 的结果：启动要重建，封面也要「重建后重读」
        val snapshot = SwitchPathSnapshot(trackId = "kugou-A", pathAtSwitch = "")
        val before = pathBeforeRebind(snapshot, "kugou-A", registeredPath = "C:/cache/A.flac")
        assertEquals(TrackStartPolicy.Action.RebindAndPlay, TrackStartPolicy.decide(hadValidPath = before.isNotBlank()))
        assertEquals(
            CoverRefreshPolicy.CoverAction.REBUILD_AND_REFRESH_COVER,
            CoverRefreshPolicy.coverAction(pathWasBlank = before.isBlank(), pathChanged = true, msSinceMetadataWrite = null),
        )
    }

    // ---------------------------------------------------------------- 4d：补 play 无效时兜底升级

    @Test
    fun `只补 play 的最后一次仍没在播时升级为重建音频源`() {
        assertEquals(
            DelayedPlayDecision.REBUILD,
            decideDelayedPlay(isPlaying = false, sameTrack = true, isLastAttempt = true, action = TrackStartPolicy.Action.PlayOnly),
        )
    }

    @Test
    fun `不是最后一次时仍只补 play`() {
        assertEquals(
            DelayedPlayDecision.PLAY,
            decideDelayedPlay(isPlaying = false, sameTrack = true, isLastAttempt = false, action = TrackStartPolicy.Action.PlayOnly),
        )
    }

    @Test
    fun `已经重建过音源的路径不再重建`() {
        assertEquals(
            DelayedPlayDecision.PLAY,
            decideDelayedPlay(isPlaying = false, sameTrack = true, isLastAttempt = true, action = TrackStartPolicy.Action.RebindAndPlay),
        )
    }

    @Test
    fun `播放状态未知时只补 play，不重建`() {
        // 未知则补：万一宿主其实在播，重建就是「抖动」
        assertEquals(
            DelayedPlayDecision.PLAY,
            decideDelayedPlay(isPlaying = null, sameTrack = true, isLastAttempt = true, action = TrackStartPolicy.Action.PlayOnly),
        )
    }

    @Test
    fun `已切歌或已在播放时什么都不做`() {
        for (action in listOf(TrackStartPolicy.Action.PlayOnly, TrackStartPolicy.Action.RebindAndPlay)) {
            assertEquals(DelayedPlayDecision.SKIP, decideDelayedPlay(false, sameTrack = false, isLastAttempt = true, action = action))
            assertEquals(DelayedPlayDecision.SKIP, decideDelayedPlay(true, sameTrack = true, isLastAttempt = true, action = action))
        }
    }

    @Test
    fun `shouldDelayedPlay 与 decideDelayedPlay 对「要不要动」的结论一致`() {
        for (playing in listOf(false, true, null)) {
            for (same in listOf(false, true)) {
                for (last in listOf(false, true)) {
                    val expected = shouldDelayedPlay(playing, same)
                    val actual = decideDelayedPlay(playing, same, last, TrackStartPolicy.Action.PlayOnly) != DelayedPlayDecision.SKIP
                    assertEquals(expected, actual, "isPlaying=$playing sameTrack=$same isLast=$last")
                }
            }
        }
    }
}
