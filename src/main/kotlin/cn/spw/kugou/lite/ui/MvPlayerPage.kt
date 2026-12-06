package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.mv.MvPlayerEngine
import cn.spw.kugou.lite.sidecar.MvApi
import cn.spw.kugou.lite.sidecar.MvInfo
import cn.spw.kugou.lite.sidecar.MvLoad
import cn.spw.kugou.lite.sidecar.Song
import dev.gaboron.spwmedia.compose.MediaSurface
import dev.gaboron.spwmedia.protocol.PlayerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * MV 播放页 —— 插件内的大画面 + 控制条。
 *
 * ## 交互决定（来自确认卡）
 *
 * - 入口：歌曲行右键「播放 MV」，没有 MV 的歌不出现该项；
 * - 画面：本页内渲染，不弹独立窗口；
 * - 音频：进入本页暂停主播放器，**离开时若进来前在播则自动恢复**；
 * - 范围：播放/暂停、拖动、音量、全屏、清晰度切换。
 *
 * ## 生命周期与顺序
 *
 * 进入：暂停宿主 → 后台查 MV → 连 Runtime → 打开播放器 → 取帧。
 * 退出：先拆显示组件（DisposableEffect 触发）→ 关帧视图 → 关播放器 →
 * 关 Runtime → 恢复宿主播放。
 *
 * 顺序不能乱：SharedBuffer 是产帧会话的 mmap 视图，比会话晚关会悬空；
 * 而「恢复宿主播放」必须在 MV 彻底放手之后，否则两个声音会叠一下。
 */
@Composable
internal fun MvPlayerPage(song: Song) {
    val c = KugouTheme.colors

    // 引擎在组合期创建一次，跨重组复用（连接 Runtime 是重操作）。
    val engine = remember(song.hash) { MvPlayerEngine() }

    var state by remember(song.hash) { mutableStateOf<MvLoad?>(null) }
    var engineStatus by remember(song.hash) { mutableStateOf(MvPlayerEngine.Status.Idle) }
    var qualityIndex by remember(song.hash) { mutableStateOf(0) }
    var fullscreen by remember(song.hash) { mutableStateOf(false) }
    var volume by remember(song.hash) { mutableStateOf(100.0) }
    var playerState by remember(song.hash) { mutableStateOf<PlayerState?>(null) }
    var wasPlayingBefore by remember(song.hash) { mutableStateOf(false) }

    // ---- 进入：暂停宿主，记录进来前是否在播 ----
    LaunchedEffect(song.hash) {
        wasPlayingBefore = PlaybackBridge.isHostPlaying() == true
        if (wasPlayingBefore) {
            PlaybackBridge.pauseForMv()
        } else {
            Diag.info("MvPlayer", "进入 MV 时主播放器未在播放，退出后不恢复")
        }
    }

    // ---- 退出：彻底放手后再恢复宿主 ----
    DisposableEffect(song.hash) {
        onDispose {
            runCatching { engine.shutdown() }
            if (wasPlayingBefore) {
                runCatching { PlaybackBridge.resumeAfterMv() }
            }
            Diag.info("MvPlayer", "已离开 MV 页（进来前在播=$wasPlayingBefore）")
        }
    }

    // ---- 加载：查地址（后台）→ 连 Runtime（后台）→ 打开 ----
    LaunchedEffect(song.hash, qualityIndex) {
        state = null
        engineStatus = MvPlayerEngine.Status.Connecting
        val result = withContext(Dispatchers.IO) { MvApi.load(song, qualityIndex) }
        state = result
        if (result is MvLoad.Ready) {
            val ok = withContext(Dispatchers.IO) { engine.open(result.urls.first()) }
            engineStatus = engine.status
            if (!ok) {
                engineStatus = engine.status
                Diag.warn("MvPlayer", "打开 MV 失败：${engine.lastError}")
            }
        } else {
            // 没拿到 MV 就不必连 Runtime，省掉一次无谓的原生初始化
            engineStatus = MvPlayerEngine.Status.Idle
        }
    }

    // ---- 状态轮询：进度/时长只从 state() 取，SDK 的事件流另有用途 ----
    LaunchedEffect(song.hash, engineStatus) {
        while (engineStatus == MvPlayerEngine.Status.Ready) {
            playerState = engine.state()
            delay(500)
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = if (fullscreen) 0.dp else 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- 画面 ----
        val frames = engine.frames
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(if (fullscreen) 0.dp else 8.dp))
                .background(androidx.compose.ui.graphics.Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            when {
                frames != null -> MediaSurface(frames, Modifier.fillMaxSize())
                state is MvLoad.NoMv -> MvHint("这首歌没有 MV", c.muted)
                state is MvLoad.Failed -> MvHint((state as MvLoad.Failed).reason, c.muted)
                engineStatus == MvPlayerEngine.Status.RuntimeMissing ->
                    MvHint("需要先安装并启用「SPW Media Runtime」插件", c.muted)
                engineStatus == MvPlayerEngine.Status.PlaybackUnavailable ->
                    MvHint("媒体运行时未提供播放能力", c.muted)
                else -> MvHint("正在加载 MV…", c.faint)
            }
        }

        // ---- 进度条 + 时间 ----
        val ps = playerState
        val duration = ps?.durationSeconds ?: 0.0
        val position = ps?.positionSeconds ?: 0.0
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text3(formatClock(position), color = c.muted)
            // 自绘进度条：拖动直接 seek。用 Box + clickable 做「点击跳转」，
            // 拖动交给同一条 pointerInput（见下方 MvProgressBar）。
            MvProgressBar(
                position = position,
                duration = duration,
                modifier = Modifier.weight(1f),
                onSeek = { target -> engine.seek(target) },
            )
            Text3(formatClock(duration), color = c.muted)
        }

        // ---- 控制条 ----
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val paused = ps?.paused == true
            MvTextButton(if (paused) "▶ 播放" else "⏸ 暂停", c.text) {
                if (paused) engine.play() else engine.pause()
            }

            // 音量：MV 有独立音轨，宿主音量控制不到它
            MvTextButton("音量 ${volume.toInt()}%", c.text) {
                volume = if (volume >= 100.0) 50.0 else (volume + 25.0).coerceAtMost(100.0)
                engine.setVolume(volume)
            }

            // 清晰度：只在有多档时显示
            val info = (state as? MvLoad.Ready)?.info
            if (info != null && info.sources.size > 1) {
                QualityChip(info, qualityIndex, c) { idx -> qualityIndex = idx }
            }

            Spacer(Modifier.weight(1f))
            MvTextButton(if (fullscreen) "退出全屏" else "全屏", c.text) { fullscreen = !fullscreen }
        }

        // ---- 标题 ----
        val title = (state as? MvLoad.Ready)?.detail?.title ?: "${song.title} MV"
        Text3(title, color = c.text)
        Text3(song.singer, color = c.muted)
    }
}

/** 单行提示（黑底画面上的居中文字）。 */
@Composable
private fun MvHint(text: String, color: androidx.compose.ui.graphics.Color) {
    Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text3(text, color = color)
    }
}

/** 可点文本按钮（复用行内小按钮的观感）。 */
@Composable
private fun MvTextButton(label: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text3(label, color = color)
    }
}

/** 清晰度切换：横排小标签。 */
@Composable
private fun QualityChip(
    info: MvInfo,
    selected: Int,
    c: KugouColors,
    onSelect: (Int) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        info.sources.forEachIndexed { idx, source ->
            val active = idx == selected
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (active) c.selectedBackground else c.subtle)
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text3(source.label, color = if (active) c.text else c.muted)
            }
        }
    }
}

/**
 * 进度条：点击任意位置跳转，按住拖动实时跟随。
 *
 * 没有用 Slider：宿主主题里没有滑块的现成样式，自绘一条 4dp 的轨道
 * 与播放栏观感一致，且拖动时的 seek 语义完全可控（拖动中不每帧发 seek，
 * 松手才发，避免把 libmpv 的 seek 队列打满）。
 */
@Composable
private fun MvProgressBar(
    position: Double,
    duration: Double,
    modifier: Modifier = Modifier,
    onSeek: (Double) -> Unit,
) {
    val c = KugouTheme.colors
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val fraction = dragFraction ?: if (duration > 0) (position / duration).toFloat().coerceIn(0f, 1f) else 0f

    Box(
        modifier
            .height(18.dp)
            .pointerFraction(
                onChange = { f -> dragFraction = f },
                onCommit = { f ->
                    dragFraction = null
                    if (duration > 0) onSeek(f.toDouble() * duration)
                },
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(c.subtle),
        )
        Box(
            Modifier
                .fillMaxWidth(fraction)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(c.accent),
        )
    }
}

/**
 * 把一条进度轨的手势折成 0..1 的分数。
 *
 * - 按下即定位并开始拖动（onChange）；
 * - 拖动中持续回调（onChange），但**不**发 seek；
 * - 松手才 onCommit —— libmpv 的 seek 是排队命令，每帧发一次会把队列打满，
 *   表现为松手后还在自己跳。
 */
private fun Modifier.pointerFraction(
    onChange: (Float) -> Unit,
    onCommit: (Float) -> Unit,
): Modifier = this.pointerInput(Unit) {
    fun fractionAt(x: Float): Float = (x / size.width.toFloat()).coerceIn(0f, 1f)

    // 手工跟踪按下 → 拖动 → 抬起：点一下也要能 seek（很多用户只会点进度条），
    // 而拖动中的每一帧只更新视觉位置、不向 libmpv 发 seek。
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var last = fractionAt(down.position.x)
        onChange(last)

        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            last = fractionAt(change.position.x)
            onChange(last)
            change.consume()
            if (!change.pressed) break
        }
        onCommit(last)
    }
}

/** 秒 → mm:ss（超过一小时显示 h:mm:ss）。 */
internal fun formatClock(seconds: Double): String {
    if (seconds.isNaN() || seconds <= 0.0) return "00:00"
    val total = seconds.toLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%02d:%02d".format(m, s)
    }
}
