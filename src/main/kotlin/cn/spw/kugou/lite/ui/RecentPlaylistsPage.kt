@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.RecentPlaylistStore

/**
 * 历史播放歌单独立页面：
 * - 长期持久化留存（重启不丢失）；
 * - 顶部内置胶囊搜索框，支持按歌单名称或歌单 ID 实时模糊筛选；
 * - 支持悬停一键直播、点击进入歌单详情、右键单条移除与一键清空。
 */
@Composable
fun RecentPlaylistsPage() {
    val c = KugouTheme.colors
    val allEntries = RecentPlaylistStore.entries
    var query by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val trimmed = query.trim()

    val filtered = remember(allEntries, trimmed) {
        if (trimmed.isEmpty()) {
            allEntries
        } else {
            val lower = trimmed.lowercase()
            allEntries.filter { entry ->
                entry.title.lowercase().contains(lower) ||
                    entry.playlistId.lowercase().contains(lower) ||
                    entry.numericListId.lowercase().contains(lower)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 顶部搜索与操作栏
        SaltCard(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(c.subtle)
                        .border(1.dp, c.line, RoundedCornerShape(18.dp))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KugouIcon(GameIcons.Search, size = 14.dp, tint = c.muted)
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (query.isEmpty()) {
                            BasicText(
                                text = "搜索历史播放歌单名称或 ID…",
                                style = TextStyle(color = c.faint, fontSize = 13.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = TextStyle(color = c.text, fontSize = 13.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (query.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { query = "" }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            BasicText(
                                text = "清空",
                                style = TextStyle(color = c.muted, fontSize = 11.sp),
                            )
                        }
                    }
                }

                BasicText(
                    text = if (trimmed.isEmpty()) {
                        "共 ${allEntries.size} 个"
                    } else {
                        "命中 ${filtered.size} / ${allEntries.size}"
                    },
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                )

                if (allEntries.isNotEmpty()) {
                    if (confirmClear) {
                        SaltButton(
                            text = "保留",
                            onClick = { confirmClear = false },
                        )
                    }
                    SaltButton(
                        text = if (confirmClear) "清空 ${allEntries.size} 个" else "清空历史",
                        danger = true,
                        onClick = {
                            if (!confirmClear) {
                                confirmClear = true
                            } else {
                                confirmClear = false
                                RecentPlaylistStore.clear()
                            }
                        },
                    )
                }
            }
        }

        // 内容区
        when {
            allEntries.isEmpty() -> {
                SaltCard(Modifier.fillMaxWidth()) {
                    StateHint("还没有历史播放歌单，去歌单里点一首歌试试")
                }
            }
            filtered.isEmpty() -> {
                SaltCard(Modifier.fillMaxWidth()) {
                    StateHint("未找到包含「$trimmed」的历史歌单") {
                        Text3(
                            text = "重置搜索",
                            color = c.accent,
                            modifier = Modifier.clickable { query = "" },
                        )
                    }
                }
            }
            else -> {
                SaltCard(Modifier.fillMaxWidth()) {
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                    ) {
                        val cols = when {
                            maxWidth >= 960.dp -> 5
                            maxWidth >= 720.dp -> 4
                            maxWidth >= 480.dp -> 3
                            else -> 2
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            filtered.chunked(cols).forEach { rowItems ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    rowItems.forEach { pl ->
                                        RecentPlaylistGridCell(
                                            entry = pl,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    repeat(cols - rowItems.size) {
                                        Box(Modifier.weight(1f))
                                    }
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
private fun RecentPlaylistGridCell(
    entry: RecentPlaylistStore.Entry,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val ageText = remember(entry.lastPlayedAtMs) { formatPlaylistPlayedAge(entry.lastPlayedAtMs) }

    val openDetail = {
        PageNav.openPlaylist(entry.playlistId, entry.title, entry.declaredCount, entry.numericListId, entry.coverUrl)
    }
    val playNow = {
        quickPlayPlaylist(
            playlistId = entry.playlistId,
            title = entry.title,
            coverUrl = entry.coverUrl,
            declaredCount = entry.declaredCount,
            numericListId = entry.numericListId,
        )
    }

    Box(modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (hovered) c.hover else Color.Transparent)
                .clickable(onClick = openDetail)
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) { hovered = false }
                .onPointerEvent(PointerEventType.Press) { event ->
                    if (event.button == PointerButton.Secondary) menuOpen = true
                }
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(116.dp)) {
                CoverBox(
                    url = entry.coverUrl.takeIf { it.isNotBlank() },
                    sizeDp = 116,
                    cornerDp = 10,
                    label = entry.title,
                )
                if (entry.declaredCount > 0) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.60f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        BasicText(
                            text = "${entry.declaredCount}首",
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                if (hovered) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(c.accent.copy(alpha = 0.94f))
                            .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                            .clickable(onClick = playNow),
                        contentAlignment = Alignment.Center,
                    ) {
                        KugouIcon(GameIcons.Play, size = 14.dp, tint = Color.White)
                    }
                }
            }
            Text3(
                text = entry.title,
                color = c.text,
                modifier = Modifier.padding(top = 8.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (ageText.isNotBlank()) {
                BasicText(
                    text = ageText,
                    style = TextStyle(color = c.muted, fontSize = 11.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        SaltPopupMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            SaltPopupMenuItem(
                text = "立即播放",
                icon = GameIcons.Play,
                onClick = {
                    menuOpen = false
                    playNow()
                },
            )
            SaltPopupMenuItem(
                text = "打开歌单详情",
                sub = entry.title,
                onClick = {
                    menuOpen = false
                    openDetail()
                },
            )
            SaltPopupMenuItem(
                text = "从历史移除",
                onClick = {
                    menuOpen = false
                    RecentPlaylistStore.remove(entry.playlistId)
                },
            )
        }
    }
}

private fun formatPlaylistPlayedAge(tsMs: Long): String {
    if (tsMs <= 0L) return ""
    val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚播放"
        diffSec < 3600L -> "${diffSec / 60L} 分钟前"
        diffSec < 86_400L -> "${diffSec / 3600L} 小时前"
        diffSec < 86_400L * 30L -> "${diffSec / 86_400L} 天前"
        else -> "${diffSec / (86_400L * 30L)} 个月前"
    }
}
