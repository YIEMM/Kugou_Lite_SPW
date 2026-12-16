package cn.spw.kugou.lite.audit

import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.Id3CoverWriter
import cn.spw.kugou.lite.sidecar.JsonLite
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.MutableAsyncState
import cn.spw.kugou.lite.sidecar.SidecarManager
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.SquareApi
import cn.spw.kugou.lite.ui.CoverLoader
import cn.spw.kugou.lite.ui.FollowStore
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 缺陷探针。
 *
 * 最初是代码走查时的临时文件：断言的是**当时（有缺陷）的行为**，把走查结论
 * 变成可复现证据。后来多数条目已经修掉、翻成了回归断言（函数名里的
 * 「已修，转为回归断言」）；少数还没修的仍锁着缺陷行为。
 *
 * 翻转规则（交接文档约定）：修掉一条就把断言改成正确行为并在注释里写明
 * 原因与日期，**不要删用例** —— 删了就没人记得这里曾经坏过。
 */
class BugProbeTest {

    private fun song(hash: String = "H", albumAudioId: String = ""): Song = Song(
        fileName = "x",
        title = "x",
        singer = "",
        hash = hash,
        durationSec = 0,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
        albumAudioId = albumAudioId,
    )

    // ---------------------------------------------------------------- probe 1

    @Test
    fun `probe01 FLAC 缓存必须被识别（BUG-07 已修，转为回归断言）`() {
        val base = Files.createTempDirectory("kugou-audit-cache").toFile()
        AudioCache.configure(base)
        // 新命名规则：<净化后的 key>-<请求音质>.<容器扩展名>
        val cached = File(File(base, "audio-cache"), "H-128.flac")
        cached.parentFile.mkdirs()
        // N05 修复后 AudioCache 会校验文件头，占位文件必须带合法 FLAC 魔数；
        // 2026-12-11 起无损容器另有 1MB 命中下限（MIN_LOSSLESS_BYTES），
        // 夹具体积必须越过它，否则会被「截断无损」判据正确拒绝
        cached.writeBytes("fLaC".toByteArray(Charsets.ISO_8859_1) + ByteArray((AudioCache.MIN_LOSSLESS_BYTES + 16L * 1024L).toInt()))
        assertTrue(cached.isFile)

        val hit = AudioCache.localFileOrNull(song("H"))
        assertNotNull(hit, "FLAC 缓存必须命中，否则无损每次都重新下载")
        assertTrue(hit.name.endsWith(".flac"), "实际命中：${hit.name}")
    }

    // ---------------------------------------------------------------- probe 2

    @Test
    fun `probe02 自己歌单短曲目 timelen(ms) 被当成秒（已修，转为回归断言）`() {
        fun parse(timelen: Int): Song {
            val s = KugouApi.parseOwnListSong(
                mapOf(
                    "name" to "歌手 - 短歌.mp3",
                    "hash" to "H",
                    "timelen" to timelen,
                ),
            )
            assertNotNull(s)
            return s
        }

        // 2026-12-12 翻转：/playlist/track/all/new 的 timelen 契约是**毫秒**，一律按毫秒
        // 换算。旧实现卡「> 100000 才算毫秒」，100 秒以下的曲目全部被放大 1000 倍
        // （36 秒片段显示成 601:41），再被 Models.durationText 的 24 小时防线兜成 --:--。
        // 90 秒的曲目：timelen=90000ms
        assertEquals(90, parse(90_000).durationSec)
        assertEquals("1:30", parse(90_000).durationText)

        // 7 秒片段：7209ms -> 7 秒
        assertEquals(7, parse(7_209).durationSec)
        assertEquals("0:07", parse(7_209).durationText)

        // 旧阈值两侧必须同口径
        assertEquals(100, parse(100_000).durationSec)
        assertEquals(100, parse(100_001).durationSec)
        // 没有 timelen 时才退回 time_length（秒）
        val bySeconds = KugouApi.parseOwnListSong(mapOf("hash" to "H", "name" to "A - B", "time_length" to 215))
        assertEquals(215, bySeconds?.durationSec)
    }

    // ---------------------------------------------------------------- probe 3

    @Test
    fun `probe03 playCountText 不受默认 Locale 影响（已修，转为回归断言）`() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            // 已修（N19）：统一 Locale.ROOT，德语环境也必须用点号
            assertEquals("1.5万", SquareApi.playCountText(15_000))
        } finally {
            Locale.setDefault(old)
        }
        assertEquals("1.5万", SquareApi.playCountText(15_000))
    }

    // ---------------------------------------------------------------- probe 4

    @Test
    fun `probe04 JSON 尾随垃圾被静默接受（已修，转为回归断言）`() {
        // 2026-12-12 翻转：顶层值之后还有内容必须报 Malformed，而不是读完第一个值就返回。
        // 截断 / 拼接错的响应被当成合法数据，坏数据会一路流到解析层。
        assertFailsWith<JsonLite.Malformed> { JsonLite.parse("""{"status":1} this-is-not-json""") }
    }

    @Test
    fun `probe05 超过 2^53 的整数 id 精度丢失（已修，转为回归断言）`() {
        val v = JsonLite.parse("""{"fileid":9007199254740993}""")
        // 2026-12-12 翻转：放得进 Long 的整数按 Long 存，2^53+1 不再被舍成 2^53
        assertEquals(9007199254740993L, JsonLite.asLong(JsonLite.dig(v, "fileid")))
    }

    // ---------------------------------------------------------------- probe 6

    @Test
    fun `probe06 ID3v2_4 的 syncsafe 帧长被当大端读，APIC 检测不到（已修，转为回归断言）`() {
        // 构造一个合法的 ID3v2.4 标签：一帧 APIC，body 200 字节。
        val body = ByteArray(200) { 0x41 }
        val bodySize = body.size
        val frame = ByteArray(10 + bodySize)
        "APIC".toByteArray(Charsets.ISO_8859_1).copyInto(frame, 0)
        // v2.4 帧长 = syncsafe：200 -> 00 00 01 48
        frame[4] = 0
        frame[5] = 0
        frame[6] = ((bodySize shr 7) and 0x7F).toByte()
        frame[7] = (bodySize and 0x7F).toByte()
        body.copyInto(frame, 10)

        val tagSize = frame.size // syncsafe 编码 210
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte(); header[1] = 'D'.code.toByte(); header[2] = '3'.code.toByte()
        header[3] = 4; header[4] = 0; header[5] = 0
        header[6] = ((tagSize shr 21) and 0x7F).toByte()
        header[7] = ((tagSize shr 14) and 0x7F).toByte()
        header[8] = ((tagSize shr 7) and 0x7F).toByte()
        header[9] = (tagSize and 0x7F).toByte()

        val f = Files.createTempFile("kugou-audit-id3", ".mp3").toFile()
        try {
            f.writeBytes(header + frame)
            // 2026-12-12 翻转：v2.4 的帧长是 syncsafe，200 读出来就是 200。旧实现按大端读成
            // 328 > 标签长度，于是判成「没有 APIC」—— 每次播放都重写文件，还按错位的
            // 边界「保留」原帧。更全面的 v2.4 / v2.2 用例见 Id3CoverWriterV24Test。
            assertTrue(Id3CoverWriter.hasApicFrame(f), "v2.4 的 APIC 必须被识别")
        } finally {
            f.delete()
        }
    }

    // ---------------------------------------------------------------- probe 7

    @Test
    fun `probe07 SingerName 里的 and 符号被当成多歌手分隔符（已修，转为回归断言）`() {
        val json = JsonLite.parse(
            """{"FileHash":"H","OriSongName":"The Sound of Silence","SingerName":"Simon & Garfunkel","Duration":180}""",
        )
        val s = KugouApi.parseSongForTest(json)
        assertNotNull(s)
        // 2026-12-12 翻转：「&」是组合名的一部分，不是多歌手分隔符 —— 必须保持一位歌手
        assertEquals(listOf("Simon & Garfunkel"), s.artists.map { it.name })
        assertEquals("Simon & Garfunkel", s.singer)
        // 酷狗自己的多歌手分隔符「、」仍然要拆
        val duo = KugouApi.parseSongForTest(
            JsonLite.parse("""{"FileHash":"H2","OriSongName":"X","SingerName":"甲、乙","Duration":180}"""),
        )
        assertEquals(listOf("甲", "乙"), duo?.artists?.map { it.name })
    }

    // ---------------------------------------------------------------- probe 8

    @Test
    fun `probe08 旧请求不得覆盖新结果（BUG-13 已修，转为回归断言）`() {
        val state = MutableAsyncState<String>()
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)

        state.load {
            oldStarted.countDown()
            releaseOld.await(5, TimeUnit.SECONDS)
            "OLD"
        }
        assertTrue(oldStarted.await(2, TimeUnit.SECONDS))

        // 第二次请求（例如用户切到另一个歌单）先完成
        state.load { "NEW" }
        awaitValue(state) { it is Async.Success && it.value == "NEW" }

        // 旧请求随后完成，必须被代号机制丢弃
        releaseOld.countDown()
        Thread.sleep(300)
        assertEquals("NEW", (state.value as Async.Success).value, "旧结果覆盖了新结果")
    }

    private fun awaitValue(state: MutableAsyncState<String>, predicate: (Async<String>) -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            if (predicate(state.value)) return
            Thread.sleep(10)
        }
        throw AssertionError("等待状态超时：${state.value}")
    }

    @Test
    fun `probe09 同一封面并发加载时两个订阅者都要收到回调（已修复）`() {
        val png = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val serverHits = AtomicInteger(0)
        // H1 抗抖动改造：首个响应由 latch 放行——测试线程把两次 load 都提交完
        // 之后才可能响应。原实现是服务端固定 Thread.sleep(400) 与测试线程赛跑，
        // 两次 load 之间一旦停顿超 400ms，第二次 load 落在首次完成之后，
        // 否定式断言 assertFalse(second.await(2s)) 必红。
        val bothLoadsSubmitted = CountDownLatch(1)
        server.createContext("/cover.png") { exchange ->
            serverHits.incrementAndGet()
            bothLoadsSubmitted.await(5, TimeUnit.SECONDS)
            // 200ms 到达窗口：假如第二次 load 曾被接受为独立请求，它的 HTTP 请求
            // 在响应放行前就已提交，必然落进这个窗口（正常去重路径根本没有第二个请求）
            Thread.sleep(200)
            exchange.sendResponseHeaders(200, png.size.toLong())
            exchange.responseBody.use { it.write(png) }
        }
        server.start()
        val base = Files.createTempDirectory("kugou-audit-cover").toFile()
        CoverLoader.configure(base)
        val url = "http://127.0.0.1:${server.address.port}/cover.png"

        val first = CountDownLatch(1)
        val callbacks = AtomicInteger(0)
        try {
            CoverLoader.load(url) { callbacks.incrementAndGet(); first.countDown() }
            CoverLoader.load(url) { callbacks.incrementAndGet() }
            // 两次 load 都已提交，放行首个响应：第二次 load 必然发生在首次完成之前
            bothLoadsSubmitted.countDown()

            // 等待上限 15 秒（原 3 秒）。这一句只是「等它完成」：回调不来照样失败，只是从 3 秒后
            // 失败变成 15 秒后失败，放宽不会放过任何缺陷。原 3 秒在全量里不够用 ——
            // 2026-12-05 机器满载（CPU 100%）时同一份代码连续三次全量都在这里超时（用例耗时 3.29s），
            // 单独跑（约 1.3s）、负载降下来再跑全量都通过。本用例是全量里第一个加载封面的用例，
            // 冷启动开销大，又跑在 ApiExec 的低优先级线程上，机器一忙就被挤过线。
            // 产品自己的超时是连接 6 秒、读 12 秒，15 秒仍在同一量级。
            assertTrue(first.await(15, TimeUnit.SECONDS), "首个加载应完成")
            // 2026-12-04 修复：用户报告「无缓存时偶发不加载封面」。根因是 inFlight
            // 去重时后来者 `return` 且**不回调**——先到者失败则后来者永久空白。
            // 现在后来者挂到在途 waiters 上，在途结束一并回调。
            // 因此断言从「第二个订阅者收不到」翻转为「两个都必须收到」。
            assertEquals(1, serverHits.get(), "仍应只发 1 个 HTTP 请求（去重依然生效，只是不再丢弃订阅者）")
            assertEquals(2, callbacks.get(), "两个订阅者都必须收到回调（修复前第二个永远收不到）")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `probe11 15 位整数 id 在 asString 里变成科学计数法（已修，转为回归断言）`() {
        val v = JsonLite.parse("""{"album_audio_id":1234567890123456}""")
        // 2026-12-12 翻转：整数值的 Double 一律吐纯数字，不再卡 1e15 阈值
        assertEquals("1234567890123456", JsonLite.asString(JsonLite.dig(v, "album_audio_id")))
    }

    @Test
    fun `probe12 本地取关后服务端 user_status 仍为 1，重进页面又显示已关注`() {
        val base = Files.createTempDirectory("kugou-audit-follow").toFile()
        FollowStore.configure(base)
        // 用户取关成功：本地已删除
        FollowStore.setFollowing("artist-1", false)
        // 重进页面：服务端状态仍是 1（裁决 R3：user_status 不回落）
        assertTrue(FollowStore.isFollowing("artist-1", serverStatus = 1))
    }

    @Test
    fun `probe13 TrackWatcher 停止后可以再次启动（已修，转为回归断言）`() {
        TrackWatcher.start()
        Thread.sleep(100)
        TrackWatcher.stop()
        // 2026-12-12 翻转：以前轮询执行器只建一次，stop 把它 shutdownNow 之后第二次 start
        // 抛 RejectedExecutionException。现在每次 start 新建执行器并带代际号；插件一启动
        // 就要起监听（接管宿主恢复的队列），停用再启用必须能重来。
        // 并存循环、代际等细节见 host/TrackWatcherRestartTest。
        TrackWatcher.start()
        Thread.sleep(100)
        TrackWatcher.stop()
    }

    @Test
    fun `probe14 歌单接口失败必须可识别（BUG-03 已修，转为回归断言）`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/playlist/track/all") { exchange ->
            val body = "{\"status\":0,\"error_code\":500}".toByteArray()
            exchange.sendResponseHeaders(500, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()

        val field = SidecarManager::class.java.getDeclaredField("baseUrl").apply { isAccessible = true }
        field.set(SidecarManager, "http://127.0.0.1:${server.address.port}")
        try {
            val page = KugouApi.playlistSongPage("collection_3_1_2_0")
            assertEquals(0, page.songs.size)
            // 期望：失败必须带 failed 标记，UI 才能显示「加载失败」而不是「暂无歌曲」
            assertTrue(page.failed, "HTTP 500 必须标记 failed")
            assertNotNull(KugouApi.lastError)
        } finally {
            field.set(SidecarManager, null)
            server.stop(0)
        }
    }

    @Test
    fun `probe10 ExploreApi 无取流键的条目仍进入列表（已修，转为回归断言）`() {
        val json = JsonLite.parse(
            """{"data":{"song_list":[
                {"songname":"无键歌曲","author_name":"A","time_length":120},
                {"songname":"有哈希","author_name":"B","hash":"ABC"},
                {"songname":"只有 mixsongid","author_name":"C","mixsongid":123456789}]}}""",
        )
        val songs = cn.spw.kugou.lite.sidecar.ExploreApi.parseStyleRecommend(json)
        // 2026-12-12 翻转：与 KugouApi.parseSong 同一口径。hash 与 album_audio_id（含 mixsongid 这些
        // 别名）都没有的条目取不了流（streamUrl 直接报「缺少取流标识」），留在列表里只是点了
        // 没反应的死条目。以前这里断言它「仍进入列表」，锁的是两套解析口径不一致。
        assertEquals(listOf("有哈希", "只有 mixsongid"), songs.map { it.title })
        assertTrue(songs.all { it.canStream })
        assertEquals("123456789", songs[1].albumAudioId, "mixsongid 是 album_audio_id 的别名，要当取流键带上")
    }
}
