package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertNull

/**
 * G18 队列拼贴墙：只读进度/播放态采样的降级测试。
 *
 * 单测 JVM 上宿主类（PlaybackMonitor / PlaybackController）不在 classpath，
 * 两个采样函数必须按 R22 降级：返回 null、不崩溃、不缓存异常句柄；
 * 反复调用也保持 null（一次性失败标记短路）。
 */
class QueueWallProgressTest {

    @Test
    fun `宿主不可用时位置采样降级为null`() {
        assertNull(QueueWallProgress.positionMs())
    }

    @Test
    fun `宿主不可用时播放状态降级为null`() {
        assertNull(QueueWallProgress.isPlaying())
    }

    @Test
    fun `失败后重复调用仍然安全降级`() {
        assertNull(QueueWallProgress.positionMs())
        assertNull(QueueWallProgress.isPlaying())
        assertNull(QueueWallProgress.positionMs())
    }
}
