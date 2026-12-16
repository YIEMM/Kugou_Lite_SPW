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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.MutableAsyncState
import cn.spw.kugou.lite.sidecar.rememberAsyncState

/**
 * 「加入歌单」弹层（SDD T3 / T1#1 歌单收藏按钮转正）。
 *
 * 形态参照 SongRankingSheet：SaltUi 没有暴露弹层包装组件，宿主弹层类名又会被
 * 混淆（R18），所以直接用 compose-ui 的 Dialog 自绘，不反射宿主。
 *
 * ## 为什么勾选状态不是 Composable 的 local state
 *
 * 提交幂等性（已含不重复 add、未勾已含才 remove）全部由 PlaylistPickerState
 * 承担并可单测；这里只把用户操作转成状态机调用。UI 层一旦自己算「哪些要加」，
 * 幂等性就再也测不到了。
 *
 * ## 数据加载
 *
 * 打开时才拉一次 /user/playlist，并逐歌单判断是否已含当前曲 —— 后者是阻塞
 * HTTP，必须 withContext(Dispatchers.IO)（同 FavoriteButton / SongRankingSheet）。
 */
@Composable
internal fun PlaylistPickerSheet(
    visible: Boolean,
    song: Song?,
    onDismiss: () -> Unit,
) {
    if (!visible || song == null) return

    // remember(song.hash)：切歌重开必须重置，否则会把上一首的勾选带过来
    var state by remember(song.hash) { mutableStateOf(PlaylistPickerState()) }
    var loading by remember(song.hash) { mutableStateOf(true) }
    var loadError by remember(song.hash) { mutableStateOf<String?>(null) }

    // 打开时才拉一次。插件没有 kotlinx-coroutines 依赖（见 ApiExec 文件头），
    // 所以用项目自带的 ApiExec 后台线程 + MutableAsyncState 回传，
    // 而不是 FavoriteButton 那套 withContext(Dispatchers.IO)。
    val loaded = rememberAsyncState<Pair<LinkedHashMap<String, Boolean>, List<PlaylistRow>>>()
    LaunchedEffect(song.hash) {
        if (!AuthStore.isLoggedIn) {
            loading = false
            loadError = "需要登录酷狗账号"
            return@LaunchedEffect
        }
        loaded.load {
            // 没拿到列表 ≠ 没有自建歌单：失败要抛出去走 Async.Failure。
            // 此前失败也是空列表，弹层显示「还没有自建歌单，可在下方新建」——
            // 用户照着新建、再把歌加进去，其实只是网络抖了一下。
            val lists = KugouApi.userPlaylistsResult().playlistsOrFailure()
            // 只列自建歌单：收藏来的歌单（type=1）写接口不接受 listid，
            // 勾了也只会得到一次失败请求。
            val own = lists.filter { it.isOwn && !it.isFavorites }
            val contains = LinkedHashMap<String, Boolean>()
            val rows = ArrayList<PlaylistRow>()
            for (p in own) {
                val listId = p.listId.ifBlank { p.id }
                if (listId.isBlank()) continue
                // 幂等判断的输入：该歌单里是否已有这一首
                contains[listId] = runCatching { KugouApi.songInPlaylist(listId, song) }
                    .getOrDefault(false)
                rows += PlaylistRow(listId, p.name)
            }
            contains to rows
        }
    }

    // 结果回写状态机：只在成功时装载，失败保留错误提示（不静默空列表）。
    LaunchedEffect(loaded.value) {
        when (val s = loaded.value) {
            is Async.Success -> {
                state.loadContains(s.value.first, s.value.second)
                loading = false
                loadError = null
            }
            is Async.Failure -> {
                Diag.warn("[ui] 歌单列表加载失败：${s.message}")
                loading = false
                // 带上原因：登录失效 / 风控 / 网络抖动的处理办法不一样
                loadError = "歌单列表加载失败：${s.message}"
            }
            else -> Unit
        }
    }

    Dialog(
        onDismissRequest = {
            // 关闭时 reset：下次打开不应带着这次的勾选（避免误删/误加）
            state.reset()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val c = KugouTheme.colors
        Column(
            Modifier
                .widthIn(min = 320.dp, max = 460.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(c.cardBackground)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text3(text = "加入歌单", color = c.text, maxLines = 1)
            Text3(text = song.title.ifBlank { "当前歌曲" }, color = c.faint, maxLines = 1)

            when {
                loading -> Text3(text = "正在读取歌单…", color = c.muted)
                loadError != null -> Text3(text = loadError!!, color = c.muted)
                state.playlists.isEmpty() ->
                    Text3(text = "还没有自建歌单，可在下方新建", color = c.muted)
                else -> Column(
                    Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    state.playlists.forEach { row ->
                        PlaylistCheckRow(
                            row = row,
                            checked = row.listId in state.selected,
                            enabled = !state.submitting,
                            onToggle = { state.toggle(row.listId) },
                        )
                    }
                }
            }

            // 新建歌单输入区
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(c.subtle)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                if (state.nameInput.isEmpty()) {
                    Text3(text = "新建歌单名（可留空）", color = c.faint, maxLines = 1)
                }
                BasicTextField(
                    value = state.nameInput,
                    onValueChange = { state.onNameChange(it) },
                    singleLine = true,
                    textStyle = TextStyle(color = c.text),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // 错误提示（失败保留勾选与名字，用户可直接重试）
            val err = state.lastError
            if (err != null) Text3(text = err, color = c.muted, maxLines = 2)

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FooterAction(
                    label = "取消",
                    enabled = !state.submitting,
                    onClick = {
                        state.reset()
                        onDismiss()
                    },
                )
                FooterAction(
                    label = if (state.submitting) "提交中…" else "确认",
                    enabled = state.canSubmit,
                    accent = true,
                    onClick = {
                        // beginSubmit 返回 null = 不要发请求（提交中 / 无变化），
                        // 这是「连点确认不会重复写上游」的唯一保证。
                        val plan = state.beginSubmit() ?: return@FooterAction
                        // 新建成功后要把新歌单补进 add 清单，所以先提交再回填
                        submitPlaylistPlan(
                            plan = plan,
                            song = song,
                            state = state,
                            onDone = {
                                state.reset()
                                onDismiss()
                            },
                        )
                    },
                )
            }
        }
    }
}

/**
 * 执行提交计划：先新建（如有），再按计划 add/remove。
 *
 * 顺序是硬要求：新建出来的 listid 必须先进计划，再对同一次提交的 add 生效。
 * 失败只记错误、保留勾选 —— 不抛异常、不中途清状态，用户可以原样重试。
 */
private fun submitPlaylistPlan(
    plan: PlaylistSubmitPlan,
    song: Song,
    state: PlaylistPickerState,
    onDone: () -> Unit,
) {
    ApiExec.run({ result ->
        result.fold(
            onSuccess = { ok ->
                if (ok) {
                    state.onSubmitSuccess()
                    onDone()
                } else {
                    state.onSubmitFailure(KugouApi.lastError ?: "操作失败")
                }
            },
            onFailure = { e ->
                state.onSubmitFailure("操作失败：${e.javaClass.simpleName}")
            },
        )
    }) {
        var ok = true
        var createdId: String? = null
        // 1) 需要新建就先建，建不出来直接判失败（不发后续 add）
        if (plan.newName != null) {
            createdId = KugouApi.createPlaylist(plan.newName)
            if (createdId == null) ok = false
        }
        if (ok) {
            val targets = if (createdId != null) plan.toAdd + createdId else plan.toAdd
            for (listId in targets) {
                if (!KugouApi.addToPlaylist(listId, song)) ok = false
            }
            for (listId in plan.toRemove) {
                if (!KugouApi.removeFromPlaylist(listId, song)) ok = false
            }
        }
        ok
    }
}

/** 单行歌单勾选。用字符 ☑/☐ 而不是宿主图标：宿主图标类名会被混淆（同 FavoriteButton）。 */
@Composable
private fun PlaylistCheckRow(
    row: PlaylistRow,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val c = KugouTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(c.subtle)
            .let { if (enabled) it.clickable { onToggle() } else it }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text3(
            text = if (checked) "☑" else "☐",
            color = if (checked) c.accent else c.faint,
            maxLines = 1,
        )
        Text3(text = row.name.ifBlank { row.listId }, color = c.text, maxLines = 1)
    }
}

/** 底部动作文字按钮。 */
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
