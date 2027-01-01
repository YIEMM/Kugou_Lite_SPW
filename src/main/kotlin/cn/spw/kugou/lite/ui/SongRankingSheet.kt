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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.Async
import cn.spw.kugou.lite.sidecar.SongRankingApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 歌曲成绩单弹层（SDD T6，/song/ranking）。
 *
 * 形态参照 MD3 song_ranking_sheet.dart 的汇总卡片：顶部标题（如「已上榜 4/17」）
 * + 平台总述 + 各平台成就卡行（榜单名 + 当前名次 + 累计上榜 + 最近上榜）。
 *
 * ## 为什么用 Compose Dialog 而不是宿主弹层组件
 *
 * SaltUi 没有暴露 Dialog/Sheet 包装（只有 SaltScreen/SaltCard 等），宿主弹层组件
 * 的类名/签名会被混淆（R18），反射挂一层风险大于收益。直接用 compose-ui 的
 * [Dialog]（compileOnly 依赖树自带）与项目内 [Text3]/[KugouTheme] 组装，
 * 与 FavoriteButton「用字符不用宿主图标」是同一取舍。
 *
 * ## 数据流
 *
 * 打开时才拉取（visible=true 且 albumAudioId 非空），拉取走 [SongRankingApi.fetch]
 * （阻塞 HTTP，必须切后台线程 —— 同 FavoriteButton 的 withContext(Dispatchers.IO)）。
 * 解析失败/无成绩单统一显示空态文案，不崩弹层（成绩单是锦上添花功能，失败宁可空显）。
 */
@Composable
internal fun SongRankingSheet(
    visible: Boolean,
    albumAudioId: String?,
    onDismiss: () -> Unit,
) {
    if (!visible || albumAudioId.isNullOrBlank()) return

    var state by remember(albumAudioId) {
        mutableStateOf<Async<SongRankingApi.SongRanking>>(Async.Idle)
    }

    // 打开时拉一次；remember(albumAudioId) 保证切歌重开时状态重置
    LaunchedEffect(albumAudioId) {
        if (state !is Async.Idle) return@LaunchedEffect
        state = Async.Loading
        val id = albumAudioId
        val result = withContext(Dispatchers.IO) {
            runCatching { SongRankingApi.fetch(id) }
        }
        state = result.fold(
            onSuccess = { ranking ->
                if (ranking != null) Async.Success(ranking) else Async.Failure("暂无成绩单")
            },
            onFailure = { e ->
                Diag.warn("[ranking] 成绩单加载失败：${e.javaClass.simpleName}: ${e.message}")
                Async.Failure("加载失败，请稍后重试")
            },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val c = KugouTheme.colors
        val shape = RoundedCornerShape(18.dp)
        Column(
            Modifier
                .widthIn(min = 340.dp, max = 480.dp)
                .clip(shape)
                .background(c.cardBackground)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (val s = state) {
                is Async.Loading -> Text3(text = "正在获取成绩单…", color = c.muted)
                is Async.Failure -> Text3(text = s.message, color = c.muted)
                is Async.Success -> {
                    val r = s.value
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(c.accent.copy(alpha = 0.14f))
                                .border(1.dp, c.accent.copy(alpha = 0.24f), RoundedCornerShape(9.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            KugouIcon(GameIcons.Chart, size = 16.dp, tint = c.accent)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            BasicText(
                                text = r.title,
                                style = TextStyle(color = c.text, fontSize = 15.5.sp, fontWeight = FontWeight.Bold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (r.summary.isNotEmpty()) {
                                BasicText(
                                    text = r.summary,
                                    style = TextStyle(color = c.muted, fontSize = 12.sp),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.08f)))
                    if (r.entries.isEmpty()) {
                        Text3(text = "暂无榜单成绩", color = c.muted)
                    } else {
                        Column(
                            Modifier
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            r.entries.forEach { e -> RankingEntryRow(e) }
                        }
                    }
                }
                is Async.Idle -> Unit
            }
            Box(
                modifier = Modifier
                    .align(Alignment.End)
                    .height(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(10.dp))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "关闭",
                    style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

/** 单条成就卡行：榜单名 + 名次徽标 + 累计/最近上榜摘要。字段缺失时显示「未知」，不崩。 */
@Composable
private fun RankingEntryRow(entry: SongRankingApi.RankingEntry) {
    val c = KugouTheme.colors
    val name = entry.platformName.ifEmpty { "未知榜单" }
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), shape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                text = name,
                style = TextStyle(color = c.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.rankingTimes > 0 || entry.lastTime.isNotEmpty()) {
                val times = if (entry.rankingTimes > 0) "${entry.rankingTimes} 次" else "未知"
                val last = entry.lastTime.ifEmpty { "未知" }
                BasicText(
                    text = "累计上榜：$times · 最近上榜：$last",
                    style = TextStyle(color = c.faint, fontSize = 11.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (entry.rankingNum > 0) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(c.accent.copy(alpha = 0.16f))
                    .border(1.dp, c.accent.copy(alpha = 0.30f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            ) {
                BasicText(
                    text = "第 ${entry.rankingNum} 名",
                    style = TextStyle(color = c.accent, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
            }
        } else {
            BasicText(
                text = "暂无排名",
                style = TextStyle(color = c.faint, fontSize = 11.5.sp),
                maxLines = 1,
            )
        }
    }
}