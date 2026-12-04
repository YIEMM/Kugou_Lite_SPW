package cn.spw.kugou.lite.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 宿主 `@Composable` 入口名的识别规则（TDD，2026-12-04 宿主 1.20.0 升级后新增）。
 *
 * ## 为什么需要它
 *
 * 旧插件认定「所有顶层 @Composable 入口都被 R8 重命名成同一个码位 U+037F」。
 * 这个假设在宿主 1.20.0 上失效了 —— javap 实测新宿主：
 *
 * ```
 * CardKt      : Card-T042LqI(Modifier, Shape, long, BorderStroke, Function3, Composer, int, int)
 * TextKt      : Text--4IGK_g(String, Modifier, long, long, ...)
 * ItemKt      : Item-aXRzq64(Function0, String, Modifier, boolean, ...)
 * ItemOuterKt : ItemOuterTitle(String, Modifier, Composer, int, int)   ← 这个反而没改
 * ```
 *
 * 即入口名不再是随机码位，而是 **Kotlin 的 value-class 名称改写后缀**
 * （`-` + 7 位 base62 哈希）。这是编译器的稳定行为，不是混淆：
 * 函数返回/参数里含 value class（如 Text 的 TextUnit、Item 的 Color）时，
 * Kotlin/JVM 一定会生成这种 `-hash` 后缀。
 *
 * ## 规则
 *
 * 所以识别入口名必须同时接受两种形态：
 *   1. 纯码位形式（旧宿主）：`\u037F`
 *   2. 名称 + `-hash` 形式（新宿主）：`Card-T042LqI`
 *
 * 且**必须拒绝**普通业务名（`ItemTitle` / `ItemTip` 等），否则会误匹配到
 * 签名相近的别的重载 —— 那些函数插件从不使用，调了会画错东西。
 */
class SaltEntryNameTest {

    @Test
    fun `旧宿主的纯码位入口名仍被接受`() {
        assertTrue(
            HostSalt.isComposableEntryName(0x037F.toChar().toString()),
            "旧宿主把入口重命名成 U+037F，升级后仍要兼容"
        )
    }

    @Test
    fun `新宿主的 value-class 哈希后缀被接受`() {
        for (name in listOf("Card-T042LqI", "Text--4IGK_g", "Item-aXRzq64", "ItemSwitcher-zYA1wlE")) {
            assertTrue(HostSalt.isComposableEntryName(name), "新宿主的入口名应被接受: $name")
        }
    }

    @Test
    fun `同名类里有带后缀入口时 无后缀业务名被拒绝`() {
        // ItemKt 真实方法表（节选）：既有 Item-aXRzq64（入口），也有 ItemTitle/ItemTip
        // （业务函数）。后者若被当成入口，会按签名匹配到它们并画出错误的控件。
        val itemKtNames = listOf("ItemTitle", "ItemTip", "Item-aXRzq64", "ItemSwitcher-zYA1wlE", "ItemSpacer")
        for (name in listOf("ItemTitle", "ItemTip", "ItemSpacer")) {
            assertFalse(
                HostSalt.isEntryIn(name, itemKtNames),
                "同类已有带后缀入口时，$name 是业务函数，不能当入口"
            )
        }
    }

    @Test
    fun `未被改写的 ItemOuterTitle 也认`() {
        // 新宿主 ItemOuterKt 里只有一个函数，没有被加后缀，名字就是源名。
        // 单函数文件不触发名称改写，这是 Kotlin 的行为。
        assertTrue(HostSalt.isEntryIn("ItemOuterTitle", listOf("ItemOuterTitle")), "单函数文件保留源名，应被接受")
    }

    @Test
    fun `哈希后缀必须匹配 base62 形态`() {
        // 形如 -T042LqI / --4IGK_g：短横线后 7 位左右字母数字下划线。
        assertTrue(HostSalt.isComposableEntryName("Foo-abc1234"))
        assertTrue(HostSalt.isComposableEntryName("Foo--4IGK_g"))
        // 以下不是 value-class 后缀，是普通连字符命名，不该当作入口后缀
        assertFalse(HostSalt.isComposableEntryName("Foo-"), "空后缀不算")
        assertFalse(HostSalt.isComposableEntryName("-T042LqI"), "必须有函数名")
    }

    @Test
    fun `从候选里挑选唯一入口`() {
        // 真实场景：ItemKt 有 20+ 个静态方法，只有 Item-aXRzq64 是插件要的入口。
        val candidates = listOf("ItemTitle", "ItemTip", "Item-aXRzq64", "ItemSwitcher-zYA1wlE")
        val entries = candidates.filter { HostSalt.isEntryIn(it, candidates) }
        assertEquals(2, entries.size, "两个带哈希后缀的都算入口候选，具体取哪个交给签名匹配")
        assertTrue(entries.contains("Item-aXRzq64"))
    }

    @Test
    fun `单函数文件的无后缀源名是入口`() {
        // ItemOuterKt 只有一个函数，Kotlin 不改写名字，它就是入口。
        val outerKtNames = listOf("ItemOuterTitle")
        assertTrue(HostSalt.isEntryIn("ItemOuterTitle", outerKtNames))
    }
}
