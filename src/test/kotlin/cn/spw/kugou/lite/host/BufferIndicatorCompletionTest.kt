package cn.spw.kugou.lite.host

import androidx.compose.runtime.mutableStateOf
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 真机缺陷 2026-12-11（用户报「有时候加载完之后，进度条不会自动到100%」）：
 *
 * 日志现场（14:57 窗口）：
 *
 * ```
 * 48.681 收到下载进度 86% → 显示 Downloading(0.8010)
 * （下载完成，onDownloadEnd 清掉 download 字段——没有先推 100% 终帧）
 * 59.184 收到下载进度 0%（另一首 kugou-37BC37EC）→ 显示仍 Downloading(0.9794)（旧歌）
 * ```
 *
 * ## 两个缺口
 *
 * 1. **收尾不推终帧**：进度节流每 1s 报一次，最后一帧是 86%/91%；
 *    [BufferIndicator.end] 直接走 onDownloadEnd 清字段，界面上胶囊从
 *    86% 直接跳没/跳变，用户从不看到 100%。
 * 2. **结束后轮询接管前卡在最后一帧**：show 里的 Downloading 要等轮询
 *    给出 None（或新歌下载 0% 覆盖）才消失，中间胶囊滞留旧百分比。
 *
 * ## 修法（本测试锁定）
 *
 * - [BufferIndicator.end] 在准备结束时：若该曲正在显示 Downloading，
 *   先补推一帧 100% 再撤下（撤下用短定时，让界面能看到终帧）。
 * - 下载线程换曲（download 的 trackId 变化）时立即清掉上一首的显示。
 */
class BufferIndicatorCompletionTest {

    @BeforeTest
    fun setUp() {
        BufferIndicator.clear()
    }

    @AfterTest
    fun tearDown() {
        BufferIndicator.clear()
    }

    private fun show(): BufferShow = BufferIndicator.show.value

    @Test
    fun `下载完成时先补推 100% 终帧再撤下`() {
        val id = "kugou-FIN-A"
        // begin → 超过宽限期的下载进度（已在显示）
        BufferIndicator.begin(id)
        BufferIndicator.download(id, 0.86f)
        // 让宽限期时钟真实走过：等待 900ms（SHOW_AFTER_MS=800）
        Thread.sleep(900)
        BufferIndicator.download(id, 0.91f)
        assertIs<BufferShow.Downloading>(show())

        // 下载收尾：必须补推 100% 终帧，且随后（终帧窗过后）撤下
        BufferIndicator.end(id)
        assertIs<BufferShow.Downloading>(show()).let {
            assertEquals(1f, it.fraction, "收尾必须先补推一帧 100%，而不是停在最后一帧百分比")
        }
    }

    @Test
    fun `终帧之后胶囊必须自动撤下`() {
        val id = "kugou-FIN-B"
        BufferIndicator.begin(id)
        BufferIndicator.download(id, 0.5f)
        Thread.sleep(900)
        BufferIndicator.download(id, 0.9f)
        BufferIndicator.end(id)
        assertIs<BufferShow.Downloading>(show())
        // 终帧窗口（COMPLETION_FRAME_MS）过后：轮询接管，真实状态 None 就该撤下
        Thread.sleep(450)
        BufferIndicator.poll(id, sinceSwitchMs = 5_000, isPlaying = false, positionMs = null)
        assertTrue(
            show() !is BufferShow.Downloading,
            "终帧之后不得继续显示旧百分比，实际：${show()}",
        )
    }

    @Test
    fun `换曲后旧歌的下载显示立即清除`() {
        val a = "kugou-FIN-OLD"
        val b = "kugou-FIN-NEW"
        BufferIndicator.begin(a)
        BufferIndicator.download(a, 0.98f)
        Thread.sleep(900)
        BufferIndicator.download(a, 0.99f)
        assertIs<BufferShow.Downloading>(show())

        // 新歌开始下载：旧歌的百分比必须立刻消失（哪怕新歌还在 0%）
        BufferIndicator.download(b, 0f)
        assertIs<BufferShow.Downloading>(show()).let {
            assertEquals(0f, it.fraction, "换曲后必须显示新歌进度，不能残留旧歌 98%")
        }
        // 且旧曲的 end 不再把新歌的显示顶掉
        BufferIndicator.end(a)
        assertIs<BufferShow.Downloading>(show()).let {
            assertEquals(0f, it.fraction, "旧曲收尾不得清掉新曲的显示")
        }
    }
}
