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
import androidx.compose.ui.unit.dp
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
                Diag.warn("[ranking] 成绩单加载失败：${'$'}{e.javaClass.simpleName}: ${'$'}{e.message}")
                Async.Failure("加载失败")
            },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val c = KugouTheme.colors
        Column(
            Modifier
                .widthIn(min = 320.dp, max = 480.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(c.cardBackground)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (val s = state) {
                is Async.Loading -> Text3(text = "正在获取成绩单…", color = c.muted)
                is Async.Failure -> Text3(text = s.message, color = c.muted)
                is Async.Success -> {
                    val r = s.value
                    Text3(text = r.title, color = c.text, maxLines = 1)
                    if (r.summary.isNotEmpty()) {
                        Text3(text = r.summary, color = c.faint, maxLines = 2)
                    }
                    if (r.entries.isEmpty()) {
                        Text3(text = "暂无榜单成绩", color = c.muted)
                    } else {
                        // 榜单可能多达十几个平台，超出高度必须可滚动
                        Column(
                            Modifier
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            r.entries.forEach { e -> RankingEntryRow(e) }
                        }
                    }
                }
                is Async.Idle -> Unit
            }
            // 关闭按钮：弹层内明确的退出路径（Dialog 点外部也可关）
            Box(
                Modifier
                    .align(Alignment.End)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onDismiss() }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text3(text = "关闭", color = c.accent, maxLines = 1)
            }
        }
    }
}

/** 单条成就卡行：榜单名 + 名次徽标 + 累计/最近上榜摘要。字段缺失时显示「未知」，不崩。 */
@Composable
private fun RankingEntryRow(entry: SongRankingApi.RankingEntry) {
    val c = KugouTheme.colors
    val name = entry.platformName.ifEmpty { "未知榜单" }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(c.subtle)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text3(text = name, color = c.text, maxLines = 1)
            // 累计/最近都缺就不显示摘要行，避免「累计上榜：未知 · 最近上榜：未知」噪音
            if (entry.rankingTimes > 0 || entry.lastTime.isNotEmpty()) {
                val times = if (entry.rankingTimes > 0) "${'$'}{entry.rankingTimes} 次" else "未知"
                val last = entry.lastTime.ifEmpty { "未知" }
                Text3(text = "累计上榜：${'$'}times · 最近上榜：${'$'}last", color = c.faint, maxLines = 1)
            }
        }
        if (entry.rankingNum > 0) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.accentSoft)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text3(text = "第 ${'$'}{entry.rankingNum} 名", color = c.accent, maxLines = 1)
            }
        } else {
            Text3(text = "暂无排名", color = c.faint, maxLines = 1)
        }
    }
}