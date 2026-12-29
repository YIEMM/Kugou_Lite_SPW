package cn.spw.kugou.lite.diag

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 诊断日志。
 *
 * 设计原则：
 * - **永不抛异常**。它要在插件最坏情况下还能工作，任何 IO 失败都吞掉。
 * - 同时写 stdout 与文件：stdout 进宿主控制台，文件用于用户反馈问题时附上。
 * - **落盘与输出之前统一脱敏**（[redact]）：日志里不能出现 token。
 * - 写到 `%APPDATA%/Salt Player for Windows/workshop/data/cn.spw.kugou.lite/logs/`。
 */
object Diag {

    private const val PLUGIN_ID = "cn.spw.kugou.lite"
    private val FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    /** 系统属性：指定日志目录。只有测试构建会设它（见 build.gradle.kts 的 test 任务）。 */
    const val LOG_DIR_PROPERTY = "cn.spw.kugou.lite.logDir"

    /**
     * 插件私有数据目录：`%APPDATA%/Salt Player for Windows/workshop/data/<pluginId>`。
     *
     * 这个目录由宿主 workshop 创建并管理，卸载插件时会被一起清掉，
     * 所以适合放运行时产物（[SidecarManager] 下载的 app_win.exe、
     * [cn.spw.kugou.lite.sidecar.AuthStore] 存的登录态）。
     *
     * **为什么不从 `PluginContext` 取**：workshop API 的这个版本没有稳定暴露
     * 数据目录访问器（`spw-workshop-api` 的 jar 不在常规 Gradle 模块缓存里，
     * 无法用 javap 确认成员）。而 `APPDATA` 路径是宿主自己的约定，
     * 已知且稳定，直接拼更可靠。
     */
    val dataDir: File by lazy {
        val base = System.getenv("APPDATA") ?: System.getProperty("user.home")
        File(base, "Salt Player for Windows/workshop/data/$PLUGIN_ID").apply { mkdirs() }
    }

    private val logFile: File by lazy {
        runCatching {
            logDir().apply { mkdirs() }
            File(logDir(), "kugou-lite.log")
        }.getOrElse { File("kugou-lite.log") }
    }

    /**
     * 日志目录：生产环境是插件数据目录下的 `logs`，**测试进程里不是**。
     *
     * ## 为什么测试要另找地方（2026-12-12，交接文档遗留缺陷）
     *
     * 早期这里只认 [dataDir]。单元测试每跑一次，就往**真机日志**里追加几十行
     * 「迁移失败」「读队列状态失败」之类的测试输出 —— 排查用户反馈时，这些假告警
     * 与真实记录混在一起，还得先分清哪些是测试写的。
     *
     * 判定见 [resolveLogDir]。
     */
    private fun logDir(): File = resolveLogDir(
        configured = System.getProperty(LOG_DIR_PROPERTY),
        // 只在第一次写日志时查一次类路径；生产进程里没有 JUnit，不会误判
        junitOnClasspath = Diag::class.java.classLoader
            ?.getResource("org/junit/platform/launcher/Launcher.class") != null,
        dataDir = dataDir,
        tmpDir = File(System.getProperty("java.io.tmpdir") ?: "."),
    )

    /**
     * 日志目录的选择规则（纯函数，供单测锁定）：
     *
     * 1. 构建脚本显式指定了目录（Gradle `test` 任务设的系统属性）→ 用它，
     *    日志落在 build 目录下，可查、clean 即清；
     * 2. 没指定、但类路径上有 JUnit（从 IDE 直接跑测试，没经过 Gradle）→
     *    临时目录下的 `kugou-lite-test-logs`；
     * 3. 都不是（生产）→ 插件数据目录下的 `logs`。
     */
    internal fun resolveLogDir(configured: String?, junitOnClasspath: Boolean, dataDir: File, tmpDir: File): File =
        when {
            !configured.isNullOrBlank() -> File(configured.trim())
            junitOnClasspath -> File(tmpDir, "kugou-lite-test-logs")
            else -> File(dataDir, "logs")
        }

    /** 仅供测试核对「日志到底写到了哪」。 */
    internal val logFileForTest: File
        get() {
            info("diag", "核对日志文件位置")
            return logFile
        }

    fun info(msg: String) = write("INFO", msg)
    fun warn(msg: String) = write("WARN", msg)

    /**
     * 调试日志开关。由 Settings（logDebug 键）在载入与变更时推送进来 ——
     * 依赖方向必须保持 sidecar → diag，Diag 不反向读 Settings（避免包循环）。
     * 默认关闭：debug 日志面向排障（如签名/协议细节），常规使用不落盘。
     */
    @Volatile
    var debugEnabled: Boolean = false

    /** 调试级日志：仅 debugEnabled 开启时落盘，其余行为与 info 一致。 */
    fun debug(msg: String) { if (debugEnabled) write("DEBUG", msg) }

    fun error(msg: String, t: Throwable? = null) {
        write("ERROR", msg)
        if (t != null) write("ERROR", t.stackTraceToString())
    }

    /**
     * 带模块标签的日志重载。
     *
     * 插件进入 P3 后模块变多（sidecar / api / auth / exec / page），
     * 单看消息分不清来源，所以加了 tag 版本。tag 会渲染成 `[sidecar]` 前缀，
     * 便于在日志里按模块 grep。
     */
    fun info(tag: String, msg: String) = write("INFO", "[$tag] $msg")
    fun warn(tag: String, msg: String) = write("WARN", "[$tag] $msg")

    /** 带模块标签的调试日志（同 [debug]，tag 渲染成 `[tag]` 前缀便于 grep）。 */
    fun debug(tag: String, msg: String) { if (debugEnabled) write("DEBUG", "[$tag] $msg") }
    fun error(tag: String, msg: String, t: Throwable? = null) {
        write("ERROR", "[$tag] $msg")
        if (t != null) write("ERROR", "[$tag] ${t.stackTraceToString()}")
    }

    /** 仅测试：替换出口脱敏函数，用来验证脱敏自己抛异常时的兜底不会泄露原文。生产保持 null。 */
    @Volatile
    internal var redactForTest: ((String) -> String)? = null

    private fun write(level: String, msg: String) {
        // 出口兜底脱敏（见 redact）。脱敏自己出错时也不能把原文放出去 —— 会把脱敏搞挂的
        // 那一条，多半正是带着畸形数据的上游回复；日志出口又不能抛，所以整条换成占位。
        val safe = runCatching { redactForTest?.invoke(msg) ?: redact(msg) }
            .getOrElse { "<这条日志脱敏失败，整条不落盘：${it.javaClass.simpleName}>" }

        val line = "${LocalDateTime.now().format(FMT)} [$level] $safe"
        runCatching { println("[KUGOU-LITE] $safe") }
        runCatching { logFile.appendText(line + "\n") }
    }

    /**
     * 凭证类键名（不区分大小写，子串匹配）。与 `KugouApi.redactForLog` 同一口径：
     * 宁可多抹，不可漏一个 —— `signature`、`access_token` 这类带前后缀的键也一并命中。
     *
     * 2026-12-13 合并时补齐：网络域那一批给调用点那份加了 `passw` / `pwd` / `access_?key`（歌词的
     * accesskey）、`verify_?code`（二次验证的验证码）、`qrcode`（扫码登录的轮询 key）。出口是最后一道网，
     * 键名不能比调用点少，否则「调用点没过一遍」的日志照样把这几样落盘。
     */
    private val SENSITIVE_KEY =
        patternOrNull("(?i)token|cookie|secret|userid|user_id|session|sign|dfid|sigkey|passw|pwd|access_?key|verify_?code|qrcode")

    /** JSON 字段：捕获「键与冒号」，值留在后面，由调用方决定抹不抹（展开循环写法防 Java 正则栈溢出）。 */
    private val JSON_FIELD =
        patternOrNull("""("[^"]*"\s*:\s*)("[^"\\]*+(?:\\.[^"\\]*+)*+"|-?[0-9][0-9.eE+-]*|[^,}\]\s"{\[]+)""")

    /**
     * `键=值`：地址查询串、Kotlin 的 `{a=1, b=2}`、异常信息里的地址。值到分隔符为止。
     * 键的开头有锚（前面不能还是键字符）：没有它，`[a-z0-9_]*` 会在一长串没有 `=`
     * 的字符上逐位起匹配、逐位回溯。
     */
    private val KV_VALUE = patternOrNull("""(?i)(?<![a-z0-9_])([a-z0-9_]+=)([^&\s"'`,;)\]}]+)""")

    /** `Authorization: Bearer xxx` / `Authorization=Basic xxx`。 */
    private val AUTH_HEADER =
        patternOrNull("""(?i)(authorization["']?\s*[:=]\s*["']?(?:bearer|basic)\s+)[A-Za-z0-9\-._~+/=]+""")

    /**
     * 编译一条脱敏规则；编译不了就当没有这一条（[redact] 会跳过）。
     *
     * 不能让编译失败抛出去：这些规则住在 [Diag] 的类初始化里，一抛就是
     * `ExceptionInInitializerError`，之后**每一次** `Diag` 调用都变成 `NoClassDefFoundError`，
     * 而全仓的日志调用大多没有包 runCatching —— 一条规则写错，整个插件跟着出事。
     * 规则写错本身由 DiagRedactTest 拦在构建期，不靠这里静默兜底。
     * （2026-12-13 写 JSON 那条时就真错过一次：Java 的字符类里 `[` 必须转义。）
     */
    internal fun patternOrNull(source: String): Regex? = runCatching { Regex(source) }.getOrNull()

    /**
     * 日志出口的兜底脱敏：认得出的凭证一律抹成 `***`，其余一字不动。
     *
     * ## 为什么做在出口（2026-12-13）
     *
     * 「日志里不能出现 token」是红线，但此前只靠各调用点自觉调 `KugouApi.redactForLog`
     * （全仓 3 处）。这个文件正是用户反馈问题时会附上的；任何一条新加的日志把上游回复、
     * 请求地址或异常信息原样拼进去，凭证就落盘了。所以 [write] 统一过一遍。
     *
     * ## 认哪几种形态
     *
     * - JSON 字段：`"token":"x"`、`"userid":123`（上游回复、请求体）；
     * - 键值对：`token=x`、`dfid=x`（地址查询串、Kotlin 的 `{a=1, b=2}`、异常信息）；
     * - 请求头：`Authorization: Bearer x`。
     *
     * 认不出的不碰：宁可漏一个形态，也不能把普通日志改得没法排查
     * （DiagRedactTest「普通日志一字不改」）。空值（`token=`）也留着，便于看出是没登录。
     */
    internal fun redact(msg: String): String {
        var out = msg
        // 先做便宜的字面量预检：绝大多数日志一行都过不了三个正则
        val json = JSON_FIELD
        if (json != null && out.indexOf('"') >= 0) {
            out = json.replace(out) { m ->
                if (isSensitive(m.groupValues[1])) m.groupValues[1] + "\"***\"" else m.value
            }
        }
        val kv = KV_VALUE
        if (kv != null && out.indexOf('=') >= 0) {
            out = kv.replace(out) { m ->
                if (isSensitive(m.groupValues[1])) m.groupValues[1] + "***" else m.value
            }
        }
        val auth = AUTH_HEADER
        if (auth != null && out.indexOf(':') >= 0) {
            out = auth.replace(out) { it.groupValues[1] + "***" }
        }
        return out
    }

    /** 键名是否凭证类。[SENSITIVE_KEY] 没编译出来时一律按「是」处理：宁可多抹。 */
    private fun isSensitive(key: String): Boolean = SENSITIVE_KEY?.containsMatchIn(key) ?: true
}
