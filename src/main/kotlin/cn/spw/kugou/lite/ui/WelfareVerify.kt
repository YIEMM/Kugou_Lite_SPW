package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.JsonLite
import cn.spw.kugou.lite.sidecar.NativeLibExtractor
import java.io.File
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 20028 二次安全验证的纯逻辑（eventid 解析 + 状态机 + WebView2 helper 主路径
 * + 浏览器验证页兜底）。
 *
 * ## R15 方案决策：两条验证路径及降级关系
 *
 * 调查结论（sidecar/rust/src/modules/verify.rs、KuGouMusicApi 的 module 目录 JS、
 * MD3 上游 verify_captcha_dialog.dart + assets/web/verify_captcha.html）：
 *
 * 1. **验证本质是腾讯 TCaptcha 滑块网页**。`/get/verify/info` 返回的
 *    `data` 里只有 `sessionid / v_type / txappid / business / url`，
 *    **没有验证图 URL**（v_type=23 是拉起腾讯滑块组件，32 是短信码，
 *    两者都不是图片验证码）。
 * 2. **verifycode 契约**（verify.rs / MD3 页面同款）：v_type=23 时
 *    `KGCodeTX|{"ticket":...,"randstr":...,"txappid":...}`，其中
 *    ticket/randstr 来自 `TCaptcha.js` 的 `new TencentCaptcha(appid, cb)`
 *    回调（ret==0）；v_type=32 时 verifycode 就是短信码。sid/edt 行为
 *    指纹由 rust 侧 `gen_sid_edt` 自动生成，插件无需传递。
 * 3. **主路径 = WebView2 helper**（`sidecar/webview_helper/`，wry+tao 独立
 *    exe，可行性 spike 全绿）：插件解压 helper exe 并启动，helper 弹出
 *    WebView2 窗口跑同一个 TCaptcha 页面，页面 JS 拿到票据后经 wry IPC
 *    （`window.ipc.postMessage`）回传 helper，helper 把票据以一行 JSON
 *    写到 stdout 后退出。插件读 stdout **自动提交 + 自动重试 signIn**，
 *    用户全程无需复制粘贴（对齐 MD3 的 WebView 弹窗体验）。
 *    窗口标题「酷狗安全验证」，默认 5 分钟超时。
 * 4. **兜底路径 = 浏览器 + 粘贴**：helper exe 缺失（未随包打进 jar/非
 *    Windows）、启动失败（WebView2 运行时缺失）、超时或输出无法解析时，
 *    自动切回「生成临时验证页用系统默认浏览器打开 + 用户复制 KGCodeTX
 *    粘贴回插件」。TCaptcha.js 本就面向任意网页嵌入，MD3 在 WebView 的
 *    file:// 源跑通、KuGouMusicApi 的 public/verifySlide.html 是纯浏览器
 *    先例；已知边界：腾讯侧若对该 txappid 配了域名白名单，浏览器内可能
 *    校验失败——用户可收起卡片，不影响听歌主功能。
 * 5. **两路径 verifycode 契约完全一致**（同一个 `KGCodeTX|{...}` 格式），
 *    状态机复用同一套 AwaitTicket → Submitting → Done 转移；区别只在
 *    「票据怎么回到插件」：helper 自动回流 vs 用户手动粘贴。
 * 6. **只支持 v_type=23**：对齐 MD3（`vType != 23 → return false`），
 *    短信类型（32）没有「触发下发短信」的桥接，明确提示暂不支持。
 * 7. **提交成功后自动重试一次 signIn**：对齐 MD3 `_signInOnce` 循环里的
 *    verifyAttempted 语义（claim 重试会命中 131001 已领取，不阻断升级）。
 *
 * 纯逻辑全部抽成顶层函数便于单测（WelfareVerifyTest）；进程启动/浏览器
 * 打开是环境 I/O，不强行单测。
 */

/** NEED_VERIFY 文案里 eventid 的解析正则：`（eventid=ssaCode）`，全角右括号/半角右括号/空白处截断。 */
private val VERIFY_EVENTID_REGEX = Regex("eventid=([^）)\\s]+)")

/**
 * 从签到失败文案解析 20028 的 eventid（ssaCode）。
 *
 * [WelfareApi.signIn] 只回 `(Boolean, String)`，ssaCode 不单独透出，
 * `verifyNeededMsg` 拼进文案的 `（eventid=...）` 是 UI 的唯一通道。
 *
 * @return eventid；文案不是 NEED_VERIFY（或 eventid 为空）时返回 null
 */
internal fun parseVerifyEventId(message: String): String? =
    VERIFY_EVENTID_REGEX.find(message)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

/** 查询验证参数失败的统一文案（verifyInfo 返回 null 或 txappid 为空，MD3 同款判定）。 */
internal const val VERIFY_INFO_FAIL_MSG = "验证参数查询失败：txappid 为空或请求未响应"

/**
 * 验证流程状态机。
 *
 * ```
 * Idle ──begin──▶ LoadingInfo ──onVerifyInfo(23,txappid)──▶ AwaitTicket ──startSubmit──▶ Submitting
 *                     │   │                                     ▲                          │
 *                     │   └─(txappid 空)──▶ VerifyFailed        └────(提交失败,可重粘贴)────┤
 *                     └─(请求失败)──────▶ VerifyFailed                                     │ ok
 *                                                        Done ◀───────────────────────────┘
 * ```
 * 状态转移全部是无副作用的纯函数，UI 层只负责调接口并把结果喂回状态机。
 */
internal sealed interface WelfareVerifyState {
    /** 未在进行验证（初始/已收起）。 */
    object Idle : WelfareVerifyState

    /** 正在查询验证格式（/get/verify/info）。 */
    data class LoadingInfo(val eventid: String) : WelfareVerifyState

    /** 等待用户在浏览器完成滑块并粘贴票据。 */
    data class AwaitTicket(val eventid: String, val vType: Int, val txappid: String) : WelfareVerifyState

    /** 正在提交验证码（/verify/user/info）。 */
    data class Submitting(val eventid: String, val vType: Int, val txappid: String, val code: String) : WelfareVerifyState

    /** 验证类型暂不支持（仅实现腾讯滑块 v_type=23，对齐 MD3）。 */
    data class Unsupported(val eventid: String, val vType: Int) : WelfareVerifyState

    /** 验证链路失败（查询失败等），展示原因。 */
    data class VerifyFailed(val eventid: String, val reason: String) : WelfareVerifyState

    /** 验证提交成功（UI 收到此态后自动重试一次 signIn）。 */
    object Done : WelfareVerifyState
}

/** 进入验证流程：开始查询验证格式。 */
internal fun beginVerify(current: WelfareVerifyState, eventid: String): WelfareVerifyState =
    WelfareVerifyState.LoadingInfo(eventid)

/**
 * 查询结果回填（对应 MD3 `_handleVerifyCaptcha` 的判定顺序）：
 * txappid 空 = 失败；v_type=23 = 等待票据；其余类型 = 不支持。
 */
internal fun onVerifyInfo(current: WelfareVerifyState, vType: Int, txappid: String): WelfareVerifyState {
    val eventid = (current as? WelfareVerifyState.LoadingInfo)?.eventid ?: return current
    return when {
        txappid.isEmpty() -> WelfareVerifyState.VerifyFailed(eventid, VERIFY_INFO_FAIL_MSG)
        vType == 23 -> WelfareVerifyState.AwaitTicket(eventid, vType, txappid)
        else -> WelfareVerifyState.Unsupported(eventid, vType)
    }
}

/** 查询请求本身失败（verifyInfo 返回 null）。 */
internal fun onVerifyInfoFailed(current: WelfareVerifyState): WelfareVerifyState {
    val eventid = (current as? WelfareVerifyState.LoadingInfo)?.eventid ?: return current
    return WelfareVerifyState.VerifyFailed(eventid, VERIFY_INFO_FAIL_MSG)
}

/** 提交粘贴的票据；空白票据或非等待态原样返回（不进入提交）。 */
internal fun startSubmit(current: WelfareVerifyState, code: String): WelfareVerifyState {
    val awaiting = current as? WelfareVerifyState.AwaitTicket ?: return current
    val trimmed = code.trim()
    if (trimmed.isEmpty()) return awaiting
    return WelfareVerifyState.Submitting(awaiting.eventid, awaiting.vType, awaiting.txappid, trimmed)
}

/**
 * 提交结果回填：成功进入 [WelfareVerifyState.Done]；失败回到等待票据态，
 * 允许用户重新打开验证页再粘贴（对齐 MD3 验证失败可重试）。
 */
internal fun onSubmitResult(current: WelfareVerifyState, ok: Boolean): WelfareVerifyState {
    val submitting = current as? WelfareVerifyState.Submitting ?: return current
    return if (ok) {
        WelfareVerifyState.Done
    } else {
        WelfareVerifyState.AwaitTicket(submitting.eventid, submitting.vType, submitting.txappid)
    }
}

// ------------------------------------------------------------ 验证网页

/** txappid 只允许字母/数字/下划线/连字符（它会被内嵌进 HTML，先做白名单防注入）。 */
private val TXAPPID_SAFE_REGEX = Regex("[A-Za-z0-9_-]+")

/** 校验并放行安全的 txappid；含 HTML 特殊字符或为空时返回 null。 */
internal fun safeTxappid(txappid: String): String? =
    txappid.takeIf { TXAPPID_SAFE_REGEX.matches(it) }

/**
 * 生成浏览器验证页 HTML。
 *
 * 镜像 MD3 的 `assets/web/verify_captcha.html`：动态加载腾讯 TCaptcha.js、
 * `new TencentCaptcha(txappid, cb)` 拉起滑块；**唯一差异**是 MD3 通过
 * JS Channel 把 verifycode 回传给 Flutter，这里没有 Channel 可用，
 * 改为把 `KGCodeTX|{...}` 写进只读文本框让用户复制回插件。
 *
 * 注意：页面 JS 全程不用模板字符串，避免 Kotlin 字符串转义干扰。
 */
internal fun buildCaptchaHtml(txappid: String): String {
    val appId = safeTxappid(txappid)
        ?: return "<!DOCTYPE html><html lang=\"zh-CN\"><meta charset=\"utf-8\"><body>" +
            "<div style=\"padding:24px;font-size:15px\">验证参数异常，请返回重新发起验证。</div></body></html>"
    val page = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>酷狗安全验证</title>
  <style>
    * { margin: 0; padding: 0; box-sizing: border-box; }
    html, body { width: 100%; height: 100%; }
    body {
      display: flex; align-items: center; justify-content: center;
      background: #f7f8fa;
      font-family: -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif;
    }
    #captchaBox { width: 100%; height: 100%; display: flex; align-items: center; justify-content: center; }
    .tip { font-size: 15px; color: #555; text-align: center; padding: 16px; line-height: 1.6; }
    #out { display: none; padding: 24px; }
    #out .tip { padding: 0 0 16px 0; text-align: left; }
    #codeBox {
      width: 100%; height: 140px; font-family: monospace; font-size: 13px;
      padding: 10px; border: 1px solid #d0d3d8; border-radius: 8px; background: #fff;
    }
  </style>
</head>
<body>
  <div id="captchaBox"><div class="tip" id="tip">安全验证加载中…</div></div>
  <div id="out">
    <div class="tip">验证已通过。请复制下面的验证码，回到插件粘贴并点击「提交验证」。</div>
    <textarea id="codeBox" readonly></textarea>
  </div>
  <script>
    var TXAPPID = '__TXAPPID__';
    function showCode(verifycode) {
      document.getElementById('captchaBox').style.display = 'none';
      document.getElementById('out').style.display = 'block';
      document.getElementById('codeBox').value = verifycode;
      document.getElementById('codeBox').select();
    }
    function showTip(text) {
      document.getElementById('tip').textContent = text;
    }
    function loadScript(url, cb) {
      var s = document.createElement('script');
      s.src = url;
      s.onload = function () { cb(); };
      s.onerror = function () { cb(new Error('load failed')); };
      document.head.appendChild(s);
    }
    function start() {
      if (typeof TencentCaptcha === 'undefined') {
        showTip('验证组件加载失败，请检查网络后回到插件重试');
        return;
      }
      showTip('');
      try {
        var captcha = new TencentCaptcha(TXAPPID, function (res) {
          if (res.ret === 0) {
            // 验证通过：拼接酷狗要求的 verifycode（KGCodeTX 前缀 + JSON），与 MD3 页面同契约
            var verifycode = 'KGCodeTX|' + JSON.stringify({
              ticket: res.ticket,
              randstr: res.randstr,
              txappid: TXAPPID,
            });
            showCode(verifycode);
          } else {
            showTip('验证未完成（已取消），请回到插件重新打开验证页');
          }
        }, { type: '', showHeader: false, ready: function () {} });
        captcha.show();
      } catch (e) {
        showTip('验证组件初始化异常，请回到插件重试');
      }
    }
    loadScript('https://turing.captcha.qcloud.com/TCaptcha.js', function (err) {
      if (err) { showTip('验证组件加载失败（网络异常），请回到插件重试'); return; }
      start();
    });
  </script>
</body>
</html>
"""
    return page.replace("__TXAPPID__", appId)
}

/**
 * 生成验证页临时文件并用系统默认浏览器打开。
 *
 * @return null = 已成功打开；非 null = 给用户看的失败原因（含可手动访问的文件 URI）
 */
internal fun openCaptchaPage(txappid: String): String? {
    val dir = File(System.getProperty("java.io.tmpdir"), "kugou-lite-captcha")
    return runCatching {
        dir.mkdirs()
        val file = File(dir, "verify_captcha.html")
        file.writeText(buildCaptchaHtml(txappid), Charsets.UTF_8)
        if (openFileInBrowser(file)) null
        else "无法自动打开浏览器，请手动用浏览器打开：${file.toURI()}"
    }.getOrElse { e -> e.message?.takeIf { it.isNotBlank() }?.let { "打开验证页失败：$it" } ?: "打开验证页失败，请稍后重试" }
}

/** 系统默认浏览器打开本地文件；Desktop 不可用/失败时退回命令行。 */
internal fun openFileInBrowser(file: File): Boolean {
    runCatching {
        if (java.awt.Desktop.isDesktopSupported() &&
            java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)
        ) {
            java.awt.Desktop.getDesktop().browse(URI(file.toURI().toString()))
            return true
        }
    }
    return runCatching {
        val os = System.getProperty("os.name", "").lowercase()
        val cmd = when {
            os.contains("win") -> listOf("cmd", "/c", "start", "", file.toURI().toString())
            os.contains("mac") -> listOf("open", file.absolutePath)
            else -> listOf("xdg-open", file.absolutePath)
        }
        ProcessBuilder(cmd).start().waitFor(3, TimeUnit.SECONDS)
    }.getOrDefault(false)
}

// ------------------------------------------------------------ WebView2 helper 主路径
// R15：helper（sidecar/webview_helper，wry+tao 独立 exe）弹 WebView2 窗口跑
// 同一个 TCaptcha 页面，票据经 wry IPC 回传 helper、以一行 JSON 写 stdout
// 后退出；本文件负责解压 exe、构造命令行、读 stdout、解析票据。
// helper 缺失/启动失败/超时/输出不可解析 → 返回 null，UI 层回退浏览器+粘贴。

/** helper exe 在插件 jar 资源里的名字（与 kugou_server.dll 同机制打包）。 */
internal const val HELPER_EXE_NAME = "verify_helper.exe"

/** 打包路径常量（jar 内 `native/` 目录，构建脚本产物落这里）。 */
internal const val HELPER_RESOURCE_PATH = "native/$HELPER_EXE_NAME"

/**
 * helper 默认超时（秒）：对齐 MD3 验证弹窗 3 分钟 + 缓冲。
 * helper 自己到点退出（输出空票据），这里只是 Kotlin 侧等待上限的一部分。
 */
internal const val DEFAULT_HELPER_TIMEOUT_SEC = 300

/**
 * 超时夹紧：30 秒下限（滑块没这么快，防误设）、600 秒上限（防呆）。
 * helper 侧按同一约定处理，异常值在这里先修正。
 */
internal fun clampHelperTimeout(sec: Int): Int = sec.coerceIn(30, 600)

/**
 * helper 命令行构造。
 *
 * 约定（sidecar/webview_helper/src/main.rs 同步实现）：
 * `verify_helper.exe --txappid <appid> --timeout <secs>`
 *
 * 注意 txappid 直接作为进程参数传递（ProcessBuilder 不经 shell，无注入面）；
 * helper 内部嵌 HTML 前会再做一次同样的白名单校验（safeTxappid 同规则）。
 */
internal fun buildHelperCommand(exe: File, txappid: String, timeoutSec: Int): List<String> =
    listOf(
        exe.absolutePath,
        "--txappid", txappid,
        "--timeout", clampHelperTimeout(timeoutSec).toString(),
    )

/**
 * 解析 helper 的 stdout（一行 JSON）。
 *
 * 协议：
 * - 成功：`{"ticket":"KGCodeTX|{...}"}`（ticket 值本身是 JSON，serde_json 已转义）
 * - 超时/取消：`{"ticket":""}`
 * - 启动失败：`{"error":"..."}`，exit != 0
 *
 * @return 非空票据；空票据/无法解析/error 对象一律返回 null（触发兜底）
 */
internal fun parseHelperTicket(stdout: String): String? {
    if (stdout.isBlank()) return null
    val line = stdout.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("{") && it.endsWith("}") }
        .lastOrNull()
        ?: stdout.trim()
    val root = runCatching { JsonLite.parse(line) }.getOrNull() ?: return null
    val ticket = JsonLite.asString(JsonLite.dig(root, "ticket")).orEmpty()
    return ticket.takeIf { it.isNotBlank() }
}

/**
 * 主路径：解压 helper exe → 启动 → 等待票据。
 *
 * - 解压复用 [NativeLibExtractor]（sha256 指纹 + 原子写，与 kugou_server.dll
 *   同目录 `<数据目录>/native/`）；jar 内资源缺失（未随包打包）直接 null。
 * - stdout 用独立读线程收（helper 退出即 EOF），主线程 [waitFor] 等进程，
 *   超时 = helper 超时 + 30 秒余量，超时强杀返回 null。
 * - stderr 保持独立管道不读：helper 的 stderr 量极小，即便意外撑满也会被
 *   waitFor 超时强杀兜住，不会混入 stdout 协议内容。
 *
 * @return 非空票据；任何失败（解压/启动/超时/解析）返回 null
 */
internal fun runHelperForTicket(txappid: String, timeoutSec: Int = DEFAULT_HELPER_TIMEOUT_SEC): String? {
    val exe = runCatching { NativeLibExtractor.extract(Diag.dataDir, HELPER_EXE_NAME) }
        .onFailure { Diag.info("[welfare] helper exe 解压失败（回退浏览器）：${it.message}") }
        .getOrNull() ?: return null

    val cmd = buildHelperCommand(exe, txappid, timeoutSec)
    Diag.info("[welfare] helper 启动：${exe.absolutePath}")
    return runCatching {
        val proc = ProcessBuilder(cmd).start()
        // stdout 读到 EOF（helper 输出一行后退出）；FutureTask 便于带超时取结果
        val outTask = FutureTask { proc.inputStream.bufferedReader().readText() }
        Thread(outTask, "welfare-helper-out").apply { isDaemon = true }.start()

        val finished = proc.waitFor(clampHelperTimeout(timeoutSec).toLong() + 30, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            Diag.info("[welfare] helper 超时未退出（回退浏览器）")
            return null
        }
        val out = outTask.get(10, TimeUnit.SECONDS)
        val ticket = parseHelperTicket(out)
        Diag.info("[welfare] helper exit=${proc.exitValue()} ticket=${ticket != null}")
        ticket
    }.onFailure { Diag.info("[welfare] helper 运行异常（回退浏览器）：${it.message}") }
        .getOrNull()
}
