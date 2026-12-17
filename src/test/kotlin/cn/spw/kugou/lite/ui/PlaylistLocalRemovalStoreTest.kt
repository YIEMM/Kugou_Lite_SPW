package cn.spw.kugou.lite.ui

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2026-12-17（A4）：进程级删歌单剔除名单在页面重建与并发确认下的行为。 */
class PlaylistLocalRemovalStoreTest {
    @BeforeTest fun setUp() = PlaylistLocalRemovalStore.resetForTest()
    @AfterTest fun tearDown() = PlaylistLocalRemovalStore.resetForTest()

    @Test
    fun `退出页面再进：确认期未结束前仍保持本地剔除`() {
        PlaylistLocalRemovalStore.markRemoved("A")
        PlaylistLocalRemovalStore.finishVerify("A")
        // 新页面的普通首屏加载（不是删除确认触发的重拉）不应解除剔除
        PlaylistLocalRemovalStore.onFreshResult()
        assertTrue("A" in PlaylistLocalRemovalStore.locallyRemoved, "确认期内的歌单退出页面再进不能闪回")
    }

    @Test
    fun `删除确认后的重拉到达：解除确认结束项，不解除仍在确认的项`() {
        PlaylistLocalRemovalStore.markRemoved("A")
        PlaylistLocalRemovalStore.finishVerify("A")
        PlaylistLocalRemovalStore.markRemoved("B") // B 还在确认中
        PlaylistLocalRemovalStore.requestUnhideOnFresh()
        PlaylistLocalRemovalStore.onFreshResult()
        assertEquals(setOf("B"), PlaylistLocalRemovalStore.locallyRemoved)
        assertFalse(PlaylistLocalRemovalStore.unhideOnFresh)
        // B 确认结束后再触发一次重拉，解除 B
        PlaylistLocalRemovalStore.finishVerify("B")
        PlaylistLocalRemovalStore.requestUnhideOnFresh()
        PlaylistLocalRemovalStore.onFreshResult()
        assertTrue(PlaylistLocalRemovalStore.locallyRemoved.isEmpty())
    }

    @Test
    fun `连续删除并发标记不会丢失任何一项`() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..40).map { i -> pool.submit { PlaylistLocalRemovalStore.markRemoved("P$i") } }
            jobs.forEach { it.get() }
        } finally { pool.shutdownNow() }
        assertEquals(40, PlaylistLocalRemovalStore.locallyRemoved.size)
    }
}
