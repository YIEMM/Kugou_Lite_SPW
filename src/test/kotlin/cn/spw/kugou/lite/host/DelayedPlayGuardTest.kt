package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 补 play 前的「要不要补」判定（TDD，P3：用 isPlaying() 把盲补变成确认后补）。
 *
 * ## 背景
 *
 * 用户报过两次「某首歌卡住不动、进度条不走」（河南浪漫宣言 / 肯定）。
 * 排查结论是切歌后宿主把那次 play() 吞了，于是加了「延迟补 play」。
 *
 * 但那时拿不到真实播放状态，只能**盲补**：不管宿主是否已经在播，到点就再 play() 一次。
 * 盲补有两个副作用：
 *   1. 正常播放时多余地 play()，会打断刚开始的播放（用户感知为「卡一下」）；
 *   2. 补的次数只能靠上限硬压（2 次），压不住也不能再补。
 *
 * 宿主 1.20.0 新增 `Playback.isPlaying()`（@SinceApi("1.20.0", "0.1.0-dev24")），
 * 可以问宿主「现在到底在不在播」，从而只在**真的没播**时才补。
 *
 * ## 判定规则
 *
 * - 已在播放 → 不补（避免打断）
 * - 未播放   → 补（这才是卡住的情况）
 * - 查询失败（老宿主 / API 抛异常）→ 退回盲补，不能因为查不到就不补
 */
class DelayedPlayGuardTest {

    @Test
    fun `已在播放时不补`() {
        assertFalse(
            shouldDelayedPlay(isPlaying = true),
            "宿主说在播就别再 play()，那会打断刚开始的播放"
        )
    }

    @Test
    fun `未播放时要补`() {
        assertTrue(
            shouldDelayedPlay(isPlaying = false),
            "宿主说没在播，正是卡住的情况，必须补"
        )
    }

    @Test
    fun `查不到播放状态时退回盲补`() {
        // 老宿主没有 isPlaying()，或调用抛异常 —— 此时不能因为「不知道」就不补，
        // 否则等于把之前修好的「卡住」问题退回去。
        assertTrue(
            shouldDelayedPlay(isPlaying = null),
            "状态未知时保守补一次，比不补安全"
        )
    }

    @Test
    fun `补 play 前要确认还是同一首`() {
        // 用户可能已经切走了；对旧曲目补 play 会把新歌打断，比不补更糟。
        assertTrue(shouldDelayedPlay(isPlaying = false, sameTrack = true))
        assertFalse(shouldDelayedPlay(isPlaying = false, sameTrack = false))
    }

    @Test
    fun `已切歌时即使未播放也不补`() {
        // 未播放 + 已切歌：说明用户主动切走了，不该对新歌之外的曲目动手。
        assertFalse(
            shouldDelayedPlay(isPlaying = false, sameTrack = false),
            "已切歌就不要对旧曲目补 play"
        )
    }
}
