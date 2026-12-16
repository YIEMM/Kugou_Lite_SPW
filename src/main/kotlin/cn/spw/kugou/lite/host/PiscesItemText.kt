package cn.spw.kugou.lite.host

/**
 * 宿主队列项 `PiscesMediaItem` 的文本模板解析。
 *
 * 宿主 1.20.0 的队列条目是 `PiscesMediaItem`，getter 名字被混淆，但它的 `toString`
 * 模板是固定的（从常量池确认，六个字段固定顺序）：
 *
 * ```text
 * PiscesMediaItem(id='…', title='…', artist='…', album='…', albumArtist='…', path='…')
 * ```
 *
 * 这是最稳的取值方式（R18–R20：只认编译后不变的特征）。
 *
 * ## 为什么不能「取到下一个单引号」
 *
 * 旧做法是找到 `名字='` 之后取到下一个 `'`。值里只要有一个单引号就被截断：
 * 歌名 `Don't Stop` 变成 `Don`，路径 `D:\Music\Don't Stop.mp3` 变成 `D:\Music\Don`。
 * 以前只在切歌后读一次当前曲目的 id 与 path，偶尔接不住只影响一首；接管宿主
 * 重启后恢复的整条队列时，每一项的每个字段都要取全，所以改成按模板顺序解析：
 *
 * - 中间的字段以「下一个字段的分隔符」`', 下一字段名=` 为结尾 —— 值里有单引号也不受影响；
 * - 最后一个字段（path）以模板的收尾 `')` 为结尾；
 * - 数据类风格的 `null` 不带引号，按空串处理。
 *
 * 模板对不上（缺字段、顺序不对）一律返回 null，不猜（R5：宁可不对也不错）。
 */
internal object PiscesItemText {

    class Fields(
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val albumArtist: String,
        val path: String,
    )

    private const val HEAD = "PiscesMediaItem("

    private val NAMES = listOf("id", "title", "artist", "album", "albumArtist", "path")

    /**
     * 从一段文本里找出队列项并取出六个字段。
     *
     * 文本可以是队列项自己的 `toString`，也可以是外层条目的（如
     * `QueueEntry(index=3, item=PiscesMediaItem(...))`）：只从模板头开始解析。
     */
    fun find(text: String): Fields? {
        val start = text.indexOf(HEAD)
        if (start < 0) return null
        return parse(text, start + HEAD.length)
    }

    private fun parse(text: String, from: Int): Fields? {
        var pos = from
        val values = arrayOfNulls<String>(NAMES.size)
        for (i in NAMES.indices) {
            val name = NAMES[i]
            if (!text.startsWith(name, pos) || !text.startsWith("=", pos + name.length)) return null
            pos += name.length + 1

            if (text.startsWith("null", pos)) {
                values[i] = ""
                pos += "null".length
            } else {
                if (pos >= text.length || text[pos] != '\'') return null
                val valueStart = pos + 1
                var end = -1
                if (i + 1 < NAMES.size) end = text.indexOf("', ${NAMES[i + 1]}=", valueStart)
                if (end < 0) {
                    // 最后一个字段取到模板收尾（收尾的括号缺失时退回「下一个单引号」）；
                    // 中间字段走到这里，只可能是值里本来就含有「下一个字段的分隔符」
                    // 而后面再也找不到第二个 —— 同样退回「下一个单引号」。
                    end = if (i + 1 == NAMES.size) {
                        val closing = text.indexOf("')", valueStart)
                        if (closing >= 0) closing else text.indexOf('\'', valueStart)
                    } else {
                        text.indexOf('\'', valueStart)
                    }
                    if (end < 0) return null
                }
                values[i] = text.substring(valueStart, end)
                pos = end + 1
            }

            if (i + 1 < NAMES.size) {
                if (!text.startsWith(", ", pos)) return null
                pos += 2
            }
        }
        return Fields(values[0].orEmpty(), values[1].orEmpty(), values[2].orEmpty(), values[3].orEmpty(), values[4].orEmpty(), values[5].orEmpty())
    }
}
