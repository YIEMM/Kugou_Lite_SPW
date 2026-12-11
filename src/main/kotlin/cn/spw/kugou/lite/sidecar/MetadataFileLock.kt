package cn.spw.kugou.lite.sidecar

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 「写同一个文件的元数据」的每文件一把锁。
 *
 * ## 为什么需要
 *
 * 用户 2026-12-05 13:54 报「夏空不能播放」。切到一首正被后台补齐线程下载的 FLAC 时，
 * 下载落盘后会有好几个线程同时去给**同一个文件**写元数据：下载持有者、等待方
 * （`awaitPeerDownload` 返回后同样调 `AudioCache.ensureMetadata`）、预载线程。
 * 它们各写各的，谁也不知道别人正在改这个文件 —— `FlacTagWriter.writeTags` 共用固定
 * 临时名、改名失败还删目标，结果把刚下好的完好的文件删掉了。
 *
 * ## 锁的粒度与顺序
 *
 * - 一条绝对路径一把锁，不同文件互不等待。条目只在播放过的曲目上创建，数量有限。
 * - 锁必须在**幂等判定之前**拿到：后来的线程等先到的写完，再重新读文件，看到的是
 *   写完后的状态，自然判定「不用再写」。
 * - 可重入（`synchronized`）：[AudioCache.ensureMetadata] 在外层持锁，里面调到的
 *   `FlacTagWriter.writeTags` / `Id3CoverWriter.writeCover` 再拿同一把锁不会把自己锁死。
 * - 文件锁在外、`AudioCache` 的 `.lrc` 写入锁在内。`.lrc` 那把锁的临界区里不再去拿
 *   任何文件锁，所以不会反着来，没有死锁的可能。
 */
internal object MetadataFileLock {

    private val locks = ConcurrentHashMap<String, Any>()

    /** 持有 [file] 的锁执行 [block]。 */
    inline fun <T> withLock(file: File, block: () -> T): T = synchronized(forFile(file)) { block() }

    /** [file] 对应的锁对象；同一条绝对路径永远是同一个。 */
    fun forFile(file: File): Any = locks.computeIfAbsent(file.absolutePath) { Any() }
}
