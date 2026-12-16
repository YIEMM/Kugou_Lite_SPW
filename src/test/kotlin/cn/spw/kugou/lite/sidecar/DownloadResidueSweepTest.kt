package cn.spw.kugou.lite.sidecar

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// =====================================================================================
// R-2（审查 agent-24）：下载中断残留（*.part / *.flactmp）无任何清理面——
// listAudioFiles 排除了它们（不进缓存表），但文件本体一直占盘。
// configure 时（装机后首次启动，绝无并发下载）扫一次全删。
// =====================================================================================
class DownloadResidueSweepTest {

    private lateinit var base: File

    @BeforeTest
    fun setUp() {
        base = createTempDirectory("residue-sweep").toFile()
        // 干净基线
        AudioCache.configure(base.parentFile)
    }

    @AfterTest
    fun tearDown() {
        base.deleteRecursively()
    }

    @Test
    fun `configure 清扫 part 与 flactmp 残留`() {
        val cache = File(base, "audio-cache")
        cache.mkdirs()
        val part = File(cache, "abc-128.mp3.42.part").apply { writeBytes(ByteArray(100)) }
        val flacTmp = File(cache, "def-320.flac.flactmp").apply { writeBytes(ByteArray(100)) }
        val keep = File(cache, "ghi-128.mp3").apply { writeBytes(ByteArray(100)) }

        AudioCache.configure(base)

        assertFalse(part.exists(), "*.part 必须被清扫")
        assertFalse(flacTmp.exists(), "*.flactmp 必须被清扫")
        assertTrue(keep.exists(), "正常缓存文件不得误删")
    }

    @Test
    fun `configure 清扫 id3tmp 残留`() {
        // 2026-12-13：ID3 写入改成「临时文件 + 整体替换」之后，写到一半被杀也会留下临时文件，同样要有人回收
        val cache = File(base, "audio-cache")
        cache.mkdirs()
        val id3Tmp = File(cache, "abc-128.mp3.42-123456789.id3tmp").apply { writeBytes(ByteArray(100)) }

        AudioCache.configure(base)

        assertFalse(id3Tmp.exists(), "*.id3tmp 必须被清扫")
    }
}
