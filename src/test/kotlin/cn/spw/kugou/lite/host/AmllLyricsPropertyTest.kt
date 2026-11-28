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
import kotlin.test.assertTrue

// =====================================================================================
// AMLL External Playback 的「Lyrics」属性契约（第 0 项，P0）。
//
// 为什么必须有这个属性：_amllsrc/AmllRuntime.kt:304-312 —— externalTrack 非空时，
// 歌词文档只来自 externalDocument(remoteLyrics, …)，而 remoteLyrics 读的是我们 MBean 的
// Lyrics 属性（ExternalPlaybackClient.kt:39-49）。selectLyrics/TTML 投喂通道被整体绕过：
// 提交被接受也照样不渲染。Lyrics 属性缺失 => externalDocument(null) => 歌词整页空白。
//
// AMLL 侧读取要求（ExternalPlaybackClient.kt:39-49）：
//   * 键集：format / content / spl / offsetMs / revision / sessionId / trackRevision / uri；
//   * 身份门禁：sessionId/trackRevision/uri 必须与 Snapshot 当前值全等，否则判 null；
//   * 限额：content 与 spl 各 <= 2,000,000 字符；offsetMs ∈ ±600000（ms）。
// =====================================================================================
class AmllLyricsPropertyTest {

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

    @Test
    fun `Lyrics 属性暴露在 MBeanInfo 上`() {
        publishCurrent("kugou-LY1")
        AmllExternalPlayback.offerLyrics("kugou-LY1", "<tt xmlns=\"urn:ttml\"/>")
        val attr = server.getMBeanInfo(NAME).attributes
        assertNotNull(
            attr.firstOrNull { it.name == "Lyrics" },
            "外部播放源被 AMLL 当成唯一歌词来源，必须暴露 Lyrics 属性",
        )
    }

    @Test
    fun `身份匹配时返回 TTML 内容`() {
        publishCurrent("kugou-LY2")
        val ttml = "<tt xmlns='urn:tmp'><body><p>hello</p></body></tt>"
        AmllExternalPlayback.offerLyrics("kugou-LY2", ttml)
        val doc = lyrics()
        assertNotNull(doc, "身份匹配时必须返回歌词文档，否则 AMLL 歌词整页空白")
        assertEquals("ttml", doc["format"], "KRC 原文走 TtmlCodec 转换后必须是 ttml 路线")
        val content = doc["content"] as String
        assertTrue(content.trimStart().startsWith("<"), "format=ttml 时 content 必须是 XML（以 < 开头）")
        assertEquals(ttml, content)
        assertEquals(0L, doc["offsetMs"], "R6：offsetMs 恒为 0，时间轴一个都不改")
        assertEquals("", doc["spl"], "走 TTML 路线时 spl 必须为空")
        // 身份三联必须与 Snapshot 全等（AMLL 判 identity 用）
        assertEquals(AmllExternalPlayback.currentUri(), doc["uri"])
        assertEquals(
            server.getAttribute(NAME, "Snapshot")?.let { (it as CompositeData)["sessionId"] },
            doc["sessionId"],
        )
        assertEquals(
            server.getAttribute(NAME, "Snapshot")?.let { (it as CompositeData)["trackRevision"] },
            doc["trackRevision"],
        )
    }

    @Test
    fun `身份不匹配时返回 null`() {
        // 场景 A：缓存的是另一首（换歌瞬间还没重新 offer）
        publishCurrent("kugou-NEW")
        AmllExternalPlayback.offerLyrics("kugou-OLD", "<tt/>")
        assertNull(lyrics(), "缓存的 trackId 与当前曲目不一致必须判空，否则歌词错配到上一首")

        // 场景 B：没有推送过任何曲目（active=false）
        AmllExternalPlayback.offerLyrics("kugou-NEW", "<tt/>")
        AmllExternalPlayback.clear()
        assertNull(lyrics(), "没在播时 Lyrics 必须为 null")
    }

    @Test
    fun `超长内容被拒绝`() {
        publishCurrent("kugou-BIG")
        // AMLL 端限额 2,000,000 字符（ExternalPlaybackClient.kt:45），超限会被整条丢弃；
        // 我们端主动拒，避免递一份注定被丢的文档。
        val huge = "<" + "x".repeat(2_000_001)
        AmllExternalPlayback.offerLyrics("kugou-BIG", huge)
        assertNull(lyrics(), "content 超过 200 万字符必须拒（AMLL 端会整条丢弃）")
    }

    @Test
    fun `非 XML 内容按无效处理`() {
        publishCurrent("kugou-TXT")
        AmllExternalPlayback.offerLyrics("kugou-TXT", "[00:01.00]纯文本歌词行")
        assertNull(lyrics(), "format=ttml 要求 content 以 < 开头，非 XML 不能谎报成 ttml")
    }

    @Test
    fun `clear 后缓存被清空`() {
        publishCurrent("kugou-CLR")
        AmllExternalPlayback.offerLyrics("kugou-CLR", "<tt/>")
        assertNotNull(lyrics())
        AmllExternalPlayback.clear()
        assertNull(lyrics(), "clear 必须连带清歌词缓存，避免下一首短暂拿到上一首的 TTML")
    }

    @Test
    fun `同曲目更新内容抬 revision`() {
        publishCurrent("kugou-REV")
        AmllExternalPlayback.offerLyrics("kugou-REV", "<tt>v1</tt>")
        val r1 = lyrics()!!["revision"] as Long
        AmllExternalPlayback.offerLyrics("kugou-REV", "<tt>v2</tt>")
        val r2 = lyrics()!!["revision"] as Long
        assertTrue(r2 > r1, "AMLL 靠 revision 判断歌词是否需要重载，换内容必须抬")
        // 相同内容重复 offer 不抬（预取/重复登记场景避免无谓重载）
        val r3 = lyrics()!!["revision"] as Long
        AmllExternalPlayback.offerLyrics("kugou-REV", "<tt>v2</tt>")
        assertEquals(r3, lyrics()!!["revision"], "相同内容重复 offer 不应抬 revision")
    }

    private companion object {
        val NAME: ObjectName =
            ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,provider=" + AmllExternalPlayback.PROVIDER)
    }
}