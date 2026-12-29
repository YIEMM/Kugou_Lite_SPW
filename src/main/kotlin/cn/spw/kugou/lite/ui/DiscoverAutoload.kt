package cn.spw.kugou.lite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.DiscoverApi
import cn.spw.kugou.lite.sidecar.Song
import java.util.concurrent.atomic.AtomicBoolean

// ============================================================
// 纯函数（DiscoverAutoloadTest 钉住）
// ============================================================

/** 自动加载触发阈值：最后可见项下标 ≥ size - AUTLOAD_TAIL_THRESHOLD 即触发（规格 1）。 */
internal const val AUTLOAD_TAIL_THRESHOLD = 3

/** footer 几何判定的提前量（px）：footer 在视口底缘下方约 200px（≈ 末尾三行）就先触发。 */
internal const val AUTLOAD_FOOTER_SLACK_PX = 200f

/**
 * 连续无新增多少轮才判流干涸（MD3 maxAttempts=3，kugou_provider.dart:474）。
 * 每轮之间 discoverStaleAdvance 推一格绕开重复窗口再试。
 */
internal const val STALE_ROUNDS_TO_EXHAUST = 3

/**
 * 单首歌的去重键。
 *
 * 与 [DiscoverSession] 的换一批游标、[cn.spw.kugou.lite.sidecar.PersonalFm.Session]
 * 的已听集合同一口径：hash 优先（F38：/home/discover 的 hash 字段是 hash_128），
 * hash 为空退回 album_audio_id（榜单类歌曲没有 hash，只有专辑音频 id）。
 * 两个键都缺 → 返回 null（该条无法标识身份，追加时直接保留，不参与去重）。
 */
internal fun discoverSongKey(song: Song): String? =
    song.hash.trim().ifBlank { song.albumAudioId.trim() }.ifBlank { null }

/**
 * 把一批新推荐**追加**到现有列表尾部，按去重键丢弃重复（规格 2）。
 *
 * 纯函数：不改写 [existing]，返回新列表；原列表的顺序与内容原样保留 ——
 * 列表只在尾部增长、前面元素不动，详情页的滚动位置自然不被打断。
 */
internal fun discoverAppendBatch(existing: List<Song>, batch: List<Song>): List<Song> {
    val seen = HashSet<String>(existing.size * 2)
    existing.forEach { discoverSongKey(it)?.let(seen::add) }
    return buildList {
        addAll(existing)
        batch.forEach { song ->
            val key = discoverSongKey(song)
            if (key == null || seen.add(key)) {
                add(song)
            }
        }
    }
}

/**
 * 滚动接近末尾判定（规格 1：最后可见项 ≥ size - 3）。
 * 防御式：空列表或负下标一律不触发。
 */
internal fun discoverShouldAutoload(size: Int, lastVisibleIndex: Int): Boolean {
    if (size <= 0 || lastVisibleIndex < 0) return false
    return lastVisibleIndex >= size - AUTLOAD_TAIL_THRESHOLD
}

/**
 * footer 几何判定：footer 顶部进入视口（含提前量）即认为「接近末尾」。
 *
 * [footerY] 是 footer 顶部在根坐标系里的 y（onGloballyPositioned 的 positionInRoot），
 * [rootHeightPx] 是视口高度。视口高度非法（0/负，宿主布局异常）时不触发。
 */
internal fun discoverFooterReached(
    footerY: Float,
    rootHeightPx: Int,
    slackPx: Float = AUTLOAD_FOOTER_SLACK_PX,
): Boolean {
    if (rootHeightPx <= 0) return false
    return footerY < rootHeightPx + slackPx
}

/**
 * 自动追加成功后的换一批游标推进（2026-11-29 口径修正）。
 *
 * 按「真正新增数」推进而不是「上游批条数」：部分重复批时旧口径会让游标跑得比
 * 实际消费快（MD3 kugou_provider.dart:522-524 警告的反模式），表现为越刷越深。
 * 新增数 = discoverAppendBatch 合并后实际贴到尾部的条数。
 */
internal fun discoverNextPlayNum(current: Int, existing: List<Song>, batch: List<Song>): Int {
    val added = discoverAppendBatch(existing, batch).size - existing.size
    return DiscoverApi.discoverPlayNumAfter(current, added)
}

/**
 * 整批重复/空批时的「推格」游标推进（MD3 双账本口径，kugou_provider.dart:617-624）。
 *
 * 上游 today_play_num 按「已消费歌曲数」排除旧歌；整批重复说明当前游标落在
 * 已给过的窗口里，原样重发必然再拿同批。推一格绕开该窗口再试：
 * 整批重复时 += batch.size，空批时至少 += 1。
 * 调用方配合 [DiscoverAutoloadController.noteStale] 的 3 轮上限：连续 3 轮无新增才判真干涸。
 */
internal fun discoverStaleAdvance(current: Int, batchSize: Int): Int =
    current + maxOf(1, batchSize)

// ============================================================
// 在途节流状态机（规格 1：同一时刻至多 1 个在途请求）
// ============================================================

/**
 * 持续加载的在途节流与「流已干涸」状态。
 *
 * - [inFlight] 用 [AtomicBoolean] compareAndSet 实现：UI 线程触发与后台回调
 *   之间存在真实竞争，并发 tryBegin 必须恰有一个胜出（有并发测试钉住）。
 * - [exhausted]：整批重复/空批 = 上游不再给新内容，本会话停止自动触发。
 *   不设它，footer 常驻视口会让自动加载变成死循环拉取（每次重组都触发）。
 * - 「↻ 换一批」是独立重拉（F39），走自己的路径；本类只管 append 语义，互不干扰（规格 4）。
 */
class DiscoverAutoloadController {

    /** 在途请求槽：true = 已有一个持续加载请求在飞。 */
    val inFlight = AtomicBoolean(false)

    /** 上游不再有新内容（连续 3 轮无新增），本会话不再自动触发。 */
    @Volatile
    var exhausted: Boolean = false
        private set

    /** 连续无新增轮次（干涸判定：3 轮才判真干涸，见 noteStale）。 */
    @Volatile
    private var staleRounds: Int = 0

    /**
     * 本轮无新增：累计计数，连续 [STALE_ROUNDS_TO_EXHAUST] 轮才置干涸。
     * MD3 口径：整批重复先推格重试，最多 3 轮（kugou_provider.dart:617-624, 474）。
     * @return 置干涸后为 true（调用方据此停止自动触发）
     */
    fun noteStale(): Boolean {
        staleRounds++
        if (staleRounds >= STALE_ROUNDS_TO_EXHAUST) {
            exhausted = true
        }
        return exhausted
    }

    /** 本轮有新增：清零无新增计数并确保未干涸（推格重试后重新拿到新歌的路径）。 */
    fun noteFresh() {
        staleRounds = 0
        exhausted = false
    }

    /** 当前能否发起一次自动追加（不在途且未干涸）。 */
    fun canTrigger(): Boolean = !exhausted && !inFlight.get()

    /** 申请在途槽：恰有一个申请者胜出。 */
    fun tryBegin(): Boolean = inFlight.compareAndSet(false, true)

    /** 释放在途槽（请求结束——无论成败都必须调用，否则永久卡死）。 */
    fun end() {
        inFlight.set(false)
    }

    /** 标记流已干涸；在途槽独立管理，不在此处释放。 */
    fun markExhausted() {
        exhausted = true
    }

    /** 重置（详情页重新进入时调用，与新批次一起重新开始）。 */
    fun reset() {
        exhausted = false
        staleRounds = 0
        inFlight.set(false)
    }
}

// ============================================================
// UI 侧触发逻辑
// ============================================================

/**
 * 刷歌推荐详情页的持续加载触发器（组合期调用）。
 *
 * ## 触发模型
 *
 * 详情页是**整页滚动**（宿主 BasicScreenColumn 的滚动容器，插件拿不到
 * ScrollState 与「最后可见项下标」），所以改用 footer 几何判定：在列表尾部
 * 渲染一个 1px 占位 footer，其顶部进入视口（含提前量）≈ 最后三行可见。
 * onGloballyPositioned 随每次滚动回调，把 footer 的 y 写进 state，
 * [LaunchedEffect] 在值变化时做几何判定 —— 判定本身是纯函数
 * [discoverFooterReached]，可单测，组合体里零算术。
 *
 * ## 请求构造（规格 2 的分页确认结论）
 *
 * 上游 /home/discover **没有 page/offset 游标**，唯一翻页依据是 today_play_num
 * （服务端据此排除已推过的歌，见 DiscoverApi.homeDiscover 文档与 rust home.rs）。
 * 所以推进方式 = 游标加「真正新增数」再取一批（[DiscoverApi.homeDiscoverStrict]，
 * 响应缺失抛错——网络失败不能被误判成流干涸）；取回后按 hash/album_audio_id
 * 去重 append 进 [DiscoverSession.discover] 尾部（不打断滚动位置）。
 * 上游是推荐流不是严格分页，可能回放旧歌 —— 去重兜住；整批重复/空批先推格
 * 重试（[discoverStaleAdvance]），连续 [STALE_ROUNDS_TO_EXHAUST] 轮无新增才判流干涸，
 * 本会话停止自动触发（2026-11-29 修正：旧口径按批条数推进且一次判干涸）。
 *
 * @param enabled 列表非空时才允许触发
 * @param footerY footer 顶部在根坐标系的 y（未量到时传 +∞）
 * @param rootHeightPx 视口高度（用窗口高度近似）
 * @param retryTick 重试计数：失败后用户点「点击重试」时自增，驱动本效果重跑
 */
@Composable
internal fun DiscoverAutoloadTrigger(
    enabled: Boolean,
    footerY: Float,
    rootHeightPx: Int,
    retryTick: Int,
) {
    val controller = DiscoverSession.autoload
    LaunchedEffect(controller, enabled, footerY, rootHeightPx, retryTick) {
        if (!enabled) return@LaunchedEffect
        // 失败后等用户点「点击重试」，不自动重试（规格 3）——否则滚动事件会连环打失败请求
        if (DiscoverSession.autoloadError != null) return@LaunchedEffect
        if (!discoverFooterReached(footerY, rootHeightPx)) return@LaunchedEffect
        if (!controller.canTrigger()) return@LaunchedEffect
        if (!controller.tryBegin()) return@LaunchedEffect
        DiscoverSession.autoloadLoading = true
        DiscoverSession.autoloadError = null
        val playNum = DiscoverSession.playNum
        val staleRounds = DiscoverSession.autoloadStaleRounds
        val handle = ApiExec.runScoped(
            scope = "discover:autoload",
            lane = cn.spw.kugou.lite.sidecar.ApiLane.BACKGROUND,
            onResult = { result ->
            // 无论成败先释放槽位：漏放会让持续加载永久卡死
            controller.end()
            result.fold(
                onSuccess = { batch ->
                    // 会话批次可能已被「换一批」重置/失败（不再是 Success）：不 append，静默结束。
                    // 这一条同时是与 F39 换一批互不干扰的护栏（规格 4）：换一批走 MutableAsyncState.load，
                    // 其间本回调若写回会覆盖新一批 —— 检查 Success 才写，直接绕开该竞争。
                    val existing = (DiscoverSession.discover.value as? Async.Success)?.value
                    if (existing == null) {
                        DiscoverSession.autoloadLoading = false
                        return@fold
                    }
                    val merged = discoverAppendBatch(existing, batch)
                    val added = merged.size - existing.size
                    if (added > 0) {
                        DiscoverSession.discover.value = Async.Success(merged)
                        // 游标按「新增数」推进（2026-11-29 口径修正，见 discoverNextPlayNum）
                        DiscoverSession.playNum = discoverNextPlayNum(playNum, existing, batch)
                        DiscoverSession.autoloadStaleRounds = 0
                        controller.noteFresh()
                        Diag.info(
                            "[discover] 持续加载 → 上游 ${batch.size} 首，新增 $added 首" +
                                "（累计 ${merged.size}，游标 ${DiscoverSession.playNum}）",
                        )
                    } else {
                        // 整批重复/空批：先推格绕开重复窗口重试（MD3 双账本口径），
                        // 连续 3 轮仍无新增才判干涸。旧实现一次定生死（G17 失效根因之一）。
                        DiscoverSession.autoloadStaleRounds = staleRounds + 1
                        DiscoverSession.playNum = discoverStaleAdvance(playNum, batch.size)
                        val exhaustedNow = controller.noteStale()
                        Diag.info("[discover] 持续加载 → 无新歌（上游 ${batch.size} 首全部重复），推格至游标 " + DiscoverSession.playNum + " 重试" +
                            // 注意：if 作为 + 的操作数必须加括号，否则 Kotlin 语法错误（编译期踩坑：裸 if 不行）
                            (if (exhaustedNow) "（连续 " + (staleRounds + 1) + " 轮无新增，本会话停止自动追加）" else ""))
                    }
                    DiscoverSession.autoloadLoading = false
                },
                onFailure = { e ->
                    // R22：失败必须可诊断 —— WARN 日志 + 用户可见「点击重试」，不崩溃不静默
                    DiscoverSession.autoloadLoading = false
                    DiscoverSession.autoloadError = e.message ?: "请求失败"
                    Diag.warn("[discover] 持续加载失败：${e.message}")
                },
            )
        }) {
            try {
                DiscoverApi.homeDiscoverStrict(playNum, DiscoverApi.AUTOLOAD_PAGE_SIZE)
            } catch (e: Throwable) {
                // 若因切页或点歌被主动打断，onResult 会因 stale 被跳过；在此立刻释放槽位避免永久卡死
                if (Thread.currentThread().isInterrupted || e is InterruptedException) {
                    controller.end()
                    DiscoverSession.autoloadLoading = false
                }
                throw e
            }
        }
        // 防止排队阶段尚未开始执行就被打断导致槽位未释放
        if (handle.isCancelled) {
            controller.end()
            DiscoverSession.autoloadLoading = false
        }
    }
}

/**
 * 持续加载的尾部状态行（规格 3）：加载中「正在获取更多推荐…」；
 * 失败「加载失败，点击重试」。流干涸（无更多推荐）不显示任何内容 ——
 * 正常成功，不该打断阅读。
 */
@Composable
internal fun DiscoverAutoloadFooter(onRetry: () -> Unit) {
    when {
        DiscoverSession.autoloadLoading -> {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Text3("正在获取更多推荐…", color = KugouTheme.colors.muted)
            }
        }
        DiscoverSession.autoloadError != null -> {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { onRetry() }
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Text3("加载失败，点击重试", color = KugouTheme.colors.text)
            }
        }
    }
}
