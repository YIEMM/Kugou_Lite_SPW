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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.ImportPlaylistApi

/**
 * 外部歌单导入弹层：支持粘贴网易云 / QQ 音乐 / 酷我等平台的歌单链接或分享文案，
 * 提交给酷狗云端解析并查看近期导入任务进度。
 */
@Composable
fun ImportPlaylistSheet(
    onClose: () -> Unit,
    onRefreshPlaylists: () -> Unit = {},
) {
    val c = KugouTheme.colors
    var urlInput by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var loadingTasks by remember { mutableStateOf(false) }
    var tasks by remember { mutableStateOf<List<ImportPlaylistApi.ImportTask>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeIsError by remember { mutableStateOf(false) }
    var reloadNonce by remember { mutableStateOf(0) }

    LaunchedEffect(reloadNonce) {
        if (!AuthStore.isLoggedIn) {
            tasks = emptyList()
            return@LaunchedEffect
        }
        loadingTasks = true
        ApiExec.runScoped(scope = "sheet:import-playlist", onResult = { res ->
            loadingTasks = false
            res.getOrNull()?.let { tasks = it }
        }) { ImportPlaylistApi.queryTasks(page = 1, pageSize = 20) }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 440.dp, max = 560.dp)
                .heightIn(max = 600.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(c.cardBackground)
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(
                        text = "导入外部歌单",
                        style = TextStyle(color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                    )
                    BasicText(
                        text = "粘贴网易云 / QQ 音乐 / 酷我等歌单分享链接或文案（自动提取 URL）",
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                    )
                }
                SettingsPill(label = "关闭", selected = false, onClick = onClose)
            }

            if (!AuthStore.isLoggedIn) {
                BasicText(
                    text = "导入外部歌单需要先登录酷狗账号（设置 → 登录）",
                    style = TextStyle(color = c.muted, fontSize = 13.sp),
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        InlineField(
                            value = urlInput,
                            placeholder = "粘贴外部歌单链接或整段分享文案…",
                            onValueChange = { urlInput = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    val canSubmit = !submitting && urlInput.isNotBlank()
                    Box(
                        modifier = Modifier
                            .height(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (canSubmit) c.accent else Color.White.copy(alpha = 0.08f))
                            .clickable(enabled = canSubmit) {
                                submitting = true
                                notice = null
                                val raw = urlInput
                                ApiExec.runInteractive(scope = "user:import-playlist", onResult = { res ->
                                    submitting = false
                                    val result = res.getOrNull()
                                    if (result != null && result.ok) {
                                        urlInput = ""
                                        noticeIsError = false
                                        notice = result.message.ifBlank { "导入任务已提交" }
                                        reloadNonce += 1
                                        onRefreshPlaylists()
                                    } else {
                                        noticeIsError = true
                                        notice = result?.message?.ifBlank { null }
                                            ?: res.exceptionOrNull()?.message
                                            ?: "提交失败，请检查链接格式"
                                    }
                                }) { ImportPlaylistApi.addLinkTask(raw) }
                            }
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = if (submitting) "提交中…" else "开始导入",
                            style = TextStyle(
                                color = if (canSubmit) Color.White else c.faint,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                }

                notice?.let { msg ->
                    BasicText(
                        text = msg,
                        style = TextStyle(
                            color = if (noticeIsError) Color(0xFFFF6B6B) else c.accent,
                            fontSize = 12.5.sp,
                        ),
                        maxLines = 2,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = "云端导入任务",
                        style = TextStyle(color = c.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsPill(
                            label = "刷新歌单列表",
                            selected = false,
                            onClick = onRefreshPlaylists,
                        )
                        SettingsPill(
                            label = if (loadingTasks) "刷新中…" else "刷新状态",
                            selected = false,
                            onClick = { reloadNonce += 1 },
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 300.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.04f))
                        .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        loadingTasks && tasks.isEmpty() -> BasicText(
                            text = "正在查询导入任务…",
                            style = TextStyle(color = c.muted, fontSize = 13.sp),
                        )
                        tasks.isEmpty() -> BasicText(
                            text = "暂无近期导入记录",
                            style = TextStyle(color = c.faint, fontSize = 13.sp),
                        )
                        else -> LazyColumn(
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(tasks, key = { it.id }) { task ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color.White.copy(alpha = 0.05f))
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        BasicText(
                                            text = task.name,
                                            style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val detail = buildString {
                                            if (task.totalCount > 0) {
                                                append("匹配 ${task.successCount} / ${task.totalCount} 首")
                                                if (task.missedCount > 0) append("（未匹配 ${task.missedCount} 首）")
                                            }
                                            if (task.createTime.isNotBlank()) {
                                                if (isNotEmpty()) append(" · ")
                                                append(task.createTime)
                                            }
                                        }
                                        if (detail.isNotBlank()) {
                                            BasicText(
                                                text = detail,
                                                style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    val done = task.status == 2 || task.status == 200
                                    val failed = task.status == 3 || task.status == -1
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(
                                                when {
                                                    done -> c.accent.copy(alpha = 0.20f)
                                                    failed -> Color(0xFFFF6B6B).copy(alpha = 0.18f)
                                                    else -> Color.White.copy(alpha = 0.08f)
                                                },
                                            )
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                    ) {
                                        BasicText(
                                            text = task.statusText,
                                            style = TextStyle(
                                                color = when {
                                                    done -> c.accent
                                                    failed -> Color(0xFFFF6B6B)
                                                    else -> c.text
                                                },
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}
