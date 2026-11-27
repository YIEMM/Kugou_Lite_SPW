package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.File

/**
 * ObfClassResolver 的动态反查测试（R18/R19/R20/R21）——替代 HostSalt/HostReplacementDefaults 里的写死码点。
 */
class ObfClassResolverTest {

    private fun idx(vararg pairs: Pair<String, String>): HostTargets.Index {
        val decls = pairs.map { (original, obf) ->
            HostTargets.Decl(
                obfClass = obf,
                obfMethod = "m",
                descriptor = "(Landroidx/compose/runtime/Composer;II)V",
                original = original,
                source = original.substringAfterLast(".") + ".kt:1",
                line = 1,
            )
        }
        return HostTargets.Index(File("fake"), decls, emptyList())
    }

    /** 按原始全名反查混淆类名：命中返回 obfClass。 */
    @Test
    fun resolvesByOriginalName() {
        val i = idx("com.moriafly.salt.ui.Text.Text" to "androidx.compose.ui.\u0622")
        assertEquals("androidx.compose.ui.\u0622", ObfClassResolver.resolve(i, "com.moriafly.salt.ui.Text.Text", "Text"))
    }

    /** 查不到返回 null（降级路径由调用方记日志），不抛异常。 */
    @Test
    fun returnsNullWhenMissing() {
        val i = idx("com.moriafly.salt.ui.Text.Text" to "x")
        assertNull(ObfClassResolver.resolve(i, "com.example.Missing", "Missing"))
    }

    /** 同一原始名出现多个声明时拒绝（无法唯一定位）。 */
    @Test
    fun rejectsAmbiguousDecls() {
        val i = idx(
            "com.a.B.B" to "obf1",
            "com.a.B.B" to "obf2",
        )
        assertThrows(IllegalStateException::class.java) {
            ObfClassResolver.resolve(i, "com.a.B.B", "B")
        }
    }

    /**
     * 缓存（R21）：首次查询写入一条缓存项，重复查询必须命中缓存（缓存条目数不增长）；
     * 不同 Index 实例是不同的缓存键，互不串用（同一原始名两次扫描可能解析到不同混淆名）。
     * 用缓存条目计数断言，而不是只看返回值——返回值相同无法区分「走了缓存」与「重算了」。
     */
    @Test
    fun cachesPerIndex() {
        ObfClassResolver.clearCacheForTest()
        val i1 = idx("com.a.C.C" to "obfC")
        assertEquals("obfC", ObfClassResolver.resolve(i1, "com.a.C.C", "C"))
        assertEquals(1, ObfClassResolver.cacheEntryCountForTest(), "首次查询应写入一条缓存")
        assertEquals("obfC", ObfClassResolver.resolve(i1, "com.a.C.C", "C"))
        assertEquals("obfC", ObfClassResolver.resolve(i1, "com.a.C.C", "C"))
        assertEquals(1, ObfClassResolver.cacheEntryCountForTest(), "重复查询必须命中缓存，不得新增缓存项")
        // 负查找也按「确认不存在」缓存（空串哨兵），同样只写一条
        assertNull(ObfClassResolver.resolve(i1, "com.a.Nope", "Nope"))
        assertEquals(2, ObfClassResolver.cacheEntryCountForTest(), "负查找缓存 1 条，不随重复查询增长")
        // 不同 Index 实例互不串缓存
        val i2 = idx("com.a.C.C" to "obfC2")
        assertEquals("obfC2", ObfClassResolver.resolve(i2, "com.a.C.C", "C"))
        assertEquals(3, ObfClassResolver.cacheEntryCountForTest(), "不同 Index 的缓存各自独立")
    }

    /** 回退：键形态为 包.类.函数 时，用 包.类 + 函数名 也能命中。 */
    @Test
    fun suffixFallbackMatchesFunctionQualifiedName() {
        val decls = listOf(
            HostTargets.Decl(
                obfClass = "obfS",
                obfMethod = "m",
                descriptor = "(Landroidx/compose/runtime/Composer;II)V",
                original = "com.moriafly.salt.ui.Text.Text.Text",
                source = "Text.kt:1",
                line = 1,
            )
        )
        val i = HostTargets.Index(File("fake"), decls, emptyList())
        // 键是 包.类.函数（Text.Text.Text），按 包.类 + 函数名 查询
        assertEquals("obfS", ObfClassResolver.resolve(i, "com.moriafly.salt.ui.Text.Text", "Text"))
    }

    /** 多声明但混淆类名相同（R8 同类重载）：应返回该类名而不是拒绝。 */
    @Test
    fun sameClassMultiDeclsReturnClass() {
        val decls = listOf(
            HostTargets.Decl(
                obfClass = "obfSame",
                obfMethod = "m1",
                descriptor = "(Landroidx/compose/runtime/Composer;II)V",
                original = "com.moriafly.salt.ui.Text.Text",
                source = "Text.kt:1",
                line = 1,
            ),
            HostTargets.Decl(
                obfClass = "obfSame",
                obfMethod = "m2",
                descriptor = "(Landroidx/compose/runtime/Composer;IIII)V",
                original = "com.moriafly.salt.ui.Text.Text",
                source = "Text.kt:9",
                line = 9,
            ),
        )
        val i = HostTargets.Index(File("fake"), decls, emptyList())
        assertEquals("obfSame", ObfClassResolver.resolve(i, "com.moriafly.salt.ui.Text", "Text"))
    }
}
