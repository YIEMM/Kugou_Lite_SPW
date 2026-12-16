package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 宿主队列项 `PiscesMediaItem` 文本模板的解析（TDD，2026-12-12）。
 *
 * 模板（宿主 1.20.0 常量池确认，六个字段固定顺序）：
 *
 * ```text
 * PiscesMediaItem(id='…', title='…', artist='…', album='…', albumArtist='…', path='…')
 * ```
 *
 * ## 缺陷本体
 *
 * 旧解析 `fieldOf` 是「找到 `名字='`，取到下一个单引号为止」。值里只要有一个单引号
 * 就被截断 —— 歌名 `Don't Stop` 变成 `Don`，路径 `D:\Music\Don't Stop.mp3` 变成
 * `D:\Music\Don`。id 取不到还只是「未知曲目」，path 被截断则会让
 * `hostQueueLocalPaths` 的保护名单对不上、`SwitchPathSnapshot` 认错地址。
 *
 * 以前只有切歌后才读一次队列状态，接不住就算了；现在要接管宿主重启后恢复的
 * **整条**队列，每个字段都得取全。
 */
class PiscesItemTextTest {

    private fun text(
        id: String = "kugou-8A1516CDE6354A097E7F5393BCC4F13C",
        title: String = "夏空",
        artist: String = "高桥优",
        album: String = "",
        albumArtist: String = "",
        path: String = """D:\cache\夏空 - 高桥优.mp3""",
        head: String = "",
        tail: String = "",
    ): String = head + "PiscesMediaItem(id='$id', title='$title', artist='$artist', album='$album', " +
        "albumArtist='$albumArtist', path='$path')" + tail

    @Test
    fun `六个字段按模板原样取出`() {
        val f = PiscesItemText.find(
            text(title = "ラムのラブソング", artist = "松本伊代、小泉今日子", album = "专辑 A", albumArtist = "群星"),
        )
        assertNotNull(f)
        assertEquals("kugou-8A1516CDE6354A097E7F5393BCC4F13C", f.id)
        assertEquals("ラムのラブソング", f.title)
        assertEquals("松本伊代、小泉今日子", f.artist)
        assertEquals("专辑 A", f.album)
        assertEquals("群星", f.albumArtist)
        assertEquals("""D:\cache\夏空 - 高桥优.mp3""", f.path)
    }

    @Test
    fun `标题歌手专辑里的单引号不会截断`() {
        val f = PiscesItemText.find(
            text(title = "Don't Stop", artist = "Guns N' Roses", album = "It's Alive"),
        )
        assertNotNull(f)
        assertEquals("Don't Stop", f.title)
        assertEquals("Guns N' Roses", f.artist)
        assertEquals("It's Alive", f.album)
    }

    @Test
    fun `路径里的单引号不会截断`() {
        val path = """D:\Music\Don't Stop.mp3"""
        val f = PiscesItemText.find(text(title = "Don't Stop", path = path))
        assertNotNull(f)
        assertEquals(path, f.path)
        // 对照：旧规则「取到下一个单引号」对同一个模板给出的是被截断的路径
        assertEquals("""D:\Music\Don""", oldFieldOf(text(title = "Don't Stop", path = path), "path"))
    }

    @Test
    fun `空字段取空串，null 字段也取空串`() {
        // 数据类风格的 toString 里 null 不带引号
        val f = PiscesItemText.find(
            "PiscesMediaItem(id='kugou-1', title='歌', artist='', album=null, albumArtist=null, path='')",
        )
        assertNotNull(f)
        assertEquals("", f.artist)
        assertEquals("", f.album)
        assertEquals("", f.albumArtist)
        assertEquals("", f.path)
    }

    @Test
    fun `字段值里的逗号等号括号和空格照常取出`() {
        val f = PiscesItemText.find(
            text(title = "Hello, World = (Live) 版", artist = "A, B", album = "x=y"),
        )
        assertNotNull(f)
        assertEquals("Hello, World = (Live) 版", f.title)
        assertEquals("A, B", f.artist)
        assertEquals("x=y", f.album)
    }

    @Test
    fun `队列条目外层的包装文字不影响定位`() {
        val f = PiscesItemText.find(text(head = "QueueEntry(index=3, item=", tail = ")"))
        assertNotNull(f)
        assertEquals("kugou-8A1516CDE6354A097E7F5393BCC4F13C", f.id)
        assertEquals("""D:\cache\夏空 - 高桥优.mp3""", f.path)
    }

    @Test
    fun `结尾没有右括号时最后一个字段仍能取出`() {
        val f = PiscesItemText.find("PiscesMediaItem(id='kugou-1', title='歌', artist='', album='', albumArtist='', path='D:\\x.mp3'")
        assertNotNull(f)
        assertEquals("D:\\x.mp3", f.path)
    }

    @Test
    fun `不是模板开头的文本不认`() {
        assertNull(PiscesItemText.find("MediaItem(id='kugou-1', title='歌')"))
        assertNull(PiscesItemText.find("PiscesMediaItemX(id='kugou-1')"))
        assertNull(PiscesItemText.find(""))
    }

    @Test
    fun `缺字段时不猜`() {
        assertNull(
            PiscesItemText.find("PiscesMediaItem(id='kugou-1', title='歌', artist='', album='', path='D:\\x.mp3')"),
        )
    }

    @Test
    fun `字段顺序不对时不猜`() {
        assertNull(
            PiscesItemText.find("PiscesMediaItem(id='kugou-1', artist='歌手', title='歌', album='', albumArtist='', path='')"),
        )
    }

    @Test
    fun `id 为空的条目取出来也是空，由调用方决定弃用`() {
        val f = PiscesItemText.find("PiscesMediaItem(id='', title='歌', artist='', album='', albumArtist='', path='')")
        assertNotNull(f)
        assertEquals("", f.id)
    }

    /** 旧规则的对照实现：取到下一个单引号为止。只用来证明新规则修的确实是它。 */
    private fun oldFieldOf(text: String, name: String): String? {
        val marker = name + "='"
        val start = text.indexOf(marker)
        if (start < 0) return null
        val from = start + marker.length
        val end = text.indexOf('\'', from)
        return if (end < from) null else text.substring(from, end)
    }
}
