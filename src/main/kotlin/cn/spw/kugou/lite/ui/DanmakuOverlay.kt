package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.host.DanmakuTimeline
import cn.spw.kugou.lite.host.DanmakuTrack
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.DanmakuApi
import cn.spw.kugou.lite.sidecar.Settings

/** 每条弹幕从右边进到左边出所用的时长（毫秒）。 */
private const val SCROLL_DURATION_MS = 8_000L

/** 可见轨道数（纵向最多 8 行，超出复用）。 */
private const val LANES = 8

/** 一条在屏弹幕：入场帧时刻（纳秒）用于算位移。 */
private class LiveDanmaku(val item: DanmakuApi.DanmakuItem, val bornAtNanos: Long, val lane: Int)

/**
 * 弹幕叠加层（T-F）：在宿主给定的 Box 内从右向左滚动的文字弹幕。
 *
 * ## 为什么自绘而不用 AnimatedContent
 *
 * 弹幕位移随播放位置连续变化，不是状态切换；`androidx.compose.animation` 也不在插件
 * 保证的 compileOnly 依赖树里（见 SaltControls 关于开关不加动画的说明）。所以用
 * `graphicsLayer { translationX }` + [withFrameNanos] 驱动帧时钟，每帧只改一个 `Long`，
 * 重组范围收在叶子节点。
 *
 * ## 条数上限
 *
 * 在屏最多 [DanmakuTimeline.MAX_VISIBLE] 条；入场由 [DanmakuTrack] 按播放位置投递，
 * 密集时高赞优先，超出的直接丢弃。`enabled=false` 或 `items` 为空时不画任何东西、
 * 也不跑帧循环。
 *
 * @param items 已按时间排序的整条时间轴
 * @param positionMs 当前播放位置（毫秒）的读取器；必须是普通 lambda，不要在其中做 IO
 * @param enabled 总开关（Settings.danmakuEnabled + 页面是否可见）
 */
@Composable
fun DanmakuOverlay(
    items: List<DanmakuApi.DanmakuItem>,
    positionMs: () -> Long,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    val position by rememberUpdatedState(positionMs)
    var widthPx by remember { mutableIntStateOf(0) }
    // 帧时钟：每帧自增，驱动所有在屏弹幕的位移重算
    var frame by remember { mutableLongStateOf(0L) }
    val live = remember { mutableStateOf<List<LiveDanmaku>>(emptyList()) }
    val track = remember(items) { DanmakuTrack(items) }

    if (!enabled || items.isEmpty()) {
        // 关闭时把在屏内容清掉：否则重新打开会看到上一轮的残留
        LaunchedEffect(Unit) { live.value = emptyList() }
        return
    }

    // 投递循环：每帧读一次播放位置，交给时间轴决定哪些条目该入场
    LaunchedEffect(items) {
        while (true) {
            withFrameNanos { now ->
                val feed = track.feed(position())
                if (feed.reset) live.value = emptyList()
                val alive = live.value.filter { now - it.bornAtNanos < SCROLL_DURATION_MS * 1_000_000L }
                val room = DanmakuTimeline.MAX_VISIBLE - alive.size
                var lane = alive.size
                val admitted = if (feed.due.isEmpty() || room <= 0) emptyList() else feed.due.take(room)
                val next = alive + admitted.map { LiveDanmaku(it, now, lane++) }
                if (next.size != live.value.size || feed.reset) live.value = next
                frame = now
            }
        }
    }

    Box(modifier.onSizeChanged { widthPx = it.width }) {
        live.value.forEach { d ->
            val progress = (((frame - d.bornAtNanos) / 1_000_000L).toFloat() / SCROLL_DURATION_MS).coerceIn(0f, 1f)
            val x = widthPx - (widthPx + 200f) * progress
            Text3(
                text = d.item.text,
                color = Color.White.copy(alpha = 0.94f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .graphicsLayer { translationX = x; translationY = laneTop(d.lane) }
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.44f))
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
    }
}

/** 第 [lane] 条轨道的纵向偏移（px）。轨道数超过 [LANES] 时循环复用，避免溢出容器。 */
private fun laneTop(lane: Int): Float = ((lane % LANES) * 26).toFloat()

/**
 * MV 弹幕状态控制器（仅用于 MV 播放器与队列拼接墙 MV 舞台，不含歌曲弹幕）。
 */
class MvDanmakuState(
    val items: List<DanmakuApi.DanmakuItem>,
    val specialId: String,
    val loading: Boolean,
    val sending: Boolean,
    val notice: String?,
    val send: (text: String, currentPosMs: Long) -> Unit,
)

/**
 * 拉取并管理当前 MV 的弹幕时间轴与发送状态。
 *
 * 仅在 [enabled] 为 true 且 [mvHash] 非空、[durationMs] > 0 时触发 `/video/barrage` 拉取；
 * 发送走 `/video/barrage/send` 并在成功后立即将新弹幕插入当前时间点，立即可见。
 */
@Composable
fun rememberMvDanmakuState(
    mvHash: String,
    durationMs: Long,
    title: String,
    enabled: Boolean,
): MvDanmakuState {
    var items by remember(mvHash) { mutableStateOf<List<DanmakuApi.DanmakuItem>>(emptyList()) }
    var specialId by remember(mvHash) { mutableStateOf("") }
    var fetched by remember(mvHash) { mutableStateOf(false) }
    var loading by remember(mvHash) { mutableStateOf(false) }
    var sending by remember(mvHash) { mutableStateOf(false) }
    var notice by remember(mvHash) { mutableStateOf<String?>(null) }
    val latestHash by rememberUpdatedState(mvHash)
    val latestTitle by rememberUpdatedState(title)
    val latestSpecialId by rememberUpdatedState(specialId)

    LaunchedEffect(mvHash, durationMs, enabled) {
        if (!enabled || mvHash.isBlank() || durationMs <= 0L || fetched) return@LaunchedEffect
        loading = true
        ApiExec.runScoped(scope = "page:mv-danmaku", onResult = { r ->
            if (latestHash != mvHash) return@runScoped
            loading = false
            fetched = true
            val list = r.getOrNull()
            if (list != null) {
                items = list.items
                specialId = list.specialId
            }
        }) { DanmakuApi.fetchVideo(mvHash, durationMs) }
    }

    val sendFn: (String, Long) -> Unit = { rawText, currentPosMs ->
        val clean = rawText.trim()
        if (clean.isNotEmpty() && latestHash.isNotBlank() && !sending) {
            sending = true
            notice = null
            val targetHash = latestHash
            ApiExec.runInteractive(scope = "user:mv-danmaku", onResult = { r ->
                if (latestHash != targetHash) return@runInteractive
                sending = false
                r.fold(
                    onSuccess = { res ->
                        if (res.ok) {
                            notice = "弹幕已发送"
                            val injected = DanmakuApi.DanmakuItem(
                                timeMs = (currentPosMs + 120L).coerceAtLeast(0L),
                                text = clean,
                                user = "我",
                                likes = 999_999,
                                id = "local-${System.currentTimeMillis()}",
                            )
                            items = (items + injected).sortedBy { it.timeMs }
                        } else {
                            notice = res.message.ifBlank { "发送失败" }
                        }
                    },
                    onFailure = { e ->
                        notice = "发送失败：" + (e.message ?: "")
                    },
                )
            }) { DanmakuApi.sendVideo(targetHash, clean, name = latestTitle, pid = latestSpecialId) }
        }
    }

    return MvDanmakuState(
        items = items,
        specialId = specialId,
        loading = loading,
        sending = sending,
        notice = notice,
        send = sendFn,
    )
}

/**
 * 弹幕输入条：输入框 + 发送按钮，回车也可发送。发送后清空输入。
 *
 * [onSend] 由调用方接到后台任务（`ApiExec.run`），**不要**在这里直接调 API。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DanmakuInputBar(
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = KugouTheme.colors
    var text by remember { mutableStateOf("") }
    val canSend = enabled && text.isNotBlank()
    val submit = submit@{
        val t = text.trim()
        if (t.isEmpty()) return@submit
        onSend(t)
        text = ""
    }
    Row(
        modifier
            .fillMaxWidth()
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(c.subtle)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.weight(1f)) {
            if (text.isEmpty()) Text3("发个弹幕见证名场面…", color = c.faint, maxLines = 1)
            BasicTextField(
                value = text,
                onValueChange = { if (it.length <= DanmakuTimeline.MAX_TEXT_LENGTH) text = it },
                singleLine = true,
                textStyle = TextStyle(color = c.text, fontSize = 14.sp),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                            submit()
                            true
                        } else {
                            false
                        }
                    },
            )
        }
        Text3(
            text = "发送",
            color = if (canSend) c.accent else c.faint,
            maxLines = 1,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(enabled = canSend) { submit() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/**
 * 弹幕宿主（接入补丁用）：把「拉取 + 状态 + 发送」收在一处，页面只需提供数据源。
 *
 * 总开关读 [Settings.danmakuEnabled]（默认关）。拉取与发送都走 `ApiExec.run` 后台 + 状态回传，
 * 绝不在组合期做阻塞 HTTP。
 *
 * @param songHash 当前曲目 hash（空 = 不显示）
 * @param durationMs 曲目时长；非正数不拉取（无法合成时间轴）
 * @param positionMs 播放位置读取器
 * @param title 曲目名（发送时作为 `name` 回传）
 * @param mixsongid 可选；发送时透传给歌曲弹幕池
 * @param showInput 是否显示输入条
 */
@Composable
fun DanmakuHost(
    songHash: String,
    durationMs: Long,
    positionMs: () -> Long,
    title: String,
    mixsongid: String = "",
    showInput: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (!Settings.danmakuEnabled || songHash.isBlank() || durationMs <= 0L) return
    var list by remember(songHash) { mutableStateOf<DanmakuApi.DanmakuList?>(null) }
    var note by remember(songHash) { mutableStateOf<String?>(null) }
    val currentHash by rememberUpdatedState(songHash)

    // 切歌即重拉（remember(songHash) 让状态随之重置）。回调里再核对一次 hash：
    // 切歌后迟到的旧结果不得覆盖新曲。
    LaunchedEffect(songHash) {
        ApiExec.runScoped(scope = "page:danmaku", onResult = { r ->
            if (currentHash == songHash) list = r.getOrNull()
        }) { DanmakuApi.fetchSong(songHash, durationMs) }
    }

    Box(modifier) {
        DanmakuOverlay(items = list?.items.orEmpty(), positionMs = positionMs, enabled = true)
        if (showInput) {
            Column(Modifier.align(Alignment.BottomCenter)) {
                note?.let { Text3(it, color = KugouTheme.colors.muted, maxLines = 2) }
                DanmakuInputBar(onSend = { text ->
                    // 写操作：只发一次，不重试（见 DanmakuApi.sendSong）
                    ApiExec.runInteractive(scope = "user:danmaku", onResult = { r ->
                        note = r.fold(
                            onSuccess = { res -> if (res.ok) "弹幕已发送" else res.message.ifBlank { "发送失败，请稍后重试" } },
                            onFailure = { e -> e.message?.takeIf { it.isNotBlank() }?.let { "发送失败：$it" } ?: "发送失败，请稍后重试" },
                        )
                    }) { DanmakuApi.sendSong(songHash, positionMs(), text, title, mixsongid) }
                })
            }
        }
    }
}

