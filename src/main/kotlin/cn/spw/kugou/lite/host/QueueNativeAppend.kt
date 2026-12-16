package cn.spw.kugou.lite.host

/**
 * 原生追加的两个纯判定：挑哪些歌交给宿主、读回来算不算生效（2026-12-13，四轮）。
 *
 * 怎么发命令见 [HostQueueOps.appendToQueueEnd]，整条路怎么走见 `PlaybackBridge.appendToQueue`。
 *
 * ## 宿主 1.20.0 的字节码事实（`javap` 核对）
 *
 * `PlaybackService.addToPlayNext(模式, 曲目…)` 在协程里调 `playbackQueue.Ϳ(模式, 列表)`：
 *
 * - 队列项按 **id** 认是不是同一首（`playbackQueue$lambda$0`：`a.id == b.id`）；
 * - 与**当前曲目**同 id 的直接丢掉；同一批里同 id 的只留第一个；
 * - 队列里原本就有、id 相同的旧项会被摘掉，挪到插入点（`AtQueueEnd` = 队尾）。
 *
 * 所以交给宿主的只能是「宿主队列里还没有」的那几首，而且不能带当前曲目：交多了不会报错，
 * 只是把用户排好的歌悄悄挪到队尾。宿主什么时候把歌加进去是它自己的事（命令是异步生效的），
 * 所以发出之后要读回核对。
 */
internal object QueueNativeAppend {

    /** 宿主模式枚举里「加到队尾」那个常量的名字。枚举的**字段名**被混淆了，常量名（`Enum.name`）留着。 */
    const val AT_QUEUE_END = "AtQueueEnd"

    /**
     * 发出之后隔多久读回一次宿主队列（相对发出那一刻的毫秒）。
     *
     * 第一次立刻读：宿主快的话不用等。最后一次不超过 600ms —— 宿主是异步生效，但一般一两拍就完；
     * 再久多半是没收进去（比如被远程会话接管、或处于直播模式时它会静默不动），
     * 等下去只会让「退回重建」来得更晚。
     */
    val VERIFY_DELAYS_MS: LongArray = longArrayOf(0L, 150L, 300L, 600L)

    /**
     * 从完整列表里挑出该交给宿主的：宿主队列里还没有的，按列表顺序，去掉当前曲目。
     *
     * @param all 追加后的完整列表里每一首的 id（顺序 = 期望的播放顺序）
     * @param hostIds 此刻宿主队列里每一项的 id（按队列顺序）
     * @param currentId 当前曲目 id
     */
    fun pick(all: List<String>, hostIds: List<String>, currentId: String): List<String> {
        val known = hostIds.toHashSet()
        val out = ArrayList<String>()
        for (id in all) {
            if (id == currentId || id in known) continue
            // 同一批里去重：宿主自己也只留第一个，先对齐，核对时数才对得上
            known.add(id)
            out.add(id)
        }
        return out
    }

    /**
     * 读回一次，判断刚追加的那几首是不是已经进了宿主队列：原队列原样在前，紧跟着就是它们。
     * 后面再跟别的不要紧（紧跟着的下一批、用户自己加的歌）。
     *
     * @param before 追加之前宿主队列的 id
     * @param expected 交给宿主的那几首的 id
     * @param hostNow 此刻读到的宿主队列 id
     */
    fun landed(before: List<String>, expected: List<String>, hostNow: List<String>): Boolean {
        if (expected.isEmpty()) return false
        if (hostNow.size < before.size + expected.size) return false
        return hostNow.subList(0, before.size) == before &&
            hostNow.subList(before.size, before.size + expected.size) == expected
    }
}
