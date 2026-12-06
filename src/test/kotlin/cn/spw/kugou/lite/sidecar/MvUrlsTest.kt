package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [MvUrls] 的测试 —— 从 /video/url 响应里取播放地址的纯逻辑。
 *
 * 这条路径上有两个真实存在的坑，都用测试钉死：
 *
 * 1. **响应 key 是 hash 的小写**，直接拿原 hash 查会 miss；
 * 2. **MV CDN 只支持 http，不支持 https**（fsmvpc.tx.kugou.com 等），
 *    任何「顺手升级成 https」的改写都会让播放源直接 source error。
 */
class MvUrlsTest {

    @Test
    fun picksUrlByLowercaseHash() {
        val body = JsonLite.asObject(
            JsonLite.parse("""{"data":{"abc123":{"downurl":"http://cdn.kugou.com/a.mp4","filesize":100}}}"""),
        )
        assertEquals("http://cdn.kugou.com/a.mp4", MvUrls.first(body, "ABC123"))
    }

    @Test
    fun keepsHttpSchemeAsIs() {
        val body = JsonLite.asObject(
            JsonLite.parse("""{"data":{"h":{"downurl":"http://fsmvpc.tx.kugou.com/x.mp4"}}}"""),
        )
        val url = MvUrls.first(body, "h")
        assertEquals("http://fsmvpc.tx.kugou.com/x.mp4", url, "不得改写成 https")
    }

    @Test
    fun fallsBackToFirstEntryWhenHashMisses() {
        val body = JsonLite.asObject(
            JsonLite.parse("""{"data":{"other":{"downurl":"http://cdn.kugou.com/only.mp4"}}}"""),
        )
        assertEquals("http://cdn.kugou.com/only.mp4", MvUrls.first(body, "missing"))
    }

    @Test
    fun fallsBackToBackupUrls() {
        val body = JsonLite.asObject(
            JsonLite.parse("""{"data":{"h":{"backupdownurl":["http://backup.kugou.com/b.mp4"]}}}"""),
        )
        assertEquals("http://backup.kugou.com/b.mp4", MvUrls.first(body, "h"))
    }

    @Test
    fun collectsAllUrlsDeduplicated() {
        val body = JsonLite.asObject(
            JsonLite.parse(
                """{"data":{"h":{"downurl":"http://a/1.mp4","url":"http://a/2.mp4","backupdownurl":["http://a/1.mp4","http://a/3.mp4"]}}}""",
            ),
        )
        assertEquals(
            listOf("http://a/1.mp4", "http://a/2.mp4", "http://a/3.mp4"),
            MvUrls.all(body, "h"),
        )
    }

    @Test
    fun emptyOrMalformedReturnsNull() {
        assertNull(MvUrls.first(null, "h"))
        assertNull(MvUrls.first(emptyMap(), "h"))
        assertNull(MvUrls.first(JsonLite.asObject(JsonLite.parse("""{"data":{}}""")), "h"))
        assertNull(MvUrls.first(JsonLite.asObject(JsonLite.parse("""{"data":[]}""")), "h"))
        assertTrue(MvUrls.all(null, "h").isEmpty())
    }

    @Test
    fun nonHttpEntriesAreIgnored() {
        val body = JsonLite.asObject(
            JsonLite.parse("""{"data":{"h":{"downurl":"ftp://weird/x.mp4","backupdownurl":["http://ok/y.mp4"]}}}"""),
        )
        assertEquals("http://ok/y.mp4", MvUrls.first(body, "h"), "非 http(s) 地址不能当播放源")
    }

    @Test
    fun videoDetailExtractsTitleAndDuration() {
        val body = JsonLite.asObject(
            JsonLite.parse(
                """{"data":[{"video_id":"v1","title":"某首歌 MV","timelength":254000,"duration":254}]}""",
            ),
        )
        val detail = MvUrls.detail(body, "v1")
        assertEquals("v1", detail.videoId)
        assertEquals("某首歌 MV", detail.title)
        assertEquals(254, detail.durationSec, "timelength 毫秒要归一成秒")
    }

    @Test
    fun videoDetailToleratesMissingFields() {
        val body = JsonLite.asObject(JsonLite.parse("""{"data":[{"video_id":"v2"}]}"""))
        val detail = MvUrls.detail(body, "v2")
        assertEquals("v2", detail.videoId)
        assertNull(detail.title)
        assertEquals(0, detail.durationSec)
    }
}
