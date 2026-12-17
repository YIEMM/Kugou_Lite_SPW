package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.sidecar.NTestSupport.OK
import cn.spw.kugou.lite.sidecar.NTestSupport.Rep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 上报类请求的读超时与边车对齐（2026-12-13，「已知待办」第 1 条 CSCC）。
 *
 * ## 事实（读代码得到）
 *
 * | 一侧 | 超时 |
 * |---|---|
 * | Kotlin `get()`（所有请求共用） | 连接 6 秒、读 12 秒 |
 * | 边车 `/user/listen/report` 建会话两段（`/v3/qrydid`、`/v2/gen`） | 各 20 秒（全局 Agent） |
 * | 边车 `/user/listen/report` 的 `/v2/post` | 10 秒 |
 * | 边车 `/playhistory/upload` | 20 秒 |
 *
 * 边车空闲后第一个上游请求卡住时，Kotlin 12 秒就放弃（`Read timed out`），边车还在替它等到
 * 20 秒；`ListenReporter` 2 秒后的重试于是和上一发**重叠**在同一把会话上 —— 与线上
 * 「读超时 → 502 → 第三次才成功」的三段式对得上。
 *
 * ## 改法
 *
 * 这两条上报走专用单线程（`TrackWatcher.reportDispatch`），等久一点没有人会卡到。所以给它们
 * 单独的读超时：至少覆盖边车一段的最长等待（20 秒）再加余量，让边车自己给出结论，Kotlin
 * 不在边车还在干活的时候先走人。其余请求的 12 秒不动。
 *
 * 根因仍在边车（空闲连接不探活、失败即丢会话），这里只是不再火上浇油。
 */
class NReportTimeoutTest {

    @BeforeEach
    fun setUp(@TempDir dir: File) {
        NTestSupport.login(dir)
    }

    @AfterEach
    fun tearDown() {
        KugouApi.readTimeoutMs = KugouApi.DEFAULT_READ_TIMEOUT_MS
        KugouApi.reportReadTimeoutMs = KugouApi.REPORT_READ_TIMEOUT_MS
        KugouApi.resetRefreshStateForTest()
        NTestSupport.cleanup()
    }

    @Test
    fun `上报类请求的读超时覆盖边车建会话一段的最长等待`() {
        assertTrue(KugouApi.readTimeoutMsFor("/user/listen/report") >= 20_000L, "边车建会话一段最长等 20 秒，Kotlin 不能比它先放弃")
        assertTrue(KugouApi.REPORT_READ_TIMEOUT_MS >= 35_000L, "2026-12-17：边车 /v2/post 放宽到 20 秒后，上报读超时要给足余量（35 秒）")
        assertTrue(KugouApi.readTimeoutMsFor("/playhistory/upload") >= 20_000L)
        assertEquals(KugouApi.DEFAULT_READ_TIMEOUT_MS, KugouApi.readTimeoutMsFor("/search"), "普通请求维持 12 秒")
        assertEquals(KugouApi.DEFAULT_READ_TIMEOUT_MS, KugouApi.readTimeoutMsFor("/song/url"))
        assertEquals(KugouApi.DEFAULT_READ_TIMEOUT_MS, KugouApi.readTimeoutMsFor("/playlist/tracks/add"))
    }

    @Test
    fun `慢回包时普通请求先放弃而上报类请求等到结论`() {
        // 把两个超时都调小：300ms 对 2500ms。假边车慢 800ms 才回。
        KugouApi.readTimeoutMs = 300L
        KugouApi.reportReadTimeoutMs = 2_500L
        NTestSupport.FakeSidecar({ req ->
            if (req.path == "/user/listen/report" || req.path == "/slow-read") Rep(200, OK, delayMs = 800) else Rep(200, OK)
        }).install().use { fake ->
            assertNull(KugouApi.getRaw("/slow-read"), "普通读请求按 300ms 放弃")
            assertTrue(KugouApi.lastError.orEmpty().contains("网络错误"), "实际：${KugouApi.lastError}")

            assertTrue(KugouApi.reportListenEnd("123", 60_000L), "上报类请求要等到边车给出结论，不能在边车还在等上游时先走")
            assertEquals(1, fake.count("/user/listen/report"))
        }
    }
}
