package cn.spw.kugou.lite.ui

import java.util.concurrent.ConcurrentHashMap

/**
 * 点歌防抖（真机缺陷 2026-11-28 21:52 案的 D3 方向）。
 *
 * ## 为什么需要
 *
 * 真机日志（21:52:36.058 与 .188）：同一次点击被 Compose 重组触发两次回调，
 * 两条完整流水线并发跑：重复取流（同一首歌两次「取流成功」）、重复下载
 * 24MB、并发收尾互相删文件（见 AudioCache.finalizeDownload 的注释）、
 * 重复建队（.303 与 .343 两条「已建立播放队列」）。组件层无法可靠根治
 * 重组重复回调，所以在这里做**幂等**：同一（队列签名, 下标）在窗口期内
 * 只放行一次，后来的重复调用直接忽略。
 *
 * 窗口取 2 秒：覆盖 Compose 重组的重复回调（毫秒级），又不会拦住用户的
 * 真实二次点击（人对同一首歌的重复操作间隔远大于 2 秒；真想重播等过窗
 * 再点即可）。
 */
object PickGuard {

    /** 防抖窗口（毫秒）。 */
    const val WINDOW_MS = 2_000L

    private val lastAccepted = ConcurrentHashMap<String, Long>()

    /**
     * 判断这次点歌是否放行。
     *
     * @param key 队列签名 + 下标（如 "hash1,hash2,...:3"）；签名不同即不同歌单
     * @param nowMs 当前时间（可注入，测试用）
     * @return true = 放行；false = 窗口内的重复点击，忽略
     */
    fun shouldProceed(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (key.isBlank()) return true
        while (true) {
            val prev = lastAccepted[key] ?: return tryAccept(key, nowMs, -1L)
            if (nowMs - prev >= WINDOW_MS) {
                // 过窗：尝试覆盖；CAS 失败说明并发线程刚写入，重读再判
                if (lastAccepted.replace(key, prev, nowMs)) return true
            } else return false
        }
    }

    private fun tryAccept(key: String, nowMs: Long, expect: Long): Boolean {
        // putIfAbsent（无旧值）或 replace（CAS）双路径
        return if (expect == -1L) {
            lastAccepted.putIfAbsent(key, nowMs) == null
        } else {
            lastAccepted.replace(key, expect, nowMs)
        }
    }
}
