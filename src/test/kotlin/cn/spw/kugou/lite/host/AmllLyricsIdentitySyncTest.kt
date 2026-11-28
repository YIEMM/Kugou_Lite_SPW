package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.ObjectName
import javax.management.openmbean.CompositeData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// =====================================================================================
// 歌词身份同步契约（真机缺陷 2026-11-28 22:19-22:21，快速切歌场景）。
//
// ## 缺陷机制（日志取证）
//
//   22:21:41.611 已提交 TTML + 底栏（kugou-5471…）
//   22:21:43.127 [amll] 身份未就绪或已切歌，暂不提交：选择=kugou-5471… 当前=kugou-4EA4…
//   22:21:43.639 已提交 TTML + 底栏（kugou-4EA4…）
//
// TTML 实际提交的是 4EA4，但 offerLyrics 缓存挂的还是 5471 —— 外部模式下
// AMLL 只读 getLyrics()，其身份门禁（sessionId/trackRevision/uri 与 Snapshot
// 全等）永远匹配不上 → AMLL 读到 null → 歌词全空（G8 症状A 同源）。
//
// ## 契约
//
// 1. Lyrics 属性的门禁以「当前 Snapshot.uri == pendingLyrics.trackId」为唯一
//    判据：只要挂的歌词就是当前曲目，就返回；绝不因 offer 与 publish 的到达
//    顺序抖动而丢歌词。
// 2. AMLL 需要的 trackRevision/sessionId 字段值必须取自当前 Snapshot 同源变量，
//    保证与 Snapshot 全等（AMLL 端全等校验才能通过）。
// 3. 快速连切 N 次后，最终 getLyrics 必须返回最后一首的歌词（幂等收敛）。
// =====================================================================================
class AmllLyricsIdentitySyncTest {

    private val server = ManagementFactory.getPlatformMBeanServer()

    @BeforeTest
    fun setUp() {
        runCatching { AmllExternalPlayback.reset() }
        runCatching { AmllExternalPlayback.close() }
        runCatching { if (server.isRegistered(NAME)) server.unregisterMBean(NAME) }
    }

    @AfterTest
    fun tearDown() {
        runCatching { AmllExternalPlayback.reset() }
        runCatching { AmllExternalPlayback.close() }
        runCatching { if (server.isRegistered(NAME)) server.unregisterMBean(NAME) }
    }

    private fun lyrics(): CompositeData? =
        runCatching { server.getAttribute(NAME, "Lyrics") as? CompositeData }.getOrNull()

    private fun publishCurrent(trackId: String) {
        AmllExternalPlayback.start()
        AmllExternalPlayback.publish(trackId, "标题", "歌手", "专辑", 200_000, 0, true)
    }

    private companion object {
        val NAME: ObjectName =
            ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=" + AmllExternalPlayback.PROVIDER)
    }

    @Test
    fun `TTML 已提交给 B 但 offerLyrics 缓存还是 A 时 getLyrics 必须返回 B 的歌词`() {
        // 复刻日志时序：先播 A，缓存挂了 A 的歌词；切到 B（publish 换曲 bump），
        // B 的 TTML 提交成功后才 offerLyrics(B)——中间窗口里 getLyrics 返回 null。
        publishCurrent("kugou-5471")
        AmllExternalPlayback.offerLyrics("kugou-5471", "<tt id='A'/>")
        assertNotNull(lyrics(), "A 在播时歌词必须可读")

        // 切到 B：Snapshot uri 变了，A 的歌词必须立即失效（不许错配到上一首，R5）
        publishCurrent("kugou-4EA4")
        assertNull(lyrics(), "换曲后旧歌歌词必须失效（防错配）")

        // B 的 offerLyrics 到达：必须立即可读，且字段与当前 Snapshot 全等
        AmllExternalPlayback.offerLyrics("kugou-4EA4", "<tt id='B'/>")
        val doc = lyrics()
        assertNotNull(doc, "当前曲的歌词缓存就位后必须可读（此前此窗口返回 null → 歌词全空）")
        assertEquals("<tt id='B'/>", doc!!.get("content"))
        assertEquals("kugou-4EA4", doc.get("uri"))
    }

    @Test
    fun `快速连续切歌五次最终 getLyrics 返回最后一首`() {
        val ids = (1..5).map { "kugou-R" + it }
        ids.forEachIndexed { i, id ->
            publishCurrent(id)
            AmllExternalPlayback.offerLyrics(id, "<tt id='" + (i + 1) + "'/>")
            val doc = lyrics()
            assertNotNull(doc, "第 " + (i + 1) + " 次切歌后歌词必须立即可读")
            assertEquals(id, doc!!.get("uri"), "歌词必须跟住最新曲目")
        }
        assertEquals("<tt id='5'/>", lyrics()!!.get("content"), "最终必须是最后一首的内容")
    }

    @Test
    fun `trackRevision 换曲 bump 后 Lyrics 字段与 Snapshot 保持全等`() {
        publishCurrent("kugou-S1")
        AmllExternalPlayback.offerLyrics("kugou-S1", "<tt id='S1'/>")
        val snap1 = AmllExternalPlayback.getSnapshotPublicForTest()
        val doc1 = lyrics()!!
        assertEquals(snap1.get("trackRevision"), doc1.get("trackRevision"), "trackRevision 必须与 Snapshot 同源")
        assertEquals(snap1.get("sessionId"), doc1.get("sessionId"), "sessionId 必须与 Snapshot 同源")

        // 换曲（bump trackRevision）后 Lyrics 字段必须跟着 Snapshot 走
        publishCurrent("kugou-S2")
        AmllExternalPlayback.offerLyrics("kugou-S2", "<tt id='S2'/>")
        val snap2 = AmllExternalPlayback.getSnapshotPublicForTest()
        val doc2 = lyrics()!!
        assertEquals(snap2.get("trackRevision"), doc2.get("trackRevision"))
        assertEquals(snap2.get("sessionId"), doc2.get("sessionId"))
        assertEquals("kugou-S2", doc2.get("uri"))
    }
}
