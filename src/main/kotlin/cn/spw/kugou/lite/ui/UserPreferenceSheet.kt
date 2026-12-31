package cn.spw.kugou.lite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.UserPreferenceApi

private val LANG_OPTIONS = listOf("国语", "粤语", "欧美", "日语", "韩语", "纯音乐")
private val STYLE_OPTIONS = listOf("流行", "摇滚", "民谣", "电子", "ACG", "古风", "说唱", "轻音乐", "R&B", "爵士")

/**
 * 酷狗账号听歌偏好设置弹层（/user/preference、/user/preference/update）。
 */
@Composable
fun UserPreferenceSheet(onClose: () -> Unit) {
    val c = KugouTheme.colors
    var loading by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var selectedLangs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedStyles by remember { mutableStateOf<Set<String>>(emptySet()) }
    var modeValue by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        if (!AuthStore.isLoggedIn) {
            notice = "请先登录酷狗账号后调整听歌偏好"
            return@LaunchedEffect
        }
        loading = true
        ApiExec.runScoped(scope = "sheet:user-pref", onResult = { r ->
            loading = false
            val data = r.getOrNull()
            if (data != null) {
                modeValue = data.mode
                selectedLangs = (data.songLang.ifBlank { data.lang })
                    .split(',', '，', '|', ' ')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                selectedStyles = data.style
                    .split(',', '，', '|', ' ')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
            } else {
                notice = "读取当前偏好失败，可直接选择并保存"
            }
        }) { UserPreferenceApi.fetch() }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 420.dp, max = 540.dp)
                .heightIn(max = 580.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(c.cardBackground)
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(
                        text = "听歌偏好设置",
                        style = TextStyle(color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                    )
                    BasicText(
                        text = "同步到酷狗账号，优化每日推荐与私人 FM 口味",
                        style = TextStyle(color = c.muted, fontSize = 12.sp),
                    )
                }
                SettingsPill(label = "关闭", selected = false, onClick = onClose)
            }

            if (loading) {
                BasicText("正在读取云端听歌偏好…", style = TextStyle(color = c.muted, fontSize = 13.sp))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    BasicText("偏爱语种", style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LANG_OPTIONS.forEach { lang ->
                            val picked = lang in selectedLangs
                            SettingsPill(
                                label = lang,
                                selected = picked,
                                onClick = {
                                    selectedLangs = if (picked) selectedLangs - lang else selectedLangs + lang
                                },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    BasicText("偏爱风格", style = TextStyle(color = c.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        STYLE_OPTIONS.forEach { style ->
                            val picked = style in selectedStyles
                            SettingsPill(
                                label = style,
                                selected = picked,
                                onClick = {
                                    selectedStyles = if (picked) selectedStyles - style else selectedStyles + style
                                },
                            )
                        }
                    }
                }
            }

            notice?.let { msg ->
                BasicText(text = msg, style = TextStyle(color = c.accent, fontSize = 12.sp))
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                val canSave = AuthStore.isLoggedIn && !saving && !loading
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (canSave) c.accent else Color.White.copy(alpha = 0.08f))
                        .clickable(enabled = canSave) {
                            saving = true
                            notice = null
                            val payload = buildMap {
                                put("song_lang", selectedLangs.joinToString(","))
                                put("style", selectedStyles.joinToString(","))
                                if (modeValue.isNotBlank()) put("mode", modeValue)
                            }
                            ApiExec.runInteractive(scope = "user:pref-update", onResult = { r ->
                                saving = false
                                val pair = r.getOrNull()
                                notice = pair?.second ?: "保存失败，请稍后重试"
                            }) { UserPreferenceApi.update(payload) }
                        }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = if (saving) "保存中…" else "保存到云端",
                        style = TextStyle(
                            color = if (canSave) Color.White else c.faint,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
            }
        }
    }
}
