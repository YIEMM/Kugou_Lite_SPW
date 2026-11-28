package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// =====================================================================================
// B-2（agent-23 扫描配方）：PiscesMediaMonitor.getProgress() 返回 StateFlow<Progress>，
// Progress 是嵌套于 PiscesMediaController 的数据类（toString 模板
// "Progress(position=…, duration=…)"）。Progress 实例上枚举非静态 long 字段，
// **双采样分拣**：700ms 两次采样，值变化的是 position、恒定的是 duration
//（语义特征，不依赖字段名，R18-R20）。纯函数可测。
// =====================================================================================
class PiscesProgressSorterTest {

    private fun longField(name: String, v: Long) =
        LongFieldSnapshot(name, v)

    @Test
    fun `变化的字段是position恒定的是duration`() {
        val s1 = listOf(longField("position-1", 1000L), longField("duration-2", 200000L))
        val s2 = listOf(longField("position-1", 1500L), longField("duration-2", 200000L))
        val r = PiscesProgressSorter.sort(s1, s2)
        assertEquals(1500L, r?.positionMs)
        assertEquals(200000L, r?.durationMs)
    }

    @Test
    fun `两个字段都变化时放弃分拣`() {
        val s1 = listOf(longField("a", 1000L), longField("b", 200000L))
        val s2 = listOf(longField("a", 1500L), longField("b", 210000L))
        assertNull(PiscesProgressSorter.sort(s1, s2), "无法区分 position/duration，宁可不采样")
    }

    @Test
    fun `两个字段都恒定时放弃分拣`() {
        val s1 = listOf(longField("a", 1000L), longField("b", 200000L))
        val s2 = listOf(longField("a", 1000L), longField("b", 200000L))
        assertNull(PiscesProgressSorter.sort(s1, s2), "暂停态双恒定：本轮不更新（快照保持旧值）")
    }

    @Test
    fun `字段数不为2时放弃`() {
        val s1 = listOf(longField("a", 1000L))
        val s2 = listOf(longField("a", 1500L))
        assertNull(PiscesProgressSorter.sort(s1, s2), "字段表形态不符预期，降级")
    }

    @Test
    fun `字段顺序无关`() {
        val s1 = listOf(longField("d", 200000L), longField("p", 1000L))
        val s2 = listOf(longField("p", 1500L), longField("d", 200000L))
        val r = PiscesProgressSorter.sort(s1, s2)
        assertEquals(1500L, r?.positionMs)
        assertEquals(200000L, r?.durationMs)
    }

    @kotlin.test.Test
    fun `duration不大于position时形态可疑放弃`() {
        // 二轮审查补实：dur<=pos 拒绝分支（进度不可能 ≥ 总长）此前虚报覆盖。
        val eq = PiscesProgressSorter.sort(
            listOf(longField("p", 200_000L), longField("d", 200_000L)),
            listOf(longField("p", 200_500L), longField("d", 200_000L)),
        )
        assertNull(eq, "position 追平 duration：形态可疑")
        val gt = PiscesProgressSorter.sort(
            listOf(longField("p", 201_000L), longField("d", 200_000L)),
            listOf(longField("p", 201_500L), longField("d", 200_000L)),
        )
        assertNull(gt, "position 超过 duration：必然不是进度对")
    }
}
