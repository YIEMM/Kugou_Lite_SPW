package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.host.QueueSyncPolicy.When
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 追加歌曲时要不要现在就重建宿主队列（2026-12-12，交接文档三轮 X2）。
 *
 * ## 缺陷本体
 *
 * 宿主处理 `setPlaybackQueue` 时固定会重载当前曲目（字节码：`pendingSeek = null` +
 * `player.load(当前项)`），也就是**只要整队列重建，正在播的歌就从 0 秒重来、播放状态被清**。
 * 线上日志里，详情页翻页、FM 续流触发的重建有 4 次落在歌曲播放到 4 秒 / 13 秒 / 320 秒的途中
 * （位置当场回到几十毫秒，`isPlaying` 变 false）。
 *
 * ## 规则
 *
 * - 当前曲目刚起播（不到 [QueueSyncPolicy.MID_SONG_MS]）：重建丢不了几秒，照旧现在同步；
 * - 已经播开、宿主队列后面还有歌：不重建，登记下来等下次切歌再同步；
 * - 已经播开、但宿主队列后面没歌了（或读不到）：现在同步，否则这首播完就断档 ——
 *   这种情况由重建后的进度恢复兜底（见 [QueueResumePolicy]）。
 */
class QueueSyncPolicyTest {

    private fun decide(positionMs: Long?, hostHasNext: Boolean?) =
        QueueSyncPolicy.decide(positionMs, hostHasNext)

    @Test
    fun `刚起播时现在就同步`() {
        assertEquals(When.NOW, decide(0L, hostHasNext = true))
        assertEquals(When.NOW, decide(750L, hostHasNext = true))
        assertEquals(When.NOW, decide(QueueSyncPolicy.MID_SONG_MS - 1, hostHasNext = true))
    }

    @Test
    fun `已经播开且宿主队列后面还有歌：等下次切歌再同步`() {
        assertEquals(When.AT_NEXT_SWITCH, decide(QueueSyncPolicy.MID_SONG_MS, hostHasNext = true))
        assertEquals(When.AT_NEXT_SWITCH, decide(13_485L, hostHasNext = true))
        assertEquals(When.AT_NEXT_SWITCH, decide(320_163L, hostHasNext = true))
    }

    @Test
    fun `宿主队列后面没有歌了：现在就同步，不然这首播完就断档`() {
        assertEquals(When.NOW, decide(320_163L, hostHasNext = false))
    }

    @Test
    fun `读不到宿主队列还有没有下一首：现在就同步`() {
        assertEquals(When.NOW, decide(320_163L, hostHasNext = null))
    }

    @Test
    fun `读不到播放位置：现在就同步`() {
        assertEquals(When.NOW, decide(null, hostHasNext = true))
    }
}
