package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 重建音频源后「补一次延迟 play」的判定（TDD，用户报告：某首歌卡住不动，切走再切回就正常）。
 *
 * ## 现象与根因
 *
 * 用户描述：播放某首有缓存的歌时进度条不走（卡住）；切到另一首再切回来就正常。
 *
 * 日志证据（kugou-lite.log）：
 * - 卡住的那首走 `已重建音频源并播放`（RebindAndPlay）
 * - 正常的那些走 `已补启动播放（宿主已加载，只补 play 不 prepare）`（PlayOnly）
 *
 * 差别在 [PlaybackBridge.ensurePlaying]：RebindAndPlay 在同一个同步块里连续调
 * `pause → setAudioSource → prepare → play`。setAudioSource 更换音频源后宿主需要
 * **异步**加载新文件，此时立刻 prepare/play 可能落在「源切换中」的空档，play 被吞；
 * 而宿主没有任何 onLoaded/Listener 回调可挂（PlaybackBridge 只反射到 7 个动作方法），
 * 于是这一首就永久停在「已加载但未播放」。
 *
 * 用户手动「切走再切回」能恢复，正是因为那次走的是 PlayOnly（只补 play）。
 *
 * ## 对策
 *
 * 重建源后延迟一小段时间再补一次 play，把「用户手动切回」变成自动。
 * 延迟必须够长让宿主完成加载，又不能长到用户察觉卡顿。
 */
class TrackStartDelayedPlayTest {

    @Test
    fun `重建音频源后需要补一次延迟 play`() {
        assertTrue(
            trackStartNeedsDelayedPlay(TrackStartPolicy.Action.RebindAndPlay),
            "重建源后宿主异步加载，立刻的 play 可能被吞，必须补一次"
        )
    }

    @Test
    fun `只补 play 的分支同样需要延迟补`() {
        // 2026-12-05 修正：用户报「肯定」也卡住，日志显示它走的是 PlayOnly
        //（「已补启动播放…只补 play 不 prepare」）且没有任何延迟补 play 记录。
        // 说明 PlayOnly 的**单次** play 同样会被宿主吞掉——宿主此刻可能正在
        // 切换索引/刚从暂停恢复，一次 play 落空就永久停在未播放。
        // 所以两条路径都要补；区别只是延迟起点（PlayOnly 安全窗口更短）。
        assertTrue(
            trackStartNeedsDelayedPlay(TrackStartPolicy.Action.PlayOnly),
            "PlayOnly 的单次 play 也会被吞，必须补"
        )
    }

    @Test
    fun `None 分支不做任何事`() {
        assertFalse(trackStartNeedsDelayedPlay(TrackStartPolicy.Action.None))
    }

    @Test
    fun `PlayOnly 的首次补 play 应早于 RebindAndPlay`() {
        // PlayOnly 没有换源，宿主无需重新加载文件，等太久反而像卡顿；
        // RebindAndPlay 要等异步加载，必须等更久。
        val playOnly = trackStartDelayedPlayDelay(1, TrackStartPolicy.Action.PlayOnly)
        val rebind = trackStartDelayedPlayDelay(1, TrackStartPolicy.Action.RebindAndPlay)
        assertTrue(playOnly in 100..600, "PlayOnly 首次延迟应在 100-600ms，实际 " + playOnly)
        assertTrue(rebind > playOnly, "RebindAndPlay 要等异步加载，延迟必须更长")
    }

    @Test
    fun `延迟时长在合理窗口内`() {
        // 太短：宿主还没加载完，补的 play 又被吞；
        // 太长：用户听到的是一段可感知的停顿。
        assertTrue(
            TRACK_START_DELAYED_PLAY_MS in 200..2000,
            "延迟应在 200-2000ms：实际 " + TRACK_START_DELAYED_PLAY_MS
        )
    }

    @Test
    fun `补 play 有次数上限避免无限重试`() {
        assertTrue(TRACK_START_MAX_DELAYED_PLAYS in 1..3, "补 1-3 次即可，再多就是宿主真出问题了")
    }

    @Test
    fun `连续多次补 play 时保持间隔递增或相等`() {
        // 第一次 400ms，第二次 800ms（给宿主更多时间），但不能无限增长
        assertTrue(trackStartDelayedPlayDelay(1, TrackStartPolicy.Action.RebindAndPlay) > 0L)
        assertTrue(trackStartDelayedPlayDelay(2, TrackStartPolicy.Action.RebindAndPlay) >= trackStartDelayedPlayDelay(1, TrackStartPolicy.Action.RebindAndPlay))
        assertTrue(
            trackStartDelayedPlayDelay(99, TrackStartPolicy.Action.RebindAndPlay) <= TRACK_START_DELAYED_PLAY_MS * 4,
            "延迟要有上限，不能指数爆炸"
        )
    }
}
