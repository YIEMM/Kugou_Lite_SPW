package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 迟到的安装请求（2026-12-13）：停用发生在「安装已发起、安装线程还没走到守卫」之间。
 *
 * ## 缺陷本体
 *
 * [PageInjection.installAsync] 只起一个线程去安装。若插件在安装线程拿到守卫锁**之前**被停用
 * （[PageInjection.uninstall] 已经清过场），迟到的安装线程依然会把整套 hook 装上去 ——
 * 而停用状态下不会再有第二次 stop 来卸它。后果不只是「多一个入口」：页面 / 标题栏 hook
 * 留在一个已停用的插件上，组合期一旦抛异常，宿主会按 FATAL_FAILURE / PLUGIN_FATAL
 * 终止进程（见 PageInjection 类注释的硬约束）。
 *
 * ## 修法
 *
 * 发起方在**起线程之前**领一个号（[InstallGuard.ticket]），带号进守卫；期间只要发生过卸载，
 * 号就作废，拿到锁也不执行动作。领晚了（线程跑起来才领）就检测不出这一段，所以
 * [PageInjection.installAsync] 的接线同样是修复的一半 —— 那一半依赖宿主 WorkshopApi、
 * 单测到不了，靠全量编译与人工复核。
 *
 * ## 顺带修掉的一个旧毛病
 *
 * 安装动作中途回滚（动作里调过 uninstall）却返回 true 时，旧实现照样置位：
 * hook 已经卸了、守卫却说「已安装」，之后的 install 全部走「已安装，跳过」。
 */
class InstallGuardStaleInstallTest {

    @Test
    fun `停用之后才走到守卫的安装：作废，动作不执行`() {
        val guard = InstallGuard()
        val ticket = guard.ticket() // start()：起安装线程之前领号
        guard.uninstall { } // 安装线程还没走到守卫，插件先被停用
        var ran = false
        assertFalse(guard.install(ticket) { ran = true; true })
        assertFalse(ran, "停用之后迟到的安装不得把 hook 装回去")
    }

    @Test
    fun `停用之后重新发起的安装照常执行，旧请求随后到达不重复执行`() {
        val guard = InstallGuard()
        val stale = guard.ticket()
        guard.uninstall { }
        val fresh = guard.ticket() // 重新启用：新的安装请求
        assertTrue(guard.install(fresh) { true }, "停用之后新发起的安装不能被连坐作废")

        var ran = false
        assertTrue(guard.install(stale) { ran = true; true }, "已安装：走快速返回")
        assertFalse(ran, "迟到的旧请求不得再装一遍")
    }

    @Test
    fun `安装动作里回滚过（调过 uninstall）就不算已安装`() {
        val guard = InstallGuard()
        val r = guard.install {
            guard.uninstall { } // 中途失败回滚
            true
        }
        assertTrue(r)
        var ran = false
        assertTrue(guard.install { ran = true; true }, "上一轮回滚过，这次必须真正执行安装")
        assertTrue(ran)
    }
}
