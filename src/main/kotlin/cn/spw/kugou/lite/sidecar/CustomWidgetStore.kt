package cn.spw.kugou.lite.sidecar

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.widget.KugouCustomWidget
import cn.spw.kugou.lite.widget.KugouDataWidget
import java.awt.Desktop
import java.io.File
import java.net.URLClassLoader
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 用户自定义发现页小组件热插拔引擎。
 *
 * ## 支持两种分发形态
 * 1. **纯声明式 `.json` / `.jsonc`**：直接放入 `widgets/` 目录（零代码、零编译；`.jsonc` 支持单行/多行注释与尾随逗号）。
 * 2. **小组件压缩包 `.zip`**：放入 `widgets/` 目录，包内包含：
 *    - `widget.json` 或 `widget.jsonc`（清单：支持全部声明式 `type`，或 `type = "kotlin"` 指定自定义代码入口）
 *    - `widget.jar`（或任意 `.jar`：编译后的 Kotlin/JVM 字节码，实现 `KugouCustomWidget` 或 `KugouDataWidget`）
 *    - `src/`（可选：Kotlin 源码，方便分享与 AI 二次修改）
 *
 * ## 热重载与 Windows 文件锁规避
 * 每次 [reload] 时会先关闭旧的 [URLClassLoader]，并把 `.zip` 中的 `.jar` 解压到
 * `widgets/.runtime/` 下，避免 Windows 锁住用户原始 `.zip` 文件导致无法覆盖更新。
 */
object CustomWidgetStore {

    private const val TAG = "custom-widgets"
    const val ID_PREFIX = "custom:"
    private const val DIR_NAME = "widgets"
    private const val RUNTIME_DIR_NAME = ".runtime"
    private const val TRUST_FILE_NAME = ".trusted_code_widgets.txt"

    data class ShortcutItem(
        val title: String,
        val subtitle: String = "",
        val action: String,
        val accent: Boolean = false,
    )

    data class WidgetSpec(
        val id: String,
        val fileName: String,
        val type: String,
        val title: String,
        val description: String = "",
        val version: String = "",
        val author: String = "",
        val packageFormat: String = "json",
        val entryClass: String = "",
        val config: Map<String, Any?> = emptyMap(),
        val playlistId: String = "",
        val listId: String = "",
        val rankId: String = "",
        val keyword: String = "",
        val action: String = "",
        val lines: List<String> = emptyList(),
        val items: List<ShortcutItem> = emptyList(),
        val kotlinWidget: KugouCustomWidget? = null,
        val dataWidget: KugouDataWidget? = null,
        val loadError: String? = null,
        val requiresTrust: Boolean = false,
        val codeSha256: String = "",
    )

    private val lock = Any()
    private var dir: File? = null
    private val activeLoaders = ArrayList<URLClassLoader>()

    /** 当前已加载的全部自定义小组件（Compose 可观察，热重载立即刷新 UI）。 */
    var widgets: List<WidgetSpec> by mutableStateOf(emptyList())
        private set

    /** 热重载版本号（用于触发 DiscoverPage / Kotlin 小组件刷新数据）。 */
    var reloadVersion: Int by mutableStateOf(0)
        private set

    fun isCustomId(id: String): Boolean = id.startsWith(ID_PREFIX) && id.length > ID_PREFIX.length

    fun allIds(): List<String> = widgets.map { it.id }

    fun find(id: String): WidgetSpec? = widgets.firstOrNull { it.id == id }

    fun widgetsDir(): File? = dir

    /** 绑定插件数据目录、创建 `widgets/` 与示例模板，并首次加载。 */
    fun configure(dataDir: File) {
        synchronized(lock) {
            val target = File(dataDir, DIR_NAME)
            dir = target
            runCatching {
                if (!target.exists()) target.mkdirs()
                val sample = File(target, "_example.json.disabled")
                if (!sample.exists()) {
                    sample.writeText(SAMPLE_WIDGET_JSON, Charsets.UTF_8)
                }
            }
        }
        reload()
    }

    /** 仅测试用：释放已加载的类加载器并清空单例状态，避免污染同进程后续测试。 */
    internal fun resetForTest() {
        synchronized(lock) {
            activeLoaders.forEach { runCatching { it.close() } }
            activeLoaders.clear()
            dir = null
            widgets = emptyList()
        }
    }

    /** 热重载 `widgets/` 目录下的 `.json` 与 `.zip` 小组件，释放旧 ClassLoader 并同步刷新。 */
    fun reload(): Int {
        val target = dir ?: return 0
        val nextVer = synchronized(lock) { reloadVersion + 1 }
        val runtimeDir = File(target, RUNTIME_DIR_NAME)

        // 先释放上一轮 Kotlin 小组件的 ClassLoader，避免 Windows 锁住旧 jar
        synchronized(lock) {
            activeLoaders.forEach { runCatching { it.close() } }
            activeLoaders.clear()
        }
        // 清理已无人占用的旧版临时 jar
        runCatching {
            if (runtimeDir.exists()) {
                runtimeDir.listFiles()?.forEach { old -> runCatching { old.delete() } }
            }
        }

        val loaded = ArrayList<WidgetSpec>()
        val newLoaders = ArrayList<URLClassLoader>()
        val seenIds = HashSet<String>()

        val files = target.listFiles { f ->
            f.isFile &&
                !f.name.startsWith("_") &&
                (
                    f.name.endsWith(".json", ignoreCase = true) ||
                        f.name.endsWith(".jsonc", ignoreCase = true) ||
                        f.name.endsWith(".zip", ignoreCase = true)
                    )
        }?.sortedBy { it.name.lowercase() }.orEmpty()

        for (f in files) {
            val spec = if (f.name.endsWith(".zip", ignoreCase = true)) {
                parseZipWidgetPackage(f, runtimeDir, nextVer, newLoaders)
            } else {
                parseJsonWidgetFile(f)
            }
            if (spec != null && seenIds.add(spec.id)) {
                loaded.add(spec)
            }
        }
        synchronized(lock) {
            activeLoaders.addAll(newLoaders)
            widgets = loaded
            reloadVersion = nextVer
        }
        Diag.info(TAG, "已加载自定义小组件 ${loaded.size} 个（目录：${target.absolutePath}）")
        return loaded.size
    }

    /** 信任指定代码小组件（按 jar 的 SHA-256 指纹绑定；jar 变更后需重新确认）并立即重载。 */
    fun trustCodeWidget(id: String, sha256: String): Boolean {
        val target = dir ?: return false
        val cleanId = id.trim()
        val cleanHash = sha256.trim().lowercase()
        if (cleanId.isEmpty() || cleanHash.isEmpty()) return false
        synchronized(lock) {
            val trusted = readTrustedCodeWidgets(target).toMutableMap()
            trusted[cleanId] = cleanHash
            writeTrustedCodeWidgets(target, trusted)
        }
        Diag.info(TAG, "已信任代码小组件：$cleanId (${cleanHash.take(12)})")
        reload()
        return true
    }

    /** 判断指定代码小组件及其 jar SHA-256 是否已获用户明确信任。 */
    internal fun isCodeWidgetTrusted(id: String, sha256: String): Boolean {
        val target = dir ?: return false
        val cleanHash = sha256.trim().lowercase()
        if (cleanHash.isEmpty()) return false
        return synchronized(lock) {
            readTrustedCodeWidgets(target)[id.trim()] == cleanHash
        }
    }

    private fun readTrustedCodeWidgets(widgetsDir: File): Map<String, String> {
        val f = File(widgetsDir, TRUST_FILE_NAME)
        if (!f.isFile) return emptyMap()
        return runCatching {
            val map = LinkedHashMap<String, String>()
            f.readLines(Charsets.UTF_8).forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEach
                val eq = line.indexOf('=')
                if (eq > 0 && eq < line.lastIndex) {
                    val k = line.substring(0, eq).trim()
                    val v = line.substring(eq + 1).trim().lowercase()
                    if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun writeTrustedCodeWidgets(widgetsDir: File, trusted: Map<String, String>) {
        runCatching {
            if (!widgetsDir.exists()) widgetsDir.mkdirs()
            val f = File(widgetsDir, TRUST_FILE_NAME)
            val content = buildString {
                appendLine("# Trusted Kotlin/Compose custom widget JAR SHA-256 fingerprints")
                trusted.forEach { (k, v) -> append(k).append('=').appendLine(v) }
            }
            f.writeText(content, Charsets.UTF_8)
        }.onFailure {
            Diag.warn(TAG, "写入小组件信任列表失败：${it.message}")
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /** 用系统资源管理器打开 `widgets/` 目录，方便用户直接放入 `.json` 或 `.zip` 小组件包。 */
    fun openWidgetsDir(): Boolean {
        val target = dir ?: return false
        return runCatching {
            if (!target.exists()) target.mkdirs()
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(target)
                true
            } else {
                false
            }
        }.onFailure {
            Diag.warn(TAG, "打开自定义小组件目录失败：${it.message}")
        }.getOrDefault(false)
    }

    private fun parseJsonWidgetFile(file: File): WidgetSpec? {
        return try {
            val raw = file.readText(Charsets.UTF_8)
            val cleaned = stripJsonc(raw)
            val root = JsonLite.asObject(JsonLite.parse(cleaned)) ?: run {
                Diag.warn(TAG, "跳过非 JSON 对象文件：${file.name}")
                return null
            }
            val fmt = if (file.name.endsWith(".jsonc", ignoreCase = true)) "jsonc" else "json"
            buildSpecFromManifest(root, fileName = file.name, fallbackSlug = file.nameWithoutExtension, packageFormat = fmt)
        } catch (e: Exception) {
            Diag.warn(TAG, "解析自定义小组件 ${file.name} 失败：${e.message}")
            null
        }
    }

    private fun parseZipWidgetPackage(
        zipFile: File,
        runtimeDir: File,
        versionSeq: Int,
        outLoaders: MutableList<URLClassLoader>,
    ): WidgetSpec? {
        return try {
            ZipFile(zipFile, Charsets.UTF_8).use { zf ->
                val manifestEntry = findZipEntry(zf, "widget.json")
                    ?: findZipEntry(zf, "widget.jsonc")
                    ?: run {
                        Diag.warn(TAG, "跳过缺少 widget.json/widget.jsonc 的小组件包：${zipFile.name}")
                        return null
                    }
                val manifestRaw = zf.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JsonLite.asObject(JsonLite.parse(stripJsonc(manifestRaw))) ?: run {
                    Diag.warn(TAG, "跳过清单格式错误的小组件包：${zipFile.name}")
                    return null
                }
                val baseSpec = buildSpecFromManifest(
                    root = root,
                    fileName = zipFile.name,
                    fallbackSlug = zipFile.nameWithoutExtension,
                    packageFormat = "zip",
                ) ?: return null

                if (baseSpec.type != "kotlin" && baseSpec.type != "code") {
                    return baseSpec
                }

                // Kotlin 自定义代码模式：解压 jar 到 .runtime 并通过子 ClassLoader 加载
                val entryClass = baseSpec.entryClass
                if (entryClass.isBlank()) {
                    return baseSpec.copy(loadError = "widget.json 缺少 entry 入口类名")
                }
                val jarHint = JsonLite.asString(root["jar"])?.trim().orEmpty().ifEmpty { "widget.jar" }
                val jarEntry = findZipEntry(zf, jarHint)
                    ?: zf.entries().asSequence().firstOrNull { !it.isDirectory && it.name.endsWith(".jar", ignoreCase = true) }
                    ?: return baseSpec.copy(loadError = "zip 包中未找到 $jarHint（请将编译后的 Kotlin 字节码打包为 .jar）")

                val jarBytes = zf.getInputStream(jarEntry).use { it.readBytes() }
                val jarSha256 = sha256Hex(jarBytes)
                if (!isCodeWidgetTrusted(baseSpec.id, jarSha256)) {
                    Diag.info(TAG, "代码小组件尚未获得信任，已拦截自动执行：${zipFile.name} (${jarSha256.take(12)})")
                    return baseSpec.copy(requiresTrust = true, codeSha256 = jarSha256)
                }

                if (!runtimeDir.exists()) runtimeDir.mkdirs()
                val safeSlug = baseSpec.id.removePrefix(ID_PREFIX).replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
                val extractedJar = File(runtimeDir, "${safeSlug}_v${versionSeq}.jar")
                extractedJar.writeBytes(jarBytes)

                val loader = URLClassLoader(
                    arrayOf(extractedJar.toURI().toURL()),
                    CustomWidgetStore::class.java.classLoader,
                )
                try {
                    val clazz = Class.forName(entryClass, true, loader)
                    val instance = instantiateWidgetClass(clazz)
                    when (instance) {
                        is KugouCustomWidget -> {
                            outLoaders.add(loader)
                            baseSpec.copy(kotlinWidget = instance)
                        }
                        is KugouDataWidget -> {
                            outLoaders.add(loader)
                            baseSpec.copy(dataWidget = instance)
                        }
                        else -> {
                            runCatching { loader.close() }
                            baseSpec.copy(
                                loadError = "入口类 $entryClass 未实现 KugouCustomWidget 或 KugouDataWidget",
                            )
                        }
                    }
                } catch (t: Throwable) {
                    runCatching { loader.close() }
                    val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
                    Diag.warn(TAG, "加载 Kotlin 小组件 ${zipFile.name}（$entryClass）失败：$msg")
                    baseSpec.copy(loadError = "加载失败：$msg")
                }
            }
        } catch (e: Exception) {
            Diag.warn(TAG, "解析小组件包 ${zipFile.name} 失败：${e.message}")
            null
        }
    }

    /**
     * 将 JSONC 预处理为标准 JSON：
     * - 去除 UTF-8 BOM；
     * - 跳过字符串字面量外的单行注释与多行块注释；
     * - 去除对象或数组末尾的尾随逗号。
     */
    internal fun stripJsonc(raw: String): String {
        val input = if (raw.startsWith('\uFEFF')) raw.substring(1) else raw
        val noComments = StringBuilder(input.length)
        var i = 0
        val n = input.length
        var inString = false
        var escaped = false
        while (i < n) {
            val ch = input[i]
            if (inString) {
                noComments.append(ch)
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                i++
                continue
            }
            if (ch == '"') {
                inString = true
                noComments.append(ch)
                i++
                continue
            }
            if (ch == '/' && i + 1 < n) {
                val next = input[i + 1]
                if (next == '/') {
                    i += 2
                    while (i < n && input[i] != '\n') i++
                    continue
                }
                if (next == '*') {
                    i += 2
                    while (i + 1 < n && !(input[i] == '*' && input[i + 1] == '/')) {
                        if (input[i] == '\n') noComments.append('\n')
                        i++
                    }
                    i = (i + 2).coerceAtMost(n)
                    continue
                }
            }
            noComments.append(ch)
            i++
        }

        val stripped = noComments.toString()
        val result = StringBuilder(stripped.length)
        var j = 0
        val m = stripped.length
        inString = false
        escaped = false
        while (j < m) {
            val ch = stripped[j]
            if (inString) {
                result.append(ch)
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                j++
                continue
            }
            if (ch == '"') {
                inString = true
                result.append(ch)
                j++
                continue
            }
            if (ch == ',') {
                var k = j + 1
                while (k < m && stripped[k].isWhitespace()) k++
                if (k < m && (stripped[k] == '}' || stripped[k] == ']')) {
                    j++
                    continue
                }
            }
            result.append(ch)
            j++
        }
        return result.toString()
    }

    /** 兼容根目录 `widget.json` 与套了一层子目录 `my_widget/widget.json` 的 zip 结构。 */
    private fun findZipEntry(zf: ZipFile, name: String) =
        zf.getEntry(name)
            ?: zf.entries().asSequence().firstOrNull { entry ->
                !entry.isDirectory && (
                    entry.name.equals(name, ignoreCase = true) ||
                        entry.name.endsWith("/$name", ignoreCase = true)
                    )
            }

    /** 同时支持 Kotlin `object`（读取 `INSTANCE` 字段）和普通无参构造 `class`。 */
    private fun instantiateWidgetClass(clazz: Class<*>): Any {
        val instanceField = runCatching { clazz.getDeclaredField("INSTANCE") }.getOrNull()
        if (instanceField != null && java.lang.reflect.Modifier.isStatic(instanceField.modifiers)) {
            instanceField.isAccessible = true
            instanceField.get(null)?.let { return it }
        }
        val ctor = clazz.getDeclaredConstructor()
        ctor.isAccessible = true
        return ctor.newInstance()
    }

    private fun buildSpecFromManifest(
        root: Map<String, Any?>,
        fileName: String,
        fallbackSlug: String,
        packageFormat: String,
    ): WidgetSpec? {
        val explicitId = JsonLite.asString(root["id"])?.trim().orEmpty()
        val rawSlug = (explicitId.ifEmpty { fallbackSlug })
            .trim()
            .replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
            .ifEmpty { "widget" }
        val id = "$ID_PREFIX$rawSlug"
        val type = JsonLite.asString(root["type"])?.trim()?.lowercase().orEmpty()
        val title = JsonLite.asString(root["title"])?.trim().orEmpty().ifEmpty { rawSlug }
        if (type !in SUPPORTED_TYPES) {
            Diag.warn(TAG, "跳过不支持的 type='$type'（文件 $fileName）")
            return null
        }
        val description = JsonLite.asString(root["description"])?.trim().orEmpty()
        val version = JsonLite.asString(root["version"])?.trim().orEmpty()
        val author = JsonLite.asString(root["author"])?.trim().orEmpty()
        val entryClass = JsonLite.asString(root["entry"])?.trim().orEmpty()
        val configMap = JsonLite.asObject(root["config"]).orEmpty()

        val playlistId = JsonLite.asString(root["playlistId"])?.trim().orEmpty()
        val listId = JsonLite.asString(root["listId"])?.trim().orEmpty()
        val rankId = JsonLite.asString(root["rankId"])?.trim().orEmpty()
        val keyword = JsonLite.asString(root["keyword"])?.trim().orEmpty()
        val action = JsonLite.asString(root["action"])?.trim().orEmpty()

        val lines = JsonLite.asArray(root["lines"]).orEmpty()
            .mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }

        val items = JsonLite.asArray(root["items"]).orEmpty().mapNotNull { el ->
            val obj = JsonLite.asObject(el) ?: return@mapNotNull null
            val t = JsonLite.asString(obj["title"])?.trim().orEmpty()
            val act = JsonLite.asString(obj["action"])?.trim().orEmpty()
            if (t.isEmpty() || act.isEmpty()) return@mapNotNull null
            ShortcutItem(
                title = t,
                subtitle = JsonLite.asString(obj["subtitle"])?.trim().orEmpty(),
                action = act,
                accent = JsonLite.asBoolean(obj["accent"]),
            )
        }

        val descParts = buildList {
            add(description.ifEmpty { defaultDescription(type) })
            if (version.isNotEmpty()) add("v$version")
            if (author.isNotEmpty()) add("by $author")
        }

        return WidgetSpec(
            id = id,
            fileName = fileName,
            type = type,
            title = title,
            description = descParts.joinToString(" · "),
            version = version,
            author = author,
            packageFormat = packageFormat,
            entryClass = entryClass,
            config = configMap,
            playlistId = playlistId,
            listId = listId,
            rankId = rankId,
            keyword = keyword,
            action = action,
            lines = lines,
            items = items,
        )
    }

    private fun defaultDescription(type: String): String = when (type) {
        "shortcuts" -> "自定义快捷入口小组件"
        "playlist" -> "自定义歌单曲目小组件"
        "rank" -> "自定义榜单曲目小组件"
        "search" -> "自定义关键词歌曲流小组件"
        "note" -> "自定义文字/导航小组件"
        "kotlin", "code" -> "自定义 Kotlin 代码小组件"
        else -> "用户自定义小组件"
    }

    private val SUPPORTED_TYPES = setOf("shortcuts", "playlist", "rank", "search", "note", "kotlin", "code")

    private val SAMPLE_WIDGET_JSON = """
{
  "type": "shortcuts",
  "title": "我的音乐传送门",
  "description": "将此文件改名为 my_portal.json（去掉开头的下划线和 .disabled）后在发现页编辑抽屉点「重载」即可生效；也支持放入包含 widget.json + widget.jar 的 .zip 自定义 Kotlin 代码小组件包",
  "items": [
    {
      "title": "术力口精选",
      "subtitle": "一键搜 VOCALOID",
      "action": "search:VOCALOID",
      "accent": true
    },
    {
      "title": "酷狗 TOP500",
      "subtitle": "直达热门总榜",
      "action": "rank:8888"
    },
    {
      "title": "我的歌单",
      "subtitle": "快速跳转",
      "action": "tab:playlists"
    },
    {
      "title": "缓存管理",
      "subtitle": "本地音频",
      "action": "tab:cachemanage"
    }
  ]
}
""".trimIndent()
}
