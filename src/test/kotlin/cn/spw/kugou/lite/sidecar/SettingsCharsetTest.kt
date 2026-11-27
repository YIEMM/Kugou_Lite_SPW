package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import java.io.File
import java.nio.file.Files

/**
 * F36 审计 R2 回归测试：settings.properties 必须按 UTF-8 读取。
 *
 * 背景：`Properties.load(InputStream)` 规范固定 ISO-8859-1 解码，用户按现代编辑器
 * 默认 UTF-8 手填中文缓存路径（cacheDirOverride）会变 mojibake，缓存静默写到
 * 错误位置且日志无痕。修复方向：load 改用 `InputStreamReader(UTF-8)`；
 * 插件自写的 Properties.store Unicode 转义（反斜杠 u 前缀形式）由 `load(Reader)`
 * 原生解析，往返不受影响。（注意：注释里不能写字面「反斜杠+u+XXXX」，kapt
 * 生成 Java stub 时注释也会经过 Java 的 unicode-escape 预处理而报非法转义。）
 */
class SettingsCharsetTest {

    /** 手写 UTF-8 配置文件里的中文 cacheDirOverride 必须原样读回。 */
    @Test
    fun utf8手填中文路径原样读回() {
        val dir = Files.createTempDirectory("spw-settings-charset").toFile()
        try {
            File(dir, "settings.properties").writeText(
                "cacheDirOverride=D:/音乐缓存/封面\n",
                Charsets.UTF_8,
            )
            Settings.configure(dir)
            assertEquals("D:/音乐缓存/封面", Settings.cacheDirOverride)
        } finally {
            Settings.setCacheDirOverride("") // 恢复全局态，避免污染其他测试
            dir.deleteRecursively()
        }
    }

    /** 插件自写的 Unicode 转义键与手写 UTF-8 中文键共存时两者都正确。 */
    @Test
    fun 转义与手写utf8共存读回() {
        val dir = Files.createTempDirectory("spw-settings-charset2").toFile()
        try {
            // startupTab 用 Properties.store 的转义形式（反斜杠 u0073 = 字母 s）
            File(dir, "settings.properties").writeText(
                "cacheDirOverride=D:/中文目录\nstartupTab=\\u0073earch\n",
                Charsets.UTF_8,
            )
            Settings.configure(dir)
            assertEquals("D:/中文目录", Settings.cacheDirOverride)
            assertEquals("search", Settings.startupTab)
        } finally {
            Settings.setCacheDirOverride("") // 恢复全局态
            Settings.setStartupTab("home")
            dir.deleteRecursively()
        }
    }
}
