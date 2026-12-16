package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertFalse

/**
 * 缓冲条的常驻调试开关不许带着上线（2026-12-12，交接文档 HANDOFF-bugfix §2.5）。
 *
 * [BufferIndicator.ALWAYS_ON] 打开是排障时临时用的：缓冲条常驻显示、每 700ms 一条判定日志。
 * 上一版就是带着 `true` 出去的。这种「忘了改回去」没有别的用例会发现，只能靠一条断言盯着。
 */
class BufferAlwaysOnGuardTest {

    @Test
    fun `缓冲条常驻调试开关是关着的`() {
        assertFalse(BufferIndicator.ALWAYS_ON, "ALWAYS_ON 是排障开关，提交前必须改回 false")
    }
}
