package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PlaybackBridge
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.ArtistRef
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.ExploreApi
import cn.spw.kugou.lite.sidecar.Id3CoverWriter
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.MutableAsyncState
import cn.spw.kugou.lite.sidecar.Playlist
import cn.spw.kugou.lite.sidecar.PlaylistManage
import cn.spw.kugou.lite.sidecar.Rank
import cn.spw.kugou.lite.sidecar.Song
import cn.spw.kugou.lite.sidecar.rememberAsyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 我的歌单。
 *
 * ## 三段式分组
 *
 * 酷狗把「我喜欢」「默认收藏」都实现为**自建歌单**（`type=0`），
 * 和真正的用户自建歌单混在一起。如果平铺展示，用户很难一眼找到
 * 「我喜欢」—— 而这个恰恰是最常用的入口。
 *
 * 所以按重要度分段：
 * 1. **我的收藏夹** —— 系统歌单（我喜欢 / 默认收藏），置顶带 ♥
 * 2. **我的歌单** —— `type=0` 的用户自建
 * 3. **收藏的歌单** —— `type=1`，别人创建、我收藏的
 *
 * 需要登录（`/user/playlist` 走账号态）。未登录或 token 过期时显示
 * 引导文案而不是空列表 —— 否则用户会以为「没有歌单」而不是「需要重新登录」。
 */
/**
 * 我的音乐（原「我的歌单」）。
 *
 * ## 2026-11 改版
 *
 * 三段式分组升级为：**顶部统计卡**（我喜欢/自建/收藏 计数）+ **过滤 Tab**
 * （全部/我喜欢/自建/收藏）+ **封面网格**（每项真实封面 + 名称 + 曲目数）。
 * 工具栏右侧「＋」新建歌单（[PlaylistManage.create]），自建歌单行尾「…」
 * 弹菜单（删除；重命名因上游 30203 暂不提供，见裁决 R1）。
 *
 * ## 为什么仍按 listid 识别系统歌单
 *
 * 酷狗把「我喜欢」「默认收藏」都实现为自建歌单（`type=0`），只有 listid
 * 固定（我喜欢=2 / 默认收藏=1）。按名字识别会被用户改名破坏。
 *
 * ## 为什么删除后不回读
 *
 * `/playlist/del` 成功后读缓存有 3–8 秒延迟（实测），立即回读会看到旧数据。
 * UI 先本地剔除再后台 [PlaylistManage.verifyGone] 轮询确认，失败才回滚提示。
 *
 * ## 2026-12-12 修订：失败 ≠ 空、删除后真的消失
 *
 * - 「我的歌单」第 1 页失败时改成 [KugouApi.userPlaylistsResult] 的 `failed` 分支：
 *   给出「加载失败，点击重试」/ 登录引导。此前失败也是空列表，界面显示「暂无歌单」，
 *   用户会以为账号里的歌单没了。
 * - 删除成功后立刻从界面上剔除这一项（见 `locallyRemoved`）。旧实现在删除成功后
 *   马上 `reload`：服务端读缓存延迟 3–8 秒、边车又把 2 分钟前的列表缓存着，
 *   于是刚删的歌单原样回到网格里。现在回读确认之后再重拉一次对齐服务端。
 */
@Composable
fun PlaylistPage() {
    val c = KugouTheme.colors
    val state = rememberAsyncState<KugouApi.UserPlaylistsResult>()
    var reload by remember { mutableStateOf(0) }
    var filter by remember { mutableStateOf(0) }              // 0全部 1我喜欢 2自建 3收藏
    var searchQuery by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    if (importing) {
        ImportPlaylistSheet(
            onClose = { importing = false },
            onRefreshPlaylists = { reload++ },
        )
    }
    /** 等待二次确认删除的歌单 listid（null = 无待确认）。 */
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    val locallyRemoved = PlaylistLocalRemovalStore.locallyRemoved
    var lastGood by remember { mutableStateOf<KugouApi.UserPlaylistsResult?>(null) }

    LaunchedEffect(state.value) {
        val fresh = (state.value as? Async.Success)?.value ?: return@LaunchedEffect
        lastGood = fresh
        PlaylistLocalRemovalStore.onFreshResult()
    }
    LaunchedEffect(reload) { state.load { KugouApi.userPlaylistsResult() } }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gridCols = coverGridColumns((maxWidth - 56.dp).value.coerceAtLeast(320f))
        val twoColShortcuts = maxWidth >= 580.dp

        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val s = state.value
            val result = (s as? Async.Success)?.value ?: lastGood
            when (result) {
                null -> when (s) {
                    is Async.Failure -> StatusBlock("加载失败：${s.message}，点击重试", onRetry = { reload++ })
                    else -> StatusBlock("正在加载我的歌单…")
                }
                else -> {
                    val list = result.playlists.filterNot { it.listId in locallyRemoved }
                    when {
                        result.failed && list.isEmpty() -> StatusBlock(
                            if (KugouApi.lastNeedsLogin) "需要登录酷狗账号（token 可能已过期），点击重试"
                            else "加载失败：${KugouApi.lastError ?: "未知错误"}，点击重试",
                            onRetry = { reload++ },
                        )
                        else -> {
                            // 系统歌单（我喜欢 listid=2 / 默认收藏 listid=1）
                            val system = list.filter { it.isFavorites || it.listId == "1" }
                            val own = list.filter { it.isOwn && !system.contains(it) }
                            val collected = list.filter { !it.isOwn }

                            // 同步右侧悬浮竖向栏
                            LaunchedEffect(filter, list.size, own.size, collected.size) {
                                HubRailState.update(
                                    ownerKey = "playlists",
                                    newItems = listOf(
                                        HubRailItem(
                                            label = "全部",
                                            count = list.size,
                                            selected = filter == 0,
                                            onClick = { filter = 0 },
                                        ),
                                        HubRailItem(
                                            label = "我喜欢",
                                            count = system.firstOrNull { it.isFavorites }?.songCount,
                                            selected = filter == 1,
                                            onClick = { filter = 1 },
                                        ),
                                        HubRailItem(
                                            label = "自建",
                                            count = own.size,
                                            selected = filter == 2,
                                            onClick = { filter = 2 },
                                        ),
                                        HubRailItem(
                                            label = "收藏",
                                            count = collected.size,
                                            selected = filter == 3,
                                            onClick = { filter = 3 },
                                        ),
                                        HubRailItem(
                                            label = "云盘",
                                            selected = filter == 4,
                                            onClick = { filter = 4 },
                                        ),
                                        HubRailItem(
                                            label = "新建",
                                            icon = HubAddIcon,
                                            isAction = true,
                                            onClick = {
                                                creating = !creating
                                                newName = ""
                                                notice = null
                                            },
                                        ),
                                    ),
                                )
                            }

                            val shownBase: List<Playlist> = when (filter) {
                                1 -> system
                                2 -> own
                                3 -> collected
                                else -> list
                            }
                            val trimmedQuery = searchQuery.trim()
                            val shown: List<Playlist> = remember(shownBase, trimmedQuery) {
                                if (trimmedQuery.isEmpty()) shownBase
                                else {
                                    val q = trimmedQuery.lowercase(Locale.ROOT)
                                    shownBase.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                                }
                            }
                            val filterLabel = when (filter) {
                                1 -> "我喜欢"
                                2 -> "自建歌单"
                                3 -> "收藏歌单"
                                4 -> "酷狗云盘"
                                else -> "全部歌单"
                            }

                            // 顶部工具栏：分类统计 + 新建入口 + 导入 + 云盘 + 页内搜索框
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, top = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BasicText(
                                        text = if (filter == 4) "酷狗云盘" else if (trimmedQuery.isEmpty()) "$filterLabel · ${shownBase.size}" else "匹配 ${shown.size} / ${shownBase.size}",
                                        style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                                    )
                                    Row(
                                        modifier = Modifier
                                            .height(30.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(if (creating) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.07f))
                                            .border(
                                                1.dp,
                                                if (creating) c.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.10f),
                                                RoundedCornerShape(15.dp),
                                            )
                                            .clickable {
                                                creating = !creating
                                                newName = ""
                                                notice = null
                                            }
                                            .padding(horizontal = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        KugouIcon(HubAddIcon, size = 13.dp, tint = c.text)
                                        BasicText(
                                            text = "新建",
                                            style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .height(30.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(if (importing) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.07f))
                                            .border(
                                                1.dp,
                                                if (importing) c.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.10f),
                                                RoundedCornerShape(15.dp),
                                            )
                                            .clickable { importing = true }
                                            .padding(horizontal = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        BasicText(
                                            text = "导入",
                                            style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .height(30.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(if (filter == 4) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.07f))
                                            .border(
                                                1.dp,
                                                if (filter == 4) c.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.10f),
                                                RoundedCornerShape(15.dp),
                                            )
                                            .clickable { filter = if (filter == 4) 0 else 4 }
                                            .padding(horizontal = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        BasicText(
                                            text = "云盘",
                                            style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        )
                                    }
                                }
                                AppleInlineSearchBox(
                                    query = searchQuery,
                                    onQueryChange = { searchQuery = it },
                                    placeholder = "搜索我的歌单",
                                    modifier = Modifier.widthIn(min = 160.dp, max = 230.dp),
                                )
                            }

                            // 新建歌单输入卡片
                            if (creating) {
                                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(36.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color.White.copy(alpha = 0.06f))
                                                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                                                .padding(horizontal = 12.dp),
                                            contentAlignment = Alignment.CenterStart,
                                        ) {
                                            InlineField(
                                                value = newName,
                                                placeholder = "输入新歌单名称",
                                                onValueChange = { newName = it },
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .height(34.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color.White.copy(alpha = 0.07f))
                                                .clickable {
                                                    creating = false
                                                    newName = ""
                                                }
                                                .padding(horizontal = 14.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            BasicText(
                                                text = "取消",
                                                style = TextStyle(color = c.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                            )
                                        }
                                        val canSubmit = !busy && newName.isNotBlank()
                                        Box(
                                            modifier = Modifier
                                                .height(34.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(if (canSubmit) c.accent else Color.White.copy(alpha = 0.06f))
                                                .clickable(enabled = canSubmit) {
                                                    busy = true
                                                    val name = newName.trim()
                                                    ApiExec.runInteractive(scope = "user:playlist", onResult = {
                                                        busy = false
                                                        if (it.getOrNull() == null) {
                                                            notice = if (KugouApi.lastNeedsLogin) "请先登录" else "创建失败"
                                                        } else {
                                                            creating = false
                                                            newName = ""
                                                            reload++
                                                        }
                                                    }) { PlaylistManage.create(name) }
                                                }
                                                .padding(horizontal = 16.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            BasicText(
                                                text = if (busy) "创建中…" else "确定",
                                                style = TextStyle(
                                                    color = if (canSubmit) Color.White else c.faint,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }

                            notice?.let { msg ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White.copy(alpha = 0.07f))
                                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                                        .clickable { notice = null }
                                        .padding(horizontal = 14.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BasicText(
                                        text = msg,
                                        style = TextStyle(color = c.text, fontSize = 13.sp),
                                        modifier = Modifier.weight(1f),
                                    )
                                    BasicText(
                                        text = "×",
                                        style = TextStyle(color = c.muted, fontSize = 14.sp),
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }

                            if (result.failed) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White.copy(alpha = 0.07f))
                                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                                        .clickable { reload++ }
                                        .padding(horizontal = 14.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BasicText(
                                        text = "列表刷新失败（${KugouApi.lastError ?: "网络异常"}），显示的是上一次的结果，点击重试",
                                        style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                                    )
                                }
                            }

                            // 分组封面网格（filter == 4 时切换为酷狗云盘列表）
                            if (filter == 4) {
                                CloudDrivePanel(searchQuery = searchQuery)
                            } else if (shown.isEmpty()) {
                                StatusBlock(
                                    if (trimmedQuery.isNotEmpty()) "未找到与「$trimmedQuery」匹配的歌单"
                                    else "这里还没有歌单",
                                )
                            } else {
                                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        gridRows(shown, gridCols).forEach { row ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                row.forEach { pl ->
                                                    Box(Modifier.weight(1f)) {
                                                        CoverGridCard(
                                                            coverUrl = pl.coverAt(300),
                                                            title = pl.name,
                                                            subtitle = if (pl.isFavorites) "我喜欢 · ${pl.songCount} 首" else "${pl.songCount} 首",
                                                            modifier = Modifier.fillMaxWidth(),
                                                        ) { PageNav.openPlaylist(pl.id, pl.name, pl.songCount, pl.listId, pl.coverAt(480).orEmpty()) }

                                                        if (pl.isOwn && !system.contains(pl)) {
                                                            if (pendingDeleteId == pl.listId) {
                                                                Row(
                                                                    modifier = Modifier
                                                                        .matchParentSize()
                                                                        .clip(RoundedCornerShape(10.dp))
                                                                        .background(Color.Black.copy(alpha = 0.68f))
                                                                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(10.dp)),
                                                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                                                    verticalAlignment = Alignment.CenterVertically,
                                                                ) {
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .clip(RoundedCornerShape(8.dp))
                                                                            .background(Color.White.copy(alpha = 0.14f))
                                                                            .clickable { pendingDeleteId = null }
                                                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                                                    ) {
                                                                        BasicText(
                                                                            text = "取消",
                                                                            style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                                        )
                                                                    }
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .clip(RoundedCornerShape(8.dp))
                                                                            .background(c.danger.copy(alpha = 0.88f))
                                                                            .clickable(enabled = !busy) {
                                                                                busy = true
                                                                                val id = pl.listId
                                                                                val nm = pl.name
                                                                                ApiExec.runInteractive(scope = "user:playlist", onResult = { res ->
                                                                                    val ok = res.getOrDefault(false)
                                                                                    busy = false
                                                                                    pendingDeleteId = null
                                                                                    notice = when {
                                                                                        !ok && KugouApi.lastNeedsLogin -> "请先登录"
                                                                                        !ok -> "删除失败：${KugouApi.lastError ?: "未知原因"}"
                                                                                        else -> "已删除「$nm」"
                                                                                    }
                                                                                    if (ok) {
                                                                                        PlaylistLocalRemovalStore.markRemoved(id)
                                                                                        Thread {
                                                                                            try {
                                                                                                val gone = PlaylistManage.verifyGone(id)
                                                                                                if (!gone) {
                                                                                                    notice = "「$nm」服务端尚未确认删除，请稍后刷新确认"
                                                                                                }
                                                                                            } finally {
                                                                                                PlaylistLocalRemovalStore.finishVerify(id)
                                                                                            }
                                                                                            PlaylistLocalRemovalStore.requestUnhideOnFresh()
                                                                                            reload++
                                                                                        }.apply { isDaemon = true }.start()
                                                                                    }
                                                                                }) {
                                                                                    PlaylistManage.delete(id, pl.type)
                                                                                }
                                                                            }
                                                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                                                    ) {
                                                                        BasicText(
                                                                            text = if (busy) "删除中…" else "确认删除",
                                                                            style = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                                        )
                                                                    }
                                                                }
                                                            } else {
                                                                Box(
                                                                    modifier = Modifier
                                                                        .align(Alignment.TopEnd)
                                                                        .padding(6.dp)
                                                                        .size(26.dp)
                                                                        .clip(RoundedCornerShape(8.dp))
                                                                        .background(Color.Black.copy(alpha = 0.45f))
                                                                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
                                                                        .clickable { pendingDeleteId = pl.listId },
                                                                    contentAlignment = Alignment.Center,
                                                                ) {
                                                                    KugouIcon(GameIcons.Trash, size = 13.dp, tint = Color.White.copy(alpha = 0.88f))
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                repeat(gridCols - row.size) { Spacer(Modifier.weight(1f)) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 账号快捷入口：签到日历 + 听歌数据（宽屏双列并排，窄屏纵向堆叠）
                    val monthPrefix = java.time.LocalDate.now().let {
                        "${it.year}-${it.monthValue.toString().padStart(2, '0')}"
                    }
                    val signedCount = cn.spw.kugou.lite.sidecar.WelfareApi
                        .signedDays(AuthStore.userId.orEmpty())
                        .count { it.startsWith(monthPrefix) }

                    if (twoColShortcuts) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AccountShortcutCard(
                                icon = GameIcons.Daily,
                                title = "签到日历",
                                subtitle = "本月已打卡 $signedCount 天 · 领畅听/概念版 VIP",
                                onClick = { PageNav.go(KugouLiteTab.Welfare) },
                                modifier = Modifier.weight(1f),
                            )
                            AccountShortcutCard(
                                icon = GameIcons.Chart,
                                title = "听歌数据",
                                subtitle = "听歌等级 · 排行 · 音乐偏好 · 已购 · 动态",
                                onClick = { PageNav.openUserStats() },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            AccountShortcutCard(
                                icon = GameIcons.Daily,
                                title = "签到日历",
                                subtitle = "本月已打卡 $signedCount 天 · 领畅听/概念版 VIP",
                                onClick = { PageNav.go(KugouLiteTab.Welfare) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            AccountShortcutCard(
                                icon = GameIcons.Chart,
                                title = "听歌数据",
                                subtitle = "听歌等级 · 排行 · 音乐偏好 · 已购 · 动态",
                                onClick = { PageNav.openUserStats() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 我的音乐页快捷入口玻璃卡（签到日历 / 听歌数据）。 */
@Composable
private fun AccountShortcutCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = KugouTheme.colors
    SaltCard(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.accent.copy(alpha = 0.14f))
                    .border(1.dp, c.accent.copy(alpha = 0.24f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                KugouIcon(icon, size = 18.dp, tint = c.accent)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    text = title,
                    style = TextStyle(color = c.text, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = subtitle,
                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint)
        }
    }
}

/** 行内单行输入框（新建歌单名；失焦/回车不额外处理，由「确定」提交）。 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun InlineField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    androidx.compose.foundation.text.BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(
            color = KugouTheme.colors.text,
            fontSize = 14.sp,
        ),
        cursorBrush = androidx.compose.ui.graphics.SolidColor(KugouTheme.colors.accent),
        modifier = modifier,
        decorationBox = { inner ->
            if (value.isEmpty()) {
                Text3(text = placeholder, color = KugouTheme.colors.faint)
            }
            inner()
        },
    )
}

/**
 * 一段状态提示（加载中/失败/空）。给了 [onRetry] 时整张卡可点，文案应自带「点击重试」。
 *
 * 失败态必须有重试入口：以前只显示一行「加载失败」，用户只能退出页面再进来。
 */
@Composable
private fun StatusBlock(text: String, onRetry: (() -> Unit)? = null) {
    SaltCard(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .let { if (onRetry != null) it.clickable { onRetry() } else it },
    ) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text3(text, color = KugouTheme.colors.muted)
        }
    }
}

/** 排行榜列表（Apple Music + SaltUI 通透重构：自适应封面画廊 + 页内实时搜索）。 */
@Composable
fun RankPage() {
    val c = KugouTheme.colors
    val state = rememberAsyncState<List<Rank>?>()
    var reload by remember { mutableStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    LaunchedEffect(reload) { state.load { KugouApi.ranks() } }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = coverGridColumns((maxWidth - 56.dp).value.coerceAtLeast(320f))

        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val s = state.value) {
                is Async.Idle, is Async.Loading -> StatusBlock("正在加载排行榜…")
                is Async.Failure -> StatusBlock("加载失败：${s.message}，点击重试", onRetry = { reload++ })
                is Async.Success -> {
                    val list = s.value
                    when {
                        list == null -> StatusBlock(
                            if (KugouApi.lastNeedsLogin) "需要登录酷狗账号，点击重试"
                            else "加载失败：${KugouApi.lastError ?: "未知错误"}，点击重试",
                            onRetry = { reload++ },
                        )
                        list.isEmpty() -> StatusBlock("暂无榜单")
                        else -> {
                            val trimmedQuery = searchQuery.trim()
                            val filtered = remember(list, trimmedQuery) {
                                if (trimmedQuery.isEmpty()) list
                                else {
                                    val q = trimmedQuery.lowercase(Locale.ROOT)
                                    list.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 20.dp, end = 16.dp, top = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(
                                    text = if (trimmedQuery.isEmpty()) "全部榜单 · ${list.size} 个" else "匹配 ${filtered.size} / ${list.size} 个",
                                    style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                                )
                                AppleInlineSearchBox(
                                    query = searchQuery,
                                    onQueryChange = { searchQuery = it },
                                    placeholder = "搜索排行榜",
                                    modifier = Modifier.widthIn(min = 160.dp, max = 230.dp),
                                )
                            }

                            if (filtered.isEmpty()) {
                                StatusBlock("未找到与「$trimmedQuery」匹配的榜单")
                            } else {
                                SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        gridRows(filtered, cols).forEach { row ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                row.forEach { r ->
                                                    CoverGridCard(
                                                        coverUrl = r.coverUrl?.replace("{size}", "300"),
                                                        title = r.name,
                                                        subtitle = if (r.songCount > 0) "${r.songCount} 首" else "榜单",
                                                        modifier = Modifier.weight(1f),
                                                    ) { PageNav.openRank(r.id, r.name) }
                                                }
                                                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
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

/**
 * 每日推荐（Apple Music + SaltUI 通透重构）：
 * - 分段胶囊 `AppleSegmentedPills`（今日 / 风格推荐 / 历史）+ 播放全部 + 页内实时搜索；
 * - 风格推荐采用玻璃质感胶囊 chips；历史支持按日回看与快速返回。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DailyPage() {
    val c = KugouTheme.colors
    val today = rememberAsyncState<List<Song>?>()
    val style = rememberAsyncState<List<Song>>()
    val history = rememberAsyncState<List<ExploreApi.EverydayDay>>()
    var tab by remember { mutableStateOf(0) }
    var styleTag by remember { mutableStateOf("S14") }
    var pickedDay by remember { mutableStateOf<ExploreApi.EverydayDay?>(null) }
    var searchQuery by remember(tab, styleTag, pickedDay) { mutableStateOf("") }
    var todayRetry by remember { mutableStateOf(0) }
    var styleRetry by remember { mutableStateOf(0) }
    var historyRetry by remember { mutableStateOf(0) }

    LaunchedEffect(todayRetry) { today.load { KugouApi.dailyRecommend() } }
    LaunchedEffect(styleTag, styleRetry) { style.load { ExploreApi.styleRecommend(styleTag) } }
    LaunchedEffect(historyRetry) { history.load { ExploreApi.everydayHistory() } }

    val activeSongs: List<Song> = when (tab) {
        0 -> (today.value as? Async.Success)?.value.orEmpty()
        1 -> (style.value as? Async.Success)?.value.orEmpty()
        else -> pickedDay?.songs.orEmpty()
    }
    val trimmedQuery = searchQuery.trim()

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showAlbum = maxWidth.value >= TABLE_ALBUM_MIN_WIDTH_DP

        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 顶部工具栏：分段胶囊 + 播放全部 + 实时搜索框
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppleSegmentedPills(
                        tabs = listOf("今日", "风格推荐", "历史"),
                        selected = tab,
                        onSelect = { tab = it },
                    )
                    if (activeSongs.isNotEmpty()) {
                        AppleHeroActionButton(
                            text = "播放全部",
                            icon = GameIcons.Play,
                            primary = true,
                            onDark = false,
                            onClick = { playSongsFromQueue(activeSongs, 0, sourceLabel = "每日推荐", sourceAction = { PageNav.openDaily() }) },
                        )
                    }
                }
                AppleInlineSearchBox(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    placeholder = if (tab == 2 && pickedDay == null) "搜索推荐日期" else "搜索推荐歌曲",
                    modifier = Modifier.widthIn(min = 150.dp, max = 230.dp),
                )
            }

            when (tab) {
                0 -> SongTableState(
                    state = today.value,
                    emptyText = "今日暂无推荐",
                    showAlbum = showAlbum,
                    searchQuery = trimmedQuery,
                    onRetry = { todayRetry++ },
                )
                1 -> {
                    val styles = listOf("S14" to "华语流行", "S13" to "欧美", "S15" to "日语", "S16" to "韩语")
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        styles.forEach { (id, label) ->
                            val selected = id == styleTag
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
                                    .border(
                                        1.dp,
                                        if (selected) c.accent.copy(alpha = 0.50f) else Color.White.copy(alpha = 0.09f),
                                        RoundedCornerShape(999.dp),
                                    )
                                    .clickable { styleTag = id }
                                    .padding(horizontal = 13.dp, vertical = 5.dp),
                            ) {
                                BasicText(
                                    text = label,
                                    style = TextStyle(
                                        color = if (selected) c.text else c.muted,
                                        fontSize = 12.5.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    SongTableState(
                        state = style.value,
                        emptyText = "该风格暂无推荐",
                        showAlbum = showAlbum,
                        searchQuery = trimmedQuery,
                        onRetry = { styleRetry++ },
                    )
                }
                else -> {
                    when (val hs = history.value) {
                        is Async.Idle, is Async.Loading -> StatusBlock("正在加载推荐历史…")
                        is Async.Failure -> StatusBlock("加载失败：${hs.message}，点击重试", onRetry = { historyRetry++ })
                        is Async.Success -> {
                            val days = hs.value
                            val day = pickedDay
                            if (day == null) {
                                val filteredDays = remember(days, trimmedQuery) {
                                    if (trimmedQuery.isEmpty()) days
                                    else {
                                        val q = trimmedQuery.lowercase(Locale.ROOT)
                                        days.filter { it.title.lowercase(Locale.ROOT).contains(q) }
                                    }
                                }
                                when {
                                    days.isEmpty() -> StatusBlock("暂无推荐历史")
                                    filteredDays.isEmpty() -> StatusBlock("未找到与「$trimmedQuery」匹配的推荐日期")
                                    else -> SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                            filteredDays.forEach { d ->
                                                CollectionRow(
                                                    coverUrl = d.songs.firstOrNull()?.coverUrl(240),
                                                    title = d.title,
                                                    subtitle = "${d.songs.size} 首",
                                                    onClick = { pickedDay = d },
                                                )
                                            }
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .height(30.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(Color.White.copy(alpha = 0.08f))
                                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(15.dp))
                                            .clickable { pickedDay = null }
                                            .padding(horizontal = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        KugouIcon(GameIcons.Prev, size = 12.dp, tint = c.text)
                                        BasicText(
                                            text = "返回日期",
                                            style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        )
                                    }
                                    BasicText(
                                        text = "${day.title} · ${day.songs.size} 首",
                                        style = TextStyle(color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                SongTableState(
                                    state = Async.Success(day.songs),
                                    emptyText = "该日无曲目",
                                    showAlbum = showAlbum,
                                    searchQuery = trimmedQuery,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 歌曲表格状态渲染（Daily 页内部复用，支持页内搜索与重试）。 */
@Composable
private fun SongTableState(
    state: Async<List<Song>?>,
    emptyText: String,
    showAlbum: Boolean = true,
    searchQuery: String = "",
    onRetry: (() -> Unit)? = null,
) {
    when (val s = state) {
        is Async.Idle, is Async.Loading -> StatusBlock("正在加载…")
        is Async.Failure -> StatusBlock("加载失败：${s.message}，点击重试", onRetry = onRetry)
        is Async.Success -> {
            val list = s.value
            when {
                list == null -> StatusBlock(
                    if (KugouApi.lastNeedsLogin) "需要登录酷狗账号，点击重试"
                    else "加载失败：${KugouApi.lastError ?: "未知错误"}，点击重试",
                    onRetry = onRetry,
                )
                list.isEmpty() -> StatusBlock(emptyText)
                else -> {
                    val filteredIndexed = remember(list, searchQuery) {
                        if (searchQuery.isEmpty()) {
                            list.mapIndexed { idx, song -> idx to song }
                        } else {
                            val q = searchQuery.lowercase(Locale.ROOT)
                            list.mapIndexedNotNull { idx, song ->
                                val hit = song.title.lowercase(Locale.ROOT).contains(q) ||
                                    song.singer.lowercase(Locale.ROOT).contains(q) ||
                                    (song.albumName?.lowercase(Locale.ROOT)?.contains(q) == true)
                                if (hit) idx to song else null
                            }
                        }
                    }
                    if (filteredIndexed.isEmpty()) {
                        StatusBlock("未找到与「$searchQuery」匹配的歌曲")
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            filteredIndexed.forEach { (origIdx, song) ->
                                DataTableRow(
                                    index = String.format(Locale.ROOT, "%02d", origIdx + 1),
                                    coverUrl = song.coverUrl(120),
                                    title = song.title,
                                    subtitle = song.singer,
                                    album = song.albumName,
                                    duration = song.durationText,
                                    showAlbum = showAlbum,
                                    onRowClick = { playSongsFromQueue(list, origIdx, sourceLabel = "每日推荐", sourceAction = { PageNav.openDaily() }) },
                                    favorite = song,
                                    onMv = { requestMv(song) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}


/**
 * 通用的「从列表点歌」流程，供所有页面共用。
 *
 * ```
 * 取流 → 下载到本地缓存（含封面/歌词）→ 建立整条播放队列 → 播放
 * ```
 *
 * 集中在一处的好处：以后改进播放链路（比如预取下一首、音质重试）
 * 只需要改这里，不用同步改四个页面。
 */
/** 当前宿主播放队列的来源分类（用于拼接墙严格跟随来源补充新歌）。 */
internal enum class ActiveQueueSource {
    PersonalFm,
    Discover,
    Other,
}

/** 点歌代号：连点切歌时，旧点歌任务即使在网络回调临界点也绝不覆盖新选中的歌曲。 */
private val playPickGen = java.util.concurrent.atomic.AtomicLong(0L)

internal fun playSongsFromQueue(
    queue: List<Song>,
    index: Int,
    needMore: (() -> Unit)? = null,
    // 注意：onUnplayable 必须放在最后一个**具名**参数之后仍安全，
    // 但为了不破坏既有调用点的尾随 lambda（它们传的是 needMore），
    // 已在下方把所有调用点改成具名参数。
    onUnplayable: ((Song, String) -> Unit)? = null,
    queueSource: ActiveQueueSource = ActiveQueueSource.Other,
    sourceLabel: String? = null,
    sourceAction: (() -> Unit)? = null,
) {
    val song = queue.getOrNull(index) ?: return
    // 切换播放源时同步更新全局队列来源标记、展示名与跳转回调（默认 Other，防止歌单播放被误当成 FM/刷歌推荐）
    DiscoverSession.activeQueueSource = queueSource
    DiscoverSession.activeQueueSourceLabel = when {
        !sourceLabel.isNullOrBlank() -> sourceLabel.trim()
        queueSource == ActiveQueueSource.PersonalFm -> "私人 FM"
        queueSource == ActiveQueueSource.Discover -> "刷歌推荐"
        else -> ""
    }
    DiscoverSession.activeQueueSourceAction = sourceAction
    // D3（真机缺陷 2026-11-28）：同一次点击被 Compose 重组触发两次回调
    // （21:52:36.058 与 .188 两条「点歌」日志），两条流水线并发跑：重复取流、
    // 重复下载 24MB、并发收尾互相删文件、重复建队。窗口内重复调用直接忽略。
    // 签名用首尾 hash + 尺寸 + 下标：同歌单同位置的重复点击才互斥，
    // 不同歌单/不同歌不拦。
    val pickKey = queue.size.toString() + ":" + (queue.firstOrNull()?.hash ?: "") +
        ":" + (queue.lastOrNull()?.hash ?: "") + ":" + index
    if (!PickGuard.shouldProceed(pickKey)) {
        Diag.info("[page] 忽略重复点歌回调：「${song.title}」（防抖窗口内）")
        return
    }
    Diag.info("[page] 点歌「${song.title}」- ${song.singer}（${index + 1}/${queue.size}）")
    // 缓冲条从点击这一刻开始管这首歌：下面整段（取流 → 下载 → 建队）都发生在切歌监听
    // 启动**之前**，不能靠轮询；各出口统一在 finally 里交回（end）。见 BufferIndicator.begin。
    val pickedTrackId = cn.spw.kugou.lite.sidecar.trackIdOf(song)
    val myPickGen = playPickGen.incrementAndGet()
    cn.spw.kugou.lite.host.PlaybackNoticeBar.clear()
    cn.spw.kugou.lite.host.BufferIndicator.beginPicked(pickedTrackId)
    ApiExec.runInteractive(
        scope = "play:pick",
        cancelPreviousInScope = true,
        interruptBackground = true,
        onResult = { result ->
            if (playPickGen.get() != myPickGen) return@runInteractive
            result.onFailure {
                Diag.warn("[page] 播放流程异常：${it.message}")
                cn.spw.kugou.lite.host.BufferIndicator.clear()
            }
        },
        isStale = { playPickGen.get() != myPickGen },
    ) {
        try {
            val stream = KugouApi.streamUrl(song)
            if (playPickGen.get() != myPickGen) return@runInteractive
            if (stream == null) {
                val reason = KugouApi.lastError ?: "未知原因"
                Diag.warn("[page] 取流失败：$reason")

                // 先看本地缓存（N09）：离线 / 风控 / 未登录时，已缓存的歌完全能播。
                // 早期这里直接 return，导致「点了没反应」，用户以为插件坏了。
                val cached = AudioCache.localFileOrNull(song)
                if (cached != null) {
                    Diag.info("[page] 取流失败但命中本地缓存，直接播放「${song.title}」")
                    // duringPick：建队到登记之间监听不碰点选的那首（见 TrackWatcher.duringPick）
                    TrackWatcher.duringPick(pickedTrackId) {
                        val okLocal = PlaybackBridge.playQueue(
                            queue, index, { s -> KugouApi.streamUrl(s) }, cached,
                        )
                        if (!okLocal) {
                            // 本地文件已就绪，不需要真实流地址
                            PlaybackBridge.play(
                                song,
                                cn.spw.kugou.lite.sidecar.StreamInfo(
                                    url = "",
                                    backupUrls = emptyList(),
                                    bitRate = 0,
                                    fileSize = 0,
                                    extName = "mp3",
                                    durationSec = 0,
                                ),
                                cached,
                            )
                        }
                        TrackWatcher.updateQueue(queue, index, needMore)
                        TrackWatcher.start()
                    }
                    return@runInteractive
                }

                // 无缓存可用：必须让用户知道为什么没反应（N09）。
                // 按失败类型推到播放栏上方悬浮胶囊（全页面共用，不挤占页面正文），风控时同步拉起内置验证弹窗。
                val isRisk = KugouApi.lastRiskControl
                val isLogin = KugouApi.lastNeedsLogin
                val riskEventId = KugouApi.lastRiskEventId
                val kind = classifyPlayFailure(reason, riskControl = isRisk, needsLogin = isLogin)
                val retryPick: () -> Unit = {
                    playSongsFromQueue(
                        queue = queue,
                        index = index,
                        needMore = needMore,
                        onUnplayable = onUnplayable,
                        sourceLabel = sourceLabel,
                        sourceAction = sourceAction,
                        queueSource = queueSource,
                    )
                }
                when (kind) {
                    PlayFailureKind.RiskControl -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "触发酷狗安全验证（20028），验证后可播放「${song.title}」",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Warning,
                            actionLabel = "立即验证",
                            onAction = {
                                SecurityVerifyState.open(
                                    eventId = riskEventId,
                                    songTitle = song.title,
                                    onVerifiedRetry = retryPick,
                                )
                            },
                        )
                        SecurityVerifyState.open(
                            eventId = riskEventId,
                            songTitle = song.title,
                            onVerifiedRetry = retryPick,
                        )
                    }
                    PlayFailureKind.LoginExpired -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "登录态已失效或未登录，请重新登录后播放",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Accent,
                            actionLabel = "去登录",
                            onAction = { PageNav.go(KugouLiteTab.Login) },
                        )
                    }
                    PlayFailureKind.Transient -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "暂时无法播放「${song.title}」：$reason",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                        )
                    }
                    PlayFailureKind.NoCopyright -> {
                        cn.spw.kugou.lite.host.PlaybackNoticeBar.show(
                            text = "「${song.title}」暂无版权或受权限限制（$reason）",
                            tone = cn.spw.kugou.lite.host.MiniNoticeTone.Neutral,
                        )
                    }
                }
                // 仍回调页面，便于歌单详情页仅对真无版权曲目打标
                onUnplayable?.invoke(song, reason)
                return@runInteractive
            }
            // 先取歌词，再让 AudioCache 一并补齐（音频 + 封面 + 逐字歌词）
            val lrc = runCatching {
                KugouApi.lyricByHash(KugouApi.lyricKeyFor(song.hash, song.albumAudioId), song.title, song.singer)
            }.getOrNull()
            // **立刻**登记给宿主扩展点：宿主在 setPlaybackQueue 之后马上就会问歌词，
            // 不能等到 ensureLocal 里的下载路径（那要等这首真正开始下载）。
            cn.spw.kugou.lite.host.LyricsRegistry.put(
                cn.spw.kugou.lite.sidecar.trackIdOf(song),
                lrc,
            )
            val local = AudioCache.ensureLocal(song, stream, lrc) { fraction ->
                cn.spw.kugou.lite.host.BufferIndicator.download(pickedTrackId, fraction)
            }
            if (local == null) {
                // D4（真机缺陷 2026-11-28）：HTTP 直链（酷狗 CDN）有时效/防盗链，
                // 宿主播失败会静默跳下一首，用户只看到「没播出来」。这里把
                // 回退事实与风险显式落日志（R22），真机排查不再断链。
                Diag.warn(
                    "[page] 本地缓存失败，回退 HTTP 直链「${song.title}」：" +
                        "CDN 直链有时效/防盗链，宿主播放失败会静默跳歌；" +
                        "若复现请对照 [cache] 全部地址下载失败 / 等待并发下载超时",
                )
            }

            if (playPickGen.get() != myPickGen) return@runInteractive
            // duringPick：建队到登记之间监听不碰点选的那首（见 TrackWatcher.duringPick）
            TrackWatcher.duringPick(pickedTrackId) {
                val ok = PlaybackBridge.playQueue(queue, index, { s -> KugouApi.streamUrl(s) }, local)
                if (!ok) {
                    Diag.warn("[page] 建立队列失败，回退单曲播放")
                    PlaybackBridge.play(song, stream, local)
                }
                // 登记队列并启动切歌监听（带续拉回调：队列快播完时自动拉下一批）
                TrackWatcher.updateQueue(queue, index, needMore)
                TrackWatcher.start()
            }
        } finally {
            // 仅在仍是当前点歌代号时结束缓冲条，避免被新点歌打断的旧任务误清掉新歌的缓冲提示
            if (playPickGen.get() == myPickGen) {
                cn.spw.kugou.lite.host.BufferIndicator.end(pickedTrackId)
            }
        }
    }
}

/**
 * 点歌的统一入口（列表内点击）。
 *
 * @param queue 当前列表的全部歌曲（用于建队列）
 * @param index 被点击的曲目在列表中的下标
 */
private fun onSongPicked(queue: List<Song>, index: Int) = playSongsFromQueue(queue, index)

/**
 * 收藏按钮（T1#1 转正）。
 *
 * ## 交互：点击 = 喜欢，长按 = 加入歌单
 *
 * 长按而不是右键：与酷狗移动端「长按更多」一致，宿主也没有稳定的右键菜单
 * 包装（SaltUi 未暴露 ContextMenu）。长按打开 [PlaylistPickerSheet]，
 * 由用户勾选要加入（或移除）的自建歌单。
 *
 * ## 为什么用字符
 *
 * 宿主图标组件类名被混淆，跨版本不稳定。用字符 ♡/♥ 兼容性最好，
 * 而且天然支持主题着色。
 *
 * ## 组合手势
 *
 * 用 foundation 的 combinedClickable（compose-foundation 已 compileOnly 引入），
 * 不自绘 pointerInput —— 后者需要自己处理触摸 slop 与长按时长，
 * 与宿主自带的点击语义也会打架。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun FavoriteButton(song: Song) {
    var favorited by remember(song.hash) { mutableStateOf(false) }
    var busy by remember(song.hash) { mutableStateOf(false) }
    // 长按弹层：可见性 + 当前曲（弹层内部按 hash 重置状态机）
    var pickerVisible by remember(song.hash) { mutableStateOf(false) }

    // 首次组合或快捷收藏触发时查询收藏状态（命中 KugouApi 内存缓存，零额外网络请求）
    LaunchedEffect(song.hash, FavoriteUiSync.version) {
        if (!AuthStore.isLoggedIn) return@LaunchedEffect
        favorited = withContext(Dispatchers.IO) {
            runCatching { KugouApi.isFavorite(song) }.getOrDefault(false)
        }
    }

    if (pickerVisible) {
        PlaylistPickerSheet(
            visible = pickerVisible,
            song = song,
            onDismiss = { pickerVisible = false },
        )
    }

    val heartFilled = remember {
        androidx.compose.ui.graphics.vector.ImageVector.Builder(
            name = "HeartFilled",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).addPath(
            pathData = androidx.compose.ui.graphics.vector.PathParser()
                .parsePathString("M12 21.35l-1.45-1.32C5.4 15.36 2 12.28 2 8.5 2 5.42 4.42 3 7.5 3c1.74 0 3.41.81 4.5 2.09C13.09 3.81 14.76 3 16.5 3 19.58 3 22 5.42 22 8.5c0 3.78-3.4 6.86-8.55 11.54L12 21.35z")
                .toNodes(),
            fill = androidx.compose.ui.graphics.SolidColor(Color.White),
        ).build()
    }
    val heartOutline = remember {
        androidx.compose.ui.graphics.vector.ImageVector.Builder(
            name = "HeartOutline",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).addPath(
            pathData = androidx.compose.ui.graphics.vector.PathParser()
                .parsePathString("M12 20.5l-1.35-1.23C5.8 14.88 2.5 11.9 2.5 8.5 2.5 5.85 4.6 3.75 7.25 3.75c1.55 0 3.05.72 4.02 1.86l.73.85.73-.85c.97-1.14 2.47-1.86 4.02-1.86 2.65 0 4.75 2.1 4.75 4.75 0 3.4-3.3 6.38-8.15 10.77L12 20.5z")
                .toNodes(),
            stroke = androidx.compose.ui.graphics.SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round,
            strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round,
        ).build()
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .padding(start = 6.dp)
            .size(28.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .combinedClickable(
                enabled = !busy,
                onLongClick = {
                    if (!AuthStore.isLoggedIn) {
                        Diag.warn("[ui] 加入歌单需要先登录酷狗账号")
                        return@combinedClickable
                    }
                    pickerVisible = true
                },
                onClick = {
                    if (!AuthStore.isLoggedIn) {
                        Diag.warn("[ui] 收藏需要先登录酷狗账号")
                        return@combinedClickable
                    }
                    busy = true
                    ApiExec.runInteractive(scope = "user:favorite", onResult = { r ->
                        busy = false
                        r.onSuccess { ok ->
                            if (ok) {
                                favorited = !favorited
                            } else {
                                Diag.warn("[ui] 收藏失败：${KugouApi.lastError ?: "未知原因"}")
                            }
                        }
                        r.onFailure { busy = false }
                    }) {
                        if (favorited) {
                            KugouApi.removeFromFavorites(song)
                        } else {
                            KugouApi.addToFavorites(song)
                        }
                    }
                },
            ),
    ) {
        KugouIcon(
            vector = if (favorited) heartFilled else heartOutline,
            size = 16.dp,
            tint = when {
                busy -> KugouTheme.colors.faint.copy(alpha = 0.5f)
                favorited -> KugouTheme.colors.favorite
                else -> KugouTheme.colors.muted
            },
        )
    }
}


/** 列表行（纯展示，可选点击）。 */
@Composable
internal fun ListRow(
    title: String,
    subtitle: String,
    onClick: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .let { if (onClick != null) it.clickable { onClick() } else it }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text3(text = title, color = KugouTheme.colors.text)
        if (subtitle.isNotBlank()) {
            Text3(
                text = subtitle,
                color = KugouTheme.colors.muted,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/**
 * 通用异步列表容器。
 *
 * 统一处理「加载中 / 失败 / 空 / 有数据」四种状态，避免每页重复写而漏掉某种
 * 状态（漏掉空状态是常见 bug：用户看到一片空白以为卡死）。
 *
 * [loginHint] 与 [emptyText] 分开：登录失效导致的空列表要说清楚原因，
 * 不能让用户以为是「真的没有内容」。
 */
@Composable
private fun <T> ListScaffold(
    state: MutableAsyncState<List<T>?>,
    groupTitle: String,
    emptyText: String,
    loginHint: String,
    content: @Composable (List<T>) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        SaltGroupTitle(groupTitle)
        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                when (val s = state.value) {
                    is Async.Idle, is Async.Loading -> ListRow("正在加载…", "")
                    is Async.Failure -> ListRow("加载失败：${s.message}", "")
                    is Async.Success -> {
                        val list = s.value
                        when {
                            list == null -> ListRow(
                                if (KugouApi.lastNeedsLogin) loginHint
                                else "加载失败：${KugouApi.lastError ?: "未知错误"}",
                                "",
                            )
                            list.isEmpty() -> ListRow(
                                if (KugouApi.lastNeedsLogin) loginHint else emptyText,
                                "",
                            )
                            else -> content(list)
                        }
                    }
                }
            }
        }
    }
}
