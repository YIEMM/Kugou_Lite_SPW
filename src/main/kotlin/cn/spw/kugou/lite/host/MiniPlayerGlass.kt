@file:OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)

package cn.spw.kugou.lite.host

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import cn.spw.kugou.lite.diag.Diag
import com.moriafly.salt.ui.material.GlassSource
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JavaModifier

// 反查规则认的都是库类，宿主不混淆它们
private const val GLASS = "com/moriafly/salt/ui/material/GlassSource"
private const val PROVIDABLE_TYPE = "Landroidx/compose/runtime/ProvidableCompositionLocal;"
private const val LOCAL = "androidx/compose/runtime/CompositionLocal"
private const val COMPOSER = "androidx/compose/runtime/Composer"
private const val CONSUME = "(Landroidx/compose/runtime/CompositionLocal;)Ljava/lang/Object;"

/**
 * 宿主迷你播放器的玻璃：缓冲胶囊与播放栏共用同一块玻璃来源（2026-12-05）。
 *
 * ## 为什么需要它
 *
 * 用户要求胶囊的底由宿主自绘（「把乳白这些颜色全去掉，让宿主自绘」），而且背景要真的模糊。
 * Salt UI 有两套材质，宿主的亚克力是哪一套决定了做法：
 *
 * - `Modifier.material()`：跟的是宿主「壁纸材质」设置（`AppConfig.wallpaperMaterialType`）。
 *   设成「无」时它什么都不画。2026-12-05 那版胶囊在用户机器上走的就是这条退路，
 *   所以看起来「文字被压暗了，但没模糊」。
 * - `Modifier.glass(来源, 形状, 效果)`：宿主的亚克力是这套。它模糊的是**登记进同一个
 *   [GlassSource] 的内容**，所以关键是拿到宿主那块来源——不能自己 `rememberGlassSource()`，
 *   新建的来源背后没登记任何内容，只会画一层色调。
 *
 * ## 宿主 1.20.0 的链路（反汇编归档实证）
 *
 * ```
 * MainWindowContent.kt:233  MultilayerBlur   根部无条件提供 LocalMiniPlayerGlassSource = 页面内容层
 * MainSurface.kt            桌面端 && 浮动胶囊样式 && 背景效果开
 *                             → 建持有者 MiniPlayerGlassState(来源, 交互状态)，提供 LocalMiniPlayerGlassState
 *                           否则提供的持有者是 null（播放栏自己也就不用玻璃）
 * MiniPlayerContent.kt:76   播放栏读 LocalMiniPlayerGlassState.current，非空时 glass(持有者.source, …)
 * ```
 *
 * 我们钩的进度线在播放栏的子树里，照播放栏自己的读法再读一遍，就是同一块来源。
 *
 * ## 为什么走「持有者」，不直接读 `LocalMiniPlayerGlassSource`
 *
 * 宿主里返回 `GlassSource` 的 Local 有两个（壁纸层、内容层），按类型分不出是哪个；
 * 而且 `LocalMiniPlayerGlassSource` 没被提供时读它会抛 `IllegalStateException`
 * ——组合期抛异常等于宿主进程终止。持有者那个 Local 的默认值是 null，读它永远不抛。
 * 所以反查锚定在**播放栏自己的字节码**上：它 `consume` 了哪个 Local、强转成哪种持有者、
 * 再调持有者的哪个方法拿到来源，我们照做。
 *
 * ## 组合期绝不抛
 *
 * 可能出错的步骤全部放在安装期（[install]）做完并核对：
 *
 * 1. 扫描出的路径唯一（[locate]）；
 * 2. Local 的 getter 是「静态、无参、返回 CompositionLocal」，取一次实例，
 *    并确认它没被提供时读到的默认值不抛；
 * 3. 持有者的取值器在字节码里只是读自己一个字段（[pureSourceGetters]），反射签名也对得上。
 *
 * 之后组合期只剩三步：读 Local（最坏拿到 null）、判空、调那个纯字段取值器（外面还包着
 * `runCatching`）。任何一步核对不过都当用不了，胶囊退回半透明底色，其它一切照常。
 */
internal object MiniPlayerGlass {

    private const val TAG = "buffer-glass"

    /** 最近一次 [locate] / [bind] 失败的原因；成功时为 null。安装期写进日志用。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 一次 `某个 Local.current` 的读取：取的是哪个 Local、读到的值紧接着被强转成什么。 */
    data class LocalRead(val localOwner: String, val localGetter: String, val castTo: String)

    /** 播放栏取玻璃来源的路径：读 [localOwner].[localGetter] 这个 Local，调持有者的 [accessor]。 */
    data class Path(val localOwner: String, val localGetter: String, val holderClass: String, val accessor: String)

    /** 安装期核对好的两个引用。组合期只碰它们，不再有任何解析。 */
    class Bound internal constructor(internal val holderLocal: CompositionLocal<Any?>, internal val accessor: Method) {
        /** 持有者手里的玻璃来源。持有者为空、或者调用出了任何岔子，都返回 null。 */
        internal fun sourceOf(holder: Any?): Any? {
            if (holder == null) return null
            return runCatching { accessor.invoke(holder) }.getOrNull()
        }
    }

    @Volatile
    private var bound: Bound? = null

    /** 安装期解析好的玻璃访问路径；null 表示用不了宿主玻璃。界面线程读。 */
    val current: Bound? get() = bound

    /**
     * 安装期解析。[miniPlayerClass] 是进度条组件的调用方（播放栏类），从它自己的字节码里反查。
     * 失败只影响胶囊的底色，所以返回 false 而不是抛。
     */
    fun install(archive: File, miniPlayerClass: String, loader: ClassLoader): Boolean {
        bound = null
        val path = locate({ HostTargets.classBytesOf(archive, it) }, miniPlayerClass)
        if (path == null) {
            Diag.warn("[$TAG] 拿不到播放栏的玻璃，胶囊改用半透明底色：$lastError")
            return false
        }
        val resolved = bind(loader, path, GlassSource::class.java)
        if (resolved == null) {
            Diag.warn("[$TAG] 播放栏的玻璃绑定不上，胶囊改用半透明底色：$lastError")
            return false
        }
        bound = resolved
        Diag.info(
            "[$TAG] 播放栏的玻璃：Local=${path.localOwner}.${path.localGetter} → " +
                "${path.holderClass}.${path.accessor}",
        )
        return true
    }

    fun reset() {
        bound = null
    }

    private fun fail(message: String): Nothing? {
        lastError = message
        return null
    }

    // ------------------------------------------------------------------
    // 扫描
    // ------------------------------------------------------------------

    /**
     * 一个类里所有 `某个 Local.current` 的读取。
     *
     * Kotlin + Compose 1.13 把 `val x = LocalX.current` 编译成这样
     * （2026-12-05 对宿主 1.20.0 归档实证，`CompositionLocal.current` 就是 `composer.consume(this)`）：
     * ```
     * invokestatic X.f: ()Landroidx/compose/runtime/ProvidableCompositionLocal;  // 取 Local（顶层属性的 getter）
     * checkcast   androidx/compose/runtime/CompositionLocal
     * astore      N
     * aload       composer
     * aload       N
     * invokeinterface Composer.consume:(CompositionLocal)Object
     * checkcast   H                                                              // 读到的值当作 H 用
     * ```
     *
     * 只有「取到 → 存进 N → consume 前最后压栈的就是 N → consume → 紧接着强转」首尾相接才算一次读取。
     * 中间隔着别的方法调用、值被弹掉、consume 的是别的变量，都不算——宁可漏，不能多报：
     * 多报一个就可能在组合期去读一个会抛的 Local。
     */
    fun localReads(bytes: ByteArray): List<LocalRead> {
        val out = ArrayList<LocalRead>(4)
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                a: Int, name: String, desc: String, sig: String?, ex: Array<out String>?,
            ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
                /** 刚取到的 Local 属于哪个类、叫什么；null = 手上没有待核对的 Local。 */
                private var owner: String? = null
                private var getter: String? = null

                /** 取到的 Local 存进了哪个局部变量；-1 = 还没存。 */
                private var slot = -1

                /** 最近一次 `aload` 的变量号。 */
                private var lastLoad = -2

                /** `consume` 已经过了，下一条指令必须是强转。 */
                private var consumed = false

                private fun reset() {
                    owner = null
                    slot = -1
                    consumed = false
                }

                override fun visitMethodInsn(op: Int, owner0: String, name0: String, desc0: String, itf: Boolean) {
                    when {
                        op == Opcodes.INVOKESTATIC && desc0 == "()$PROVIDABLE_TYPE" -> {
                            // 类名统一成 Java 的点分形式：定位结果直接拿去 Class.forName
                            owner = owner0.replace('/', '.')
                            getter = name0
                            slot = -1
                            lastLoad = -2
                            consumed = false
                        }
                        consumed -> reset()
                        op == Opcodes.INVOKEINTERFACE && owner0 == COMPOSER && name0 == "consume" &&
                            desc0 == CONSUME && owner != null && slot >= 0 && lastLoad == slot -> consumed = true
                        else -> reset()
                    }
                }

                override fun visitVarInsn(op: Int, v: Int) {
                    if (consumed) return reset()
                    when (op) {
                        // 取到之后又出现第二条 astore：栈已经说不清了
                        Opcodes.ASTORE -> if (owner != null && slot < 0) slot = v else reset()
                        Opcodes.ALOAD -> lastLoad = v
                        else -> reset()
                    }
                }

                override fun visitTypeInsn(op: Int, t: String) {
                    if (consumed) {
                        if (op == Opcodes.CHECKCAST) out += LocalRead(owner!!, getter!!, t.replace('/', '.'))
                        reset()
                        return
                    }
                    // 紧跟在 getter 后面的 checkcast CompositionLocal 是读法的一部分；
                    // 别的强转说明这个值被当成别的东西用了
                    if (!(op == Opcodes.CHECKCAST && t == LOCAL && owner != null && slot < 0)) reset()
                }

                override fun visitInsn(op: Int) {
                    if (consumed || (op != Opcodes.NOP && op != Opcodes.DUP)) reset()
                }

                // 下面这些一旦出现，「取到的 Local」与后面的 consume 就接不上了
                override fun visitFieldInsn(op: Int, owner: String, name: String, desc: String) = reset()
                override fun visitIntInsn(op: Int, operand: Int) = reset()
                override fun visitLdcInsn(value: Any?) = reset()
                override fun visitJumpInsn(op: Int, label: Label?) = reset()
                override fun visitInvokeDynamicInsn(name: String?, desc: String?, handle: Handle?, vararg args: Any?) = reset()
                override fun visitIincInsn(v: Int, inc: Int) = reset()
                override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label?, vararg labels: Label?) = reset()
                override fun visitLookupSwitchInsn(dflt: Label?, keys: IntArray?, labels: Array<out Label?>?) = reset()
                override fun visitMultiANewArrayInsn(desc: String?, dims: Int) = reset()
                override fun visitTryCatchBlock(start: Label?, end: Label?, handler: Label?, type: String?) = reset()
            }
        }, 0)
        return out
    }

    /**
     * 这个类里「公有、非静态、无参、返回 GlassSource，而且函数体只是读自己一个字段」的方法名。
     *
     * 就是 Kotlin 的 `val source: GlassSource` 编译出来的取值器（`aload_0; getfield; areturn`）。
     * 限制得这么死，是因为组合期要真的去调它：只读一个字段的方法不会抛、不会阻塞。
     */
    fun pureSourceGetters(bytes: ByteArray): List<String> {
        val out = ArrayList<String>(1)
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                a: Int, name: String, desc: String, sig: String?, ex: Array<out String>?,
            ): MethodVisitor? {
                val candidate = JavaModifier.isPublic(a) && !JavaModifier.isStatic(a) && desc == "()L$GLASS;"
                if (!candidate) return null
                return object : FieldGetterVisitor() {
                    override fun visitInsn(op: Int) {
                        super.visitInsn(op)
                        if (step == 3) out += name
                    }
                }
            }
        }, 0)
        return out
    }

    // ------------------------------------------------------------------
    // 定位
    // ------------------------------------------------------------------

    /**
     * 在播放栏类的字节码里找出「读某个 Local → 强转成持有者 → 持有者有唯一的来源取值器」的路径。
     *
     * [read] 按类名给类字节（拿不到给 null）。必须恰好一条：零条或有多条都返回 null 并写 [lastError]。
     */
    fun locate(read: (String) -> ByteArray?, miniPlayerClass: String): Path? {
        lastError = null
        val consumer = read(miniPlayerClass) ?: return fail("读不到播放栏类 $miniPlayerClass 的字节")
        val reads = runCatching { localReads(consumer) }
            .getOrElse { return fail("播放栏类的字节码解析不了：${it.javaClass.simpleName}: ${it.message}") }
        if (reads.isEmpty()) return fail("播放栏类里没有任何 Local 读取，宿主的编译产物变了")

        val paths = ArrayList<Path>(2)
        for (r in reads.distinct()) {
            val holderBytes = read(r.castTo) ?: continue
            val accessor = runCatching { pureSourceGetters(holderBytes) }.getOrDefault(emptyList()).singleOrNull() ?: continue
            paths += Path(r.localOwner, r.localGetter, r.castTo, accessor)
        }
        val distinct = paths.distinct()
        return when (distinct.size) {
            1 -> distinct.single()
            0 -> fail("播放栏读的 Local 里，没有一个强转成「带唯一 GlassSource 取值器」的持有者：$reads")
            else -> fail("有 ${distinct.size} 条路都通向玻璃来源，定不了用哪条：$distinct")
        }
    }

    // ------------------------------------------------------------------
    // 绑定
    // ------------------------------------------------------------------

    /**
     * 用反射把 [Path] 核对一遍，换成组合期直接能用的两个引用。[sourceType] 是我们编译期看到的
     * `GlassSource`：取值器的返回类型必须与它**是同一个 Class**，否则说明宿主带的库和插件对不上。
     * 任何一项核对不过都返回 null 并写 [lastError]，不抛。
     */
    @Suppress("UNCHECKED_CAST")
    fun bind(loader: ClassLoader, path: Path, sourceType: Class<*>): Bound? {
        lastError = null
        return runCatching {
            val owner = Class.forName(path.localOwner, false, loader)
            val getter = owner.getDeclaredMethod(path.localGetter).apply { isAccessible = true }
            check(
                JavaModifier.isStatic(getter.modifiers) && getter.parameterCount == 0 &&
                    CompositionLocal::class.java.isAssignableFrom(getter.returnType),
            ) { "Local 的 getter 不是「静态、无参、返回 CompositionLocal」：$getter" }

            // getter 返回的是静态单例，安装期取一次就够，组合期不用再反射
            val local = getter.invoke(null) as? CompositionLocal<Any?>
                ?: error("getter 返回的不是 CompositionLocal：$getter")
            val default = defaultOf(local)
            check(default.isSuccess) {
                "这个 Local 没被提供时读它会抛，不能用：${default.exceptionOrNull()}"
            }

            val holder = Class.forName(path.holderClass, false, loader)
            val accessor = holder.getDeclaredMethod(path.accessor).apply { isAccessible = true }
            check(
                !JavaModifier.isStatic(accessor.modifiers) && accessor.parameterCount == 0 &&
                    accessor.returnType === sourceType,
            ) { "取值器不是「实例方法、无参、返回来源类型」：$accessor" }
            Bound(local, accessor)
        }.getOrElse {
            // 带上异常类型：ClassNotFoundException、NoSuchMethodException 之类光看 message（只有个类名）说不清
            fail(
                "绑定 ${path.localOwner}.${path.localGetter} → ${path.holderClass}.${path.accessor} 失败：" +
                    "${it.javaClass.simpleName}: ${it.message}",
            )
        }
    }

    /**
     * 这个 Local 没被提供时读到的是什么。
     *
     * Compose 把默认值放在一个懒持有者里，读它就是执行默认工厂。读一次不抛，说明组合期最坏也只是拿到 null。
     * 两个成员都是 Compose 运行时的内部成员（getter 名带模块后缀，所以按前缀找）；找不到就当失败。
     */
    private fun defaultOf(local: CompositionLocal<*>): Result<Any?> = runCatching {
        val holder = local.javaClass.methods.first { it.name.startsWith("getDefaultValueHolder") }.invoke(local)
        holder.javaClass.methods.first { it.name == "readValue" && it.parameterCount == 1 }
            .invoke(holder, *arrayOfNulls<Any?>(1))
    }
}

/**
 * 只认 `aload_0; getfield; areturn` 的方法体访问器：别的任何指令一出现就把 [step] 打回 -1。
 * 调试信息（行号、局部变量表、栈帧）不是指令，不影响判断。
 */
private abstract class FieldGetterVisitor : MethodVisitor(Opcodes.ASM9) {
    protected var step = 0

    protected fun foreign() {
        step = -1
    }

    override fun visitVarInsn(op: Int, v: Int) {
        if (step == 0 && op == Opcodes.ALOAD && v == 0) step = 1 else foreign()
    }

    override fun visitFieldInsn(op: Int, owner: String, name: String, desc: String) {
        if (step == 1 && op == Opcodes.GETFIELD && desc == "L$GLASS;") step = 2 else foreign()
    }

    override fun visitInsn(op: Int) {
        if (step == 2 && op == Opcodes.ARETURN) step = 3 else foreign()
    }

    override fun visitTypeInsn(op: Int, type: String) = foreign()
    override fun visitMethodInsn(op: Int, owner: String, name: String, desc: String, itf: Boolean) = foreign()
    override fun visitInvokeDynamicInsn(name: String?, desc: String?, handle: Handle?, vararg args: Any?) = foreign()
    override fun visitJumpInsn(op: Int, label: Label?) = foreign()
    override fun visitLdcInsn(value: Any?) = foreign()
    override fun visitIntInsn(op: Int, operand: Int) = foreign()
    override fun visitIincInsn(v: Int, inc: Int) = foreign()
    override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label?, vararg labels: Label?) = foreign()
    override fun visitLookupSwitchInsn(dflt: Label?, keys: IntArray?, labels: Array<out Label?>?) = foreign()
    override fun visitMultiANewArrayInsn(desc: String?, dims: Int) = foreign()
    override fun visitTryCatchBlock(start: Label?, end: Label?, handler: Label?, type: String?) = foreign()
}

/**
 * 宿主迷你播放器此刻正在用的玻璃来源；用不了返回 null。
 *
 * 读的就是播放栏自己读的那个 Local，所以宿主没给播放栏开玻璃时（经典样式、背景效果关）
 * 它是 null，胶囊同样没有玻璃，与播放栏保持一致。
 */
@Composable
internal fun miniPlayerGlassSource(): GlassSource? {
    val glass = MiniPlayerGlass.current ?: return null
    val holder = glass.holderLocal.current
    return glass.sourceOf(holder) as? GlassSource
}
