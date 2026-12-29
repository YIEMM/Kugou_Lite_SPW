package cn.spw.kugou.lite.mv

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.NativeBridge
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * MV 播放状态快照（替代原 SPW Media Runtime 的 `PlayerState`）。
 */
data class MvPlayerState(
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val paused: Boolean = true,
)

/**
 * 真·内嵌 MV 播放引擎 —— 不依赖外部「SPW Media Runtime」插件，也不弹外部浏览器窗口。
 *
 * ## 实现原理
 *
 * 1. 本机回环随机端口起一个基于纯 `java.base` [ServerSocket] 的流式反向代理（`/stream?t=...`），
 *    补齐 `User-Agent` / `Referer` 并透传 HTTP `Range`（206 Partial Content），不依赖 `jdk.httpserver`。
 * 2. 通过 `kugou_bridge.dll` 内置的 Windows Media Foundation（`IMFMediaEngine` + D3D11 离屏帧服务）
 *    直接硬件解码本地回环流：音频由系统原生管线直出并自动音画同步，视频帧通过 [pollFrame]
 *    回读并转为 Compose [ImageBitmap]，直接内嵌渲染在 Salt Player 页面内。
 */
class MvPlayerEngine {

    private companion object {
        const val TAG = "MvPlayer"
        const val LOOPBACK = "127.0.0.1"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }

    /** 引擎状态，供 [cn.spw.kugou.lite.ui.MvPlayerPage] 展示。 */
    enum class Status {
        Idle,
        Connecting,
        Ready,
        Failed,
    }

    private data class HttpReq(
        val method: String,
        val path: String,
        val rawQuery: String?,
        val headers: Map<String, String>,
    )

    @Volatile
    var status: Status = Status.Idle
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var snapshot: MvPlayerState = MvPlayerState()

    @Volatile
    private var currentUrl: String? = null

    @Volatile
    private var volume01: Double = 1.0

    @Volatile
    private var pendingSeekSeconds: Double = 0.0

    @Volatile
    private var mvHandle: Long = 0L

    @Volatile
    private var currentSeq: Int = 0

    @Volatile
    private var serverRunning = false

    private val nativeLock = ReentrantReadWriteLock()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private var token: String = UUID.randomUUID().toString().replace("-", "")
    private val streamSeq = AtomicInteger(0)

    // 帧复用缓冲（仅由 pollFrame 线程调用）：预分配 1280×720 BGRA，避免每帧 3.7MB GC 抖动
    private val dimsBuf = IntArray(2)
    private val stateBuf = DoubleArray(4)
    private var bgraBuf = ByteArray(1280 * 720 * 4)

    /** 打开（或切换）视频地址，启动内嵌 Media Foundation 播放会话。 */
    @Synchronized
    fun open(url: String, title: String = "MV 播放", resumeSeconds: Double = 0.0): Boolean {
        status = Status.Connecting
        lastError = null
        closeNativePlayer()
        val seq = streamSeq.incrementAndGet()
        currentSeq = seq
        currentUrl = url
        pendingSeekSeconds = resumeSeconds.coerceAtLeast(0.0)
        snapshot = MvPlayerState(positionSeconds = pendingSeekSeconds, paused = false)

        return try {
            if (!NativeBridge.isPrepared()) {
                throw IllegalStateException("原生桥接库尚未初始化")
            }
            ensureServer()
            val port = serverSocket!!.localPort
            val streamUrl = "http://$LOOPBACK:$port/stream?t=$token&v=$seq"
            val handle = NativeBridge.mvOpen(streamUrl)
            if (handle == 0L) {
                val nativeErr = NativeBridge.mvLastError().ifBlank { "未知错误（请确认已重新编译 kugou_bridge.dll）" }
                throw IllegalStateException(nativeErr)
            }
            nativeLock.write {
                mvHandle = handle
                if (volume01 < 0.999) {
                    NativeBridge.mvSetVolume(handle, volume01)
                }
            }
            status = Status.Ready
            Diag.info(TAG, "内嵌 MV 播放器已就绪：$title（端口=$port, v=$seq）")
            true
        } catch (e: Throwable) {
            status = Status.Failed
            lastError = "启动内嵌 MV 播放器失败：${e.message ?: e.javaClass.simpleName}"
            Diag.warn(TAG, lastError.orEmpty())
            false
        }
    }

    /** 当前原始视频直链（供排障/复制）。 */
    fun sourceUrl(): String? = currentUrl

    fun play() {
        nativeLock.read {
            val h = mvHandle
            if (h != 0L) NativeBridge.mvPlay(h)
        }
        snapshot = snapshot.copy(paused = false)
    }

    fun pause() {
        nativeLock.read {
            val h = mvHandle
            if (h != 0L) NativeBridge.mvPause(h)
        }
        snapshot = snapshot.copy(paused = true)
    }

    fun seek(seconds: Double) {
        val s = seconds.coerceAtLeast(0.0)
        pendingSeekSeconds = 0.0
        nativeLock.read {
            val h = mvHandle
            if (h != 0L) NativeBridge.mvSeek(h, s)
        }
        snapshot = snapshot.copy(positionSeconds = s)
    }

    fun setVolume(percent: Double) {
        val v = (percent.coerceIn(0.0, 100.0) / 100.0)
        volume01 = v
        nativeLock.read {
            val h = mvHandle
            if (h != 0L) NativeBridge.mvSetVolume(h, v)
        }
    }

    /** 拉取最新播放进度与状态；若存在切换清晰度后的续播点，元数据就绪后自动跳转。 */
    fun state(): MvPlayerState {
        nativeLock.read {
            val h = mvHandle
            if (h != 0L && NativeBridge.mvGetState(h, stateBuf)) {
                val pos = stateBuf[0].coerceAtLeast(0.0)
                val dur = stateBuf[1].coerceAtLeast(0.0)
                val paused = stateBuf[2] >= 0.5
                val errCode = stateBuf[3].toInt()
                if (pendingSeekSeconds > 0.5 && dur > 0.0) {
                    val target = pendingSeekSeconds.coerceAtMost((dur - 0.5).coerceAtLeast(0.0))
                    pendingSeekSeconds = 0.0
                    NativeBridge.mvSeek(h, target)
                }
                if (errCode != 0 && dur <= 0.0 && status == Status.Ready) {
                    lastError = "视频流解码失败（MediaEngine error=$errCode）"
                    status = Status.Failed
                }
                snapshot = MvPlayerState(positionSeconds = pos, durationSeconds = dur, paused = paused)
            }
        }
        return snapshot
    }

    /**
     * 拉取一帧新的解码视频画面并转为 Compose [ImageBitmap]。
     * 直接将 D3D11 硬解出的 BGRA_8888 写入复用缓冲并喂给 Skia Bitmap，跳过 BufferedImage 逐像素转换。
     * 若当前时间点无新帧返回 `null`（调用方保留上一帧即可）。
     */
    fun pollFrame(): ImageBitmap? {
        val rc = nativeLock.read {
            val h = mvHandle
            if (h == 0L) return null
            NativeBridge.mvPollFrameInto(h, bgraBuf, dimsBuf)
        }
        if (rc == -1) {
            val need = dimsBuf[0] * dimsBuf[1] * 4
            if (need > 0 && need > bgraBuf.size) {
                bgraBuf = ByteArray(need)
            }
            return null
        }
        if (rc != 1) return null
        val w = dimsBuf[0]
        val hPx = dimsBuf[1]
        if (w <= 0 || hPx <= 0 || bgraBuf.size < w * hPx * 4) return null

        val skiaBmp = Bitmap()
        skiaBmp.installPixels(
            ImageInfo(w, hPx, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
            bgraBuf,
            w * 4,
        )
        skiaBmp.setImmutable()
        return skiaBmp.asComposeImageBitmap()
    }

    @Synchronized
    fun closePlayer() {
        currentSeq = 0
        currentUrl = null
        closeNativePlayer()
    }

    @Synchronized
    fun shutdown() {
        closePlayer()
        serverRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        bgraBuf = ByteArray(0)
        status = Status.Idle
        snapshot = MvPlayerState()
    }

    private fun closeNativePlayer() {
        val h = nativeLock.write {
            val old = mvHandle
            mvHandle = 0L
            old
        }
        if (h != 0L) {
            runCatching { NativeBridge.mvClose(h) }
        }
    }

    // ------------------------------------------------------------ 内嵌 HTTP 流式代理（纯 java.base ServerSocket）

    private fun ensureServer() {
        if (serverSocket != null && serverRunning) return
        token = UUID.randomUUID().toString().replace("-", "")
        val ss = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))
        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "mv-http-worker").apply { isDaemon = true }
        }
        serverSocket = ss
        workerPool = pool
        serverRunning = true

        val acceptor = Thread({
            while (serverRunning && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    pool.execute { handleClient(client) }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }, "mv-http-accept").apply {
            isDaemon = true
            start()
        }
        acceptThread = acceptor
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 15_000
                val input = BufferedInputStream(s.getInputStream())
                val output = BufferedOutputStream(s.getOutputStream())
                val req = readHttpRequest(input) ?: return
                if (req.path == "/stream") {
                    handleStreamProxy(req, output)
                } else {
                    sendText(output, 404, "text/plain; charset=utf-8", "not found")
                }
                output.flush()
            }
        }
    }

    private fun readHttpRequest(input: InputStream): HttpReq? {
        val requestLine = readAsciiLine(input) ?: return null
        if (requestLine.isEmpty()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.ROOT)
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val rawQuery = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else null

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }
        return HttpReq(method, path, rawQuery, headers)
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var gotAny = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (gotAny) baos.toString(StandardCharsets.ISO_8859_1) else null
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 8192) break
        }
        return baos.toString(StandardCharsets.ISO_8859_1)
    }

    private fun validToken(req: HttpReq): Boolean {
        val q = req.rawQuery ?: return false
        val t = q.split("&")
            .firstOrNull { it.startsWith("t=") }
            ?.removePrefix("t=")
            ?: return false
        return t == token
    }

    private fun handleStreamProxy(req: HttpReq, out: OutputStream) {
        if (!validToken(req)) {
            sendText(out, 403, "text/plain; charset=utf-8", "forbidden")
            return
        }
        val reqSeq = req.rawQuery?.split("&")?.firstOrNull { it.startsWith("v=") }?.removePrefix("v=")?.toIntOrNull()
        if (reqSeq != null && reqSeq != currentSeq) {
            sendText(out, 404, "text/plain; charset=utf-8", "stale stream")
            return
        }
        val target = currentUrl
        if (target.isNullOrBlank()) {
            sendText(out, 404, "text/plain; charset=utf-8", "no video")
            return
        }

        var conn: HttpURLConnection? = null
        try {
            val targetUri = URI(target)
            conn = (targetUri.toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 30_000
                requestMethod = if (req.method == "HEAD") "HEAD" else "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                if (!targetUri.host.isNullOrBlank()) {
                    setRequestProperty("Referer", URI(targetUri.scheme, targetUri.host, "/", null).toASCIIString())
                }
                val range = req.headers["range"]
                if (!range.isNullOrBlank()) {
                    setRequestProperty("Range", range)
                }
            }

            val code = conn.responseCode
            val contentType = conn.contentType ?: "video/mp4"
            val contentLength = conn.contentLengthLong
            val contentRange = conn.getHeaderField("Content-Range")
            val acceptRanges = conn.getHeaderField("Accept-Ranges") ?: "bytes"

            val head = StringBuilder(256)
                .append("HTTP/1.1 ").append(code).append(' ').append(reasonPhrase(code)).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Connection: close\r\n")
            if (!contentRange.isNullOrBlank()) {
                head.append("Content-Range: ").append(contentRange).append("\r\n")
            }
            if (contentLength >= 0) {
                head.append("Content-Length: ").append(contentLength).append("\r\n")
            }
            head.append("\r\n")
            out.write(head.toString().toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()

            if (req.method != "HEAD") {
                val input = if (code >= 400) conn.errorStream else conn.inputStream
                if (input != null) {
                    input.use { src ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = src.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                }
            }
        } catch (_: Throwable) {
            // 拖动进度或切换清晰度时 Media Foundation 主动断开旧连接，属于正常行为
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun sendText(out: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val head = StringBuilder(160)
            .append("HTTP/1.1 ").append(code).append(' ').append(reasonPhrase(code)).append("\r\n")
            .append("Content-Type: ").append(contentType).append("\r\n")
            .append("Content-Length: ").append(bytes.size).append("\r\n")
            .append("Cache-Control: no-store\r\n")
            .append("Connection: close\r\n\r\n")
            .toString()
        out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        416 -> "Range Not Satisfiable"
        else -> "Status"
    }
}
