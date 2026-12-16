package cn.spw.kugou.lite.diag

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 测试不许把日志写进用户的插件数据目录（2026-12-12，交接文档遗留缺陷）。
 *
 * 修复前 `Diag` 只认 `%APPDATA%/…/workshop/data/cn.spw.kugou.lite/logs/kugou-lite.log`，
 * 单元测试每跑一次就往**真机日志**里追加几十行「迁移失败」「读队列状态失败」之类
 * 的测试输出 —— 排查真机问题时，这些假告警与用户的真实记录混在一起。
 */
class DiagLogDirTest {

    private val dataDir = File("C:/Users/someone/AppData/Roaming/Salt Player for Windows/workshop/data/cn.spw.kugou.lite")
    private val tmp = File("C:/Temp")

    @Test
    fun `构建脚本指定了日志目录就用它`() {
        val dir = Diag.resolveLogDir(
            configured = "F:/repo/build/test-logs",
            junitOnClasspath = true,
            dataDir = dataDir,
            tmpDir = tmp,
        )
        assertEquals(File("F:/repo/build/test-logs"), dir)
    }

    @Test
    fun `没有指定但类路径上有 JUnit 时退到临时目录`() {
        // 从 IDE 直接跑测试、没经过 Gradle 的情形
        val dir = Diag.resolveLogDir(configured = null, junitOnClasspath = true, dataDir = dataDir, tmpDir = tmp)
        assertEquals(File(tmp, "kugou-lite-test-logs"), dir)
        assertFalse(dir.startsWith(dataDir), "测试日志绝不能落在插件数据目录里")
    }

    @Test
    fun `空白的配置等同于没配置`() {
        val dir = Diag.resolveLogDir(configured = "   ", junitOnClasspath = true, dataDir = dataDir, tmpDir = tmp)
        assertEquals(File(tmp, "kugou-lite-test-logs"), dir)
    }

    @Test
    fun `生产环境（没指定、也没有 JUnit）仍写插件数据目录`() {
        val dir = Diag.resolveLogDir(configured = null, junitOnClasspath = false, dataDir = dataDir, tmpDir = tmp)
        assertEquals(File(dataDir, "logs"), dir)
    }

    @Test
    fun `测试进程里日志文件实际不在插件数据目录下`() {
        // 端到端核对：本测试进程跑在 JUnit 上，日志文件必须已经被导到别处
        val logFile = Diag.logFileForTest
        assertTrue(logFile.isFile, "写日志后文件应已创建：$logFile")
        assertFalse(
            logFile.canonicalPath.startsWith(dataDir.canonicalPath),
            "测试日志不得写进插件数据目录，实际：$logFile",
        )
        assertFalse(logFile.canonicalPath.startsWith(Diag.dataDir.canonicalPath))
    }
}
