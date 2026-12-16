package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 发现页区块（每日推荐 / 新歌速递 / 新碟上架）的请求结果怎么交给界面（2026-12-13）。
 *
 * ## 缺陷本体
 *
 * [cn.spw.kugou.lite.sidecar.DiscoverApi] 的三个接口在请求失败时回空列表，页面再
 * `getOrDefault(emptyList())`，于是「没拿到」和「确实没有」都是「成功的空列表」：
 * 发现页三个区块整块折叠，没有提示、没有重试。
 *
 * ## 规则
 *
 * 失败要抛出去（界面据此显示「加载失败 + 点击重试」）；成功原样返回；
 * 未登录的失败仍折成空列表（界面既有的登录引导认的就是它）。
 */
class DiscoverSectionResultTest {

    private val songs = listOf("a", "b")

    @Test
    fun `接口失败：抛出去，不能当成空列表`() {
        val result = cn.spw.kugou.lite.sidecar.DiscoverApi.SectionResult(
            items = emptyList<String>(),
            failed = true,
            error = "网络异常",
        )
        val e = assertFailsWith<IllegalStateException> { discoverSectionList(result) }
        assertEquals(DISCOVER_SECTION_FAILED_MESSAGE, e.message)
    }

    @Test
    fun `接口失败且原因是未登录：折成空列表，沿用界面的登录引导`() {
        val result = cn.spw.kugou.lite.sidecar.DiscoverApi.SectionResult(
            items = emptyList<String>(),
            failed = true,
            error = "需要登录酷狗账号",
            needsLogin = true,
        )
        assertTrue(discoverSectionList(result).isEmpty())
    }

    @Test
    fun `请求成功且确实为空：原样返回空列表（界面照旧折叠）`() {
        val result = cn.spw.kugou.lite.sidecar.DiscoverApi.SectionResult(items = emptyList<String>())
        assertTrue(discoverSectionList(result).isEmpty())
    }

    @Test
    fun `请求成功：原样返回列表`() {
        val result = cn.spw.kugou.lite.sidecar.DiscoverApi.SectionResult(items = songs)
        assertEquals(songs, discoverSectionList(result))
    }
}
