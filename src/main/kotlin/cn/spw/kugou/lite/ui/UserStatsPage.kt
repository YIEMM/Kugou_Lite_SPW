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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    val c = KugouTheme.colors
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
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
    SaltGroupTitle(title)
    SaltCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            content()
        }
    }
}

/**
 * 区块状态条：加载中 / 失败（可点重试）/ 空态。
 *
 * 失败态必须带重试入口（HANDOFF U/U2 规范）：以前只显示一行「加载失败」，用户只能退出页面再进来。
 */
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

/** 小胶囊标签（选中 = 选中底色 + text，未选中 = subtle + muted）。整行可点。 */
@Composable
private fun TagChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    Box(
        modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) c.selectedBackground else c.subtle)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text3(label, color = if (selected) c.text else c.muted, maxLines = 1)
    }
}

/** 把标签按行排布（每行尽量多放，放不下换行）——手写流式布局，避免引入 FlowRow 新依赖。 */
@Composable
private fun TagChips(items: List<Pair<String, String>>, selected: (String) -> Boolean, onClick: (String) -> Unit) {
    // 简化：固定每行 N 个按 BoxWithConstraints 算，不测文字宽度（标签都是 2-5 个汉字，宽度接近）
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val perRow = (maxWidth.value / 84f).toInt().coerceIn(2, 8)
        items.chunked(perRow).forEach { rowItems ->
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowItems.forEach { (id, label) ->
                    TagChip(label, selected(id), { onClick(id) }, Modifier.weight(1f))
                }
                // 补齐最后一行的空位，保证每列等宽
                repeat(perRow - rowItems.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** 单选行：label + 一排互斥胶囊。 */
@Composable
private fun SingleChoiceRow(label: String, options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text3(label, color = KugouTheme.colors.muted, maxLines = 1)
        TagChips(options, selected = { it == current }, onClick = onPick)
    }
}

/** 等宽数字进度条：底槽 + 已完成部分（accent，克制使用：只画进度）。 */
@Composable
private fun ProgressTrack(progress: Float, modifier: Modifier = Modifier) {
    val c = KugouTheme.colors
    Box(
        modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(c.subtle),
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

/** 未登录：整页只显示这一块。按钮与设置页「去登录」同款写法。 */
@Composable
private fun LoginRequiredBlock() {
    Section("听歌数据") {
        Text3("请先登录", color = KugouTheme.colors.text)
        Text3(
            text = "登录后可查看听歌等级、排行、音乐偏好、已购与动态。",
            color = KugouTheme.colors.muted,
            modifier = Modifier.padding(top = 4.dp),
        )
        Box(
            Modifier
                .padding(top = 12.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(KugouTheme.colors.subtle)
                .clickable {
                    Diag.info("[stats] 前往登录页")
                    PageNav.go(KugouLiteTab.Login)
                }
                .padding(horizontal = 18.dp, vertical = 9.dp),
        ) {
            Text3("去登录", color = KugouTheme.colors.text, maxLines = 1)
        }
    }
}

// ============================================================ 听歌等级

@Composable
private fun GradeBlock() {
    val state = rememberAsyncState<ListenStatsApi.GradeInfo>()
    var retry by remember { mutableStateOf(0) }
    // fetchGrade 把网络 / 业务失败收敛成 null：这里把 null 转成 Failure，避免
    // 「Success(value = null)」被当成加载成功（失败 ≠ 空）
    LaunchedEffect(retry) {
        state.load { ListenStatsApi.fetchGrade() ?: throw IllegalStateException(KugouApi.lastError ?: "未知错误") }
    }
    val c = KugouTheme.colors
    Section("听歌等级") {
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> SectionStatus("正在加载…")
            is Async.Failure -> SectionStatus("加载失败：${s.message}（点击重试）") { retry++ }
            is Async.Success -> {
                val g = s.value
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text3("累计听歌", color = c.muted, maxLines = 1)
                        Text3(formatListenDuration(g.dSec), color = c.text, modifier = Modifier.padding(top = 2.dp), maxLines = 1)
                    }
                    Column(Modifier.weight(1f)) {
                        Text3("听歌等级", color = c.muted, maxLines = 1)
                        Text3("LV.${g.pGrade}", color = c.text, modifier = Modifier.padding(top = 2.dp), maxLines = 1)
                    }
                }
                Text3(
                    text = if (g.pNextGradePoint > 0) "成长值 ${g.pCurrentPoint} / ${g.pNextGradePoint} · 还差 ${(g.pNextGradePoint - g.pCurrentPoint).coerceAtLeast(0)} 升到 LV.${g.pNextGrade}"
                    else "成长值 ${g.pCurrentPoint}（已是最高等级）",
                    color = c.muted,
                    modifier = Modifier.padding(top = 10.dp),
                    maxLines = 2,
                )
                ProgressTrack(g.progressToNext(), Modifier.padding(top = 6.dp))
            }
        }
    }
}


// ============================================================ 听歌排行

@Composable
private fun RankingBlock() {
    var type by remember { mutableStateOf(0) }
    val state = rememberAsyncState<ListenStatsApi.ListenRanking>()
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(type, retry) { state.load { ListenStatsApi.fetchListenRanking(type) } }
    val c = KugouTheme.colors
    Section("听歌排行") {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RANKING_TYPES.forEach { (t, label) ->
                TagChip(label, t == type, { type = t })
            }
        }
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> SectionStatus("正在加载…")
            is Async.Failure -> SectionStatus("加载失败：${s.message}（点击重试）") { retry++ }
            is Async.Success -> {
                val r = s.value
                when {
                    r.failed -> SectionStatus("加载失败：${KugouApi.lastError ?: "未知错误"}（点击重试）") { retry++ }
                    r.songs.isEmpty() -> SectionStatus(if (type == 0) "最近一周暂无听歌记录" else "暂无听歌记录")
                    else -> {
                        val songs = r.songs.map { it.song }
                        r.songs.forEachIndexed { index, ranked ->
                            val song = ranked.song
                            DataTableRow(
                                index = (index + 1).toString(),
                                coverUrl = song.coverUrl(120),
                                title = song.title,
                                subtitle = ranked.playCount?.let { n -> "${song.singer} · ${n}次" } ?: song.singer,
                                album = song.albumName,
                                duration = song.durationText,
                                showAlbum = false,
                                onRowClick = { playSongsFromQueue(songs, index) },
                            )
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
        state.load { ListenStatsApi.fetchPreference() ?: throw IllegalStateException(KugouApi.lastError ?: "未知错误") }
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
    val c = KugouTheme.colors
    Section("音乐偏好") {
        when (val s = state.value) {
            is Async.Idle, is Async.Loading -> SectionStatus("正在加载…")
            is Async.Failure -> SectionStatus("加载失败：${s.message}（点击重试）") { retry++ }
            is Async.Success -> {
                SingleChoiceRow("推荐模式", MODE_OPTIONS, mode) { mode = it }
                SingleChoiceRow("性别", GENDER_OPTIONS, gender) { gender = it }
                Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Text3("年龄段", color = c.muted, maxLines = 1)
                    TagChips(AGE_OPTIONS, { it == age }) { age = it }
                }
                Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Text3("喜欢的语言", color = c.muted, maxLines = 1)
                    TagChips(LANG_TAGS, { it in langs }) { if (it in langs) langs = langs - it else langs = langs + it }
                }
                Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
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
                                val r = res.getOrElse { ListenStatsApi.UpdateResult(false, "请求异常：${it.message}") }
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

/** 小操作按钮（WelfarePage.WelfareButton 同款 tonal 语义）。 */
@Composable
private fun ActionButton(label: String, loading: Boolean, onClick: () -> Unit) {
    val c = KugouTheme.colors
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(c.subtle)
            .clickable(enabled = !loading) { onClick() }
            .padding(horizontal = 18.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text3(if (loading) "…" else label, color = if (loading) c.faint else c.text, maxLines = 1)
    }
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
                    SectionStatus("加载失败：${KugouApi.lastError ?: "未知错误"}（点击重试）") { retry++ }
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
                                                    got -> c.pageBackground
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

/** 已购：单曲 / 专辑 两个分页列表。各自独立加载与重试；「加载更多」失败时页码不动、按钮变重试。 */
@Composable
private fun PurchasedBlock() {
    var tab by remember { mutableStateOf(0) }
    Section("已购") {
        Row(Modifier.padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TagChip("单曲", tab == 0, { tab = 0 })
            TagChip("专辑", tab == 1, { tab = 1 })
        }
        if (tab == 0) PurchasedSongsList() else PurchasedAlbumsList()
    }
}

@Composable
private fun PurchasedSongsList() {
    val state = rememberAsyncState<ListenStatsApi.PurchasedPage<ListenStatsApi.PurchasedSong>>()
    var items by remember { mutableStateOf<List<ListenStatsApi.PurchasedSong>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var page by remember { mutableStateOf(0) }
    var failed by remember { mutableStateOf<String?>(null) }
    var moreFailed by remember { mutableStateOf(false) }
    var retryKey by remember { mutableStateOf(0) }
    // retryKey：首屏重试；page：加载更多
    LaunchedEffect(retryKey, page) {
        if (page == 0 && retryKey == 0) page = 1
        val target = page
        if (target <= 0) return@LaunchedEffect
        state.load {
            val res = ListenStatsApi.fetchPurchasedSongs(target)
            if (res.failed) throw RuntimeException(KugouApi.lastError ?: "加载失败")
            res
        }
    }
    LaunchedEffect(state.value) {
        val s = state.value
        if (s is Async.Success) {
            val res = s.value
            items = if (target0(page)) items + res.items else res.items
            if (res.total > 0) total = res.total
            moreFailed = false
            failed = null
        } else if (s is Async.Failure) {
            if (page <= 1) failed = s.message else moreFailed = true
        }
    }
    val c = KugouTheme.colors
    when {
        failed != null && items.isEmpty() -> SectionStatus("加载失败：$failed（点击重试）") { failed = null; retryKey++; page = 0; items = emptyList() }
        items.isEmpty() && state.value !is Async.Success -> SectionStatus("正在加载…")
        items.isEmpty() -> SectionStatus("还没有购买过单曲")
        else -> {
            Text3("共 $total 首", color = c.muted, maxLines = 1)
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
                    onRowClick = { playSongsFromQueue(songs, index) },
                )
            }
            when {
                state.value is Async.Loading -> SectionStatus("正在加载…")
                moreFailed -> SectionStatus("第 ${page + 1} 页加载失败，点击重试") { moreFailed = false; page++ }
                pageHasMore(total, items.size) -> SectionStatus("加载更多") { page++ }
            }
        }
    }
}

/** 上一轮是否首屏（用于决定追加还是替换）。 */
private fun target0(page: Int): Boolean = page > 1

@Composable
private fun PurchasedAlbumsList() {
    val state = rememberAsyncState<ListenStatsApi.PurchasedPage<ListenStatsApi.PurchasedAlbum>>()
    var items by remember { mutableStateOf<List<ListenStatsApi.PurchasedAlbum>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var page by remember { mutableStateOf(0) }
    var failed by remember { mutableStateOf<String?>(null) }
    var moreFailed by remember { mutableStateOf(false) }
    var retryKey by remember { mutableStateOf(0) }
    LaunchedEffect(retryKey, page) {
        if (page == 0 && retryKey == 0) page = 1
        val target = page
        if (target <= 0) return@LaunchedEffect
        state.load {
            val res = ListenStatsApi.fetchPurchasedAlbums(target)
            if (res.failed) throw RuntimeException(KugouApi.lastError ?: "加载失败")
            res
        }
    }
    LaunchedEffect(state.value) {
        val s = state.value
        if (s is Async.Success) {
            val res = s.value
            items = if (target0(page)) items + res.items else res.items
            if (res.total > 0) total = res.total
            moreFailed = false
            failed = null
        } else if (s is Async.Failure) {
            if (page <= 1) failed = s.message else moreFailed = true
        }
    }
    val c = KugouTheme.colors
    when {
        failed != null && items.isEmpty() -> SectionStatus("加载失败：$failed（点击重试）") { failed = null; retryKey++; page = 0; items = emptyList() }
        items.isEmpty() && state.value !is Async.Success -> SectionStatus("正在加载…")
        items.isEmpty() -> SectionStatus("还没有购买过专辑")
        else -> {
            Text3("共 $total 张", color = c.muted, maxLines = 1)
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
            when {
                state.value is Async.Loading -> SectionStatus("正在加载…")
                moreFailed -> SectionStatus("第 ${page + 1} 页加载失败，点击重试") { moreFailed = false; page++ }
                pageHasMore(total, items.size) -> SectionStatus("加载更多") { page++ }
            }
        }
    }
}

/** 是否还有下一页：上游给了 total 且已加载条数没到（与 ListenStatsApi.PurchasedPage.hasMore 同口径）。 */
private fun pageHasMore(total: Int, loaded: Int): Boolean = total > 0 && loaded < total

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
                    SectionStatus("加载失败：${KugouApi.lastError ?: "未知错误"}（点击重试）") { retry++ }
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
