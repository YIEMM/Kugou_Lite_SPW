package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
        ApiExec.runScoped(scope = "page:comments", onResult = { r ->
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
        ApiExec.runScoped(scope = "page:comments", onResult = { r ->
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
        ApiExec.runInteractive(scope = "user:comment", onResult = { r ->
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
        val shape = RoundedCornerShape(18.dp)
        Column(
            Modifier
                .widthIn(min = 380.dp, max = 560.dp)
                .clip(shape)
                .background(c.cardBackground)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ---- 标题区
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(
                        text = if (floor == null) title else "楼层回复",
                        style = TextStyle(color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle.isNotEmpty() && floor == null) {
                        BasicText(
                            text = subtitle,
                            style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (floor != null) {
                        Row(
                            modifier = Modifier
                                .height(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White.copy(alpha = 0.08f))
                                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                                .clickable { floor = null }
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            KugouIcon(GameIcons.Prev, size = 12.dp, tint = c.text)
                            BasicText(
                                text = "返回",
                                style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .height(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White.copy(alpha = 0.08f))
                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                            .clickable(enabled = !sending, onClick = onClose)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "关闭",
                            style = TextStyle(color = if (sending) c.faint else c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.08f)))

            if (floor == null) {
                // ---- 置顶区（歌手评论 / 精彩评论）
                if (hotItems.isNotEmpty()) {
                    BasicText(
                        text = "精彩评论",
                        style = TextStyle(color = c.accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        hotItems.take(3).forEach { item ->
                            CommentRow(
                                item = item,
                                onClick = { openFloor(item) },
                                onReply = { replyTo = item },
                            )
                        }
                    }
                }
                // ---- 主列表
                BasicText(
                    text = "最新评论",
                    style = TextStyle(color = c.muted, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                )
                val listState = rememberLazyListState()
                LaunchedEffect(listState) {
                    snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
                        .collect { last ->
                            if (last >= 0 && hasMore && !loading && error == null && last >= items.size - 3) load(reset = false)
                        }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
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
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.Center) {
                                Box(
                                    modifier = Modifier
                                        .height(30.dp)
                                        .clip(RoundedCornerShape(15.dp))
                                        .background(Color.White.copy(alpha = 0.07f))
                                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(15.dp))
                                        .clickable { load(reset = false) }
                                        .padding(horizontal = 16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = "加载更多",
                                        style = TextStyle(color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    )
                                }
                            }
                        }
                    }
                }
                when {
                    loading && items.isEmpty() -> Text3(text = "正在加载评论…", color = c.muted)
                    error != null -> Text3(text = error ?: "", color = c.muted)
                    !loading && items.isEmpty() && hotItems.isEmpty() -> Text3(text = "还没有评论，来抢沙发", color = c.muted)
                }
            } else {
                // ---- 楼层视图
                val host = floor
                if (host != null) CommentRow(item = host, onClick = {}, onReply = { replyTo = host })
                BasicText(
                    text = "全部回复",
                    style = TextStyle(color = c.muted, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                )
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    items(floorItems, key = { it.id.ifBlank { it.content.hashCode().toString() } }) { item ->
                        CommentRow(
                            item = item,
                            onClick = { openFloor(item) },
                            onReply = { replyTo = item },
                        )
                    }
                }
                if (floorLoading) Text3(text = "正在加载回复…", color = c.muted)
                if (!floorLoading && floorItems.isEmpty()) Text3(text = "还没有回复", color = c.muted)
            }

            // ---- 回复对象提示胶囊
            val activeReply = replyTo
            if (activeReply != null) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(c.accent.copy(alpha = 0.14f))
                        .border(1.dp, c.accent.copy(alpha = 0.28f), RoundedCornerShape(8.dp))
                        .clickable { replyTo = null }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BasicText(
                        text = "正在回复 ${activeReply.userName.ifBlank { CommentApi.ANONYMOUS_USER }}",
                        style = TextStyle(color = c.text, fontSize = 12.sp),
                        maxLines = 1,
                    )
                    BasicText(
                        text = "×",
                        style = TextStyle(color = c.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    )
                }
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
                            .heightIn(min = 38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (input.isEmpty()) {
                            BasicText(
                                text = replyLabel(replyTo),
                                style = TextStyle(color = c.faint, fontSize = 13.5.sp),
                                maxLines = 1,
                            )
                        }
                        BasicTextField(
                            value = input,
                            onValueChange = { input = it },
                            textStyle = TextStyle(color = c.text, fontSize = 13.5.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    AppleHeroActionButton(
                        text = if (sending) "发送中…" else "发送",
                        icon = GameIcons.Comment,
                        primary = true,
                        enabled = !sending && input.isNotBlank(),
                        onDark = true,
                        onClick = { submit() },
                    )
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
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (item.isPinned) c.accent.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.05f))
            .border(
                1.dp,
                if (item.isPinned) c.accent.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f),
                shape,
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text = item.userName.ifBlank { CommentApi.ANONYMOUS_USER },
                    style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
                if (item.isSinger) Tag("歌手", c.accent, c.accent.copy(alpha = 0.16f))
                if (item.isHot) Tag("热评", Color(0xFFFF6B6B), Color(0x26E53935))
            }
            BasicText(
                text = formatCommentTime(item.timeSec),
                style = TextStyle(color = c.faint, fontSize = 11.5.sp),
                maxLines = 1,
            )
        }
        if (item.content.isNotBlank()) {
            BasicText(
                text = item.content,
                style = TextStyle(color = c.text, fontSize = 13.5.sp, lineHeight = 19.sp),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                KugouIcon(GameIcons.Like, size = 12.dp, tint = c.muted)
                BasicText(
                    text = item.likeCount.toString(),
                    style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onReply() }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                KugouIcon(GameIcons.Comment, size = 12.dp, tint = c.muted)
                BasicText(
                    text = "回复 ${item.replyCount}",
                    style = TextStyle(color = c.muted, fontSize = 11.5.sp),
                )
            }
        }
    }
}

/** 小标签。 */
@Composable
private fun Tag(text: String, fg: Color, bg: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        BasicText(
            text = text,
            style = TextStyle(color = fg, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
        )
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
