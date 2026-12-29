package cn.spw.kugou.lite.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 插件图标（矢量，替代之前的文字字形）。
 *
 * ## 为什么自己定义 ImageVector
 *
 * 之前用 `♪ ☰ ☀ ▦ ↻ ⚙` 这类 Unicode 字符当图标，真机验证暴露两个问题：
 * 1. **`☀` 被系统渲染成彩色 emoji**（页面上是一坨橙色），完全脱离中性灰设计
 * 2. 各字符来自不同字体、粗细与视觉重量不一致
 *
 * 宿主 JVM 里虽有 `androidx.compose.material.icons.*`，但那是宿主私有依赖，
 * 插件没有把它声明进 classpath，直接引用会在运行时 `NoClassDefFoundError`。
 * 所以这里用**标准 `ImageVector.Builder`**（`androidx.compose.ui.graphics.vector`
 * 是 Compose UI 的公共 API，宿主必然提供）手写路径数据 —— 24×24 视口、
 * Material 风格线性图标，颜色由 `tint` 决定（默认跟随文字色）。
 *
 * ## 用法
 *
 * ```kotlin
 * KugouIcon(KugouIcons.Search, size = 18.dp, tint = KugouTheme.colors.text)
 * ```
 */
object KugouIcons {

    /** 我的音乐（Game Icon Pack）。 */
    val Music: ImageVector get() = GameIcons.Music

    /** 排行榜（Game Icon Pack）。 */
    val Ranks: ImageVector get() = GameIcons.Ranks

    /** 每日推荐（Game Icon Pack）。 */
    val Daily: ImageVector get() = GameIcons.Daily

    /** 歌单广场（Game Icon Pack）。 */
    val Square: ImageVector get() = GameIcons.Square

    /** 播放历史（Game Icon Pack）。 */
    val History: ImageVector get() = GameIcons.History

    /** 设置（Game Icon Pack）。 */
    val Settings: ImageVector get() = GameIcons.Settings

    /** 搜索（Game Icon Pack）。 */
    val Search: ImageVector get() = GameIcons.Search

    /** 播放（Game Icon Pack）。 */
    val Play: ImageVector get() = GameIcons.Play

    /** 返回（左箭头）。 */
    val Back: ImageVector by lazy {
        icon("Back") {
            moveTo(20f, 11f); horizontalLineTo(7.83f); lineTo(13.42f, 5.41f)
            lineTo(12f, 4f); lineTo(4f, 12f); lineTo(12f, 20f); lineTo(13.41f, 18.59f)
            lineTo(7.83f, 13f); horizontalLineTo(20f); close()
        }
    }

    /** 收藏（Game Icon Pack）。 */
    val Favorite: ImageVector get() = GameIcons.Like

    /** 右箭头（Game Icon Pack）。 */
    val ChevronRight: ImageVector get() = GameIcons.ChevronRight

    // ------------------------------------------------------------ 构造辅助

    /** 24×24 视口、1 倍缩放、纯色填充的参数化入口。 */
    private fun icon(name: String, block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(fill = SolidColor(Color.Black), pathBuilder = block)
        }.build()
}

/**
 * 绘制插件矢量图标。
 *
 * @param tint 图标颜色；默认取当前主题的正文色（`KugouTheme.colors.text`）。
 *             用 `rememberVectorPainter` 而不是 material 的 `Icon` 组件，
 *             因为宿主没有暴露 material3 的 Icon，而 painter 是 Compose UI 公共 API。
 */
@Composable
internal fun KugouIcon(
    vector: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    tint: Color = KugouTheme.colors.text,
) {
    val painter = rememberVectorPainter(vector)
    Image(
        painter = painter,
        contentDescription = null,
        modifier = modifier.size(size),
        colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(tint),
    )
}
