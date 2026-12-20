package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * T-E（MD3 适配）评论弹层开关状态机 [DetailCommentsSheetState]：null → 歌 → null。
 *
 * 与 [DetailRankingEntryTest] 锁成绩单弹层的理由相同：行内「查看评论」与弹层 onClose
 * 共用这一份状态，开关规则只许在这里定义一次，不许在两处各写一遍漂移。
 */
class DetailCommentsEntryTest {

    private fun song(hash: String) = Song(
        fileName = "x - $hash", title = hash, singer = "x", hash = hash,
        durationSec = 200, imageUrl = null, fileSize = 0L, payType = 0, albumName = null,
    )

    /** 初始关闭；右键「查看评论」后 current 就是被点的那首歌。 */
    @Test
    fun `初始关闭 点查看评论后打开为该歌`() {
        val st = DetailCommentsSheetState()
        assertNull(st.current)
        val s = song("C1")
        st.open(s)
        assertEquals(s, st.current)
    }

    /** 弹层开着时点另一首的「查看评论」：覆盖而不是忽略（用户点的最新一次生效）。 */
    @Test
    fun `换一首点查看评论覆盖旧弹层`() {
        val st = DetailCommentsSheetState()
        st.open(song("C1"))
        val s2 = song("C2")
        st.open(s2)
        assertEquals(s2, st.current)
    }

    /** 关闭后归 null；重复关闭不崩（弹层 onDismiss 与页面销毁都可能触发）。 */
    @Test
    fun `关闭后归null 重复关闭不崩`() {
        val st = DetailCommentsSheetState()
        st.open(song("C1"))
        st.close()
        assertNull(st.current)
        st.close()
        assertNull(st.current)
    }

    /** 防御：null 入参忽略——不得把已打开的弹层关掉，也不得在关闭态下凭空打开。 */
    @Test
    fun `null入参忽略 不关已开的弹层也不凭空打开`() {
        val st = DetailCommentsSheetState()
        st.open(null)
        assertNull(st.current, "关闭态下 null 入参不得打开")
        val s = song("C1")
        st.open(s)
        st.open(null)
        assertEquals(s, st.current, "null 入参不得把已打开的弹层关掉")
    }
}
