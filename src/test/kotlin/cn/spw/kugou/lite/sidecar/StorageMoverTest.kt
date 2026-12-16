package cn.spw.kugou.lite.sidecar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class StorageMoverTest {

    /** 迁移：全部文件到新目录，旧目录清空。 */
    @Test
    fun movesAllFiles(@TempDir oldDir: File, @TempDir newDir: File) {
        File(oldDir, "a.img").writeBytes(ByteArray(10))
        File(oldDir, "b.mp3").writeBytes(ByteArray(20))
        val r = StorageMover.move(oldDir, newDir)
        assertEquals(2, r.moved)
        assertEquals(0, r.failed)
        assertTrue(File(newDir, "a.img").isFile)
        assertTrue(File(newDir, "b.mp3").isFile)
        assertTrue(oldDir.listFiles()!!.isEmpty())
    }

    /** 删除：清空旧目录。 */
    @Test
    fun deletesAllFiles(@TempDir oldDir: File) {
        File(oldDir, "a.img").writeBytes(ByteArray(10))
        File(oldDir, "b.mp3").writeBytes(ByteArray(20))
        assertEquals(2, StorageMover.deleteAll(oldDir))
        assertTrue(oldDir.listFiles()!!.isEmpty())
    }

    /** 空目录迁移安全。 */
    @Test
    fun emptyDirMoveSafe(@TempDir oldDir: File, @TempDir newDir: File) {
        val r = StorageMover.move(oldDir, newDir)
        assertEquals(0, r.moved)
        assertEquals(0, r.failed)
    }

    /**
     * 新目录里已有同名文件（迁移到一半再迁一次、或目录本来就有东西）：必须被新内容
     * 原子覆盖，源文件移走。`File.renameTo` 在 JDK 25 上覆盖已存在的目标一律失败，
     * 旧实现于是每个文件都走「整文件复制 + 删源」。
     */
    @Test
    fun overwritesExistingTarget(@TempDir oldDir: File, @TempDir newDir: File) {
        File(oldDir, "a.mp3").writeBytes(ByteArray(20) { 1 })
        File(oldDir, "b.img").writeBytes(ByteArray(5) { 2 })
        File(newDir, "a.mp3").writeBytes(ByteArray(3) { 9 })
        val r = StorageMover.move(oldDir, newDir)
        assertEquals(2, r.moved)
        assertEquals(0, r.failed)
        val a = File(newDir, "a.mp3").readBytes()
        assertEquals(20, a.size)
        assertTrue(a.all { it == 1.toByte() }, "同名目标必须被新内容覆盖")
        assertEquals(5L, File(newDir, "b.img").length())
        assertTrue(oldDir.listFiles()!!.isEmpty(), "源文件必须全部移走")
    }

    /** 目标位置被目录占住：这个文件计入失败、留在旧目录，其余文件照常迁移。 */
    @Test
    fun oneFailureDoesNotStopTheOthers(@TempDir oldDir: File, @TempDir newDir: File) {
        File(oldDir, "blocked.mp3").writeBytes(ByteArray(8))
        File(oldDir, "ok.mp3").writeBytes(ByteArray(8))
        File(newDir, "blocked.mp3").mkdir()
        File(newDir, "blocked.mp3/keep.txt").writeText("x")
        val r = StorageMover.move(oldDir, newDir)
        assertEquals(1, r.moved)
        assertEquals(1, r.failed)
        assertTrue(File(newDir, "ok.mp3").isFile)
        assertTrue(File(oldDir, "blocked.mp3").isFile, "迁移失败的文件必须留在旧目录")
        assertTrue(File(newDir, "blocked.mp3/keep.txt").isFile, "占位目录不得被破坏")
    }
}
