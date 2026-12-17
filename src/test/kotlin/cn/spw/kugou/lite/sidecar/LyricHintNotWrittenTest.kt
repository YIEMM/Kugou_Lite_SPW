package cn.spw.kugou.lite.sidecar

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2026-12-17（P4/L）：无时间戳的提示文本/报错体不得写进 .lrc 边车。 */
class LyricHintNotWrittenTest {

    @Test
    fun `纯音乐提示文本不落 lrc 边车`() {
        val dir = Files.createTempDirectory("kugou-lrc-hint").toFile()
        try {
            val audio = java.io.File(dir, "a.mp3").apply { writeBytes(ByteArray(16)) }
            assertFalse(AudioCache.writeLrcSidecar(audio, "纯音乐，请欣赏"), "无时间戳提示文本不是歌词")
            assertFalse(java.io.File(dir, "a.lrc").exists(), "不应生成 .lrc")
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `真正带时间戳的歌词仍正常写入`() {
        val dir = Files.createTempDirectory("kugou-lrc-ok").toFile()
        try {
            val audio = java.io.File(dir, "b.mp3").apply { writeBytes(ByteArray(16)) }
            assertTrue(AudioCache.writeLrcSidecar(audio, "[00:01.00]hello\n[00:02.00]world"))
            assertTrue(java.io.File(dir, "b.lrc").isFile)
        } finally { dir.deleteRecursively() }
    }
}
