package cn.spw.kugou.lite.sidecar

/**
 * 极简 JSON 解析器。
 *
 * ## 为什么不用 kotlinx-serialization / Gson
 *
 * 插件产物是打进宿主进程的 shadow jar，里面每多一个第三方库就多一份
 * **与宿主类路径冲突**的风险（宿主自带 Kotlin、Compose、Okio 等）。
 * 而这里只需要读几个固定结构的 JSON，用 150 行手写解析器完全够，
 * 且零依赖、零冲突面。
 *
 * ## 只实现 JSON 的子集
 *
 * 支持：`null` / `true` / `false` / 数字 / 字符串（含 Unicode 码点转义）/
 * 数组 / 对象。不支持：注释、尾逗号（标准 JSON 也不支持）。
 *
 * > **写这份文件时的坑**：kapt 在**词法阶段**处理 Unicode 转义，源码里任何位置
 * > 出现「反斜杠 + u + 4 位十六进制」（**包括注释和 KDoc**）都会让
 * > `kaptKotlin` 报「非法的 Unicode 逃逸」。所以本文档不能直接写出转义示例，
 * > 代码里也统一用 `Char(0x0C)` 这种构造形式。
 *
 * ## 解析结果是 `Any?`
 *
 * - 对象 → `Map<String, Any?>`
 * - 数组 → `List<Any?>`
 * - 字符串 → `String`
 * - 数字 → 不带小数点与指数、且放得进 `Long` 的是 `Long`，其余是 `Double`
 *   （取值时用 [asInt] / [asLong] / [asString] 转换，调用方不要自己强转具体类型）
 * - 布尔 → `Boolean`
 * - null → `null`
 *
 * 取值辅助函数都做好容错：类型不符或缺失时返回默认值，**绝不抛异常**。
 *
 * ## 两条解析纪律（2026-12-12，交接文档遗留缺陷）
 *
 * 1. **顶层值之后不许再有内容**（空白除外）。早期实现读完第一个值就返回，
 *    `{"status":1} this-is-not-json` 被当成合法响应 —— 截断后拼接、网关夹带
 *    的错误页都混得过去，坏数据一路流到解析层才以「字段取不到」的面目出现。
 * 2. **整数不丢精度**。早期数字一律存 `Double`：超过 2^53 的整数末位被舍掉，
 *    `9007199254740993` 读出来成了 `…992`；`asString` 对 1e15 以上的整数又吐
 *    科学计数法（`1.234567890123456E15`），拼进 URL 就是废请求。酷狗的 id
 *    目前十位上下，但 fileid / 歌单 id 这类长整型字段不该赌它不涨。
 */
object JsonLite {

    fun parse(text: String): Any? = Parser(text).parseDocument()

    // ------------------------------------------------------------ 取值辅助

    @Suppress("UNCHECKED_CAST")
    fun asObject(value: Any?): Map<String, Any?>? = value as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun asArray(value: Any?): List<Any?>? = value as? List<Any?>

    fun asString(value: Any?): String? = when (value) {
        is String -> value
        is Number -> numberToPlainString(value)
        is Boolean -> value.toString()
        else -> null
    }

    /**
     * 字符串形态的整数先按整数读，读不了才退回 Double（2026-12-13）。
     *
     * 早期对字符串一律 `toDouble` 再取整：2^53 以上的整数末位被舍掉
     * （`"9007199254740993"` 读成 `…992`）。文件头「整数不丢精度」那条纪律
     * 只在 JSON **数字**上兑现了，而酷狗大量 id 是以字符串给的（`"fileid":"…"`），
     * 上游把字段在数字与字符串之间切换也是常态。放不进整型的（小数、指数、溢出）
     * 仍走原来的 Double 路径，取整与饱和语义不变。
     */
    private fun String.toIntOrDouble(default: Int): Int =
        trim().toIntOrNull() ?: trim().toDoubleOrNull()?.toInt() ?: default

    /** 见 [toIntOrDouble]：Long 版，溢出时仍由 Double.toLong() 饱和，不抛异常。 */
    private fun String.toLongOrDouble(default: Long): Long =
        trim().toLongOrNull() ?: trim().toDoubleOrNull()?.toLong() ?: default

    fun asInt(value: Any?, default: Int = 0): Int = when (value) {
        is Number -> value.toInt()
        is String -> value.toIntOrDouble(default)
        else -> default
    }

    fun asLong(value: Any?, default: Long = 0L): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLongOrDouble(default)
        else -> default
    }

    fun asBoolean(value: Any?, default: Boolean = false): Boolean = when (value) {
        is Boolean -> value
        is String -> value.equals("true", true) || value == "1"
        is Number -> value.toInt() != 0
        else -> default
    }

    /** 按路径逐层取子对象；任一层缺失返回 null。 */
    fun dig(root: Any?, vararg path: String): Any? {
        var cur: Any? = root
        for (key in path) {
            cur = asObject(cur)?.get(key) ?: return null
        }
        return cur
    }

    /** 取数组里每个元素的某个字符串字段，过滤掉空值。 */
    fun stringList(value: Any?, field: String): List<String> =
        asArray(value).orEmpty().mapNotNull { asString(asObject(it)?.get(field)) }

    /**
     * 数字转回不带 `.0` 的字符串。
     *
     * JSON 解析若把整数存成 Double，直接 `toString()` 会把 id `211417224`
     * 变成 `2.11417224E8`，拼进 URL 就废了。
     *
     * - `Long`：本来就是精确整数，原样输出；
     * - `Double`：整数值一律吐**纯数字**（不带指数）—— 2026-12-12 之前这里用
     *   `abs < 1e15` 卡阈值，15 位以上的 id 出来就是 `1.234567890123456E15`。
     *   `%.0f` 对任意大小的有限整数都给纯数字；非整数值保持 `toString()`。
     */
    private fun numberToPlainString(value: Number): String {
        if (value is Long) return value.toString()
        val raw = value.toDouble()
        // -0.0 的 toString() 是 "-0.0"，整数化之后不该带出负号
        val d = if (raw == 0.0) 0.0 else raw
        return if (d == Math.floor(d) && !d.isInfinite()) {
            String.format(java.util.Locale.ROOT, "%.0f", d)
        } else {
            d.toString()
        }
    }

    // ------------------------------------------------------------ 解析器

    private class Parser(private val src: String) {
        private var pos = 0

        /**
         * 当前递归深度（N03）。
         *
         * 解析是 `parseValue → parseObject/parseArray → parseValue` 的递归，
         * 上游返回畸形（超深嵌套）JSON 时会抛 `StackOverflowError`。
         * 那是 Error 不是 Exception，`ApiExec` 的 catch 拦不住，
         * 工作线程会静默死亡、页面永久「加载中」。
         *
         * 这里限制最大深度，超限抛 [Malformed]（可被正常捕获）。
         */
        private var depth = 0

        private companion object {
            /** 最大嵌套深度。真实接口最多 10 层左右，256 足够宽松。 */
            const val MAX_DEPTH = 256

            /** UTF-8 字节序标记（U+FEFF）。用码点构造，不写字面量与转义（见文件头的 kapt 坑）。 */
            const val BOM = 0xFEFF
        }

        /**
         * 解析一份完整文档：可选的 BOM + 一个顶层值 + 可选的尾随空白，然后必须到结尾。
         * 顶层值之后还有别的字符一律报 [Malformed]（见文件头「两条解析纪律」第 1 条）。
         */
        fun parseDocument(): Any? {
            // BOM 只可能出现在第 0 个字符：trim 之后才判断会把「空白 + BOM」放过，
            // 那种畸形输入本来就该报错
            if (pos < src.length && src[pos].code == BOM) pos++
            val value = parseValue()
            skipWhitespace()
            if (pos < src.length) {
                throw Malformed("顶层值之后还有多余内容 @$pos")
            }
            return value
        }

        fun parseValue(): Any? {
            if (++depth > MAX_DEPTH) {
                throw Malformed("JSON 嵌套超过 $MAX_DEPTH 层 @$pos")
            }
            try {
                skipWhitespace()
                if (pos >= src.length) throw Malformed("意外结束")
                return when (val c = src[pos]) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> parseLiteral("true", true)
                    'f' -> parseLiteral("false", false)
                    'n' -> parseLiteral("null", null)
                    else -> {
                        if (c == '-' || c.isDigit()) parseNumber()
                        else throw Malformed("非法字符 '$c' @$pos")
                    }
                }
            } finally {
                depth--
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') { pos++; return out }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                out[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> { pos++ }
                    '}' -> { pos++; return out }
                    else -> throw Malformed("对象内期望 , 或 } @$pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') { pos++; return out }
            while (true) {
                skipWhitespace()
                out.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> { pos++ }
                    ']' -> { pos++; return out }
                    else -> throw Malformed("数组内期望 , 或 ] @$pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (pos >= src.length) throw Malformed("字符串未闭合")
                when (val c = src[pos++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw Malformed("转义未闭合")
                        when (val e = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append(Char(0x0C))
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw Malformed("\\u 不完整")
                                val hex = src.substring(pos, pos + 4)
                                // 先逐位验 ASCII 十六进制再转（2026-12-13）：`toIntOrNull(16)` 自己
                                // 会接受正负号与全角数字，把「反斜杠 u 加号 041」静默读成 U+001F。
                                // JSON 规定转义后面恰好是 4 个 HEXDIG，别的都要报错。
                                if (hex.any { !it.isAsciiHexDigit() }) throw Malformed("非法 \\u 转义 $hex")
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw Malformed("未知转义 \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        /**
         * 数字：不带 `.` / `e` / `E` 且放得进 `Long` 的按整数返回，其余按 `Double`
         * （见文件头「两条解析纪律」第 2 条）。
         *
         * `Long` 放不下（超过 19 位）时退回 `Double` 而不是报错：数值本身仍然
         * 「是个很大的数」，取值层能继续工作；报错会让整份响应解析失败。
         */
        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < src.length && (src[pos].isDigit() || src[pos] in ".eE+-")) pos++
            val raw = src.substring(start, pos)
            val integral = raw.none { it == '.' || it == 'e' || it == 'E' }
            if (integral) {
                raw.toLongOrNull()?.let { return it }
            }
            return raw.toDoubleOrNull() ?: throw Malformed("非法数字 $raw")
        }

        private fun Char.isAsciiHexDigit(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

        private fun parseLiteral(word: String, result: Any?): Any? {
            if (!src.startsWith(word, pos)) throw Malformed("期望 $word @$pos")
            pos += word.length
            return result
        }

        private fun expect(c: Char) {
            if (pos >= src.length || src[pos] != c) throw Malformed("期望 '$c' @$pos")
            pos++
        }

        // 用 Char(0) 而不是 Unicode 转义字面量：kapt 在**词法阶段**就处理
        // Unicode 转义，源码任何位置（含注释）出现「反斜杠 + u + 4 位十六进制」
        // 都会让 kaptKotlin 报「非法的 Unicode 逃逸」，构建直接失败。
        private fun peek(): Char = if (pos < src.length) src[pos] else Char(0)

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) pos++
        }
    }

    class Malformed(message: String) : RuntimeException(message)
}
