package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File

/**
 * 缓存存储位置变更（用户需求 2026-11-21：变更时明确提示迁移或删除）。
 *
 * UI 层在用户选择新目录后调用 [moveOrDelete]：
 * - **迁移**：旧目录逐文件 move 到新目录（同盘 rename 原子；跨盘 copy+delete），
 *   失败的文件留在旧目录并计入返回值——迁移是尽力而为，不打断整体。
 * - **删除**：清空旧目录（用户已确认放弃这些缓存）。
 *
 * 两个动作都由 UI 明确提示后才会被调用；本类不做任何提示。
 */
object StorageMover {

    private const val TAG = "storage"

    /** 迁移结果：成功迁移的文件数、失败留在旧目录的文件数。 */
    data class Result(val moved: Int, val failed: Int)

    /** 把旧目录内容整体迁移到新目录（两目录都须已存在）。 */
    fun move(oldDir: File, newDir: File): Result {
        var moved = 0
        var failed = 0
        val files = oldDir.listFiles()?.filter { it.isFile } ?: return Result(0, 0)
        newDir.mkdirs()
        for (f in files) {
            val target = File(newDir, f.name)
            val ok = try {
                // 优先 Files.move（见 replaceByMove）：同盘是一次改名，新目录里已有同名文件时
                // 也能原子覆盖。`File.renameTo` 在 JDK 25 上覆盖已存在的目标一律失败，于是
                // 「迁移到一半再迁一次 / 新目录里本来就有同名文件」的每个文件都要整文件复制。
                if (replaceByMove(f, target)) {
                    true
                } else {
                    // 改名也不行（目标被占用等）：复制后删除兜底。源文件删不掉时它还留在旧目录，
                    // 新目录里已有一份完整的 —— 记一条日志，不算迁移失败。
                    f.copyTo(target, overwrite = true)
                    if (f.exists() && !f.delete()) {
                        Diag.warn(TAG, "迁移后源文件删不掉，旧目录留有一份副本：" + f.name)
                    }
                    true
                }
            } catch (e: Exception) {
                // 单个文件失败不影响其余文件（「尽力而为」）
                Diag.warn(TAG, "迁移失败，留在旧目录：" + f.name + "（" + e.javaClass.simpleName + "）")
                false
            }
            if (ok) moved++ else failed++
        }
        return Result(moved, failed)
    }

    /** 清空旧目录（用户选择"删除"）。@return 删除的文件数 */
    fun deleteAll(oldDir: File): Int {
        val files = oldDir.listFiles()?.filter { it.isFile } ?: return 0
        var n = 0
        for (f in files) if (f.delete()) n++
        return n
    }
}
