package cn.spw.kugou.lite.host

/**
 * 点歌交接：登记新队列之后、宿主真正换过去之前，按住「被点歌取代的旧曲目」。
 *
 * ## 为什么需要
 *
 * 点歌流程是「取流 → 下载 → 建宿主队列 → 登记新队列」。最后一步登记时，起始曲目
 * 被预先标记成「已处理」（否则监听会在播放开始约 1 秒内把它重做一遍，表现为「卡一下」）。
 * 但宿主换歌是**异步**的：登记之后、宿主真正换过去之前的一两轮轮询，读到的当前曲目
 * 还是被取代的旧曲目。旧曲目恰好也在新登记的队列里时（同一个歌单里换歌；或者接管了
 * 宿主恢复的队列之后第一次点歌），它会被当成「切到了另一首」，走完整条绑定链 ——
 * 暂停、换源、播放：旧歌从头再响一下，随后才换成点的那首。
 *
 * 线上日志里 292 次点歌有 2 次「点歌 X」之后紧跟「检测到切歌：Y」（Y 是旧曲目）。
 *
 * ## 规则
 *
 * 登记新队列时记下「此刻宿主还停在的旧曲目」。宿主换到点选的那首之前，这首旧曲目
 * 一律不动；换过去了，交接结束。旧曲目不在新队列里时本来就是「未知曲目」，用不到
 * 本判定 —— 它只管「旧曲目也在新队列里」这个空档。
 *
 * 状态只是一个不可变的二元组（点选的曲目 → 被取代的曲目），线程间靠一个 volatile 交换。
 */
internal class PickHandover {

    /** 点选的曲目 id → 被它取代、暂时要按住的曲目 id；null = 没有交接。 */
    @Volatile
    private var pending: Pair<String, String>? = null

    /**
     * 登记了一次点歌。
     *
     * @param pickedId 点选的曲目 id
     * @param currentAtPick 登记那一刻宿主的当前曲目 id；null 或空串表示读不到
     */
    fun onPick(pickedId: String, currentAtPick: String?) {
        pending = if (
            !currentAtPick.isNullOrEmpty() &&
            currentAtPick != pickedId &&
            currentAtPick.startsWith(OUR_PREFIX)
        ) {
            pickedId to currentAtPick
        } else {
            null
        }
    }

    /** 这一轮要不要跳过当前曲目（它还在交接空档里）。 */
    fun shouldHold(currentId: String): Boolean {
        val p = pending ?: return false
        if (currentId == p.first) {
            pending = null
            return false
        }
        return currentId == p.second
    }

    fun clear() {
        pending = null
    }

    private companion object {
        const val OUR_PREFIX = "kugou-"
    }
}
