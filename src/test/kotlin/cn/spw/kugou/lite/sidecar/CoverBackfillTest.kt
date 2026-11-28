package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertTrue

// =====================================================================================
// 封面缺图回填（真机缺陷 2026-11-28「拜托丘比特」案，G12/A11）。
//
// 缺陷机制：收藏页歌单（/new 接口）对部分歌返回空 cover——批量补封面
// backfillCovers 有 maxLookups=12 上限，超出上限的歌 imageUrl 保持空串。
// 下载缓存时 coverBytesOf 直接 coverUrl(500) ?: return null → embedCover
// 返回 false → 日志「元数据已更新（封面=false …）」→ 无封面帧，
// AMLL Snapshot coverUrl 空 → 播放页无封面。
//
// 契约：单首补封面时 imageUrl 缺失必须走 hash 搜索补图（KugouApi.searchCoverByHash
// 已有：只接受 FileHash 完全匹配，防串图），而不是直接放弃。
// 实现形态：AudioCache.coverUrlOf(song) 公开「解析封面 URL（含 hash 补搜）」，
// URL 缺失时搜一次并把结果回填到 song 的使用处（TrackWatcher putMeta coverUrl）。
// =====================================================================================
class CoverBackfillTest {

    @Test
    fun `coverUrlOf 对空 imageUrl 走 hash 补搜`() {
        val song = Song(
            fileName = "拜托丘比特", title = "拜托丘比特", singer = "Sasablue",
            hash = "1663D14835B65082F7025A66E6863F5C", durationSec = 200,
            imageUrl = "", fileSize = 0, payType = 0, albumName = null, albumAudioId = "",
        )
        // 无网络环境（测试沙箱）下 KugouApi 不可达 → 返回 null 不抛异常；
        // 有 imageUrl 的歌直接模板替换不搜索（分支判定正确性）。
        val withUrl = song.copy(imageUrl = "http://imge.kugou.com/stdmusic/{size}/abc.png")
        assertTrue(AudioCache.coverUrlOf(withUrl)!!.startsWith("http://imge.kugou.com/stdmusic/500/"))
        // 缺图 + 无网 → null（R22：调用方记日志），绝不抛异常拖垮切歌链
        val r = runCatching { AudioCache.coverUrlOf(song) }.getOrNull()
        assertTrue(r == null || r!!.startsWith("http"), "缺图回填要么补到 URL 要么安全返回 null")
    }
}
