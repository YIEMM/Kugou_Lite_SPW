package cn.spw.kugou.lite.host

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 可关闭、可重建的单线程执行器（2026-12-17，A4：插件停用/再启用与执行器生命周期）。
 *
 * 旧实现是一次性 `Executors.newSingleThreadExecutor`：不等 shutdown 会残留守护线程到进程退出；
 * shutdown 后又不能在「停用→立即重新启用」时继续提交。这里把「取当前执行器」串行化：
 * 已被 shutdown 的实例不再复用，下一次 execute 自动新建一个同名守护线程执行器。
 */
internal class ResettableExecutor(private val name: String) {
    private val lock = Any()
    @Volatile private var executor: ExecutorService? = null

    private fun current(): ExecutorService = synchronized(lock) {
        val cur = executor
        if (cur != null && !cur.isShutdown) cur else Executors.newSingleThreadExecutor { r ->
            Thread(r, name).apply { isDaemon = true }
        }.also { executor = it }
    }

    fun execute(task: Runnable) { current().execute(task) }

    /** 取消排队与在途任务并释放线程；下次 execute 会懒重建。 */
    fun shutdown() {
        val old = synchronized(lock) { executor.also { executor = null } }
        old?.shutdownNow()
    }
}

/** 同上，供 `schedule(..., delay, unit)` 使用；`removeOnCancelPolicy` 开，取消的复查任务不堆积。 */
internal class ResettableScheduledExecutor(private val name: String) {
    private val lock = Any()
    @Volatile private var executor: ScheduledExecutorService? = null

    private fun current(): ScheduledExecutorService = synchronized(lock) {
        val cur = executor
        if (cur != null && !cur.isShutdown) cur else Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, name).apply { isDaemon = true }
        }.also { executor = it }
    }

    fun execute(task: Runnable) { current().execute(task) }

    fun schedule(task: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> = current().schedule(task, delay, unit)

    fun shutdown() {
        val old = synchronized(lock) { executor.also { executor = null } }
        old?.shutdownNow()
    }
}
