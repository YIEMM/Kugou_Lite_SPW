package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.LongaudioApi.LongaudioAlbum
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [PageNav] 返回栈的行为测试。
 *
 * 栈语义：push 压入新帧，pop 恢复上一帧（含 detail 状态），栈空再 pop 停在 Home。
 */
class PageNavTest {

    @Test
    fun `push压栈pop弹栈栈空回Home`() {
        PageNav.reset()
        PageNav.go(KugouLiteTab.Search)
        PageNav.push(KugouLiteTab.SongList)
        PageNav.push(KugouLiteTab.Artist)
        PageNav.push(KugouLiteTab.Album)
        assertEquals(KugouLiteTab.Album, PageNav.tab)
        PageNav.pop(); assertEquals(KugouLiteTab.Artist, PageNav.tab)
        PageNav.pop(); assertEquals(KugouLiteTab.SongList, PageNav.tab)
        PageNav.pop(); assertEquals(KugouLiteTab.Search, PageNav.tab)
        PageNav.pop(); assertEquals(KugouLiteTab.Home, PageNav.tab)
        PageNav.pop(); assertEquals(KugouLiteTab.Home, PageNav.tab) // 栈空再 pop 不崩
    }

    @Test
    fun `push时detail状态随帧切换且pop后不残留`() {
        PageNav.reset()
        PageNav.push(KugouLiteTab.SongList)
        PageNav.detailPlaylistId = "123"
        PageNav.push(KugouLiteTab.Artist)
        PageNav.artistId = "9"
        assertEquals("9", PageNav.artistId)
        PageNav.pop()
        assertEquals("", PageNav.artistId)          // 弹栈恢复上一层帧
        assertEquals("123", PageNav.detailPlaylistId)
        assertEquals(KugouLiteTab.SongList, PageNav.tab)
    }

    @Test
    fun `discoverRefresh仅在离开编辑面板时递增`() {
        PageNav.reset()
        PageNav.openDiscoverEditor()
        val n = PageNav.discoverRefresh
        PageNav.pop()
        assertEquals(n + 1, PageNav.discoverRefresh)
    }

    @Test
    fun `open系列仍可用且走push`() {
        PageNav.reset()
        PageNav.openPlaylist("c_1", "通勤路上")
        assertEquals(KugouLiteTab.SongList, PageNav.tab)
        assertEquals("c_1", PageNav.detailPlaylistId)
        assertEquals("通勤路上", PageNav.detailTitle)
        PageNav.openArtist("83837", "初音ミク")
        assertEquals(KugouLiteTab.Artist, PageNav.tab)
        PageNav.pop()
        assertEquals(KugouLiteTab.SongList, PageNav.tab)
        assertEquals("通勤路上", PageNav.detailTitle) // 回到歌单详情帧
        PageNav.reset()
        assertEquals(KugouLiteTab.Home, PageNav.tab)
    }

    @Test
    fun `go直达顶层页并清栈`() {
        PageNav.reset()
        PageNav.openPlaylist("c_1", "通勤路上")
        PageNav.go(KugouLiteTab.Ranks)
        assertEquals(KugouLiteTab.Ranks, PageNav.tab)
        assertTrue(PageNav.stackDepth() == 0)
        PageNav.pop()
        assertEquals(KugouLiteTab.Home, PageNav.tab) // go 后栈空，pop 停在 Home
    }

    /**
     * 刷歌推荐详情页复用区块当前批次（换一批修复 2026-11-28 的回归）：
     * 详情页若重新拉 homeDiscover(0)，拿到的是新一批而非区块正在显示的批次
     * （上游同游标才倾向同批）——批次随导航帧传递，pop 后随帧清空。
     */
    @Test
    fun `openDiscoverDetail携带批次帧`() {
        fun song(hash: String) = cn.spw.kugou.lite.sidecar.Song(
            fileName = "x - $hash", title = hash, singer = "x", hash = hash,
            durationSec = 200, imageUrl = null, fileSize = 0L, payType = 0, albumName = null,
        )
        PageNav.reset()
        val batch = listOf(song("h1"), song("h2"))
        // 批次经 openDiscoverDetail 参数随详情帧携带（无独立 setter，见 PageNav.discoverBatch 文档）
        PageNav.openDiscoverDetail("discover", "刷歌推荐", batch)
        assertEquals(batch, PageNav.discoverBatch, "详情帧携带区块当前批次")
        PageNav.pop()
        assertEquals(emptyList(), PageNav.discoverBatch, "弹栈随帧清空，不残留")
    }
    /**
     * 有声书专辑详情是「详情类」帧：带 albumId / detailType / 整张专辑对象，pop 后回到来源页且详情状态不残留。
     * 整张专辑对象随帧带走（[PageNav.audiobookAlbum]，与 MV 帧带整首 Song 同理），随帧恢复。
     */
    @Test
    fun `有声书专辑详情帧带专辑与封面且弹栈后不残留`() {
        PageNav.reset()
        PageNav.openAudiobook()
        assertEquals(KugouLiteTab.Audiobook, PageNav.tab)
        val album = LongaudioAlbum(id = "778899", name = "三体广播剧", coverTemplate = "{size}?id=cover", author = "刘慈欣", audioCount = 12, intro = null)
        PageNav.openAudiobookAlbum(album)
        assertEquals(KugouLiteTab.AudiobookAlbum, PageNav.tab)
        assertEquals("778899", PageNav.albumId, "专辑 id 进帧，供页面按 id 拉详情")
        assertEquals("三体广播剧", PageNav.detailTitle)
        assertEquals(album, PageNav.audiobookAlbum, "整张专辑随帧带走，详情页首屏用它占位、不反查")
        PageNav.pop()
        assertEquals(KugouLiteTab.Audiobook, PageNav.tab)
        assertEquals("", PageNav.albumId, "弹栈恢复上一层帧，详情状态不残留")
        assertEquals(null, PageNav.audiobookAlbum)
        PageNav.reset()
    }
}
