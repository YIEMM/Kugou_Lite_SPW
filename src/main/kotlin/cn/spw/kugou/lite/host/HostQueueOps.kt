package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import java.lang.reflect.InvocationTargetException

/**
 * 宿主 `PlaybackController` 上与队列有关的几个动作，按方法名从控制器实例上现取。
 *
 * ## 为什么按名字现取、不缓存
 *
 * 这几个动作都只在换队列、剔除曲目时用，一次会话没几回，反射查方法的代价可以忽略；
 * 不缓存的话单测可以用方法形状一样的假控制器（`FakeHostController`）走**同一条**代码，
 * 变长参数怎么建数组这种容易写错的地方就被真实跑到。
 *
 * ## 宿主 1.20.0 的字节码事实（`javap` 核对，2026-12-12）
 *
 * - `removeMediaItems(PiscesMediaItem...)`：增量删除，按 **id** 匹配。处理完只有「当前曲目本身
 *   被删掉了」才会重载播放器；删的是后面的歌时，正在播的完全不动；
 * - `seekTo(long)`：播放器就绪就立刻跳；没就绪先挂起，就绪后再跳；
 * - `prepare()` **不是**「准备播放」：它在播放器层是 `seek(0)`，不会起播；
 * - `addToPlayNext(模式, PiscesMediaItem...)`：宿主自己的「加到队列」，异步生效，不重载播放器（见 [appendToQueueEnd]）。
 *
 * 方法找不到（旧宿主）时对应的操作是空操作，[canRemoveIncrementally] / [canSeek] 如实报告。
 */
internal class HostQueueOps(private val ctrl: Any) {

    private val setQueueMethod = find("setPlaybackQueue") { it.parameterCount == 2 }
    private val removeItemsMethod = find("removeMediaItems") {
        it.parameterCount == 1 && it.parameterTypes[0].isArray
    }
    private val seekMethod = find("seekTo") {
        it.parameterCount == 1 && it.parameterTypes[0] == java.lang.Long.TYPE
    }
    private val playMethod = find("play") { it.parameterCount == 0 }
    private val nextMethod = find("next") { it.parameterCount == 0 }

    /** `addToPlayNext(模式, PiscesMediaItem...)`：宿主自己的「加到队列」。解析不出来为 null。 */
    private val addToPlay = resolveAddToPlayNext()

    private class AddToPlayNext(
        val method: java.lang.reflect.Method,
        val atQueueEnd: Enum<*>,
        val atNext: Enum<*>,
    )

    /**
     * 按稳定特征解析，不认混淆后的类名（R18–R21）：
     *
     * - 方法名 `addToPlayNext`、两个参数、第二个是数组；
     * - 模式是枚举，**字段名**被混淆了，但常量名留着 —— 取 `AtQueueEnd` 为队尾，
     *   优先取含 `Next`/`After` 的常量（或首个非 `AtQueueEnd` 常量）作为「下一首播放」。
     */
    private fun resolveAddToPlayNext(): AddToPlayNext? {
        for (m in ctrl.javaClass.methods) {
            if (m.name != "addToPlayNext" || m.parameterCount != 2 || !m.parameterTypes[1].isArray) continue
            val constants = m.parameterTypes[0].enumConstants?.filterIsInstance<Enum<*>>() ?: continue
            val endMode = constants.firstOrNull { it.name == QueueNativeAppend.AT_QUEUE_END } ?: continue
            val nextMode = constants.firstOrNull { it != endMode && (it.name.contains("Next", ignoreCase = true) || it.name.contains("After", ignoreCase = true)) }
                ?: constants.firstOrNull { it != endMode }
                ?: endMode
            m.isAccessible = true
            return AddToPlayNext(m, endMode, nextMode)
        }
        return null
    }

    private fun find(name: String, shape: (java.lang.reflect.Method) -> Boolean): java.lang.reflect.Method? =
        ctrl.javaClass.methods.firstOrNull { it.name == name && shape(it) }?.apply { isAccessible = true }

    /** 这个宿主有没有增量删除。 */
    val canRemoveIncrementally: Boolean get() = removeItemsMethod != null

    /** 这个宿主有没有 `seekTo`。 */
    val canSeek: Boolean get() = seekMethod != null

    /**
     * 整体重建队列。宿主没有这个方法时返回 false。
     *
     * ⚠️ 宿主处理它会重载当前曲目，正在播的从头再来 —— 调用之前先看 [QueueSyncPolicy]，
     * 非重建不可就接着调 [QueueRebuildResume.rebuild] 把进度补回去。
     */
    fun setQueue(items: List<Any>, startIndex: Int): Boolean {
        val m = setQueueMethod ?: return false
        m.invoke(ctrl, items, startIndex)
        return true
    }

    /**
     * 增量删除：只摘掉 [items] 这些队列项，其余不动。
     *
     * @return true = 宿主收到了；false = 这个宿主没有增量删除，或者调用失败
     *   （比如队列被远程会话接管了）—— 调用方回退到整体重建
     */
    fun remove(items: List<Any>): Boolean {
        val m = removeItemsMethod ?: return false
        if (items.isEmpty()) return false
        return try {
            val arr = java.lang.reflect.Array.newInstance(m.parameterTypes[0].componentType, items.size)
            items.forEachIndexed { i, item -> java.lang.reflect.Array.set(arr, i, item) }
            m.invoke(ctrl, arr)
            true
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Diag.warn(TAG, "宿主增量删除失败（回退到整体重建）：${cause.javaClass.simpleName}: ${cause.message}")
            false
        }
    }

    /** 跳到 [positionMs]。宿主没有 `seekTo` 时是空操作。 */
    fun seekTo(positionMs: Long) {
        seekMethod?.invoke(ctrl, positionMs)
    }

    /** 起播。宿主没有 `play()` 时是空操作。 */
    fun play() {
        playMethod?.invoke(ctrl)
    }

    /** 切到下一首。宿主没有 `next()` 时返回 false。 */
    fun next(): Boolean {
        val m = nextMethod ?: return false
        return runCatching {
            m.invoke(ctrl)
            true
        }.getOrDefault(false)
    }

    /** 这个宿主能不能原生追加（有 `addToPlayNext`，且模式枚举里有 `AtQueueEnd`）。 */
    val canAppendToQueue: Boolean get() = addToPlay != null

    /**
     * 把 [items] 交给宿主加到队尾：不重建队列，正在播的不受影响。
     *
     * @return true = 宿主收下了这条命令（**不等于已经生效**，那是异步的，调用方要读回核对）；
     *   false = 这个宿主没有这个入口、没有可加的项、或者调用抛了异常 —— 调用方走整体重建
     */
    fun appendToQueueEnd(items: List<Any>): Boolean = invokeAddToPlay(items, atNext = false)

    /** 把 [items] 插入到当前曲目之后（下一首播放），不中断当前播放。 */
    fun insertPlayNext(items: List<Any>): Boolean = invokeAddToPlay(items, atNext = true)

    private fun invokeAddToPlay(items: List<Any>, atNext: Boolean): Boolean {
        val target = addToPlay ?: return false
        if (items.isEmpty()) return false
        return try {
            val arr = java.lang.reflect.Array.newInstance(target.method.parameterTypes[1].componentType, items.size)
            items.forEachIndexed { i, item -> java.lang.reflect.Array.set(arr, i, item) }
            target.method.invoke(ctrl, if (atNext) target.atNext else target.atQueueEnd, arr)
            true
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            val action = if (atNext) "插到下一首" else "加到队尾"
            Diag.warn(TAG, "宿主${action}失败：${cause.javaClass.simpleName}: ${cause.message}")
            false
        }
    }

    private companion object {
        const val TAG = "play"
    }
}

/** 一次复查时读到的现场。 */
internal class QueueObservation(
    /** 宿主的当前曲目还是不是重建前那一首。 */
    val sameTrack: Boolean,
    /** 此刻采样到的播放位置；读不到为 null。 */
    val positionMs: Long?,
    /** 此刻宿主是否在播；读不到为 null。 */
    val hostPlaying: Boolean?,
)

/**
 * 整体重建宿主队列，并把当前曲目恢复到重建前的样子。
 *
 * 顺序：重建 → 位置播过一小段就 `seekTo` → 原来在播就 `play`（**不调 prepare**，它等于 `seek(0)`）
 * → 按 [RECHECK_DELAYS_MS] 各复查一次：位置还落在目标前面就再补一次 seek（连带着补 play）；
 * 刚起播的那一场只在第一次复查补一次 play。复查发现已经切到别的歌就停手。
 * 复查时补不补 play 的分寸见 [QueueResumePolicy.shouldReplay]。
 *
 * 判定在 [QueueResumePolicy]；这里只负责发命令。
 */
internal object QueueRebuildResume {

    /** 重建之后每次复查距重建的时刻（毫秒）。宿主重载一首歌通常要一秒上下。 */
    val RECHECK_DELAYS_MS = longArrayOf(600L, 1_200L, 2_000L, 3_200L)

    /**
     * @param scene 重建前的播放现场；null = 读不到当前曲目，那就只重建、不乱动播放
     * @param schedule 延后执行（生产用补 play 的调度器；单测直接记下来再跑）
     * @param observe 复查时读一次现场
     * @return false = 这个宿主连 `setPlaybackQueue` 都没有，队列没换成，什么都没做
     */
    fun rebuild(
        ops: HostQueueOps,
        items: List<Any>,
        startIndex: Int,
        scene: QueueResumePolicy.Scene?,
        schedule: (delayMs: Long, task: Runnable) -> Unit,
        observe: () -> QueueObservation,
    ): Boolean {
        // 队列都没换成，就没有「恢复」这回事
        if (!ops.setQueue(items, startIndex)) return false
        if (scene == null) return true
        if (QueueResumePolicy.shouldSeek(scene)) ops.seekTo(scene.positionMs)
        if (scene.wasPlaying) ops.play()
        RECHECK_DELAYS_MS.forEachIndexed { index, delayMs ->
            schedule(delayMs, Runnable {
                val seen = observe()
                // 已经切到别的歌：它停在开头是正常的，不能把它 seek 走
                if (!seen.sameTrack) return@Runnable
                if (QueueResumePolicy.needsReseek(scene, seen.positionMs)) ops.seekTo(scene.positionMs)
                if (QueueResumePolicy.shouldReplay(scene, seen.positionMs, seen.hostPlaying, firstRecheck = index == 0)) {
                    ops.play()
                }
            })
        }
        return true
    }
}
