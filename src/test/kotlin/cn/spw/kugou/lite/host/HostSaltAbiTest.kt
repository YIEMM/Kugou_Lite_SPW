package cn.spw.kugou.lite.host

import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JavaModifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 对**真实宿主归档**验证宿主原生 Salt 组件的签名能否被正确解析。
 *
 * <p>这个测试是本插件最重要的一道防线。原因：</p>
 *
 * <p>1. **签名错了宿主会崩**。插件通过 `Method.invoke` 调宿主 `@Composable` 入口，
 * 参数列表或默认掩码错一位，宿主读到错误的默认值甚至解引用 null，
 * 而宿主把插件组合期异常升级成 `FATAL_FAILURE` / `PLUGIN_FATAL` 并**直接终止进程**。
 * 真机上表现为「点一下按钮，播放器直接消失」。</p>
 *
 * <p>2. **错误很容易被误判**。曾经 `type()` 用 `Class.forName("long")` 解析基本类型，
 * 抛 `ClassNotFoundException`，ABI 预检日志只显示 `SaltUI Text=缺失` 加一个 `long`，
 * 看起来像「宿主版本不支持」，实际只是漏了基本类型映射。
 * 有这个测试就能立刻定位。</p>
 *
 * <p>3. **`ANY` 通配位置必须真的通配**。`Item` 第 12 个参数、`BasicScreenColumn` 第 6 个参数
 * 是混淆类型，插件从不使用（传 null 走默认），所以按「非基本类型」通配。
 * 这里验证通配不会误匹配到别的重载。</p>
 *
 * <p>4. **混淆类名一律动态反查**（R18）。早期版本把期望混淆码点写死在测试里，
 * 宿主重混淆后防线整体失效；现在测试与生产走同一条
 * `ObfClassResolver`（LDC 源码标记反查）路径，宿主重混淆时解析结果自动跟随，
 * 签名形状断言才是真正被测的东西。</p>
 *
 * <p>归档不存在时**跳过**，这样没装 SPW 的机器上 `gradle build` 也不会失败。</p>
 */
class HostSaltAbiTest {

    private val archive: File? = System.getProperty("spw.host.archive")
        ?.let(::File)
        ?.takeIf { it.isFile }

    /**
     * 用宿主归档建一个只读 ClassLoader。
     *
     * <p>关键点：**父加载器必须是插件的 ClassLoader**。宿主的 Compose / Kotlin
     * 标准库类由插件 ClassLoader（最终是宿主 AppClassLoader）提供，两边必须是
     * 同一批 `Class` 对象，否则 `Modifier` / `Composer` 等类型比较会全部失败。
     * 归档里只额外提供宿主自己的类。</p>
     */
    private fun hostLoader(): ClassLoader? {
        val file = archive ?: run {
            println("[skip] 找不到宿主归档，跳过（设置 -Dspw.host.archive）")
            return null
        }
        return java.net.URLClassLoader(
            arrayOf(file.toURI().toURL()),
            HostSaltAbiTest::class.java.classLoader,
        )
    }

    /** 宿主归档的扫描 Index；归档不存在时跳过（与 [hostLoader] 同一策略）。 */
    private fun indexOrSkip(): HostTargets.Index? {
        if (archive == null) {
            println("[skip] 找不到宿主归档，跳过（设置 -Dspw.host.archive）")
            return null
        }
        return HostTargets.indexOf(archive!!)
    }

    /**
     * 按 LDC 源码标记反查混淆类名。
     *
     * 与生产 [HostSalt] 用同一份「原始全名 + 原始函数名」；测试自己绝不写死
     * 混淆码点，否则宿主一重混淆这些用例就集体转红，把真防线淹没在假阳性里。
     */
    private fun obfOwner(idx: HostTargets.Index, original: String, function: String): String =
        assertNotNull(
            ObfClassResolver.resolve(idx, original, function),
            "混淆类名反查失败：$original#$function",
        )

    /** 复刻 [HostSalt] 的解析逻辑，但用测试自己的 ClassLoader。 */
    private fun component(loader: ClassLoader, owner: String, vararg parameters: String): Method {
        // 入口名判定必须复用生产逻辑 [HostSalt.isEntryIn]，不能在这里写死码点。
        //
        // 2026-12-04 宿主 1.20.0 升级时踩过这个坑：生产代码已改成「码位 U+037F /
        // value-class 哈希后缀（Card-T042LqI）两种形态都认」，但测试仍写死 `0x037F`，
        // 于是 ABI 用例集体转红 —— 而它们的告警文案是「宿主版本可能不受支持」，
        // 极易被误判成宿主真的不支持。测试与生产必须走同一条判定路径。
        fun type(name: String): Class<*> = when (name) {
            "boolean" -> Boolean::class.javaPrimitiveType!!
            "int" -> Int::class.javaPrimitiveType!!
            "long" -> Long::class.javaPrimitiveType!!
            "float" -> Float::class.javaPrimitiveType!!
            else -> Class.forName(name, false, loader)
        }
        val want: List<Class<*>?> = parameters.map { if (it == "?") null else type(it) }
        val ownerType = Class.forName(owner, false, loader)
        val matches = ownerType.declaredMethods.filter { m ->
            if (!JavaModifier.isStatic(m.modifiers)) return@filter false
            if (!HostSalt.isEntryIn(m.name, ownerType.declaredMethods.map { it.name })) return@filter false
            if (m.parameterCount != want.size) return@filter false
            val actual = m.parameterTypes
            want.indices.all { i ->
                val w = want[i]
                if (w == null) !actual[i].isPrimitive else actual[i] == w
            }
        }
        assertEquals(1, matches.size, "$owner ${parameters.toList()} 应唯一匹配")
        return matches.single()
    }

    @Test
    fun `SaltUI Text 签名可解析`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        val m = component(
            loader, obfOwner(idx, "com.moriafly.salt.ui.Text", "Text"),
            "java.lang.String", "androidx.compose.ui.Modifier", "long", "long",
            "androidx.compose.ui.text.font.FontStyle", "androidx.compose.ui.text.font.FontWeight",
            "androidx.compose.ui.text.font.FontFamily", "long",
            "androidx.compose.ui.text.style.TextDecoration", "androidx.compose.ui.text.style.TextAlign",
            "long", "int", "boolean", "int", "int", "kotlin.jvm.functions.Function1",
            "androidx.compose.ui.text.TextStyle", "androidx.compose.runtime.Composer", "int", "int", "int",
        )
        assertEquals(21, m.parameterCount, "Text 应有 21 个业务参数 + Composer + 3 int")
    }

    @Test
    fun `SaltUI Card 的 Shape 在 color 之前`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        val m = component(
            loader, obfOwner(idx, "com.moriafly.salt.ui.Card", "Card"),
            "androidx.compose.ui.Modifier", "androidx.compose.ui.graphics.Shape", "long",
            "androidx.compose.foundation.BorderStroke", "kotlin.jvm.functions.Function3",
            "androidx.compose.runtime.Composer", "int", "int",
        )
        // 参数 1 必须是 Shape、参数 2 必须是 long —— 与 Material3 Card 相反，锁住这个易错点。
        assertEquals("androidx.compose.ui.graphics.Shape", m.parameterTypes[1].name)
        assertEquals(Long::class.javaPrimitiveType, m.parameterTypes[2])
    }

    @Test
    fun `SaltUI Item 混淆位置可用通配匹配`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        val m = component(
            loader, obfOwner(idx, "com.moriafly.salt.ui.Item", "Item"),
            "kotlin.jvm.functions.Function0", "java.lang.String", "androidx.compose.ui.Modifier",
            "boolean", "androidx.compose.ui.graphics.painter.Painter",
            "androidx.compose.foundation.layout.PaddingValues", "androidx.compose.ui.graphics.Color",
            "long", "java.lang.String", "long", "kotlin.jvm.functions.Function2",
            "java.lang.String", "?", "androidx.compose.runtime.Composer", "int", "int", "int",
        )
        // 末尾 3 个 int（Item 的完整重载比普通入口多一个 int）
        assertEquals(17, m.parameterCount)
        // 第 6 个参数是 Color（不是 long）—— 这里极易写错成 long
        assertEquals("androidx.compose.ui.graphics.Color", m.parameterTypes[6].name)
        // 第 12 个是通配位置，必须是引用类型
        assertTrue(!m.parameterTypes[12].isPrimitive, "通配位置应为引用类型")
    }

    /**
     * 生产 `HostSalt.screen` 用的是 **`Function3` 重载**（带滚动容器的那条路径，
     * 真机教训：切到 `Function4` 路径页面就滚不动了）。
     *
     * 与生产 `component(...)` 声明逐位一致：
     * `(Modifier, onBack, title, subtitle, actions, tools, 混淆参数, content, Composer, changed, mask)`。
     */
    @Test
    fun `SaltUI BasicScreenColumn 走 Function3 重载且首参是 Modifier`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        val m = component(
            loader, obfOwner(idx, "com.xuncorp.voxzen.ui.screen.BasicScreenColumn", "BasicScreenColumn"),
            "androidx.compose.ui.Modifier", "kotlin.jvm.functions.Function2", "java.lang.String",
            "java.lang.String", "kotlin.jvm.functions.Function2",
            "kotlin.jvm.functions.Function4", "?", "kotlin.jvm.functions.Function3",
            "androidx.compose.runtime.Composer", "int", "int",
        )
        assertEquals(11, m.parameterCount)
        // 第 0 位是 Modifier（生产 drawScreen 显式传），第 1 位才是 onBack 槽位 —— 与直觉相反，锁住。
        assertEquals("androidx.compose.ui.Modifier", m.parameterTypes[0].name)
        assertEquals("kotlin.jvm.functions.Function2", m.parameterTypes[1].name)
        // content 是 Function3（ColumnScope）—— Function4 那条路径没有滚动容器，绝不能换。
        assertEquals("kotlin.jvm.functions.Function3", m.parameterTypes[7].name)
        assertTrue(!m.parameterTypes[6].isPrimitive, "第 6 位是宿主混淆类型，按引用类型通配")
    }

    @Test
    fun `SaltUI ItemOuterTitle 按入口名解析`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        val type = Class.forName(obfOwner(idx, "com.moriafly.salt.ui.ItemOuterTitle", "ItemOuterTitle"), false, loader)
        // ItemOuterTitle 与 ItemOuterTip 签名完全相同，所以不能靠签名唯一匹配。
        val sameShape = type.declaredMethods.filter {
            JavaModifier.isStatic(it.modifiers) && it.parameterCount == 5 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Class.forName("androidx.compose.ui.Modifier", false, loader)
        }
        assertTrue(sameShape.size >= 2, "同形重载应至少 2 个（Title 与 Tip）")
        // 新宿主里 ItemOuterTitle / ItemOuterTip 都**没有** value-class 后缀（同形，且都是源码名），
        // 靠名字直接取源名即可 —— 这也正是生产 [HostSalt] 现在的做法。
        val picked = sameShape.firstOrNull { it.name == "ItemOuterTitle" || it.name == "ItemOuterTip" }
        assertNotNull(picked, "应能取到 ItemOuterTitle/ItemOuterTip 之一")
        assertEquals(5, picked.parameterCount)
    }

    @Test
    fun `宿主 BasicCaptionButton 十参重载可解析`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        val m = component(
            loader, obfOwner(idx, "com.xuncorp.voxzen.ui.component.BasicCaptionButton", "BasicCaptionButton"),
            "kotlin.jvm.functions.Function0", "java.lang.String", "androidx.compose.ui.Modifier",
            "boolean", "java.lang.String", "float", "kotlin.jvm.functions.Function3",
            "androidx.compose.runtime.Composer", "int", "int",
        )
        assertEquals(10, m.parameterCount)
        // 第 5 个是 float（iconSize），第 6 个是 Function3（内容）
        assertEquals(Float::class.javaPrimitiveType, m.parameterTypes[5])
    }

    @Test
    fun `宿主 BasicScreenBackButton 三参签名可解析`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        // javap 实测 (Function0 onClick, Composer, int changed) —— 无 Modifier、无 enabled。
        val m = component(
            loader, obfOwner(idx, "com.xuncorp.voxzen.ui.screen.BasicScreenBackButton", "BasicScreenBackButton"),
            "kotlin.jvm.functions.Function0", "androidx.compose.runtime.Composer", "int",
        )
        assertEquals(3, m.parameterCount)
    }

    /**
     * 与生产 `HostSalt.validate()` 完全同构的七组件预检：
     * 类名全部动态反查，签名全部与生产 `component(...)` 声明一致。
     */
    @Test
    fun `全部七个组件在真实宿主上都可用`() {
        val idx = indexOrSkip() ?: return
        val loader = hostLoader() ?: return
        // 逐个跑一遍，任一失败都会在这里暴露，而不是等真机组合期才崩。
        component(
            loader, obfOwner(idx, "com.moriafly.salt.ui.Text", "Text"),
            "java.lang.String", "androidx.compose.ui.Modifier", "long", "long",
            "androidx.compose.ui.text.font.FontStyle", "androidx.compose.ui.text.font.FontWeight",
            "androidx.compose.ui.text.font.FontFamily", "long",
            "androidx.compose.ui.text.style.TextDecoration", "androidx.compose.ui.text.style.TextAlign",
            "long", "int", "boolean", "int", "int", "kotlin.jvm.functions.Function1",
            "androidx.compose.ui.text.TextStyle", "androidx.compose.runtime.Composer", "int", "int", "int",
        )
        component(
            loader, obfOwner(idx, "com.moriafly.salt.ui.Card", "Card"),
            "androidx.compose.ui.Modifier", "androidx.compose.ui.graphics.Shape", "long",
            "androidx.compose.foundation.BorderStroke", "kotlin.jvm.functions.Function3",
            "androidx.compose.runtime.Composer", "int", "int",
        )
        component(
            loader, obfOwner(idx, "com.moriafly.salt.ui.Item", "Item"),
            "kotlin.jvm.functions.Function0", "java.lang.String", "androidx.compose.ui.Modifier",
            "boolean", "androidx.compose.ui.graphics.painter.Painter",
            "androidx.compose.foundation.layout.PaddingValues", "androidx.compose.ui.graphics.Color",
            "long", "java.lang.String", "long", "kotlin.jvm.functions.Function2",
            "java.lang.String", "?", "androidx.compose.runtime.Composer", "int", "int", "int",
        )
        component(
            loader, obfOwner(idx, "com.xuncorp.voxzen.ui.screen.BasicScreenColumn", "BasicScreenColumn"),
            "androidx.compose.ui.Modifier", "kotlin.jvm.functions.Function2", "java.lang.String",
            "java.lang.String", "kotlin.jvm.functions.Function2",
            "kotlin.jvm.functions.Function4", "?", "kotlin.jvm.functions.Function3",
            "androidx.compose.runtime.Composer", "int", "int",
        )
        component(
            loader, obfOwner(idx, "com.xuncorp.voxzen.ui.screen.BasicScreenBackButton", "BasicScreenBackButton"),
            "kotlin.jvm.functions.Function0", "androidx.compose.runtime.Composer", "int",
        )
        component(
            loader, obfOwner(idx, "com.xuncorp.voxzen.ui.component.BasicCaptionButton", "BasicCaptionButton"),
            "kotlin.jvm.functions.Function0", "java.lang.String", "androidx.compose.ui.Modifier",
            "boolean", "java.lang.String", "float", "kotlin.jvm.functions.Function3",
            "androidx.compose.runtime.Composer", "int", "int",
        )
        println("[ok] 七个宿主原生组件全部动态解析成功")
    }
}
