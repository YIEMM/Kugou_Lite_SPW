package cn.spw.kugou.lite.host

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2026-12-17（A4/H）：安装进行中停用 + 紧随启用时的唤醒顺序，以及 installAsync 的领号接线。 */
class InstallGuardWakeOrderTest {

    @Test
    fun `安装持锁时停用再启用：新安装号要等卸载清场完成 最终状态为已安装`() {
        val guard = InstallGuard()
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val oldDone = CountDownLatch(1)
        val oldAction = AtomicBoolean(false)
        val oldTicket = guard.ticket()
        val oldThread = Thread({
            guard.install(oldTicket) {
                oldAction.set(true)
                oldStarted.countDown()
                releaseOld.await(5, TimeUnit.SECONDS)
                true
            }
            oldDone.countDown()
        }, "test-old-install")
        oldThread.start()
        assertTrue(oldStarted.await(5, TimeUnit.SECONDS), "旧安装应已持锁进入慢动作")

        val uninstalled = CountDownLatch(1)
        val uninstallThread = Thread({
            guard.uninstall { uninstalled.countDown() }
        }, "test-uninstall")
        uninstallThread.start()
        // 先确定卸载线程真的进入了「等锁」状态（已改号、pending=1），否则新线程可能抢在它前面
        // 领号——那是测试自己的竞态，不是 guarded 行为。
        val waitDeadline = System.currentTimeMillis() + 5000
        while (guard.pendingUninstallsForTest() == 0) {
            assertTrue(System.currentTimeMillis() < waitDeadline, "等待卸载进入等锁状态超时")
            Thread.sleep(5)
        }

        // 紧随其后的启用先去领新安装号：卸载仍在等旧安装释放锁，ticket() 必须等它清场。

        val freshTicketResult = AtomicInteger(-1)
        val freshTicketReturned = CountDownLatch(1)
        val freshTicketThread = Thread({
            freshTicketResult.set(guard.ticket())
            freshTicketReturned.countDown()
        }, "test-fresh-ticket")
        freshTicketThread.start()
        assertFalse(freshTicketReturned.await(150, TimeUnit.MILLISECONDS), "卸载还在进行时不能发放新安装号，否则新安装可能抢在卸载前装好又被拆掉")

        releaseOld.countDown()
        assertTrue(oldDone.await(5, TimeUnit.SECONDS))
        assertTrue(uninstalled.await(5, TimeUnit.SECONDS))
        assertTrue(uninstallThread.join(5000).let { !uninstallThread.isAlive })
        assertTrue(freshTicketReturned.await(5, TimeUnit.SECONDS), "卸载清场后新号应发放")
        assertTrue(freshTicketResult.get() != oldTicket, "停用过：新安装号必须是新一代")

        var freshRan = false
        assertTrue(guard.install(freshTicketResult.get()) { freshRan = true; true }, "重新启用后的新安装应真正执行")
        assertTrue(freshRan)
        var lateRan = false
        assertTrue(guard.install(oldTicket) { lateRan = true; true }, "已安装后迟到旧请求快速算成功")
        assertFalse(lateRan, "已安装态下不能再次执行动作")
        assertTrue(oldAction.get())
    }

    @Test
    fun `startWithInstallTicket 在启动执行器之前领号 停用后延迟执行不会装回`() {
        val guard = InstallGuard()
        var pending: Runnable? = null
        var capturedTicket = -1
        startWithInstallTicket(guard, { r -> pending = r }) { t -> capturedTicket = t }
        assertTrue(pending != null)
        guard.uninstall { } // 领取安装号后、执行器真正运行前，插件停用
        var ran = false
        val ok = runCatching {
            var result = false
            // 延迟执行器的回调：PageInjection.installAsync 的 body 就是用 capturedTicket 调 guard.install。
            pending!!.run()
            // 上面的 body 只记录 ticket；这里按生产同样的语义再验证该 ticket 已作废。
            result = guard.install(capturedTicket) { ran = true; true }
            result
        }.getOrDefault(false)
        assertFalse(ok, "停用前领的号在停用后必须作废")
        assertFalse(ran, "迟到的安装动作不得执行")
    }
}
