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
import cn.spw.kugou.lite.sidecar.BlacklistApi

/**
 * 黑名单管理弹窗：查看并移出已屏蔽的歌曲与歌手。
 */
@Composable
fun BlacklistSheet(onClose: () -> Unit) {
    val c = KugouTheme.colors
    var label by remember { mutableStateOf(BlacklistApi.Label.Song) }
    var items by remember { mutableStateOf<List<BlacklistApi.Entry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableStateOf(0) }

    LaunchedEffect(label, reloadNonce) {
        if (!AuthStore.isLoggedIn) {
            items = emptyList()
            error = "请先登录酷狗账号后查看黑名单"
            return@LaunchedEffect
        }
        loading = true
        error = null
        val target = label
        ApiExec.runScoped(scope = "sheet:blacklist", onResult = { r ->
            if (label != target) return@runScoped
            loading = false
            val page = r.getOrNull()
            if (page == null || page.failed) {
                error = page?.errorMessage ?: r.exceptionOrNull()?.message ?: "加载失败"
                items = emptyList()
            } else {
                items = page.items
            }
        }) { BlacklistApi.list(target, page = 1, pageSize = 100) }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 420.dp, max = 540.dp)
                .heightIn(max = 580.dp)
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
                        text = "黑名单管理",
                        style = TextStyle(color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                    )
                    BasicText(
                        text = "已屏蔽的歌曲与歌手将不再出现在推荐中",
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SettingsPill(
                        label = "刷新",
                        selected = false,
                        onClick = {
                            notice = null
                            reloadNonce += 1
                        },
                    )
                    SettingsPill(label = "关闭", selected = false, onClick = onClose)
                }
            }

            // 歌曲 / 歌手切换
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                BlacklistApi.Label.entries.forEach { tab ->
                    SettingsPill(
                        label = if (tab == BlacklistApi.Label.Song) "屏蔽的歌曲" else "屏蔽的歌手",
                        selected = label == tab,
                        onClick = {
                            if (label != tab) {
                                label = tab
                                notice = null
                            }
                        },
                    )
                }
                Spacer(Modifier.weight(1f))
                if (!loading && error == null) {
                    BasicText(
                        text = "共 ${items.size} 项",
                        style = TextStyle(color = c.faint, fontSize = 12.sp),
                    )
                }
            }

            notice?.let { msg ->
                BasicText(
                    text = msg,
                    style = TextStyle(color = c.accent, fontSize = 12.sp),
                    maxLines = 2,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 380.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.04f))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> BasicText(
                        text = "正在加载黑名单…",
                        style = TextStyle(color = c.muted, fontSize = 13.sp),
                    )
                    error != null -> BasicText(
                        text = error!!,
                        style = TextStyle(color = c.muted, fontSize = 13.sp),
                        modifier = Modifier.padding(16.dp),
                    )
                    items.isEmpty() -> BasicText(
                        text = if (label == BlacklistApi.Label.Song) "暂无屏蔽的歌曲" else "暂无屏蔽的歌手",
                        style = TextStyle(color = c.faint, fontSize = 13.sp),
                    )
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(items, key = { "${it.label.value}:${it.id}" }) { entry ->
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
                                        text = entry.name,
                                        style = TextStyle(color = c.text, fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (entry.singer.isNotBlank()) {
                                        BasicText(
                                            text = entry.singer,
                                            style = TextStyle(color = c.muted, fontSize = 12.sp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                val isBusy = busyId == entry.id
                                Box(
                                    modifier = Modifier
                                        .height(28.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color.White.copy(alpha = 0.08f))
                                        .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isBusy) {
                                            busyId = entry.id
                                            notice = null
                                            ApiExec.runInteractive(scope = "user:blacklist", onResult = { res ->
                                                busyId = null
                                                val action = res.getOrNull()
                                                if (action != null && action.ok) {
                                                    items = items.filterNot { it.id == entry.id }
                                                    notice = "已将「${entry.name}」移出黑名单"
                                                } else {
                                                    notice = action?.message?.ifBlank { null } ?: "移出失败，请稍后重试"
                                                }
                                            }) {
                                                if (entry.label == BlacklistApi.Label.Song) {
                                                    BlacklistApi.removeSong(entry.hash, entry.mixSongId, entry.name)
                                                } else {
                                                    BlacklistApi.removeSinger(entry.singerId, entry.name)
                                                }
                                            }
                                        }
                                        .padding(horizontal = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = if (isBusy) "处理中…" else "移出",
                                        style = TextStyle(color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium),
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
