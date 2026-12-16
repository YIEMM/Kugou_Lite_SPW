package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「这段文本到底是不是歌词」的结构判据（2026-12-13，线上日志实证）。
 *
 * ## 为什么要判
 *
 * 上游歌词接口并不保证返回歌词。`fmt=krc` 拿不到时回退 `fmt=lrc`，而对纯音乐 / 无填词的歌，
 * 那一步回的是一段**没有任何时间戳**的文本：线上缓存里实际写入过 5 字符、7 字符的
 * 「逐行歌词 .lrc」（kugou-lite.log：`已写入逐行歌词 FA1982E6…-flac.lrc（5 字符）`）。
 *
 * 它不是歌词：宿主解析不出任何一行（等于无歌词），却一路被当成「有歌词」——
 * 登记进注册表、写进 FLAC 标签与 .lrc，AMLL 桥再每 500ms 转一次 TTML、整首都在失败
 * （同一首歌 355 行、另一首 287 行「歌词转不出 TTML」）。
 *
 * ## 判据
 *
 * 至少有一行带时间：KRC 行头 `[毫秒,毫秒]`，或 LRC / 增强 LRC 的 `[分:秒[.小数]]`。
 * 只认结构，不维护「纯音乐」之类的文案黑名单 —— 文案会变，结构不会。
 */
class KrcLyricsIsLyricTextTest {

    private fun isLyric(text: String) = KrcLyrics.isLyricText(text)

    @Test
    fun `逐字 KRC 算歌词`() {
        assertTrue(isLyric("[ti:x]\n[offset:0]\n[0,1000]<0,500,0>Hello<500,500,0>World"))
    }

    @Test
    fun `逐行 LRC 算歌词`() {
        assertTrue(isLyric("[00:01.00]hello\n[00:02.00]world"))
    }

    @Test
    fun `宿主缓存重放的增强 LRC 算歌词`() {
        assertTrue(isLyric("[offset:0]\n[00:11.04]<00:11.04>い<00:11.19>や<00:11.34>\n[00:11.04]呵，真慢啊"))
    }

    @Test
    fun `只有 KRC 行头、没有词元的行也算歌词`() {
        // 既有用例（FeedBridgeDisabledTest）登记的就是这种最小形态
        assertTrue(isLyric("[1000,2000]行"))
    }

    @Test
    fun `时间戳的几种写法都认`() {
        assertTrue(isLyric("[00:01]整秒"))
        assertTrue(isLyric("[00:01.2]一位小数"))
        assertTrue(isLyric("[00:01:234]冒号毫秒"))
        assertTrue(isLyric("[01:02:03.456]带小时"))
    }

    @Test
    fun `没有时间戳的通知文本不算歌词`() {
        assertFalse(isLyric("纯音乐"), "线上 5 字符形态")
        assertFalse(isLyric("纯音乐\n请欣赏"), "线上 7 字符形态")
        assertFalse(isLyric("此歌曲为没有填词的纯音乐，请您欣赏。"))
    }

    @Test
    fun `上游回的报错体不算歌词`() {
        assertFalse(isLyric("{\"status\":-1,\"err_code\":20028,\"error\":\"no lyric found\"}"))
        assertFalse(isLyric("<html><head><title>502 Bad Gateway</title></head><body><center><h1>502 Bad Gateway</h1></center></body></html>"))
    }

    @Test
    fun `像数据但没有时间戳的串不算歌词`() {
        // 没解码的 base64（decode 没生效时上游会原样回）：字符多、有等号，一眼像歌词长度
        assertFalse(isLyric("W2lkOiQwMDAwMDAwMF0KbGljZW50ZSBmZmVlIHJlcXVlc3Q=" + "A".repeat(340)))
    }

    @Test
    fun `空白不算歌词`() {
        assertFalse(isLyric(""))
        assertFalse(isLyric("   "))
        assertFalse(isLyric("\n\r\n"))
    }
}
