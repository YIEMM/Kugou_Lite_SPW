package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * SDD T6b：DetailPage 成绩单入口的纯逻辑锁定。
 *
 * ## 为什么只测这两块
 *
 * 弹层本体（SongRankingSheet）与「榜」按钮渲染（DataTableRow.onRanking）都是
 * Composable，单元测试没有 Compose 运行时（项目不写 Compose UI 测试）；
 * 接线规则被抽成两个纯逻辑来测：
 *
 * 1. [rankingEntryFor] —— 哪些行挂入口：album_audio_id 非空才挂。榜单接口的
 *    歌曲没有 hash 只有 album_audio_id，而部分搜索/歌单歌曲两者都可能缺，
 *    缺 id 的行挂了入口点开也只会得到一次注定失败的请求，宁可不给入口。
 * 2. [DetailRankingSheetState] —— 弹层开关状态机：null → albumAudioId → null。
 *    DetailPage 组合体持有同一状态实例；「打开覆盖旧值、关闭归 null、
 *    空白 id 忽略」三条规则收进状态类，行内点「榜」与 onDismiss 都走它。
 */
class DetailRankingEntryTest {

    private fun song(albumAudioId: String) = Song(
        fileName = "test - song",
        title = "song",
        singer = "test",
        hash = "",
        durationSec = 200,
        imageUrl = null,
        fileSize = 0L,
        payType = 0,
        albumName = null,
        albumAudioId = albumAudioId,
    )

    // -------- 入口判定：song.albumAudioId 非空才挂「榜」 --------

    @Test
    fun `albumAudioId 非空时挂成绩单入口`() {
        assertEquals("967249675", rankingEntryFor(song("967249675")))
    }

    @Test
    fun `albumAudioId 为空不挂入口`() {
        assertNull(rankingEntryFor(song("")), "没有 album_audio_id 的行挂入口只会查出失败")
    }

    @Test
    fun `albumAudioId 空白串不挂入口`() {
        assertNull(rankingEntryFor(song("   ")), "纯空白与空串同义")
    }

    // -------- 弹层状态机：null → albumAudioId → null --------

    @Test
    fun `初始关闭 点榜打开传 album_audio_id`() {
        val st = DetailRankingSheetState()
        assertNull(st.current)
        st.open(rankingEntryFor(song("967249675"))!!)
        assertEquals("967249675", st.current)
    }

    @Test
    fun `换一首点榜覆盖旧弹层`() {
        val st = DetailRankingSheetState()
        st.open("111")
        st.open("222")
        assertEquals("222", st.current, "连点两行的「榜」应显示最后一次点的歌")
    }

    @Test
    fun `关闭归 null`() {
        val st = DetailRankingSheetState()
        st.open("111")
        st.close()
        assertNull(st.current, "关闭后必须回到关闭态，否则弹层常驻")
    }

    @Test
    fun `空白 id 打开被忽略保持关闭`() {
        val st = DetailRankingSheetState()
        st.open("  ")
        assertNull(st.current, "空白 id 没有可查的成绩单，不应打开空弹层")
    }

    @Test
    fun `关闭后可再次打开`() {
        val st = DetailRankingSheetState()
        st.open("111")
        st.close()
        st.open("333")
        assertEquals("333", st.current, "关闭再开是常规路径，不能被状态机卡死")
    }
}
