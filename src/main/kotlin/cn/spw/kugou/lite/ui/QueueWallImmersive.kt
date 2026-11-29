package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.Song
import kotlinx.coroutines.delay

/**
 * 拼贴墙 V2 沉浸模式的纯逻辑件（无 Compose 依赖的部分）与全屏沉浸层。
 *
 * 视觉参照用户提供的 SPW-CollageWall 插件（github.com/Inefy-03/SPW-CollageWall）
 * 与 Folia：整面墙里只有当前曲亮着，其余一律压暗；当前曲大卡片带一行
 * 「歌词摘句」（当前播放位置对应的那句词）。
 */

/** 沉浸模式压暗策略。 */
internal object QueueWallDim {
    /** 非当前曲的统一压暗度（Folia lights-out 观感）。 */
    internal const val DIM_ALPHA = 0.55f

    /** 非当前曲压暗：已播段稍暗一点，给「走过」的方向感；范围 [0,1]。 */
    internal fun uniformDim(section: QueueWallSection): Float = when (section) {
        QueueWallSection.Now -> 0f
        QueueWallSection.Played -> DIM_ALPHA
        QueueWallSection.Upcoming -> DIM_ALPHA * 0.92f
    }
}

/**
 * 从增强 LRC 文本里取「当前播放位置对应的一句歌词」。
 *
 * 处理的脏东西（全部来自真机 .lrc 实际内容）：
 * - 头部元数据标签（[by:]/[offset:] 等）跳过；
 * - 逐字歌词的 <mm:ss.t> 标记剥掉（只留文本）；
 * - 「原文/译文」斜杠分隔只取原文（译文时间戳与原文相同，重复展示无意义）；
 * - 多时间戳行 [00:10][00:20]文本 取第一个时间戳。
 *
 * @return 当前句文本；找不到（无时间轴/空文本/位置为 null）返回 null。
 */
internal fun extractLyricSnippet(lrc: String, positionMs: Long?): String? {
    if (positionMs == null) return null
    data class Entry(val atMs: Long, val text: String)
    val entries = mutableListOf<Entry>()
    val timestamp = Regex("^(\\d{1,2}):(\\d{1,2})[.:](\\d{1,3})$")
    for (raw in lrc.lineSequence()) {
        val line = raw.trim()
        if (!line.startsWith("[")) continue
        var i = 0
        var firstMs: Long? = null
        while (i < line.length && line[i] == '[') {
            val close = line.indexOf(']', i)
            if (close < 0) { i = line.length; break }
            val tag = line.substring(i + 1, close).trim()
            i = close + 1
            val m = timestamp.find(tag)
            if (m != null && firstMs == null) {
                val mm = m.groupValues[1].toLong()
                val ss = m.groupValues[2].toLong()
                val frac = m.groupValues[3]
                firstMs = mm * 60_000 + ss * 1_000 + frac.padEnd(3, '0').toLong()
            }
        }
        if (firstMs == null) continue
        var text = line.substring(i).trim()
        if (text.isEmpty()) continue
        text = text.replace(Regex("<[^>]*>"), "").trim()
        text = text.substringBefore('/').trim()
        if (text.isEmpty()) continue
        entries.add(Entry(firstMs, text))
    }
    if (entries.isEmpty()) return null
    entries.sortBy { it.atMs }
    var best: Entry? = null
    for (e in entries) {
        if (e.atMs <= positionMs) best = e else break
    }
    return (best ?: entries.first()).text
}

/** V2 沉浸模式全局标记：拼贴墙瓷砖用它决定压暗策略（见 [QueueWallDim]）。 */
internal val QueueWallImmersive = compositionLocalOf { false }

/**
 * 全屏沉浸层：黑底 + 拼贴墙铺满 + 顶部控制条（退出按钮）。
 *
 * 与参考实现（SPW-CollageWall 的 CollageSurface）的差异说明（为什么不用它那种）：
 * 它通过 WorkshopApi 的 replaceComposable 替换宿主页面组合，需要先做宿主
 * bytecode 结构发现，宿主一升级就可能失效；我们用窗口级 Popup 覆盖 +
 * onDismissRequest 兜底，宿主升级零影响。视觉等价：墙 fillMaxSize、
 * 其余一切被黑色底盖住。
 */
@Composable
internal fun QueueWallImmersiveLayer(
    tiles: List<QueueWallTile>,
    queue: List<Song>,
    currentId: String,
    keyTick: Int,
    onExit: () -> Unit,
) {
    CompositionLocalProvider(QueueWallImmersive provides true) {
        val c = KugouTheme.colors
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0B0D)),
        ) {
            QueueWallGrid(tiles = tiles, queue = queue, currentId = currentId, keyTick = keyTick)

            // 顶部控制条：左上标题 + 右上退出
            Row(
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.foundation.text.BasicText(
                    text = "队列拼贴 · 沉浸模式",
                    style = TextStyle(color = Color.White.copy(alpha = 0.85f), fontSize = 15.sp, fontWeight = FontWeight.Bold),
                )
                Box(Modifier.weight(1f))
                androidx.compose.foundation.text.BasicText(
                    text = "⤢ 退出沉浸",
                    style = TextStyle(color = QueueWallAmber, fontSize = 14.sp),
                    modifier = Modifier
                        .clickable { onExit() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** 当前曲的歌词摘句状态：从当前音频文件的同名 .lrc 读，按播放位置取一句。 */
@Composable
internal fun rememberLyricSnippet(reloadKey: String): String? {
    var snippet by remember(reloadKey) { mutableStateOf<String?>(null) }
    LaunchedEffect(reloadKey) {
        // 500ms 轮询：与 QueueWallProgressBar 同节奏。歌词行只在跨行时变，
        // 同句重复 set 同值不会触发重组（Compose 对 equals 的 state 写入有短路）。
        while (true) {
            val pos = cn.spw.kugou.lite.host.QueueWallProgress.positionAndDuration()?.first
            if (pos == null) {
                snippet = null
            } else {
                val path = TrackWatcher.currentIdentity()?.audioPath
                val lrcFile = path?.let { java.io.File(it.substringBeforeLast('.') + ".lrc") }
                snippet = if (lrcFile != null && lrcFile.isFile) {
                    try { extractLyricSnippet(lrcFile.readText(), pos) } catch (e: Throwable) { null }
                } else null
            }
            delay(500)
        }
    }
    return snippet
}
