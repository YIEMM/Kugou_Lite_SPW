package cn.spw.kugou.lite.host

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * 宿主队列项 `PiscesMediaItem.toString()` 的模板，必须正是 [PiscesItemText] 解析的那六个字段、那个顺序。
 *
 * ## 为什么要对着真宿主测
 *
 * 接管宿主重启后恢复的队列（见 [TrackWatcher.tryTakeover]）整条链路都建立在
 * 「队列项的 `toString` 长成 `PiscesMediaItem(id='…', title='…', artist='…', album='…',
 * albumArtist='…', path='…')`」上：读整条宿主队列、还原曲目、登记地址，全靠解析这段文本。
 * getter 名字被混淆，这是唯一稳定的取值口（R18–R20：只认编译后不变的特征）。
 *
 * 模板是上一位实现者从常量池里肉眼核对的，之前没有任何用例盯着它。宿主一升级（Steam 会自动更，
 * 见交接文档踩坑 8）把字段顺序或名字改掉，插件不会报错，只会安静地「不接管宿主队列」。
 * 这条用例直接读宿主归档里那个类的字节码：模板变了就红，提醒来改 [PiscesItemText]。
 *
 * 找不到宿主归档时跳过（与 [HostSaltAbiTest] 同一约定：`-Dspw.host.archive` 或环境变量
 * `SPW_HOST_ARCHIVE`；Gradle 的 `test` 任务已经设好）。
 */
class PiscesMediaItemTemplateAbiTest {

    private val archive: File? = System.getProperty("spw.host.archive")?.let(::File)?.takeIf { it.isFile }

    /** `toString()` 里读字段的顺序、拼接模板，以及构造器里写字段的顺序。 */
    private class Probe : ClassVisitor(Opcodes.ASM9) {
        val toStringFields = ArrayList<String>()
        val toStringRecipes = ArrayList<String>()
        val ctorPuts = ArrayList<String>()
        private var inToString = false
        private var inCtor = false

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor {
            inToString = name == "toString" && descriptor == "()Ljava/lang/String;"
            inCtor = name == "<init>" && descriptor ==
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"
            return object : MethodVisitor(Opcodes.ASM9) {
                override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                    if (inToString && opcode == Opcodes.GETFIELD) toStringFields += name
                    if (inCtor && opcode == Opcodes.PUTFIELD) ctorPuts += name
                }

                override fun visitInvokeDynamicInsn(
                    name: String?,
                    descriptor: String?,
                    bootstrapMethodHandle: org.objectweb.asm.Handle?,
                    bootstrapMethodArguments: Array<out Any>?,
                ) {
                    // Kotlin 字符串模板编译成 makeConcatWithConstants，模板是它的第一个引导参数
                    if (inToString) bootstrapMethodArguments?.filterIsInstance<String>()?.let { toStringRecipes += it }
                }
            }
        }
    }

    @Test
    fun `宿主 PiscesMediaItem 的 toString 模板正是 PiscesItemText 解析的那六个字段、那个顺序`() {
        val archive = archive ?: run {
            println("[skip] 找不到宿主归档，跳过（设置 -Dspw.host.archive 或环境变量 SPW_HOST_ARCHIVE）")
            return
        }
        val bytes = HostTargets.classBytesOf(archive, "com.xuncorp.pisces.PiscesMediaItem")
        assertNotNull(
            bytes,
            "宿主归档里找不到 com.xuncorp.pisces.PiscesMediaItem：宿主把它改名或挪包了？" +
                "PlaybackBridge.MEDIA_ITEM_CLASS 与 TrackWatcher 的接管都要跟着改",
        )
        val probe = Probe()
        ClassReader(bytes).accept(probe, 0)

        assertEquals(1, probe.toStringRecipes.size, "toString 里应当只有一个字符串模板")
        val recipe = probe.toStringRecipes.single()
        // 拼接模板里「放参数」的占位符是 U+0001（Kotlin 源码里不能写 \uXXXX 转义，用 Char 构造）
        val slot = Char(0x01).toString()
        val parts = recipe.split(slot)
        val values = listOf("ID-1", "TITLE-2", "ARTIST-3", "ALBUM-4", "ALBUMARTIST-5", "PATH-6")
        assertEquals(values.size + 1, parts.size, "模板里的占位个数应当是 6，实际模板：$recipe")

        // 把真实模板填上样例值，交给解析器：六个字段必须各归各位
        val text = StringBuilder()
        parts.forEachIndexed { i, piece ->
            text.append(piece)
            if (i < values.size) text.append(values[i])
        }
        val fields = PiscesItemText.find(text.toString())
        assertNotNull(fields, "宿主现在的 toString 模板解析不了，要改 PiscesItemText：$recipe")
        assertEquals(
            values,
            listOf(fields.id, fields.title, fields.artist, fields.album, fields.albumArtist, fields.path),
            "字段顺序对不上（模板：$recipe）",
        )

        // toString 读字段的顺序 = 构造器写参数的顺序：newMediaItem 正是按
        // (id, 标题, 歌手, 专辑, albumArtist, path) 往六参构造器里传的
        assertEquals(probe.ctorPuts, probe.toStringFields, "构造器参数顺序与 toString 字段顺序不一致")
        assertEquals(6, probe.ctorPuts.size)
    }
}
