package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Async
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 歌手页首屏「接口失败」不能显示成「该歌手暂无歌曲」（2026-12-13）。
 *
 * ## 缺陷本体
 *
 * `KugouApi.artistSongPage` 在 HTTP 层失败（没登录 / 网络异常 / 风控）时不抛异常，而是回一个
 * `failed = true` 的空页。它被 `MutableAsyncState.load` 原样包进 `Async.Success`，界面只认
 * `Async.Failure` 当失败 —— 于是空页走进成功分支，显示「该歌手暂无歌曲」。
 * 页面注释里「走到这里一定是请求成功 —— 失败是 Failure 态」这个前提不成立。
 *
 * ## 规则
 *
 * 首屏页包带着 failed 标记回来的，一律还原成失败态交给界面；其余状态原样透传。
 */
class ArtistSectionStateTest {

    private val isFailed: (Boolean) -> Boolean = { it }

    @Test
    fun `首屏页包 failed=true：还原成失败态，不显示「暂无歌曲」`() {
        val out = artistSectionState(Async.Success(true), isFailed)
        assertTrue(out is Async.Failure, "应当是失败态，实际是 $out")
    }

    @Test
    fun `首屏页包 failed=false：原样透传`() {
        val ok: Async<Boolean> = Async.Success(false)
        assertSame(ok, artistSectionState(ok, isFailed))
    }

    @Test
    fun `Failure、Loading、Idle 三种状态：原样透传`() {
        val failure: Async<Boolean> = Async.Failure("网络请求失败")
        assertSame(failure, artistSectionState(failure, isFailed))
        assertSame(Async.Loading, artistSectionState(Async.Loading, isFailed))
        assertSame(Async.Idle, artistSectionState(Async.Idle, isFailed))
    }
}
