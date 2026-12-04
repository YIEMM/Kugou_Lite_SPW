package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

/**
 * 设置页标准行组件（设置页全面改造 2026-11-28）。
 *
 * <h2>为什么要有这一层</h2>
 *
 * 改造前 SettingsPage 里的每种设置行都是手写的 Row/Column+Text3 组合，
 * 内边距（水平 16 / 垂直 12）、副标题缩进（top 2dp）、右侧控件对齐各写各的，
 * 六个分组十几行下来视觉漂移不可避免。这里把「标题 + 可选说明 + 右侧控件区」
 * 收敛成一个 [SaltSettingRow]，行内布局只有一处定义，与 SettingsPage 既有行
 * （水平 16dp、垂直 12dp、CenterVertically）保持同一风格。
 *
 * <h2>为什么开关是自绘的（R18–R22）</h2>
 *
 * 宿主 Salt 组件里有没有 Switch、签名长什么样都是混淆符号，走反射定位
 * 要做完整的候选检索 + 降级（HostTargets 模式），为一个开关不值得；
 * 而且一旦定位失败还得维护第二条自绘路径。直接用 Compose 基元
 * （Box + background + clip + border）画一个 40×22 的轨道滑块，视觉贴近
 * Salt 的中性风格：选中态用主题强调色（accent 在 Salt 里本来就只作
 * 少量功能点缀，开关的「开」就是这种功能状态），未选中用 subtle 底 +
 * line 描边。**不引用任何宿主类名**，写死混淆类名的规则（R18）天然满足。
 *
 * <h2>为什么滑块不加载入动画</h2>
 *
 * 平滑动画要 `androidx.compose.animation`（animateDpAsState），插件的
 * compileOnly 依赖只保证 ui/foundation/runtime；foundation 是否传递
 * animation 取决于宿主版本，不能赌。开关只关心状态正确，不做动画。
 */
// ============================================================ 分组结构（纯数据，可测）

/**
 * 设置页分组标题与渲染顺序的唯一事实来源。
 *
 * 分组重排（常规/播放/存储/账号/福利/关于）对齐宿主 Salt Player 自己的
 * 设置页结构；顺序调整必须过 SaltControlsTest 的顺序锁定测试。
 */
internal object SettingsGroups {
    const val General = "常规"
    const val Playback = "播放"
    const val Storage = "存储"
    const val Account = "账号"
    const val Welfare = "福利"
    const val About = "关于"

    /** 渲染顺序。 */
    val order = listOf(General, Playback, Storage, Account, Welfare, About)
}

// ============================================================ 启动页选项（纯数据，可测）

/** 启动页选择器的一个选项：[raw] 是写入 Settings 的值（KugouLiteTab 枚举名小写）。 */
data class StartupTabOption(val raw: String, val label: String)

/**
 * 启动页可选项：只列用户在意的顶层页。
 *
 * 详情类页（songlist/discoverdetail/discovereditor/artist/album/login/
 * cachemanage）不列——作为「打开插件先去哪」没有意义，列出来反而诱导
 * 用户选一个每次启动都打不开完整上下文的页面。
 *
 * 三处手写清单（sidecar/Settings 的合法集合、KugouLitePage.startupTabFromRaw
 * 的映射、本清单）必须同步，SaltControlsTest 会三边对齐（sidecar 禁止反向
 * import ui，只能镜像字符串，这是存储层文档写明的既定约束）。
 */
val startupTabOptions: List<StartupTabOption> = listOf(
    StartupTabOption("home", "主页"),
    StartupTabOption("search", "搜索"),
    StartupTabOption("playlists", "我的音乐"),
    StartupTabOption("ranks", "排行榜"),
    StartupTabOption("daily", "每日推荐"),
    StartupTabOption("square", "歌单广场"),
    StartupTabOption("history", "播放历史"),
    StartupTabOption("welfare", "签到日历"),
    StartupTabOption("settings", "设置"),
)

/**
 * 存储的启动页原始值 → 选择器选项（用于显示当前选中）。
 *
 * `discover` 是历史别名（Home 页渲染的就是发现页），显示时等同 home；
 * 未知值返回 null，UI 不显示选中态（不伪装成主页，如实反映存储内容）。
 */
fun startupTabOptionFor(raw: String?): StartupTabOption? {
    val key = raw?.trim()?.lowercase()
    return startupTabOptions.firstOrNull { it.raw == key }
        ?: if (key == "discover") startupTabOptions.first { it.raw == "home" } else null
}

// ============================================================ 睡眠定时选项（纯数据，可测）

/**
 * 睡眠定时选择器的一个选项。
 *
 * [mode] 是本插件状态机的内部状态（SleepTimerMode.Off / Countdown 占位 /
 * AfterCurrentTrack / AfterCurrentQueue）；[label] 是行标题，[hint] 是
 * 未选中时右侧的说明文字。
 */
data class SleepTimerOption(
    val mode: cn.spw.kugou.lite.host.SleepTimerMode,
    val label: String,
    val hint: String,
)

/**
 * 睡眠定时可选项（顺序即渲染顺序）。
 *
 * ## 为什么 Countdown 只用一条 30 分钟，没有 15/45/60 一堆
 *
 * 上游 md3 用拨盘做「任意分钟」，宿主设置页这边没有拨盘可用，只放一排数字
 * 会让卡片膨胀。取舍：**只给一个常用档（30 分钟）+ 关闭 + 两个播完即停**，
 * 其余常见时长（15/45/60）用同一入口重复点击即可调整——用户真正想要的是
 * 「今晚别放一整夜」，而不是精确到分钟。
 *
 * 三个 mode 互斥，选中项在 UI 上显示当前剩余时间（见 SettingsPage）。
 */
val sleepTimerOptions: List<SleepTimerOption> = listOf(
    SleepTimerOption(
        cn.spw.kugou.lite.host.SleepTimerMode.Off,
        "关闭",
        "不自动暂停",
    ),
    SleepTimerOption(
        cn.spw.kugou.lite.host.SleepTimerMode.Countdown(0L),
        "30 分钟后",
        "从点下这一刻开始计时",
    ),
    SleepTimerOption(
        cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentTrack,
        "播完当前歌曲后",
        "这一首唱完就暂停",
    ),
    SleepTimerOption(
        cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentQueue,
        "播完当前队列后",
        "整个播放队列放完才暂停",
    ),
)

/** 睡眠定时选项的默认倒计时分钟数（点「30 分钟后」时用）。 */
internal const val SLEEP_TIMER_DEFAULT_MINUTES = 30

/**
 * 选项 → 应用动作。放在这里而不是 SettingsPage：它是纯映射逻辑，可单测，
 * 且 UI 层只负责回调，便于把「点哪一项等于设什么」锁进测试。
 *
 * [nowMillis] 由调用方传入（UI 用 System.currentTimeMillis()），
 * 状态机自身不读时钟的约定不被这里破坏。
 */
internal fun applySleepTimerOption(
    mode: cn.spw.kugou.lite.host.SleepTimerMode,
    nowMillis: Long = System.currentTimeMillis(),
) {
    when (mode) {
        cn.spw.kugou.lite.host.SleepTimerMode.Off ->
            cn.spw.kugou.lite.host.SleepTimer.cancel()
        is cn.spw.kugou.lite.host.SleepTimerMode.Countdown ->
            cn.spw.kugou.lite.host.SleepTimer.setCountdown(SLEEP_TIMER_DEFAULT_MINUTES, nowMillis)
        cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentTrack ->
            cn.spw.kugou.lite.host.SleepTimer.setAfterTrack()
        cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentQueue ->
            cn.spw.kugou.lite.host.SleepTimer.setAfterQueue()
    }
}

/**
 * 选项与当前状态是否属于同一「种类」。
 *
 * ## 为什么不能直接用 `==`
 *
 * 倒计时是 data class Countdown(deadlineMillis)：选项表里的占位值
 * Countdown(0L) 与真实状态的 Countdown(now+30min) **结构上永不相等**，
 * 用 == 会导致「点了 30 分钟那一行却没有任何一行高亮」。
 * 睡眠定时的语义是「种类」（关闭/倒计时/播完本曲/播完队列），
 * 所以按种类匹配，deadline 不参与。
 */
internal fun sleepTimerKindMatches(
    option: cn.spw.kugou.lite.host.SleepTimerMode,
    current: cn.spw.kugou.lite.host.SleepTimerMode,
): Boolean = when (option) {
    cn.spw.kugou.lite.host.SleepTimerMode.Off ->
        current === cn.spw.kugou.lite.host.SleepTimerMode.Off
    is cn.spw.kugou.lite.host.SleepTimerMode.Countdown ->
        current is cn.spw.kugou.lite.host.SleepTimerMode.Countdown
    cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentTrack ->
        current === cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentTrack
    cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentQueue ->
        current === cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentQueue
}

/**
 * 剩余毫秒 → MM:SS。
 *
 * 与状态机内部同一条规则（向上取整、负数钳 0），但**重复实现**是刻意的：
 * UI 层拿到的是「上一次刷新时快照下来的剩余」，不是状态机内部时钟，
 * 两者混用会让显示依赖状态机被读的时刻，测试也就不好断言了。
 */
internal fun formatSleepRemaining(millis: Long): String {
    val left = if (millis > 0) millis else 0L
    val totalSec = (left + 999L) / 1000L
    val minutes = totalSec / 60L
    val seconds = totalSec % 60L
    return (if (minutes < 10) "0" else "") + minutes + ":" + (if (seconds < 10) "0" else "") + seconds
}

/**
 * 选中项的整行说明（subtitle）。
 *
 * [remainingMillis] 由 UI 每秒刷新后传入；非倒计时状态下用不到，
 * 传 0 即可。
 */
internal fun sleepTimerStatusText(
    mode: cn.spw.kugou.lite.host.SleepTimerMode,
    remainingMillis: Long,
): String = when (mode) {
    cn.spw.kugou.lite.host.SleepTimerMode.Off -> "定时关闭：未启用"
    is cn.spw.kugou.lite.host.SleepTimerMode.Countdown ->
        "定时关闭：" + formatSleepRemaining(remainingMillis) + " 后"
    cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentTrack -> "定时关闭：播完当前歌曲后"
    cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentQueue -> "定时关闭：播完当前队列后"
}

/**
 * 选中项右侧的尾随文字。
 *
 * 关闭态显示勾选符号（跟音质选择器一致的选中标记）；倒计时显示剩余时间，
 * 让用户不用展开也知道还剩多久；两个「播完即停」态显示固定的短标签。
 */
internal fun sleepTimerTrailingText(
    mode: cn.spw.kugou.lite.host.SleepTimerMode,
    remainingMillis: Long,
): String = when (mode) {
    cn.spw.kugou.lite.host.SleepTimerMode.Off -> "✓"
    is cn.spw.kugou.lite.host.SleepTimerMode.Countdown -> formatSleepRemaining(remainingMillis)
    cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentTrack -> "本曲"
    cn.spw.kugou.lite.host.SleepTimerMode.AfterCurrentQueue -> "队列"
}

// ============================================================ 缓存目录流程（纯函数，可测）

/**
 * 目录选择结果归一化：去首尾空白；空白拒绝（返回 null，UI 直接忽略）。
 */
internal fun normalizePickedDir(input: String): String? =
    input.trim().takeIf { it.isNotEmpty() }

/**
 * 两个路径是否指向同一目录。
 *
 * 用 canonical 路径比较：`D:\a\sub\..\a` 与 `D:\a` 是同一目录，
 * 不归一化会误判「目录已变更」。canonicalFile 不要求路径存在；
 * 反射级失败（如 IO 异常）降级为字符串比较——绝不抛异常打断选择流程（R22）。
 */
internal fun isSameCachePath(a: String, b: String): Boolean = runCatching {
    File(a).canonicalFile == File(b).canonicalFile
}.getOrDefault(a.trim() == b.trim())

/** 缓存目录行的摘要文案：未覆盖显示默认目录，已覆盖显示当前目录。 */
internal fun cacheDirSummary(override: String, defaultDir: String): String =
    if (override.isBlank()) "默认：$defaultDir" else "当前：$override"

/**
 * 迁移结果判定（R1/F36 缓存预检审计语义）。@return (提示文案, 是否应用新目录)
 *
 * - 有迁移且无失败 → 应用新目录；
 * - **有失败 → 不应用**：部分文件还留在旧目录，此刻切目录会让新旧目录
 *   各占一半，用户找不到完整缓存；提示可重试，让用户再选一次；
 * - **moved=0 → 不应用并提示异常**：F36 审计过旧实现的假成功
 *   （把缓存根当文件目录 move，moved 恒为 0 还报「迁移完成」），
 *   文案必须如实说「没有文件被迁移」，绝不报成功。
 */
internal fun migrationOutcome(moved: Int, failed: Int): Pair<String, Boolean> = when {
    failed > 0 ->
        "迁移部分失败：成功 $moved 个、失败 $failed 个；缓存目录未变更，可重试" to false
    moved == 0 ->
        "未迁移任何文件：旧缓存目录为空或不存在；缓存目录未变更" to false
    else ->
        "迁移完成 $moved 个文件，缓存目录已变更，重启后生效" to true
}

/**
 * 删除结果判定。@return (提示文案, 是否应用新目录)
 *
 * 删除的目标是「旧缓存不再存在」，删到 0 个说明旧目录本来就空——目标已
 * 达成，仍应用目录变更。区别于迁移：删除没有「半途丢数据」的风险。
 */
internal fun deletionOutcome(deleted: Int): Pair<String, Boolean> =
    if (deleted == 0) {
        "旧缓存目录本来就是空的，缓存目录已变更，重启后生效" to true
    } else {
        "已删除 $deleted 个旧缓存文件，缓存目录已变更，重启后生效" to true
    }

// ============================================================ Composable 组件

/**
 * 设置页标准行：标题 + 可选说明 + 右侧控件区。
 *
 * 行布局与 SettingsPage 既有行一致（水平 16dp / 垂直 12dp /
 * CenterVertically），全设置页复用，行高与缩进只有这一处定义。
 *
 * @param title 主标题（Text3 主文字色；[danger] 时用危险色，如「退出登录」）
 * @param subtitle 可选说明文字（muted，紧跟标题下 2dp）
 * @param onClick 整行点击回调；null 表示不可点（纯信息行）
 * @param trailing 右侧控件区（开关、当前值、箭头等），无接收者的
 *        `@Composable () -> Unit`——自绘组件不需要宿主那种
 *        BoxScope/ColumnScope 对齐，见 [SaltUi] 文档的元数事故记录。
 */
@Composable
fun SaltSettingRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    danger: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = KugouTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text3(title, color = if (danger) c.danger else c.text)
            if (subtitle != null) {
                Text3(
                    subtitle,
                    color = c.muted,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        trailing?.invoke()
    }
}

/**
 * 自绘开关（Box 基元，不引用宿主混淆组件——R18–R22）。
 *
 * 40×22 圆角轨道 + 16dp 圆形滑块：开=accent 轨道 + 白滑块，关=subtle 底 +
 * line 描边 + faint 滑块。accent 在 Salt 设计语言里本来就只作少量功能
 * 点缀，开关的「开」正是这种功能状态（同进度条的用法）。
 *
 * 滑块白是开关专属的 on-color（配蓝底在深浅主题都可读），不属于
 * 「页面配色必须走主题 Token」的范畴——页面文字/底色仍然全部取主题。
 */
@Composable
fun SaltSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = KugouTheme.colors
    Box(
        modifier
            .width(40.dp)
            .height(22.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(if (checked) c.accent else c.subtle)
            .then(
                if (checked) Modifier
                else Modifier.border(1.dp, c.line, RoundedCornerShape(11.dp)),
            )
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .padding(horizontal = 3.dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(if (checked) Color.White else c.faint),
        )
    }
}

/**
 * 开关行：标准行 + 右侧自绘开关。
 *
 * 整行可点切换（与 WelfarePage 既有「自动签到」整行点击的交互一致），
 * 而不是只能点开关本体——桌面端命中区域越大越好点。
 *
 * 用于调试日志（Settings.logDebug）、自动签到（WelfareApi.autoSignIn）等布尔项。
 */
@Composable
fun SaltSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    SaltSettingRow(
        title = title,
        modifier = modifier,
        subtitle = subtitle,
        onClick = { onCheckedChange(!checked) },
        trailing = {
            SaltSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
        },
    )
}

/**
 * 设置分组标题（自绘，瀑布流专用）。
 *
 * ## 为什么不再用宿主 SaltGroupTitle（ItemOuterTitle）
 *
 * 宿主组件自带的水平缩进（实测 ~32px+）是按「单列 + 卡片自带 padding」的旧布局
 * 调的；瀑布流把卡片边距收进 MasonryFlow 注入后，标题缩进与卡片左缘脱节
 * （用户反馈 2026-11-28：标题要往左挪）。自绘后缩进固定 16dp——与左列卡片边框
 * 精确对齐（右列卡片内缘 10dp，标题凸 6dp，深色下不可辨）。
 *
 * 垂直尺寸同步收紧：top 16dp 维持组间呼吸感（原来靠宿主组件的大内边距），
 * bottom 2dp 让标题贴住它引导的卡片。
 */
@Composable
internal fun MasonryGroupTitle(title: String, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    BasicText(
        text = title,
        modifier = modifier.padding(start = 16.dp, top = 16.dp, bottom = 2.dp),
        style = TextStyle(color = c.faint, fontSize = 12.sp, fontWeight = FontWeight.Medium),
    )
}

// ============================================================ 瀑布流排布（用户需求：设置分组卡片自适应 1~2 列）

/**
 * 瀑布流列数判定：宽度达到 [twoColumnMinWidthPx] 出 2 列，否则单列。
 *
 * 防御：宽度非正（宿主尚未量出尺寸）一律单列，不猜。
 */
internal fun masonryColumnCount(maxWidthPx: Int, twoColumnMinWidthPx: Int): Int =
    if (maxWidthPx >= twoColumnMinWidthPx && twoColumnMinWidthPx > 0) 2 else 1

/**
 * 瀑布流分配：第 i 张卡片进**当前最矮**的列（平局取最左，保证确定性）。
 * 返回与 [heights] 等长的列下标列表；[columns] < 1 防御为单列。
 *
 * 这是 Pinterest 式最短列优先的经典策略：矮卡补在长卡旁边，两列高度自然趋平。
 */
internal fun assignMasonryColumns(heights: List<Int>, columns: Int): List<Int> {
    if (heights.isEmpty()) return emptyList()
    val n = if (columns < 1) 1 else columns
    val colHeights = IntArray(n)
    return heights.map { h ->
        val c = colHeights.indices.minByOrNull { colHeights[it] }!!
        colHeights[c] += h
        c
    }
}

// 槽内容缩进（dp）。卡片水平边距由 MasonryFlow 统一注入（SettingsPage 的 SaltCard
// 不再自带 padding(horizontal)）：外缘 16dp 保持窗口边距不变；两列时内缘 10dp，
// 列距 = 10+10 = 20px（用户反馈 32px 横向过松，2026-11-28）。
private const val MASONRY_INSET_OUTER = 16
private const val MASONRY_INSET_INNER = 10

/**
 * 第 [col] 列的槽内容**起始**缩进（dp）。
 * 单列 = 16（窗口边距）；两列左列 = 16、右列 = 10。
 * 注意右列分组标题（宿主组件自带 16dp 缩进）会比卡片边框凸出 6dp，深色主题下不可辨。
 */
internal fun masonryInsetStart(col: Int, cols: Int): Int =
    if (cols == 2 && col == 1) MASONRY_INSET_INNER else MASONRY_INSET_OUTER

/**
 * 该列数下槽内容的**总**水平 inset（dp）：测量约束宽 = 槽宽 - 总 inset。
 * 两列必须 16+10 = 10+16 = 26 —— 左右列总 inset 相等，测量宽度才与
 * 「卡进哪列」无关（高度依赖宽度、分配依赖高度，不能互相依赖）。
 */
internal fun masonryContentInset(cols: Int): Int =
    if (cols == 2) MASONRY_INSET_OUTER + MASONRY_INSET_INNER else 2 * MASONRY_INSET_OUTER

/**
 * 设置页瀑布流容器：把 [slots]（每个 = 一个分组的标题 + 卡片）按宽度自适应排成
 * 1~2 列，每张卡进当前最矮的列（[assignMasonryColumns]）。
 *
 * ## 为什么不用 LazyVerticalStaggeredGrid / FlowRow
 *
 * staggered grid 是实验性 API 且自带滚动——页面外框由宿主提供滚动容器
 * （KugouLitePage 布局硬约束），再套自己的滚动会让滚动范围归零。这里用
 * SubcomposeLayout 一次性量出每槽高度再排布：六个分组都是小卡，急切测量无性能问题。
 *
 * ## 缩进语义（P3 布局硬约束的瀑布流适配）
 *
 * 卡片的水平边距**由本容器统一注入**（[masonryInsetStart]/[masonryContentInset]），
 * SettingsPage 的 SaltCard **不再自带** padding(horizontal = 16.dp)。外缘 16dp 保持
 * 窗口边距与「分组标题（宿主组件自带 16dp 缩进）对齐卡片左缘」的原观感；两列时
 * 内缘 10dp 使视觉列距 = 10+10 = 20px（用户反馈 32px 横向过松、与纵向不成比例，
 * 2026-11-28 截图）。仅右列标题会凸出卡片边框 6dp，深色下不可辨。
 *
 * @param slots 每个槽 = 一个分组的完整内容（标题 + 卡片），槽内自带垂直间距
 * @param verticalGap 槽间垂直间距（与页面原 spacedBy(12.dp) 一致）
 * @param twoColumnMinWidth 出两列的最小内容宽度（640dp 保证每槽内容 ≥ 300dp，
 *   能容纳容量快捷档/限流行）
 */
@Composable
internal fun MasonryFlow(
    slots: List<@Composable () -> Unit>,
    modifier: Modifier = Modifier,
    verticalGap: Dp = 12.dp,
    twoColumnMinWidth: Dp = 640.dp,
) {
    SubcomposeLayout(modifier) { constraints ->
        val maxW = constraints.maxWidth
        val cols = masonryColumnCount(maxW, twoColumnMinWidth.roundToPx())
        val vGap = verticalGap.roundToPx()
        val slotWidth = maxW / cols
        // 测量宽度按「总 inset」收缩——与卡进哪列无关（见 masonryContentInset 文档）
        val contentW = (slotWidth - masonryContentInset(cols).dp.roundToPx()).coerceAtLeast(0)

        val placeables = slots.map { slot ->
            subcompose(slot) { slot() }.map {
                it.measure(Constraints(minWidth = contentW, maxWidth = contentW))
            }
        }
        val heights = placeables.map { ps -> ps.maxOf { it.height } }
        val colOf = assignMasonryColumns(heights, cols)

        // 每列高度（含槽间垂直 gap）；总高 = 最高列去掉末尾多算的一个 gap
        val colY = IntArray(cols)
        colOf.forEachIndexed { i, col -> colY[col] += heights[i] + vGap }
        val totalH = ((colY.maxOrNull() ?: vGap) - vGap).coerceAtLeast(0)

        layout(maxW, totalH) {
            val y = IntArray(cols)
            colOf.forEachIndexed { i, col ->
                val x = col * slotWidth + masonryInsetStart(col, cols).dp.roundToPx()
                placeables[i].forEach { p -> p.place(x = x, y = y[col]) }
                y[col] += heights[i] + vGap
            }
        }
    }
}
