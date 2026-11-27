package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.net.URLClassLoader
import java.lang.reflect.Modifier as JavaModifier
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 侧栏混淆类名「动态反查」的契约测试（R18）——**不依赖真实宿主归档**。
 *
 * 真实归档上的解析由 SidebarAbiTest 覆盖；这里用 ASM 生成的迷你宿主（类名刻意取
 * 与真实宿主无关的码点）验证反查策略本身：宿主把侧栏类重命名成任何名字，
 * SidebarHost 都必须能从「LDC 源码标记 + 调用点 Methodref」自举出全部目标。
 * 写死混淆码点的旧实现在这个测试上必然失败（fixture 里根本没有那些类）。
 *
 * fixture 与真实宿主的对应关系（1.19.3 归档实证）：
 * - `Sidebar (Sidebar.kt:88)` 标记在 1 条声明里 → SidebarKt 类名；
 * - `SidebarRouteItem (Sidebar.kt:176)` 标记的声明描述符第 0 参 → 条目包装类（自举）；
 * - `SidebarItemLayout (SidebarItemLayout.kt:291)` 标记 → SidebarItemLayoutKt 类名；
 * - 逐行入口在归档内的唯一嵌套调用方 → 逐行 lambda 类名（Methodref 证据）。
 *
 * Index 由测试手工构造（等价于 HostTargets 扫描 fixture 会得到的结果）；
 * HostTargets 自身的扫描逻辑由 HostTargetsTest 对真实归档覆盖。
 */
class SidebarResolutionContractTest {

    private fun cp(code: Int): String = code.toChar().toString()

    /** fixture 的混淆名刻意避开真实宿主的全部已知码点与写死常量。 */
    private val FAKE_SIDEBAR = "androidx.compose.ui." + cp(0x24B6)
    private val FAKE_LAMBDA = FAKE_SIDEBAR + "$" + cp(0x24B7)
    private val FAKE_ROUTE_ITEM = "androidx.compose.ui." + cp(0x24B8) + "$" + cp(0x24B9)
    private val FAKE_ROW = "androidx.compose.ui." + cp(0x24BA)

    /** 宿主顶层 @Composable 的统一入口名（与生产 SidebarHost.ENTRY 同一约定）。 */
    private val ENTRY = cp(0x037F)

    private val SCREEN_ROUTE = "com.xuncorp.voxzen.ui.navigation.ScreenRoute"
    private val COMPOSER = "androidx/compose/runtime/Composer"

    private val ROW_ENTRY_DESC = "(L" + FAKE_ROUTE_ITEM.replace('.', '/') + ";L" + COMPOSER + ";I)V"

    private val ROW_DESC =
        "(Ljava/lang/String;ZLandroidx/compose/ui/Modifier;ZLandroidx/compose/ui/Modifier;" +
            "Landroidx/compose/ui/graphics/Color;Ljava/lang/Object;Lkotlin/jvm/functions/Function3;" +
            "L" + COMPOSER + ";II)V"

    // ------------------------------------------------------------------
    // fixture 生成
    // ------------------------------------------------------------------

    private fun classBytes(internalName: String, block: (ClassWriter) -> Unit): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        cw.visit(
            Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER,
            internalName, null, "java/lang/Object", null,
        )
        block(cw)
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun write(dir: File, internalName: String, bytes: ByteArray) {
        val f = File(dir, internalName + ".class")
        f.parentFile.mkdirs()
        f.writeBytes(bytes)
    }

    /** 生成四个 fixture 类，返回可加载它们的目录。 */
    private fun fixtureClasses(dir: File): File {
        val sidebar = FAKE_SIDEBAR.replace('.', '/')
        val lambda = FAKE_LAMBDA.replace('.', '/')
        val routeItem = FAKE_ROUTE_ITEM.replace('.', '/')
        val row = FAKE_ROW.replace('.', '/')

        // SidebarKt 替身：两个入口方法，分别带 Sidebar 与 SidebarRouteItem 源码标记
        write(dir, sidebar, classBytes(sidebar) { cw ->
            cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, ENTRY, ROW_ENTRY_DESC, null, null).apply {
                visitLdcInsn("com.xuncorp.voxzen.ui.main.sidebar.SidebarRouteItem (Sidebar.kt:176)")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, ENTRY, "(L" + COMPOSER + ";I)V", null, null).apply {
                visitLdcInsn("com.xuncorp.voxzen.ui.main.sidebar.Sidebar (Sidebar.kt:88)")
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        })

        // 条目包装类替身：ScreenRoute getter（生产按返回类型定位，不看方法名）
        write(dir, routeItem, classBytes(routeItem) { cw ->
            cw.visitMethod(Opcodes.ACC_PUBLIC, "getRoute", "()L" + SCREEN_ROUTE.replace('.', '/') + ";", null, null).apply {
                visitInsn(Opcodes.ACONST_NULL)
                visitInsn(Opcodes.ARETURN)
                visitMaxs(1, 0)
                visitEnd()
            }
        })

        // ScreenRoute 替身：条目包装类的方法描述符引用了它，JVM 验证期就要能解析
        // （真实宿主里这个密封类不参与混淆、由宿主加载；fixture 里同理由 fixture 加载器提供）。
        write(dir, SCREEN_ROUTE.replace('.', '/'), classBytes(SCREEN_ROUTE.replace('.', '/')) { })

        // SidebarItemLayoutKt 替身：11 参行渲染器（签名与生产 isRowRenderer 判定一致）
        write(dir, row, classBytes(row) { cw ->
            cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, ENTRY, ROW_DESC, null, null).apply {
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 11)
                visitEnd()
            }
        })

        // 逐行 lambda 替身：INVOKESTATIC 调逐行入口（调用点 Methodref 证据）
        write(dir, lambda, classBytes(lambda) { cw ->
            cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "invoke", "(Ljava/lang/Object;IL" + COMPOSER + ";I)V", null, null).apply {
                visitInsn(Opcodes.ACONST_NULL)
                visitInsn(Opcodes.ACONST_NULL)
                visitInsn(Opcodes.ACONST_NULL)
                visitMethodInsn(Opcodes.INVOKESTATIC, sidebar, ENTRY, ROW_ENTRY_DESC, false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(3, 4)
                visitEnd()
            }
        })
        return dir
    }

    /** 手工构造 Index：与 HostTargets 扫描该 fixture 会得到的结果一致。 */
    private fun fixtureIndex(): HostTargets.Index {
        val decls = listOf(
            HostTargets.Decl(
                obfClass = FAKE_SIDEBAR, obfMethod = ENTRY, descriptor = ROW_ENTRY_DESC,
                original = "com.xuncorp.voxzen.ui.main.sidebar.SidebarRouteItem",
                source = "Sidebar.kt", line = 176,
            ),
            HostTargets.Decl(
                obfClass = FAKE_SIDEBAR, obfMethod = ENTRY, descriptor = "(L" + COMPOSER + ";I)V",
                original = "com.xuncorp.voxzen.ui.main.sidebar.Sidebar",
                source = "Sidebar.kt", line = 88,
            ),
            HostTargets.Decl(
                obfClass = FAKE_ROW, obfMethod = ENTRY, descriptor = ROW_DESC,
                original = "com.xuncorp.voxzen.ui.main.sidebar.SidebarItemLayout",
                source = "SidebarItemLayout.kt", line = 291,
            ),
        )
        val calls = listOf(
            HostTargets.CallRecord(
                calleeOwner = FAKE_SIDEBAR, calleeMethod = ENTRY,
                calleeDesc = ROW_ENTRY_DESC, callerClass = FAKE_LAMBDA,
            ),
        )
        return HostTargets.Index(File("fixture"), decls, calls)
    }

    /** 父加载器是测试类路径：Compose/Composer 等类型两边必须是同一批 Class 对象。 */
    private fun fixtureLoader(dir: File): ClassLoader =
        URLClassLoader(arrayOf(dir.toURI().toURL()), SidebarResolutionContractTest::class.java.classLoader)

    // ------------------------------------------------------------------
    // R18：混淆类名全部动态自举
    // ------------------------------------------------------------------

    @Test
    fun `侧栏五个混淆目标在重命名后的宿主上仍可全部自举`(@TempDir dir: File) {
        val loader = fixtureLoader(fixtureClasses(dir))
        val abi = SidebarHost.resolveUncached(loader, fixtureIndex())

        assertNotNull(abi, "动态反查失败：" + SidebarHost.lastError)
        assertEquals(FAKE_SIDEBAR, abi.sidebarClass, "SidebarKt 应由源码标记反查")
        assertEquals(FAKE_LAMBDA, abi.itemLambdaClass, "逐行 lambda 应由调用点反查")
        assertEquals(FAKE_ROUTE_ITEM, abi.routeItemClass, "条目包装类应由声明描述符自举")
        assertEquals(FAKE_ROW, abi.rowMethod.declaringClass.name, "行渲染器类应由源码标记反查")
        assertEquals(ENTRY, abi.entryName, "入口名约定不变")
        assertEquals(SCREEN_ROUTE, abi.routeGetter.returnType.name, "ScreenRoute getter 按返回类型定位")
        assertEquals(11, abi.rowMethod.parameterCount, "行渲染器 11 参形状不变")
        assertEquals(String::class.java, abi.rowMethod.parameterTypes[0], "第 0 位是标题")
        assertTrue(JavaModifier.isStatic(abi.rowMethod.modifiers), "行渲染器是静态 @Composable")
    }

    // ------------------------------------------------------------------
    // R22：解析失败必须降级为 null，绝不把异常抛给安装层
    // ------------------------------------------------------------------

    @Test
    fun `宿主类不可见时返回 null 并记录原因而不是抛异常`(@TempDir dir: File) {
        // 仅 bootstrap 的加载器：看不到任何宿主类（模拟宿主重混淆后对不上号）
        val blind = URLClassLoader(emptyArray(), null)
        val abi = SidebarHost.resolveUncached(blind, fixtureIndex())

        assertNull(abi, "解析失败必须降级为 null，绝不能抛给安装层")
        assertNotNull(SidebarHost.lastError, "失败必须留下诊断信息")
    }

    @Test
    fun `原始声明缺失时同样降级为 null`(@TempDir dir: File) {
        val loader = fixtureLoader(fixtureClasses(dir))
        val emptyIdx = HostTargets.Index(File("empty-fixture"), emptyList(), emptyList())
        val abi = SidebarHost.resolveUncached(loader, emptyIdx)

        assertNull(abi)
        assertNotNull(SidebarHost.lastError, "失败必须留下诊断信息")
        assertTrue(
            SidebarHost.lastError!!.contains("com.xuncorp.voxzen.ui.main.sidebar.Sidebar"),
            "诊断信息应能定位到缺失的原始名，实际：${SidebarHost.lastError}",
        )
    }
}
