package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 缓冲胶囊「与宿主迷你播放器共用玻璃」的反查契约（2026-12-05）—— 不依赖真实宿主归档。
 *
 * fixture 照宿主 1.20.0 归档的编译产物形状手工生成（类名、方法名刻意与真实码点无关）：
 * - 播放栏类读 Local（Kotlin 的 `val x = LocalX.current`）：`invokestatic 取某个 Local` →
 *   `checkcast CompositionLocal` → `astore` → `aload composer; aload 该局部变量` →
 *   `Composer.consume` → `checkcast 强转成持有者`；
 * - 持有者（宿主 `MiniPlayerGlassState`）的来源取值器：`aload_0; getfield; areturn`。
 *
 * 真实归档上的解析由最后一个用例覆盖（归档不存在时跳过）。
 */
class MiniPlayerGlassTest {

    private companion object {
        // 反查规则按这些真实类型名写，fixture 也必须用它们
        const val GLASS = "com/moriafly/salt/ui/material/GlassSource"
        const val PROVIDABLE_TYPE = "Landroidx/compose/runtime/ProvidableCompositionLocal;"
        const val PROVIDABLE_GETTER = "()$PROVIDABLE_TYPE"
        const val LOCAL = "androidx/compose/runtime/CompositionLocal"
        const val COMPOSER = "androidx/compose/runtime/Composer"
        const val CONSUME = "(Landroidx/compose/runtime/CompositionLocal;)Ljava/lang/Object;"
        const val F0 = "Lkotlin/jvm/functions/Function0;"

        // fixture 类：假的播放栏、假的 MiniPlayerGlassKt / MiniPlayerGlassState、播放栏还读的别的 Local
        const val CONSUMER = "host/MiniPlayer"
        const val KT = "host/MiniPlayerGlassKt"
        const val HOLDER = "host/MiniPlayerGlassState"
        const val OTHER = "host/PlayerSheetState"
        const val OTHER_HOLDER = "host/OtherHolder"

        val PATH = MiniPlayerGlass.Path("host.MiniPlayerGlassKt", "getState", "host.MiniPlayerGlassState", "getSource")
    }

    // ------------------------------------------------------------------
    // fixture 生成
    // ------------------------------------------------------------------

    private fun classBytes(
        internalName: String,
        interfaces: Array<String>? = null,
        block: (ClassWriter) -> Unit,
    ): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", interfaces)
        block(cw)
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun method(cw: ClassWriter, access: Int, name: String, desc: String, body: MethodVisitor.() -> Unit) {
        cw.visitMethod(access, name, desc, null, null).apply {
            body()
            visitMaxs(0, 0)
            visitEnd()
        }
    }

    /** 一次 Local 读取：取哪个 Local、之后被强转成什么。 */
    private data class Read(val owner: String, val getter: String, val castTo: String)

    private val stateRead = Read(KT, "getState", HOLDER)
    private val sheetRead = Read("host/OtherKt", "getSheet", OTHER)

    /** 照宿主编译产物的形状写一次读取。 */
    private fun MethodVisitor.read(r: Read, slot: Int) {
        visitMethodInsn(Opcodes.INVOKESTATIC, r.owner, r.getter, PROVIDABLE_GETTER, false)
        visitTypeInsn(Opcodes.CHECKCAST, LOCAL)
        visitVarInsn(Opcodes.ASTORE, slot)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitVarInsn(Opcodes.ALOAD, slot)
        visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "consume", CONSUME, true)
        visitTypeInsn(Opcodes.CHECKCAST, r.castTo)
        visitVarInsn(Opcodes.ASTORE, slot)
    }

    /** 假的播放栏类：`content(Composer, int)` 里逐条读 Local。 */
    private fun consumer(vararg reads: Read): ByteArray = classBytes(CONSUMER) { cw ->
        method(cw, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "content", "(L$COMPOSER;I)V") {
            reads.forEachIndexed { i, r -> read(r, 2 + i) }
            visitInsn(Opcodes.RETURN)
        }
    }

    /** 假的播放栏类，方法体由调用方逐条写（测各种「不算读取」的形状；不会真的被加载）。 */
    private fun consumerWith(body: MethodVisitor.() -> Unit): ByteArray = classBytes(CONSUMER) { cw ->
        method(cw, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "content", "(L$COMPOSER;I)V") {
            body()
            visitInsn(Opcodes.RETURN)
        }
    }

    /** 一次读取的前半段：取 Local、强转成 CompositionLocal、存进 [slot]。 */
    private fun MethodVisitor.takeLocal(r: Read, slot: Int) {
        visitMethodInsn(Opcodes.INVOKESTATIC, r.owner, r.getter, PROVIDABLE_GETTER, false)
        visitTypeInsn(Opcodes.CHECKCAST, LOCAL)
        visitVarInsn(Opcodes.ASTORE, slot)
    }

    private fun MethodVisitor.consume() {
        visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "consume", CONSUME, true)
    }

    private fun MethodVisitor.pureGetter(internalName: String, type: String) {
        visitVarInsn(Opcodes.ALOAD, 0)
        visitFieldInsn(Opcodes.GETFIELD, internalName, "source", "L$type;")
        visitInsn(Opcodes.ARETURN)
    }

    /** 假的持有者：一个字段加取值器。[shape] 决定取值器长什么样。 */
    private fun holder(
        internalName: String = HOLDER,
        shape: String = "pure",
        type: String = GLASS,
    ): ByteArray = classBytes(internalName) { cw ->
        cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "source", "L$type;", null, null).visitEnd()
        when (shape) {
            "pure" -> method(cw, Opcodes.ACC_PUBLIC, "getSource", "()L$type;") { pureGetter(internalName, type) }
            "pure2" -> {
                method(cw, Opcodes.ACC_PUBLIC, "getSource", "()L$type;") { pureGetter(internalName, type) }
                method(cw, Opcodes.ACC_PUBLIC, "getSource2", "()L$type;") { pureGetter(internalName, type) }
            }
            "extra" -> method(cw, Opcodes.ACC_PUBLIC, "getSource", "()L$type;") {
                visitVarInsn(Opcodes.ALOAD, 0)
                visitInsn(Opcodes.NOP)
                visitFieldInsn(Opcodes.GETFIELD, internalName, "source", "L$type;")
                visitInsn(Opcodes.ARETURN)
            }
            "static" -> method(cw, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "getSource", "()L$type;") {
                visitInsn(Opcodes.ACONST_NULL)
                visitInsn(Opcodes.ARETURN)
            }
            // 静态方法长成「读自己的字段」是不合法的字节码（不会被加载），这里只为锁住「排除静态」这条规则
            "staticPure" -> method(cw, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "getSource", "()L$type;") {
                pureGetter(internalName, type)
            }
            "otherType" -> method(cw, Opcodes.ACC_PUBLIC, "getSource", "()Ljava/lang/String;") {
                visitVarInsn(Opcodes.ALOAD, 0)
                visitInsn(Opcodes.ACONST_NULL)
                visitInsn(Opcodes.RETURN)
            }
            else -> error("unknown shape $shape")
        }
    }

    private fun write(dir: File, internalName: String, bytes: ByteArray) {
        val f = File(dir, "$internalName.class")
        f.parentFile.mkdirs()
        f.writeBytes(bytes)
    }

    /** Function0 替身：`invoke()` 返回 null，或抛 IllegalStateException（宿主 LocalMiniPlayerGlassSource 的默认工厂就是这种）。 */
    private fun fn0(internalName: String, throws: Boolean) =
        classBytes(internalName, arrayOf("kotlin/jvm/functions/Function0")) { cw ->
            method(cw, Opcodes.ACC_PUBLIC, "<init>", "()V") {
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
            }
            method(cw, Opcodes.ACC_PUBLIC, "invoke", "()Ljava/lang/Object;") {
                if (throws) {
                    visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException")
                    visitInsn(Opcodes.DUP)
                    visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false)
                    visitInsn(Opcodes.ATHROW)
            } else {
                visitInsn(Opcodes.ACONST_NULL)
                visitInsn(Opcodes.ARETURN)
            }
            }
        }

    /** 可加载的假 MiniPlayerGlassKt：静态 getter + `<clinit>` 里 `staticCompositionLocalOf(默认工厂)`。 */
    private fun ktBytes(fn: String) = classBytes(KT) { cw ->
        cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "LOCAL", PROVIDABLE_TYPE, null, null).visitEnd()
        method(cw, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "getState", PROVIDABLE_GETTER) {
            visitFieldInsn(Opcodes.GETSTATIC, KT, "LOCAL", PROVIDABLE_TYPE)
            visitInsn(Opcodes.ARETURN)
        }
        method(cw, Opcodes.ACC_STATIC, "<clinit>", "()V") {
            visitTypeInsn(Opcodes.NEW, fn)
            visitInsn(Opcodes.DUP)
            visitMethodInsn(Opcodes.INVOKESPECIAL, fn, "<init>", "()V", false)
            visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "androidx/compose/runtime/CompositionLocalKt",
                "staticCompositionLocalOf",
                "($F0)$PROVIDABLE_TYPE",
                false,
            )
            visitFieldInsn(Opcodes.PUTSTATIC, KT, "LOCAL", PROVIDABLE_TYPE)
            visitInsn(Opcodes.RETURN)
        }
    }

    /** 可加载的假持有者：构造时传入来源，取值器原样返回（类型由调用方给）。 */
    private fun bindHolder(internalName: String, type: String) = classBytes(internalName) { cw ->
        cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "source", type, null, null).visitEnd()
        method(cw, Opcodes.ACC_PUBLIC, "<init>", "($type)V") {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitFieldInsn(Opcodes.PUTFIELD, internalName, "source", type)
            visitInsn(Opcodes.RETURN)
        }
        method(cw, Opcodes.ACC_PUBLIC, "getSource", "()$type") {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitFieldInsn(Opcodes.GETFIELD, internalName, "source", type)
            visitInsn(Opcodes.ARETURN)
        }
    }

    private fun bindable(dir: File, defaultThrows: Boolean): URLClassLoader {
        val fn = if (defaultThrows) "host/Fn0Throw" else "host/Fn0Null"
        write(dir, fn, fn0(fn, throws = defaultThrows))
        write(dir, KT, ktBytes(fn))
        write(dir, HOLDER, bindHolder(HOLDER, "Ljava/lang/String;"))
        write(dir, OTHER_HOLDER, bindHolder(OTHER_HOLDER, "Ljava/lang/Object;"))
        return URLClassLoader(arrayOf(dir.toURI().toURL()), MiniPlayerGlassTest::class.java.classLoader)
    }

    // ------------------------------------------------------------------
    // 扫描：播放栏类里的 Local 读取
    // ------------------------------------------------------------------

    @Test
    fun `读到 Local 后紧跟 consume 与强转算一次读取`() {
        val reads = MiniPlayerGlass.localReads(consumer(sheetRead, stateRead))
        assertEquals(
            listOf(
                MiniPlayerGlass.LocalRead("host.OtherKt", "getSheet", "host.PlayerSheetState"),
                MiniPlayerGlass.LocalRead("host.MiniPlayerGlassKt", "getState", "host.MiniPlayerGlassState"),
            ),
            reads,
        )
    }

    @Test
    fun `取 Local 和 consume 之间隔着别的方法调用不算`() {
        val bytes = consumerWith {
            takeLocal(stateRead, 2)
            visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false)
            visitInsn(Opcodes.POP2)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 2)
            consume()
            visitTypeInsn(Opcodes.CHECKCAST, HOLDER)
        }
        assertEquals(emptyList(), MiniPlayerGlass.localReads(bytes))
    }

    @Test
    fun `取到的 Local 被丢掉后 consume 的是别的变量不算`() {
        // 取到 → 存进 2 → 弹掉栈顶再来 consume：栈上已经没有「取到的那个 Local」了
        val bytes = consumerWith {
            visitMethodInsn(Opcodes.INVOKESTATIC, KT, "getState", PROVIDABLE_GETTER, false)
            visitInsn(Opcodes.POP)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 5)
            consume()
            visitTypeInsn(Opcodes.CHECKCAST, HOLDER)
        }
        assertEquals(emptyList(), MiniPlayerGlass.localReads(bytes))
    }

    @Test
    fun `取到之后被别的值顶替的不算`() {
        // 取到 → 丢掉 → 换成局部变量 5 里的另一个 Local → 存进 2：后面 consume 的与这个 getter 无关。
        // 这是「pop 等栈操作要打断读取」这条保护真正防的形状（2026-12-05 变异验证补）。
        val bytes = consumerWith {
            visitMethodInsn(Opcodes.INVOKESTATIC, KT, "getState", PROVIDABLE_GETTER, false)
            visitInsn(Opcodes.POP)
            visitVarInsn(Opcodes.ALOAD, 5)
            visitTypeInsn(Opcodes.CHECKCAST, LOCAL)
            visitVarInsn(Opcodes.ASTORE, 2)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 2)
            consume()
            visitTypeInsn(Opcodes.CHECKCAST, HOLDER)
        }
        assertEquals(emptyList(), MiniPlayerGlass.localReads(bytes))
    }

    @Test
    fun `consume 之后没有强转不算`() {
        val bytes = consumerWith {
            takeLocal(stateRead, 2)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 2)
            consume()
            visitVarInsn(Opcodes.ASTORE, 3)
        }
        assertEquals(emptyList(), MiniPlayerGlass.localReads(bytes))
    }

    @Test
    fun `存进变量之后又存了一次的不算`() {
        // 取到 → 存进 2 → 又有一条 astore：getter 与 consume 之间的栈已经说不清了
        val bytes = consumerWith {
            takeLocal(stateRead, 2)
            visitVarInsn(Opcodes.ASTORE, 4)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 4)
            consume()
            visitTypeInsn(Opcodes.CHECKCAST, HOLDER)
        }
        assertEquals(emptyList(), MiniPlayerGlass.localReads(bytes))
    }

    @Test
    fun `consume 的不是存进去的那个变量不算`() {
        val bytes = consumerWith {
            takeLocal(stateRead, 2)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 5)
            consume()
            visitTypeInsn(Opcodes.CHECKCAST, HOLDER)
        }
        assertEquals(emptyList(), MiniPlayerGlass.localReads(bytes))
    }

    // ------------------------------------------------------------------
    // 扫描：持有者上的来源取值器
    // ------------------------------------------------------------------

    @Test
    fun `只有公有无参且只读一个字段的 GlassSource 取值器才算`() {
        assertEquals(listOf("getSource"), MiniPlayerGlass.pureSourceGetters(holder(shape = "pure")))
        assertEquals(emptyList(), MiniPlayerGlass.pureSourceGetters(holder(shape = "extra")), "多一条指令就不算纯取值")
        assertEquals(emptyList(), MiniPlayerGlass.pureSourceGetters(holder(shape = "static")), "静态方法拿不到持有者里的来源")
        assertEquals(emptyList(), MiniPlayerGlass.pureSourceGetters(holder(shape = "staticPure")), "静态方法即使长得像取值器也不算")
        assertEquals(emptyList(), MiniPlayerGlass.pureSourceGetters(holder(shape = "otherType")), "返回类型不是 GlassSource 的不算")
    }

    @Test
    fun `持有者上有两个纯取值器时都列出来，由定位去拒绝`() {
        assertEquals(listOf("getSource", "getSource2"), MiniPlayerGlass.pureSourceGetters(holder(shape = "pure2")))
    }

    // ------------------------------------------------------------------
    // 定位：播放栏类 → 唯一一条通向取值器的读取
    // ------------------------------------------------------------------

    /** `locate` 交给 [read] 的类名是点分形式（与 `HostTargets.Target` 一致），与生成类用的斜杠形式不同。 */
    private fun dot(internalName: String) = internalName.replace('/', '.')

    private fun fixture(
        holderBytes: ByteArray = holder(),
        consumerBytes: ByteArray = consumer(sheetRead, stateRead),
    ): (String) -> ByteArray? {
        val classes = mapOf(
            dot(CONSUMER) to consumerBytes,
            dot(HOLDER) to holderBytes,
            dot(OTHER) to classBytes(OTHER) { },
        )
        return { classes[it] }
    }

    @Test
    fun `播放栏类里唯一一条通向取值器的读取被选中`() {
        assertEquals(PATH, MiniPlayerGlass.locate(fixture(), dot(CONSUMER)))
        assertNull(MiniPlayerGlass.lastError, "成功时不留失败原因")
    }

    @Test
    fun `强转目标没有取值器的读取不入选`() {
        // 播放栏还读了 PlayerSheetState 那个 Local：它的类上没有 GlassSource 取值器
        assertNull(MiniPlayerGlass.locate(fixture(consumerBytes = consumer(sheetRead)), dot(CONSUMER)))
        assertReason("没有一个强转成")
    }

    @Test
    fun `直接读来源 Local 的那条路不会入选`() {
        // 假如播放栏自己直接读 LocalMiniPlayerGlassSource：consume 之后强转成的是 GlassSource 本身，
        // GlassSource 类上没有「返回 GlassSource 的取值器」，所以只有持有者那条路入选。
        // 这很重要：来源 Local 没被提供时读它会抛，持有者 Local 的默认值是 null。
        val bytes = consumer(Read(KT, "getSource", GLASS), stateRead)
        assertEquals(PATH, MiniPlayerGlass.locate(fixture(consumerBytes = bytes), dot(CONSUMER)))
    }

    @Test
    fun `取值器不止一个时没法确定调哪个`() {
        assertNull(MiniPlayerGlass.locate(fixture(holderBytes = holder(shape = "pure2")), dot(CONSUMER)))
        assertReason("没有一个强转成")
    }

    @Test
    fun `有两条候选时拒绝`() {
        val second = "host/SecondGlassState"
        val base = fixture(consumerBytes = consumer(stateRead, Read("host/SecondKt", "getState2", second)))
        val read: (String) -> ByteArray? = { base(it) ?: if (it == dot(second)) holder(internalName = second) else null }
        assertNull(MiniPlayerGlass.locate(read, dot(CONSUMER)), "两条路都通时必须拒绝，不能挑一条看着像的")
        assertReason("有 2 条路")
    }

    @Test
    fun `播放栏类或持有者的类读不到时不猜`() {
        assertNull(MiniPlayerGlass.locate({ null }, dot(CONSUMER)))
        assertReason("读不到播放栏类")
        val noHolder: (String) -> ByteArray? = { if (it == dot(CONSUMER)) consumer(stateRead) else null }
        assertNull(MiniPlayerGlass.locate(noHolder, dot(CONSUMER)))
        assertReason("没有一个强转成")
    }

    @Test
    fun `类字节不是合法 class 时返回 null 不抛`() {
        val junk: (String) -> ByteArray? = { if (it == dot(CONSUMER)) byteArrayOf(1, 2, 3) else null }
        assertNull(MiniPlayerGlass.locate(junk, dot(CONSUMER)))
        assertReason("解析不了")
    }

    /** 拒绝必须留下说得清的原因：光断言返回 null，可能是因为别的毛病「碰巧」没选中。 */
    private fun assertReason(fragment: String) {
        val reason = MiniPlayerGlass.lastError
        assertNotNull(reason, "失败必须留下诊断信息")
        assertTrue(reason.contains(fragment), "失败原因应含「$fragment」，实际：$reason")
    }

    // ------------------------------------------------------------------
    // 绑定：反射核对，组合期只留两个不会抛的调用
    // ------------------------------------------------------------------

    @Test
    fun `默认值为 null 的 Local 能绑定，取来源就是调持有者的取值器`(@TempDir dir: File) {
        val loader = bindable(File(dir, "null"), defaultThrows = false)
        val bound = MiniPlayerGlass.bind(loader, PATH, String::class.java)
        assertNotNull(bound, "原因：" + MiniPlayerGlass.lastError)
        // 绑到的就是 fixture 里那个 Local：getter 返回静态单例，安装期取一次即可
        val field = loader.loadClass("host.MiniPlayerGlassKt").getDeclaredField("LOCAL").apply { isAccessible = true }
        assertSame(field.get(null), bound.holderLocal)
        assertEquals("getSource", bound.accessor.name)
        // 取来源：持有者为空 → null；非空 → 它的 source 字段
        assertNull(bound.sourceOf(null))
        val holderClass = loader.loadClass("host.MiniPlayerGlassState")
        assertEquals("SRC", bound.sourceOf(holderClass.getConstructor(String::class.java).newInstance("SRC")))
    }

    @Test
    fun `默认值会抛的 Local 被拒绝`(@TempDir dir: File) {
        // 宿主 LocalMiniPlayerGlassSource 就是这种：没被提供时读它会抛，组合期抛异常 = 宿主进程终止
        val loader = bindable(File(dir, "throw"), defaultThrows = true)
        assertNull(MiniPlayerGlass.bind(loader, PATH, String::class.java), "默认工厂会抛的 Local 绝不能进组合期")
        assertReason("没被提供时读它会抛")
    }

    @Test
    fun `取值器返回类型和来源类型对不上时被拒绝`(@TempDir dir: File) {
        val loader = bindable(File(dir, "x"), defaultThrows = false)
        val path = MiniPlayerGlass.Path("host.MiniPlayerGlassKt", "getState", "host.OtherHolder", "getSource") // 返回 Object
        assertNull(MiniPlayerGlass.bind(loader, path, String::class.java))
        assertReason("取值器不是")
    }

    @Test
    fun `Local 的 getter 不是静态无参时被拒绝`(@TempDir dir: File) {
        val loader = bindable(File(dir, "x"), defaultThrows = false)
        // 把路径指向持有者的实例方法 getSource：它不是静态的
        val path = MiniPlayerGlass.Path("host.MiniPlayerGlassState", "getSource", "host.MiniPlayerGlassState", "getSource")
        assertNull(MiniPlayerGlass.bind(loader, path, String::class.java))
        assertReason("Local 的 getter 不是")
    }

    @Test
    fun `类加载不到时返回 null 不抛`() {
        val blind = URLClassLoader(emptyArray(), null)
        assertNull(MiniPlayerGlass.bind(blind, PATH, String::class.java))
        assertReason("ClassNotFoundException")
    }

    // ------------------------------------------------------------------
    // 归档定点读取
    // ------------------------------------------------------------------

    @Test
    fun `按内部名从归档取类字节，含非 ASCII 的混淆名也能取到`(@TempDir dir: File) {
        val jar = File(dir, "host.jar")
        val named = "androidx/compose/ui/" + 0x09AE.toChar() // 宿主混淆名里真实出现过的码点
        val bytes = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 1, 2, 3)
        JarOutputStream(jar.outputStream()).use { out ->
            for (name in listOf("com/xuncorp/voxzen/A.class", "$named.class")) {
                out.putNextEntry(JarEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        assertEquals(bytes.toList(), HostTargets.classBytesOf(jar, "com.xuncorp.voxzen.A")?.toList())
        assertEquals(
            bytes.toList(),
            HostTargets.classBytesOf(jar, named.replace('/', '.'))?.toList(),
            "非 ASCII 的条目名要按原样匹配",
        )
        assertNull(HostTargets.classBytesOf(jar, "com.xuncorp.voxzen.Missing"))
        assertNull(HostTargets.classBytesOf(File(dir, "no-such.jar"), "com.xuncorp.voxzen.A"), "归档打不开返回 null")
    }

    // ------------------------------------------------------------------
    // 真实宿主归档
    // ------------------------------------------------------------------

    @Test
    fun `真实宿主：播放栏类里能反查出迷你播放器的玻璃路径`() {
        val archive = System.getProperty("spw.host.archive")?.let(::File)?.takeIf { it.isFile } ?: run {
            println("[skip] 找不到宿主归档，跳过")
            return
        }
        val idx = HostTargets.indexOf(archive)
        val seek = HostTargets.resolveByUniqueCaller(idx, BufferBarInjection.SEEK_CLASS, BufferBarInjection.SEEK_FUN)
            ?: fail("进度条目标应可解析（HostTargetsTest 在同一台机器上是绿的）")
        val t0 = System.nanoTime()
        val path = MiniPlayerGlass.locate({ HostTargets.classBytesOf(archive, it) }, seek.inClass)
        println("[real] 反查耗时 ${(System.nanoTime() - t0) / 1_000_000}ms，路径=$path")
        assertNotNull(path, "反查失败：" + MiniPlayerGlass.lastError)
        // 走的是「持有者」那条路：读到的 Local 被强转成持有者类，而不是 GlassSource 本身（没被提供时读它会抛）
        assertNotEquals(GLASS.replace('/', '.'), path.holderClass)
        val holderBytes = HostTargets.classBytesOf(archive, path.holderClass)
        assertNotNull(holderBytes)
        assertEquals(listOf(path.accessor), MiniPlayerGlass.pureSourceGetters(holderBytes))
    }
}
