package cn.spw.kugou.lite.ui

import cn.spw.kugou.lite.sidecar.Async

/**
 * 歌手页区块首屏交给界面呈现的状态（纯函数，带单测）。
 *
 * ## 为什么要把带 failed 标记的成功态还原成失败（2026-12-13）
 *
 * `KugouApi.artistSongPage` 在 HTTP 层失败（没登录 / 网络异常 / 风控）时不抛异常，而是回一个
 * `failed = true` 的空页；`MutableAsyncState.load` 原样把它包进 `Async.Success`。
 * 界面只认 `Async.Failure` 当失败，于是空页走进成功分支，显示「该歌手暂无歌曲」。
 *
 * @param state 首屏的异步状态
 * @param failed 这一份成功结果是不是「接口失败」的空页
 */
internal fun <T> artistSectionState(state: Async<T>, failed: (T) -> Boolean): Async<T> =
    when (state) {
        is Async.Success -> if (failed(state.value)) Async.Failure("加载失败，请稍后重试") else state
        else -> state
    }
