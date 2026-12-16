package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 原生追加（宿主 `addToPlayNext(AtQueueEnd, 曲目…)`）的两个纯判定（2026-12-13，四轮）。
 *
 * 接线见 [PlaybackBridgeNativeAppendTest]；这里只测「挑哪些歌交给宿主」和「读回来算不算生效」。
 * 判定的依据是宿主 1.20.0 的字节码（`PlaybackService.playbackQueue$lambda$0`：队列项按 **id** 认同一首）：
 * 与当前曲目同 id 的不收；队列里已有的旧项会被摘掉、挪到插入点；同一批里同 id 的只留第一个。
 */
class QueueNativeAppendTest {

    @Test
    fun `只挑宿主队列里还没有的，保持原来的顺序`() {
        val picked = QueueNativeAppend.pick(
            all = listOf("a", "b", "c", "d", "e"),
            hostIds = listOf("a", "b", "c"),
            currentId = "b",
        )

        assertEquals(listOf("d", "e"), picked)
    }

    @Test
    fun `当前曲目即使读漏了也不交给宿主（宿主会丢掉它，交给它的那份 path 还会把正在播的顶掉）`() {
        val picked = QueueNativeAppend.pick(
            all = listOf("a", "b", "c"),
            hostIds = listOf("a"),
            currentId = "b",
        )

        assertEquals(listOf("c"), picked)
    }

    @Test
    fun `同一批里同 id 的只留第一个（宿主自己也会去重，先对齐省得核对时数不对）`() {
        val picked = QueueNativeAppend.pick(
            all = listOf("a", "d", "d", "e", "d"),
            hostIds = listOf("a"),
            currentId = "a",
        )

        assertEquals(listOf("d", "e"), picked)
    }

    @Test
    fun `要追加的歌宿主队列里都已经有：没有要交的`() {
        val picked = QueueNativeAppend.pick(
            all = listOf("a", "b", "c"),
            hostIds = listOf("a", "b", "c"),
            currentId = "b",
        )

        assertTrue(picked.isEmpty())
    }

    @Test
    fun `宿主队列里混着用户自己的本地歌：不影响，照 id 比`() {
        val picked = QueueNativeAppend.pick(
            all = listOf("kugou-1", "kugou-2"),
            hostIds = listOf("local-9", "kugou-1", "local-8"),
            currentId = "kugou-1",
        )

        assertEquals(listOf("kugou-2"), picked)
    }

    @Test
    fun `读回：追加之前的队列后面正好接着刚追加的那几首，算生效`() {
        assertTrue(
            QueueNativeAppend.landed(
                before = listOf("a", "b", "c"),
                expected = listOf("d", "e"),
                hostNow = listOf("a", "b", "c", "d", "e"),
            ),
        )
    }

    @Test
    fun `读回：后面又跟了别的（紧跟着的下一批）也算生效，只要自己这批紧跟在原队列后面`() {
        assertTrue(
            QueueNativeAppend.landed(
                before = listOf("a", "b", "c"),
                expected = listOf("d", "e"),
                hostNow = listOf("a", "b", "c", "d", "e", "f"),
            ),
        )
    }

    @Test
    fun `读回：宿主还没收进去（队列没变），不算生效`() {
        assertFalse(
            QueueNativeAppend.landed(
                before = listOf("a", "b", "c"),
                expected = listOf("d", "e"),
                hostNow = listOf("a", "b", "c"),
            ),
        )
    }

    @Test
    fun `读回：只收进去一部分，不算生效`() {
        assertFalse(
            QueueNativeAppend.landed(
                before = listOf("a", "b", "c"),
                expected = listOf("d", "e"),
                hostNow = listOf("a", "b", "c", "d"),
            ),
        )
    }

    @Test
    fun `读回：顺序不对（插到了别处），不算生效`() {
        assertFalse(
            QueueNativeAppend.landed(
                before = listOf("a", "b", "c"),
                expected = listOf("d", "e"),
                hostNow = listOf("a", "d", "e", "b", "c"),
            ),
        )
    }

    @Test
    fun `读回：原队列本身变了（被换掉、被剔除），对不上号，不算生效`() {
        assertFalse(
            QueueNativeAppend.landed(
                before = listOf("a", "b", "c"),
                expected = listOf("d", "e"),
                hostNow = listOf("x", "y", "d", "e"),
            ),
        )
    }

    @Test
    fun `读回：读到的是空队列，不算生效`() {
        assertFalse(QueueNativeAppend.landed(before = listOf("a"), expected = listOf("b"), hostNow = emptyList()))
    }

    @Test
    fun `读回的时间表：第一次立刻读，最后一次不超过 600ms，总共几次`() {
        val d = QueueNativeAppend.VERIFY_DELAYS_MS

        assertEquals(0L, d.first(), "发出去之后立刻先读一次：宿主快的话就不用等")
        assertTrue(d.size in 3..5, "有界地读几次：$d")
        assertEquals(d.toList(), d.toList().sorted(), "只往后排：${d.toList()}")
        assertTrue(d.last() <= 600L, "最多等 600ms 上下：$d")
    }
}
