package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.sidecar.NTestSupport.FakeSidecar
import cn.spw.kugou.lite.sidecar.NTestSupport.OK
import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import java.io.File
import org.junit.jupiter.api.AfterEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * 写请求绕过边车缓存的逐端点核对（2026-12-13，「已知待办」第 2 条）。
 *
 * rust 边车对任何 200 响应按 `host + url` 缓存 120 秒，**不分 GET / POST**（server.rs
 * `if status == 200 && !bypass { put }`）。写请求不带 `x-apicache-bypass`，2 分钟内同一 URL 的
 * 第二次写根本不会发到上游，拿到的是上一次的回包。
 *
 * 2026-12-12 那一批修了歌单 / 歌手 / POST 这几处。本文件把**所有**写端点列成一张表，
 * 逐个真发一遍，并要求表里每个端点都被打到过 —— 以后新增写入口忘了绕缓存，
 * 或者表里有一条其实已经不发请求了，这里都会红。
 *
 * 本轮补上的两处（改前先红）：
 * - 福利模块四个 POST（`postJsonAllowBizError` 自己拼请求，没带绕缓存头，也没带 `t=` 戳）；
 * - 私人 FM 的反馈上报（`/personal/fm?action=…` 是写，走的是不带 noCache 的 `getRaw`）。
 */
class NWriteBypassAuditTest {

    /** 插件里全部会改动服务端状态的端点（经边车的那些）。 */
    private val writePaths = listOf(
        "/playlist/tracks/add",
        "/playlist/tracks/del",
        "/playlist/add",
        "/playlist/del",
        "/artist/follow",
        "/artist/unfollow",
        "/youth/day/vip",
        "/youth/day/vip/upgrade",
        "/youth/vip",
        "/youth/listen/song",
        "/verify/user/info",
        "/user/listen/report",
        "/playhistory/upload",
        "/playback/report/event",
        "/playback/report/flush",
        "/personal/fm",
    )

    private lateinit var dir: File

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        this.dir = dir
        KugouApi.resetDirtyMarksForTest()
        NTestSupport.login(dir)
    }

    @AfterEach
    fun tearDown() {
        KugouApi.resetDirtyMarksForTest()
        NTestSupport.cleanup()
    }

    /** 把每个写入口各调一遍（假边车一律回 status 1）。 */
    private fun exerciseEveryWrite() {
        val song = NTestSupport.song("H1")
        // 歌单内的加减歌（POST 版与 GET 版各一条路）
        KugouApi.postRaw("/playlist/tracks/add", mapOf("listid" to "100", "data" to "歌名|H1|0|0"))
        KugouApi.addToPlaylist("100", song)
        KugouApi.removeFromPlaylist("100", song.copy(fileId = 5))
        PlaylistManage.addTrack("9", song)
        PlaylistManage.delTrack("9", song)
        // 新建 / 删除歌单
        KugouApi.createPlaylist("新歌单")
        PlaylistManage.create("新歌单")
        PlaylistManage.delete("9", type = 0)
        // 收藏 / 取消收藏歌手
        ExploreApi.follow("123")
        ExploreApi.unfollow("123")
        // 福利：四个写 POST + 二次验证提交
        WelfareApi.claimDayVipFull("2026-12-13")
        WelfareApi.upgradeDayVipFull()
        WelfareApi.claimAdVip()
        WelfareApi.claimListenSong()
        WelfareApi.submitVerifyCode("gz_tx_event_1", 23, "ticket")
        // 听歌上报、播放历史上传与 Rust 统一播放事件上报
        KugouApi.reportListenStart("123")
        KugouApi.reportListenEnd("123", 60_000L)
        KugouApi.uploadPlayHistory("123", 1_700_000_000L)
        KugouApi.sendPlaybackEvent("kugou-1", "123", "123", playing = true, deltaMs = 700L, restartSegment = false, thresholdSec = 15)
        KugouApi.flushPlaybackReport()
        // 私人 FM 反馈
        PersonalFm.feedback("garbage", song, 0)
    }

    @Test
    fun `每个写请求都带绕缓存头`() {
        FakeSidecar({ Rep(200, OK) }).install().use { fake ->
            exerciseEveryWrite()

            val writes = fake.seen.filter { it.path in writePaths }
            writes.forEach { assertTrue(it.bypass, "写操作 $it 没有绕过边车缓存") }
        }
    }

    @Test
    fun `核对表里的每个端点都真的被核对到`() {
        FakeSidecar({ Rep(200, OK) }).install().use { fake ->
            exerciseEveryWrite()

            writePaths.forEach { path ->
                assertTrue(fake.count(path) > 0, "核对表里的 $path 没有被任何调用打到：要么入口改名了，要么表过期了")
            }
        }
    }

    @Test
    fun `福利的四个 POST 是写请求 两次之间 URL 不能相同`() {
        FakeSidecar({ Rep(200, OK) }).install().use { fake ->
            WelfareApi.claimDayVipFull("2026-12-13")
            WelfareApi.upgradeDayVipFull()
            WelfareApi.claimAdVip()
            WelfareApi.claimListenSong()

            listOf("/youth/day/vip", "/youth/day/vip/upgrade", "/youth/vip", "/youth/listen/song").forEach { path ->
                val req = fake.to(path).single()
                assertEquals("POST", req.method)
                assertTrue(req.bypass, "$path 是写请求，必须带绕缓存头")
                assertTrue(req.param("t") != null, "$path 必须带时间戳戳，否则同一 URL 在边车里就是同一个缓存键")
            }
        }
    }

    @Test
    fun `私人 FM 反馈是写请求 绕缓存而取批不绕`() {
        FakeSidecar({ Rep(200, OK) }).install().use { fake ->
            val song = NTestSupport.song("H1")
            PersonalFm.feedback("garbage", song, 0)
            PersonalFm.feedback("like", song, 0)
            KugouApi.getRaw("/personal/fm", mapOf("mode" to "normal", "song_pool_id" to "0"))

            val (first, second, fetch) = fake.to("/personal/fm").also { assertEquals(3, it.size) }
            assertEquals("garbage", first.param("action"))
            assertTrue(first.bypass, "反馈会改服务端的推荐状态，不能吃 2 分钟回放")
            assertTrue(second.bypass)
            assertFalse(fetch.bypass, "取下一批是读请求，照常吃缓存")
        }
    }

    @Test
    fun `读请求不带绕缓存头`() {
        FakeSidecar({ Rep(200, OK) }).install().use { fake ->
            KugouApi.getRaw("/playlist/tags")
            assertFalse(fake.to("/playlist/tags").single().bypass, "读请求应继续享受 2 分钟缓存，别把上游打爆")
        }
    }

    @Test
    fun `登录轮询与刷新登录态各按边车的规矩`() {
        FakeSidecar({ Rep(200, OK) }).install().use { fake ->
            KugouApi.qrKey()
            KugouApi.qrCheck("KEY")
            // 假边车回的 status 1 没有 data.token：解析不出登录态。这里只关心请求发没发出去
            assertNull(KugouApi.refreshLogin("TK-OLD", "UID-1"))

            val key = fake.to("/login/qr/key").single()
            // 取二维码 key 每次都带随机参数，URL 天生不重复，边车缓存里不会回放到旧的
            assertTrue(key.param("_t") != null, "取二维码 key 必须带随机参数")
            val check = fake.to("/login/qr/check").single()
            assertEquals("KEY", check.param("key"))
            // 刷新登录态的结果绝不能吃缓存
            assertTrue(fake.to("/login/token").single().bypass, "/login/token 必须带绕缓存头")
        }
    }
}
