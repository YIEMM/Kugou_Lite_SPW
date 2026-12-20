package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.DanmakuApi.DanmakuItem

/**
 * 弹幕时间轴的纯逻辑（T-F）：过滤、可见窗口、限流、分桶投递。
 *
 * 只借鉴 MD3 `lib/core/danmaku/` 的**逻辑**（`danmaku_parser` / `danmaku_buckets` /
 * `barrage_spread` / `danmaku_clock`），用 Kotlin 重写；不移植任何 Flutter 渲染层。
 * 这里没有 Android / Compose / 宿主依赖，全部可单测。
 */
object DanmakuTimeline {

    /** 同屏条数上限（简报给定）。 */
    const val MAX_VISIBLE: Int = 20

    /** 单条弹幕最大字符数；超长直接丢弃（一条长文会把整条轨道占满）。 */
    const val MAX_TEXT_LENGTH: Int = 100

    /** 桶粒度（MD3 `DanmakuBuckets.bucketMs`）：肉眼不可分辨，且限制单桶容量。 */
    const val BUCKET_MS: Long = 100L

    /** 位置回退容差：宿主上报的播放位置有亚秒级抖动，容差内视为抖动而不是 seek。 */
    const val BACKWARD_TOLERANCE_MS: Long = 800L

    /** 前进超过这个阈值判定为向前 seek，刻度直接跳过去、不补投。 */
    const val JUMP_THRESHOLD_MS: Long = 2_000L

    /**
     * 过滤 + 归一：裁剪首尾空白、压成单行，丢弃空文本与超长文本。
     *
     * 不改顺序、不做条数限制 —— 这是 [visibleAt] 的职责。返回新列表，入参不动。
     */
    fun sanitize(items: List<DanmakuItem>): List<DanmakuItem> =
        items.mapNotNull { item ->
            // 换行 / 制表等控制字符压成空格：弹幕是单行滚动文字，夹换行会把一行撑成多行
            val text = item.text.replace(Regex("[\\x00-\\x1F\\x7F]"), " ").trim()
            when {
                text.isEmpty() -> null
                text.length > MAX_TEXT_LENGTH -> null
                text == item.text -> item
                else -> item.copy(text = text)
            }
        }

    /**
     * 在 `positionMs` 这一刻、向后看 `windowMs` 的窗口内应当出现的弹幕。
     *
     * - 区间**左闭右闭** `[positionMs, positionMs + windowMs]`；
     * - `windowMs < 0` 视为关闭；`windowMs == 0` 退化为单点；
     * - 先过 [sanitize]，超过 [MAX_VISIBLE] 时按点赞数降采样（保留高赞，次级键按时间早者优先），
     *   结果始终按时间升序。
     */
    fun visibleAt(items: List<DanmakuItem>, positionMs: Long, windowMs: Long): List<DanmakuItem> {
        if (windowMs < 0L || items.isEmpty()) return emptyList()
        // 防溢出：position + window 不能绕回负数
        val end = if (positionMs > Long.MAX_VALUE - windowMs) Long.MAX_VALUE else positionMs + windowMs
        val inWindow = sanitize(items).filter { it.timeMs in positionMs..end }
        if (inWindow.size <= MAX_VISIBLE) return inWindow.sortedBy { it.timeMs }
        val kept = inWindow
            .sortedWith(compareByDescending<DanmakuItem> { it.likes }.thenBy { it.timeMs }.thenBy { it.id })
            .take(MAX_VISIBLE)
        return kept.sortedBy { it.timeMs }
    }
}

/**
 * 分桶时间轴：把整条时间轴按 [DanmakuTimeline.BUCKET_MS] 分桶，`feed(position)` 只遍历
 * 「上次刻度 → 当前」之间的桶，投递窗口内的弹幕并保证**每条只投一次**。
 *
 * 移植 MD3 `DanmakuBuckets.feed` 的判定（本项目没有播放器 seek 回调，靠位置自身的跳变兜底）：
 * - 首次调用：不补投历史弹幕，只把刻度定位到当前位置；
 * - 回退在 [DanmakuTimeline.BACKWARD_TOLERANCE_MS] 内：视为上报抖动，不清屏也不重复投递；
 * - 回退超过容差：判定为向后 seek，返回 `reset=true`（调用方清屏），刻度重置；
 * - 前进超过 [DanmakuTimeline.JUMP_THRESHOLD_MS]：判定为向前 seek，刻度跳过去，不补投。
 */
class DanmakuTrack(items: List<DanmakuItem>) {

    /** 一次 feed 的产出：[due] 是本次要投递的弹幕（按时间升序），[reset] 为 true 时调用方先清屏。 */
    class Feed(val due: List<DanmakuItem>, val reset: Boolean)

    private val buckets: Map<Long, List<DanmakuItem>> =
        DanmakuTimeline.sanitize(items).groupBy { (it.timeMs.coerceAtLeast(0L)) / DanmakuTimeline.BUCKET_MS }

    private var nextMs = 0L
    private var lastPosMs = 0L
    private var started = false

    fun feed(positionMs: Long): Feed {
        val pos = positionMs.coerceAtLeast(0L)
        if (!started) {
            started = true
            lastPosMs = pos
            nextMs = pos
            return Feed(emptyList(), false)
        }
        if (pos < lastPosMs) {
            val drift = lastPosMs - pos
            if (drift <= DanmakuTimeline.BACKWARD_TOLERANCE_MS) {
                // 上报抖动：只回落「上次位置」，不动投递刻度
                lastPosMs = pos
                return Feed(emptyList(), false)
            }
            lastPosMs = pos
            nextMs = pos
            return Feed(emptyList(), true)
        }
        if (pos - lastPosMs > DanmakuTimeline.JUMP_THRESHOLD_MS) {
            lastPosMs = pos
            nextMs = pos
            return Feed(emptyList(), false)
        }
        val due = ArrayList<DanmakuItem>()
        if (pos >= nextMs) {
            val startBucket = nextMs / DanmakuTimeline.BUCKET_MS
            val endBucket = pos / DanmakuTimeline.BUCKET_MS
            for (b in startBucket..endBucket) {
                buckets[b]?.forEach { e ->
                    if (e.timeMs in nextMs..pos) due += e
                }
            }
        }
        lastPosMs = pos
        nextMs = pos + 1L
        return Feed(due.sortedBy { it.timeMs }, false)
    }

    /** 回到未开始状态（换歌 / 重建 overlay 时用）。 */
    fun reset() {
        nextMs = 0L
        lastPosMs = 0L
        started = false
    }
}
