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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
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
