package cn.spw.kugou.lite.ui

import java.util.Locale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import cn.spw.kugou.lite.BuildInfo
import cn.spw.kugou.lite.host.TrackWatcher
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.AmllExternalPlayback
import cn.spw.kugou.lite.host.PreloadPolicy
import cn.spw.kugou.lite.host.SleepTimer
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
@Composable
fun SettingsPage() {
    val c = KugouTheme.colors
    var quality by remember { mutableStateOf(Settings.quality) }
    var cacheText by remember { mutableStateOf("计算中…") }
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
    // G10 预载：开关 + 向后预载数（即时生效，切歌时读 Settings）
    var preloadAhead by remember { mutableStateOf(Settings.preloadAhead) }
    var preloadCount by remember { mutableStateOf(Settings.preloadAheadCount) }
    var preloadText by remember { mutableStateOf<String?>(null) }
    // G15 播放历史上报：开关 + 阈值（10~300s，0 关闭；即时生效）
    var listenReportOn by remember { mutableStateOf(Settings.listenReportEnabled) }
    var listenThreshold by remember { mutableStateOf(Settings.listenReportThresholdSec) }
    var autoSign by remember { mutableStateOf(WelfareApi.autoSignIn) }
    // T1#13 睡眠定时：本页只做「选择 + 状态显示」。
    // 真正的计时与触发在 host/SleepTimerWiring，UI 不持有任何定时器——
    // 页面切走后倒计时必须继续跑（否则用户离开设置页定时就失效）。
    // 订阅方用每秒刷新的 now 让剩余时间文字跟着走，仅此而已。
    var sleepMode by remember { mutableStateOf(SleepTimer.mode) }
    // 每秒自增一次，唯一作用是触发重组让剩余时间文字刷新。
    // 用自增计数而不是把 now 存进 state：后者每秒都让 remember 里的值变，
    // 语义上「我在看第几秒」比「现在几点」更贴近实际用途。
    var sleepTick by remember { mutableStateOf(0L) }
    // 待二次确认的缓存目录变更（null = 无；存储层文档要求迁移/删除二选一后才落盘）
    var dirConfirm by remember { mutableStateOf<DirChange?>(null) }

    // T1#13 睡眠定时：设置页存活期间每秒刷新一次剩余时间。
    // 定时本身跑在 host/SleepTimerWiring 的调度线程上，这个 effect 只负责
    // 「让文字动起来」——离开设置页它会被取消，倒计时丝毫不受影响。
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(1_000L)
            // 到点后状态机会自己归 Off，这里同步回 UI 的镜像值
            sleepMode = SleepTimer.mode
            sleepTick++
        }
    }

    // 首次进入时算一次缓存占用（可能较慢，放后台）
    LaunchedEffect(Unit) {
        ApiExec.run({ r ->
            r.onSuccess { size ->
                cacheText = formatSize(size)
            }
            r.onFailure { cacheText = "统计失败" }
        }) {
            AudioCache.usage()
        }
    }

    // 瀑布流排布（用户需求 2026-11-28）：分组卡片自适应 1~2 列，每张卡进当前最矮的列。
    // 槽内保持 P3 缩进语义不变（标题自带 16dp、卡片自加 padding(horizontal=16.dp)）；
    // 窄窗口回落单列时与原布局完全一致。
    MasonryFlow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
        slots = listOf(
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 常规
        MasonryGroupTitle(SettingsGroups.General)

        SaltCard(Modifier.fillMaxWidth()) {
            SaltSettingRow(
                "启动页",
                subtitle = "打开插件页面时默认进入的页面",
            )
            // 选项 9 个：3 列固定换行（不依赖 FlowRow 实验性 API，行宽足够容纳 3 个 4 字标签）
            startupTabOptions.chunked(3).forEach { rowOpts ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 2.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowOpts.forEach { o ->
                        val selected = startupTabOptionFor(startupTabRaw)?.raw == o.raw
                        Text3(
                            o.label,
                            color = if (selected) c.accent else c.faint,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    Settings.setStartupTab(o.raw)
                                    startupTabRaw = o.raw
                                    startupText = "已设为「${o.label}」，重新打开插件页面时生效"
                                    Diag.info("[settings] 启动页已设为 ${o.raw}")
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            startupText?.let {
                Text3(it, color = c.faint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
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
                title = "AMLL适配",
                subtitle = "控制本插件与 AMLL 插件的全部互通（歌词投喂、底栏信息、外部播放源）。关闭后 AMLL 恢复原生界面",
                checked = amllBridge,
                onCheckedChange = { next ->
                    Settings.setAmllBridge(next)
                    AmllExternalPlayback.setEnabled(next)
                    amllBridge = next
                    Diag.info("[settings] AMLL适配已${if (next) "开启" else "关闭"}")
                },
            )

            // G10 预载：开关 + 数量（0..20）。即时生效（切歌时读 Settings），无需重启。
            // 数量行复用封面限流卡片的「选项 chips」交互（0/3/7/10/15/20）。0 = 关闭。
            SaltSwitchRow(
                title = "切歌自动预载",
                subtitle = "播放时提前缓存队列中前 ${PreloadPolicy.FORWARD_FIXED} 首与后 $preloadCount 首，切歌零等待。弱网可调小或关闭",
                checked = preloadAhead,
                onCheckedChange = { next ->
                    Settings.setPreload(next, preloadCount)
                    preloadAhead = next
                    preloadText = if (next) "已开启 · 向后 $preloadCount 首" else "已关闭"
                    Diag.info("[settings] 切歌自动预载已${if (next) "开启" else "关闭"}（向后 $preloadCount 首）")
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(0, 3, 7, 10, 15, 20).forEach { v ->
                    val selected = preloadCount == v
                    Text3(
                        if (v == 0) "关" else "$v 首",
                        color = if (selected) c.accent else c.faint,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                Settings.setPreload(preloadAhead, v)
                                preloadCount = v
                                preloadText = "已设为向后 $v 首" + if (v == 0) "（等效关闭）" else ""
                                Diag.info("[settings] 预载数量已设为 $v")
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            preloadText?.let {
                Text3(it, color = c.faint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }

            // G15 播放历史上报：开关 + 阈值。即时生效（ListenReporter 阈值判定在
            // TrackWatcher 轮询线程，每轮读 Settings），改完不用重启。
            SaltSwitchRow(
                title = "播放历史上报",
                subtitle = "真实播放满阈值后记入酷狗听歌历史（暂停不计时，同曲每次运行只记一次）",
                checked = listenReportOn,
                onCheckedChange = { next ->
                    Settings.setListenReport(next, listenThreshold)
                    listenReportOn = next
                    TrackWatcher.resetListenReporterForTest()
                    Diag.info("[settings] 播放历史上报已" + (if (next) "开启（阈值 " + listenThreshold + "s）" else "关闭"))
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(30, 60, 120, 180, 300).forEach { v ->
                    val selected = listenThreshold == v
                    Text3(
                        "${v}s",
                        color = if (selected) c.accent else c.faint,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                Settings.setListenReport(listenReportOn, v)
                                listenThreshold = v
                                TrackWatcher.resetListenReporterForTest()
                                Diag.info("[settings] 上报阈值已设为 " + v + "s")
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            // 发现页编辑入口：编辑面板是 push 进来的独立帧，返回时发现页自动刷新
            //（PageNav.pop 对 DiscoverEditor 递增 discoverRefresh）
            SaltSettingRow(
                "发现页编辑",
                subtitle = "自定义发现页的区块显示、顺序与数量",
                onClick = {
                    Diag.info("[settings] 前往发现页编辑面板")
                    PageNav.openDiscoverEditor()
                },
                trailing = { Text3("›", color = c.faint) },
            )
        }

            } },
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 播放
        MasonryGroupTitle(SettingsGroups.Playback)

        SaltCard(Modifier.fillMaxWidth()) {
            Settings.Quality.entries.forEach { q ->
                SaltSettingRow(
                    q.label,
                    subtitle = q.hint,
                    onClick = {
                        Settings.setQuality(q)
                        quality = q
                        Diag.info("[settings] 音质切换为 ${q.label}")
                    },
                    trailing = { if (quality == q) Text3("✓", color = c.text) },
                )
            }
        }

        // 睡眠定时：三态互斥选项。选中即为「设置」（重置覆盖旧态），
        // 未选中项点一下直接生效，不需要额外的「确定」按钮。
        // 遍历用 for 而不是 forEach：SaltSettingRow 是 @Composable，
        // 内联在 for 里编译器能推断为可组合上下文；包成 forEach 的
        // lambda 是普通函数类型，会报「@Composable 不在可组合上下文」。
        SaltCard(Modifier.fillMaxWidth()) {
            for (opt in sleepTimerOptions) {
                // sleepTick 每秒自增，读它让本行参与重组（Compose 会追踪读取的
                // state）；remaining 才是真正要显示的剩余毫秒。
                val remaining = if (sleepTick >= 0L) SleepTimer.remainingMillis() else 0L
                SaltSettingRow(
                    opt.label,
                    subtitle = if (sleepTimerKindMatches(opt.mode, sleepMode)) {
                        sleepTimerStatusText(sleepMode, remaining)
                    } else {
                        opt.hint
                    },
                    onClick = {
                        applySleepTimerOption(opt.mode)
                        sleepMode = SleepTimer.mode
                    },
                    trailing = {
                        if (sleepTimerKindMatches(opt.mode, sleepMode)) {
                            Text3(sleepTimerTrailingText(sleepMode, remaining), color = c.text)
                        }
                    },
                )
            }
        }

            } },
            { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // ==================================================== 存储
        MasonryGroupTitle(SettingsGroups.Storage)

        SaltCard(Modifier.fillMaxWidth()) {
            SaltSettingRow(
                "音频缓存",
                subtitle = "已下载的歌曲与封面 · 点按可逐条管理",
                onClick = {
                    Diag.info("[settings] 前往缓存管理")
                    PageNav.push(KugouLiteTab.CacheManage)
                },
                trailing = { Text3(cacheText, color = c.muted) },
            )
            // TODO: 封面缓存（cover-cache）目前没有独立的清理动作——CoverLoader 只有
            //  clearMemory()（内存位图），磁盘文件清理需要 sidecar 提供接口后再补
            //  「清理封面缓存」入口（F36 R5）。
            SaltSettingRow(
                "清除缓存",
                onClick = {
                    cacheText = "清理中…"
                    ApiExec.run({ r ->
                        r.onSuccess { cacheText = "0 B" }
                        r.onFailure { cacheText = "清理失败" }
                    }) {
                        AudioCache.clear()
                        AudioCache.usage()
                    }
                },
            )

            // 容量上限（F36 R5 文案）：上限按目录分别 enforce（音频与封面各一份配额），
            // 合计占用可达 2 倍——必须如实说「每类各 X GB」，不能让用户以为总共 1 GB
            SaltSettingRow(
                "容量上限",
                subtitle = "音频缓存与封面缓存每类各 ${Settings.cacheLimitGb} GB · 重启后生效",
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(1, 2, 5, 10, 20).forEach { gb ->
                    Text3(
                        gb.toString() + "G",
                        color = if (Settings.cacheLimitGb == gb) c.accent else c.faint,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                Settings.setCacheLimitGb(gb)
                                limitText = "已设为 " + gb + " GB（每类缓存各 " + gb + " GB，重启后生效）"
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            limitText?.let {
                Text3(it, color = c.faint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            // 自定义输入（用户需求：设置内容更加自定义——快捷档之外支持任意值）
            var showLimitInput by remember { mutableStateOf(false) }
            var limitInput by remember { mutableStateOf("") }
            Text3(
                "自定义容量…",
                color = c.accent,
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp)
                    .clickable { showLimitInput = !showLimitInput; limitInput = "" },
            )
            if (showLimitInput) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.foundation.text.BasicTextField(
                        value = limitInput,
                        onValueChange = { limitInput = it },
                        textStyle = androidx.compose.ui.text.TextStyle(color = c.text),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .width(120.dp),
                        decorationBox = { inner ->
                            androidx.compose.foundation.layout.Box {
                                if (limitInput.isEmpty()) Text3("1~100 的整数", color = c.faint)
                                inner()
                            }
                        },
                    )
                    Text3(
                        "应用",
                        color = c.accent,
                        modifier = Modifier.clickable {
                            val v = parseCacheLimitGb(limitInput)
                            if (v == null) {
                                limitText = "输入无效：请输入 1~100 的整数"
                            } else {
                                Settings.setCacheLimitGb(v)
                                limitText = "已设为 " + v + " GB（每类缓存各 " + v + " GB，重启后生效）"
                            }
                        },
                    )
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
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text3(
                        if (dc.restoringDefault) "恢复默认目录：" + dc.targetRoot else "新目录：" + dc.targetRoot,
                        color = c.text,
                        maxLines = 2,
                    )
                    Text3(
                        "旧目录的缓存如何处理？（二选一，重启后生效）",
                        color = c.muted,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Row(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text3(
                            "迁移旧数据",
                            color = c.accent,
                            modifier = Modifier.clickable {
                                runMigrate(dc) { text ->
                                    moveText = text
                                    dirConfirm = null
                                }
                            },
                        )
                        Text3(
                            "删除旧数据",
                            color = c.danger,
                            modifier = Modifier.clickable {
                                runDeleteOld(dc) { text ->
                                    moveText = text
                                    dirConfirm = null
                                }
                            },
                        )
                        Text3("取消", color = c.faint, modifier = Modifier.clickable { dirConfirm = null })
                    }
                    Text3(
                        "迁移 = 旧缓存整体搬到新目录；删除 = 清空旧目录且不可恢复",
                        color = c.faint,
                        modifier = Modifier.padding(top = 6.dp),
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
                    subtitle = "把缓存迁回插件默认数据目录（迁移或删除二选一）",
                    onClick = {
                        dirConfirm = DirChange(targetRoot = Diag.dataDir.absolutePath, restoringDefault = true)
                    },
                    trailing = { Text3("›", color = c.faint) },
                )
            }

            // 封面请求限流（用户需求：可在设置中调整；自定义支持任意 1~20，立即生效）
            var rateInputMode by remember { mutableStateOf(false) }
            var rateInput by remember { mutableStateOf("") }
            var rateInputInv by remember { mutableStateOf("") }
            SaltSettingRow(
                "封面限流",
                subtitle = "封面请求节流，立即生效 · 当前视图内 " + Settings.coverRateVisible +
                    " / 视图外 " + Settings.coverRateInvisible + " 每秒",
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(4, 6, 8).forEach { v ->
                    Text3(
                        "视图内 " + v,
                        color = if (Settings.coverRateVisible == v) c.accent else c.faint,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                Settings.setCoverRate(v, Settings.coverRateInvisible)
                                rateText = "已设为 视图内 " + v + " / 视图外 " + Settings.coverRateInvisible
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Text3(
                    "自定义…",
                    color = c.accent,
                    modifier = Modifier
                        .clickable { rateInputMode = !rateInputMode; rateInput = "" }
                        .padding(vertical = 6.dp),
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
                    androidx.compose.foundation.text.BasicTextField(
                        value = rateInput,
                        onValueChange = { rateInput = it },
                        textStyle = androidx.compose.ui.text.TextStyle(color = c.text),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .width(60.dp),
                        decorationBox = { inner ->
                            androidx.compose.foundation.layout.Box {
                                if (rateInput.isEmpty()) Text3("视图内 1~20", color = c.faint)
                                inner()
                            }
                        },
                    )
                    Text3("视图外", color = c.faint, modifier = Modifier.padding(vertical = 6.dp))
                    androidx.compose.foundation.text.BasicTextField(
                        value = rateInputInv,
                        onValueChange = { rateInputInv = it },
                        textStyle = androidx.compose.ui.text.TextStyle(color = c.text),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .width(60.dp),
                        decorationBox = { inner ->
                            androidx.compose.foundation.layout.Box {
                                if (rateInputInv.isEmpty()) Text3("1~20", color = c.faint)
                                inner()
                            }
                        },
                    )
                    Text3(
                        "应用",
                        color = c.accent,
                        modifier = Modifier.clickable {
                            val vin = parseCoverRate(rateInput)
                            val vinv = parseCoverRate(rateInputInv)
                            if (vin == null || vinv == null) {
                                rateText = "输入无效：请输入 1~20 的整数"
                            } else {
                                Settings.setCoverRate(vin, vinv)
                                rateText = "已设为 视图内 " + vin + " / 视图外 " + vinv
                            }
                        },
                    )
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
            SaltSettingRow(
                if (AuthStore.isLoggedIn) {
                    "已登录：${AuthStore.nickname ?: AuthStore.userId}"
                } else {
                    "未登录"
                },
                subtitle = "登录后可取流播放、读取我的歌单",
            )

            // -------------------------------------------------- 登录 / 重新登录
            //
            // ## 为什么登录后也要有这个入口
            //
            // token 会过期（几小时后 /user/playlist 返回 20017）。过期后
            // AuthStore 里仍留着旧 token（isLoggedIn=true），唯一的重新登录
            // 入口却在发现页需要登录的区块里（要滚动才能看到），设置页反而
            // 只有「退出登录」。用户被逼着先退出再找入口，路径不通顺。
            //
            // 登录页本身不依赖登录态（扫码成功会覆盖旧 token），所以这里
            // 两种状态都放行：未登录显示「去登录」，已登录显示「重新扫码登录」。
            SaltSettingRow(
                if (AuthStore.isLoggedIn) "重新扫码登录" else "去登录",
                onClick = {
                    Diag.info("[settings] 前往登录页")
                    PageNav.go(KugouLiteTab.Login)
                },
                trailing = { Text3("›", color = c.faint) },
            )

            if (AuthStore.isLoggedIn) {
                SaltSettingRow(
                    "退出登录",
                    danger = true,
                    onClick = {
                        AuthStore.clear()
                        Diag.info("[settings] 已退出登录")
                        PageNav.go(KugouLiteTab.Home)
                    },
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
                trailing = { Text3("›", color = c.faint) },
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
                    text = "音频由本地 Rust 边车取流；歌词与封面写入本地缓存",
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
            onDone(text)
        }
        r.onFailure { onDone("迁移失败：${it.message}") }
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
            onDone(text)
        }
        r.onFailure { onDone("删除失败：${it.message}") }
    }) {
        val oldRoot = File(Settings.cacheDirOverride.ifBlank { Diag.dataDir.absolutePath })
        StorageMover.deleteAll(File(oldRoot, "audio-cache")) +
            StorageMover.deleteAll(File(oldRoot, "cover-cache"))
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
