package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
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
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.KugouApi
import cn.spw.kugou.lite.sidecar.ListenStatsApi
import cn.spw.kugou.lite.sidecar.rememberAsyncState
import java.time.LocalDate
import java.util.Locale

/**
 * 听歌数据页（第二阶段 T-G）—— 对应 MD3 的「听歌统计 / 听歌偏好 / 已购 / 听歌排行」几页的合并。
 *
 * ## 结构（分区块，各自独立加载）
 *
 * [ bt ]听歌等级卡[ /bt ] 累计时长 + LV + 成长值进度条（到下一级）
 * [ bt ]听歌排行[ /bt ]     最近一周 / 全部累计 切换，前 120 首
 * [ bt ]音乐偏好[ /bt ]     语言 / 风格 / 推荐强度的标签开关，保存走 /user/preference/update
 * [ bt ]月度 VIP 记录[ /bt ] 当月日历打勾（只算概念版 svip）
 * [ bt ]已购[ /bt ]         单曲 / 专辑 两个分页列表
 * [ bt ]听歌动态[ /bt ]     好友 / 关注的动态
 *
 * ## 每个区块失败独立重试（对齐 HANDOFF §18 的界面重试规范）
 *
 * 失败 ≠ 空：每个区块各自一个 [rememberAsyncState] + 重试计数，失败时显示
 * 「加载失败：…（点击重试）」，**互不影响** —— 等级接口超时不该拖垮偏好和已购。
 * 成功但为空才显示「暂无…」。
 *
 * ## 未登录
 *
 * 整页只显示「请先登录」+ 按钮，按钮与设置页同款写法（[PageNav.go] 到 Login）。
 * 一个请求都不发：这些接口全部需要登录态，未登录发出去只会拿到一排 20028。
 *
 * ## 范围
 *
 * **只读展示 + 偏好开关**。VIP 领取 / 签到 / 升级的写操作在 [cn.spw.kugou.lite.sidecar.WelfareApi]，
 * 这里不重复。
 */
@Composable
fun UserStatsPage() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 116.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (!AuthStore.isLoggedIn) {
            LoginRequiredBlock()
            return@Column
        }
        GradeBlock()
        RankingBlock()
        PreferenceBlock()
        MonthVipBlock()
        PurchasedBlock()
        DynamicsBlock()
    }
}

// ============================================================ 纯逻辑（可单测）

/** 排行类型 → 文案（与边车 /user/listen 的 type 参数一致）。 */
internal val RANKING_TYPES: List<Pair<Int, String>> = listOf(0 to "最近一周", 1 to "全部累计")

/** 语言偏好词表（标准版安卓客户端口径，MD3 _langOptions 同款；id 是字符串）。 */
internal val LANG_TAGS: List<Pair<String, String>> = listOf(
    "1" to "国语", "2" to "粤语", "4" to "英语", "5" to "日语", "6" to "韩语",
    "7" to "德语", "8" to "法语", "9" to "意大利语", "11" to "葡萄牙语", "13" to "俄语",
    "18" to "小语种", "19" to "闽南语", "20" to "藏语", "21" to "泰语", "22" to "越南语",
)

/** 风格偏好词表（MD3 _styleOptions 同款）。 */
internal val STYLE_TAGS: List<Pair<String, String>> = listOf(
    "1" to "流行", "2" to "摇滚", "3" to "电子", "4" to "古典乐", "5" to "舞曲", "6" to "嘻哈",
    "7" to "爵士", "9" to "纯音乐", "10" to "民谣", "12" to "乡村", "14" to "R&B", "15" to "DJ",
    "16" to "ACG", "21" to "国风", "23" to "传统民歌",
)

/** 推荐模式词表。 */
internal val MODE_OPTIONS: List<Pair<String, String>> = listOf(
    "" to "未设置", "0" to "默认", "1" to "熟悉", "2" to "尝鲜",
)

/** 性别词表。 */
internal val GENDER_OPTIONS: List<Pair<String, String>> = listOf("" to "未设置", "1" to "女", "2" to "男")

/** 年龄段词表（MD3 _ageOptions 同款顺序）。 */
internal val AGE_OPTIONS: List<Pair<String, String>> = listOf(
    "" to "未设置", "1" to "00后", "7" to "05后", "6" to "10后", "8" to "95后", "2" to "90后",
    "9" to "85后", "3" to "80后", "10" to "75后", "4" to "70后", "11" to "65后", "12" to "60后", "0" to "其它",
)

/**
 * 歌曲推荐强度标签（song_lang）。**与 lang / style 的数字 ID 相互独立，不应互转。**
 * 三档：0 屏蔽 / 50 默认 / 100 加大。
 */
internal val SONG_LANG_TAGS: List<Pair<String, String>> = listOf(
    "L1" to "国语", "L2" to "英语", "L5" to "粤语", "L4" to "韩语", "L3" to "日语",
    "L6" to "纯音乐", "S9" to "DJ", "T1" to "翻唱", "N2" to "现场", "S28" to "AI 歌曲",
)

/** song_lang 里的语种标签（官方约束：不可全部屏蔽；L6 纯音乐不算语种）。 */
private val SONG_LANG_LANGUAGES: Set<String> = setOf("L1", "L2", "L5", "L4", "L3")
private const val TAG_DJ = "S9"
private const val TAG_COVER = "T1"

/**
 * 听歌时长格式化（MD3 _formatTotalDuration 同口径）。
 * 0 / 负数 → 「0 分钟」；有天数的只显示「N天M小时」，不再带分钟（卡片放不下）。
 */
internal fun formatListenDuration(seconds: Long): String {
    if (seconds <= 0) return "0 分钟"
    val d = seconds / 86400
    val h = (seconds % 86400) / 3600
    val m = (seconds % 3600) / 60
    if (d > 0) return "${d}天${h}小时"
    if (h > 0) return "${h}小时${m}分"
    return "${m} 分钟"
}

/**
 * lang / style 的提交 JSON 串（MD3 _buildWeightJson 同口径）：
 * - 选中的标签 → 100；
 * - 未选的：服务端有值就保持，但 > 50 的压回 50；服务端没出现过的未选标签**不提交**
 *   （官方示例只带选中的 100 与已知降权的 50，不凭空造键）。
 *
 * 选中项排前面（服务端没有的新选项放最前），便于肉眼核对。
 */
internal fun buildWeightJson(selected: Set<String>, serverMap: Map<String, Int>): String {
    val out = LinkedHashMap<String, Int>()
    // 先放服务端已知的（保持原顺序），再补服务端没有的新选中项
    for ((k, v) in serverMap) {
        out[k] = if (selected.contains(k)) 100 else (if (v > 50) 50 else v)
    }
    for (k in selected) if (!out.containsKey(k)) out[k] = 100
    return weightJsonOf(out)
}

/**
 * song_lang 的提交 JSON 串（MD3 _buildSongLangJson 同口径）：固定标签序 + 服务端返回的
 * 未知标签原样保留（官方词表可能随版本扩充，不认识的不丢）。
 *
 * @param current 十个标签的当前档位；没给的按 [serverMap] 再按 50
 */
internal fun buildSongLangJson(current: Map<String, Int>, serverMap: Map<String, Int>): String {
    val out = LinkedHashMap<String, Int>()
    for ((id, _) in SONG_LANG_TAGS) out[id] = current[id] ?: serverMap[id] ?: 50
    for ((k, v) in serverMap) if (!out.containsKey(k)) out[k] = v
    return weightJsonOf(out)
}

/** 把权重 map 序列化成紧凑 JSON（键值都是简单 ASCII / 数字，不需要转义）。 */
private fun weightJsonOf(map: Map<String, Int>): String =
    buildString {
        var first = true
        append('{')
        for ((k, v) in map) {
            if (!first) append(',')
            first = false
            append("\"").append(k).append("\"").append(":").append(v)
        }
        append('}')
    }

/** 服务端 song_lang → 可编辑初值：已知标签夹紧到 0..100，没给的 50。 */
internal fun initialSongLang(serverMap: Map<String, Int>): Map<String, Int> =
    SONG_LANG_TAGS.associate { (id, _) -> id to (serverMap[id] ?: 50).coerceIn(0, 100) }

/** 约束校验结果。 */
internal data class CheckResult(val isOk: Boolean, val message: String = "") {
    companion object {
        val OK = CheckResult(true)
    }
}

/**
 * 保存前的官方约束校验（MD3 _save 同款）：
 * 1. 语种不可全部屏蔽（至少保留一个非屏蔽语种）；
 * 2. 加大 DJ 强度时不可同时屏蔽翻唱。
 */
internal fun validateSongLang(songLang: Map<String, Int>): CheckResult {
    val allBlocked = SONG_LANG_LANGUAGES.all { (songLang[it] ?: 50) == 0 }
    if (allBlocked) return CheckResult(false, "语种不可全部屏蔽，至少保留一个非屏蔽语种")
    if ((songLang[TAG_DJ] ?: 50) > 50 && (songLang[TAG_COVER] ?: 50) == 0) {
        return CheckResult(false, "加大 DJ 强度时不可同时屏蔽翻唱")
    }
    return CheckResult.OK
}

/** 当月已领取的概念版（svip）日期集合（MD3 签到日历只显示 svip，过滤 tvip）。 */
internal fun receivedDaysOfMonth(entries: List<ListenStatsApi.VipRecordEntry>, year: Int, month: Int): Set<Int> =
    entries.asSequence()
        .filter { it.vipType == "svip" }
        .map { it.day }
        .filter { it.length == 10 && it.startsWith("$year-${month.toString().padStart(2, '0')}-") }
        .map { it.substring(8, 10).toIntOrNull() ?: 0 }
        .filter { it in 1..31 }
        .toSet()

/** 推荐强度的档位文案。 */
internal fun songLangLabel(value: Int): String = when {
    value <= 0 -> "屏蔽"
    value > 50 -> "加大"
    else -> "默认"
}

// ============================================================ 通用小组件

/** 区块外壳：分组标题 + 卡片。水平留白由卡片自己负责（布局铁律：外层不加水平 padding）。 */
@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    val c = KugouTheme.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicText(
            text = title,
            style = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold),
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
                content()
            }
        }
    }
}

/** 区块状态条：加载中 / 失败（可点重试）/ 空态。 */
@Composable
private fun SectionStatus(text: String, onRetry: (() -> Unit)? = null) {
    Text3(
        text = text,
        color = if (onRetry != null) KugouTheme.colors.text else KugouTheme.colors.muted,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .let { if (onRetry != null) it.clickable { onRetry() } else it },
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 通透玻璃胶囊标签（选中 = 主题色微光边框，未选中 = 浅玻璃）。 */
@Composable
private fun TagChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    Box(
        modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) c.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f))
            .border(
                1.dp,
                if (selected) c.accent.copy(alpha = 0.50f) else Color.White.copy(alpha = 0.09f),
                RoundedCornerShape(999.dp),
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = if (selected) c.text else c.muted,
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 自然宽度流式胶囊标签组（紧凑呼吸感，避免拉宽成大块长条）。 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun TagChips(items: List<Pair<String, String>>, selected: (String) -> Boolean, onClick: (String) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        items.forEach { (id, label) ->
            TagChip(label, selected(id), { onClick(id) })
        }
    }
}

/** 单选行：label + 一排紧凑互斥胶囊。 */
@Composable
private fun SingleChoiceRow(label: String, options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(
            text = label,
            style = TextStyle(color = KugouTheme.colors.muted, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
        TagChips(options, selected = { it == current }, onClick = onPick)
    }
}

/** 等宽数字进度条：底槽 + 已完成部分（accent）。 */
@Composable
private fun ProgressTrack(progress: Float, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    Box(
        modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Color.White.copy(alpha = 0.08f)),
    ) {
        if (progress > 0f) {
            Box(
                Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .height(6.dp)
                    .background(c.accent, RoundedCornerShape(3.dp)),
            )
        }
    }
}

/** 未登录：整页只显示这一块。 */
@Composable
private fun LoginRequiredBlock() {
    Section("听歌数据") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(
                text = "请先登录酷狗账号",
                style = TextStyle(color = KugouTheme.colors.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            )
            BasicText(
                text = "登录后可查看听歌等级、排行、音乐偏好、已购与动态。",
                style = TextStyle(color = KugouTheme.colors.muted, fontSize = 13.sp),
            )
            Spacer(Modifier.height(4.dp))
            AppleHeroActionButton(
                text = "去登录",
                icon = GameIcons.User,
                primary = true,
                onDark = false,
                onClick = {
                    Diag.info("[stats] 前往登录页")
                    PageNav.go(KugouLiteTab.Login)
                },
            )
        }
    }
}

// ============================================================ 听歌等级

@Composable
private fun GradeBlock() {
    val state = rememberAsyncState<ListenStatsApi.GradeInfo>()
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(retry) {
        state.load { ListenStatsApi.fetchGrade() ?: throw IllegalStateException(KugouApi.lastError?.takeIf { it.isNotBlank() } ?: "加载失败，请稍后重试") }
    }
    val uid = AuthStore.userId.orEmpty()
    var avatarUrl by remember(uid) { mutableStateOf(UserAvatarCache.url) }
    LaunchedEffect(uid) {
        if (uid.isNotBlank() && avatarUrl.isNullOrBlank()) {
            avatarUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                UserAvatarCache.fetchIfNeeded(uid)
            }
        }
    }
    val avatarBmp = rememberCover(avatarUrl, label = AuthStore.nickname ?: uid)
    val c = KugouTheme.colors
    val gradeInfo = (state.value as? Async.Success)?.value
    val heroShape = RoundedCornerShape(18.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(heroShape)
            .background(
                androidx.compose.ui.graphics.Brush.horizontalGradient(
                    colors = listOf(
                        c.accent.copy(alpha = if (c.isDark) 0.16f else 0.12f),
                        Color.White.copy(alpha = if (c.isDark) 0.04f else 0.03f),
                    ),
                ),
            )
            .border(1.dp, Color.White.copy(alpha = if (c.isDark) 0.10f else 0.08f), heroShape)
            .padding(horizontal = 20.dp, vertical = 18.dp),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(60.dp)
                        .clip(CircleShape)
                        .background(c.accent.copy(alpha = 0.18f))
                        .border(2.dp, c.accent.copy(alpha = 0.50f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (avatarBmp != null) {
                        androidx.compose.foundation.Image(
                            bitmap = avatarBmp,
                            contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.size(60.dp).clip(CircleShape),
                        )
                    } else {
                        BasicText(
                            text = (AuthStore.nickname ?: uid.ifBlank { "?" }).take(1),
                            style = TextStyle(color = c.accent, fontSize = 22.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BasicText(
                            text = AuthStore.nickname ?: uid.ifBlank { "酷狗音乐人" },
                            style = TextStyle(color = c.text, fontSize = 20.sp, fontWeight = FontWeight.Bold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (gradeInfo != null) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(c.accent.copy(alpha = 0.22f))
                                    .border(1.dp, c.accent.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                BasicText(
                                    text = "LV.${gradeInfo.pGrade}",
                                    style = TextStyle(color = c.accent, fontSize = 11.5.sp, fontWeight = FontWeight.Bold),
                                )
                            }
                        }
                    }
                    BasicText(
                        text = "UID $uid · 酷狗个人听歌档案",
                        style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                        maxLines = 1,
                    )
                }
                SettingsPill(
                    label = "签到日历",
                    selected = false,
                    onClick = { PageNav.go(KugouLiteTab.Welfare) },
                )
            }

            when (val s = state.value) {
                is Async.Idle, is Async.Loading -> SectionStatus("正在加载听歌等级…")
                is Async.Failure -> SectionStatus("加载失败：${s.message}（点击重试）") { retry++ }
                is Async.Success -> {
                    val g = s.value
                    val progress = g.progressToNext().coerceIn(0f, 1f)
                    val remaining = (g.pNextGradePoint - g.pCurrentPoint).coerceAtLeast(0)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ProfileStatTile("累计听歌", formatListenDuration(g.dSec), c.text, Modifier.weight(1f))
                        ProfileStatTile("当前等级", "LV.${g.pGrade}", c.accent, Modifier.weight(1f))
                        ProfileStatTile(
                            title = if (g.pNextGradePoint > 0) "距 LV.${g.pNextGrade}" else "等级状态",
                            value = if (g.pNextGradePoint > 0) "还差 $remaining" else "已满级",
                            valueColor = c.text,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                text = if (g.pNextGradePoint > 0) "成长值 ${g.pCurrentPoint} / ${g.pNextGradePoint}" else "成长值 ${g.pCurrentPoint}（已是最高等级）",
                                style = TextStyle(color = c.muted, fontSize = 12.sp),
                            )
                            BasicText(
                                text = "${(progress * 100f).toInt()}%",
                                style = TextStyle(color = c.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            )
                        }
                        ProgressTrack(progress)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileStatTile(title: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = if (c.isDark) 0.055f else 0.04f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        BasicText(title, style = TextStyle(color = c.muted, fontSize = 11.5.sp), maxLines = 1)
        BasicText(
            value,
            style = TextStyle(color = valueColor, fontSize = 18.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ============================================================ 听歌排行

@Composable
private fun RankingBlock() {
    var type by remember { mutableStateOf(0) }
    var autoFallbackDone by remember { mutableStateOf(false) }
    var searchQuery by remember(type) { mutableStateOf("") }
    val state = rememberAsyncState<ListenStatsApi.ListenRanking>()
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(type, retry) { state.load { ListenStatsApi.fetchListenRanking(type) } }
    LaunchedEffect(state.value) {
        val s = state.value as? Async.Success ?: return@LaunchedEffect
        if (!autoFallbackDone && type == 0 && !s.value.failed && s.value.songs.isEmpty()) {
            autoFallbackDone = true
            type = 1
        }
    }
    val rankingSongs = (state.value as? Async.Success)?.value?.songs.orEmpty()
    val trimmedQuery = searchQuery.trim()
    val c = KugouTheme.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    text = "听歌排行",
                    style = TextStyle(color = c.text, fontSize = 15.5.sp, fontWeight = FontWeight.Bold),
                )
                AppleSegmentedPills(
                    tabs = RANKING_TYPES.map { it.second },
                    selected = RANKING_TYPES.indexOfFirst { it.first == type }.coerceAtLeast(0),
                    onSelect = { idx ->
                        autoFallbackDone = true
                        type = RANKING_TYPES.getOrNull(idx)?.first ?: 0
                    },
                )
                if (rankingSongs.isNotEmpty()) {
                    AppleHeroActionButton(
                        text = "播放全部",
                        icon = GameIcons.Play,
                        primary = true,
                        onDark = false,
                        onClick = {
                            playSongsFromQueue(
                                rankingSongs.map { it.song },
                                0,
                                sourceLabel = if (type == 0) "本周听歌榜" else "听歌排行",
                                sourceAction = { PageNav.openUserStats() },
                            )
                        },
                    )
                }
            }
            AppleInlineSearchBox(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索排行歌曲",
                modifier = Modifier.widthIn(min = 150.dp, max = 220.dp),
            )
        }
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> Box(Modifier.padding(horizontal = 20.dp)) { SectionStatus("正在加载…") }
            is Async.Failure -> Box(Modifier.padding(horizontal = 20.dp)) { SectionStatus("加载失败：${s.message}（点击重试）") { retry++ } }
            is Async.Success -> {
                val r = s.value
                val lastErr = KugouApi.lastError?.takeIf { it.isNotBlank() } ?: "加载失败，请稍后重试"
                when {
                    r.failed -> Box(Modifier.padding(horizontal = 20.dp)) { SectionStatus("加载失败：$lastErr（点击重试）") { retry++ } }
                    r.songs.isEmpty() -> {
                        SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(
                                    text = if (type == 0) "最近一周暂无听歌记录" else "暂无听歌记录",
                                    style = TextStyle(color = c.muted, fontSize = 13.sp),
                                )
                                if (type == 0) {
                                    SettingsPill(
                                        label = "查看全部累计",
                                        selected = true,
                                        onClick = {
                                            autoFallbackDone = true
                                            type = 1
                                        },
                                    )
                                }
                            }
                        }
                    }
                    else -> {
                        val songs = r.songs.map { it.song }
                        val filteredIndexed = remember(r.songs, trimmedQuery) {
                            if (trimmedQuery.isEmpty()) r.songs.mapIndexed { idx, item -> idx to item }
                            else {
                                val q = trimmedQuery.lowercase(Locale.ROOT)
                                r.songs.mapIndexedNotNull { idx, item ->
                                    val hit = item.song.title.lowercase(Locale.ROOT).contains(q) ||
                                        item.song.singer.lowercase(Locale.ROOT).contains(q)
                                    if (hit) idx to item else null
                                }
                            }
                        }
                        if (filteredIndexed.isEmpty()) {
                            Box(Modifier.padding(horizontal = 20.dp)) { SectionStatus("未找到与「$trimmedQuery」匹配的歌曲") }
                        } else {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                                filteredIndexed.forEach { (origIdx, ranked) ->
                                    val song = ranked.song
                                    DataTableRow(
                                        index = (origIdx + 1).toString().padStart(2, '0'),
                                        coverUrl = song.coverUrl(120),
                                        title = song.title,
                                        subtitle = ranked.playCount?.let { n -> "${song.singer} · ${n}次" } ?: song.singer,
                                        album = song.albumName,
                                        duration = song.durationText,
                                        showAlbum = false,
                                        onRowClick = {
                                            playSongsFromQueue(
                                                songs,
                                                origIdx,
                                                sourceLabel = if (type == 0) "本周听歌榜" else "听歌排行",
                                                sourceAction = { PageNav.openUserStats() },
                                            )
                                        },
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
}

// ============================================================ 音乐偏好

/**
 * 偏好区块。加载后进入编辑态，点「保存」才提交，**只提交有变化的字段**（update 接口要求至少一项）。
 * 保存成功后重拉一次，确认服务端口径。
 */
@Composable
private fun PreferenceBlock() {
    val state = rememberAsyncState<ListenStatsApi.UserPreference?>()
    var retry by remember { mutableStateOf(0) }
    // 同 GradeBlock：null 转 Failure，Success 的 value 永不为 null
    LaunchedEffect(retry) {
        state.load { ListenStatsApi.fetchPreference() ?: throw IllegalStateException(KugouApi.lastError?.takeIf { it.isNotBlank() } ?: "加载失败，请稍后重试") }
    }
    // 可编辑状态（与 MD3 同款：服务端快照做 diff 基准）
    var server by remember { mutableStateOf<ListenStatsApi.UserPreference?>(null) }
    var mode by remember { mutableStateOf("") }
    var gender by remember { mutableStateOf("") }
    var age by remember { mutableStateOf("") }
    var langs by remember { mutableStateOf(setOf<String>()) }
    var styles by remember { mutableStateOf(setOf<String>()) }
    var songLang by remember { mutableStateOf(mapOf<String, Int>()) }
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    // 拿到服务端偏好 → 初始化可编辑状态
    LaunchedEffect(state.value) {
        val p = (state.value as? Async.Success)?.value ?: return@LaunchedEffect
        server = p
        mode = p.mode
        gender = p.gender
        age = p.age
        langs = p.lang.filterValues { it > 50 }.keys
        styles = p.style.filterValues { it > 50 }.keys
        songLang = initialSongLang(p.songLang)
    }
    var prefExpanded by remember { mutableStateOf(false) }
    val c = KugouTheme.colors
    Section("音乐偏好") {
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> SectionStatus("正在加载…")
            is Async.Failure -> SectionStatus("加载失败：${s.message}（点击重试）") { retry++ }
            is Async.Success -> {
                val modeLabel = MODE_OPTIONS.firstOrNull { it.first == mode }?.second ?: "未设置"
                val langSummary = LANG_TAGS.filter { it.first in langs }.take(4).joinToString(" / ") { it.second }.ifBlank { "未选" }
                val styleSummary = STYLE_TAGS.filter { it.first in styles }.take(4).joinToString(" / ") { it.second }.ifBlank { "未选" }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        BasicText(
                            text = "推荐模式：$modeLabel · 语言：$langSummary",
                            style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        BasicText(
                            text = "偏好风格：$styleSummary" + if (styles.size > 4) " 等 ${styles.size} 项" else "",
                            style = TextStyle(color = c.muted, fontSize = 12.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    SettingsPill(
                        label = if (prefExpanded) "收起编辑" else "展开编辑",
                        selected = prefExpanded,
                        onClick = { prefExpanded = !prefExpanded },
                    )
                }
                if (prefExpanded) {
                SingleChoiceRow("推荐模式", MODE_OPTIONS, mode) { mode = it }
                SingleChoiceRow("性别", GENDER_OPTIONS, gender) { gender = it }
                Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text3("年龄段", color = c.muted, maxLines = 1)
                    TagChips(AGE_OPTIONS, { it == age }) { age = it }
                }
                Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text3("喜欢的语言", color = c.muted, maxLines = 1)
                    TagChips(LANG_TAGS, { it in langs }) { if (it in langs) langs = langs - it else langs = langs + it }
                }
                Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text3("喜欢的风格", color = c.muted, maxLines = 1)
                    TagChips(STYLE_TAGS, { it in styles }) { if (it in styles) styles = styles - it else styles = styles + it }
                }
                Text3("推荐强度（屏蔽 / 默认 / 加大）", color = c.muted, modifier = Modifier.padding(top = 12.dp), maxLines = 1)
                SONG_LANG_TAGS.forEach { (id, label) ->
                    val v = songLang[id] ?: 50
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text3(label, color = c.text, modifier = Modifier.weight(1f), maxLines = 1)
                        listOf(0 to "屏蔽", 50 to "默认", 100 to "加大").forEach { (lv, txt) ->
                            TagChip(txt, v == lv, { songLang = songLang + (id to lv) }, Modifier.padding(start = 6.dp))
                        }
                    }
                }
                notice?.let {
                    Text3(it, color = c.muted, modifier = Modifier.padding(top = 8.dp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Row(Modifier.padding(top = 10.dp)) {
                    ActionButton("保存", saving) {
                        val sv = server
                        if (sv != null) {
                            val check = validateSongLang(songLang)
                            if (!check.isOk) {
                                notice = check.message
                                return@ActionButton
                            }
                            // 仅提交有变化的字段（update 要求至少一项；空串对可清字段 = 清除）
                            val langJson = if (langs == sv.lang.filterValues { it > 50 }.keys) null else buildWeightJson(langs, sv.lang)
                            val styleJson = if (styles == sv.style.filterValues { it > 50 }.keys) null else buildWeightJson(styles, sv.style)
                            val songLangChanged = SONG_LANG_TAGS.any { (id, _) -> (songLang[id] ?: 50) != (initialSongLang(sv.songLang)[id] ?: 50) }
                            val songLangJson = if (songLangChanged) buildSongLangJson(songLang, sv.songLang) else null
                            saving = true
                            ApiExec.run(onResult = { res ->
                                saving = false
                                val r = res.getOrElse { e -> ListenStatsApi.UpdateResult(false, e.message?.takeIf { it.isNotBlank() }?.let { "保存失败：$it" } ?: "保存失败，请稍后重试") }
                                notice = (if (r.ok) "✓ " else "✗ ") + r.message
                                Diag.info("[stats] 偏好保存 → ${r.message}")
                                if (r.ok) retry++
                            }) {
                                ListenStatsApi.updatePreference(
                                    mode = mode.takeIf { it != sv.mode },
                                    gender = gender.takeIf { it != sv.gender },
                                    age = age.takeIf { it != sv.age },
                                    lang = langJson,
                                    style = styleJson,
                                    songLang = songLangJson,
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

/** 偏好保存按钮（Apple 风格主按钮）。 */
@Composable
private fun ActionButton(label: String, loading: Boolean, onClick: () -> Unit) {
    AppleHeroActionButton(
        text = if (loading) "保存中…" else label,
        icon = GameIcons.Check,
        primary = true,
        enabled = !loading,
        onDark = false,
        onClick = onClick,
    )
}

// ============================================================ 月度 VIP 记录

@Composable
private fun MonthVipBlock() {
    val state = rememberAsyncState<ListenStatsApi.VipRecordPage>()
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(retry) { state.load { ListenStatsApi.fetchMonthVipRecord() } }
    val today = remember { LocalDate.now() }
    val c = KugouTheme.colors
    Section("月度 VIP 记录") {
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> SectionStatus("正在加载…")
            is Async.Failure -> SectionStatus("加载失败：${s.message}（点击重试）") { retry++ }
            is Async.Success -> {
                val page = s.value
                if (page.failed) {
                    SectionStatus(KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "加载失败：$it，点击重试" } ?: "加载失败，点击重试") { retry++ }
                } else {
                    val received = receivedDaysOfMonth(page.entries, today.year, today.monthValue)
                    val days = today.lengthOfMonth()
                    Text3("${today.year} 年 ${today.monthValue} 月 · 已领取 ${received.size} 天", color = c.text, maxLines = 1)
                    Text3("只统计概念版会员（svip）；领取与签到请到「签到日历」。", color = c.muted, modifier = Modifier.padding(top = 2.dp), maxLines = 2)
                    // 日历网格：周一开头，7 列，固定行高（WelfarePage.CalendarGrid 的踩坑教训：不要 aspectRatio）
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)) {
                        listOf("一", "二", "三", "四", "五", "六", "日").forEach { w ->
                            Text3(w, color = c.faint, modifier = Modifier.weight(1f), maxLines = 1)
                        }
                    }
                    val leading = today.withDayOfMonth(1).dayOfWeek.value - 1
                    val cells = buildList<Int?> {
                        repeat(leading) { add(null) }
                        (1..days).forEach { add(it) }
                        while (size % 7 != 0) add(null)
                    }
                    cells.chunked(7).forEach { week ->
                        Row(Modifier.fillMaxWidth()) {
                            week.forEach { day ->
                                Box(Modifier.weight(1f).height(32.dp), contentAlignment = Alignment.Center) {
                                    if (day != null) {
                                        val got = day in received
                                        val isToday = day == today.dayOfMonth
                                        Box(
                                            Modifier
                                                .size(28.dp)
                                                .background(if (got) c.accent else if (isToday) c.subtle else Color.Transparent, CircleShape)
                                                .then(if (isToday && !got) Modifier.border(1.5.dp, c.accent, CircleShape) else Modifier),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text3(
                                                day.toString(),
                                                color = when {
                                                    got -> Color.White
                                                    isToday -> c.text
                                                    day > today.dayOfMonth -> c.faint
                                                    else -> c.muted
                                                },
                                                maxLines = 1,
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
    }
}

// ============================================================ 已购

/** 已购：单曲 / 专辑 两个分页列表。各自独立的 [PurchasedPaging] 状态；切换 Tab 会重建（数据不跨 Tab 保留）。 */
@Composable
private fun PurchasedBlock() {
    var tab by remember { mutableStateOf(0) }
    Section("已购") {
        Row(Modifier.padding(bottom = 10.dp)) {
            AppleSegmentedPills(
                tabs = listOf("单曲", "专辑"),
                selected = tab,
                onSelect = { tab = it },
            )
        }
        if (tab == 0) PurchasedSongsList() else PurchasedAlbumsList()
    }
}

/**
 * 分页编排（单曲 / 专辑共用，避免两份复制）：
 * - 首屏由 [PurchasedPaging.epoch] 驱动（进入页面 / 首屏重试都会重拉第 1 页）；
 * - 续页与「加载更多失败后重试」都走 [loadMore]，页码取自 [PurchasedPaging.nextPageToLoad] ——
 *   失败时它不变，所以重试仍是同一页；
 * - 结果按**请求时的页码**落账（不读回当前状态里的页码），迟到的旧结果由状态机丢弃；
 * - [fetch] 在 ApiExec 后台线程跑（阻塞 HTTP 绝不在组合期调）；返回 null 或 failed=true 统一转 onPageFailed。
 */
@Composable
private fun <T> PagedSection(
    fetch: (page: Int) -> ListenStatsApi.PurchasedPage<T>?,
    unitLabel: String,
    emptyText: String,
    content: @Composable (items: List<T>, loadMore: () -> Unit) -> Unit,
) {
    var paging by remember { mutableStateOf(purchasedPagingInitial<T>()) }

    /** 拉某一页并按请求页码落账。成功但 failed=true（网络 / 业务错误）也按失败处理。 */
    fun loadPage(page: Int, target: PurchasedPaging<T>) {
        ApiExec.run(onResult = { res ->
            val page0 = res.getOrNull()
            // 代号比对：只有仍是对同一次请求（epoch 相同且页码仍是它在等的那页）才落地
            if (paging.epoch != target.epoch || paging.nextPageToLoad != page) return@run
            paging = if (page0 == null || page0.failed) {
                paging.onPageFailed(KugouApi.lastError ?: "加载失败")
            } else {
                paging.onPageLoaded(page, page0.items, page0.total)
            }
        }) { fetch(page) }
    }

    // 首屏：epoch 变化（进入 / 首屏重试）就重拉第 1 页
    LaunchedEffect(paging.epoch) {
        val target = paging.beginLoad()
        paging = target
        loadPage(target.nextPageToLoad, target)
    }

    /** 续页 / 重试续页：状态机保证在飞时不重复发起。 */
    fun loadMore() {
        val target = paging.beginLoad()
        if (target === paging) return
        paging = target
        loadPage(target.nextPageToLoad, target)
    }

    val c = KugouTheme.colors
    val p = paging
    when {
        p.firstScreenFailed -> SectionStatus(p.error?.takeIf { it.isNotBlank() }?.let { "加载失败：$it，点击重试" } ?: "加载失败，点击重试") { paging = p.retryFirstScreen() }
        p.phase == PurchasedPaging.Phase.LOADING_FIRST -> SectionStatus("正在加载…")
        p.isEmpty -> SectionStatus(emptyText)
        else -> {
            BasicText(
                text = "共 ${p.total} $unitLabel",
                style = TextStyle(color = c.muted, fontSize = 12.5.sp),
                modifier = Modifier.padding(bottom = 6.dp),
                maxLines = 1,
            )
            content(p.visible) { loadMore() }
            when {
                p.phase == PurchasedPaging.Phase.LOADING_MORE -> SectionStatus("正在加载更多…")
                p.moreFailed -> SectionStatus("第 ${p.nextPageToLoad} 页加载失败，点击重试") { loadMore() }
                p.canLoadMore -> Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(17.dp))
                            .background(Color.White.copy(alpha = 0.08f))
                            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(17.dp))
                            .clickable { loadMore() }
                            .padding(horizontal = 22.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "加载更多",
                            style = TextStyle(color = c.text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PurchasedSongsList() {
    PagedSection(
        fetch = { page -> ListenStatsApi.fetchPurchasedSongs(page) },
        unitLabel = "首",
        emptyText = "还没有购买过单曲",
    ) { items, loadMore ->
        val songs = items.map { it.song }
        items.forEachIndexed { index, item ->
            val song = item.song
            DataTableRow(
                index = (index + 1).toString(),
                coverUrl = song.coverUrl(120),
                title = song.title,
                subtitle = song.singer,
                album = song.albumName,
                duration = song.durationText,
                showAlbum = false,
                onRowClick = { playSongsFromQueue(songs, index, sourceLabel = "已购单曲", sourceAction = { PageNav.openUserStats() }) },
            )
        }
    }
}

@Composable
private fun PurchasedAlbumsList() {
    PagedSection(
        fetch = { page -> ListenStatsApi.fetchPurchasedAlbums(page) },
        unitLabel = "张",
        emptyText = "还没有购买过专辑",
    ) { items, _ ->
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cols = coverGridColumns(maxWidth.value)
            Column(Modifier.fillMaxWidth()) {
                gridRows(items, cols).forEach { row ->
                    Row(Modifier.fillMaxWidth()) {
                        row.forEach { album ->
                            Box(Modifier.weight(1f)) {
                                CoverGridCard(
                                    coverUrl = album.coverUrl,
                                    title = album.name,
                                    subtitle = album.singer,
                                    modifier = Modifier.padding(4.dp),
                                ) { PageNav.openAlbum(album.albumId, album.name) }
                            }
                        }
                        repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}


// ============================================================ 听歌动态

@Composable
private fun DynamicsBlock() {
    val state = rememberAsyncState<ListenStatsApi.Dynamics>()
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(retry) { state.load { ListenStatsApi.fetchDynamics() } }
    val c = KugouTheme.colors
    Section("听歌动态") {
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> SectionStatus("正在加载…")
            is Async.Failure -> SectionStatus("加载失败：${s.message}（点击重试）") { retry++ }
            is Async.Success -> {
                val d = s.value
                if (d.failed) {
                    SectionStatus(KugouApi.lastError?.takeIf { it.isNotBlank() }?.let { "加载失败：$it，点击重试" } ?: "加载失败，点击重试") { retry++ }
                } else if (d.entries.isEmpty()) {
                    SectionStatus("暂无动态")
                } else {
                    d.entries.take(30).forEach { e ->
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CoverBox(e.coverUrl?.replace("{size}", "100"), 36, 18, label = e.userName)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text3(
                                    if (e.userName.isBlank()) e.text else "${e.userName}  ${e.text}",
                                    color = c.text,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (e.timestampSec > 0) {
                                    Text3(formatRelativeTime(e.timestampSec), color = c.faint, modifier = Modifier.padding(top = 2.dp), maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 相对时间文案（分钟 / 小时 / 天）；太早的退回日期。 */
internal fun formatRelativeTime(tsSec: Long, nowSec: Long = System.currentTimeMillis() / 1000): String {
    val diff = nowSec - tsSec
    if (diff < 60) return "刚刚"
    if (diff < 3600) return "${diff / 60} 分钟前"
    if (diff < 86400) return "${diff / 3600} 小时前"
    if (diff < 30L * 86400) return "${diff / 86400} 天前"
    return java.time.Instant.ofEpochSecond(tsSec).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
}
