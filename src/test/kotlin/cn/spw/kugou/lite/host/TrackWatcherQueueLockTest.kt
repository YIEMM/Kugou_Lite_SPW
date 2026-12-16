package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.sidecar.Song
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 登记队列的读改写要互斥（2026-12-12，交接文档三轮 N1）。
 *
 * ## 缺陷本体
 *
 * `queueList` / `queueMap` 是两个 volatile 字段，改它们的四处都是「读出来 → 算 → 写回去」：
 * 登记新队列（点歌线程）、追加（详情页的 ApiExec 线程 / 切歌监听线程的续拉）、剔除（补地址线程）、
 * 补全信息（上报线程）。谁都没加锁：两个线程同时追加，各自基于同一个旧列表算出新列表，
 * 后写的把先写的盖掉 —— 歌无声无息地少了一批，列表和索引还可能对不上。
 */
class TrackWatcherQueueLockTest {

    @BeforeTest
    fun setUp() {
        WatcherTestSupport.stopIdle()
    }

    @AfterTest
    fun tearDown() {
        WatcherTestSupport.stopIdle()
    }

    private fun song(hash: String) = Song(
        fileName = "歌", title = "歌", singer = "歌手", hash = hash,
        durationSec = 0, imageUrl = null, fileSize = 0, payType = 0, albumName = null,
    )

    private fun runTogether(threads: List<() -> Unit>): List<Thread> {
        val started = threads.map { work -> Thread(work).apply { isDaemon = true } }
        started.forEach { it.start() }
        return started
    }

    @Test
    fun `多个线程同时追加时一首都不丢`() {
        TrackWatcher.updateQueue(listOf(song("base")))
        val workers = 8
        val perWorker = 250

        runTogether((1..workers).map { t -> { repeat(perWorker) { i -> TrackWatcher.appendToQueue(listOf(song("$t-$i"))) } } })
        .forEach { it.join(15_000) }

        val snapshot = TrackWatcher.snapshot()
        assertEquals(1 + workers * perWorker, snapshot.size, "并发追加丢了歌")
        assertEquals(1 + workers * perWorker, snapshot.map { it.hash }.toSet().size, "同一首出现了两次")
    }

    @Test
    fun `追加与剔除同时进行：剔掉的都不在了，追加的都在`() {
        val doomed = (1..50).map { song("drop-$it") }
        TrackWatcher.updateQueue(listOf(song("base")) + doomed)
        val appenders = 4
        val perAppender = 200

        val appending = (1..appenders).map { t -> { repeat(perAppender) { i -> TrackWatcher.appendToQueue(listOf(song("add-$t-$i"))) } } }
        val dropping: () -> Unit = { doomed.forEach { TrackWatcher.dropFromQueue(listOf(it)) } }
        runTogether(appending + dropping).forEach { it.join(15_000) }

        val snapshot = TrackWatcher.snapshot()
        assertTrue(snapshot.none { it.hash.startsWith("drop-") }, "剔除的被并发追加盖了回来")
        assertEquals(1 + appenders * perAppender, snapshot.size, "并发操作丢了歌")
    }
}
