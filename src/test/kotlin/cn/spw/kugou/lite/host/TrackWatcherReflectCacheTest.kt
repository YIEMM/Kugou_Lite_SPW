package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * TrackWatcher 轮询热路径的反射缓存（R21 审计三处之三）测试。
 *
 * 宿主类（`com.xuncorp.voxzen.service.PlaybackController`）不在单测 classpath
 * 上，所以解析器抽成 [SingletonMethodCache]，用测试桩验证：
 *
 * 1. **实例未变** → 快路径复用同一方法句柄（缓存生效）；
 * 2. **实例换新**（宿主重建单例）→ 判等失效，resolve 返回**新实例**且调用正确；
 * 3. 按「类」缓存的辅助解析（StateFlow getValue / 队列状态字段表）换类后
 *    必须拿到新类的结果，且**值**仍然每轮实时读取 —— 只缓存「怎么拿」，
 *    不缓存「拿到什么」。
 *
 * 测试桩 [ProbeSingleton] 与真宿主的 Kotlin object 同构：`INSTANCE` 静态字段
 * 和实例方法都挂在同一个类上（生产代码正是 `ctrlClass.getMethod(...)` 后用
 * `INSTANCE` 的值 invoke）；唯一的差别是 INSTANCE **可写** —— 真宿主的单例
 * 字段是 final，测试需要能换实例来驱动「实例判等失效」这条路径。
 */
class TrackWatcherReflectCacheTest {

    /** 模拟宿主单例：INSTANCE 静态字段 + 实例方法，与 Kotlin object 同构但字段可写。 */
    class ProbeSingleton(private val tag: String) {
        fun getPlaybackQueueState(): Any = "state-$tag"

        companion object {
            @JvmField
            var INSTANCE: Any? = null
        }
    }

    /** 模拟 StateFlow：`value` 属性编译为 `getValue()` 方法，值可变。 */
    class FakeFlow(var value: Any?)

    /** 另一套 StateFlow 实现（不同类）：验证按类缓存的失效。 */
    class FakeFlowAlt(var value: Any?)

    /** 模拟队列状态：非静态字段（list + index）。 */
    class FakeState(val list: List<String>, val index: Int)

    /** 另一套队列状态类：字段表不同，验证按类缓存换类后重解析。 */
    class FakeStateAlt(val tag: String, val list: List<String>)

    private fun newCache() = SingletonMethodCache(
        className = ProbeSingleton::class.java.name,
        instanceFieldName = "INSTANCE",
        methodName = "getPlaybackQueueState",
        loader = ProbeSingleton::class.java.classLoader,
    )

    @Test
    fun `实例未变时复用同一方法句柄`() {
        val s1 = ProbeSingleton("a")
        ProbeSingleton.INSTANCE = s1
        val cache = newCache()

        val (inst1, method1) = cache.resolve()
        assertEquals("state-a", method1.invoke(inst1))

        // 再 resolve：实例没换 → 命中缓存（同一实例、同一句柄）
        val (inst2, method2) = cache.resolve()
        assertSame(inst1, inst2)
        assertSame(method1, method2)
        assertEquals("state-a", method2.invoke(inst2))
    }

    @Test
    fun `实例换新后缓存失效，返回新实例且调用正确`() {
        val s1 = ProbeSingleton("a")
        ProbeSingleton.INSTANCE = s1
        val cache = newCache()
        val (inst1, method1) = cache.resolve()
        assertEquals("state-a", method1.invoke(inst1))

        // 单例换新（宿主重建）：缓存判等失效，必须返回新实例，
        // 且用新解析出的句柄在新实例上调用得到新值 —— 实例变更后仍正确。
        val s2 = ProbeSingleton("b")
        ProbeSingleton.INSTANCE = s2
        val (inst2, method2) = cache.resolve()
        assertNotSame(s1, inst2)
        assertSame(s2, inst2)
        assertEquals("state-b", method2.invoke(inst2))
    }

    @Test
    fun `StateFlow getValue 句柄按类缓存，值仍实时读取`() {
        val flow = FakeFlow("first")
        val m1 = TrackWatcher.stateFlowValueMethod(flow)
        assertEquals("first", m1.invoke(flow))

        // 值变了：句柄复用（缓存命中），但读到的必须是新值
        flow.value = "second"
        val m2 = TrackWatcher.stateFlowValueMethod(flow)
        assertSame(m1, m2)
        assertEquals("second", m2.invoke(flow))

        // 换一个实现类：按类缓存必须失效，拿到新类的 getValue
        val alt = FakeFlowAlt("alt")
        val m3 = TrackWatcher.stateFlowValueMethod(alt)
        assertEquals(FakeFlowAlt::class.java, m3.declaringClass)
        assertEquals("alt", m3.invoke(alt))
    }

    @Test
    fun `队列状态字段表按类缓存且字段值实时`() {
        val s1 = FakeState(listOf("a", "b"), 0)
        val fields1 = TrackWatcher.queueStateFields(s1)
        assertEquals(2, fields1.size, "FakeState 有 list + index 两个非静态字段")

        // 同类再取（即使是不同实例）：命中缓存，拿到同一份字段表
        val fields2 = TrackWatcher.queueStateFields(FakeState(listOf("c"), 0))
        assertSame(fields1, fields2)

        // 换类：重新解析，拿到新类的字段表
        val fields3 = TrackWatcher.queueStateFields(FakeStateAlt("t", listOf("x")))
        assertEquals(2, fields3.size, "FakeStateAlt 有 tag + list 两个非静态字段")

        // 字段值实时：用缓存（fields1）的字段句柄读不同实例的当前值
        val listField = fields1.first { it.type == List::class.java }
        listField.isAccessible = true
        assertEquals(listOf("a", "b"), listField.get(s1))
        assertEquals(listOf("c"), listField.get(FakeState(listOf("c"), 0)))

        // 缓存被 FakeStateAlt 占用后换回 FakeState：重新解析是**正确**行为
        // （缓存按类切换，只存最后一个类）；新解析的字段表内容必须一致。
        // 注意不能断言同一实例：Field 句柄本身按等值判等（identity），
        // 重新解析得到的是新的 Field 对象。
        val fields4 = TrackWatcher.queueStateFields(FakeState(listOf("d"), 1))
        assertEquals(fields1.map { it.name }, fields4.map { it.name }, "换回同类后重新解析，字段表内容一致")
        // 与生产 readFromQueueState 相同的使用方式：逐字段 setAccessible 后读值
        val listField4 = fields4.first { it.type == List::class.java }
        listField4.isAccessible = true
        assertEquals(listOf("d"), listField4.get(FakeState(listOf("d"), 1)))
    }
}
