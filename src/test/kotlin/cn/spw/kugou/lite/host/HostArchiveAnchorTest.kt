package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * 宿主归档锚点契约（HostTargets.locateArchive 文档里的红线）。
 *
 * `HostTargets.index(anchor)` 的 anchor 必须由**宿主 ClassLoader** 加载，
 * 生产代码统一传 `WorkshopApi::class.java`（PageInjection.install 同款）。
 * 传插件自己的类时，插件 codeSource 指向插件目录——一旦插件包超过
 * locateArchive 的 1MB 体积门槛，它会被误认成宿主归档，扫出一堆无关 decls
 * 并写入 HostTargets **全局缓存**。`PluginActions.writeSelfCheck`（配置页按钮）
 * 就能独立触发这条链路（HostSalt.validate → obf → index），毒化整个进程的
 * 解析结果。
 *
 * 用源码扫描锁死：所有 `HostTargets.index(` 调用的锚点必须是 WorkshopApi。
 */
class HostArchiveAnchorTest {

    /** 从工作目录向上找 host 源码目录（Gradle 测试工作目录是项目根，IDE 下向上兼容）。 */
    private fun mainSourceDir(): File? {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(6) {
            val host = dir?.resolve("src/main/kotlin/cn/spw/kugou/lite/host")
            if (host?.isDirectory == true) return host
            dir = dir?.parentFile
        }
        return null
    }

    @Test
    fun `HostTargets index 的锚点必须是宿主侧的 WorkshopApi`() {
        val dir = mainSourceDir()
        if (dir == null) {
            throw AssertionError("找不到 src/main/kotlin/cn/spw/kugou/lite/host（工作目录异常）")
        }
        val offenders = dir.walkTopDown()
            .filter { it.extension == "kt" }
            .flatMap { f ->
                f.readLines().mapIndexedNotNull { i, line ->
                    // 只查锚点重载 index(Class)；indexOf(File) 是显式归档入口，不受此约束。
                    if ("HostTargets.index(" in line && "WorkshopApi::class.java" !in line)
                        f.name + ":" + (i + 1) + "  " + line.trim()
                    else null
                }
            }
            .toList()
        assertTrue(
            offenders.isEmpty(),
            "以下调用把非宿主类当锚点传给 HostTargets.index，会把插件归档误扫进全局缓存：\n" +
                offenders.joinToString("\n"),
        )
    }
}
