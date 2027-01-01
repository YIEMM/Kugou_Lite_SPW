package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.spw.kugou.lite.BuildInfo
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.AmllExternalPlayback
import cn.spw.kugou.lite.host.PreloadPolicy
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.Settings
import cn.spw.kugou.lite.sidecar.StorageMover
import cn.spw.kugou.lite.sidecar.WelfareApi
import java.io.File

/**
 * 设置页（2026-11-28 全面改造）。
 *
 * 六个分组（顺序由 [SettingsGroups] 唯一定义，测试锁定）：
 * 1. **常规** —— 启动页选择器、调试日志开关、发现页编辑入口。
 * 2. **播放** —— 音质偏好（自动/128k/320k/无损）。
 * 3. **存储** —— 音频缓存管理入口、清除缓存、容量上限、缓存目录（图形化选择
 *    + 迁移/删除二选一 + 恢复默认）、封面限流。
 * 4. **账号** —— 登录态、去登录/重新扫码、退出登录。
 * 5. **福利** —— 签到日历入口、自动签到开关。
 * 6. **关于** —— 构建信息。
 *
 * ## 为什么音质要如实标注
 *
 * 服务端对非会员请求 flac/320 常直接返回 128k 或失败。如果 UI 按请求值
 * 显示「无损」，用户会以为拿到了高音质。所以：
 * - 选择器只表达**偏好**
 * - 实际音质由 [cn.spw.kugou.lite.sidecar.StreamInfo.qualityText] 在播放时如实反映
 *
 * ## 缓存目录变更的硬约束（存储层文档 + F36 审计 R1）
 *
 * - 变更前必须让用户明确选「迁移」（[StorageMover.move]）或「删除」
 *   （[StorageMover.deleteAll]），之后才 [Settings.setCacheDirOverride]；
 * - 真实文件在缓存根的 `audio-cache` / `cover-cache` **子目录**里
 *   （AudioCache.configure / CoverLoader.configure 各自追加子目录），
 *   迁移与删除都必须按子目录对齐——直接把根目录传给 StorageMover 会得到
 *   moved=0 的假成功（F36 审计确认的旧缺陷）；
 * - 迁移有失败项或一个文件都没动时**不**记录新目录（避免新旧目录各占一半），
 *   删除即使删到 0 个也可应用（目标本就是「旧缓存不再存在」）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsPage() {
    val c = KugouTheme.colors
    val scope = rememberCoroutineScope()
    var quality by remember { mutableStateOf(Settings.quality) }
    val initialSnap = remember { SettingsCacheSnapshot.getIfFresh() }
    var cacheText by remember {
        mutableStateOf(
            initialSnap?.let { formatAudioCacheSummary(it.audioBytes, it.audioCount) } ?: "计算中…",
        )
    }
    var coverCacheText by remember {
        mutableStateOf(
            initialSnap?.let { formatCoverCacheSummary(it.coverBytes, it.coverCount) } ?: "计算中…",
        )
    }
    var clearingAudio by remember { mutableStateOf(false) }
    var clearingCover by remember { mutableStateOf(false) }
    var limitText by remember { mutableStateOf<String?>(null) }
    var rateText by remember { mutableStateOf<String?>(null) }
    var moveText by remember { mutableStateOf<String?>(null) }
    // 启动页：本地镜像 Settings.startupTab（点选后立刻反映选中态）
    var startupTabRaw by remember { mutableStateOf(Settings.startupTab) }
    var startupText by remember { mutableStateOf<String?>(null) }
    // 调试日志 / AMLL适配 / 自动签到（布尔项统一走 SaltSwitchRow + 自绘 SaltSwitch）
    var logDebug by remember { mutableStateOf(Settings.logDebug) }
    // 「AMLL适配」总开关：镜像 Settings.amllBridge（默认 false）
    var amllBridge by remember { mutableStateOf(Settings.amllBridge) }
    // 实验功能：直接向宿主 1.21.0+ 传输原始 KRC 歌词（默认 true）
    var directKrcLyrics by remember { mutableStateOf(Settings.directKrcLyrics) }
    // 标题栏按钮（默认隐藏，用户要求 2026-12-05）
    var titleButton by remember { mutableStateOf(Settings.titleButton) }
    // G10 预载：开关 + 向后预载数（即时生效，切歌时读 Settings）
    var preloadAhead by remember { mutableStateOf(Settings.preloadAhead) }
    var preloadCount by remember { mutableStateOf(Settings.preloadAheadCount) }
    var preloadText by remember { mutableStateOf<String?>(null) }
    // MV 弹幕开关（默认关）：镜像 Settings.danmakuEnabled。
    var danmakuOn by remember { mutableStateOf(Settings.danmakuEnabled) }
    var blacklistOpen by remember { mutableStateOf(false) }
    var prefOpen by remember { mutableStateOf(false) }
    var autoSign by remember { mutableStateOf(WelfareApi.autoSignIn) }
    // 待二次确认的缓存目录变更（null = 无；存储层文档要求迁移/删除二选一后才落盘）
    var dirConfirm by remember { mutableStateOf<DirChange?>(null) }
    if (blacklistOpen) {
        BlacklistSheet(onClose = { blacklistOpen = false })
    }
    if (prefOpen) {
        UserPreferenceSheet(onClose = { prefOpen = false })
    }

    // 首次进入或 30s 快照过期时在 Dispatchers.IO 走单飞 NIO 扫描，同时预热缓存管理页条目快照
    LaunchedEffect(Unit) {
        if (SettingsCacheSnapshot.getIfFresh() == null) {
            runCatching {
                withContext(Dispatchers.IO) {
                    val entries = AudioCache.entriesFast()
                    val audio = entries.sumOf { it.totalBytes } to entries.size
                    val cover = CoverLoader.usageStats()
                    audio to cover
                }
            }.onSuccess { (audio, cover) ->
                SettingsCacheSnapshot.put(audio.first, audio.second, cover.first, cover.second)
                cacheText = formatAudioCacheSummary(audio.first, audio.second)
                coverCacheText = formatCoverCacheSummary(cover.first, cover.second)
            }.onFailure {
                cacheText = "统计失败"
                coverCacheText = "统计失败"
            }
        }
    }

    // 瀑布流排布（用户需求 2026-11-28）：分组卡片自适应 1~2 列，每张卡进当前最矮的列。
    // 槽内保持 P3 缩进语义不变（标题自带 16dp、卡片自加 padding(horizontal=16.dp)）；
    // 窄窗口回落单列时与原布局完全一致。
    var startupExpanded by remember { mutableStateOf(false) }
    MasonryFlow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 116.dp),
        slots = listOf(
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 常规
        MasonryGroupTitle(SettingsGroups.General)

        SaltCard(Modifier.fillMaxWidth()) {
            val currentStartupLabel = startupTabOptionFor(startupTabRaw)?.label ?: "主页"
            SaltSettingRow(
                "启动页",
                subtitle = startupText ?: "打开插件页面时默认进入的页面 · 点按切换",
                onClick = { startupExpanded = !startupExpanded },
                trailing = {
                    SettingsPill(
                        label = if (startupExpanded) "$currentStartupLabel ▲" else "$currentStartupLabel ▾",
                        selected = true,
                        onClick = { startupExpanded = !startupExpanded },
                    )
                },
            )
            if (startupExpanded) {
                // 展开后自适应流式换行，默认收起让「常规」卡片更清爽
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    startupTabOptions.forEach { o ->
                        val selected = startupTabOptionFor(startupTabRaw)?.raw == o.raw
                        SettingsPill(
                            label = o.label,
                            selected = selected,
                            onClick = {
                                Settings.setStartupTab(o.raw)
                                startupTabRaw = o.raw
                                startupText = "已设为「${o.label}」，重新打开插件页面时生效"
                                startupExpanded = false
                                Diag.info("[settings] 启动页已设为 ${o.raw}")
                            },
                        )
                    }
                }
            }

            // 调试日志：接 Settings.setLogDebug（内部会把开关推送到 Diag.debugEnabled，
            // 调试日志真正生效靠那个字段；这里只需镜像状态）
            SaltSwitchRow(
                title = "调试日志",
                subtitle = "排障用，开启后日志更详细",
                checked = logDebug,
                onCheckedChange = { next ->
                    Settings.setLogDebug(next)
                    logDebug = next
                },
            )

            // 「AMLL适配」总开关（R23）：一个开关管住全部 AMLL 互通。
            //
            // ## 为什么保存时要调两个地方
            //
            // - Settings.setAmllBridge：落盘，下次启动按新值决定桥是否接线；
            // - AmllExternalPlayback.setEnabled：外部播放源**即时**装卸 ——
            //   AMLL 一旦看见这个 MBean 就整体切到「外部播放」模式，界面全由插件
            //   驱动（用户反馈：封面 / 进度 / 播放控制 / 播放列表都会异常）。
            //   所以关掉时必须当场注销，不能等重启 —— 否则用户以为关掉了，
            //   界面却还是错乱的。
            //
            // 依赖方向 ui → host / sidecar，两处都能直接 import，不需要中转。
            SaltSwitchRow(
                title = "AMLL 适配",
                subtitle = "同步歌词、播放信息与队列到 AMLL；关闭后立即恢复 AMLL 原生界面",
                checked = amllBridge,
                onCheckedChange = { next ->
                    Settings.setAmllBridge(next)
                    AmllExternalPlayback.setEnabled(next)
                    amllBridge = next
                    Diag.info("[settings] AMLL适配已${if (next) "开启" else "关闭"}")
                },
            )
            SaltSwitchRow(
                title = "直接传输 KRC 歌词（实验）",
                subtitle = "向 Salt Player 1.21.0+ 直传 KRC 逐字歌词与译文；旧版或异常时关闭可回退 LRC",
                checked = directKrcLyrics,
                onCheckedChange = { next ->
                    Settings.setDirectKrcLyrics(next)
                    directKrcLyrics = next
                },
            )
            // 标题栏按钮开关（默认隐藏）。
            //
            // ## 为什么默认关
            //
            // 侧栏「酷狗音乐」已经是主入口（与音乐库/设置平级），标题栏再放一个图标
            // 是重复入口；而且标题栏是宿主自己的 chrome，第三方图标挤进去容易被
            // 误认成播放器自带功能。
            //
            // ## 为什么改完不用重启
            //
            // hook 一直注册着，`TitleButtonHook.Content` 每次组合都读 Settings.titleButton，
            // 只是画或不画 —— 下一次重组立即生效。
            SaltSwitchRow(
                title = "标题栏按钮",
                subtitle = "在顶部标题栏额外显示酷狗入口图标",
                checked = titleButton,
                onCheckedChange = { next ->
                    Settings.setTitleButton(next)
                    titleButton = next
                },
            )

            // G10 预载：开关 + 数量（0..20）。即时生效（切歌时读 Settings），无需重启。
            // 数量行复用封面限流卡片的「选项 chips」交互（0/3/7/10/15/20）。0 = 关闭。
            SaltSwitchRow(
                title = "切歌自动预载",
                subtitle = "播放时提前缓存队列前后曲目（前 ${PreloadPolicy.FORWARD_FIXED} 首、后 $preloadCount 首），弱网可调小或关闭",
                checked = preloadAhead,
                onCheckedChange = { next ->
                    Settings.setPreload(next, preloadCount)
                    preloadAhead = next
                    preloadText = if (next) "已开启 · 向后 $preloadCount 首" else "已关闭"
                    Diag.info("[settings] 切歌自动预载已${if (next) "开启" else "关闭"}（向后 $preloadCount 首）")
                },
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(0, 3, 7, 10, 15, 20).forEach { v ->
                    SettingsPill(
                        label = if (v == 0) "关" else "$v 首",
                        selected = preloadCount == v,
                        onClick = {
                            Settings.setPreload(preloadAhead, v)
                            preloadCount = v
                            preloadText = if (v == 0) "已关闭向后预载" else "已设为向后 $v 首"
                            Diag.info("[settings] 预载数量已设为 $v")
                        },
                    )
                }
            }
            preloadText?.let {
                Text3(it, color = c.faint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }


            // MV 弹幕总开关（默认关闭；仅作用于内置 MV 播放器与队列拼接墙 MV 舞台，不含歌曲弹幕）
            SaltSwitchRow(
                title = "MV 弹幕",
                subtitle = "观看 MV 时显示滚动弹幕并支持发送",
                checked = danmakuOn,
                onCheckedChange = { next ->
                    Settings.setDanmakuEnabled(next)
                    danmakuOn = next
                },
            )

            // 黑名单管理：查看并移出已屏蔽的歌曲与歌手
            SaltSettingRow(
                "黑名单管理",
                subtitle = "查看并移出已屏蔽的歌曲与歌手",
                onClick = { blacklistOpen = true },
                trailing = { KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint) },
            )

            // 听歌偏好设置：同步到酷狗账号，影响每日推荐与私人 FM 口味
            SaltSettingRow(
                "听歌偏好",
                subtitle = "设置偏爱语种与风格，同步影响每日推荐和私人 FM",
                onClick = { prefOpen = true },
                trailing = { KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint) },
            )

            // 发现页编辑入口：直接跳转到发现页并开启就地编辑态与隐藏组件抽屉
            SaltSettingRow(
                "发现页编辑",
                subtitle = "长按拖拽排序、隐藏或恢复发现页组件",
                onClick = {
                    Diag.info("[settings] 前往发现页内联编辑模式")
                    DiscoverEditState.enter(expandDrawer = true)
                    PageNav.go(KugouLiteTab.Home)
                },
                trailing = { KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint) },
            )
        }

            } },
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 播放
        MasonryGroupTitle(SettingsGroups.Playback)

        SaltCard(Modifier.fillMaxWidth()) {
            SaltSettingRow(
                "音质偏好",
                subtitle = "优先请求所选音质，无权限时自动降级",
                trailing = {
                    SettingsPill(label = quality.label, selected = true, onClick = {})
                },
            )
            Settings.Quality.entries.forEach { q ->
                SaltSettingRow(
                    q.label,
                    subtitle = q.hint,
                    onClick = {
                        Settings.setQuality(q)
                        quality = q
                        Diag.info("[settings] 音质切换为 ${q.label}")
                    },
                    trailing = { if (quality == q) KugouIcon(GameIcons.Check, size = 16.dp, tint = c.accent) },
                )
            }
        }

        // 曲目交互（桌面端鼠标点击与组合键动作自定义：默认折叠为紧凑摘要胶囊，点按展开逐项编辑）
        var gesturePanelExpanded by remember { mutableStateOf(false) }
        var expandedGesture by remember { mutableStateOf<Settings.RowGesture?>(null) }
        var gestureRevision by remember { mutableStateOf(0) }
        SaltCard(Modifier.fillMaxWidth()) {
            SaltSettingRow(
                "曲目交互",
                subtitle = "自定义歌曲列表的鼠标与组合键触发动作",
                onClick = { gesturePanelExpanded = !gesturePanelExpanded },
                trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (gesturePanelExpanded) {
                            SettingsPill(
                                label = "恢复默认",
                                selected = false,
                                onClick = {
                                    Settings.resetRowGestures()
                                    expandedGesture = null
                                    gestureRevision += 1
                                },
                            )
                        }
                        SettingsPill(
                            label = if (gesturePanelExpanded) "收起" else "展开配置",
                            selected = gesturePanelExpanded,
                            onClick = { gesturePanelExpanded = !gesturePanelExpanded },
                        )
                    }
                },
            )
            @Suppress("UNUSED_EXPRESSION")
            gestureRevision
            if (!gesturePanelExpanded) {
                val activeBindings = Settings.RowGesture.entries
                    .map { it to Settings.rowGestureAction(it) }
                    .filter { it.second != Settings.RowAction.NONE }
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    activeBindings.forEach { (g, act) ->
                        SettingsPill(
                            label = "${g.label} · ${act.shortLabel}",
                            selected = false,
                            onClick = {
                                gesturePanelExpanded = true
                                expandedGesture = g
                            },
                        )
                    }
                }
            } else {
                Settings.RowGesture.entries.forEach { g ->
                    val currentAction = Settings.rowGestureAction(g)
                    val isExpanded = expandedGesture == g
                    SaltSettingRow(
                        g.label,
                        subtitle = g.hint,
                        onClick = { expandedGesture = if (isExpanded) null else g },
                        trailing = {
                            SettingsPill(
                                label = currentAction.shortLabel,
                                selected = currentAction != Settings.RowAction.NONE,
                                onClick = { expandedGesture = if (isExpanded) null else g },
                            )
                        },
                    )
                    if (isExpanded) {
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Settings.RowAction.entries.forEach { act ->
                                SettingsPill(
                                    label = act.label,
                                    selected = currentAction == act,
                                    onClick = {
                                        Settings.setRowGestureAction(g, act)
                                        gestureRevision += 1
                                        expandedGesture = null
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

            } },
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 存储
        MasonryGroupTitle(SettingsGroups.Storage)

        SaltCard(Modifier.fillMaxWidth()) {
            SaltSettingRow(
                "音频缓存",
                subtitle = "已缓存的歌曲与歌词，点击逐条管理",
                onClick = {
                    Diag.info("[settings] 前往缓存管理")
                    PageNav.push(KugouLiteTab.CacheManage)
                },
                trailing = { Text3(cacheText, color = c.muted) },
            )
            var confirmClearCover by remember { mutableStateOf(false) }
            SaltSettingRow(
                "封面缓存",
                subtitle = if (confirmClearCover) "将清空本地封面与模糊背景缓存" else "专辑封面与离屏模糊背景 · 可独立清理",
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!confirmClearCover) {
                            Text3(coverCacheText, color = c.muted)
                            SettingsPill(
                                label = if (clearingCover) "清理中…" else "清理封面",
                                selected = false,
                                onClick = { if (!clearingCover) confirmClearCover = true },
                            )
                        } else {
                            SettingsPill(
                                label = "确认清理",
                                selected = true,
                                onClick = {
                                    confirmClearCover = false
                                    if (!clearingCover) {
                                        clearingCover = true
                                        coverCacheText = "清理中…"
                                        scope.launch {
                                            val res = runCatching {
                                                withContext(Dispatchers.IO) {
                                                    CoverLoader.clearDiskAndMemory()
                                                    CoverLoader.usageStats()
                                                }
                                            }
                                            clearingCover = false
                                            res.onSuccess { (bytes, count) ->
                                                SettingsCacheSnapshot.invalidate()
                                                coverCacheText = formatCoverCacheSummary(bytes, count)
                                            }.onFailure {
                                                coverCacheText = "清理失败"
                                            }
                                        }
                                    }
                                },
                            )
                            SettingsPill(
                                label = "保留",
                                selected = false,
                                onClick = { confirmClearCover = false },
                            )
                        }
                    }
                },
            )
            var confirmClearAudio by remember { mutableStateOf(false) }
            SaltSettingRow(
                "清除音频缓存",
                subtitle = if (confirmClearAudio) "将永久删除全部已缓存音频与随附歌词" else "清空全部已缓存音频与随附歌词",
                danger = confirmClearAudio,
                onClick = if (confirmClearAudio) null else ({ if (!clearingAudio) confirmClearAudio = true }),
                trailing = if (confirmClearAudio) {
                    {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SettingsPill(
                                label = if (clearingAudio) "清理中…" else "确认清空",
                                selected = true,
                                onClick = {
                                    confirmClearAudio = false
                                    if (!clearingAudio) {
                                        clearingAudio = true
                                        cacheText = "清理中…"
                                        scope.launch {
                                            val res = runCatching {
                                                withContext(Dispatchers.IO) {
                                                    AudioCache.clear()
                                                    AudioCache.usageStats()
                                                }
                                            }
                                            clearingAudio = false
                                            res.onSuccess { (bytes, count) ->
                                                SettingsCacheSnapshot.invalidate()
                                                cacheText = formatAudioCacheSummary(bytes, count)
                                            }.onFailure {
                                                cacheText = "清理失败"
                                            }
                                        }
                                    }
                                },
                            )
                            SettingsPill(
                                label = "保留",
                                selected = false,
                                onClick = { confirmClearAudio = false },
                            )
                        }
                    }
                } else null,
            )

            // 容量上限（F36 R5 文案）：上限按目录分别 enforce（音频与封面各一份配额），
            // 合计占用可达 2 倍——必须如实说「每类各 X GB」，不能让用户以为总共 1 GB
            SaltSettingRow(
                "容量上限",
                subtitle = "音频缓存与封面缓存每类各 ${Settings.cacheLimitGb} GB · 重启后生效",
            )
            // 自定义输入（用户需求：设置内容更加自定义——快捷档之外支持任意值）
            var showLimitInput by remember { mutableStateOf(false) }
            var limitInput by remember { mutableStateOf("") }
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(1, 2, 5, 10, 20).forEach { gb ->
                    SettingsPill(
                        label = "${gb} GB",
                        selected = Settings.cacheLimitGb == gb,
                        onClick = {
                            Settings.setCacheLimitGb(gb)
                            limitText = "已设为 " + gb + " GB（每类缓存各 " + gb + " GB，重启后生效）"
                        },
                    )
                }
                SettingsPill(
                    label = "自定义容量…",
                    selected = showLimitInput,
                    accentLabel = true,
                    onClick = { showLimitInput = !showLimitInput; limitInput = "" },
                )
            }
            limitText?.let {
                Text3(it, color = c.faint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            if (showLimitInput) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .width(132.dp)
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(9.dp))
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (limitInput.isEmpty()) {
                            BasicText("1~100 的整数", style = TextStyle(color = c.faint, fontSize = 12.5.sp))
                        }
                        androidx.compose.foundation.text.BasicTextField(
                            value = limitInput,
                            onValueChange = { limitInput = it },
                            singleLine = true,
                            textStyle = TextStyle(color = c.text, fontSize = 13.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(c.accent.copy(alpha = 0.20f))
                            .border(1.dp, c.accent.copy(alpha = 0.40f), RoundedCornerShape(9.dp))
                            .clickable {
                                val v = parseCacheLimitGb(limitInput)
                                if (v == null) {
                                    limitText = "输入无效：请输入 1~100 的整数"
                                } else {
                                    Settings.setCacheLimitGb(v)
                                    limitText = "已设为 " + v + " GB（每类缓存各 " + v + " GB，重启后生效）"
                                }
                            }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText("应用", style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold))
                    }
                }
            }

            // 缓存目录：图形化选择 + 迁移/删除二选一 + 恢复默认
            SaltSettingRow(
                "缓存目录",
                subtitle = cacheDirSummary(Settings.cacheDirOverride, Diag.dataDir.absolutePath),
                onClick = {
                    pickCacheDir { picked ->
                        val dir = picked?.let { normalizePickedDir(it) }
                        when {
                            dir == null -> Unit // 用户取消选择，无动作
                            isSameCachePath(dir, Settings.cacheDirOverride.ifBlank { Diag.dataDir.absolutePath }) ->
                                moveText = "所选目录与当前缓存目录相同，未变更"
                            else -> dirConfirm = DirChange(targetRoot = dir, restoringDefault = false)
                        }
                    }
                },
                trailing = { Text3("选择…", color = c.accent) },
            )
            dirConfirm?.let { dc ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BasicText(
                        text = if (dc.restoringDefault) "恢复默认目录：${dc.targetRoot}" else "新目录：${dc.targetRoot}",
                        style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 2,
                    )
                    BasicText(
                        text = "新目录重启后生效，旧缓存如何处理？",
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                    )
                    Row(
                        Modifier.padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.accent.copy(alpha = 0.22f))
                                .border(1.dp, c.accent.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                                .clickable {
                                    runMigrate(dc) { text ->
                                        moveText = text
                                        dirConfirm = null
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            BasicText("迁移旧数据", style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold))
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.danger.copy(alpha = 0.20f))
                                .border(1.dp, c.danger.copy(alpha = 0.42f), RoundedCornerShape(8.dp))
                                .clickable {
                                    runDeleteOld(dc) { text ->
                                        moveText = text
                                        dirConfirm = null
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            BasicText("删除旧数据", style = TextStyle(color = c.danger, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold))
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.White.copy(alpha = 0.07f))
                                .clickable { dirConfirm = null }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            BasicText("取消", style = TextStyle(color = c.muted, fontSize = 12.5.sp))
                        }
                    }
                    BasicText(
                        text = "迁移会保留现有缓存；删除将永久清空旧目录",
                        style = TextStyle(color = c.faint, fontSize = 11.5.sp),
                    )
                }
            }
            moveText?.let {
                Text3(it, color = c.faint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            // 恢复默认（只有设置过覆盖目录才有意义；同样要走迁移/删除二选一）
            if (Settings.cacheDirOverride.isNotBlank()) {
                SaltSettingRow(
                    "恢复默认目录",
                    subtitle = "切回插件默认缓存目录",
                    onClick = {
                        dirConfirm = DirChange(targetRoot = Diag.dataDir.absolutePath, restoringDefault = true)
                    },
                    trailing = { KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint) },
                )
            }

            // 封面请求限流（用户需求：可在设置中调整；自定义支持任意 1~20，立即生效）
            var rateInputMode by remember { mutableStateOf(false) }
            var rateInput by remember { mutableStateOf("") }
            var rateInputInv by remember { mutableStateOf("") }
            SaltSettingRow(
                "封面限流",
                subtitle = "每秒请求上限（立即生效）：视图内 ${Settings.coverRateVisible} / 视图外 ${Settings.coverRateInvisible}",
            )
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(4, 6, 8).forEach { v ->
                    SettingsPill(
                        label = "视图内 $v",
                        selected = Settings.coverRateVisible == v,
                        onClick = {
                            Settings.setCoverRate(v, Settings.coverRateInvisible)
                            rateText = "已设为视图内 $v / 视图外 ${Settings.coverRateInvisible} 每秒"
                        },
                    )
                }
                SettingsPill(
                    label = "自定义…",
                    selected = rateInputMode,
                    accentLabel = true,
                    onClick = { rateInputMode = !rateInputMode; rateInput = "" },
                )
            }
            if (rateInputMode) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .width(84.dp)
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(9.dp))
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (rateInput.isEmpty()) {
                            BasicText("视图内 1~20", style = TextStyle(color = c.faint, fontSize = 12.sp))
                        }
                        androidx.compose.foundation.text.BasicTextField(
                            value = rateInput,
                            onValueChange = { rateInput = it },
                            singleLine = true,
                            textStyle = TextStyle(color = c.text, fontSize = 12.5.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    BasicText("视图外", style = TextStyle(color = c.muted, fontSize = 12.sp))
                    Box(
                        modifier = Modifier
                            .width(68.dp)
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(9.dp))
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (rateInputInv.isEmpty()) {
                            BasicText("1~20", style = TextStyle(color = c.faint, fontSize = 12.sp))
                        }
                        androidx.compose.foundation.text.BasicTextField(
                            value = rateInputInv,
                            onValueChange = { rateInputInv = it },
                            singleLine = true,
                            textStyle = TextStyle(color = c.text, fontSize = 12.5.sp),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(c.accent.copy(alpha = 0.20f))
                            .border(1.dp, c.accent.copy(alpha = 0.40f), RoundedCornerShape(9.dp))
                            .clickable {
                                val vin = parseCoverRate(rateInput)
                                val vinv = parseCoverRate(rateInputInv)
                                if (vin == null || vinv == null) {
                                    rateText = "输入无效：请输入 1~20 的整数"
                                } else {
                                    Settings.setCoverRate(vin, vinv)
                                    rateText = "已设为视图内 $vin / 视图外 $vinv 每秒"
                                }
                            }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText("应用", style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold))
                    }
                }
            }
            rateText?.let {
                Text3(it, color = c.faint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
        }

            } },
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 账号
        MasonryGroupTitle(SettingsGroups.Account)

        SaltCard(Modifier.fillMaxWidth()) {
            val uid = AuthStore.userId.orEmpty()
            var settingsAvatarUrl by remember(uid) { mutableStateOf(if (AuthStore.isLoggedIn) UserAvatarCache.url else null) }
            LaunchedEffect(AuthStore.isLoggedIn, uid) {
                if (AuthStore.isLoggedIn && uid.isNotBlank() && settingsAvatarUrl.isNullOrBlank()) {
                    settingsAvatarUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        UserAvatarCache.fetchIfNeeded(uid)
                    }
                }
            }
            val avatarBmp = rememberCover(settingsAvatarUrl, label = AuthStore.nickname ?: uid)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(42.dp)
                        .height(42.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(c.accent.copy(alpha = 0.16f))
                        .border(1.2.dp, c.accent.copy(alpha = 0.40f), androidx.compose.foundation.shape.CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (avatarBmp != null) {
                        androidx.compose.foundation.Image(
                            bitmap = avatarBmp,
                            contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.width(42.dp).height(42.dp).clip(androidx.compose.foundation.shape.CircleShape),
                        )
                    } else {
                        BasicText(
                            text = (AuthStore.nickname ?: AuthStore.userId ?: "?").take(1),
                            style = TextStyle(color = c.accent, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(
                        text = if (AuthStore.isLoggedIn) (AuthStore.nickname ?: AuthStore.userId ?: "酷狗用户") else "未登录",
                        style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                    )
                    BasicText(
                        text = if (AuthStore.isLoggedIn) "UID $uid · 已连接酷狗账号" else "登录后可播放歌曲、同步我的歌单",
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                        maxLines = 1,
                    )
                }
                if (AuthStore.isLoggedIn) {
                    SettingsPill(
                        label = "个人数据",
                        selected = false,
                        onClick = { PageNav.openUserStats() },
                    )
                }
            }

            SaltSettingRow(
                if (AuthStore.isLoggedIn) "切换账号 / 重新登录" else "去登录",
                onClick = {
                    Diag.info("[settings] 前往登录页")
                    PageNav.go(KugouLiteTab.Login)
                },
                trailing = { KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint) },
            )

            if (AuthStore.isLoggedIn) {
                var confirmLogout by remember { mutableStateOf(false) }
                SaltSettingRow(
                    "退出登录",
                    subtitle = if (confirmLogout) "退出后需重新登录酷狗账号" else null,
                    danger = true,
                    onClick = if (confirmLogout) null else ({ confirmLogout = true }),
                    trailing = if (confirmLogout) {
                        {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SettingsPill(
                                    label = "确认退出",
                                    selected = true,
                                    onClick = {
                                        confirmLogout = false
                                        AuthStore.clear()
                                        Diag.info("[settings] 已退出登录")
                                        PageNav.go(KugouLiteTab.Home)
                                    },
                                )
                                SettingsPill(
                                    label = "保留",
                                    selected = false,
                                    onClick = { confirmLogout = false },
                                )
                            }
                        }
                    } else null,
                )
            }
        }

            } },
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 福利
        MasonryGroupTitle(SettingsGroups.Welfare)

        SaltCard(Modifier.fillMaxWidth()) {
            SaltSettingRow(
                "签到日历",
                subtitle = "每日签到 / 听歌领取 / 广告领取 · 打卡记录",
                onClick = {
                    Diag.info("[settings] 前往签到日历")
                    PageNav.go(KugouLiteTab.Welfare)
                },
                trailing = { KugouIcon(GameIcons.ChevronRight, size = 16.dp, tint = c.faint) },
            )
            // 自动签到开关搬到设置页（用户需求：福利开关集中在设置页可见）；
            // WelfarePage 里的原开关保留，两处是同一个 WelfareApi.autoSignIn 双入口
            SaltSwitchRow(
                title = "自动签到",
                subtitle = "打开插件页面时自动尝试，每天一次",
                checked = autoSign,
                onCheckedChange = { next ->
                    WelfareApi.autoSignIn = next
                    autoSign = next
                },
            )
        }

            } },
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 关于
        MasonryGroupTitle(SettingsGroups.About)

        SaltCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text3("Kugou Lite", color = c.text)
                Text3(
                    text = "Salt Player 酷狗在线听歌插件 · " + BuildInfo.summary,
                    color = c.muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Text3(
                    text = "本地 Rust 边车负责加载音频，歌词与封面缓存在本地",
                    color = c.muted,
                    modifier = Modifier.padding(top = 6.dp),
                )
                // 构建时间单独一行：反馈问题时能确认用户装的是哪次构建
                Text3(
                    text = "构建于 " + BuildInfo.builtAt,
                    color = c.faint,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
            } },
        )
    )
}

// ============================================================ 缓存目录变更

/**
 * 待二次确认的缓存目录变更。
 *
 * [targetRoot] 是**缓存根**（AudioCache/CoverLoader 会在其下追加
 * `audio-cache` / `cover-cache` 子目录）；[restoringDefault] = true 表示
 * 恢复默认（成功后 override 置空）而不是变更到新目录。
 */
private data class DirChange(val targetRoot: String, val restoringDefault: Boolean)

/**
 * 图形化选择缓存目录（模态，阻塞到用户选完或取消）。
 *
 * ## 为什么用 Swing JFileChooser 而不是 AWT FileDialog（已与用户确认）
 *
 * Windows 的 AWT `WFileDialogPeer` 没有 FOS_PICKFOLDERS/目录模式
 * （本机 JDK 25 源码实证），只能选文件；Java 在 Windows 上选目录的标准
 * 做法是 Swing `JFileChooser(DIRECTORIES_ONLY)`。宿主进程已在用 Swing
 * （PlaybackBridge 的 SwingUtilities.invokeLater），进程内可用性无额外风险。
 *
 * ## 线程约束
 *
 * Swing 组件必须在 AWT EDT 上创建与显示。Compose 桌面端的点击回调本身
 * 就在 EDT，但不硬编码这个假设：不在 EDT 时走 `invokeAndWait`
 * （**绝不能**从 EDT 调 invokeAndWait，会抛 Error，所以先判线程）。
 *
 * @param onPicked 选中目录的 canonical 路径；null = 用户取消或对话框失败
 */
private fun pickCacheDir(onPicked: (String?) -> Unit) {
    val open: () -> String? = {
        runCatching {
            val chooser = javax.swing.JFileChooser().apply {
                fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
                isMultiSelectionEnabled = false
                dialogTitle = "选择缓存目录"
                currentDirectory = File(Settings.cacheDirOverride.ifBlank { Diag.dataDir.absolutePath })
            }
            if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
                chooser.selectedFile?.canonicalPath
            } else {
                null
            }
        }
            .onFailure {
                // R22：对话框失败的降级路径要可诊断（HeadlessException 等），不崩溃
                Diag.warn("[settings] 打开目录选择框失败：${it.javaClass.simpleName}: ${it.message}")
            }
            .getOrNull()
    }
    runCatching {
        if (java.awt.EventQueue.isDispatchThread()) {
            onPicked(open())
        } else {
            java.awt.EventQueue.invokeAndWait { onPicked(open()) }
        }
    }.onFailure {
        Diag.warn("[settings] 目录选择回调异常：${it.javaClass.simpleName}: ${it.message}")
        onPicked(null)
    }
}

/**
 * 执行「迁移到 [DirChange.targetRoot]」并按结果决定是否记录新目录。
 *
 * R1（F36 审计）：迁移源必须是旧缓存根下的两个**子目录**
 * （音频与封面各自 move），因为 AudioCache.kt:153 / CoverLoader.kt:55
 * 都在配置的根目录上追加子目录——旧实现把根目录本身传给 StorageMover，
 * 根目录顶层只有插件数据没有缓存文件，moved 恒为 0 还报「迁移完成」。
 * 同时**不碰根目录本身**：默认根里还有 settings.properties、登录态、
 * logs 等插件数据，误迁会直接弄坏插件配置。
 */
private fun runMigrate(dc: DirChange, onDone: (String?) -> Unit) {
    ApiExec.run({ r ->
        r.onSuccess { (moved, failed) ->
            val (text, apply) = migrationOutcome(moved, failed)
            if (apply) {
                // 只有完整成功才记录新目录（R1：失败项留在旧目录，立刻切目录
                // 会让新旧各占一半；moved=0 更不能伪装成功）
                Settings.setCacheDirOverride(if (dc.restoringDefault) "" else dc.targetRoot)
            }
            SettingsCacheSnapshot.invalidate()
            onDone(text)
        }
        r.onFailure { e -> onDone(e.message?.takeIf { it.isNotBlank() }?.let { "迁移失败：$it" } ?: "迁移失败，请稍后重试") }
    }) {
        val oldRoot = File(Settings.cacheDirOverride.ifBlank { Diag.dataDir.absolutePath })
        val newRoot = File(dc.targetRoot)
        val audio = StorageMover.move(File(oldRoot, "audio-cache"), File(newRoot, "audio-cache"))
        val cover = StorageMover.move(File(oldRoot, "cover-cache"), File(newRoot, "cover-cache"))
        (audio.moved + cover.moved) to (audio.failed + cover.failed)
    }
}

/**
 * 执行「删除旧目录缓存」并记录新目录。
 *
 * 与迁移同样按两个子目录删（R1）；删除目标是「旧缓存不再存在」，
 * 删到 0 个说明旧目录本来就空——目标已达成，照常应用目录变更
 * （deletionOutcome 的语义，见 SaltControls.kt）。
 */
private fun runDeleteOld(dc: DirChange, onDone: (String?) -> Unit) {
    ApiExec.run({ r ->
        r.onSuccess { deleted ->
            val (text, _) = deletionOutcome(deleted)
            Settings.setCacheDirOverride(if (dc.restoringDefault) "" else dc.targetRoot)
            SettingsCacheSnapshot.invalidate()
            onDone(text)
        }
        r.onFailure { e -> onDone(e.message?.takeIf { it.isNotBlank() }?.let { "删除失败：$it" } ?: "删除失败，请稍后重试") }
    }) {
        val oldRoot = File(Settings.cacheDirOverride.ifBlank { Diag.dataDir.absolutePath })
        StorageMover.deleteAll(File(oldRoot, "audio-cache")) +
            StorageMover.deleteAll(File(oldRoot, "cover-cache"))
    }
}

/** 设置页统一通透玻璃选项胶囊（搭配 FlowRow 自动换行，避免双列卡片下横向裁切）。 */
@Composable
internal fun SettingsPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    accentLabel: Boolean = false,
) {
    val c = KugouTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
            .border(
                1.dp,
                if (selected) c.accent.copy(alpha = 0.48f) else Color.White.copy(alpha = 0.09f),
                RoundedCornerShape(999.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = when {
                    selected -> c.text
                    accentLabel -> c.accent
                    else -> c.muted
                },
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

/** 字节数格式化。 */
private fun formatSize(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
    else -> String.format(Locale.ROOT, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
}

private fun formatAudioCacheSummary(bytes: Long, count: Int): String =
    if (count > 0) "${formatSize(bytes)} · $count 首" else formatSize(bytes)

private fun formatCoverCacheSummary(bytes: Long, count: Int): String =
    if (count > 0) "${formatSize(bytes)} · $count 张" else formatSize(bytes)

internal data class CacheStatsSnapshot(
    val audioBytes: Long,
    val audioCount: Int,
    val coverBytes: Long,
    val coverCount: Int,
    val updatedAtMs: Long,
)

/**
 * 设置页缓存统计 30s 短时快照：
 * - 切回设置页时直接 0ms 显示缓存占用，避免每次进入都闪烁「计算中…」并反复扫盘；
 * - 任意清理 / 删单曲 / 目录迁移操作都会立即 [invalidate]，保证统计即时一致。
 */
internal object SettingsCacheSnapshot {
    private const val TTL_MS = 30_000L

    @Volatile
    private var cached: CacheStatsSnapshot? = null

    fun getIfFresh(nowMs: Long = System.currentTimeMillis()): CacheStatsSnapshot? {
        val snap = cached ?: return null
        return if (nowMs - snap.updatedAtMs <= TTL_MS) snap else null
    }

    fun put(audioBytes: Long, audioCount: Int, coverBytes: Long, coverCount: Int) {
        cached = CacheStatsSnapshot(
            audioBytes = audioBytes,
            audioCount = audioCount,
            coverBytes = coverBytes,
            coverCount = coverCount,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun invalidate() {
        cached = null
    }
}
