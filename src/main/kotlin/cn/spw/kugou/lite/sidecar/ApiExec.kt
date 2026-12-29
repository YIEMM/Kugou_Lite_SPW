package cn.spw.kugou.lite.sidecar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cn.spw.kugou.lite.diag.Diag
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 任务优先级通道（数字越小越先出队）：
 * - [INTERACTIVE]：用户主动交互（播放/切歌/点赞/收藏/登录），最高优先插队；
 * - [PAGE]：当前可见页面的主数据加载（歌单/搜索/歌手/专辑），同通道内 LIFO；
 * - [BACKGROUND]：低优先后台任务（封面、预拉、统计），随时可被 [ApiExec.interruptBackground] 打断让位。
 */
enum class ApiLane(val weight: Int) {
    INTERACTIVE(0),
    PAGE(1),
    BACKGROUND(2),
}

/**
 * 可打断的后台任务执行器与 Compose 状态封装。
 *
 * ## 核心能力
 * - **8 并发 + 优先级通道 + 同通道 LIFO**：交互任务永远优先于后台封面/预拉。
 * - **真·在途打断（Interruptible Queue）**：每个任务签发 [TaskHandle] 并按 `scope` 归组；
 *   切页、重试或新请求覆盖旧请求时，不仅跳过未出队的旧任务，还会主动 `workerThread.interrupt()`
 *   正在阻塞等待的旧 HTTP/IO 线程，并在 `finally` 清空线程中断标记，避免旧任务白白占死工作线程。
 */
object ApiExec {

    private const val TAG = "exec"
    private const val MAX_CONCURRENCY = 8
    private const val INTERACTIVE_CONCURRENCY = 4
    private const val KEEP_ALIVE_SECONDS = 60L

    private val counter = AtomicInteger(0)
    private val interactiveCounter = AtomicInteger(0)
    private val taskSeq = AtomicLong(0L)

    @Volatile
    private var pool: ThreadPoolExecutor? = null

    /**
     * 物理隔离的高优先级快车道线程池（专跑 [ApiLane.INTERACTIVE]）：
     * 哪怕普通池 8 个线程全部被慢速封面、翻页或后台 socket 读占满，
     * 用户的点歌、插播、收藏、登录、20028 安全验证、歌单操作与评论发送依然 0ms 瞬发。
     */
    @Volatile
    private var interactivePool: ThreadPoolExecutor? = null

    private val poolLock = Any()

    /** scope 名称 → 当前排队中或在途执行中的任务句柄集合。 */
    private val scopedTasks = ConcurrentHashMap<String, CopyOnWriteArraySet<TaskHandle>>()

    /** 所有正在排队/执行的 BACKGROUND 通道任务，供高优交互一键打断让位。 */
    private val backgroundTasks = CopyOnWriteArraySet<TaskHandle>()

    /** 可打断任务句柄：支持取消排队任务并中断正在阻塞的工作线程。 */
    class TaskHandle internal constructor(
        internal val scope: String?,
        internal val lane: ApiLane,
    ) {
        private val cancelled = AtomicBoolean(false)
        private val workerRef = AtomicReference<Thread?>(null)

        val isCancelled: Boolean get() = cancelled.get()

        internal fun attachThread(t: Thread) {
            workerRef.set(t)
            if (cancelled.get()) {
                t.interrupt()
            }
        }

        internal fun detachThread() {
            workerRef.set(null)
        }

        /** 标记作废；[interrupt] 为 true 时立即向在途工作线程发中断信号。 */
        fun cancel(interrupt: Boolean = true) {
            if (cancelled.compareAndSet(false, true) && interrupt) {
                workerRef.get()?.interrupt()
            }
        }
    }

    /** 按通道权重升序、同通道按提交序号倒序（LIFO）出队。 */
    private class PrioritizedTask(
        val lane: ApiLane,
        val seq: Long,
        private val action: Runnable,
    ) : Runnable, Comparable<PrioritizedTask> {
        override fun compareTo(other: PrioritizedTask): Int {
            val laneCmp = this.lane.weight.compareTo(other.lane.weight)
            return if (laneCmp != 0) laneCmp else other.seq.compareTo(this.seq)
        }

        override fun run() = action.run()
    }

    /** 取普通优先级线程池（PAGE / BACKGROUND）；已关闭则重建。 */
    private fun ensurePool(): ThreadPoolExecutor {
        pool?.let { if (!it.isShutdown) return it }
        synchronized(poolLock) {
            pool?.let { if (!it.isShutdown) return it }
            val created = ThreadPoolExecutor(
                MAX_CONCURRENCY,
                MAX_CONCURRENCY,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                PriorityBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "kugou-lite-api-${counter.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY + 2
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
            pool = created
            Diag.info(TAG, "可打断线程池已就绪（concurrency=$MAX_CONCURRENCY, 3-lane LIFO）")
            return created
        }
    }

    /** 取独立高优先级交互线程池（INTERACTIVE）；已关闭则重建。 */
    private fun ensureInteractivePool(): ThreadPoolExecutor {
        interactivePool?.let { if (!it.isShutdown) return it }
        synchronized(poolLock) {
            interactivePool?.let { if (!it.isShutdown) return it }
            val created = ThreadPoolExecutor(
                INTERACTIVE_CONCURRENCY,
                INTERACTIVE_CONCURRENCY,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                PriorityBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "kugou-lite-fast-${interactiveCounter.incrementAndGet()}").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY + 1
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
            interactivePool = created
            Diag.info(TAG, "高优交互快车道已就绪（concurrency=$INTERACTIVE_CONCURRENCY）")
            return created
        }
    }

    private fun registerHandle(handle: TaskHandle) {
        handle.scope?.let { sc ->
            scopedTasks.computeIfAbsent(sc) { CopyOnWriteArraySet() }.add(handle)
        }
        if (handle.lane == ApiLane.BACKGROUND) {
            backgroundTasks.add(handle)
        }
    }

    private fun unregisterHandle(handle: TaskHandle) {
        handle.scope?.let { sc ->
            scopedTasks[sc]?.remove(handle)
        }
        if (handle.lane == ApiLane.BACKGROUND) {
            backgroundTasks.remove(handle)
        }
    }

    /** 兼容旧调用：默认以 [ApiLane.PAGE] 通道提交后台任务。 */
    fun <T> run(onResult: (Result<T>) -> Unit, block: () -> T) {
        runScoped(scope = null, lane = ApiLane.PAGE, onResult = onResult, isStale = { false }, block = block)
    }

    /** 兼容旧调用：带过期检测的后台任务提交。 */
    fun <T> run(
        onResult: (Result<T>) -> Unit,
        isStale: () -> Boolean,
        block: () -> T,
    ) {
        runScoped(scope = null, lane = ApiLane.PAGE, onResult = onResult, isStale = isStale, block = block)
    }

    /**
     * 提交最高优先级用户交互任务（走物理隔离的 [interactivePool]，永不被后台封面/翻页阻塞）。
     *
     * @param cancelPreviousInScope 为 true 且 [scope] 非空时，先打断同作用域上一个在途交互（如连点切歌）。
     * @param interruptBackground 为 true 时，顺带打断全部 [ApiLane.BACKGROUND] 低优任务让出带宽。
     */
    fun <T> runInteractive(
        scope: String? = null,
        cancelPreviousInScope: Boolean = false,
        interruptBackground: Boolean = false,
        onResult: (Result<T>) -> Unit,
        isStale: () -> Boolean = { false },
        block: () -> T,
    ): TaskHandle {
        if (cancelPreviousInScope && scope != null) {
            cancelScope(scope, interrupt = true)
        }
        if (interruptBackground) {
            interruptBackground()
        }
        return runScoped(
            scope = scope,
            lane = ApiLane.INTERACTIVE,
            onResult = onResult,
            isStale = isStale,
            block = block,
        )
    }

    /**
     * 提交可打断、带通道优先级与作用域的后台任务。
     *
     * @return [TaskHandle]，可随时调用 `cancel(interrupt = true)` 中断在途阻塞调用。
     */
    fun <T> runScoped(
        scope: String? = null,
        lane: ApiLane = ApiLane.PAGE,
        onResult: (Result<T>) -> Unit,
        isStale: () -> Boolean = { false },
        block: () -> T,
    ): TaskHandle {
        val handle = TaskHandle(scope, lane)
        registerHandle(handle)
        fun staleNow(): Boolean = handle.isCancelled || isStale()

        try {
            val seq = taskSeq.incrementAndGet()
            val targetPool = if (lane == ApiLane.INTERACTIVE) ensureInteractivePool() else ensurePool()
            targetPool.execute(
                PrioritizedTask(lane, seq) {
                    if (staleNow()) {
                        unregisterHandle(handle)
                        return@PrioritizedTask
                    }
                    val currentThread = Thread.currentThread()
                    // 清理残留中断位，确保本次执行起点干净
                    Thread.interrupted()
                    handle.attachThread(currentThread)
                    val result = try {
                        Result.success(block())
                    } catch (e: Throwable) {
                        if (staleNow() || e is InterruptedException || e is java.nio.channels.ClosedByInterruptException) {
                            // 主动打断属于正常控制流，静默丢弃不刷告警日志
                            Result.failure(e)
                        } else {
                            val topFrames = e.stackTrace.take(6).joinToString(" <- ") {
                                "${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})"
                            }
                            Diag.warn(
                                TAG,
                                "后台任务异常：${e.javaClass.simpleName}: ${e.message}" +
                                    if (topFrames.isNotEmpty()) " | $topFrames" else "",
                            )
                            Result.failure(e)
                        }
                    } finally {
                        handle.detachThread()
                        // 归还线程池前清除中断标记，防止污染下一个任务
                        Thread.interrupted()
                        unregisterHandle(handle)
                    }
                    if (staleNow()) return@PrioritizedTask
                    try {
                        onResult(result)
                    } catch (e: Throwable) {
                        Diag.warn(TAG, "回传结果异常：${e.javaClass.simpleName}: ${e.message}")
                    }
                },
            )
        } catch (e: Throwable) {
            unregisterHandle(handle)
            Diag.warn(TAG, "提交任务失败：${e.javaClass.simpleName}: ${e.message}")
            if (!staleNow()) {
                runCatching { onResult(Result.failure(e)) }
            }
        }
        return handle
    }

    /** 批量取消并打断指定作用域下所有排队及在途任务，返回被打断数量。 */
    fun cancelScope(scope: String, interrupt: Boolean = true): Int {
        val set = scopedTasks.remove(scope) ?: return 0
        var count = 0
        for (h in set) {
            h.cancel(interrupt = interrupt)
            count++
        }
        return count
    }

    /** 按前缀批量取消并打断多个作用域（例如切页时一次性打断所有 `page:` 遗留翻页/拉取）。 */
    fun cancelScopePrefix(prefix: String, interrupt: Boolean = true): Int {
        var count = 0
        val keys = scopedTasks.keys.filter { it.startsWith(prefix) }
        for (k in keys) {
            count += cancelScope(k, interrupt = interrupt)
        }
        return count
    }

    /** 一键打断全部低优先级后台任务（如切页/切歌时立即为交互让出线程）。 */
    fun interruptBackground(): Int {
        var count = 0
        val snapshot = backgroundTasks.toList()
        backgroundTasks.clear()
        for (h in snapshot) {
            h.cancel(interrupt = true)
            count++
        }
        return count
    }

    /** 关闭线程池。**之后仍可再次 run()** —— [ensurePool] / [ensureInteractivePool] 会自动重建（N18）。 */
    fun shutdown() {
        scopedTasks.values.forEach { set -> set.forEach { it.cancel(interrupt = true) } }
        scopedTasks.clear()
        backgroundTasks.forEach { it.cancel(interrupt = true) }
        backgroundTasks.clear()
        synchronized(poolLock) {
            runCatching { pool?.shutdownNow() }
            pool = null
            runCatching { interactivePool?.shutdownNow() }
            interactivePool = null
        }
    }
}

/** 异步数据的三种状态。 */
sealed interface Async<out T> {
    data object Idle : Async<Nothing>
    data object Loading : Async<Nothing>
    data class Success<T>(val value: T) : Async<T>
    data class Failure(val message: String) : Async<Nothing>
}

/**
 * 手工管理的异步状态容器：页面离场或新请求到来时自动打断旧在途线程。
 */
@Composable
fun <T> rememberAsyncState(): MutableAsyncState<T> {
    val state = remember { MutableAsyncState<T>() }
    DisposableEffect(state) {
        onDispose { state.cancel() }
    }
    return state
}

class MutableAsyncState<T> {
    var value: Async<T> by mutableStateOf<Async<T>>(Async.Idle)
        internal set

    private val generation = AtomicInteger(0)

    @Volatile
    private var activeHandle: ApiExec.TaskHandle? = null

    fun load(block: () -> T) {
        // 先自增代号并打断上一条在途阻塞任务，释放工作线程
        val mine = generation.incrementAndGet()
        activeHandle?.cancel(interrupt = true)
        value = Async.Loading
        activeHandle = ApiExec.runScoped(
            lane = ApiLane.PAGE,
            onResult = { result ->
                if (generation.get() == mine) {
                    value = result.fold(
                        onSuccess = { Async.Success(it) },
                        onFailure = { Async.Failure(it.message ?: "请求失败") },
                    )
                }
            },
            isStale = { generation.get() != mine },
            block = block,
        )
    }

    /** 作废并打断所有排队中及在途请求，但不改写当前 [value]（用于页面离场清理）。 */
    fun cancel() {
        generation.incrementAndGet()
        activeHandle?.cancel(interrupt = true)
        activeHandle = null
    }

    fun reset() {
        generation.incrementAndGet()
        activeHandle?.cancel(interrupt = true)
        activeHandle = null
        value = Async.Idle
    }
}
