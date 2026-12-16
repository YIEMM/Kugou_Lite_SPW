package cn.spw.kugou.lite.host

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 上游返回的不是歌词时，注册表入口要拦住（2026-12-13，线上日志实证）。
 *
 * ## 缺陷本体
 *
 * [LyricsRegistry.put] 此前只判非空。上游对纯音乐 / 无填词的歌回的是一段没有时间戳的文本
 * （线上缓存里有 5 字符、7 字符的「逐行歌词 .lrc」），它被原样登记给宿主扩展点：
 *
 * - 宿主拿到一段解析不出行的文本，等于无歌词 —— 却显示成「歌词=true」；
 * - AMLL 桥每 500ms 把它转一次 TTML、整首都在失败；
 * - 更糟的是 [LyricsRegistry.awaitLyrics]：宿主两个回调各等满 1.5 秒才放弃，白等 3 秒。
 *
 * ## 修法（本类锁定）
 *
 * 入口按结构判定（[cn.spw.kugou.lite.sidecar.KrcLyrics.isLyricText]）：不是歌词就不登记、
 * 不投桥，并按「这首确实没有歌词」处理（同 [LyricsRegistry.markNoLyrics]），
 * 宿主的查询立刻返回。已经登记过真歌词的那首不受影响；之后真歌词到了照常覆盖。
 */
class LyricsRegistryNonLyricTest {

    private val id = "kugou-NONLYRIC"

    /** 宿主当前曲目身份；worker 线程读，所以 volatile。 */
    @Volatile
    private var identity: HostIdentity? = null

    @BeforeTest
    fun setUp() {
        AmllBridge.close()
        AmllExternalPlayback.reset()
        LyricsRegistry.remove(id)
        LyricsRegistry.markCurrent("")
        identity = null
        AmllBridge.configure(
            object : HostIdentityProvider {
                override fun current(): HostIdentity? = identity
            },
        )
    }

    @AfterTest
    fun tearDown() {
        AmllBridge.close()
        LyricsRegistry.remove(id)
        LyricsRegistry.markCurrent("")
        identity = null
    }

    @Test
    fun `没有时间戳的通知文本不登记`() {
        LyricsRegistry.put(id, "纯音乐\n请欣赏")
        assertNull(LyricsRegistry.get(id), "不是歌词的文本不能进注册表")
    }

    @Test
    fun `上游回的报错体不登记`() {
        LyricsRegistry.put(id, "{\"status\":-1,\"err_code\":20028,\"error\":\"no lyric found\"}")
        assertNull(LyricsRegistry.get(id))
    }

    @Test
    fun `带时间的文本照常登记`() {
        LyricsRegistry.put(id, "[00:01.00]hello")
        assertEquals("[00:01.00]hello", LyricsRegistry.get(id))
    }

    @Test
    fun `判成无歌词：宿主的查询立刻返回，不再干等`() {
        LyricsRegistry.put(id, "纯音乐")
        assertTrue(LyricsRegistry.noLyricsContainsForTest(id), "应按「这首没有歌词」处理")
        val t0 = System.currentTimeMillis()
        assertNull(LyricsRegistry.awaitLyrics(id, 1_500))
        // 上限给到等待时长的一半：真等满了是 1500ms，没等是 0ms，中间没有第三种情况
        assertTrue(System.currentTimeMillis() - t0 < 750, "不该等满 1500ms")
    }

    @Test
    fun `不是歌词的文本不投给 AMLL 桥`() {
        identity = HostIdentity(id, "/m/nolyric.flac")
        LyricsRegistry.markCurrent(id)
        LyricsRegistry.put(id, "纯音乐")
        assertNull(AmllBridge.currentSelectionForTest(), "桥的选择里不该出现它")
    }

    @Test
    fun `本来就有歌词的那首，再来一段不是歌词的文本：原歌词保留`() {
        LyricsRegistry.put(id, "[00:01.00]原词")
        LyricsRegistry.put(id, "纯音乐")
        assertEquals("[00:01.00]原词", LyricsRegistry.get(id))
        assertFalse(LyricsRegistry.noLyricsContainsForTest(id), "有歌词的曲目不能被判成无歌词")
    }

    @Test
    fun `之后拿到真歌词：照常登记，无歌词标记解除`() {
        LyricsRegistry.put(id, "纯音乐")
        assertTrue(LyricsRegistry.noLyricsContainsForTest(id))
        LyricsRegistry.put(id, "[00:01.00]真词")
        assertEquals("[00:01.00]真词", LyricsRegistry.get(id))
        assertFalse(LyricsRegistry.noLyricsContainsForTest(id))
    }
}
