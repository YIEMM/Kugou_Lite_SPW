package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.CloudDriveApi
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 酷狗云盘面板：展示账号云盘曲库，支持一键播放全部、单曲点播与删除云盘文件。
 */
@Composable
fun CloudDrivePanel(searchQuery: String = "") {
    val c = KugouTheme.colors
    val state = rememberAsyncState<CloudDriveApi.CloudPage>()
    var reload by remember { mutableStateOf(0) }
    var removedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reload) {
        state.load { CloudDriveApi.list(page = 1, pageSize = 150) }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> StatusCardSimple("正在加载酷狗云盘…")
            is Async.Failure -> StatusCardSimple("云盘加载失败：${s.message}，点击重试", onRetry = { reload++ })
            is Async.Success -> {
                val page = s.value
                if (page.failed) {
                    StatusCardSimple(page.errorMessage ?: "加载云盘失败，点击重试", onRetry = { reload++ })
                } else {
                    val allTracks = page.items.filterNot { it.fileId in removedIds }
                    val q = searchQuery.trim().lowercase()
                    val shown = if (q.isEmpty()) allTracks else allTracks.filter {
                        it.title.lowercase().contains(q) || it.singer.lowercase().contains(q)
                    }
                    val songs = remember(shown) { shown.map { it.toSong() } }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val capacity = buildString {
                            append("共 ${allTracks.size} 首")
                            if (page.usedBytes > 0L && page.maxBytes > 0L) {
                                append(" · 已用 ${CloudDriveApi.formatSize(page.usedBytes)} / ${CloudDriveApi.formatSize(page.maxBytes)}")
                            }
                        }
                        BasicText(
                            text = capacity,
                            style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                        )
                        Spacer(Modifier.weight(1f))
                        if (songs.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .height(30.dp)
                                    .clip(RoundedCornerShape(15.dp))
                                    .background(c.accent)
                                    .clickable {
                                        playSongsFromQueue(songs, 0, sourceLabel = "酷狗云盘")
                                    }
                                    .padding(horizontal = 13.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = "播放全部",
                                    style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                )
                            }
                        }
                        SettingsPill(label = "刷新", selected = false, onClick = {
                            notice = null
                            reload++
                        })
                    }

                    notice?.let { msg ->
                        BasicText(
                            text = msg,
                            style = TextStyle(color = c.accent, fontSize = 12.sp),
                        )
                    }

                    if (shown.isEmpty()) {
                        StatusCardSimple(if (allTracks.isEmpty()) "云盘暂无歌曲" else "没有匹配的云盘歌曲")
                    } else {
                        SaltCard(Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                shown.forEachIndexed { idx, track ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable {
                                                playSongsFromQueue(songs, idx, sourceLabel = "酷狗云盘")
                                            }
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        BasicText(
                                            text = (idx + 1).toString().padStart(2, '0'),
                                            style = TextStyle(color = c.faint, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                        )
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            BasicText(
                                                text = track.title,
                                                style = TextStyle(color = c.text, fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            val meta = buildString {
                                                append(track.singer)
                                                if (track.ext.isNotBlank()) append(" · ${track.ext}")
                                                val sz = CloudDriveApi.formatSize(track.sizeBytes)
                                                if (sz.isNotBlank()) append(" · $sz")
                                            }
                                            BasicText(
                                                text = meta,
                                                style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (track.durationSec > 0) {
                                            BasicText(
                                                text = track.toSong().durationText,
                                                style = TextStyle(color = c.faint, fontSize = 12.sp),
                                            )
                                        }
                                        val isBusy = busyId == track.fileId
                                        val isConfirming = pendingDeleteId == track.fileId
                                        if (isConfirming && !isBusy) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Box(
                                                    modifier = Modifier
                                                        .height(26.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(Color.White.copy(alpha = 0.06f))
                                                        .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                                                        .clickable { pendingDeleteId = null }
                                                        .padding(horizontal = 8.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    BasicText(
                                                        text = "保留",
                                                        style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                                                    )
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .height(26.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(c.danger.copy(alpha = 0.85f))
                                                        .clickable {
                                                            pendingDeleteId = null
                                                            busyId = track.fileId
                                                            notice = null
                                                            ApiExec.runInteractive(scope = "user:cloud-del", onResult = { r ->
                                                                busyId = null
                                                                val pair = r.getOrNull()
                                                                if (pair != null && pair.first) {
                                                                    removedIds = removedIds + track.fileId
                                                                    notice = "已从云盘删除「${track.title}」"
                                                                } else {
                                                                    notice = pair?.second?.ifBlank { null } ?: "删除失败，请稍后重试"
                                                                }
                                                            }) { CloudDriveApi.delete(track) }
                                                        }
                                                        .padding(horizontal = 9.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    BasicText(
                                                        text = "确认删除",
                                                        style = TextStyle(color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                                    )
                                                }
                                            }
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .height(26.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(Color.White.copy(alpha = 0.06f))
                                                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
                                                    .clickable(enabled = !isBusy) { pendingDeleteId = track.fileId }
                                                    .padding(horizontal = 9.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                BasicText(
                                                    text = if (isBusy) "删除中…" else "删除",
                                                    style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                                                )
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
    }
}
