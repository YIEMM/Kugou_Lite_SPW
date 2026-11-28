package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.trackIdOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * G18 队列拼贴墙：数据层动作（追加 / 插入下一首 / 移除）测试。
 *
 * 依赖全部构造注入（FmContinuation 同款），用假监听/假宿主模拟完整链路，
 * 不需要真机。锁住的行为：
 * - 追加/插入都走「先登记监听、再整体重建宿主队列」的既定顺序（不碰当前播放）
 * - 重复歌拒绝入队（Folia 在 controller 层去重的对应物）
 * - 正在播放的曲目拒绝移除
 */
class QueueWallOpsTest {

    private fun song(hash: String) = Song(
        fileName = "f-$hash", title = "t-$hash", singer = "s", hash = hash, durationSec = 1,
        imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    /** 可编程假件：记录每次调用。 */
    private class Fake {
        var watcherList: List<Song> = emptyList()
        val dropped = mutableListOf<List<Song>>()
        val appended = mutableListOf<List<Song>>()
        val hostRebuilds = mutableListOf<Pair<List<Song>, String>>()

        fun ops(current: String, hostFails: Boolean = false): QueueWallOps = QueueWallOps(
            snapshot = { watcherList },
            currentTrackId = { current },
            dropWatcher = { dead ->
                dropped.add(dead)
                watcherList = watcherList.filter { s -> dead.none { trackIdOf(it) == trackIdOf(s) } }
                watcherList
            },
            appendWatcher = { added ->
                appended.add(added)
                watcherList = watcherList + added
            },
            rebuildHost = { all, cur -> hostRebuilds.add(all to cur); !hostFails },
        )
    }

    // ------------------------------------------------ 追加

    @Test
    fun `追加登记监听后重建宿主队列`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"))
        val ops = f.ops(current = "kugou-a")
        assertTrue(ops.appendToEnd(song("c")))
        // 监听端已登记
        assertEquals(listOf("kugou-a", "kugou-b", "kugou-c"), f.watcherList.map { trackIdOf(it) })
        // 宿主重建拿到完整列表 + 当前曲目 id（保持当前播放）
        assertEquals(1, f.hostRebuilds.size)
        assertEquals(listOf("kugou-a", "kugou-b", "kugou-c"), f.hostRebuilds[0].first.map { trackIdOf(it) })
        assertEquals("kugou-a", f.hostRebuilds[0].second)
    }

    @Test
    fun `已在队列里的歌拒绝重复追加`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"))
        val ops = f.ops(current = "kugou-a")
        assertFalse(ops.appendToEnd(song("b")))
        assertTrue(f.appended.isEmpty(), "去重失败时不得触碰监听端")
        assertTrue(f.hostRebuilds.isEmpty(), "去重失败时不得重建宿主队列")
    }

    // ------------------------------------------------ 插入下一首

    @Test
    fun `插入下一首落在当前曲之后且监听端有登记`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"), song("c"))
        val ops = f.ops(current = "kugou-a")
        assertTrue(ops.insertAsNext(song("x")))
        // 宿主顺序正确：当前曲后紧跟新歌
        assertEquals(
            listOf("kugou-a", "kugou-x", "kugou-b", "kugou-c"),
            f.hostRebuilds.single().first.map { trackIdOf(it) },
        )
        assertEquals("kugou-a", f.hostRebuilds.single().second)
        // 监听端已登记新歌（登记顺序是尾部追加——切歌查表按 trackId 不受影响）
        assertTrue(f.watcherList.map { trackIdOf(it) }.contains("kugou-x"))
    }

    @Test
    fun `没有正在播放时插入退化为追加`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"))
        val ops = f.ops(current = "")
        assertTrue(ops.insertAsNext(song("x")))
        assertEquals(listOf("kugou-a", "kugou-b", "kugou-x"), f.hostRebuilds.single().first.map { trackIdOf(it) })
    }

    @Test
    fun `插入重复歌拒绝`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"))
        val ops = f.ops(current = "kugou-a")
        assertFalse(ops.insertAsNext(song("b")))
        assertTrue(f.hostRebuilds.isEmpty())
    }

    // ------------------------------------------------ 移除

    @Test
    fun `移除非当前曲会同步监听端与宿主`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"), song("c"))
        val ops = f.ops(current = "kugou-a")
        assertTrue(ops.removeAt(1))
        // 监听端剔除
        assertEquals(listOf("kugou-a", "kugou-c"), f.watcherList.map { trackIdOf(it) })
        // 宿主重建用剩余列表，当前曲保持
        assertEquals(listOf("kugou-a", "kugou-c"), f.hostRebuilds.single().first.map { trackIdOf(it) })
        assertEquals("kugou-a", f.hostRebuilds.single().second)
    }

    @Test
    fun `正在播放的曲目拒绝移除`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"))
        val ops = f.ops(current = "kugou-b")
        assertFalse(ops.removeAt(1))
        assertTrue(f.dropped.isEmpty(), "当前曲不得进剔除流程")
        assertTrue(f.hostRebuilds.isEmpty(), "拒绝时不得重建宿主队列")
    }

    @Test
    fun `移除下标越界返回false`() {
        val f = Fake()
        f.watcherList = listOf(song("a"))
        val ops = f.ops(current = "kugou-a")
        assertFalse(ops.removeAt(5))
        assertFalse(ops.removeAt(-1))
    }

    @Test
    fun `移除后只剩当前曲也照常重建`() {
        val f = Fake()
        f.watcherList = listOf(song("a"), song("b"))
        val ops = f.ops(current = "kugou-a")
        assertTrue(ops.removeAt(1))
        assertEquals(listOf("kugou-a"), f.watcherList.map { trackIdOf(it) })
        assertEquals(listOf("kugou-a"), f.hostRebuilds.single().first.map { trackIdOf(it) })
    }
}
