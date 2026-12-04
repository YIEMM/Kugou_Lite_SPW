package cn.spw.kugou.lite.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 红测：收藏翻页判定的纯函数测试。
 *
 * 为什么单独抽成纯函数：收藏超过 500 首后，红心误判与取消收藏失败的根因是
 * 「只拉一页 pageSize=500」。抽出来以后这些边界（总量未知、空批、上限保护、
 * 非法入参）可以不靠网络直接验证，regression 面固定住。
 */
class FavoritePagingTest {
    @Test fun `单页不满即停`() {
        assertFalse(favoriteShouldFetchNext(loaded = 37, pageSize = 500, total = null))
    }

    @Test fun `满页且total未知时续拉`() {
        assertTrue(favoriteShouldFetchNext(loaded = 500, pageSize = 500, total = null))
    }

    @Test fun `空批即停`() {
        assertFalse(favoriteShouldFetchNext(loaded = 500, pageSize = 500, total = null, lastBatchSize = 0))
    }

    @Test fun `total已知且已拉满即停`() {
        assertFalse(favoriteShouldFetchNext(loaded = 500, pageSize = 500, total = 500))
    }

    @Test fun `total已知且未拉满时续拉`() {
        assertTrue(favoriteShouldFetchNext(loaded = 500, pageSize = 500, total = 1200))
    }

    @Test fun `达到上限即停`() {
        assertFalse(favoriteShouldFetchNext(loaded = 10000, pageSize = 500, total = null, maxPages = 20))
    }

    @Test fun `多批合并去重`() {
        assertEquals(setOf("a", "b", "c"), mergeFavoriteKeys(listOf(setOf("a", "b"), setOf("b", "c"))))
    }

    @Test fun `空批列表合并为空集`() {
        assertEquals(emptySet(), mergeFavoriteKeys(emptyList()))
    }

    @Test fun `非法pageSize不崩`() {
        assertFalse(favoriteShouldFetchNext(loaded = 0, pageSize = 0, total = null))
    }

    @Test fun `非法loaded不崩`() {
        assertFalse(favoriteShouldFetchNext(loaded = -1, pageSize = 500, total = null))
    }

    // ---- 以下 4 条覆盖收口时新发现的回归点（P2 复查提出）----

    @Test fun `total为零视为未知而不是零首`() {
        // 回归：favoritePageIndexes 必须把 total<=0 归一成「未知」。若当成 0 首，
        // 「我喜欢」会被直接判定为空，红心全部熄灭。
        assertTrue(
            FavoritePaging.favoritePageIndexes(
                loadedCount = 500, pageSize = 500, total = 0, lastBatchCount = 500, pagesFetched = 1,
            ),
        )
    }

    @Test fun `failed页不得被当作到底`() {
        // 回归：网络失败时 SongPage.failed=true 且 rawCount=0，调用点必须自己
        // 拦住（isFavorite 抛异常 / 另两处返回 false或null），不能让它按空批收尾
        // 把旧缓存 put 成空集。这里用判定函数固化「rawCount=0 = 停」的事实，
        // 调用点的 failed 分支保证它不会走到 put。
        assertFalse(
            FavoritePaging.favoritePageIndexes(
                loadedCount = 0, pageSize = 500, total = 0, lastBatchCount = 0, pagesFetched = 1,
            ),
        )
    }

    @Test fun `页数上限先于满页判断`() {
        // 满载 20 页后必须停，哪怕每页都是满的、total 依然未知。
        assertFalse(
            FavoritePaging.favoritePageIndexes(
                loadedCount = 10_000, pageSize = 500, total = 0, lastBatchCount = 500, pagesFetched = 20,
            ),
        )
    }

    @Test fun `合并保留顺序且跳过空串`() {
        // 空串会污染 favoriteCache.contains 的比对，合并时必须剔除。
        assertEquals(listOf("a", "b"), mergeFavoriteKeys(listOf(setOf("a", ""), setOf("b"))).toList())
    }
}
