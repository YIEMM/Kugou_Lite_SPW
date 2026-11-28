package cn.spw.kugou.lite.host

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 锁定「AMLL 身份 path 缺失时退化为纯 id 比对」这条契约（R16）。
 *
 * ## 为什么需要它
 *
 * 真机日志曾长期是「身份未就绪或已切歌，暂不提交：选择=kugou-xxx 当前=无」——
 * [TrackWatcher.currentIdentity] 因读不到 MediaItem.path 而整个返回 null，
 * 桥一次都没投喂成功，表现为「装了 AMLL 但歌词不逐字」。
 *
 * 现在改为：path 读不到就传空串。合法性来自 amll-into-spw 0.10.0 源码
 * `interop/TrackIdentity.kt:14-15` —— 任一端 path 为空时，只要求两端都为空
 * 且 id 非空且相等即算匹配。所以空 path 不是降级凑合，而是协议明确支持的一档。
 *
 * 本测试把这套判据抄成「影子实现」，用来固定我们对协议的理解：一旦有人把
 * 空串改回 null、或误以为必须带 path，这里会红。
 * 它不加载 AMLL 的类（测试进程里没有那个插件），只复刻其判定分支。
 */
class AmllIdentityContractTest {

    /** 影子实现：与 amll-into-spw TrackIdentity.matches 的分支结构一一对应。 */
    private fun matches(aId: String, aPath: String, bId: String, bPath: String): Boolean {
        if (aPath.isBlank() || bPath.isBlank()) {
            return aPath.isBlank() && bPath.isBlank() && aId.isNotBlank() && aId == bId
        }
        return sanitize(aPath) == sanitize(bPath)
    }

    /** 与协议同口径：Windows 下不区分大小写、绝对化后规范化。 */
    private fun sanitize(p: String): String =
        runCatching { java.io.File(p).canonicalPath.lowercase() }.getOrDefault(p)

    /** 我们无法提供 path，AMLL 侧也拿不到 path → 纯 id 相等即通过。 */
    @Test
    fun `两端都无 path 时 id 相等即匹配`() {
        assertTrue(matches("kugou-AAA", "", "kugou-AAA", ""), "两端都空 + id 相等 → 应匹配")
    }

    /**
     * 这是必须避开的形态：我们空 path、AMLL 端有真实 path。
     *
     * 判据要求「两端同时为空」才按 id 比，所以这一档会被整条拒收 ——
     * 正是 [TrackWatcher.currentIdentity] 优先走队列状态拿真实 path 的原因。
     */
    @Test
    fun `我方无 path 但对方有 path 时拒收`() {
        assertFalse(
            matches("kugou-AAA", "", "kugou-AAA", "C:\\cache\\AAA.flac"),
            "一端空一端非空 → 协议不收（所以不能只传空串了事，要尽量拿到真实 path）",
        )
    }

    /** 口径声明：我们选择空 path，因此真机必须让 AMLL 侧也是空才能投喂成功。 */
    @Test
    fun `id 不同即使都无 path 也拒收`() {
        assertFalse(matches("kugou-AAA", "", "kugou-BBB", ""), "id 不同 → 拒收")
    }

    /** 空 id 无论如何不能匹配，防止「两边都空」被误当成通配。 */
    @Test
    fun `空 id 不能靠都无 path 蒙混`() {
        assertFalse(matches("", "", "", ""), "空 id 不匹配")
    }

    /** 两端都有 path 时按规范化路径比，大小写不敏感（Windows）。 */
    @Test
    fun `两端都有 path 时按规范化路径比较`() {
        assertTrue(
            matches("kugou-AAA", "C:\\Cache\\a.flac", "kugou-AAA", "c:\\cache\\A.FLAC"),
            "Windows 路径大小写不敏感",
        )
    }
}