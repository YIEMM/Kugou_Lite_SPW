package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * Properties 文件落盘（2026-12-13，N：登录态 / 设置 / 发现页配置 / 福利配置共用）。
 *
 * ## 为什么要它
 *
 * 这四处以前都是一句 `f.outputStream().use { props.store(it, …) }`：直接打开目标文件写。
 * `FileOutputStream` 一打开就把原文件截成 0，然后才慢慢写。进程在这中间被杀（宿主崩溃、
 * 关机、杀软拦一下）或者磁盘写满，磁盘上留下的是一个空文件或半截文件：
 *
 * - 登录态：下次启动读不回来，用户被迫重新扫码；
 * - 设置：读到一半抛异常，后面的字段全部回落默认值。
 *
 * 仓库里别处的文件写入（NativeLibExtractor / FollowStore / StorageMover）上一批已经改成
 * 「先写临时文件再整体替换，替换失败绝不删已有的目标」，这四处 Properties 落在了外面。
 *
 * ## 约定
 *
 * - 同目录临时文件写完，再整体替换目标（同卷改名）；
 * - 任何一步失败都返回 false，此时**磁盘上仍是原来那一份**，绝不删已有的目标；
 * - 整个过程串行化（[Synchronized]）：两个线程同时写同一个文件时不会写花。
 *
 * [streamFactory] 是单测注入点：默认就是 `File.outputStream()`。
 */
internal object NAtomicProps {

    private const val TAG = "props"

    @Volatile
    var streamFactory: ((File) -> OutputStream)? = null

    /**
     * 把 [props] 写到 [target]。返回 false 表示没换成 —— 磁盘上仍是原来那一份。
     */
    @Synchronized
    fun store(target: File, props: Properties, comment: String): Boolean {
        val dir = target.absoluteFile.parentFile
        // 临时文件名带纳秒戳：失败的写入可能留下半截文件，下一次不能撞上它
        val tmp = File(dir, target.name + "." + System.nanoTime() + ".tmp")
        return try {
            dir?.mkdirs()
            val stream = streamFactory?.invoke(tmp) ?: tmp.outputStream()
            stream.use { props.store(it, comment) }
            replace(tmp, target)
        } catch (e: Exception) {
            Diag.warn(TAG, "写 ${target.name} 失败：${e.message}")
            tmp.delete()
            false
        }
    }

    /** 用 [from] 整体替换 [target]。失败时放弃并报错，**绝不删已有的目标**。 */
    private fun replace(from: File, target: File): Boolean {
        try {
            Files.move(
                from.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            return true
        } catch (_: AtomicMoveNotSupportedException) {
            // 文件系统不支持原子改名：退回普通替换改名
        } catch (e: IOException) {
            Diag.warn(TAG, "替换 ${target.name} 失败，保留原文件：${e.message}")
            from.delete()
            return false
        }
        return try {
            Files.move(from.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (e: IOException) {
            Diag.warn(TAG, "替换 ${target.name} 失败，保留原文件：${e.message}")
            from.delete()
            false
        }
    }
}
