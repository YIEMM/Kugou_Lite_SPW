package cn.spw.kugou.lite.ui

import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 关注状态本地持久化的纯逻辑测试（整分支审查 Important #9）。
 *
 * 服务端 `user_status` 不随 follow/unfollow 变化（裁决 R3），所以本地必须记住
 * 用户点过什么，否则重进歌手页按钮永远显示「＋ 关注」。
 */
class FollowStoreTest {

    @Test
    fun `加入与移除`() {
        val s = FollowStore.from("1,2,3")
        assertTrue(s.contains("2"))
        assertEquals("1,3", FollowStore.to(s - "2"))
    }

    @Test
    fun `空值与空白被忽略`() {
        val s = FollowStore.from("")
        assertTrue(s.isEmpty())
        assertTrue(FollowStore.from(" , , ").isEmpty())
    }

    @Test
    fun `往返序列化保持成员集合`() {
        val s = FollowStore.from("83837,84673")
        assertEquals(2, s.size)
        assertEquals(s, FollowStore.from(FollowStore.to(s)))
    }

    @Test
    fun `重复项去重`() {
        val s = FollowStore.from("1,1,2")
        assertEquals(2, s.size)
    }

    /**
     * 2026-12-12：落盘替换不了目标时**不许删掉旧目标**（与 NativeLibAtomicWriteTest
     * 同一个缺陷）。把覆盖式改名注入成恒失败：旧逻辑的「改名失败 → 删目标 → 再改名」
     * 会把原文件删掉换成新内容；修复后原文件原样保留、.part 清掉。
     */
    @Test
    fun `落盘失败时原文件保持不动`() {
        val dir = kotlin.io.path.createTempDirectory("follow-store").toFile()
        try {
            val target = File(dir, "follow.properties").apply { writeText("ids=old-artist\n") }
            assertFails {
                FollowStore.atomicWriteProperties(target, Properties().apply { setProperty("ids", "new-artist") }) { _, _ -> false }
            }
            val text = target.readText()
            assertTrue(text.contains("ids=old-artist"), "替换失败时原文件必须原样保留，实际：$text")
            assertFalse(text.contains("new-artist"))
            assertNoPartLeftovers(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `落盘成功时旧内容被完整替换`() {
        val dir = kotlin.io.path.createTempDirectory("follow-store").toFile()
        try {
            val target = File(dir, "follow.properties").apply { writeText("ids=old-artist\n") }
            FollowStore.atomicWriteProperties(target, Properties().apply { setProperty("ids", "new-artist") })
            val text = target.readText()
            assertTrue(text.contains("ids=new-artist"))
            assertFalse(text.contains("old-artist"))
            assertNoPartLeftovers(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `正常落盘后重新配置仍能读回`() {
        val dir = kotlin.io.path.createTempDirectory("follow-store").toFile()
        try {
            FollowStore.configure(dir)
            FollowStore.setFollowing("a", true)
            FollowStore.setFollowing("b", true)
            FollowStore.setFollowing("a", false)
            // 重新配置会清掉内存缓存，下面只能从文件读
            FollowStore.configure(dir)
            assertTrue(FollowStore.isFollowing("b", serverStatus = 0))
            assertFalse(FollowStore.isFollowing("a", serverStatus = 0))
            assertNoPartLeftovers(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun assertNoPartLeftovers(dir: File) {
        val leftovers = dir.listFiles().orEmpty().filter { it.name.endsWith(".part") }
        assertTrue(leftovers.isEmpty(), "不得残留 .part，实际：${leftovers.map { it.name }}")
    }
}
