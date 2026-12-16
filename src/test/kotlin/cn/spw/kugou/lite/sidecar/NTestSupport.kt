package cn.spw.kugou.lite.sidecar

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * N（网络与接口层）2026-12-13 这一批新增用例共用的测试支撑：假边车 + 边车地址与登录态的隔离。
 *
 * 只服务单测：假边车是本机回环上的 `com.sun.net.httpserver`，按路径回预设响应，
 * 并记下每个进来的请求（方法、路径、query、有没有 `x-apicache-bypass`）。
 * 生产代码一行都不认识这里的东西。
 */
internal object NTestSupport {

    /** 假边车收到的请求。 */
    class Req(
        val method: String,
        val path: String,
        val rawQuery: String,
        val bypass: Boolean,
    ) {
        private val params: Map<String, String> by lazy {
            rawQuery.split('&').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i) to part.substring(i + 1)
            }.toMap()
        }

        fun param(name: String): String? = params[name]

        override fun toString(): String = "$method $path?$rawQuery${if (bypass) " [bypass]" else ""}"
    }

    /** 假边车要回的响应。[delayMs] 大于 0 时先等这么久再回（模拟边车慢慢才给结论）。 */
    class Rep(val code: Int, val body: String, val delayMs: Long = 0L)

    /**
     * 假边车。[handler] 按请求决定回什么；返回 null 表示 404。
     * 用 `use { }` 包住用例，关掉时顺带把边车地址复原。
     */
    class FakeSidecar(
        private val handler: (Req) -> Rep?,
        /** 每个请求进来、还没应答之前先调一次（需要卡住某个请求的用例用）。 */
        private val onArrive: ((Req) -> Unit)? = null,
    ) : AutoCloseable {

        val seen = CopyOnWriteArrayList<Req>()
        val baseUrl: String

        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "n-fake-sidecar").apply { isDaemon = true }
        }
        private var previousBase: Any? = null
        private var installed = false

        init {
            server.executor = executor
            server.createContext("/") { ex ->
                val req = Req(
                    method = ex.requestMethod,
                    path = ex.requestURI.path,
                    rawQuery = ex.requestURI.rawQuery.orEmpty(),
                    bypass = ex.requestHeaders.getFirst("x-apicache-bypass") != null,
                )
                seen += req
                onArrive?.invoke(req)
                val rep = handler(req) ?: Rep(404, """{"status":0,"error":"no route"}""")
                if (rep.delayMs > 0L) {
                    try {
                        Thread.sleep(rep.delayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                val bytes = rep.body.toByteArray(Charsets.UTF_8)
                try {
                    ex.sendResponseHeaders(rep.code, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                } catch (_: java.io.IOException) {
                    // 客户端已经不等了（超时走人），假边车这边不用管
                }
            }
            server.start()
            baseUrl = "http://127.0.0.1:${server.address.port}"
        }

        fun count(path: String): Int = seen.count { it.path == path }

        fun to(path: String): List<Req> = seen.filter { it.path == path }

        /** 把边车地址指到假边车；重复调用不覆盖第一次记下的原值。 */
        fun install(): FakeSidecar {
            if (!installed) {
                previousBase = sidecarBaseUrl()
                installed = true
            }
            setSidecarBaseUrl(baseUrl)
            return this
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
            if (installed) setSidecarBaseUrl(previousBase)
        }
    }

    /**
     * 按路径回预设序列：序列用完最后一个就一直回它（与 KugouApiWriteCacheBypassTest 的假边车同口径）。
     * 序列不是线程安全的，只在串行请求的用例里用。
     */
    class Scripts {
        private val map = HashMap<String, ArrayDeque<Pair<Int, String>>>()

        fun route(path: String, vararg replies: Pair<Int, String>) {
            map[path] = ArrayDeque(replies.toList())
        }

        fun build(): (Req) -> Rep? {
            val scripts = map.mapValues { ArrayDeque(it.value) }
            val handle: (Req) -> Rep? = { req ->
                val script = scripts[req.path]
                if (script == null) {
                    null
                } else {
                    val reply = if (script.size > 1) script.removeFirst() else script.first()
                    Rep(reply.first, reply.second)
                }
            }
            return handle
        }
    }

    // ---------------------------------------------------------------- 全局状态

    private val baseUrlField = SidecarManager::class.java.getDeclaredField("baseUrl").apply { isAccessible = true }

    fun sidecarBaseUrl(): Any? = baseUrlField.get(SidecarManager)

    fun setSidecarBaseUrl(url: Any?) {
        baseUrlField.set(SidecarManager, url)
    }

    /**
     * 用例开头的标准姿势：清登录态、指到临时目录、按给定凭证登录。
     * 默认一个已登录的账号，大部分用例关心的正是「登录了还出问题」。
     */
    fun login(dir: File, token: String = "TK-OLD", userId: String = "UID-1", nickname: String? = "昵称") {
        AuthStore.clear()
        AuthStore.configure(dir)
        AuthStore.save(token, userId, nickname)
    }

    /** 用例结尾：清登录态、清「刚写过」标记，并用一次成功请求把登录 / 风控标记归零，不影响别的测试类。 */
    fun cleanup() {
        KugouApi.resetDirtyMarksForTest()
        AuthStore.clear()
        FakeSidecar({ Rep(200, """{"status":1}""") }).install().use { KugouApi.getRaw("/n-ping") }
    }

    /** 常用响应体。 */
    val LOGIN_EXPIRED = """{"status":0,"error_code":20017}"""
    val RISK_CONTROL = """{"status":0,"errcode":20028,"error":"本次请求需要验证"}"""
    val OK = """{"status":1}"""
    val SONG_URL_OK = """{"status":1,"url":["http://cdn.example/a.mp3"],"extName":"mp3"}"""

    /** 最小的一首歌（hash 取流键）。 */
    fun song(hash: String = "H1"): Song = Song(
        fileName = "歌手 - 歌名",
        title = "歌名",
        singer = "歌手",
        hash = hash,
        durationSec = 200,
        imageUrl = null,
        fileSize = 0,
        payType = 0,
        albumName = null,
        albumAudioId = "",
    )
}
