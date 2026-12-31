package cn.spw.kugou.lite.host

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.pf4j.Extension

/**
 * 把歌词**直接投喂给宿主**的 PF4J 扩展点。
 *
 * ## 为什么把歌词返回放到 `onAfterLoadLyrics`
 *
 * `SaltSteamPlugin` 等第三方观测插件借 `onBeforeLoadLyrics(MediaItem)` 获取当前曲目的
 * `artist` / `title` / `album` / `path` 并返回 `null`。宿主在遍历扩展点时，
 * 只要任一插件在 `updateLyrics` 或 `onBeforeLoadLyrics` 返回非 null 就会立即短路，
 * 导致排在后面的插件根本收不到 `MediaItem`（表现为 Steam 状态里 `{artist}` / `{title}` 为空）。
 *
 * 因此：
 * 1. `updateLyrics` 与 `onBeforeLoadLyrics` 均固定返回 `null`，绝不短路其他插件；
 * 2. 真正的酷狗歌词投喂放在 `onAfterLoadLyrics`（也是 `spw-workshop-api` 官方推荐的回调），
 *    在宿主默认读本地文件未命中时按 `id` 精确返回（支持实验性直接返回原始 KRC）。
 *
 * 只处理 `kugou-` 前缀曲目，绝不干扰宿主本地曲库。
 */
@Extension(ordinal = -1000)
class KugouLyricsExtension : PlaybackExtensionPoint {

    @Suppress("OVERRIDE_DEPRECATION")
    override fun updateLyrics(
        mediaItem: PlaybackExtensionPoint.MediaItem,
    ): String? = null

    override fun onBeforeLoadLyrics(
        mediaItem: PlaybackExtensionPoint.MediaItem,
    ): String? = null

    override fun onAfterLoadLyrics(
        mediaItem: PlaybackExtensionPoint.MediaItem,
    ): String? = resolve(mediaItem)

    override fun onPositionUpdated(position: Long) {
        runCatching { TrackWatcher.onHostPositionCallback(position, isSeek = false) }
    }

    override fun onSeekTo(position: Long) {
        runCatching { TrackWatcher.onHostPositionCallback(position, isSeek = true) }
    }

    private fun resolve(mediaItem: PlaybackExtensionPoint.MediaItem): String? {
        val id = mediaItem.id.orEmpty()
        // 只认我们自己的曲目；宿主本地曲库一律返回 null 让它走自己的解析
        if (!id.startsWith("kugou-")) return null

        // 先看一眼：已就绪就直接给，绝大多数情况走这里。
        LyricsRegistry.getForHost(id)?.let { hit ->
            if (cn.spw.kugou.lite.sidecar.Settings.directKrcLyrics) {
                cn.spw.kugou.lite.diag.Diag.debug(
                    "lyricsext",
                    "实验直传歌词 id=$id isKrc=${cn.spw.kugou.lite.sidecar.KrcLyrics.isKrc(hit)} len=${hit.length}",
                )
            }
            return hit
        }

        // 还没就绪（歌词接口在途）：有界等待，避免宿主问到空结果后永不重试。
        val hit = LyricsRegistry.awaitLyricsForHost(id, WAIT_MS)
        if (hit == null) {
            val why = if (LyricsRegistry.hasNoLyrics(id)) "已判定这首没有歌词" else "等待 ${WAIT_MS}ms 后仍无"
            cn.spw.kugou.lite.diag.Diag.warn("lyricsext", "宿主查询歌词未命中 id=$id（$why）")
        } else if (cn.spw.kugou.lite.sidecar.Settings.directKrcLyrics) {
            cn.spw.kugou.lite.diag.Diag.debug(
                "lyricsext",
                "实验直传歌词（等待命中）id=$id isKrc=${cn.spw.kugou.lite.sidecar.KrcLyrics.isKrc(hit)} len=${hit.length}",
            )
        }
        return hit
    }

    private companion object {
        /** 等待歌词就绪的上限。太长会卡住宿主加载线程，1.5s 足够一次接口往返。 */
        const val WAIT_MS = 1_500L
    }
}
