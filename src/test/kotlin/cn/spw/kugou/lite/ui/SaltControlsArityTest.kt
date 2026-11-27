package cn.spw.kugou.lite.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [SaltControls] 组件的 JVM 形状守护（ComposableArityTest 同款思路）。
 *
 * <p>SaltControls 全部**自绘**（Row/Box 基元），不透传任何 lambda 给宿主混淆组件，
 * 所以不存在 SaltUi 那种「宿主 Method.invoke 元数错配 → PLUGIN_FATAL」的直接路径。
 * 这里守护的是**反面**：一旦有人把行组件的 trailing/onClick 槽位改成
 * `BoxScope.()/ColumnScope.()` 接收者风格（模仿 SaltUi 的宿主对齐写法），
 * 却没有对应宿主组件消化它，形状守护先红，避免把错配的 FunctionN
 * 传染到下一层。同时锁死「开关是纯 (Boolean)->Unit 回调」——防止有人往
 * SaltSwitch 里塞 @Composable 槽位（自绘组件不需要，也是混淆组件引用的苗头）。</p>
 *
 * <p>Compose 编译器会在参数尾部追加 Composer/int（数量随编译器启发式变化），
 * 所以按「类型集合包含/不包含」断言，不按精确参数个数。</p>
 */
class SaltControlsArityTest {

    /** `SaltControls.kt` 的顶层函数编译到这个类。 */
    private val cls: Class<*> = Class.forName("cn.spw.kugou.lite.ui.SaltControlsKt")

    /**
     * 取指定名字的完整参数版本（默认参数会生成 `$default` 合成方法，
     * 名字不同不会被 exact 匹配命中；同名只取参数最多的一条）。
     */
    private fun method(name: String): java.lang.reflect.Method =
        cls.declaredMethods
            .filter { it.name == name }
            .maxByOrNull { it.parameterCount }
            .also { assertNotNull(it, "$name 应存在") }!!

    /** 参数类型名列表。 */
    private fun types(m: java.lang.reflect.Method): List<String> = m.parameterTypes.map { it.name }

    private fun hasFunctionN(types: List<String>, n: Int): Boolean =
        types.contains("kotlin.jvm.functions.Function$n")

    @Test
    fun `SaltSettingRow 只有普通回调与无接收者槽位`() {
        val t = types(method("SaltSettingRow"))
        assertTrue(hasFunctionN(t, 0), "onClick 必须是普通 Function0 回调")
        assertTrue(hasFunctionN(t, 2), "trailing 必须是无接收者 @Composable () -> Unit（Function2）")
        assertFalse(
            hasFunctionN(t, 3) || hasFunctionN(t, 4),
            "行组件不应有 BoxScope/ColumnScope 接收者槽位；出现 Function3/4 说明声明抄错了 SaltUi 的宿主对齐写法",
        )
    }

    @Test
    fun `SaltSwitch 是纯布尔回调不携带 composable 槽位`() {
        val t = types(method("SaltSwitch"))
        assertTrue(hasFunctionN(t, 1), "onCheckedChange 必须是 (Boolean)->Unit = Function1")
        assertFalse(
            hasFunctionN(t, 2) || hasFunctionN(t, 3) || hasFunctionN(t, 4),
            "自绘开关不需要任何 composable 槽位；出现 Function2+ 意味着开始引用宿主组件或塞内容槽",
        )
    }

    @Test
    fun `SaltSwitchRow 只暴露布尔回调`() {
        val t = types(method("SaltSwitchRow"))
        assertTrue(hasFunctionN(t, 1), "onCheckedChange 必须是 (Boolean)->Unit = Function1")
        assertFalse(
            hasFunctionN(t, 2) || hasFunctionN(t, 3) || hasFunctionN(t, 4),
            "开关行内部自组合 SaltSwitch，不应向外暴露 composable 槽位",
        )
    }
}
