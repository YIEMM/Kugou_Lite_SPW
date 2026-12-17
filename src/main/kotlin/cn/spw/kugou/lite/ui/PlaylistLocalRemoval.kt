package cn.spw.kugou.lite.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 「我的歌单」的本地剔除名单（2026-12-12，交接文档三轮 N4）。
 *
 * ## 为什么要这份名单
 *
 * 删除成功后先把这一项从界面上拿掉：服务端读缓存有 3–8 秒延迟，马上重拉会把它又拉回来。
 *
 * ## 为什么要解除
 *
 * 这份名单以前**从不清空**：删除其实没在服务端生效（或回读确认超时）时，这个歌单在本次打开期间
 * 再也不会出现 —— 用户以为删掉了，重开页面它又回来了，想再删一次都找不到。
 *
 * 规则：删除确认之后触发的那次重拉**拿到结果了**，就以服务端为准，名单清空。
 * 结果还没到之前保持剔除（刚删的歌不会闪回来）；别的时候拿到的结果不动名单。
 *
 * ## 为什么只解除「回读确认已经结束」的（2026-12-13）
 *
 * 名单里可能还有别的歌单的回读确认线程在跑，它们自己的那次重拉还没发出去。旧规则见到结果
 * 就清空整份名单：连续删除 A、B 时 A 的确认先结束，重拉一回来 B 就被放出来 —— 而服务端读缓存
 * 还没更新，B 从界面上闪回来，直到 B 自己的确认结束才再次消失。A 的重拉失败后用户点「重试」
 * 拿到结果，也是同一条路。
 *
 * 所以只解除确认已经结束的；还在确认中的继续剔除，等它们自己的那次重拉。
 *
 * @param current 现在的剔除名单
 * @param freshResultArrived 刚拿到一份重拉结果
 * @param unhideOnFresh 这份结果是「删除确认之后触发的那次重拉」拿回来的
 * @param awaitingVerify 回读确认线程还在跑的 listid：这些不解除（不在 [current] 里的不会被加进来）
 */
internal fun locallyRemovedAfterReload(
    current: Set<String>,
    freshResultArrived: Boolean,
    unhideOnFresh: Boolean,
    awaitingVerify: Set<String> = emptySet(),
): Set<String> = if (freshResultArrived && unhideOnFresh) current.intersect(awaitingVerify) else current

/**
 * 进程级「本地剔除歌单」状态（2026-12-17，A4）。
 *
 * 旧实现在 [PlaylistPage] 里用 remember 保存 locallyRemoved / awaitingVerify：退出页面再进来
 * （约 10 秒确认期尚未结束）新组合拿到的就是空名单，服务端读缓存里还没删掉的歌单会闪回来。
 * 现在名单与确认中集合放在单例里：页面重建沿用同一份；所有读改写走同一把锁，
 * 删除回包（线程池）/ 确认线程 / 重拉回调（主线程）并发时不会发生丢更新的理论竞态。
 */
internal object PlaylistLocalRemovalStore {
    private val lock = Any()

    /** 删除已受理、尚未由确认后的重拉解除的 listid；Compose 状态，页面直接读取触发重组。 */
    var locallyRemoved by mutableStateOf(setOf<String>())
        private set

    /** 是否有一次「删除确认之后触发的重拉」正在路上（下次拿到结果时解除确认已结束的）。 */
    var unhideOnFresh by mutableStateOf(false)
        private set

    /** 回读确认线程还在跑的 listid（只在锁内读写）。 */
    private val awaitingVerify = HashSet<String>()

    @Synchronized fun markRemoved(id: String) {
        awaitingVerify.add(id)
        locallyRemoved = locallyRemoved + id
    }

    @Synchronized fun finishVerify(id: String) {
        awaitingVerify.remove(id)
    }

    @Synchronized fun requestUnhideOnFresh() {
        unhideOnFresh = true
    }

    /** 新结果到了：只有「删除确认之后触发的重拉」才解除已结束确认的剔除项；仍在确认中的保留。 */
    @Synchronized fun onFreshResult() {
        locallyRemoved = locallyRemovedAfterReload(
            locallyRemoved, freshResultArrived = true, unhideOnFresh = unhideOnFresh, awaitingVerify = awaitingVerify.toSet(),
        )
        unhideOnFresh = false
    }

    /** 仅测试用：避免单测之间互相污染。 */
    @Synchronized fun resetForTest() {
        locallyRemoved = emptySet()
        unhideOnFresh = false
        awaitingVerify.clear()
    }
}
