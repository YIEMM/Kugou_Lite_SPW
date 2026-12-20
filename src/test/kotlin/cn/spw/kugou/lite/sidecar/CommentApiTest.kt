package cn.spw.kugou.lite.sidecar

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [CommentApi] 的解析 + 写操作结果归一测试（第二阶段 T-E，歌曲/歌单/专辑评论）。
 *
 * 夹具口径：
 * - 列表形状对照 MD3 `kugou_models.dart` L1093-1335（`KugouCommentList` / `KugouComment` /
 *   `CommentImage` 的字段候选顺序）与 `comment_image_test.dart` 的图片样本；
 * - 写结果形状对照 MD3 `comment_send_result.dart` 与 `comment_send_result_test.dart`
 *   （真实风控 60045 带 `data.event_id`、20028 带 `ssaCode`、入参错误 400、transport 失败）。
 *
 * 解析必须全防御：上游任何字段缺失 / 类型漂移 / 条目为非对象，都不许抛异常。
 * 写操作不抛异常，失败按「未登录 / 风控 / 网络 / 业务错误码」归一，且绝不自动重试。
 */
class CommentApiTest {

    private val tmpDirs = ArrayList<java.io.File>()

    @AfterTest
    fun cleanup() {
        NTestSupport.cleanup()
        tmpDirs.forEach { it.deleteRecursively() }
    }

    /** 登录一个默认账号（UID-1），数据目录用完即删。 */
    private fun login() {
        val dir = Files.createTempDirectory("comment-api-test").toFile()
        tmpDirs += dir
        NTestSupport.login(dir)
    }

    /** 假边车已停掉的地址：连上去只会得到「连接被拒」，用于网络异常分支。 */
    private fun deadBaseUrl(): String = NTestSupport.FakeSidecar({ NTestSupport.Rep(200, NTestSupport.OK) })
        .let { f -> f.baseUrl.also { f.close() } }

    // ---------------------------------------------------------------- 列表解析

    @Test
    fun `解析_歌曲评论_标准响应`() {
        val root = JsonLite.parse(
            """{"status":1,"childrenid":"148401","data":{"total":128,"list":[
                {"commentid":"1666906178","user_name":"FYAO-","user_id":"123","content":"新婚快乐。",
                 "createtime":1726024693,"like_count":2040,"reply_num":7,"is_hot":1,
                 "special_child_id":"148401","code":"fc4be23b4e972707f36b8a828a93ba8a",
                 "images":[{"url":"https://cmtimgbssdl.cloud.kugou.com/abc.jpg","width":2040,"height":1530,"mark":1}]},
                {"id":"2","nickname":"路人甲","content":"第二条","addtime":"2024-09-11 08:38:13","likes":"12",
                 "isAuthor":1,"user_pic":"http://imge.kugou.com/stdmusic/100"}]}}""",
        )
        val page = CommentApi.parsePage(root, 1, 30)
        assertNotNull(page)
        assertEquals("148401", page.childrenId)
        assertEquals(128, page.total)
        assertEquals(2, page.items.size)
        assertTrue(page.hasMore)
        assertEquals(1, page.page)
        assertEquals(30, page.pageSize)
        val c0 = page.items[0]
        assertEquals("1666906178", c0.id)
        assertEquals("FYAO-", c0.userName)
        assertEquals("123", c0.userId)
        assertEquals("新婚快乐。", c0.content)
        assertEquals(1726024693L, c0.timeSec)
        assertEquals(2040, c0.likeCount)
        assertEquals(7, c0.replyCount)
        assertTrue(c0.isHot)
        assertFalse(c0.isSinger)
        assertFalse(c0.isPinned, "主列表里的条目不在置顶区")
        assertEquals("148401", c0.specialChildId)
        assertEquals("fc4be23b4e972707f36b8a828a93ba8a", c0.code)
        assertNull(c0.avatarUrl)
        assertEquals(1, c0.images.size)
        assertEquals("https://cmtimgbssdl.cloud.kugou.com/abc.jpg", c0.images[0].url)
        assertEquals(2040, c0.images[0].width)
        assertEquals(1530, c0.images[0].height)
        val c1 = page.items[1]
        assertEquals("2", c1.id)
        assertEquals("路人甲", c1.userName)
        // 头像地址保持原样：MD3 实测酷狗图片域名没有有效 https 证书，改写会导致加载失败
        assertEquals("http://imge.kugou.com/stdmusic/100", c1.avatarUrl)
        // MD3 _parseCommentTime：字符串日期按北京时间解析成秒级时间戳
        assertEquals(1726015093L, c1.timeSec)
        assertEquals(12, c1.likeCount)
        assertTrue(c1.isSinger)
        assertTrue(page.hotItems.isEmpty())
    }

    @Test
    fun `解析_歌手评论与精彩评论合并去重_构成置顶区`() {
        // MD3：hot = star_cmts + weight_list/hot_list，按 id 去重，star 在前
        val root = JsonLite.parse(
            """{"childrenid":"9","data":{"list":[{"commentid":"w1","content":"精彩评论(主列表里也有)"}],"star_cmts":[{"commentid":"s1","content":"歌手本人",
                 "is_star":1}],"weight_list":{"list":[
                 {"commentid":"s1","content":"歌手本人(重复)"},{"commentid":"w1","content":"精彩评论","is_hot":1}]}}}""",
        )
        val page = CommentApi.parsePage(root, 1, 30)!!
        assertEquals(2, page.hotItems.size)
        assertEquals(listOf("s1", "w1"), page.hotItems.map { it.id })
        assertEquals("歌手本人", page.hotItems[0].content)
        assertTrue(page.hotItems[0].isSinger)
        assertTrue(page.hotItems[0].isPinned, "置顶区 = 歌手评论/精彩评论栏（MD3 固定展示在列表顶部）")
        assertFalse(page.hotItems[0].isHot, "只进歌手栏的条目不算精彩评论")
        assertFalse(page.hotItems[1].isSinger)
        assertTrue(page.hotItems[1].isHot)
        assertTrue(page.hotItems[1].isPinned)
        // 主列表里的同一条也标「在置顶区」，界面据此去重、不重复渲染
        assertEquals("w1", page.items[0].id)
        assertTrue(page.items[0].isPinned)
    }

    @Test
    fun `解析_歌手标识_主列表is_star与vinfo9`() {
        // MD3：is_star / isAuthor / vinfo9.singer_status==4 任一成立即为歌手评论
        val root = JsonLite.parse(
            """{"data":{"list":[{"commentid":"a","content":"c","is_star":1},
                {"commentid":"b","content":"c","vinfo9":{"singer_status":4}},
                {"commentid":"c","content":"c","is_star":"0","is_hot":"1"}]}}""",
        )
        val items = CommentApi.parsePage(root, 1, 30)!!.items
        assertTrue(items[0].isSinger)
        assertTrue(items[1].isSinger)
        assertFalse(items[2].isSinger)
        assertTrue(items[2].isHot, "数字以字符串形态漂移也要认")
    }

    @Test
    fun `解析_data缺省时根即data_hot_list可为数组`() {
        // MD3：data = json.data ?? json；hot_list 可直接是数组
        val root = JsonLite.parse(
            """{"status":1,"childrenid":"77","list":[{"id":"a","content":"最热第一条","like_num":99}],
                "hot_list":[{"id":"h1","content":"旧版精彩"}],"count":41}""",
        )
        val page = CommentApi.parsePage(root, 2, 30)!!
        assertEquals("77", page.childrenId)
        assertEquals(1, page.items.size)
        assertEquals(99, page.items[0].likeCount)
        assertEquals("h1", page.hotItems[0].id)
        assertEquals(41, page.total)
        assertFalse(page.hasMore, "条数不足一页且 total 已取完 → 没有下一页")
        assertEquals(2, page.page)
    }

    @Test
    fun `解析_空列表与字段缺失回默认值不崩`() {
        val empty = CommentApi.parsePage(JsonLite.parse("""{"status":1,"data":{"list":[]}}"""), 1, 30)!!
        assertTrue(empty.items.isEmpty())
        assertTrue(empty.hotItems.isEmpty())
        assertEquals(0, empty.total)
        assertFalse(empty.hasMore)
        // 条目字段全缺：默认值；用户名兜底「匿名用户」（MD3 同口径）
        val bare = CommentApi.parsePage(JsonLite.parse("""{"data":{"list":[{"commentid":"x"}]}}"""), 1, 30)!!
        assertEquals(1, bare.items.size)
        assertEquals("匿名用户", bare.items[0].userName)
        assertEquals("", bare.items[0].content)
        assertNull(bare.items[0].avatarUrl)
        assertEquals(0L, bare.items[0].timeSec)
        assertEquals(0, bare.items[0].likeCount)
        assertEquals(0, bare.items[0].replyCount)
        assertEquals("", bare.items[0].specialChildId)
        assertEquals("", bare.items[0].code)
        assertEquals("", bare.items[0].parentId)
        assertEquals("", bare.items[0].userId)
        // list 不是数组 → 空列表而不是崩溃
        val oops = CommentApi.parsePage(JsonLite.parse("""{"data":{"list":"oops"}}"""), 1, 30)!!
        assertTrue(oops.items.isEmpty())
    }

    @Test
    fun `解析_类型漂移与脏条目被跳过或归一`() {
        val root = JsonLite.parse(
            """{"data":{"total":"57","list":["垃圾",null,true,{"commentid":5,"content":"ok","like_count":"3","reply_num":2.7},
                {"content":"没有 id 的条目"},{"commentid":"k","content":"c","images":"oops"},
                {"commentid":"i","content":"c","images":[{"url":"","width":1},{"width":2},{"url":"http://webimg.bssdl.kugou.com/x.jpg"}]}]}}""",
        )
        val page = CommentApi.parsePage(root, 1, 30)!!
        assertEquals(57, page.total, "total 以字符串给出")
        // 无 id 的条目保留但 id 为空串：展示照常；写操作入口（删除/回复）由界面按 id 判空
        assertEquals(listOf("5", "", "k", "i"), page.items.map { it.id })
        assertEquals("ok", page.items[0].content)
        assertEquals(3, page.items[0].likeCount)
        assertEquals(2, page.items[0].replyCount)
        // images 非数组 → 空列表；无 url 的元素跳过；http 图片地址保持原样（MD3 同款）
        assertTrue(page.items[2].images.isEmpty())
        assertEquals(1, page.items[3].images.size)
        assertEquals("http://webimg.bssdl.kugou.com/x.jpg", page.items[3].images[0].url)
        assertEquals(0, page.items[3].images[0].width)
    }

    @Test
    fun `解析_嵌套user与like对象`() {
        val root = JsonLite.parse(
            """{"data":{"list":[{"commentid":"n1","content":"c","user":{"name":"嵌套用户","avatar":"https://a/v.png"},
                "like":{"count":88}}]}}""",
        )
        val c = CommentApi.parsePage(root, 1, 30)!!.items[0]
        assertEquals("嵌套用户", c.userName)
        assertEquals("https://a/v.png", c.avatarUrl)
        assertEquals(88, c.likeCount)
    }

    @Test
    fun `解析_楼层评论_pid为0或空表示直接回复楼主`() {
        val root = JsonLite.parse(
            """{"status":1,"data":{"total":3,"list":[
                {"commentid":"r1","content":"回复楼主","pid":0,"tid":999},
                {"commentid":"r2","content":"回复 r1//@甲:回复楼主","pid":"r1","tid":999}]}}""",
        )
        val page = CommentApi.parsePage(root, 1, 50)!!
        assertEquals(2, page.items.size)
        assertEquals("", page.items[0].parentId, "pid=0 表示直接回复楼主 → 归一为空串")
        assertEquals("r1", page.items[1].parentId)
        assertFalse(page.hasMore)
    }

    @Test
    fun `解析_评论时间_秒级时间戳或北京时间日期串`() {
        fun timeOf(raw: String): Long =
            CommentApi.parsePage(JsonLite.parse("""{"data":{"list":[{"commentid":"t","addtime":$raw}]}}"""), 1, 30)!!
                .items[0].timeSec
        assertEquals(1726024693L, timeOf("1726024693"))
        assertEquals(1726024693L, timeOf("1726024693.0"))
        assertEquals(0L, timeOf("null"))
        assertEquals(0L, timeOf("\"昨天\""))
        val dated = JsonLite.parse("""{"data":{"list":[{"commentid":"t","addtime":"2024-09-11 08:38:13"}]}}""")
        assertEquals(1726015093L, CommentApi.parsePage(dated, 1, 30)!!.items[0].timeSec)
    }

    @Test
    fun `解析_分页游标边界`() {
        fun pageOf(page: Int, count: Int, total: Int): CommentApi.CommentPage {
            val ids = (0 until count).joinToString(",") { """{"commentid":"c$it"}""" }
            return CommentApi.parsePage(JsonLite.parse("""{"data":{"total":$total,"list":[$ids]}}"""), page, 30)!!
        }
        assertTrue(pageOf(1, 30, 100).hasMore, "满页且 total 未取完 → 还有下一页")
        assertTrue(pageOf(1, 7, 100).hasMore, "不足一页但 total 未取完 → 仍有下一页")
        assertTrue(pageOf(2, 30, 100).hasMore)
        assertFalse(pageOf(1, 30, 30).hasMore, "累计 = total → 到底")
        assertFalse(pageOf(2, 7, 37).hasMore, "第 2 页累计 37 = total → 到底")
        assertFalse(pageOf(3, 0, 100).hasMore, "空页 → 到底（防 total 虚高时无限翻页）")
        assertFalse(pageOf(1, 7, 0).hasMore, "total 未知时只按「是否满页」判断，短页即止")
        assertTrue(pageOf(1, 30, 0).hasMore, "total 未知但满页 → 继续")
    }

    @Test
    fun `解析_null或畸形输入回null`() {
        assertNull(CommentApi.parsePage(null, 1, 30))
        assertNull(CommentApi.parsePage(JsonLite.parse("""{"status":1}"""), 1, 30), "没有 data 也没有 list")
        assertNull(CommentApi.parsePage(JsonLite.parse("""{"status":0}"""), 1, 30))
        assertNull(CommentApi.parsePage(JsonLite.parse("""{"data":"不是对象"}"""), 1, 30))
        assertNull(CommentApi.parsePage(JsonLite.parse("""[]"""), 1, 30))
        // 上游业务错误（边车对 status=0 回 502，读入口拿不到 body；这里锁纯函数的口径）
        assertNull(CommentApi.parsePage(JsonLite.parse("""{"status":0,"error_code":20028,"data":{"list":[]}}"""), 1, 30))
    }

    // ---------------------------------------------------------------- 写操作结果归一

    private fun sidecar(rep: NTestSupport.Rep) = NTestSupport.FakeSidecar({ rep }).install()

    /** 假边车记的是原始 query（已 URL 编码，中文会是 %E6…）；断言前解码。 */
    private fun NTestSupport.Req.decoded(name: String): String? =
        param(name)?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    @Test
    fun `写_未登录直接拒绝_一个请求都不发`() {
        AuthStore.clear()
        sidecar(NTestSupport.Rep(200, NTestSupport.OK)).use { fake ->
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.NOT_LOGGED_IN, r.kind)
            assertFalse(r.ok)
            assertEquals(0, fake.seen.size, "未登录时一个请求都不该发")
        }
    }

    @Test
    fun `写_发送成功_status为1`() {
        login()
        sidecar(NTestSupport.Rep(200, """{"status":1}""")).use { fake ->
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.OK, r.kind)
            assertTrue(r.ok)
            val req = fake.to("/comment/music/send").single()
            assertEquals("POST", req.method)
            assertTrue(req.bypass, "写请求必须绕过边车缓存")
            assertEquals("123", req.param("mixsongid"))
            assertEquals("测试内容", req.decoded("content"))
        }
    }

    @Test
    fun `写_风控60045带event_id`() {
        login()
        sidecar(NTestSupport.Rep(502, """{"status":0,"error_code":60045,"msg":"请先完成安全验证","data":{"event_id":"EVT-9"}}""")).use {
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.RISK_CONTROL, r.kind)
            assertFalse(r.ok)
            assertEquals(60045, r.errorCode)
            assertEquals("EVT-9", r.verificationEventId)
        }
    }

    @Test
    fun `写_风控20028带ssaCode`() {
        login()
        // rust 边车在业务错误的 502 body 里注入 ssaCode；没有 event_id 时拿它当验证事件 id
        sidecar(NTestSupport.Rep(502, """{"status":0,"errcode":20028,"error":"本次请求需要验证","ssaCode":"SSA-1"}""")).use {
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.RISK_CONTROL, r.kind)
            assertFalse(r.ok)
            assertEquals(20028, r.errorCode)
            assertEquals("SSA-1", r.verificationEventId)
        }
    }

    @Test
    fun `写_业务错误_其他error_code`() {
        login()
        sidecar(NTestSupport.Rep(502, """{"status":0,"error_code":30010,"error":"评论内容包含敏感词"}""")).use {
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.BUSINESS, r.kind)
            assertFalse(r.ok)
            assertEquals(30010, r.errorCode)
            assertNull(r.verificationEventId)
            assertTrue(r.message.contains("敏感词"), "上游给的文案要带给用户：" + r.message)
        }
    }

    @Test
    fun `写_入参错误400`() {
        login()
        sidecar(NTestSupport.Rep(400, """{"status":0,"error_code":400,"msg":"content 不能为空"}""")).use {
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.BUSINESS, r.kind)
            assertEquals(400, r.errorCode)
            assertTrue(r.message.contains("不能为空"))
        }
    }

    @Test
    fun `写_网络失败_边车连不上`() {
        login()
        NTestSupport.setSidecarBaseUrl(deadBaseUrl())
        val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
        assertEquals(CommentApi.WriteKind.NETWORK, r.kind)
        assertFalse(r.ok)
        assertNull(r.errorCode)
    }

    @Test
    fun `写_网络失败_边车回非JSON的502`() {
        login()
        sidecar(NTestSupport.Rep(502, "<html>Bad Gateway</html>")).use {
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.NETWORK, r.kind)
            assertNull(r.errorCode)
        }
    }

    @Test
    fun `写_登录过期20017归未登录`() {
        login()
        sidecar(NTestSupport.Rep(502, NTestSupport.LOGIN_EXPIRED)).use {
            val r = CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.NOT_LOGGED_IN, r.kind)
            assertEquals(20017, r.errorCode)
        }
    }

    @Test
    fun `写_空内容_本地直接拒绝不发请求`() {
        login()
        sidecar(NTestSupport.Rep(200, """{"status":1}""")).use { fake ->
            val r = CommentApi.sendMusic("   ", mixsongid = "123")
            assertEquals(CommentApi.WriteKind.BUSINESS, r.kind)
            assertFalse(r.ok)
            assertEquals(0, fake.seen.size, "空内容不必浪费一次往返")
        }
    }

    @Test
    fun `写_不自动重试_边车失败只打一次`() {
        login()
        sidecar(NTestSupport.Rep(500, """{"status":0,"error_code":500}""")).use { fake ->
            CommentApi.sendMusic("测试内容", mixsongid = "123")
            assertEquals(1, fake.seen.size, "发评论是真实公开内容，失败也不许自动重试")
        }
    }

    @Test
    fun `写_歌单与专辑_路径与参数`() {
        login()
        sidecar(NTestSupport.Rep(200, """{"status":1}""")).use { fake ->
            assertTrue(CommentApi.sendPlaylist("777", "歌单评论", name = "我的歌单").ok)
            assertTrue(CommentApi.sendAlbum("888", "专辑评论", name = "某专辑").ok)
            val pl = fake.to("/comment/playlist/send").single()
            assertEquals("777", pl.param("playlist_id"))
            assertEquals("我的歌单", pl.decoded("name"))
            assertEquals("歌单评论", pl.decoded("content"))
            val al = fake.to("/comment/album/send").single()
            assertEquals("888", al.param("album_id"))
            assertEquals("专辑评论", al.decoded("content"))
        }
    }

    @Test
    fun `写_楼层回复_参数与引用拼接由边车完成`() {
        login()
        sidecar(NTestSupport.Rep(200, """{"status":1}""")).use { fake ->
            val r = CommentApi.sendFloor(
                specialId = "148401", tid = "1666906178", content = "回复内容",
                resource = CommentApi.CommentResource.PLAYLIST, name = "歌单名",
                replyUserName = "甲", replyContent = "原评论",
            )
            assertTrue(r.ok)
            val req = fake.to("/comment/floor/send").single()
            assertEquals("148401", req.param("special_id"))
            assertEquals("1666906178", req.param("tid"))
            assertEquals("回复内容", req.decoded("content"), "引用后缀（//@甲:原评论）由 rust 边车拼接，Kotlin 不重复拼")
            assertEquals("playlist", req.param("resource_type"))
            assertEquals("甲", req.decoded("reply_user_name"))
            assertEquals("原评论", req.decoded("reply_content"))
        }
    }

    @Test
    fun `写_删除_参数与资源类型`() {
        login()
        sidecar(NTestSupport.Rep(200, """{"status":1}""")).use { fake ->
            val r = CommentApi.delete(cid = "c1", specialId = "148401", mixsongid = "123", tid = "t1")
            assertTrue(r.ok)
            val req = fake.to("/comment/music/del").single()
            assertEquals("c1", req.param("cid"))
            assertEquals("148401", req.param("special_id"))
            assertEquals("123", req.param("mixsongid"))
            assertEquals("t1", req.param("tid"))
            assertEquals("song", req.param("resource_type"))
        }
    }

    @Test
    fun `写_纯函数_parseWrite全口径`() {
        fun bodyOf(status: Int, ec: Int?, ssa: String? = null): Any? {
            val s = StringBuilder("{\"status\":" + status)
            if (ec != null) s.append(",\"error_code\":" + ec)
            if (ssa != null) s.append(",\"ssaCode\":\"" + ssa + "\"")
            s.append("}")
            return JsonLite.parse(s.toString())
        }
        fun k(status: Int, ec: Int?, ssa: String? = null, http: Int = 200): CommentApi.WriteKind =
            CommentApi.parseWrite(KugouApi.UpstreamBody(http, bodyOf(status, ec, ssa)), loggedIn = true).kind
        assertEquals(CommentApi.WriteKind.OK, k(1, null))
        assertEquals(CommentApi.WriteKind.OK, k(1, 0))
        assertEquals(CommentApi.WriteKind.RISK_CONTROL, k(0, 60045))
        assertEquals(CommentApi.WriteKind.RISK_CONTROL, k(0, 20028, ssa = "S"))
        assertEquals(CommentApi.WriteKind.RISK_CONTROL, k(0, 20028), "20028 无 ssaCode 仍是风控")
        assertEquals(CommentApi.WriteKind.NOT_LOGGED_IN, k(0, 20017))
        assertEquals(CommentApi.WriteKind.NOT_LOGGED_IN, k(0, 20018))
        assertEquals(CommentApi.WriteKind.BUSINESS, k(0, 30010))
        assertEquals(CommentApi.WriteKind.BUSINESS, k(0, null), "status=0 没给错误码也算业务失败")
        assertEquals(CommentApi.WriteKind.BUSINESS, k(0, 400))
        assertEquals(CommentApi.WriteKind.NETWORK, CommentApi.parseWrite(null, loggedIn = true).kind, "边车没给出可解析的响应 → 网络")
        assertEquals(CommentApi.WriteKind.NOT_LOGGED_IN, CommentApi.parseWrite(null, loggedIn = false).kind)
        // 边车把业务错误一律包成 502：http 5xx 但 body 是合法业务错误 → 按错误码归一，不算网络
        assertEquals(CommentApi.WriteKind.RISK_CONTROL, k(0, 60045, http = 502))
        assertEquals(CommentApi.WriteKind.BUSINESS, k(0, 30010, http = 502))
    }
}
