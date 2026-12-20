package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.CommentApi
import cn.spw.kugou.lite.sidecar.Song
import kotlinx.coroutines.flow.collect

/**
 * 评论弹层（第二阶段 T-E）：热评 / 最新分段、滚动分页、点赞数、点击展开楼层、底部发送。
 *
 * ## 形态
 *
 * 外壳与 [SongRankingSheet] / [PlaylistPickerSheet] 同款：Compose [Dialog] + 项目内 [Text3] /
 * [KugouTheme]（为什么不用宿主弹层组件见 SongRankingSheet 的说明）。
 *
 * ## 数据流
 *
 * 评论接口全是阻塞 HTTP：一律走 [ApiExec.run] + `MutableState`，不在组合体里直接调 API。
 * 写操作（发送 / 回复）**不自动重试**（与 rust `comment_send.rs` 的安全边界一致：
 * 评论发布成功即产生真实公开内容，重试可能重复发布）。
 */
@Composable
fun CommentsSheet(song: Song, onClose: () -> Unit) {
    val id = song.mixSongId.ifBlank { song.albumAudioId }
    val title = song.title.ifBlank { song.fileName }
    CommentsSheetImpl(
        key = "song:$id",
        title = title,
        subtitle = song.singer,
        canLoad = id.isNotBlank(),
        loadPage = { page -> CommentApi.fetchMusicComments(id, page = page) },
        onClose = onClose,
    )
}

/** 歌单评论弹层。与歌曲评论共用内部实现。 */
@Composable
fun CommentsSheetForPlaylist(playlistId: String, title: String, onClose: () -> Unit) {
    CommentsSheetImpl(
        key = "playlist:$playlistId",
        title = title,
        subtitle = "",
        canLoad = playlistId.isNotBlank(),
        loadPage = { page -> CommentApi.fetchPlaylistComments(playlistId, page = page) },
        onClose = onClose,
    )
}

/** 专辑评论弹层。与歌曲评论共用内部实现。 */
@Composable
fun CommentsSheetForAlbum(albumId: String, title: String, onClose: () -> Unit) {
    CommentsSheetImpl(
        key = "album:$albumId",
        title = title,
        subtitle = "",
        canLoad = albumId.isNotBlank(),
        loadPage = { page -> CommentApi.fetchAlbumComments(albumId, page = page) },
        onClose = onClose,
    )
}

/** 三个入口共用的内部实现；[key] 变化（换歌 / 换歌单）时全部状态重置。 */
@Composable
private fun CommentsSheetImpl(
    key: String,
    title: String,
    subtitle: String,
    canLoad: Boolean,
    loadPage: (Int) -> CommentApi.CommentPage?,
    onClose: () -> Unit,
) {
    val c = KugouTheme.colors
    var items by remember(key) { mutableStateOf<List<CommentApi.CommentItem>>(emptyList()) }
    var hotItems by remember(key) { mutableStateOf<List<CommentApi.CommentItem>>(emptyList()) }
    var loading by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var page by remember(key) { mutableStateOf(1) }
    var hasMore by remember(key) { mutableStateOf(true) }
    var sending by remember(key) { mutableStateOf(false) }
    var writeError by remember(key) { mutableStateOf<String?>(null) }
    var input by remember(key) { mutableStateOf("") }
    // 楼层：被展开的那条顶层评论（null = 没展开）
    var floor by remember(key) { mutableStateOf<CommentApi.CommentItem?>(null) }
    var floorItems by remember(key) { mutableStateOf<List<CommentApi.CommentItem>>(emptyList()) }
    var floorLoading by remember(key) { mutableStateOf(false) }
    // 回复目标：null = 发顶层评论；非 null = 回复这一条（楼层内或主列表里点「回复」）
    var replyTo by remember(key) { mutableStateOf<CommentApi.CommentItem?>(null) }

    fun load(reset: Boolean) {
        if (loading || (!reset && !hasMore)) return
        if (!canLoad) {
            error = "这首歌没有可用的评论标识"
            return
        }
        loading = true
        if (reset) {
            page = 1
            error = null
        }
        val target = if (reset) 1 else page
        ApiExec.run(onResult = { r ->
            loading = false
            r.fold(
                onSuccess = { p ->
                    if (p == null) {
                        // 读入口对业务错误（status=0）拿不到 body，只能给统一文案
                        error = if (reset) "评论加载失败，请稍后重试" else null
                        if (!reset) hasMore = false
                    } else {
                        // 置顶区里的条目在主列表里也标了 isPinned，列表渲染时跳过它们避免重复
                        items = if (reset) p.items else items + p.items
                        if (reset) hotItems = p.hotItems
                        hasMore = p.hasMore
                        page = target + 1
                    }
                },
                onFailure = { e ->
                    Diag.warn("[ui] 评论加载失败：${e.javaClass.simpleName}")
                    error = if (reset) "评论加载失败，请稍后重试" else null
                    if (!reset) hasMore = false
                },
            )
        }) {
            loadPage(target)
        }
    }

    LaunchedEffect(key) {
        if (items.isEmpty() && !loading && error == null) load(reset = true)
    }

    fun openFloor(item: CommentApi.CommentItem) {
        // 没有回复的评论也允许进入楼层（用户可以在楼层里发第一条回复）
        floor = item
        floorItems = emptyList()
        floorLoading = true
        ApiExec.run(onResult = { r ->
            floorLoading = false
            r.fold(
                onSuccess = { p -> floorItems = p?.items ?: emptyList() },
                onFailure = { Diag.warn("[ui] 楼层加载失败：${it.javaClass.simpleName}") },
            )
        }) {
            CommentApi.fetchFloor(
                specialId = item.specialChildId.ifBlank { floorSpecialId(items, hotItems) },
                tid = item.id,
                code = item.code.ifBlank { null },
            )
        }
    }

    fun submit() {
        val text = input.trim()
        if (text.isEmpty() || sending) return
        sending = true
        writeError = null
        val target = replyTo
        ApiExec.run(onResult = { r ->
            sending = false
            r.fold(
                onSuccess = { w ->
                    if (w.ok) {
                        input = ""
                        replyTo = null
                        // 发成功后刷新：顶层评论刷主列表，楼层回复刷楼层
                        // floor 是委托属性，不能智能转换：先接到局部变量再判空
                        val host = floor
                        if (target != null && host != null && target.specialChildId == host.specialChildId) {
                            openFloor(host)
                        } else {
                            load(reset = true)
                        }
                    } else {
                        writeError = writeMessage(w)
                    }
                },
                onFailure = {
                    writeError = "发送失败，请稍后重试"
                },
            )
        }) {
            val specialId = target?.specialChildId?.takeIf { it.isNotBlank() }
                ?: floorSpecialId(items, hotItems)
            if (target != null && target.id.isNotBlank()) {
                CommentApi.sendFloor(
                    specialId = specialId,
                    tid = target.id,
                    content = text,
                    mixsongid = songMixSongId(key),
                )
            } else {
                when {
                    key.startsWith("song:") -> CommentApi.sendMusic(text, mixsongid = key.removePrefix("song:"))
                    key.startsWith("playlist:") -> CommentApi.sendPlaylist(key.removePrefix("playlist:"), text)
                    key.startsWith("album:") -> CommentApi.sendAlbum(key.removePrefix("album:"), text)
                    else -> CommentApi.WriteResult(CommentApi.WriteKind.BUSINESS, message = "不支持的评论来源")
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .widthIn(min = 340.dp, max = 520.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(c.cardBackground)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // ---- 标题区
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text3(text = if (floor == null) title else "楼层回复", color = c.text, maxLines = 1)
                    if (subtitle.isNotEmpty() && floor == null) {
                        Text3(text = subtitle, color = c.faint, maxLines = 1)
                    }
                }
                if (floor != null) {
                    FooterAction(label = "返回评论", enabled = true) { floor = null }
                }
                FooterAction(label = "关闭", enabled = !sending) { onClose() }
            }

            if (floor == null) {
                // ---- 置顶区（歌手评论 / 精彩评论）
                if (hotItems.isNotEmpty()) {
                    Text3(text = "精彩评论", color = c.accent, maxLines = 1)
                    hotItems.take(3).forEach { item ->
                        CommentRow(
                            item = item,
                            onClick = { openFloor(item) },
                            onReply = { replyTo = item },
                        )
                    }
                }
                // ---- 主列表
                Text3(text = "最新评论", color = c.accent, maxLines = 1)
                val listState = rememberLazyListState()
                // 滚到底部附近自动翻页：snapshotFlow 只在「最后一个可见下标」变化时才触发，
                // 比 LaunchedEffect(tick) 直接；失败时不自动重试（否则滚动事件会连环打失败请求）
                LaunchedEffect(listState) {
                    snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
                        .collect { last ->
                            if (last >= 0 && hasMore && !loading && error == null && last >= items.size - 3) load(reset = false)
                        }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // 主列表里已在置顶区展示过的条目跳过，避免重复
                    items(items.filter { it.isPinned.not() }, key = { it.id.ifBlank { it.content.hashCode().toString() } }) { item ->
                        CommentRow(
                            item = item,
                            onClick = { openFloor(item) },
                            onReply = { replyTo = item },
                        )
                    }
                    if (loading) item { Text3(text = "正在加载…", color = c.muted) }
                    if (!loading && hasMore && items.isNotEmpty()) {
                        item {
                            Text3(
                                text = "加载更多",
                                color = c.accent,
                                modifier = Modifier.clickable { load(reset = false) }.padding(vertical = 4.dp),
                            )
                        }
                    }
                }
                when {
                    loading && items.isEmpty() -> Text3(text = "正在加载…", color = c.muted)
                    error != null -> Text3(text = error ?: "", color = c.muted)
                    !loading && items.isEmpty() && hotItems.isEmpty() -> Text3(text = "还没有评论，来抢沙发", color = c.muted)
                }
            } else {
                // ---- 楼层视图
                val host = floor
                if (host != null) CommentRow(item = host, onClick = {}, onReply = { replyTo = host })
                Text3(text = "全部回复", color = c.accent, maxLines = 1)
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(floorItems, key = { it.id.ifBlank { it.content.hashCode().toString() } }) { item ->
                        CommentRow(
                            item = item,
                            onClick = { openFloor(item) },
                            onReply = { replyTo = item },
                        )
                    }
                }
                if (floorLoading) Text3(text = "正在加载…", color = c.muted)
                if (!floorLoading && floorItems.isEmpty()) Text3(text = "还没有回复", color = c.muted)
            }

            // ---- 发送区
            if (!AuthStore.isLoggedIn) {
                Text3(text = "登录后才能发表评论", color = c.muted)
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(6.dp))
                            .background(c.subtle)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        if (input.isEmpty()) {
                            Text3(text = replyLabel(replyTo), color = c.faint, maxLines = 1)
                        }
                        BasicTextField(
                            value = input,
                            onValueChange = { input = it },
                            textStyle = TextStyle(color = c.text, fontSize = 14.sp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    FooterAction(
                        label = if (sending) "发送中…" else "发送",
                        enabled = !sending && input.isNotBlank(),
                        accent = true,
                    ) { submit() }
                }
            }
            val we = writeError
            if (we != null) Text3(text = we, color = c.muted, maxLines = 2)
        }
    }
}

/** 置顶区 / 列表条目的评论区 id（楼层与发送都要它）。 */
private fun floorSpecialId(items: List<CommentApi.CommentItem>, hot: List<CommentApi.CommentItem>): String =
    (hot + items).firstOrNull { it.specialChildId.isNotBlank() }?.specialChildId ?: ""

private fun songMixSongId(key: String): String? = key.takeIf { it.startsWith("song:") }?.removePrefix("song:")

/** 发送框占位文案。 */
private fun replyLabel(replyTo: CommentApi.CommentItem?): String =
    if (replyTo == null) "说点什么吧"
    else "回复 ${replyTo.userName.ifBlank { CommentApi.ANONYMOUS_USER }}："

/** 写失败文案：按归一结果给用户能照着做的提示。 */
private fun writeMessage(w: CommentApi.WriteResult): String = when (w.kind) {
    CommentApi.WriteKind.NOT_LOGGED_IN -> "登录已过期，请重新登录酷狗账号后再发表"
    CommentApi.WriteKind.RISK_CONTROL -> "酷狗要求安全验证：请在酷狗官方客户端完成验证后再次发送"
    CommentApi.WriteKind.NETWORK -> "网络异常，评论可能未发出，请检查网络后重试"
    CommentApi.WriteKind.BUSINESS -> w.message.ifBlank { "发送失败，请稍后重试" }
    CommentApi.WriteKind.OK -> ""
}

/** 单条评论行：头像占位 + 用户名 + 时间 + 内容 + 点赞数 / 回复数。 */
@Composable
private fun CommentRow(
    item: CommentApi.CommentItem,
    onClick: () -> Unit,
    onReply: () -> Unit,
) {
    val c = KugouTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(if (item.isPinned) c.accentSoft else c.subtle)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text3(text = item.userName.ifBlank { CommentApi.ANONYMOUS_USER }, color = c.text, maxLines = 1)
                if (item.isSinger) Tag("歌手", c.accent, c.accentSoft)
                if (item.isHot) Tag("热评", Color(0xFFE53935), Color(0x1AE53935))
            }
            Text3(text = formatCommentTime(item.timeSec), color = c.faint, maxLines = 1)
        }
        if (item.content.isNotBlank()) {
            Text3(text = item.content, color = c.text)
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text3(
                text = "♡ " + item.likeCount,
                color = c.muted,
                modifier = Modifier.clickable { }.padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Text3(
                text = "回复 " + item.replyCount,
                color = c.muted,
                modifier = Modifier.clickable { onReply() }.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

/** 小标签。 */
@Composable
private fun Tag(text: String, fg: Color, bg: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        Text3(text = text, color = fg, maxLines = 1)
    }
}

/** 秒级时间戳 → 「yyyy-MM-dd HH:mm」（本地时区）。 */
private fun formatCommentTime(sec: Long): String {
    if (sec <= 0L) return ""
    return try {
        java.time.Instant.ofEpochSecond(sec).atZone(java.time.ZoneId.systemDefault())
            .toLocalDateTime().toString().replace('T', ' ').substring(0, 16)
    } catch (e: RuntimeException) {
        ""
    }
}

/** 底部动作文字按钮（与 PlaylistPickerSheet 同款，这里保持弹层自包含，不动共享文件）。 */
@Composable
private fun FooterAction(
    label: String,
    enabled: Boolean,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val c = KugouTheme.colors
    Text3(
        text = label,
        color = when {
            !enabled -> c.faint
            accent -> c.accent
            else -> c.muted
        },
        modifier = Modifier
            .padding(start = 12.dp)
            .let { if (enabled) it.clickable { onClick() } else it }
            .padding(vertical = 4.dp),
    )
}
