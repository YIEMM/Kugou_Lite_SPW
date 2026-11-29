package cn.spw.kugou.lite.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.QueueWallProgress
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.sidecar.Song
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 队列拼贴墙（G18）：Folia Lattice 的原生 Compose 复刻（MVP）。
 *
 * ## 布局取舍（规格许可，报告里说明）
 *
 * Folia 是「无限晶格 + 块内换齿轮 + 相机跟随」的自由画布。我们的页面挂在宿主
 * SaltScreen 滚动容器内（布局铁律：内容不能 fillMaxSize），拿不到自由视口，所以：
 * - 用 LazyVerticalGrid 自适应 4~8 列平铺（Folia 的瓷砖平铺语义）
 * - 当前曲 GridItemSpan(2) 跨 2x2 + 琥珀描边 + 「正在播放 · N」角标 + 播放/暂停键
 *   + 底部细进度条（Folia 展开卡的静帧等价物）
 * - 「相机跟随」降级为 animateScrollToItem(当前曲)（Folia panTo 的列表版）
 *
 * ## 视觉常量（FOLIA_LATTICE_ANALYSIS.md §2.2 对齐）
 *
 * - 底部黑渐变遮罩（Folia shade：透明 → 92% 黑）
 * - 角标左上 8dp、深色圆角底、当前曲琥珀色（Folia is-current accent）
 * - 歌名白粗体 + 歌手小灰字（Folia lattice-poster-copy 的层级）
 * - 已播段整体压暗（Folia lights-out 0.82 黑罩的弱化版 0.45）
 *
 * ## 实时刷新
 *
 * 队列真相源 [TrackWatcher.snapshot] 是 @Volatile 字段（非 Compose state），
 * 用 500ms 轮询读快照触发重组 —— 与 TrackWatcher 700ms 轮询同量级，开销可忽略；
 * 换来「切歌 / 追加 / 移除 / 续拉」后墙自动跟上（规格第 5 条）。
 * 播放进度同理：500ms 读 [QueueWallProgress]，只写局部 state，重组面只有进度条。
 */

/** 琥珀强调色（当前曲描边与角标；Folia Lattice 的 accent 琥珀调）。 */
internal val QueueWallAmber = Color(0xFFF5A623)

/** 已播段压暗系数（Folia lights-out 层的弱化版）。 */
private const val PLAYED_DIM_ALPHA = 0.45f

@Composable
fun QueueWallPage() {
    val c = KugouTheme.colors
    var queue by remember { mutableStateOf(TrackWatcher.snapshot()) }
    var currentId by remember { mutableStateOf(TrackWatcher.currentTrackId()) }
    var tick by remember { mutableStateOf(0) }
    // V2 沉浸模式（参考 SPW-CollageWall：墙接管整个内容区）。
    // 用全屏 Popup 覆盖层实现全屏观感，不动宿主组合树（它用 replaceComposable
    // 替换宿主页面，依赖宿主 bytecode 发现；Popup 方案零宿主依赖、退出即还原）。
    var immersive by remember { mutableStateOf(false) }

    // 队列/当前曲轮询：快照是 volatile 字段，轮询读才能实时跟上切歌与续拉
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            queue = TrackWatcher.snapshot()
            currentId = TrackWatcher.currentTrackId()
            tick++
        }
    }

    val tiles = buildQueueWallTiles(queue, currentId)

    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        // 页头：计数 + 说明
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text3(text = "队列拼贴", color = c.text, modifier = Modifier.weight(1f))
            Text3(
                text = if (queue.isEmpty()) "队列为空：先去播放一首歌" else "${queue.size} 首 · 点击瓷砖跳播",
                color = c.muted,
            )
            // 沉浸模式入口：全屏纯墙（Folia/S PW-CollageWall 观感）
            Text3(
                text = if (immersive) "⤢ 退出沉浸" else "⛶ 沉浸",
                color = if (immersive) QueueWallAmber else c.text,
                modifier = Modifier
                    .padding(start = 12.dp)
                    .clickable { immersive = !immersive },
            )
        }

        // V2：全屏沉浸覆盖层。黑色底 + 墙铺满视口；Popup 挂在窗口级，
        // 关闭即整体卸载，宿主页面原样恢复（与 CollageSurface 的 replaceComposable
        // 相比，牺牲的是「宿主页继续活着」的即时恢复，换来的是零 bytecode 依赖）。
        if (immersive) {
            androidx.compose.ui.window.Popup(
                alignment = Alignment.Center,
                onDismissRequest = { immersive = false },
                properties = androidx.compose.ui.window.PopupProperties(focusable = true),
            ) {
                QueueWallImmersiveLayer(
                    tiles = tiles,
                    queue = queue,
                    currentId = currentId,
                    keyTick = tick,
                    onExit = { immersive = false },
                )
            }
        }

        if (tiles.isEmpty()) {
            Text3(
                text = "播放队列还没有歌。从发现页、搜索或歌单里点一首即可开始。",
                color = c.faint,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
            )
            return
        }

        QueueWallGrid(tiles = tiles, queue = queue, currentId = currentId, keyTick = tick)
    }
}

/**
 * 拼贴墙 V3：模板布局（12×8 块 × 12 槽混合尺寸，参考 SPW-CollageWall）。
 *
 * 结构：LazyColumn + 每块一个定高 Box + offset 绝对放置。不用 LazyVerticalGrid
 * （跨行矩形放不出来）、不用自定义 Canvas（失去懒加载/点击命中）。
 * 接缝数学：卡宽 = round(cols*pitch) - gap（尾随 gap 归接缝），任意两卡间
 * gap 恒等，包括跨块接缝——墙恰好铺满窗口宽。
 *
 * 布局只依赖队列下标（block=i/12, slot=i%12）：跳播/切歌零重排，只有高亮移动。
 * 尾部不满 12 首的块：空槽显示占位底色（不用循环回填，重复同曲易混淆）。
 */
@Composable
internal fun QueueWallGrid(tiles: List<QueueWallTile>, queue: List<Song>, currentId: String, keyTick: Int) {
    val gridState = rememberLazyListState()

    BoxWithConstraints(Modifier.fillMaxWidth().height(QUEUE_WALL_VIEWPORT_HEIGHT_DP.dp)) {
        val density = LocalDensity.current
        val maxWidthPx = with(density) { maxWidth.roundToPx() }
        val gapPx = with(density) { 8.dp.roundToPx() }
        // pitch = (可用宽 + gap) / 12：画完 12*pitch-gap ≤ 可用宽，余数作左缘 margin
        val pitch = ((maxWidthPx + gapPx) / QueueCollageLayout.BLOCK_COLS).coerceAtLeast(gapPx + 1)
        val originX = ((maxWidthPx - (QueueCollageLayout.BLOCK_COLS * pitch - gapPx)) / 2).coerceAtLeast(0)
        val blockHeightDp = with(density) { (QueueCollageLayout.BLOCK_ROWS * pitch).toDp() }
        val blockCount = QueueCollageLayout.blockCount(tiles.size)
        fun pxToDp(px: Int) = with(density) { px.toDp() }

        androidx.compose.foundation.lazy.LazyColumn(
            state = gridState,
            modifier = Modifier.fillMaxSize(),
        ) {
            items(blockCount, key = { b -> "block-" + b + "-" + tiles.getOrNull(b * QueueCollageLayout.SLOTS_PER_BLOCK)?.title }) { b ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(blockHeightDp)
                ) {
                    val rects = QueueCollageLayout.layout(b)
                    for (slot in rects.indices) {
                        val rect = rects[slot]
                        val tile = tiles.getOrNull(b * QueueCollageLayout.SLOTS_PER_BLOCK + slot)
                        if (tile == null) {
                            // 空槽占位：比墙底色稍亮的块，表示「这里还能排歌」
                            Box(
                                Modifier
                                    .offset { IntOffset(originX + (rect.x * pitch).toInt(), (rect.y * pitch).toInt()) }
                                    .size(pxToDp((rect.cols * pitch).toInt() - gapPx), pxToDp((rect.rows * pitch).toInt() - gapPx))
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.White.copy(alpha = 0.04f)),
                            )
                            continue
                        }
                        Box(
                            Modifier
                                .offset { IntOffset(originX + (rect.x * pitch).toInt(), (rect.y * pitch).toInt()) }
                                .size(pxToDp((rect.cols * pitch).toInt() - gapPx), pxToDp((rect.rows * pitch).toInt() - gapPx)),
                        ) {
                            QueueWallTileCard(
                                tile = tile,
                                onPlay = { playSongsFromQueue(queue = queue, index = tile.queueIndex) },
                                onTogglePlay = { QueueWallProgress.togglePlayPause() },
                                onRemove = { QueueWallOps().removeAt(tile.queueIndex) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun QueueWallTileCard(
    tile: QueueWallTile,
    onPlay: () -> Unit,
    onTogglePlay: () -> Unit,
    onRemove: () -> Unit,
) {
    val c = KugouTheme.colors
    var hovered by remember { mutableStateOf(false) }
    val bitmap = rememberCover(tile.coverUrl)

    val shape = RoundedCornerShape(8.dp)
    // 压暗（V2）：普通模式沿用 V1 只压已播；沉浸模式整墙只有当前曲亮着。
    // immersive 由外层 CompositionLocal 传入，避免改所有调用点签名。
    val dim by animateFloatAsState(
        targetValue = if (QueueWallImmersive.current) QueueWallDim.uniformDim(tile.section)
            else if (tile.section == QueueWallSection.Played) PLAYED_DIM_ALPHA else 0f,
        animationSpec = tween(200),
        label = "playedDim",
    )

    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .background(c.coverPlaceholder, shape)
            // 当前曲琥珀描边（Folia is-current 2px 内描边）
            .then(
                if (tile.isCurrent) {
                    Modifier.border(2.dp, QueueWallAmber, shape)
                } else {
                    Modifier
                },
            )
            .clickable { onPlay() }
            .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Enter) { hovered = true }
            .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Exit) { hovered = false },
    ) {
        // 封面铺底
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // 无封面占位：歌名首字（规格第 1 条）
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text3(
                    text = tile.title.firstOrNull()?.toString() ?: "♪",
                    color = c.faint,
                    modifier = Modifier.graphicsLayer { scaleX = 2.2f; scaleY = 2.2f },
                )
            }
        }

        // 底部暗渐变遮罩（Folia shade：透明 → 92% 黑）
        Box(
            Modifier
                .fillMaxWidth()
                .height(if (tile.isCurrent) 90.dp else 52.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.92f)),
                    ),
                ),
        )

        // 已播压暗层
        if (dim > 0.01f) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
        }

        // 左上序号徽标（深色圆角底；当前曲带「正在播放 · 」前缀并琥珀化）
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black.copy(alpha = 0.62f))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            androidx.compose.foundation.text.BasicText(
                text = tile.badgeText,
                style = androidx.compose.ui.text.TextStyle(
                    color = if (tile.isCurrent) QueueWallAmber else Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
            )
        }

        // hover 移除入口（右上角小 ×；右键菜单在桌面宿主里 hover 更稳，规格「UI 从简」）
        if (hovered && !tile.isCurrent) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(22.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .clickable { onRemove() },
                contentAlignment = Alignment.Center,
            ) {
                Text3(text = "×", color = Color.White, maxLines = 1)
            }
        }

        // 当前曲：歌词摘句（V2，参考 Folia 大卡片的一行词）——放在文字层上方
        if (tile.isCurrent) {
            val snippet = rememberLyricSnippet(tile.title + tile.artist)
            if (!snippet.isNullOrBlank()) {
                androidx.compose.foundation.text.BasicText(
                    text = snippet,
                    style = androidx.compose.ui.text.TextStyle(
                        color = Color.White.copy(alpha = 0.88f),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                )
            }
        }

        // 文字层（右下；当前曲放大字号）
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            androidx.compose.foundation.text.BasicText(
                text = tile.title,
                style = androidx.compose.ui.text.TextStyle(
                    color = Color.White,
                    fontSize = if (tile.isCurrent) 18.sp else 13.sp,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            androidx.compose.foundation.text.BasicText(
                text = tile.artist,
                style = androidx.compose.ui.text.TextStyle(
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = if (tile.isCurrent) 13.sp else 11.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // 当前曲专属：播放/暂停键 + 只读进度条（规格第 2 条）
        if (tile.isCurrent) {
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlayPauseChip(onToggle = onTogglePlay)
                QueueWallProgressBar(Modifier.weight(1f))
            }
        }
    }
}

/** 播放/暂停小圆钮：状态从 [QueueWallProgress] 读，读不到显示中性 ▶/‖。 */
@Composable
private fun PlayPauseChip(onToggle: () -> Unit) {
    var playing by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            playing = QueueWallProgress.isPlaying()
        }
    }
    Box(
        Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(Color.Black.copy(alpha = 0.68f))
            .clickable { onToggle() },
        contentAlignment = Alignment.Center,
    ) {
        Text3(
            text = when (playing) {
                true -> "‖"
                false -> "▶"
                null -> "▶"
            },
            color = Color.White,
            maxLines = 1,
        )
    }
}

/** 只读细进度条：500ms 轮询引擎位置，读不到时隐藏（不猜 0）。 */
@Composable
private fun QueueWallProgressBar(modifier: Modifier = Modifier) {
    var progress by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            val pd = QueueWallProgress.positionAndDuration()
            progress = pd?.let { (pos, dur) -> dur?.takeIf { it > 0 }?.let { d -> (pos.toFloat() / d).coerceIn(0f, 1f) } }
        }
    }
    val shown by animateFloatAsState(
        targetValue = progress ?: 0f,
        animationSpec = tween(450),
        label = "wallProgress",
    )
    if (progress != null) {
        Box(modifier.height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.22f))) {
            Box(
                Modifier
                    .fillMaxWidth(fraction = shown)
                    .height(3.dp)
                    .background(QueueWallAmber),
            )
        }
    }
}


/**
 * 行级队列操作入口（G18 规格第 4 条）：一个「＋」小钮，点开弹两层菜单。
 *
 * - 加入队列 = append 到队尾；插入下一首 = 当前曲之后。
 * - 动作全部走 [QueueWallOps]（登记监听 → 重建宿主队列），不改当前播放。
 * - 用 compose-ui 的 Popup（宿主 classpath 有 ui 无 material，DropdownMenu 不可用）。
 */
@Composable
internal fun QueueRowMenu(song: Song) {
    var open by remember { mutableStateOf(false) }
    val c = KugouTheme.colors
    Box {
        Text3(
            text = "＋",
            color = c.faint,
            modifier = Modifier
                .clickable { open = true }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            maxLines = 1,
        )
        if (open) {
            androidx.compose.ui.window.Popup(
                alignment = Alignment.BottomEnd,
                onDismissRequest = { open = false },
            ) {
                Column(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(c.cardBackground)
                        .border(1.dp, c.line, RoundedCornerShape(8.dp))
                        .padding(vertical = 4.dp),
                ) {
                    Text3(
                        text = "＋ 加入队列",
                        color = c.text,
                        modifier = Modifier
                            .clickable {
                                open = false
                                val ok = QueueWallOps().appendToEnd(song)
                                Diag.info("[queuewall] 加入队列「${song.title}」→ $ok")
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        maxLines = 1,
                    )
                    Text3(
                        text = "⤵ 插入下一首",
                        color = c.text,
                        modifier = Modifier
                            .clickable {
                                open = false
                                val ok = QueueWallOps().insertAsNext(song)
                                Diag.info("[queuewall] 插入下一首「${song.title}」→ $ok")
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
