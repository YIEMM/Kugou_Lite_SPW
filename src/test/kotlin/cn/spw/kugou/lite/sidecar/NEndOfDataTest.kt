package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 分页终止条件的两处残余（2026-12-13）。
 *
 * ## 1. 自建歌单曲目的 total 仍兜底成「解析后的条数」
 *
 * `ownListSongPage`（`/playlist/track/all/new`）：`count` 缺失或为 0 时
 * `total = songs.size`。被版权屏蔽的占位项解析后会被丢掉，songs.size 小于本页原始条数；
 * 调用方按 `已加载 >= total` 判底，于是在第 1 页之后提前停。这正是交接文档点名的旧缺陷
 * 「total 兜底成已解析条数导致提前判底」，gid 接口与收藏分页都改掉了，这一处还在
 * （`lookupFileId` / `songInPlaylist` / `isFavorite` 都是绕着它走的，没修根）。
 *
 * 约定与同文件其它接口一致：**total <= 0 表示未知**，由调用方按「满页继续、空批 / 短页停」判断。
 *
 * ## 2. MV 查询失败被当成「没有 MV」缓存 10 分钟
 *
 * `MvApi.info` 把 `fetchInfo` 的 null 一律缓存 10 分钟，而 null 既可能是「确实没有 MV」，
 * 也可能是「请求失败」。边车空闲后第一个请求立刻 502（主控证据 N-G1 那一家族）时，
 * 这首歌在 10 分钟内都被认为没有 MV，「播放 MV」菜单出不来。
 */
class NEndOfDataTest {

    private lateinit var dir: File

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        this.dir = dir
        NTestSupport.login(dir)
    }

    @AfterEach
    fun tearDown() {
        MvApi.clearCache()
        KugouApi.resetRefreshStateForTest()
        NTestSupport.cleanup()
    }

    private fun ownListPage(countJson: String?): String {
        val songs = (1..49).joinToString(",") { """{"name":"歌手 - 歌$it","hash":"H$it","fileid":$it}""" }
        val count = countJson?.let { ""","count":$it""" }.orEmpty()
        return """{"status":1,"data":{"info":[$songs,{"fileid":95,"shield":1}]$count}}"""
    }

    @Test
    fun `自建歌单曲目数缺失时 total 按未知处理而不是兜底成解析后的条数`() {
        NTestSupport.FakeSidecar({ Rep(200, ownListPage(null)) }).install().use {
            val page = KugouApi.playlistSongPage("collection_3_1_100_0", listId = "100")
            assertEquals(49, page.songs.size, "屏蔽占位解析后被丢弃")
            assertEquals(50, page.rawCount, "原始条数含占位")
            assertEquals(0, page.total, "count 缺失 = 未知；兜底成 49 会让调用方在第 1 页之后就判到底")
        }
    }

    @Test
    fun `自建歌单曲目数是占位 0 时同样按未知处理`() {
        NTestSupport.FakeSidecar({ Rep(200, ownListPage("0")) }).install().use {
            val page = KugouApi.playlistSongPage("collection_3_1_100_0", listId = "100")
            assertEquals(0, page.total, "本页明明有 50 条，0 只能是占位，不是「一共 0 首」")
        }
    }

    @Test
    fun `自建歌单给了总数时原样带出`() {
        NTestSupport.FakeSidecar({ Rep(200, ownListPage("122")) }).install().use {
            val page = KugouApi.playlistSongPage("collection_3_1_100_0", listId = "100")
            assertEquals(122, page.total)
        }
    }

    @Test
    fun `空歌单的 total 仍是服务端给的数`() {
        NTestSupport.FakeSidecar({ Rep(200, """{"status":1,"data":{"info":[],"count":0}}""") }).install().use {
            val page = KugouApi.playlistSongPage("collection_3_1_100_0", listId = "100")
            assertEquals(0, page.songs.size)
            assertEquals(0, page.total)
        }
    }

    // ------------------------------------------------------------ MV 查询

    private val mvBody = """{"status":1,"data":[{"video_id":"V1","duration":1000,"is_publish":1,""" +
        """"h264":{"sd_hash":"HH","sd_filesize":1}}]}"""

    private fun song() = NTestSupport.song("H1").copy(albumAudioId = "A1")

    @Test
    fun `MV 查询请求失败不进负缓存`() {
        var failing = true
        NTestSupport.FakeSidecar({ if (failing) Rep(502, """{"status":0,"msg":{}}""") else Rep(200, mvBody) })
            .install().use {
                assertNull(MvApi.info(song()), "请求失败时拿不到 MV 信息")

                failing = false
                assertNotNull(MvApi.info(song()), "上一次是请求失败不是没有 MV，10 分钟内再查必须重新请求")
            }
    }

    @Test
    fun `确实没有 MV 的结果照常缓存`() {
        var calls = 0
        NTestSupport.FakeSidecar({ calls++; Rep(200, """{"status":1,"data":[]}""") }).install().use {
            assertNull(MvApi.info(song()))
            assertNull(MvApi.info(song()))
            assertEquals(1, calls, "成功查到「没有 MV」才缓存，别每次右键都打一次接口")
        }
    }

    @Test
    fun `查到 MV 的结果照常缓存`() {
        var calls = 0
        NTestSupport.FakeSidecar({ calls++; Rep(200, mvBody) }).install().use {
            assertNotNull(MvApi.info(song()))
            assertNotNull(MvApi.info(song()))
            assertEquals(1, calls)
        }
    }
}
