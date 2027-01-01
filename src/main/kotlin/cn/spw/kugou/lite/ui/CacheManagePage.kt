@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.CacheEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 缓存管理页（极速冷启动 + LazyColumn 全量虚拟化）：
 * - 首帧 0ms 直出：直接复用 [AudioCache.peekCachedEntries] 启动预热 / 设置页共享快照；
 * - 后台同步刷新走 [Dispatchers.IO] + 单次 NIO 目录流，绕开 ApiExec 网络队列；
 * - 列表改为独立 [LazyColumn] 虚拟化渲染，上千首缓存全量立即可滚、零「展开更多」等待、零 UI 线程磁盘 stat。
 */
@Composable
fun CacheManagePage(onBack: () -> Unit = { PageNav.backHome() }) {
    val c = KugouTheme.colors
    val scope = rememberCoroutineScope()
    val initialCached = remember { AudioCache.peekCachedEntries() }
    var entries by remember { mutableStateOf(initialCached) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    var pendingDelete by remember { mutableStateOf<CacheEntry?>(null) }
    var confirmClearAll by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var activeExt by remember { mutableStateOf("全部") }
    var sortBySize by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        confirmClearAll = false
        pendingDelete = null
        loadError = null
        val force = reload > 0
        runCatching {
            withContext(Dispatchers.IO) {
                AudioCache.entriesFast(forceRefresh = force)
            }
        }.onSuccess { fresh ->
            entries = fresh
        }.onFailure { err ->
            if (entries == null) {
                loadError = err.message ?: "扫描失败"
            }
        }
    }

    val list = entries
    val total = remember(list) { list?.sumOf { it.totalBytes } ?: 0L }
    val extGroups = remember(list) {
        list.orEmpty()
            .groupBy { it.ext.uppercase(Locale.ROOT).ifBlank { "OTHER" } }
            .entries
            .sortedByDescending { (_, group) -> group.sumOf { it.totalBytes } }
    }
    val availableExts = remember(extGroups) { listOf("全部") + extGroups.map { it.key } }
    if (activeExt !in availableExts) activeExt = "全部"

    val filtered: List<CacheEntry> = remember(list, query, activeExt, sortBySize) {
        val src = list
        if (src == null) {
            emptyList()
        } else {
            val q = query.trim().lowercase(Locale.ROOT)
            // 默认未筛选且按时间排序时直接复用后台已排好的列表（O(1) 零拷贝）
            if (q.isEmpty() && activeExt == "全部" && !sortBySize) {
                src
            } else {
                src.asSequence()
                    .filter { e ->
                        activeExt == "全部" || e.ext.uppercase(Locale.ROOT) == activeExt
                    }
                    .filter { e ->
                        q.isEmpty() ||
                            cacheLabel(e).lowercase(Locale.ROOT).contains(q) ||
                            e.ext.lowercase(Locale.ROOT).contains(q)
                    }
                    .let { seq ->
                        if (sortBySize) seq.sortedByDescending { it.totalBytes }
                        else seq.sortedByDescending { it.lastModifiedMs }
                    }
                    .toList()
            }
        }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 980.dp),
        ) {
            // 顶部导航栏：宿主原生返回键 + 标题
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SaltBackButton(onClick = onBack)
                BasicText(
                    text = "缓存管理",
                    style = TextStyle(
                        color = c.text,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 88.dp),
            ) {
                if (notice != null) {
                    item(key = "notice") {
                        val msg = notice.orEmpty()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 12.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.accent.copy(alpha = if (c.isDark) 0.14f else 0.09f))
                                .border(1.dp, c.accent.copy(alpha = 0.28f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            BasicText(
                                text = msg,
                                style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                modifier = Modifier.weight(1f),
                            )
                            BasicText(
                                text = "关闭",
                                style = TextStyle(color = c.muted, fontSize = 12.sp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { notice = null }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                when {
                    list == null && loadError != null -> {
                        item(key = "error") {
                            SaltCard(Modifier.fillMaxWidth()) {
                                StateHint("扫描失败：$loadError") {
                                    Text3("点击重试", color = c.text, modifier = Modifier.clickable { reload++ })
                                }
                            }
                        }
                    }

                    list == null -> {
                        item(key = "loading") {
                            SaltCard(Modifier.fillMaxWidth()) { StateHint("正在扫描本地缓存…") }
                        }
                    }

                    else -> {
                        // 1) 存储概览 Hero 卡片
                        item(key = "hero") {
                            SaltCard(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            Brush.horizontalGradient(
                                                listOf(
                                                    c.accent.copy(alpha = if (c.isDark) 0.13f else 0.07f),
                                                    Color.Transparent,
                                                ),
                                            ),
                                        )
                                        .padding(horizontal = 18.dp, vertical = 16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            BasicText(
                                                text = "本地音频缓存",
                                                style = TextStyle(color = c.muted, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                            )
                                            Row(
                                                verticalAlignment = Alignment.Bottom,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                modifier = Modifier.padding(top = 4.dp),
                                            ) {
                                                BasicText(
                                                    text = formatCacheSize(total),
                                                    style = TextStyle(color = c.text, fontSize = 24.sp, fontWeight = FontWeight.Bold),
                                                )
                                                BasicText(
                                                    text = "${list.size} 首曲目 · 删除单曲会同步删除歌词",
                                                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                                                    modifier = Modifier.padding(bottom = 3.dp),
                                                )
                                            }
                                        }
                                        if (list.isNotEmpty()) {
                                            val clearBg = if (confirmClearAll) c.danger else c.danger.copy(alpha = 0.13f)
                                            val clearFg = if (confirmClearAll) Color.White else c.danger
                                            Row(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(clearBg)
                                                    .border(1.dp, c.danger.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                                                    .clickable(enabled = !busy) {
                                                        if (!confirmClearAll) {
                                                            confirmClearAll = true
                                                        } else {
                                                            confirmClearAll = false
                                                            busy = true
                                                            scope.launch {
                                                                val res = runCatching {
                                                                    withContext(Dispatchers.IO) {
                                                                        AudioCache.clear()
                                                                    }
                                                                }
                                                                busy = false
                                                                res.onSuccess {
                                                                    SettingsCacheSnapshot.invalidate()
                                                                    entries = emptyList()
                                                                    notice = "已清空全部音频与歌词缓存"
                                                                }.onFailure { e ->
                                                                    notice = e.message?.takeIf { it.isNotBlank() }?.let { "清理失败：$it" } ?: "清理失败，请稍后重试"
                                                                }
                                                            }
                                                        }
                                                    }
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                KugouIcon(GameIcons.Trash, size = 14.dp, tint = clearFg)
                                                BasicText(
                                                    text = when {
                                                        busy -> "清理中…"
                                                        confirmClearAll -> "清空 ${list.size} 首"
                                                        else -> "清空全部"
                                                    },
                                                    style = TextStyle(
                                                        color = clearFg,
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                    ),
                                                )
                                            }
                                        }
                                    }

                                    // 格式容量占比条
                                    if (total > 0L && extGroups.isNotEmpty()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(8.dp)
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(c.subtle),
                                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                extGroups.forEachIndexed { idx, (_, group) ->
                                                    val bytes = group.sumOf { it.totalBytes }
                                                    val weight = (bytes.toFloat() / total.toFloat()).coerceAtLeast(0.03f)
                                                    Box(
                                                        modifier = Modifier
                                                            .weight(weight)
                                                            .height(8.dp)
                                                            .background(cacheFormatColor(idx, c)),
                                                    )
                                                }
                                            }
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                extGroups.forEachIndexed { idx, (ext, group) ->
                                                    val bytes = group.sumOf { it.totalBytes }
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .size(7.dp)
                                                                .clip(CircleShape)
                                                                .background(cacheFormatColor(idx, c)),
                                                        )
                                                        BasicText(
                                                            text = "$ext ${group.size} 首 · ${formatCacheSize(bytes)}",
                                                            style = TextStyle(color = c.muted, fontSize = 11.sp),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (list.isEmpty()) {
                            item(key = "empty") {
                                SaltCard(Modifier.fillMaxWidth()) {
                                    StateHint("缓存为空：播放过的歌曲会自动缓存到本地以便离线流畅续播")
                                }
                            }
                        } else {
                            // 2) 搜索、排序与格式筛选栏
                            item(key = "controls") {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        AppleInlineSearchBox(
                                            query = query,
                                            onQueryChange = { query = it },
                                            placeholder = "筛选曲名、歌手或格式…",
                                            modifier = Modifier.weight(1f),
                                        )
                                        AppleSegmentedPills(
                                            tabs = listOf("最新优先", "体积最大"),
                                            selected = if (sortBySize) 1 else 0,
                                            onSelect = { sortBySize = it == 1 },
                                        )
                                    }

                                    if (availableExts.size > 2) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            availableExts.forEach { ext ->
                                                val selected = activeExt == ext
                                                val shape = RoundedCornerShape(999.dp)
                                                Box(
                                                    modifier = Modifier
                                                        .clip(shape)
                                                        .background(if (selected) c.accent.copy(alpha = 0.18f) else c.subtle)
                                                        .border(
                                                            width = 0.8.dp,
                                                            color = if (selected) c.accent.copy(alpha = 0.45f) else c.line.copy(alpha = 0.5f),
                                                            shape = shape,
                                                        )
                                                        .clickable { activeExt = ext }
                                                        .padding(horizontal = 11.dp, vertical = 5.dp),
                                                ) {
                                                    BasicText(
                                                        text = ext,
                                                        style = TextStyle(
                                                            color = if (selected) c.accent else c.muted,
                                                            fontSize = 12.sp,
                                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // 3) 虚拟化缓存条目列表（按视口惰性渲染，全量瞬开）
                            if (filtered.isEmpty()) {
                                item(key = "no_match") {
                                    SaltCard(Modifier.fillMaxWidth()) {
                                        StateHint("没有匹配当前筛选条件的缓存曲目")
                                    }
                                }
                            } else {
                                items(
                                    items = filtered,
                                    key = { it.audio.name },
                                    contentType = { "cache_entry" },
                                ) { entry ->
                                    val confirming = pendingDelete?.audio == entry.audio
                                    CacheEntryRow(
                                        entry = entry,
                                        confirming = confirming,
                                        busy = busy,
                                        onDeleteClick = {
                                            confirmClearAll = false
                                            if (confirming) {
                                                pendingDelete = null
                                                busy = true
                                                val target = entry.audio
                                                scope.launch {
                                                    val res = runCatching {
                                                        withContext(Dispatchers.IO) {
                                                            AudioCache.deleteEntry(target)
                                                        }
                                                    }
                                                    busy = false
                                                    res.onSuccess { ok ->
                                                        if (ok) {
                                                            Diag.info("[cache-mgr] 已删除 ${target.name}")
                                                            SettingsCacheSnapshot.invalidate()
                                                            entries = entries?.filterNot { it.audio == target }
                                                            notice = "已删除 ${cacheLabel(entry)}"
                                                        } else {
                                                            notice = "删除失败"
                                                        }
                                                    }.onFailure { e ->
                                                        notice = e.message?.takeIf { it.isNotBlank() }?.let { "删除失败：$it" } ?: "删除失败，请稍后重试"
                                                    }
                                                }
                                            } else {
                                                pendingDelete = entry
                                            }
                                        },
                                    )
                                    Spacer(Modifier.height(2.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CacheEntryRow(
    entry: CacheEntry,
    confirming: Boolean,
    busy: Boolean,
    onDeleteClick: () -> Unit,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    val ext = entry.ext.uppercase(Locale.ROOT).ifBlank { "FILE" }
    val isLossless = ext == "FLAC" || ext == "WAV" || ext == "APE"
    val coverKey = entry.audio.absolutePath
    var coverBitmap by remember(coverKey) { mutableStateOf(CoverLoader.peekLocalAudioCover(entry.audio)) }
    LaunchedEffect(coverKey) {
        if (coverBitmap == null) {
            val loaded = withContext(Dispatchers.IO) {
                CoverLoader.loadLocalAudioCover(entry.audio, entry.sidecars, entry.title)
            }
            if (loaded != null) coverBitmap = loaded
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered || confirming) c.hover else Color.Transparent)
            .clickable(enabled = !busy, onClick = onDeleteClick)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (isLossless) c.accent.copy(alpha = 0.16f) else c.subtle),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = coverBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                KugouIcon(
                    vector = GameIcons.Song,
                    size = 15.dp,
                    tint = if (isLossless) c.accent else c.muted,
                )
            }
        }
        Column(Modifier.weight(1f)) {
            BasicText(
                text = cacheLabel(entry),
                style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 3.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (isLossless) c.accent.copy(alpha = 0.15f) else c.subtle)
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    BasicText(
                        text = ext,
                        style = TextStyle(
                            color = if (isLossless) c.accent else c.muted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
                BasicText(
                    text = "${formatCacheSize(entry.totalBytes)} · ${formatAge(entry.lastModifiedMs)}",
                    style = TextStyle(color = c.muted, fontSize = 11.sp),
                    maxLines = 1,
                )
            }
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(
                    when {
                        confirming -> c.danger
                        hovered -> c.danger.copy(alpha = 0.14f)
                        else -> c.subtle
                    },
                )
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            BasicText(
                text = if (confirming) "确认删除？" else "删除",
                style = TextStyle(
                    color = when {
                        confirming -> Color.White
                        hovered -> c.danger
                        else -> c.muted
                    },
                    fontSize = 12.sp,
                    fontWeight = if (confirming) FontWeight.SemiBold else FontWeight.Normal,
                ),
            )
        }
    }
}

private fun cacheFormatColor(index: Int, c: KugouColors): Color = when (index % 4) {
    0 -> c.accent
    1 -> Color(0xFF34C759)
    2 -> Color(0xFFFF9F0A)
    else -> Color(0xFFBF5AF2)
}

/** 条目主标题：歌名 + 音质；旧命名（主干是哈希）只展示哈希前 8 位。 */
internal fun cacheLabel(entry: CacheEntry): String {
    val quality = if (entry.quality.isBlank()) "" else "（${entry.quality}）"
    val base = entry.title.ifBlank { entry.audio.nameWithoutExtension }
    return if (cn.spw.kugou.lite.sidecar.parseLegacyAudioName(entry.audio.name) == null) {
        "$base$quality"
    } else {
        val prefix = base.take(8) + if (base.length > 8) "…" else ""
        "缓存 $prefix$quality"
    }
}

/** 字节数的人类可读形式。 */
private fun formatCacheSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024)
    bytes >= 1024L -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/** 距最后修改的粗略时长（直接用后台预读的 lastModifiedMs，零 UI 线程磁盘 stat）。 */
private fun formatAge(lastModifiedMs: Long): String {
    if (lastModifiedMs <= 0L) return "未知时间"
    val ageMs = (System.currentTimeMillis() - lastModifiedMs).coerceAtLeast(0L)
    val min = ageMs / 60_000
    return when {
        min < 1 -> "刚刚"
        min < 60 -> "$min 分钟前"
        min < 60 * 24 -> "${min / 60} 小时前"
        else -> "${min / 60 / 24} 天前"
    }
}
