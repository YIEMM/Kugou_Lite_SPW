package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 酷狗边车的 HTTP 客户端。
 *
 * ## 接口实测结论（2026-11，KuGouMusicApi v1.6.3）
 *
 * | 能力 | 路径 | 关键点 |
 * |---|---|---|
 * | 搜索 | `/search?keywords=&page=&pagesize=` | 返回 `data.lists[]` |
 * | 取流 | `/song/url?hash=` | **必须先登录**，否则 `errcode 20028` |
 * | 搜歌词 | `/search/lyric?hash=` | 拿 `candidates[].id/accesskey` |
 * | 取歌词 | `/lyric?id=&accesskey=&fmt=lrc&decode=true` | 两步，不能直接用 hash |
 * | 用户歌单 | `/user/playlist` | 需登录 |
 * | 榜单列表 | `/rank/list` | 无需登录 |
 *
 * ## 取流为什么要带 token
 *
 * 不登录时 `/song/url` 一律返回 `errcode 20028`「本次请求需要验证」——
 * 这是服务端的行为指纹反爬。带上登录 cookie 后该错误消失，
 * 免费曲目可直接拿到 CDN 直链，付费曲目返回 `fail_process: ["pkg","buy"]`
 * 且无 url（属正常版权限制，需酷狗会员）。
 *
 * ## 线程模型
 *
 * 所有方法都是**同步阻塞**的，必须放在 [cn.spw.kugou.lite.sidecar.ApiExec] 的
 * 后台线程里调用，绝不能在 Compose 组合期调用（会卡住渲染甚至触发宿主 ANR）。
 */
object KugouApi {

    private const val TAG = "api"
    private const val CONNECT_TIMEOUT_MS = 6_000

    // 读超时见 DEFAULT_READ_TIMEOUT_MS / REPORT_READ_TIMEOUT_MS（2026-12-13 起按请求类型区分）。

    /**
     * 收藏页 page_id —— 解锁「已收藏但无版权」曲目用。
     *
     * 酷狗约定：歌曲被收藏后，即便无版权也可通过收藏页的 page_id 解锁播放。
     * 参考 md3Music `kugou_api_client.dart` 与 EchoMusic `resolver.ts`。
     */
    private const val COLLECT_PAGE_ID = "356753938"

    /**
     * 两次取流探测之间的最小间隔（毫秒）。
     *
     * 实测大量连续取流会触发酷狗频控，**全部返回 status=3**，
     * 表现成「整个歌单都无版权」。连 600ms 间隔都不行
     * （4 首里 3 首假失败），5 秒间隔才稳定（4 首里 3 首真成功）。
     * 取 3 秒作为折中；主动探测只覆盖前几首，其余靠点击时实时判定。
     */
    const val PROBE_INTERVAL_MS = 3000L

    /** 最近一次调用是否因登录态被拒（未登录撞上 20028，或 token 过期 20017 / 20018）。UI 据此提示去登录。 */
    @Volatile
    var lastNeedsLogin: Boolean = false
        private set

    /**
     * 最近一次调用是否撞上酷狗风控（2026-12-12，交接文档第九节第 14 项）。
     *
     * 已登录却被要求验证（errcode 20028 / 「本次请求需要验证」）不是登录失效：
     * 重新登录解决不了，要去**酷狗官方客户端**过一次验证码，过完即恢复。
     * 早期把它归进 [lastNeedsLogin]，界面于是显示「登录已失效，请重新扫码登录」，
     * 用户照做也没用。UI 看到本标记时应提示 [RISK_CONTROL_MESSAGE]。
     *
     * 与 [lastNeedsLogin] 一样只描述**最近一次**调用，下一次成功即清零。
     *
     * ## 只给界面读，取流逻辑不许拿它当判断依据（2026-12-19）
     *
     * 「最近一次调用」是**整个进程**的最近一次，不是「你那次调用」。ApiExec 有 3 个线程，
     * TrackWatcher / 预载也在调这里：另一次调用的入口清零或失败置真，随时会插在本次调用的
     * 两步之间。[streamUrl] 早先靠读这两个全局量决定「要不要打收藏页解锁轮」，于是别的调用
     * 留下的标记会让本次跳过解锁轮，或反过来把本次已判定的登录失效 / 风控抹掉、在风控期间
     * 多挨一刀。判断本次调用，用 [AuthOutcome]（随调用走线程本地，见 [withAuthOutcome]）；
     * 这两个全局量的写法不变（仍是「最近一次请求」，界面只认这个），只是取流逻辑不再读它们。
     */
    @Volatile
    var lastRiskControl: Boolean = false
        private set

    /** 最近一次 20028 风控响应里携带的验证事件 ID（ssaCode / eventid），供客户端内拉起安全验证。 */
    @Volatile
    var lastRiskEventId: String? = null
        private set

    /** 安全验证通过或切号后显式清除风控状态。 */
    fun clearRiskControlState() {
        lastRiskControl = false
        lastRiskEventId = null
    }

    /**
     * 一次公开调用自己的登录态结论，与别的线程、别的同时在飞的调用无关。
     *
     * [needsLogin] / [riskControl] 为真表示**这次调用**被登录态拦下：调用方不必再试，
     * 也不该把失败说成「无版权」。界面仍读全局的 [lastNeedsLogin] / [lastRiskControl]（见上）。
     */
    internal class AuthOutcome {
        @Volatile var needsLogin: Boolean = false
        @Volatile var riskControl: Boolean = false

        /** 登录失效与风控任一为真：这次调用被登录态拦下了。 */
        val blocked: Boolean get() = needsLogin || riskControl
    }

    /**
     * 本次调用的结论放哪。每条公开入口（[withAuthOutcome]）在**调用线程**上换上一个新的，
     * 里面的请求只写这一个；别的线程有它自己的。
     *
     * 没有公开入口兜着时为 null（兄弟 API 对象直接走 [getRaw]、测试直接打 [getRaw]）：
     * 那时只写全局标记。取流逻辑不在那条路径上，不受影响。
     */
    private val currentOutcome = ThreadLocal<AuthOutcome?>()

    /**
     * 公开入口的壳：给这次调用换一份干净的结论，跑完 [block]。只管线程本地，**不碰全局标记**。
     *
     * 收尾时不要把结论回写进 [lastNeedsLogin] / [lastRiskControl]（试过，已删）：全局量在每条请求里
     * 已经由 [recordAuthFailure] 写过。收尾再写一遍，唯一的区别是「另一线程在本轮最后一条请求之后
     * 写了自己的结论」时会被本轮的结论盖掉 —— 先起步的后结束，界面就看不到那次调用的风控了。
     * 全局量保持「最近一次请求」的原语义不动，是界面读的那一半；本次调用的结论只活在 [AuthOutcome] 里。
     */
    private inline fun <T> withAuthOutcome(block: () -> T): T {
        val outcome = AuthOutcome()
        currentOutcome.set(outcome)
        return try {
            block()
        } finally {
            currentOutcome.remove()
        }
    }

    /**
     * 取流逻辑用：本次调用的结论；没有就当「没被拦下」。
     *
     * 取不到的情形是取流逻辑没包在公开入口里（不该发生）—— 那时返回一个全假的，不读全局量。
     */
    private fun callOutcome(): AuthOutcome = currentOutcome.get() ?: AuthOutcome()

    /** 写标记的唯一去处：这次调用的结论 + 界面读的全局标记，两处一起写。 */
    private fun recordAuthFailure(needsLogin: Boolean, riskControl: Boolean) {
        currentOutcome.get()?.let { o ->
            o.needsLogin = needsLogin
            o.riskControl = riskControl
        }
        lastNeedsLogin = needsLogin
        lastRiskControl = riskControl
    }

    /** 风控时的统一文案（也是 [lastError] 的值）。 */
    const val RISK_CONTROL_MESSAGE = "酷狗要求安全验证：请在酷狗官方客户端完成验证后重试"

    /**
     * 边车没起来时写进 [lastError] 的文案。`TrackWatcher` 认这个开头，把这类失败当成
     * 「等边车」而不是曲目自己的问题（见 `StreamRetryPolicy.onFailure` 的 waitForSidecar）。
     */
    internal const val SIDECAR_DOWN_ERROR = "在线服务未启动"

    /**
     * 供兄弟 API 对象（SearchApi/SquareApi/…）在**未登录短路**时统一标记。
     * 只在「本该登录却没登录、连请求都没发」的场景使用；
     * 网络层自身的登录态判定走 [get] 内部（见 [classifyAuthBody]）。
     */
    internal fun markNeedsLogin() {
        recordAuthFailure(needsLogin = true, riskControl = false)
        lastError = if (AuthStore.isLoggedIn) "登录已失效，请重新扫码登录" else "需要登录酷狗账号"
    }

    @Volatile
    var lastError: String? = null
        private set

    // ---------------------------------------------------------------- 搜索

    fun search(keyword: String, page: Int = 1, pageSize: Int = 30): SearchResult? {
        if (keyword.isBlank()) return SearchResult(emptyList(), 0)
        val json = get(
            "/search",
            mapOf(
                "keywords" to keyword,
                "page" to page.toString(),
                "pagesize" to pageSize.toString(),
            ),
        ) ?: return null

        val lists = JsonLite.dig(json, "data", "lists")
        val songs = JsonLite.asArray(lists).orEmpty().mapNotNull { parseSong(it) }
        val total = JsonLite.asInt(JsonLite.dig(json, "data", "total"))
        Diag.info(TAG, "搜索「$keyword」→ ${songs.size} 条")
        return SearchResult(songs, if (total > 0) total else songs.size)
    }

    // ---------------------------------------------------------------- 取流

    /**
     * 取播放地址（按设置里的音质偏好，自动降级）。
     *
     * ## 两轮 + 音质降级链
     *
     * 对每个音质档位（从高到低）：
     * 1. 常规取流
     * 2. 失败则用 `ppage_id=356753938`（收藏页）解锁已收藏的无版权曲目
     *
     * 任一档位拿到地址就返回。全部失败才返回 null。
     *
     * 非会员请求 flac/320 时服务端常返回 128k 或直接失败，
     * 降级链保证「至少能出声」，而不是直接报错。
     *
     * @param song 要播放的歌曲
     * @return 成功返回 [StreamInfo]；付费/无权限/未登录返回 null
     */
    fun streamUrl(song: Song, allowFallback: Boolean = true): StreamInfo? = withAuthOutcome {
        val query = song.streamQuery
        if (query.isEmpty()) {
            lastError = "该歌曲缺少取流标识"
            return@withAuthOutcome null
        }

        val chain = Settings.resolveQualityChain()
        for (quality in chain) {
            // 第一轮：常规取流
            streamUrlByQuery(query, quality, pageId = null)?.let {
                Diag.info(TAG, "取流成功「${song.title}」请求=${quality} 实际=${it.qualityText}")
                return@withAuthOutcome it
            }
            // 登录失效 / 风控：换音质档位、换入口都是白打，还可能在风控期间多挨几刀
            if (callOutcome().blocked) return@withAuthOutcome null

            // 第二轮：收藏页解锁（针对受限曲目）
            streamUrlByQuery(query, quality, pageId = COLLECT_PAGE_ID)?.let {
                Diag.info(TAG, "收藏页解锁成功「${song.title}」请求=${quality} 实际=${it.qualityText}")
                return@withAuthOutcome it
            }

            if (callOutcome().blocked) return@withAuthOutcome null
        }

        // 两轮（常规 + 收藏页解锁）都失败：可能是云歌单里用户自己上传的
        // 「未发布/已下架」音频。实测 `/song/url/new` 会回
        // `Deny: the audio isn't publish.`，而搜索同名能拿到官方版本。
        // 此时用「歌名 + 歌手」找一条可播的官方资源替换 hash 再取一次。
        //
        // ⚠️ allowFallback=false 用于批量补队列/探测场景：回退会额外发
        // 搜索 + 取流两个请求，批量做会打爆 3 线程的 ApiExec 并触发频控。
        if (allowFallback) {
            val fallback = resolveCloudAudioFallback(song)
            if (fallback != null) {
                Diag.info(TAG, "云歌单音频回退「${song.title}」${song.hash.take(8)} → ${fallback.hash.take(8)}")
                val retry = streamUrlByQuery("hash=${fallback.hash}", "128", null)
                    ?: streamUrlByQuery("hash=${fallback.hash}", "128", COLLECT_PAGE_ID)
                if (retry != null) {
                    lastError = null
                    return@withAuthOutcome retry
                }
            }
        }

        return@withAuthOutcome null
    }

    /**
     * 云歌单「未发布音频」→ 官方版本的回退解析。
     *
     * ## 触发条件
     *
     * 只在该曲**取流完全失败**时才走，且只对「复合歌名」（云歌单上传文件
     * 的典型格式 `歌手 - 歌名.mp3`）做，避免给正常歌曲增加无谓的搜索请求。
     *
     * ## 为什么优先匹配歌手
     *
     * 同名歌曲很多（「我们的歌」有王力宏、刘大拿、陌粒、DJ 版…），
     * 随便拿第一条会串歌 —— 正是用户反馈的「音频不对」。
     *
     * @return 找到的官方版本（含 hash）；没找到返回 null
     */
    private fun resolveCloudAudioFallback(song: Song): Song? {
        val raw = song.fileName.ifBlank { song.title }
        val title = normalizeSongTitle(raw)
        val singer = singerFromComposite(raw)
        if (title.isBlank()) return null
        val result = runCatching { search(title, page = 1, pageSize = 10) }.getOrNull() ?: return null
        val hits = result.songs
        if (hits.isEmpty()) return null
        // G-2（真机缺陷 2026-11-28「5:20AM」案）：此前只对「歌手 - 歌名」复合
        // 文件名回退，普通歌单的歌（无复合前缀）受版权限制时直接在 streamUrl
        // 层静默失败——搜索都搜到 10 条了却不挑。现在无复合前缀也回退：
        // 搜索词就是歌名本身，标题相等即可信（见 preferSameSinger 的 N22 修订）。
        val candidates = hits.map { SearchHit(it.title, it.singer, it.hash) }
        val picked = preferSameSinger(candidates, singer, targetTitle = title)
        if (picked == null) {
            // R22：拒绝必须可诊断。此前这里静默 return，真机只见「搜索→10 条」
            // 后无任何下文，排查断链。
            Diag.info(TAG, "回退放弃「${song.title}」：${hits.size} 条候选无一匹配（歌手=「$singer」标题=「$title」）")
            return null
        }
        if (!canFallback(song.hash, picked.hash)) {
            Diag.info(TAG, "回退放弃「${song.title}」：候选 hash 与原 hash 相同")
            return null
        }
        // R-3（审查）：命中日志带所选歌手——串歌排查时「选了谁的版本」是第一线索。
        Diag.info(TAG, "回退命中「${song.title}」→「${picked.title}」歌手=「${picked.singer}」")
        // 命中版本带封面，可用于补图
        return hits.firstOrNull { it.hash == picked.hash }
    }

    /**
     * 按指定音质取流（保留给需要精确控制的调用方）。
     *
     * @param quality 形如 `128` / `320` / `flac`
     */
    fun streamUrl(song: Song, quality: String): StreamInfo? = withAuthOutcome {
        val query = song.streamQuery
        if (query.isEmpty()) {
            lastError = "该歌曲缺少取流标识"
            return@withAuthOutcome null
        }
        streamUrlByQuery(query, quality, pageId = null)?.let { return@withAuthOutcome it }
        // 2026-12-13：与 [streamUrl]（allowFallback 重载）同口径。此前第一轮因登录失效 / 风控失败后
        // 仍接着打「收藏页解锁」那一轮：那一轮又带着 allowRefresh=true 再判一次登录失效，
        // 于是同一个已死的 token 被刷新两次；刷新在途时用户退出登录 / 换了账号的，
        // 这一轮还会以「已退出」或「新账号」的身份把歌取出来。
        if (callOutcome().blocked) return@withAuthOutcome null
        return@withAuthOutcome streamUrlByQuery(query, quality, pageId = COLLECT_PAGE_ID)
    }

    /** 按 hash 取流（保留给只有 hash 的调用方）。 */
    fun streamUrl(hash: String, quality: String = "128"): StreamInfo? = withAuthOutcome {
        streamUrlByQuery("hash=$hash", quality, pageId = null)?.let { return@withAuthOutcome it }
        // 2026-12-13：同上，登录失效 / 风控后不再打「收藏页解锁」那一轮。
        if (callOutcome().blocked) return@withAuthOutcome null
        return@withAuthOutcome streamUrlByQuery("hash=$hash", quality, pageId = COLLECT_PAGE_ID)
    }

    private fun streamUrlByQuery(streamQuery: String, quality: String, pageId: String?): StreamInfo? {
        val params = parseQueryString(streamQuery).toMutableMap()
        params["quality"] = quality
        pageId?.let { params["ppage_id"] = it }

        val json = get("/song/url", params) ?: return null

        val url = JsonLite.asString(JsonLite.dig(json, "url"))
            ?: JsonLite.asArray(JsonLite.dig(json, "url")).orEmpty()
                .firstNotNullOfOrNull { JsonLite.asString(it) }
        if (url.isNullOrBlank()) {
            val fail = JsonLite.asArray(JsonLite.dig(json, "fail_process")).orEmpty()
                .mapNotNull { JsonLite.asString(it) }
            val status = JsonLite.asInt(JsonLite.dig(json, "status"))
            // 审查 ②（agent-24）：status=3 有两副面孔——fail_process 带 buy/pkg 标记
            // 是真版权/会员（确定性，重试无用）；标记为空则高度疑似**频控**（本文件
            // :1030 自证：连续取流全部返回 status=3，4 秒 20 次即触发）。频控是
            // 瞬态，冷却后重试能恢复——文案必须区分，否则 TrackWatcher 的确定性
            // 失败分类会把频控也判死（弱网下行为退化）。
            lastError = when {
                fail.contains("buy") || fail.contains("pkg") -> "该曲目需要酷狗会员"
                status == 3 && fail.isEmpty() -> "取流疑似被频控（稍后自动重试）"
                // status=3 + privilege=5 是版权/地区限制，不是会员问题
                status == 3 -> "该曲目受版权限制（可尝试收藏后再播放）"
                else -> "无可用地址"
            }
            Diag.info(TAG, "取流无地址 $streamQuery status=$status fail=$fail")
            return null
        }

        val backups = JsonLite.asArray(JsonLite.dig(json, "backupUrl")).orEmpty()
            .mapNotNull { JsonLite.asString(it) }
            .filter { it.startsWith("http") }

        lastError = null
        return StreamInfo(
            url = url,
            backupUrls = backups,
            bitRate = JsonLite.asInt(JsonLite.dig(json, "bitRate")),
            fileSize = JsonLite.asLong(JsonLite.dig(json, "fileSize")),
            extName = JsonLite.asString(JsonLite.dig(json, "extName")) ?: "mp3",
            durationSec = JsonLite.asInt(JsonLite.dig(json, "timeLength")),
        )
    }

    /** 把 `a=1&b=2` 形式的查询串拆成 Map，便于和其他参数合并。 */
    private fun parseQueryString(query: String): Map<String, String> =
        query.split('&').mapNotNull { part ->
            val i = part.indexOf('=')
            if (i <= 0) null else part.substring(0, i) to part.substring(i + 1)
        }.toMap()

    // ---------------------------------------------------------------- 歌词

    /** 第一步：按 hash 搜歌词候选。 */
    fun searchLyric(hash: String): List<LyricCandidate> {
        val json = get("/search/lyric", mapOf("hash" to hash)) ?: return emptyList()
        val candidates = JsonLite.dig(json, "candidates")
        return JsonLite.asArray(candidates).orEmpty().mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val id = JsonLite.asString(obj["id"]) ?: return@mapNotNull null
            val key = JsonLite.asString(obj["accesskey"]) ?: return@mapNotNull null
            LyricCandidate(
                id = id,
                accessKey = key,
                song = JsonLite.asString(obj["song"]) ?: "",
                singer = JsonLite.asString(obj["singer"]) ?: "",
                durationMs = JsonLite.asLong(obj["duration"]),
            )
        }
    }

    /** 第二步：按候选 id + accesskey 取解码后的歌词文本。 */
    fun lyric(candidate: LyricCandidate, fmt: String = "krc"): String? {
        val json = get(
            "/lyric",
            mapOf(
                "id" to candidate.id,
                "accesskey" to candidate.accessKey,
                "fmt" to fmt,
                "decode" to "true",
            ),
        ) ?: return null
        return JsonLite.asString(JsonLite.dig(json, "decodeContent"))
            ?: JsonLite.asString(JsonLite.dig(json, "content"))
    }

    /**
     * 一步取歌词：内部串起两步。
     *
     * 优先取 **KRC（逐字）**，失败再退回 LRC（逐行）。
     *
     * ## 为什么优先 KRC
     *
     * 酷狗歌词接口的 `fmt` 参数决定格式（实测同一首歌）：
     *
     * | fmt | 大小 | 格式 |
     * |---|---|---|
     * | `lrc` | 811 B | 逐行 `[00:03.75]愛舐め上手芳しき` |
     * | `krc` | 7744 B | **逐字** `[191,3515]<0,836,0>黑<836,493,0>縁...` |
     *
     * KRC 的逐字格式：
     * ```
     * [行起始ms,行时长ms]<字相对偏移ms,字时长ms,0>字<...>字...
     * ```
     *
     * 宿主内部的歌词模型（`com.xuncorp.spc.lyrics.LyricsLine` /
     * `LyricsCell(startTime=...)`）本身就是逐字结构，所以喂 KRC 才能
     * 逐字高亮；喂 LRC 只能整行高亮。
     */
    /**
     * 一步取歌词：内部串起两步。
     *
     * 优先取 **KRC（逐字）**，失败再退回 LRC（逐行）。
     *
     * ## 为什么优先 KRC
     *
     * 酷狗歌词接口的 `fmt` 参数决定格式（实测同一首歌）：
     *
     * | fmt | 大小 | 格式 |
     * |---|---|---|
     * | `lrc` | 811 B | 逐行 `[00:03.75]愛舐め上手芳しき` |
     * | `krc` | 7744 B | **逐字** `[191,3515]<0,836,0>黑<836,493,0>縁...` |
     *
     * KRC 的逐字格式：
     * ```
     * [行起始ms,行时长ms]<字相对偏移ms,字时长ms,0>字<...>字...
     * ```
     *
     * 宿主内部的歌词模型（`com.xuncorp.spc.lyrics.LyricsLine` /
     * `LyricsCell(startTime=...)`）本身就是逐字结构，所以喂 KRC 才能
     * 逐字高亮；喂 LRC 只能整行高亮。
     *
     * ## 不做「同名其它版本」回退（用户明确要求撤回）
     *
     * 曾试过：本 hash 的 KRC 无译文时，用歌名搜同名其它版本挑带译文的。
     * 实测同名版本质量极差（翻唱、DJ 版、断句完全不同，甚至串到别的歌），
     * 译文对不上原曲，比没有译文更糟。用户要求退回，故保持原样：
     * **只播这首就用这首的歌词**，没有译文就不显示（或显示罗马音兜底）。
     */
    fun lyricByHash(hash: String, title: String = "", singer: String = ""): String? {
        if (hash.isBlank()) return null
        val best = searchLyric(hash).firstOrNull() ?: return null
        // 2026-12-17（P4/L）：上游对纯音乐/无填词的歌会回没有时间戳的提示文本或报错体。
        // 它们不是歌词：不交给调用方，也就不会被 AudioCache 写进 .lrc / 音频标签（注册表 L1 已拒收，这里堵住落盘）。
        // 先试 KRC（逐字）
        lyric(best, fmt = "krc")?.takeIf { KrcLyrics.isLyricText(it) }?.let { return it }
        // 退回 LRC（逐行）；同样只收真正带时间戳的歌词文本
        return lyric(best, fmt = "lrc")?.takeIf { KrcLyrics.isLyricText(it) }
    }


    /**
     * 取歌词用的 key：hash 优先，空白时退回 albumAudioId。
     *
     * ## 为什么要回退（用户反馈「加载无缓存音乐都会显示无歌词」）
     *
     * 榜单 / 专辑等接口**不一定给 hash**（只给 album_audio_id），此时曲目的
     * `hash` 是空串。取流与收藏都用了 `hash.ifBlank { albumAudioId }`
     * 这套回退，唯独取歌词漏了 —— 空串请求 `/search/lyric` 必然返回空，
     * 于是首次播放的歌统统没有歌词，等下次播放命中已缓存歌词才正常。
     *
     * 实测日志里那批「歌词=false」的歌，缓存名就是纯数字：
     * `386662632-128.mp3`，正是 albumAudioId。
     */
    fun lyricKeyFor(hash: String, albumAudioId: String): String =
        hash.ifBlank { albumAudioId }.trim()

    /**
     * 仅供测试：把一段 JSON 对象解析成 [Song]。
     *
     * 生产代码请用内部的 `parseSong`，避免外部误传未校验的数据。
     */
    internal fun parseSongForTest(obj: Any?): Song? = parseSong(obj)

    // ---------------------------------------------------------------- 专辑

    /**
     * 专辑详情。
     *
     * ## 返回结构（实测 `/album/detail`）
     *
     * `data` 是**数组**（不是常见的对象），取第一项：
     * `album_name` / `author_name` / `sizable_cover`（含 `{size}`）
     * / `publish_date` / `type` / `authors[]`。
     */
    fun albumDetail(albumId: String): Album? {
        if (albumId.isBlank()) return null
        val json = get("/album/detail", mapOf("id" to albumId)) ?: return null

        val item = JsonLite.asArray(JsonLite.dig(json, "data"))?.firstOrNull()
            ?: JsonLite.dig(json, "data")
            ?: return null
        val obj = JsonLite.asObject(item) ?: return null

        return Album(
            id = albumId,
            name = firstString(obj, "album_name", "albumname", "name") ?: "未知专辑",
            artist = firstString(obj, "author_name", "singername", "singer_name") ?: "未知歌手",
            // 优先 sizable_cover（带 {size} 占位），其次 cover（纯文件名）
            coverTemplate = firstString(obj, "sizable_cover")
                ?: firstString(obj, "cover")?.let { "http://imge.kugou.com/stdmusic/{size}/$it" },
            publishDate = firstString(obj, "publish_date", "publishtime"),
            type = firstString(obj, "type"),
            songCount = firstInt(obj, "songcount", "song_count"),
        )
    }

    /**
     * 专辑曲目。
     *
     * ## 返回结构（实测 `/album/songs`）
     *
     * `data.songs` 是数组，字段风格与歌手接口类似：
     * `songname` / `author_name` / `hash` / `album_id` / `duration`。
     */
    fun albumSongs(albumId: String, page: Int = 1, pageSize: Int = 50): List<Song> =
        albumSongPage(albumId, page, pageSize).songs

    /** 同 [albumSongs]，额外返回服务端声明的曲目总数（分页判定用，别用「本页是否拉满」）。 */
    fun albumSongPage(albumId: String, page: Int = 1, pageSize: Int = 50): SongPage {
        if (albumId.isBlank()) return SongPage(emptyList(), 0)
        val json = get(
            "/album/songs",
            mapOf("id" to albumId, "page" to page.toString(), "pagesize" to pageSize.toString()),
        ) ?: return SongPage(emptyList(), 0, failed = true)

        val list = JsonLite.asArray(JsonLite.dig(json, "data", "songs"))
            ?: JsonLite.asArray(JsonLite.dig(json, "data"))
            ?: return SongPage(emptyList(), 0, failed = true)

        val songs = list.mapNotNull { parseSong(it) }
        val total = JsonLite.asInt(JsonLite.dig(json, "data", "total"))
        Diag.info(TAG, "专辑 $albumId 第 $page 页 → ${songs.size} 首（总数 $total）")
        return SongPage(songs, total)
    }

    // ---------------------------------------------------------------- 收藏

    /**
     * 「我喜欢」歌单的固定 listid。
     *
     * ## 为什么是硬编码 2
     *
     * 酷狗把「我喜欢」实现为**一个自建歌单**（`type=0`）。
     * 实测 `/user/playlist` 返回：
     *
     * ```
     * listid=1  type=0  name=默认收藏
     * listid=2  type=0  name=我喜欢      ← 固定 id
     * listid=3  type=1  name=二十四节气   ← type=1 是收藏别人的歌单
     * ```
     *
     * 实测在多个账号上 `listid=2` 恒为「我喜欢」，所以按 id 定位最可靠
     * （按名字匹配会被改名的歌单干扰）。找不到时再回退到名字匹配。
     */
    // 可见性放宽到 internal（原本 private）：UserPlaylistPaging 的纯函数要用同一个「我喜欢」listid，复制一份会出现两套口径。
    internal const val MY_FAVORITES_LIST_ID = "2"

    /** 「我喜欢」状态缓存（N11）：整张歌单只在 TTL 过期后拉一次。 */
    private val favoriteCache = FavoriteCache()

    /**
     * 拉取「我喜欢」整张的互斥锁。
     *
     * 列表首屏时多行的 LaunchedEffect 会**同时**发起查询，若各自读到
     * shouldRefresh() 为 true 就会重复拉取整张歌单。加一道 double-check：
     * 拿到锁后再看一次，已拉过就复用。
     */
    private val favoriteRefreshLock = Any()

    /** 「我喜欢」歌单的 global_collection_id 形式。 */
    private fun favoritesCollectionId(): String? = buildCollectionId(MY_FAVORITES_LIST_ID)

    /**
     * 边车 apicache 的缓存时长（server.rs `CACHE_DURATION_MS` = 120 秒），外加一点余量。
     * 写操作之后的这么长时间里，同一份数据在边车里的缓存都可能是旧的。
     */
    private const val SIDECAR_CACHE_TTL_MS = 120_000L + 5_000L

    /** 「我的歌单」列表这份缓存的键。 */
    private const val USER_PLAYLISTS_CACHE_KEY = "user-playlists"

    /**
     * 「刚写过，缓存里的旧值已经不可信」的截止时刻（键 → 时刻）。
     *
     * ## 为什么要自己记（2026-12-12）
     *
     * 写请求已经绕过边车缓存（[post] 与各写入口的 `noCache`），但写完之后对同一份
     * 数据的**读**会命中写之前的旧缓存 —— 边车不知道上游数据变了：
     *
     * - 「加入歌单」弹层里刚把一首歌加进 A，再打开弹层，A 的勾选是旧的（没勾）；
     *   再勾一次就重复加；
     * - 歌单详情页移除一首歌后刷新，被移除的歌还在；
     * - 弹层里新建了歌单，下次打开弹层列表里没有它。
     *
     * 简单做法是这些读一律 `noCache`，但读歌单曲目是整张拉全，每次都打上游太贵。
     * 所以只对**刚写过的那一份**绕过缓存，其余照常吃缓存。
     */
    private val dirtyUntil = ConcurrentHashMap<String, Long>()

    private fun tracksCacheKey(listId: String): String = "tracks:$listId"

    private fun markDirty(key: String) {
        dirtyUntil[key] = System.currentTimeMillis() + SIDECAR_CACHE_TTL_MS
    }

    private fun isDirty(key: String): Boolean = (dirtyUntil[key] ?: 0L) > System.currentTimeMillis()

    /**
     * 「我的歌单」整份结果的内存缓存（2026-12-13，主控证据 N-G2）。
     *
     * 真机 2026-12-12 03:18:54、03:23:57 两次出现「已达翻页上限 20 页（已加载 600 个 / 声明 0）」：
     * 每次调用 [userPlaylistsResult] 都从第 1 页循环拉满 20 页，两次调用之间没有任何缓存 ——
     * 歌单页每次打开、长按弹层每次打开都重来一遍；写操作之后 125 秒的「脏」窗口里每一页都
     * 带 `noCache` 直打上游，而仓库注释自证「4 秒 20+ 次即触发酷狗频控」。
     *
     * 所以把拉全的结果在内存里短时复用（[userPlaylistsCacheTtlMs]，与「我喜欢」缓存同口径）。
     * 失效条件逐条有用例：被写过、换了账号或边车端口、调用方显式要最新数据、
     * 第 1 页失败或后面某页失败只拿到一部分。拉取全程持锁，同时到达的调用只拉一次。
     */
    private val playlistsCacheLock = Any()

    private var playlistsCache: PlaylistsCacheEntry? = null

    /** 「我的歌单」被写过的次数：缓存条目记住自己是在第几次之前拉的，之后任何一次写都让它过期。 */
    private val playlistsWriteVersion = AtomicLong(0)

    private class PlaylistsCacheEntry(
        val key: String,
        val version: Long,
        val savedAtMs: Long,
        val result: UserPlaylistsResult,
    )

    /** 缓存键：边车地址 + 账号。换了账号绝不能沿用；边车换端口（重启）后它自己的 apicache 也是空的。 */
    private fun playlistsCacheKey(): String = "${SidecarManager.baseUrl}|${AuthStore.userId}|${AuthStore.token}"

    /** 歌单 [listId] 的曲目刚被别的写入口（如 [PlaylistManage]）改过：之后一段时间读它要绕过缓存。 */
    internal fun markPlaylistTracksDirty(listId: String) {
        if (listId.isNotBlank()) {
            markDirty(tracksCacheKey(listId))
            // 加减歌会改列表里的曲目数，整份列表的缓存也跟着过期
            playlistsWriteVersion.incrementAndGet()
        }
    }

    /** 「我的歌单」列表刚被改过（新建 / 删除）：之后一段时间读列表要绕过缓存。 */
    internal fun markUserPlaylistsDirty() {
        markDirty(USER_PLAYLISTS_CACHE_KEY)
        playlistsWriteVersion.incrementAndGet()
    }

    /** 「我的歌单」列表此刻是否该绕过缓存读（见 [dirtyUntil]）。 */
    internal fun userPlaylistsDirty(): Boolean = isDirty(USER_PLAYLISTS_CACHE_KEY)

    /** 单测隔离用：脏标记是进程级状态，前一个用例写过的歌单不该影响后一个用例。 */
    internal fun resetDirtyMarksForTest() {
        dirtyUntil.clear()
        synchronized(playlistsCacheLock) { playlistsCache = null }
    }

    /**
     * 把歌曲加入「我喜欢」。
     *
     * ## 接口与参数
     *
     * `POST /playlist/tracks/add`（对应上游 `playlist_tracks_add.js`）：
     * - `listid`：歌单 id（「我喜欢」= 2）
     * - `data`：`歌名|hash|album_id|mixsongid`，多条用逗号分隔
     * - `userid` / `token` 由服务端从 cookie 读取
     *
     * @return 成功返回 true
     */
    fun addToFavorites(song: Song): Boolean =
        addToPlaylist(MY_FAVORITES_LIST_ID, song).also { ok ->
            if (ok) favoriteCache.setFavorite(favoriteKey(song), true)
        }

    /** 把歌曲移出「我喜欢」。 */
    fun removeFromFavorites(song: Song): Boolean =
        removeFromPlaylist(MY_FAVORITES_LIST_ID, song).also { ok ->
            if (ok) favoriteCache.setFavorite(favoriteKey(song), false)
        }

    /**
     * 把歌曲加入指定歌单。
     *
     * @param listId 歌单 id（数字形式，如 `2`）
     */
    fun addToPlaylist(listId: String, song: Song): Boolean {
        if (listId.isBlank()) {
            lastError = "歌单 id 为空"
            return false
        }
        val hash = song.hash.ifBlank { song.albumAudioId }
        if (hash.isBlank()) {
            lastError = "该歌曲缺少 hash，无法收藏"
            return false
        }
        if (!AuthStore.isLoggedIn) {
            lastError = "需要登录酷狗账号"
            recordAuthFailure(needsLogin = true, riskControl = false)
            return false
        }

        // data 格式：歌名|hash|album_id|mixsongid
        // 歌名里若含 `|` 或 `,` 会破坏协议，先清掉
        val safeName = song.title.replace('|', ' ').replace(',', ' ')
        val albumId = song.albumId.ifBlank { "0" }
        val mixId = song.mixSongId.ifBlank { "0" }
        val data = "$safeName|$hash|$albumId|$mixId"

        val json = post(
            "/playlist/tracks/add",
            body = mapOf(
                "listid" to listId,
                "data" to data,
            ),
        ) ?: return false

        val status = JsonLite.asInt(JsonLite.dig(json, "status"), -1)
        return if (status == 1) {
            Diag.info(TAG, "已收藏「${song.title}」到歌单 $listId")
            // 之后读这个歌单的曲目要绕过边车缓存（见 dirtyUntil）
            markPlaylistTracksDirty(listId)
            true
        } else {
            val err = JsonLite.asString(JsonLite.dig(json, "error"))
                ?: JsonLite.asString(JsonLite.dig(json, "errmsg"))
                ?: "status=$status"
            lastError = "收藏失败：$err"
            Diag.warn(TAG, "收藏失败「${song.title}」：$err")
            false
        }
    }

    /**
     * 把歌曲从指定歌单移除。
     *
     * ## 参数是 fileid，不是 hash
     *
     * 上游 `playlist_tracks_del.js` → `POST /playlist/tracks/del`：
     * - 参数名是 **`fileids`**（不是 `data`）
     * - 值是 fileid 数字，多条用逗号分隔
     *
     * 早期实现传 `data=hash|album_id`，上游根本没识别，返回 status=0
     * —— 表现为「点取消收藏没反应」。
     *
     * ## fileid 从哪来
     *
     * 只有**读取歌单曲目**时才返回。所以：
     * 1. 歌曲对象自带 fileId（从歌单读出来时）→ 直接用
     * 2. 否则先去歌单里按 hash 查一遍拿 fileid
     */
    fun removeFromPlaylist(listId: String, song: Song): Boolean {
        if (listId.isBlank() || !AuthStore.isLoggedIn) {
            lastError = if (!AuthStore.isLoggedIn) "需要登录酷狗账号" else "歌单 id 为空"
            return false
        }

        // 1) 优先用歌曲对象自带的 fileId
        var fileId = song.fileId

        // 2) 没有就去歌单里查
        if (fileId <= 0L) {
            fileId = lookupFileId(listId, song) ?: run {
                lastError = "在歌单里找不到这首歌（可能已不在）"
                Diag.warn(TAG, "取消收藏失败：歌单 $listId 里找不到「${song.title}」")
                return false
            }
        }

        val json = post(
            "/playlist/tracks/del",
            body = mapOf(
                "listid" to listId,
                "fileids" to fileId.toString(),
            ),
        ) ?: return false

        // 上游成功时 data.status=1
        val status = JsonLite.asInt(JsonLite.dig(json, "status"), -1)
            .let { if (it == -1) JsonLite.asInt(JsonLite.dig(json, "data", "status"), -1) else it }

        return if (status == 1) {
            Diag.info(TAG, "已取消收藏「${song.title}」（fileid=$fileId）")
            // 之后读这个歌单的曲目要绕过边车缓存（见 dirtyUntil）
            markPlaylistTracksDirty(listId)
            true
        } else {
            lastError = "取消收藏失败：status=$status"
            Diag.warn(TAG, "取消收藏失败「${song.title}」：status=$status")
            false
        }
    }

    /**
     * 在歌单里按 hash 查 fileid。
     *
     * ## 为什么要循环拉全（P2 用户报告项）
     *
     * 早期只拉 `playlistSongs(cid, pageSize = 500)` 的**第一页**。收藏超过
     * 500 首之后，第 501 首起在这里就查不到 fileid —— 表现为「在歌单里
     * 找不到这首歌（可能已不在）」→ **取消收藏失败**。
     *
     * 现在循环拉全，但受 [FavoritePaging.MAX_PAGES] / [FavoritePaging.MAX_ITEMS]
     * 上限约束（见 [FavoritePaging.favoritePageIndexes]）。调用场景是用户
     * 点取消收藏且歌曲对象没有 fileId 时的低频补救，循环成本可以接受。
     *
     * 数据源统一走 gid（不传 listId）：ownList 的 total 兜底是解析后
     * songs.size，比 rawCount 小，会让翻页在第一页后提前停止 —— 500+ 收藏的
     * 账号点取消收藏就仍然「找不到这首歌」。
     *
     * @return 找到返回 fileid，否则 null
     */
    private fun lookupFileId(listId: String, song: Song): Long? {
        val target = song.hash.ifBlank { song.albumAudioId }
        if (target.isBlank() && song.mixSongId.isBlank()) return null
        // 歌单 collection id 形式：collection_3_<uid>_<listid>_0
        val cid = buildCollectionId(listId) ?: return null

        var page = 1
        var loaded = 0
        while (true) {
            val songPage = runCatching {
                // 与 isFavorite 一致：**不传 listId**，统一走 gid 数据源。
                // ownList（/playlist/track/all/new）的 total 兜底是「解析后 songs.size」，
                // 被屏蔽占位（rawCount > songs.size）时 total 会偏小，导致
                // loaded >= total 提前判底、第 2 页拉不到 —— 取消收藏在 500+ 收藏
                // 的账号上就仍然会「找不到这首歌」。gid 的 total 只来自服务端
                // count/total，没有这个页内兜底问题。
                playlistSongPage(cid, page = page, pageSize = FavoritePaging.PAGE_SIZE)
            }.getOrElse {
                // 拉取失败：保留既有语义（找不到就返回 null，由调用方给出错误文案）。
                Diag.warn(TAG, "查 fileid 时歌单 $listId 第 $page 页失败：${it.message}")
                return null
            }
            // failed=true 是「请求失败」，不是「这页没歌」：不拦住就会把
            // rawCount=0 当成空批正常收尾，返回 null 且日志写「拉全 1 页共 0 条」，
            // 掩盖真实故障。这里显式返回 null，由调用方给出「找不到这首歌」文案。
            if (songPage.failed) {
                Diag.warn(TAG, "查 fileid 时歌单 $listId 第 $page 页请求失败，放弃")
                return null
            }
            val hit = songPage.songs.firstOrNull {
                (target.isNotBlank() && it.hash.equals(target, ignoreCase = true)) ||
                    (song.mixSongId.isNotBlank() && it.mixSongId == song.mixSongId)
            }
            if (hit != null) {
                Diag.info(TAG, "查 fileid：歌单 $listId 第 $page 页命中「${song.title}」（fileid=${hit.fileId}）")
                return hit.fileId.takeIf { it > 0 }
            }
            loaded += songPage.rawCount
            if (!FavoritePaging.favoritePageIndexes(
                    loadedCount = loaded,
                    pageSize = FavoritePaging.PAGE_SIZE,
                    total = songPage.total,
                    lastBatchCount = songPage.rawCount,
                    pagesFetched = page,
                )
            ) {
                Diag.info(TAG, "查 fileid：歌单 $listId 拉全 $page 页 / 共 $loaded 条，未找到「${song.title}」")
                return null
            }
            page++
        }
    }

    /** 拼歌单的 global_collection_id。 */
    private fun buildCollectionId(listId: String): String? {
        val uid = AuthStore.userId ?: return null
        return "collection_3_${uid}_${listId}_0"
    }

    /**
     * 判断某首歌是否已在指定歌单里（T1#1 歌单收藏按钮的幂等输入）。
     *
     * ## 为什么不复用 [isFavorite]
     *
     * [isFavorite] 只认「我喜欢」，且结果进 [favoriteCache] 单例缓存。
     * 把别的歌单塞进同一个缓存会让爱心按钮读到错误的集合 —— 所以这里
     * 独立按 listId 判断，**不写 favoriteCache**。
     *
     * ## 成本
     *
     * 循环拉全（受 [FavoritePaging.MAX_PAGES] / [FavoritePaging.MAX_ITEMS] 约束）。
     * 早期只拉一页，大歌单里靠后的歌**判不出**，长按弹层会给出错误的
     * 「加入歌单」状态。但这里只在用户主动长按后才打开，属于低频路径，
     * 拉全的成本可以接受（没有缓存，也不该有：结果只对当前这一次判定有效）。
     *
     * 数据源与 [isFavorite] / [lookupFileId] 统一走 gid（不传 listId），
     * 避开 ownList 的 total 页内兜底 —— 否则「有屏蔽占位的大歌单」会在第一页
     * 之后被提前判到底，靠后的歌依然判不出。
     *
     * 命中即返回，所以常见情况（歌在前几页）依然很快。
     *
     * @return 已含返回 true；未含、未登录、请求失败一律 false（宁可漏判
     *         一次 add，也不要在读失败时误判「已含」而拒绝用户的加入操作）
     */
    fun songInPlaylist(listId: String, song: Song): Boolean {
        if (listId.isBlank()) return false
        val target = favoriteKey(song)
        if (target.isBlank()) return false
        val cid = buildCollectionId(listId) ?: return false

        var page = 1
        var loaded = 0
        while (true) {
            val songPage = runCatching {
                // 同 lookupFileId：不传 listId，统一走 gid，避开 ownList 的
                // total 页内兜底（songs.size < rawCount → 提前判底）。
                // noCache 只认「这个歌单曲目刚被改过」（见 dirtyUntil）：
                // 刚加进歌单的歌，不能拿缓存里改之前的曲目判成「未含」。
                playlistSongPage(
                    cid,
                    page = page,
                    pageSize = FavoritePaging.PAGE_SIZE,
                    noCache = isDirty(tracksCacheKey(listId)),
                )
            }.getOrElse {
                // 读失败 → false（宁可漏判一次 add，也不要误判「已含」）。
                Diag.warn(TAG, "判定歌单 $listId 第 $page 页失败：${it.message}")
                return false
            }
            // 同 lookupFileId：failed 是请求失败而非空页，按「未含」返回 false
            // （宁可漏判一次 add，也不要在读失败时误判「已含」）。
            if (songPage.failed) {
                Diag.warn(TAG, "判定歌单 $listId 第 $page 页请求失败，按未含处理")
                return false
            }
            val hit = songPage.songs.any {
                (target.isNotBlank() && it.hash.equals(target, ignoreCase = true)) ||
                    (song.mixSongId.isNotBlank() && it.mixSongId == song.mixSongId)
            }
            if (hit) {
                if (page > 1) Diag.info(TAG, "歌单 $listId 第 $page 页命中「${song.title}」")
                return true
            }
            loaded += songPage.rawCount
            if (!FavoritePaging.favoritePageIndexes(
                    loadedCount = loaded,
                    pageSize = FavoritePaging.PAGE_SIZE,
                    total = songPage.total,
                    lastBatchCount = songPage.rawCount,
                    pagesFetched = page,
                )
            ) {
                Diag.info(TAG, "歌单 $listId 拉全 $page 页 / 共 $loaded 条，未含「${song.title}」")
                return false
            }
            page++
        }
    }

    /**
     * 判断歌曲是否已在「我喜欢」里。
     *
     * ## 缓存（N11）
     *
     * 早期每次调用都 `playlistSongs(cid, pageSize = 500)` —— 为回答「这一首
     * 收藏了吗」把整张「我喜欢」拉一遍。收藏按钮接进列表后，每行一个
     * `LaunchedEffect`：20 行 = 20 次 500 条请求，既慢又必然触发上游频控。
     *
     * 现在整张结果进 [favoriteCache]，TTL 内不再重复拉；收藏/取消时就地
     * 改缓存（见 [addToFavorites] / [removeFromFavorites]），界面立刻一致。
     *
     * ## 为什么必须循环拉全（P2 用户报告的红心误判）
     *
     * 只拉第一页 500 首时，第 501 首之后根本不在缓存里 —— 明明收藏过的歌，
     * 红心显示为「未收藏」。这里改成循环拉全并合并。
     *
     * 成本可以接受，**因为这段代码只在缓存过期后才执行一次**：TTL 30 秒 +
     * 锁内 double-check，首屏 20 行并发也只有一个线程真正上网；收藏/取消
     * 就地改缓存，不会反复触发。换句话说，多出来的几页请求被摊到了
     * 「每 30 秒最多一次」的刷新里，不会变成每行一次。
     */
    fun isFavorite(song: Song): Boolean {
        val cid = favoritesCollectionId() ?: return false
        val target = favoriteKey(song)
        if (target.isBlank()) return false
        if (favoriteCache.shouldRefresh()) {
            // double-check：首屏多行并发时，只有第一个拿锁的线程真正拉取。
            synchronized(favoriteRefreshLock) {
                if (!favoriteCache.shouldRefresh()) return favoriteCache.contains(target)
                // 拉取失败（离线/风控）时保留旧缓存，不要清空 —— 否则整列表的
                // 爱心会在网络抖动时集体熄灭。
                runCatching {
                    // 注意：put 只有在循环**正常结束**后才调用。任一页抛异常都会被
                    // 这里的 runCatching 兜住并跳过 put，旧缓存原样保留（R22）。
                    // 用 rawCount 而不是 songs.size 判断翻页：被版权屏蔽的占位项
                    // 会在解析后被过滤，按解析后条数判断会提前误判「到底」。
                    val batches = ArrayList<Set<String>>()
                    var page = 1
                    var loaded = 0
                    while (true) {
                        // 这里**故意不传 listId**：默认走 gid（/playlist/track/all）。
                        // ownList（/playlist/track/all/new）虽然能拿到被版权屏蔽的曲目，
                        // 但它的 total 兜底用的是解析后 songs.size，比 rawCount 小；
                        // 「我喜欢」一旦有屏蔽占位，total 就会小于真实值，让
                        // favoriteShouldFetchNext 的 loaded >= total 提前判到底，
                        // 第 2 页永远拉不到 —— 正好是这次要修的那个坑。另外 ownList
                        // 每页还会 backfillCovers(maxLookups = 12)，20 页最多 240 次
                        // /search，压在列表热路径上也不合适。
                        val songPage = playlistSongPage(
                            cid,
                            page = page,
                            pageSize = FavoritePaging.PAGE_SIZE,
                        )
                        // 网络/解析失败时 SongPage.failed=true 而**不抛异常**，
                        // rawCount 会是 0。若不在这里拦住，循环会按「空批」正常
                        // break，接着 put(emptySet()) 把旧缓存清空 —— 整列表红心
                        // 集体熄灭。这里主动抛，让外层 runCatching 兜住并跳过 put。
                        if (songPage.failed) error("我喜欢第 " + page + " 页拉取失败")
                        val keys = HashSet<String>(songPage.rawCount.coerceAtLeast(0))
                        songPage.songs.forEach { s ->
                            s.hash.takeIf { it.isNotBlank() }?.let(keys::add)
                            s.albumAudioId.takeIf { it.isNotBlank() }?.let(keys::add)
                        }
                        batches.add(keys)
                        loaded += songPage.rawCount
                        if (!FavoritePaging.favoritePageIndexes(
                                loadedCount = loaded,
                                pageSize = FavoritePaging.PAGE_SIZE,
                                total = songPage.total,
                                lastBatchCount = songPage.rawCount,
                                pagesFetched = page,
                            )
                        ) {
                            Diag.info(TAG, "我喜欢：拉全 ${page} 页共 ${loaded} 条（合并 ${batches.size} 批）")
                            break
                        }
                        page++
                    }
                    favoriteCache.put(mergeFavoriteKeys(batches))
                }.onFailure {
                    // 不 put、不清空：旧缓存继续服务，红心不会集体熄灭（R22）。
                    Diag.warn(TAG, "我喜欢拉全失败，保留旧缓存：${it.message}")
                }
            }
        }
        return favoriteCache.contains(target)
    }

    /** 收藏判定的比对键：hash 优先，其次 albumAudioId。 */
    internal fun favoriteKey(song: Song): String =
        song.hash.ifBlank { song.albumAudioId }

    /** 作废收藏缓存（退出登录/切换账号时调用）。 */
    fun invalidateFavoriteCache() = favoriteCache.invalidate()

    // ---------------------------------------------------------------- 歌手
    /**
     * 歌手的单曲列表。
     *
     * ## 返回结构（实测 `/artist/audios`）
     *
     * `data` 是**数组**（不是常见的 `data.songs`），每项字段与榜单歌曲类似：
     * `hash` / `audio_id` / `album_id` / `trans_param.union_cover` 等。
     *
     * @param artistId 酷狗内部 author_id（搜索结果 `Singers[].id`）
     * @param sort `hot` = 按热度，其它值按时间
     */
    fun artistSongs(artistId: String, page: Int = 1, pageSize: Int = 30, sort: String = "hot"): List<Song> =
        artistSongPage(artistId, page, pageSize, sort).songs

    /**
     * 歌手单曲的一页，**额外带服务端声明的总数**（P1 歌手页拉全）。
     *
     * ## 为什么不能只看 [artistSongs] 的 List
     *
     * 原方法只返回 `List<Song>`，调用方拿到 30 首后**无从判断是否还有更多**：
     * 不知道 total，就只能靠「本页是否 == pageSize」猜。于是歌手页永远停在
     * 第一页的 30 首（用户以为歌手只有这么多歌）。
     *
     * ## total 从哪来（三个位置都要试）
     *
     * `/artist/audios` 实测把 `data` 直接给成**数组**，总数不在数组里。不同
     * 上游版本/参数下也可能返回对象形态，所以按常见命名依次探测：
     *
     * - `data.total` / `data.total_count`
     * - 顶层 `total`（`/artist/albums` 就是这种）
     *
     * 全都没有时返回 0（= 未知），调用方退化成「本页是否拉满」的保守判据。
     *
     * ## 为什么返回体不塞进 [SongPage]
     *
     * [SongPage] 的 `total` / `rawCount` 语义是为歌单的「屏蔽占位」设计的，
     * 混用会让后来人以为这里也有同一套位置语义。单独一个类型更清楚。
     *
     * @param artistId 酷狗内部 author_id
     * @param page 页码（从 1 开始）
     * @param pageSize 每页条数
     * @param sort `hot` = 按热度，其它值按时间
     */
    fun artistSongPage(
        artistId: String,
        page: Int = 1,
        pageSize: Int = 30,
        sort: String = "hot",
    ): ArtistSongPage {
        if (artistId.isBlank()) return ArtistSongPage(emptyList(), 0)
        val json = get(
            "/artist/audios",
            mapOf(
                "id" to artistId,
                "page" to page.toString(),
                "pagesize" to pageSize.toString(),
                "sort" to sort,
            ),
        ) ?: return ArtistSongPage(emptyList(), 0, failed = true)

        // data 可能是数组，也可能包在 songs/info 里
        val list = JsonLite.asArray(JsonLite.dig(json, "data"))
            ?: JsonLite.asArray(JsonLite.dig(json, "data", "songs"))
            ?: JsonLite.asArray(JsonLite.dig(json, "data", "info"))
            ?: return ArtistSongPage(emptyList(), 0, failed = json != null)

        val songs = list.mapNotNull { parseSong(it) }
        // 三个候选位置依次探测；都取不到就是 0（未知），不要编一个假总数。
        // data 在实测响应里是**数组**，asObject 会拿到 null —— 必须判空再用。
        // 用 firstPositiveIntOrZeroSkips 而不是 firstInt：占位 0 会挡住后面的真值。
        val dataObj = JsonLite.asObject(JsonLite.dig(json, "data"))
        val fromData = if (dataObj != null) firstPositiveIntOrZeroSkips(dataObj, "total", "total_count") else 0
        val total = fromData.takeIf { it > 0 }
            ?: JsonLite.asInt(JsonLite.dig(json, "total")).takeIf { it > 0 }
            ?: 0
        Diag.info(
            TAG,
            "歌手 $artistId 第 $page 页 → ${songs.size} 首（原始 ${list.size}，总数 ${if (total > 0) total else "未知"}）",
        )
        return ArtistSongPage(songs = songs, total = total, rawCount = list.size)
    }

    /** 歌手单曲一页的结果（见 [artistSongPage]）。 */
    data class ArtistSongPage(
        val songs: List<Song>,
        /** 服务端声明的总数；**0 = 未知**（该接口多数情况下不返回总数）。 */
        val total: Int,
        /** 本页原始条目数（含无法解析的条目），用于诊断。 */
        val rawCount: Int = songs.size,
        /** 请求链路是否失败（与「成功但空列表」区分，见 [SongPage.failed]）。 */
        val failed: Boolean = false,
    )

    // ---------------------------------------------------------------- 歌单 / 榜单 / 推荐

    /**
     * 「我的歌单」（只要列表；要区分失败请用 [userPlaylistsResult]）。
     *
     * @param fresh 是否绕过边车缓存。缺省按「列表刚被改过没有」自动判断
     *   （见 [userPlaylistsDirty]）；写操作之后想立刻看到结果时显式传 true。
     */
    fun userPlaylists(fresh: Boolean = userPlaylistsDirty()): List<Playlist> = userPlaylistsResult(fresh).playlists

    /**
     * 我的歌单列表的整体结果：**失败与空分开**（字段名与翻页的说明也在这里）。
     *
     * [userPlaylists] 的返回值只有列表，首页失败时只能给空列表，调用方分不清
     * 「这个账号没有歌单」和「没拿到」（网络抖动 / 登录失效 / 服务端 500）——
     * 「我的音乐」页曾因此把加载失败显示成「暂无歌单」。
     *
     * ## 字段名（实测 `/user/playlist` 的 `data.info[]`）
     *
     * ```
     * listid = 1              ← 歌单 id（不是 specialid）
     * name   = 默认收藏        ← 名称（不是 specialname）
     * count  = 5              ← **曲目数（不是 songcount）**
     * m_count= 5              ← 曲目数副本
     * pic    = http://...     ← 封面（不是 img）
     * intro  = ""             ← 简介
     * ```
     *
     * 早期实现读 `songcount` / `specialid` / `specialname` / `img`，
     * 这些都是**另一个接口**（`/user/playlist` 的旧版或移动端变体）的字段名，
     * 在这个接口里全都不存在 —— 结果歌单能列出来但曲目数恒为 0。
     * 现在每个字段都按优先级探测，两种命名都兼容。
     *
     * ## 翻页
     *
     * 接口一页只给 30 条，这里循环拉全。解析与排序在 [parseUserPlaylists]（纯函数，
     * 字段探测也在那边），续拉判定在 [userPlaylistsShouldFetchNext]，跨页去重在
     * [mergeUserPlaylists]；单页请求见 [userPlaylistPage]。
     *
     * 失败与空分开：第 1 页没拿到时 [UserPlaylistsResult.failed] 为真。只要列表的调用方用
     * [userPlaylists]；要给用户区分「没有歌单」和「没拿到」的调用方用本方法。
     *
     * @param fresh 写操作（新建 / 删除歌单）之后的重拉传 true：绕过边车缓存，
     *   否则 2 分钟内读到的还是操作之前的列表。缺省按「列表刚被改过没有」自动判断
     *   （见 [userPlaylistsDirty]）；平时进页面吃缓存。
     *
     * 拉全的结果会在内存里短时复用（2026-12-13，见 [playlistsCacheLock] 上方的说明）：
     * 被写过、换了账号、显式 `fresh`、失败或只拿到一部分时不复用。
     */
    fun userPlaylistsResult(fresh: Boolean = userPlaylistsDirty()): UserPlaylistsResult {
        val version = playlistsWriteVersion.get()
        val key = playlistsCacheKey()
        // 调用方显式要最新数据（此刻并没有「刚写过」）：它自己知道数据变了，缓存里那份不能用。
        // 脏窗口里的缺省 fresh 例外 —— 写之后已经重拉过一次的话，窗口内复用那一次的结果。
        val explicitFresh = fresh && !userPlaylistsDirty()
        synchronized(playlistsCacheLock) {
            if (!explicitFresh) {
                playlistsCache?.let { entry ->
                    if (entry.key == key && entry.version == version &&
                        System.currentTimeMillis() - entry.savedAtMs < userPlaylistsCacheTtlMs
                    ) {
                        return entry.result
                    }
                }
            }
            val fetched = fetchUserPlaylists(fresh)
            // 第 1 页失败、或者后面某页失败只拿到一部分：不缓存，下一次调用要能重试 / 补齐
            if (fetched.complete) {
                playlistsCache = PlaylistsCacheEntry(key, version, System.currentTimeMillis(), fetched.result)
            }
            return fetched.result
        }
    }

    /** [fetchUserPlaylists] 的结果：[complete] 为假表示后面某页失败、只拿到一部分。 */
    private class FetchedPlaylists(val result: UserPlaylistsResult, val complete: Boolean)

    /** 真正去拉「我的歌单」的全部页；调用方是 [userPlaylistsResult]（缓存逻辑在那边）。 */
    private fun fetchUserPlaylists(fresh: Boolean): FetchedPlaylists {
        // 首页一个参数都不传：URL 必须与旧实现完全一致，边车 apicache 按 URL 回放 2 分钟，
        // 多带任何参数都会让第一屏丢掉缓存命中。后续页只多传 page，见 [userPlaylistPage]。
        //
        // fresh=true（2026-12-12）：新建 / 删除歌单之后的重拉必须绕过缓存。缓存不认
        // 「上游数据已经变了」—— 刚删的歌单会从缓存里原样冒回来，刚建的反而看不到。
        var complete = true
        var page = userPlaylistPage(1, noCache = fresh)
        // 首页失败：返回空列表并标记失败。lastNeedsLogin / lastError 已由 get 写好，这里不碰。
        if (page.failed) {
            Diag.warn(TAG, "我的歌单第 1 页加载失败：${lastError.orEmpty()}")
            return FetchedPlaylists(UserPlaylistsResult(emptyList(), failed = true), complete = false)
        }
        // 续拉判定只认原始条数（含解析失败的条目），与 FavoritePaging 的口径一致：
        // 用解析后的条数会把「一页里有坏条目」误判成不满一页而提前停。
        var merged = mergeUserPlaylists(emptyList(), page.items)
        var loaded = page.rawCount
        val declaredTotal = page.declaredTotal
        var pages = 1
        Diag.info(TAG, "用户歌单第 $pages 页 → ${page.rawCount} 条（累计 $loaded / 声明 $declaredTotal）")
        // 最后一页是否因「没有带来新歌单」而提前停（原因见循环内）
        var stalled = false
        while (
            userPlaylistsShouldFetchNext(
                loadedCount = loaded,
                pageSize = USER_PLAYLIST_PAGE_SIZE,
                declaredTotal = declaredTotal,
                lastBatchCount = page.rawCount,
                pagesFetched = pages,
            )
        ) {
            pages += 1
            val next = userPlaylistPage(pages, noCache = fresh)
            if (next.failed) {
                // 失败不是空页：不能当「到底了」的正常结束。已拉到的歌单原样返回（R22 不丢
                // 数据），失败原因由 get 写在 lastError。上一批 isFavorite 就栽在把失败当空批。
                Diag.warn(TAG, "我的歌单第 $pages 页加载失败，保留已加载的 ${merged.size} 个：${lastError.orEmpty()}")
                // 失败的页不算「已拉到的页」：否则第 20 页失败时，触顶判定会把它误当成拉满上限
                pages -= 1
                // 只拿到一部分，这份结果不能进缓存（见 userPlaylistsResult）
                complete = false
                break
            }
            val before = merged.size
            merged = mergeUserPlaylists(merged, next.items)
            loaded += next.rawCount
            page = next
            Diag.info(TAG, "用户歌单第 $pages 页 → ${next.rawCount} 条（累计 $loaded / 声明 $declaredTotal）")
            if (next.rawCount > 0 && merged.size == before) {
                // 有原始条目却没带来任何新歌单：上游大概率不认 page 参数，每页都回同一批。
                // 不停就会一路打满 20 页上限 —— 连发 20+ 次实测会触发酷狗频控、全部返回
                // status=3（ui/ArtistPaging.kt:51-52），而首屏与长按弹层都在同步等这里返回。
                // 上游 MD3 的 loadFavoritePages 对同一接口也有这条守卫。正常的空批结束
                // （rawCount 为 0）不走这里，由既有规则安静收尾。
                Diag.warn(TAG, "我的歌单第 $pages 页没有带来新歌单，停止续拉（已加载 ${merged.size} 个）")
                stalled = true
                break
            }
        }
        // 各页各自排过序，但直接拼接会让「第 1 页的收藏」排在「第 2 页的自建」前面，
        // 所以合并后再全局排一次。
        val sorted = sortUserPlaylists(merged)
        // 触顶可诊断：只有「上限确实是停下的原因」才告警（判定见 userPlaylistStoppedByCap），
        // 正好 20 页拉完、最后一页失败、无新增即停都不报，避免和别的告警重复。
        if (userPlaylistStoppedByCap(pages, page.rawCount, loaded, declaredTotal, stalled)) {
            Diag.warn(TAG, "我的歌单已达翻页上限 ${FavoritePaging.MAX_PAGES} 页，可能仍有未加载的歌单（已加载 ${sorted.size} 个 / 声明 $declaredTotal）")
        }
        Diag.info(
            TAG,
            "我的歌单 → ${sorted.size} 个（自建 ${sorted.count { it.isOwn }}，" +
                "收藏 ${sorted.count { !it.isOwn }}）",
        )
        // 首页成功即不算失败：后面某页失败时已拉到的部分照常给出去（见循环内的处理）
        return FetchedPlaylists(UserPlaylistsResult(sorted, failed = false), complete)
    }

    /**
     * 拉「我的歌单」的第 [page] 页（[userPlaylists] 的单页步骤）。
     *
     * URL 口径：首页不传任何参数（与旧实现一致，保住边车 apicache 的 2 分钟回放）；
     * 第 2 页起只多传 `page`，不传 `pagesize` / `type` —— 让服务端继续用默认页大小，
     * 与首页同口径。[USER_PLAYLIST_PAGE_SIZE] 就是这个默认值。
     *
     * [get] 返回 null（网络 / 登录态 / 非 2xx）时 [UserPlaylistPage.failed] 置真：
     * 失败不是空页，调用方必须区别对待。
     *
     * @param noCache 绕过边车 apicache（写操作之后需要最新数据时置真）
     */
    internal fun userPlaylistPage(page: Int, noCache: Boolean = false): UserPlaylistPage {
        val params = if (page <= 1) emptyMap() else mapOf("page" to page.toString())
        val json = get("/user/playlist", params, noCache)
            ?: return UserPlaylistPage(emptyList(), 0, 0, failed = true)
        return UserPlaylistPage(
            items = parseUserPlaylists(json),
            rawCount = JsonLite.asArray(JsonLite.dig(json, "data", "info"))?.size ?: 0,
            declaredTotal = userPlaylistTotal(json),
            failed = false,
        )
    }

    /**
     * 「我的歌单」连同成败（见 [userPlaylistsResult]）。
     *
     * @property failed 第 1 页就没拿到：此时 [playlists] 必为空，**不代表用户没有歌单**。
     *   后续页失败不算（已拉到的部分照常返回），原因见 [userPlaylistsResult] 的循环。
     */
    class UserPlaylistsResult(val playlists: List<Playlist>, val failed: Boolean) {

        /**
         * 取出歌单列表；第 1 页失败时抛异常，让调用方的 Async 状态进入 Failure。
         *
         * 供「失败必须和空区分」的调用方（如「加入歌单」弹层）使用：直接读 [playlists]
         * 会把失败当成「没有自建歌单」。
         */
        fun playlistsOrFailure(): List<Playlist> {
            if (failed) throw IllegalStateException(lastError ?: "歌单列表加载失败")
            return playlists
        }
    }

    /**
     * 新建歌单（T1#1「歌单收藏按钮转正」的配套写操作）。
     *
     * ## 契约（sidecar rust playlist.rs:900 handle_add 已核实）
     *
     * `/playlist/add` 走 GET，参数：
     * - `name`：歌单名
     * - `type`：0=自建。**私有歌单也用 type=0**，私密性由 `is_pri` 表达
     *   （rust 侧 `if ptype == 0 { dm.insert("is_pri", …) }`），
     *   所以 [private] 映射到 `is_pri=1`，绝不改 type —— 传 1 会变成
     *   「收藏别人的歌单」，语义完全不同。
     *
     * 成功响应：`status=1` 且 `data.info.listid` 为新歌单 id。
     *
     * ## 为什么不复用 PlaylistManage.create
     *
     * `PlaylistManage.create` 返回三元组 (listid, gid, total_ver)，面向「歌单管理」
     * 页面（需要 gid 与版本号做后续排序）。收藏按钮只要一个 listid；且这里
     * 走同一个 [get] 管线，登录态判定、20028 需登录、超时兜底全部与其它
     * 收藏写操作一致，错误文案也统一写进 [lastError] 供 UI 展示。
     *
     * @param name 歌单名；空白名直接失败（不发请求）
     * @param private 是否私密歌单（映射为 `is_pri=1`）
     * @return 新歌单 listid；失败返回 null 并写 [lastError]
     */
    fun createPlaylist(name: String, private: Boolean = false): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            lastError = "歌单名不能为空"
            return null
        }
        if (!AuthStore.isLoggedIn) {
            lastError = "需要登录酷狗账号"
            recordAuthFailure(needsLogin = true, riskControl = false)
            return null
        }
        val params = buildCreatePlaylistParams(trimmed, private)
        // noCache=true 是必须的，不是保守：sidecar 的 apicache 按 URL 回放 2 分钟，
        // 而「新建同名歌单」两次请求的 URL 完全相同 —— 走缓存就会把第一次的
        // listid 再返回一遍，用户以为建了两个歌单其实只有一个，随后 add 全落进
        // 第一个。追加时间戳让写操作必然打到上游。
        val json = get("/playlist/add", params, noCache = true) ?: return null
        val status = JsonLite.asInt(JsonLite.dig(json, "status"), -1)
        if (status != 1) {
            val err = JsonLite.asString(JsonLite.dig(json, "error"))
                ?: JsonLite.asString(JsonLite.dig(json, "error_msg"))
                ?: JsonLite.asString(JsonLite.dig(json, "errmsg"))
                ?: "status=$status"
            lastError = "新建歌单失败：$err"
            Diag.warn(TAG, "新建歌单失败「$trimmed」：$err")
            return null
        }
        val listid = JsonLite.asString(JsonLite.dig(json, "data", "info", "listid"))
        if (listid.isNullOrBlank()) {
            // 上游偶尔 status=1 却不给 listid：当作失败，否则调用方会往
            // 一个空 id 上发 add，白白多一次写请求。
            lastError = "新建歌单成功但未返回歌单 id"
            Diag.warn(TAG, "新建歌单「$trimmed」缺少 listid")
            return null
        }
        lastError = null
        // 之后读「我的歌单」列表要绕过边车缓存（见 dirtyUntil）
        markUserPlaylistsDirty()
        Diag.info(TAG, "新建歌单「$trimmed」listid=$listid private=$private")
        return listid
    }

    /**
     * 新建歌单的请求参数（纯函数，供 KugouApi 的单测锁定契约）。
     *
     * 单独拎出来是因为 `type` / `is_pri` 的语义极易写反：type 决定
     * 「自建 vs 收藏」，is_pri 才是私密开关（见 rust playlist.rs handle_add）。
     */
    internal fun buildCreatePlaylistParams(name: String, private: Boolean): Map<String, String> =
        if (private) {
            mapOf("name" to name, "type" to "0", "is_pri" to "1")
        } else {
            mapOf("name" to name, "type" to "0")
        }

    /**
     * 歌单内的歌曲。
     *
     * ## 参数：必须传 gid，不能用 listid
     *
     * `/user/playlist` 返回的 `listid`（如 `1`）**不能**直接用于本接口 ——
     * 实测传 `listid=1` 返回 `status:0`（无数据）。必须用 gid
     * （形如 `collection_3_1072630322_1_0`）。
     *
     * 对**收藏歌单**，调用方应传 `list_create_gid`（原作者 gid）而非
     * `global_collection_id`（收藏副本 gid）—— 后者曲目可能不全，
     * 详见 [pickPlaylistGid]。
     *
     * ## 返回结构
     *
     * `data.songs[]`，每项字段：`hash` / `name` / `audio_id` / `album_id` /
     * `add_mixsongid` / `size` / `extname` / `mvhash` 等。
     * 注意歌名是 **`name`**，不是 `songname` 也不是 `filename` ——
     * [parseSong] 已覆盖。
     */
    /**
     * 歌单曲目页：曲目 + 服务端声明的总数 + **原始条数**。
     *
     * ## 为什么必须区分「解析后条数」和「原始条数」（用户反馈的严重 bug）
     *
     * 酷狗对**被版权屏蔽的曲目**会在列表里留一个占位对象：
     *
     * ```json
     * {"fileid":95,"shield":1}
     * ```
     *
     * 这类条目没有 `hash` / `album_audio_id`，[parseSong] 只能返回 null 被过滤。
     * 于是「请求 pagesize=50，原始 50 条，解析出 48 首」是**常态**。
     *
     * 早期用解析后条数（48）判断「本页是否拉满 50」→ 判定为「已到底」→
     * **第 49 首之后的歌全部拉不到**，用户看到「50 首的歌单只有 48 首」。
     *
     * 所以分页判定必须用 [total]（服务端声明的总数），
     * 判断「这页还有没有数据」必须用 [rawCount]（原始条数）。
     */
    data class SongPage(
        val songs: List<Song>,
        val total: Int,
        /** 服务端本页返回的**原始**条目数（含被屏蔽的占位项）。 */
        val rawCount: Int = songs.size,
        /** 被版权屏蔽/无效而丢弃的条目数（`shield=1` 或无取流键）。 */
        val droppedCount: Int = (rawCount - songs.size).coerceAtLeast(0),
        /**
         * 请求链路是否失败。
         *
         * **必须与「成功但空列表」区分开**（BUG-03）：`get()` 网络失败返回 null，
         * 早期直接把它折成空页，UI 只能显示「该列表暂无歌曲」——
         * 网络一抖用户就以为歌单被删了，而且没有重试入口。
         *
         * - `true`：无响应 / HTTP 非 200 / 响应体解析不出曲目数组
         * - `false`：请求成功；此时空列表就是服务端确实没歌
         */
        val failed: Boolean = false,
    )

    fun playlistSongs(globalCollectionId: String, page: Int = 1, pageSize: Int = 50): List<Song> =
        playlistSongPage(globalCollectionId, page, pageSize).songs

    /**
     * 同 [playlistSongs]，但额外返回总数与原始条数（供分页判定）。
     *
     * @param noCache 绕过边车 apicache。缺省按 [listId] 判断：这个歌单的曲目刚被改过
     *   （加歌 / 删歌，见 [dirtyUntil]）就绕过，否则照常吃缓存。
     */
    fun playlistSongPage(
        globalCollectionId: String,
        page: Int = 1,
        pageSize: Int = 50,
        listId: String = "",
        noCache: Boolean = listId.isNotBlank() && isDirty(tracksCacheKey(listId)),
    ): SongPage {
        // 有自己的数字 listid → 优先走 track/all/new（能拿到被版权屏蔽的曲目）。
        // 实测该歌单：gid 接口 118 首、/new 接口 122 首。
        if (pickPlaylistSource(listId, globalCollectionId) == PlaylistSource.OwnList) {
            ownListSongPage(listId, page, pageSize, noCache)?.let { return it }
            // /new 失败就静默回退 gid 接口，保证不空列表
        }
        return byGidSongPage(globalCollectionId, page, pageSize, noCache)
    }

    /**
     * `/playlist/track/all/new` —— 自己的歌单（用 listid）。
     *
     * 返回完整曲目信息（含被版权屏蔽的），字段与 gid 接口不同：
     * - `name` 是 `歌手 - 歌名.mp3` 复合格式，需 [splitCompositeName]
     * - `timelen` 是**毫秒**
     * - `singername` 空，歌手在 `singerinfo` 里
     */
    private fun ownListSongPage(listId: String, page: Int, pageSize: Int, noCache: Boolean = false): SongPage? {
        val json = get(
            "/playlist/track/all/new",
            mapOf(
                "listid" to listId,
                "page" to page.toString(),
                "pagesize" to pageSize.toString(),
            ),
            noCache = noCache,
        ) ?: return null
        if (JsonLite.asInt(JsonLite.dig(json, "status")) != 1) return null

        val data = JsonLite.asObject(JsonLite.dig(json, "data")) ?: return null
        val rawList = JsonLite.asArray(data["info"])
            ?: JsonLite.asArray(data["songs"])
            ?: return null
        if (rawList.isEmpty()) return SongPage(emptyList(), JsonLite.asInt(data["count"]), 0)

        val rawCount = rawList.size
        var songs = rawList.mapNotNull { parseOwnListSong(it) }
        // 补封面：/new 接口对部分歌返回空 cover（实测 122 首里 6 首）。
        // 用 hash 精确匹配搜索补图，限制次数避免拖慢首屏。
        songs = backfillCovers(songs, maxLookups = 12)
        // 2026-12-13：count 缺失或为占位 0 时按「未知」（0）处理，不再兜底成解析后的 songs.size。
        // 屏蔽占位解析后被丢掉，songs.size 小于本页原始条数；调用方按「已加载 >= total」判底，
        // 兜底成它就会在第 1 页之后提前停 —— 交接文档点名的旧缺陷，gid 接口与收藏分页都改了，
        // 只剩这一处。约定与同文件其它接口一致：total <= 0 表示未知，由满页 / 短页判断。
        val total = JsonLite.asInt(data["count"]).takeIf { it > 0 } ?: 0
        Diag.info(
            TAG,
            "歌单(listid=$listId) 第 $page 页 [own] → 解析 ${songs.size} 首（原始 $rawCount 条），总数 $total",
        )
        return SongPage(songs, total, rawCount, (rawCount - songs.size).coerceAtLeast(0))
    }

    /**
     * 给缺封面的歌曲补图（最多补 [maxLookups] 首，避免首屏卡顿）。
     *
     * 补不到就保持 null —— 界面会显示占位图，不影响播放。
     */
    private fun backfillCovers(songs: List<Song>, maxLookups: Int): List<Song> {
        // ⚠️ 判定用 isNullOrBlank，不能用 coverUrl() == null：
        // 缺图的条目光 imageUrl 是**空字符串**而不是 null，
        // coverUrl() 里 `takeIf { it.startsWith("http") }` 会返回 null，
        // 但早期版本用 imageUrl 直接判断导致整批跳过（实测无「补封面」日志）。
        val missing = songs.withIndex().filter { it.value.imageUrl.isNullOrBlank() }
        if (missing.isEmpty()) return songs
        val limit = minOf(missing.size, maxLookups)
        val patched = songs.toMutableList()
        var filled = 0
        for (i in 0 until limit) {
            val (idx, song) = missing[i]
            val url = runCatching { searchCoverByHash(song.hash, song.singer, song.title) }
                .getOrNull() ?: continue
            patched[idx] = song.copy(imageUrl = url)
            filled++
        }
        Diag.info(TAG, "补封面：${filled}/${missing.size} 首（本页最多查 $maxLookups 首）")
        return patched
    }

    /**
     * 解析 `/playlist/track/all/new` 的曲目。
     *
     * 与 [parseSong] 的区别：条目没有 `songname` / `singername`，
     * 只有复合 `name` + `timelen`(ms) + `singerinfo[]`。
     */
    // internal 而不是 private：BugProbeTest.probe02 要直接锁定 timelen 的单位
    internal fun parseOwnListSong(item: Any?): Song? {
        val obj = JsonLite.asObject(item) ?: return null
        val hash = firstString(obj, "hash", "Hash").orEmpty()
        val mixSongId = firstString(obj, "mixsongid", "MixSongID").orEmpty()
        if (hash.isBlank() && mixSongId.isBlank()) return null

        val composite = firstString(obj, "name").orEmpty()
        val (singerFromName, titleFromName) = splitCompositeName(composite)

        // 歌手：优先 singerinfo[]，其次从复合名拆出来的
        val singers = JsonLite.asArray(obj["singerinfo"]).orEmpty().mapNotNull { s ->
            val o = JsonLite.asObject(s) ?: return@mapNotNull null
            val n = firstString(o, "name", "author_name").orEmpty()
            n.takeIf { it.isNotBlank() }?.let {
                ArtistRef(name = it, id = firstString(o, "id", "author_id").orEmpty())
            }
        }
        val singer = if (singers.isNotEmpty()) singers.joinToString("、") { it.name }
        else singerFromName.ifBlank { "未知歌手" }

        // 时长：/playlist/track/all/new 的 timelen 是**毫秒**（同 /playlist/track/all，
        // 见 parseDurationSec 的单位表），一律按毫秒换算；time_length 是秒。
        //
        // 2026-12-12 之前这里写的是 `if (ms > 100_000) ms / 1000 else ms` —— 量级
        // 猜单位。100 秒以下的曲目（片段、间奏、短音效）timelen 不到 10 万，
        // 被原样当成秒：36 秒片段显示成 601:41，再被 Models.durationText 的
        // 24 小时防线兜成 --:--。这个接口的单位是确定的，不猜。
        val durationSec = run {
            val ms = firstPositiveLong(obj, "timelen")
            if (ms > 0) {
                return@run (ms / 1000L).toInt()
            }
            val sec = firstPositiveLong(obj, "time_length")
            if (sec > 0) return@run sec.toInt()
            0
        }

        val title = titleFromName.ifBlank { composite }
        // 封面优先级：cover → trans_param.union_cover。
        // 实测「この世界を愛したいんだ」cover 有值，但「别让我等待」两者皆空
        // （那种靠 CoverBackfill 用 hash 搜索补图）。
        val cover = firstString(obj, "cover", "img", "imgurl", "sizable_cover")
            ?: JsonLite.asString(JsonLite.dig(obj["trans_param"], "union_cover"))
        return Song(
            fileName = composite.ifBlank { title },
            title = title,
            singer = singer,
            hash = hash,
            durationSec = durationSec,
            imageUrl = cover,
            fileSize = firstLong(obj, "size", "file_size"),
            payType = firstInt(obj, "media_pay_type", "pay_type"),
            mediaPrivilege = firstInt(obj, "media_privilege"),
            displayFlag = JsonLite.asObject(obj["trans_param"])
                ?.let { JsonLite.asInt(it["display"], -1) } ?: -1,
            albumName = JsonLite.asString(JsonLite.dig(obj["albuminfo"], "name"))
                ?: firstString(obj, "album_name"),
            albumAudioId = firstString(obj, "album_audio_id", "mixsongid").orEmpty(),
            artistIds = singers.mapNotNull { it.id.takeIf { i -> i.isNotBlank() } },
            artists = singers,
            albumId = firstString(obj, "album_id", "AlbumID").orEmpty(),
            mixSongId = mixSongId,
            fileId = firstLong(obj, "fileid", "file_id"),
            // FM 续流游标要用（见 Song.songId 文档）
            songId = firstString(obj, "songid", "song_id", "SongId", "SongID").orEmpty(),
        )
    }

    /**
     * 探测一首歌是否真的能播放（用户需求：无版权标注）。
     *
     * ## 为什么必须实测
     *
     * 接口字段猜不出来。实测「yi_捏喜欢的音乐」：
     *
     * | 歌曲 | media_privilege | display | 实际 |
     * |---|---|---|---|
     * | ハレハレヤ | 8 | 0 | 31833 无版权 |
     * | 群青 | 10 | 0 | **成功** |
     * | 我们的歌 | 10 | 0 | 成功（收藏页解锁） |
     *
     * 同样的 privilege=10 + display=0，既有能播也有不能播。
     *
     * ## 频率限制（踩过的坑）
     *
     * 连续快速发取流请求会触发酷狗频控，**全部返回 status=3**，
     * 表现成「整个歌单都无版权」。实测 4 秒内发 20+ 次就全挂。
     * 所以调用方必须限速（见 [PROBE_INTERVAL_MS]）。
     *
     * @return 可播放性；无法判断时返回 [Playability.Unknown]
     */
    fun probePlayability(song: Song): Playability {
        val stream = streamUrl(song, "128")
        if (stream != null) return Playability.Ok
        // 拿不到直链：区分「无版权」与「频控/网络/登录问题」
        val err = lastError.orEmpty()
        val noCopyright = err.contains("版权限制") || err.contains("会员")
        return if (noCopyright) Playability.NoCopyright else Playability.Unknown
    }

    /**
     * 用 hash 搜索补封面（用户反馈「有些歌曲无法正常获取到图片」）。
     *
     * ## 为什么需要
     *
     * `/playlist/track/all/new` 对部分歌曲返回空 `cover`（实测 122 首里 6 首），
     * `album/detail` 对这类歌也是空图。但用**歌名搜索**能命中同一首：
     *
     * ```
     * 别让我等待 - 苏蓝冰 | Image=http://imge.kugou.com/stdmusic/{size}/… | FileHash=D61D892D…（与目标一致）
     * ```
     *
     * 所以补图策略：用「歌手 + 歌名」搜一次，**只接受 FileHash 完全匹配**的结果，
     * 避免把同名不同版本的封面安到别的歌上。
     *
     * @return 封面 URL（含 `{size}` 占位）；找不到返回 null
     */
    fun searchCoverByHash(hash: String, singer: String, title: String): String? {
        if (hash.isBlank() || title.isBlank()) return null
        // ⚠️ 只用**歌名**搜，不要拼歌手：实测「斯奈、刘茜悦 别让我等待」
        // 命中 0 条，而单搜「别让我等待」能命中 10 条并含目标 hash
        // （酷狗搜索对多歌手串匹配很差）。命中后靠 FileHash 精确校验。
        val json = get("/search", mapOf("keywords" to title, "page" to "1", "pagesize" to "10"))
            ?: return null
        val lists = JsonLite.asArray(JsonLite.dig(json, "data", "lists")).orEmpty()
        for (item in lists) {
            val obj = JsonLite.asObject(item) ?: continue
            val fileHash = firstString(obj, "FileHash", "hash", "FileHashLow").orEmpty()
            if (!fileHash.equals(hash, ignoreCase = true)) continue
            val img = firstString(obj, "Image", "img", "sizable_cover")
                ?: JsonLite.asString(JsonLite.dig(obj["trans_param"], "union_cover"))
            if (!img.isNullOrBlank()) return img
        }
        return null
    }

    /** `/playlist/track/all` —— 任意歌单（用 gid）；屏蔽曲目只回占位。 */
    private fun byGidSongPage(
        globalCollectionId: String,
        page: Int,
        pageSize: Int,
        noCache: Boolean = false,
    ): SongPage {
        if (globalCollectionId.isBlank()) return SongPage(emptyList(), 0, 0)
        val json = get(
            "/playlist/track/all",
            mapOf(
                "id" to globalCollectionId,
                "page" to page.toString(),
                "pagesize" to pageSize.toString(),
            ),
            noCache = noCache,
        ) ?: return SongPage(emptyList(), 0, 0, failed = true)

        val list = JsonLite.asArray(JsonLite.dig(json, "data", "songs"))
            ?: JsonLite.asArray(JsonLite.dig(json, "data", "info"))
            ?: return SongPage(emptyList(), 0, 0, failed = true)

        val rawCount = list.size
        val songs = list.mapNotNull { parseSong(it) }
        val total = firstInt(
            JsonLite.asObject(JsonLite.dig(json, "data", "list_info")).orEmpty(),
            "count",
            "song_count",
        ).takeIf { it > 0 }
            ?: JsonLite.asInt(JsonLite.dig(json, "data", "total"))
        val dropped = (rawCount - songs.size).coerceAtLeast(0)
        Diag.info(
            TAG,
            "歌单 $globalCollectionId 第 $page 页 → 解析 ${songs.size} 首" +
                if (dropped > 0) "（原始 $rawCount 条，${dropped} 条被屏蔽/无效已跳过）" else "（原始 $rawCount 条）" +
                "，声明总数 $total",
        )
        return SongPage(songs, total, rawCount, dropped)
    }

    /**
     * 榜单列表。
     *
     * 实测响应：`data.info[]`，每项含 `rankid` / `rankname` / `imgurl` / `songcount`。
     * 少数字段可能缺失，全部走容错取值。
     */
    fun ranks(): List<Rank> {
        val json = get("/rank/list", emptyMap()) ?: return emptyList()
        val info = JsonLite.dig(json, "data", "info")
        val ranks = JsonLite.asArray(info).orEmpty().mapNotNull { item ->
            val obj = JsonLite.asObject(item) ?: return@mapNotNull null
            val id = firstString(obj, "rankid", "rankId", "id") ?: return@mapNotNull null
            Rank(
                id = id,
                name = firstString(obj, "rankname", "rankName", "name") ?: "未命名榜单",
                coverUrl = firstString(obj, "imgurl", "bannerurl", "img", "cover"),
                songCount = firstInt(obj, "songcount", "songCount", "song_num"),
            )
        }
        Diag.info(TAG, "榜单列表 → ${ranks.size} 个")
        return ranks
    }

    /**
     * 榜单内的歌曲列表。
     *
     * ## 响应结构（实测）
     *
     * 歌曲数组可能在 `data.songlist` / `data.list` / `data.songs` 之一 ——
     * 上游 `rank.rs` 里有同款探测逻辑，这里保持一致的顺序。
     * 早期实现只读 `data.info`（那是**榜单列表**用的字段，不是歌曲），
     * 所以永远拿到空列表，导致「排行榜内列表无法点击」。
     */
    fun rankSongs(rankId: String, page: Int = 1, pageSize: Int = 50): List<Song> =
        rankSongPage(rankId, page, pageSize).songs

    /**
     * 榜单歌曲的一页 —— 额外返回**原始条数**与**服务端声明的总数**（供分页判定）。
     *
     * ## 为什么要单独一个方法（P1 榜单拉全）
     *
     * [rankSongs] 只回 `List<Song>`，调用方拿不到两件对分页很关键的信息：
     *
     * 1. **原始条数**：列表里可能有版权屏蔽占位（`{"fileid":95,"shield":1}`），
     *    解析时被丢弃。于是「请求 50 条只解析出 47 首」是常态；若用解析后的
     *    条数判断「不满页 → 到底」，第 48 首之后的歌就永远拉不到（歌单侧
     *    同一个坑见 [SongPage.rawCount] 的注释）。
     * 2. **总数**：有的话分页判定最准。
     *
     * ## total 字段是**探测**出来的，不是假设
     *
     * 实测上游 `/openapi/kmr/v2/rank/audio` 的 `data` 下主要是歌曲数组
     * （`songlist`/`list`/`songs`），未见列表接口那种 `list_info.count`。
     * 但不同端/不同榜单版本可能带 `data.total`/`total_songs`，所以这里按
     * 「有就用、没有就是 0」的方式取：**取不到不臆造**，调用方会退回
     * 「满页续拉」的判据。字段名实测记录见 `RankPagingTest` 与交付报告。
     */
    fun rankSongPage(rankId: String, page: Int = 1, pageSize: Int = 50): SongPage {
        val json = get(
            "/rank/audio",
            mapOf("rankid" to rankId, "page" to page.toString(), "pagesize" to pageSize.toString()),
        ) ?: return SongPage(emptyList(), 0, 0, failed = true)

        val candidates = listOf("songlist", "list", "songs", "info")
        val list = candidates.firstNotNullOfOrNull { JsonLite.asArray(JsonLite.dig(json, "data", it)) }
            ?: return SongPage(emptyList(), 0, 0, failed = true)

        val rawCount = list.size
        val songs = list.mapNotNull { parseSong(it) }
        // 总数探测：先看 data 下的 total/total_songs，再看 list_info.count（少数版本会带）。
        // 取不到就是 0 —— 不猜、不兜底成 rawCount（那会把「未知」伪装成「已知」，
        // 分页会当场停在第 1 页）。
        val total = firstInt(
            JsonLite.asObject(JsonLite.dig(json, "data", "list_info")).orEmpty(),
            "count",
            "song_count",
        ).takeIf { it > 0 }
            ?: firstInt(JsonLite.asObject(JsonLite.dig(json, "data")).orEmpty(), "total", "total_songs")
        val dropped = (rawCount - songs.size).coerceAtLeast(0)
        Diag.info(
            TAG,
            "榜单 $rankId 第 $page 页 → 解析 ${songs.size} 首" +
                if (dropped > 0) "（原始 $rawCount 条，$dropped 条被屏蔽/无效已跳过）" else "（原始 $rawCount 条）" +
                "，声明总数 $total",
        )
        return SongPage(songs, total, rawCount, dropped)
    }

    /**
     * 每日推荐。
     *
     * ## 响应结构（实测 Rust 版 `/everyday/recommend`）
     *
     * ```
     * { "status":1, "data": { "song_list": [ ... 30 首 ... ] } }
     * ```
     *
     * 注意 `song_list` 里的歌曲字段是 **snake_case**，与搜索结果的 PascalCase 不同：
     * `filename` / `songname` / `hash` / `timelen` / `pay_type` / `album_id`。
     * [parseSong] 两种命名都兼容。
     *
     * 早期实现读的是 `data.songs` 与 `data.info`，两个都不存在，
     * 于是永远返回空列表 —— 这正是「每日推荐无法获取」的原因。
     */
    fun dailyRecommend(): List<Song> {
        val json = get("/everyday/recommend", emptyMap()) ?: return emptyList()

        // 三种可能的容器名，按优先级探测，兼容不同上游版本。
        val candidates = listOf("song_list", "songs", "info")
        val list = candidates.firstNotNullOfOrNull { JsonLite.asArray(JsonLite.dig(json, "data", it)) }
            ?: return emptyList()

        val songs = list.mapNotNull { parseSong(it) }
        Diag.info(TAG, "每日推荐 → ${songs.size} 首")
        return songs
    }

    // ---------------------------------------------------------------- 登录

    data class QrKey(val key: String, val imageBase64: String)

    fun qrKey(): QrKey? {
        // 加随机参数绕过服务端 2 分钟缓存 —— 否则会反复拿到同一个已过期的 key。
        val json = get("/login/qr/key", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val key = JsonLite.asString(JsonLite.dig(json, "data", "qrcode")) ?: return null
        val img = JsonLite.asString(JsonLite.dig(json, "data", "qrcode_img")).orEmpty()
        return QrKey(key, img)
    }

    /**
     * 轮询扫码状态。
     *
     * @return `status`：0 过期 / 1 等待扫码 / 2 待确认 / 4 成功。
     *         成功时同时返回 token、userid、nickname。
     */
    data class QrStatus(
        val status: Int,
        val token: String?,
        val userId: String?,
        val nickname: String?,
    )

    fun qrCheck(key: String): QrStatus? {
        val json = get("/login/qr/check", mapOf("key" to key)) ?: return null
        val data = JsonLite.dig(json, "data")
        return QrStatus(
            status = JsonLite.asInt(JsonLite.dig(data, "status")),
            token = JsonLite.asString(JsonLite.dig(data, "token")),
            userId = JsonLite.asString(JsonLite.dig(data, "userid")),
            nickname = JsonLite.asString(JsonLite.dig(data, "nickname")),
        )
    }

    // ------------------------------------------------- 第三方扫码登录（微信 / QQ）

    data class WxQrCreateResult(val uuid: String, val imageBase64: String)

    /** 调用 Rust 边车 `/login/wx/create` 生成微信开放平台（概念版）授权二维码。 */
    fun wxQrCreate(): WxQrCreateResult? {
        val json = get("/login/wx/create", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val uuid = JsonLite.asString(JsonLite.dig(json, "uuid"))?.takeIf { it.isNotBlank() } ?: return null
        val img = JsonLite.asString(JsonLite.dig(json, "qrcode", "qrcodebase64"))
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return WxQrCreateResult(uuid = uuid, imageBase64 = img)
    }

    /** 微信扫码状态：408 等待、404 已扫待确认、403 拒绝、402 过期、405 成功（带 wxCode）。 */
    data class WxQrStatus(val errcode: Int, val wxCode: String?)

    fun wxQrCheck(uuid: String): WxQrStatus? {
        val json = get("/login/wx/check", mapOf("uuid" to uuid, "_t" to System.nanoTime().toString())) ?: return null
        val code = JsonLite.asInt(JsonLite.dig(json, "wx_errcode"), -1)
        val wxCode = JsonLite.asString(JsonLite.dig(json, "wx_code"))?.takeIf { it.isNotBlank() }
        return WxQrStatus(errcode = code, wxCode = wxCode)
    }

    data class OpenplatLoginResult(
        val token: String,
        val userId: String,
        val nickname: String?,
        val vipToken: String?,
    )

    /** 用微信 `wx_code` 调用 `/login/openplat` 换取酷狗登录态。 */
    fun wxOpenplatLogin(code: String): OpenplatLoginResult? {
        val json = get("/login/openplat", mapOf("code" to code, "_t" to System.nanoTime().toString())) ?: return null
        if (JsonLite.asInt(JsonLite.dig(json, "status")) != 1) return null
        val data = JsonLite.dig(json, "data")
        val token = JsonLite.asString(JsonLite.dig(data, "token"))?.takeIf { it.isNotBlank() } ?: return null
        val userId = JsonLite.asString(JsonLite.dig(data, "userid"))?.takeIf { it.isNotBlank() } ?: return null
        val nickname = JsonLite.asString(JsonLite.dig(data, "nickname"))?.takeIf { it.isNotBlank() }
        val vipToken = JsonLite.asString(JsonLite.dig(data, "vip_token"))?.takeIf { it.isNotBlank() }
        return OpenplatLoginResult(token = token, userId = userId, nickname = nickname, vipToken = vipToken)
    }

    /** QQ 扫码会话上下文（来自 `/login/qq/qr/create` 根级扁平字段）。 */
    data class QqQrSession(
        val imageBase64: String,
        val qrsig: String,
        val ptqrtoken: String,
        val ptLoginSig: String,
        val ptOpenloginData: String,
        val xloginUrl: String,
        val cookie: String,
    )

    fun qqQrCreate(): QqQrSession? {
        val json = get("/login/qq/qr/create", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val img = JsonLite.asString(JsonLite.dig(json, "qrcode"))?.takeIf { it.isNotBlank() } ?: return null
        val qrsig = JsonLite.asString(JsonLite.dig(json, "qrsig"))?.takeIf { it.isNotBlank() } ?: return null
        val ptqrtoken = JsonLite.asString(JsonLite.dig(json, "ptqrtoken"))?.takeIf { it.isNotBlank() } ?: return null
        val ptLoginSig = JsonLite.asString(JsonLite.dig(json, "pt_login_sig")).orEmpty()
        val ptOpenloginData = JsonLite.asString(JsonLite.dig(json, "pt_openlogin_data")).orEmpty()
        val xloginUrl = JsonLite.asString(JsonLite.dig(json, "xlogin_url")).orEmpty()
        val cookie = JsonLite.asString(JsonLite.dig(json, "cookie")).orEmpty()
        return QqQrSession(
            imageBase64 = img,
            qrsig = qrsig,
            ptqrtoken = ptqrtoken,
            ptLoginSig = ptLoginSig,
            ptOpenloginData = ptOpenloginData,
            xloginUrl = xloginUrl,
            cookie = cookie,
        )
    }

    /** QQ 扫码轮询结果：进行中时为 wait / scanned / expired / blocked / error；成功时带登录凭据。 */
    data class QqQrCheckResult(
        val state: String,
        val message: String,
        val login: OpenplatLoginResult? = null,
    )

    fun qqQrCheck(session: QqQrSession): QqQrCheckResult? {
        val json = get(
            "/login/qq/qr/check",
            mapOf(
                "qrsig" to session.qrsig,
                "ptqrtoken" to session.ptqrtoken,
                "pt_login_sig" to session.ptLoginSig,
                "pt_openlogin_data" to session.ptOpenloginData,
                "xlogin_url" to session.xloginUrl,
                "cookie" to session.cookie,
                "_t" to System.nanoTime().toString(),
            ),
        ) ?: return null
        // 登录成功时 Rust 直接返回 openplat_login 的 { status: 1, data: { token, userid, ... } }
        if (JsonLite.asInt(JsonLite.dig(json, "status")) == 1) {
            val data = JsonLite.dig(json, "data")
            val token = JsonLite.asString(JsonLite.dig(data, "token"))?.takeIf { it.isNotBlank() }
            val userId = JsonLite.asString(JsonLite.dig(data, "userid"))?.takeIf { it.isNotBlank() }
            if (token != null && userId != null) {
                val nickname = JsonLite.asString(JsonLite.dig(data, "nickname"))?.takeIf { it.isNotBlank() }
                val vipToken = JsonLite.asString(JsonLite.dig(data, "vip_token"))?.takeIf { it.isNotBlank() }
                return QqQrCheckResult(
                    state = "success",
                    message = "登录成功",
                    login = OpenplatLoginResult(token, userId, nickname, vipToken),
                )
            }
        }
        val state = JsonLite.asString(JsonLite.dig(json, "status")).orEmpty().ifBlank { "error" }
        val msg = JsonLite.asString(JsonLite.dig(json, "msg")).orEmpty()
        return QqQrCheckResult(state = state, message = msg)
    }

    /** 本机已登录的桌面版 QQ 账号条目。 */
    data class QqQuickAccount(val uin: String, val nickname: String)

    /** 本机桌面版 QQ 快捷登录探测结果。 */
    data class QqQuickProbeResult(
        val accounts: List<QqQuickAccount>,
        val ptLocalTk: String,
        val port: Int,
        val message: String,
    )

    /** 探测本机桌面版 QQ（4301 / 4300 端口）已登录的账号列表。 */
    fun qqQuickUins(): QqQuickProbeResult? {
        val json = get("/login/qq/quick/uins", mapOf("_t" to System.nanoTime().toString())) ?: return null
        val tk = JsonLite.asString(JsonLite.dig(json, "pt_local_tk")).orEmpty()
        val port = JsonLite.asInt(JsonLite.dig(json, "port"), 4301)
        val msg = JsonLite.asString(JsonLite.dig(json, "msg")).orEmpty()
        val rawAccounts = JsonLite.asArray(JsonLite.dig(json, "accounts")).orEmpty()
        val accounts = rawAccounts.mapNotNull { item ->
            val uin = JsonLite.asString(JsonLite.dig(item, "uin"))?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val nickname = JsonLite.asString(JsonLite.dig(item, "nickname"))?.takeIf { it.isNotBlank() } ?: uin
            QqQuickAccount(uin = uin, nickname = nickname)
        }
        return QqQuickProbeResult(accounts = accounts, ptLocalTk = tk, port = port, message = msg)
    }

    /** 发起本机桌面版 QQ 快捷登录（pt_get_st + ptlogin2 jump → 换取酷狗登录态）。 */
    fun qqQuickLogin(uin: String, ptLocalTk: String, port: Int): Pair<OpenplatLoginResult?, String?> {
        val json = get(
            "/login/qq/quick/login",
            mapOf(
                "uin" to uin,
                "pt_local_tk" to ptLocalTk,
                "port" to port.toString(),
                "_t" to System.nanoTime().toString(),
            ),
        ) ?: return null to (lastError ?: "请求本机 QQ 快捷登录失败")
        if (JsonLite.asInt(JsonLite.dig(json, "status")) == 1) {
            val data = JsonLite.dig(json, "data")
            val token = JsonLite.asString(JsonLite.dig(data, "token"))?.takeIf { it.isNotBlank() }
            val userId = JsonLite.asString(JsonLite.dig(data, "userid"))?.takeIf { it.isNotBlank() }
            if (token != null && userId != null) {
                val nickname = JsonLite.asString(JsonLite.dig(data, "nickname"))?.takeIf { it.isNotBlank() }
                val vipToken = JsonLite.asString(JsonLite.dig(data, "vip_token"))?.takeIf { it.isNotBlank() }
                return OpenplatLoginResult(token, userId, nickname, vipToken) to null
            }
        }
        val msg = JsonLite.asString(JsonLite.dig(json, "msg"))
            ?.takeIf { it.isNotBlank() }
            ?: "QQ 快捷登录未返回有效凭据，请改用下方 QQ 扫码"
        return null to msg
    }

    // ------------------------------------------------- 登录态维护（P0/P1）

    /**
     * 刷新登录态得到的登录信息。
     *
     * `login_by_token` 响应不带昵称，[nickname] 恒为 null；字段保留是为与
     * 扫码成功路径的结构对齐，调用方（[tryRefreshLogin]）负责保留现有昵称。
     */
    data class RefreshedLogin(
        val token: String,
        val userId: String,
        val vipToken: String?,
        val nickname: String?,
    )

    /**
     * 解析 `GET /login/token`（rust 边车 handle_token → 酷狗 /v5/login_by_token）的响应。
     *
     * 上游约定（md3 `_tryRefreshToken`，kugou_api_client.dart:3977）：
     * `status==1` 且 `data.token` 与 `data.userid` 同时存在才算刷新成功；
     * `vip_token` 缺失不影响。业务失败被 rust 包成 `status:0`（HTTP 502），
     * 本函数对 HTTP 状态不敏感——只看 JSON 内容。
     * 纯函数不触网，单测直接喂 [JsonLite.parse] 的结果。
     */
    internal fun parseRefreshResponse(json: Any?): RefreshedLogin? {
        val obj = JsonLite.asObject(json) ?: return null
        if (JsonLite.asInt(obj["status"]) != 1) return null
        val data = JsonLite.asObject(obj["data"]) ?: return null
        val token = JsonLite.asString(data["token"])?.takeIf { it.isNotBlank() } ?: return null
        val userId = JsonLite.asString(data["userid"])?.takeIf { it.isNotBlank() } ?: return null
        val vipToken = JsonLite.asString(data["vip_token"])?.takeIf { it.isNotBlank() }
        return RefreshedLogin(token, userId, vipToken, nickname = null)
    }

    /** 登录态相关的响应类别（见 [classifyAuthBody]）。 */
    internal enum class AuthFailure {
        /** 与登录态无关（正常响应，或别的业务错误）。 */
        None,

        /** 登录态失效：token 过期或被踢（error_code 20017 / 20018），重新登录可解。 */
        LoginExpired,

        /**
         * 风控：errcode 20028 / 「本次请求需要验证」。账号已登录时要的是验证码，
         * 不是重新登录（见 [lastRiskControl]）。
         */
        RiskControl,
    }

    /** 判定登录态相关的错误码。容忍冒号两侧的空白；`200280` 之类更长的码不算。 */
    private val LOGIN_EXPIRED_RE = Regex("\"error_code\"\\s*:\\s*2001[78](?![0-9])")
    private val RISK_CODE_RE = Regex("\"errcode\"\\s*:\\s*20028(?![0-9])")

    /**
     * 响应体属于哪一类登录态问题。纯函数，供 [get] / [post] 与单测共用。
     *
     * - `errcode 20028` / 「本次请求需要验证」→ [AuthFailure.RiskControl]
     * - `error_code 20017` / `20018` → [AuthFailure.LoginExpired]
     */
    internal fun classifyAuthBody(body: String): AuthFailure = when {
        RISK_CODE_RE.containsMatchIn(body) || body.contains("本次请求需要验证") -> AuthFailure.RiskControl
        LOGIN_EXPIRED_RE.containsMatchIn(body) -> AuthFailure.LoginExpired
        else -> AuthFailure.None
    }

    /** 从 20028 风控响应体提取验证事件 ID（ssaCode / eventid），供客户端拉起腾讯滑块验证。 */
    internal fun extractRiskEventId(body: String): String? {
        val root = runCatching { JsonLite.parse(body) }.getOrNull() ?: return null
        return listOf(
            JsonLite.asString(JsonLite.dig(root, "ssaCode")),
            JsonLite.asString(JsonLite.dig(root, "eventid")),
            JsonLite.asString(JsonLite.dig(root, "data", "ssaCode")),
            JsonLite.asString(JsonLite.dig(root, "data", "eventid")),
        ).firstOrNull { !it.isNullOrBlank() }
    }

    /**
     * 响应体是否为「登录态有问题」（风控或失效都算）。纯函数，供单测共用。
     *
     * 历史上这个判定不区分风控与失效，一律按「需要重新登录」处理；
     * 现在内部走 [classifyAuthBody]，本函数保留给只关心「要不要拦下」的调用方。
     */
    internal fun needsLoginBody(body: String): Boolean =
        classifyAuthBody(body) != AuthFailure.None

    /**
     * 凭证类字段的键名（不区分大小写，子串匹配）：写日志前要把它们的值抹掉。
     *
     * 2026-12-13 补了后半截（N，日志脱敏复核）：歌词的 `accesskey`、二次验证的 `verifycode`、
     * 扫码登录的 `qrcode`（就是轮询用的 key，拿到它的人可以在用户确认后领走 token）、
     * `password` / `pwd`。匹配是子串匹配，多抹无害。
     */
    private val SENSITIVE_KEY_RE = Regex(
        "(?i)token|cookie|secret|userid|user_id|session|sign|dfid|passw|pwd|access_?key|verify_?code|qrcode",
    )

    /**
     * 以内联参数形式出现的凭证：地址里的 `?token=…`、`&signature=…`，Cookie 里的 `; userid=…`
     * （2026-12-13）。键名匹配管不到它们 —— **带签名的取流地址是作为 `url` 这类普通字段的值**
     * 出现的，键名一点都不可疑。
     */
    private val SENSITIVE_PARAM_RE =
        Regex("(?i)([?&;][ \\t]*(?:[\\w.-]*token|signature|sig|access_?key|dfid|userid|user_id)=)[^&;\"\\s\\\\]+")

    /** `"键":"值"` 或 `"键":数字`，捕获「到值之前」与「值之后」两段（用展开循环写法，避免 Java 正则 `(?:a|b)*` 在超长 JSON 字符串上触发 StackOverflowError）。 */
    private val JSON_FIELD_RE = Regex("(\"[^\"]*\"\\s*:\\s*)(\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\"|-?[0-9][0-9.eE+-]*)")

    /** 日志里上游回复的最大长度：够看清错误码与文案，又不会把整个列表灌进日志。 */
    private const val LOG_BODY_LIMIT = 300

    /**
     * 把上游回复整理成可以写进日志的样子：凭证字段的值换成 `***`，超长截断。
     *
     * 酷狗的回包里通常没有 token，但「通常」不是保证 —— 交接文档对风控提示那条
     * 特别叮嘱「需确认日志里不含 token」。宁可多抹，不可漏一个。
     *
     * 先抹字段、再抹地址里的参数、最后才截断：截断之后再抹，半个凭证就漏出去了。
     */
    internal fun redactForLog(body: String): String {
        val redacted = JSON_FIELD_RE.replace(body) { m ->
            val key = m.groupValues[1]
            if (SENSITIVE_KEY_RE.containsMatchIn(key)) "${key}\"***\"" else m.value
        }
        val scrubbed = SENSITIVE_PARAM_RE.replace(redacted) { m -> m.groupValues[1] + "***" }
        return if (scrubbed.length > LOG_BODY_LIMIT) scrubbed.take(LOG_BODY_LIMIT) + "…" else scrubbed
    }

    /** [checkAuth] 的结论。 */
    private sealed class AuthCheck {
        /** 与登录态无关：照常处理这条响应。 */
        object Pass : AuthCheck()

        /** 登录态有问题且没能自动恢复：[lastError] / [lastNeedsLogin] / [lastRiskControl] 已写好，调用方返回失败。 */
        object Blocked : AuthCheck()

        /** 登录态已自动刷新，[retried] 是用新凭证重发原请求的结果。 */
        class Refreshed(val retried: Any?) : AuthCheck()
    }

    /**
     * 检查一条响应是不是登录态问题，并按类别处置（[get] 与 [post] 共用）。
     *
     * - 风控且已登录：标记 [lastRiskControl]，**不刷新 token**（同样会被拦下，白发两次请求）；
     * - 风控且未登录：就是「没登录」，标记 [lastNeedsLogin]；
     * - 登录态失效：先自动刷新一次，成功则用 [retry] 重发原请求并返回其结果；
     *   刷新失败标记 [lastNeedsLogin]。
     *
     * @param retry token 自动刷新成功后调用（实现里必须关掉 allowRefresh，防递归）
     * @param staleToken 这条请求**发出去时**带的 token：刷新逻辑靠它认出「之后已被别人换过」
     */
    private fun checkAuth(
        body: String,
        code: Int,
        path: String,
        allowRefresh: Boolean,
        staleToken: String?,
        retry: () -> Any?,
    ): AuthCheck {
        when (classifyAuthBody(body)) {
            AuthFailure.RiskControl -> {
                if (AuthStore.isLoggedIn) {
                    val eventId = extractRiskEventId(body)
                    if (!eventId.isNullOrBlank()) lastRiskEventId = eventId
                    recordAuthFailure(needsLogin = false, riskControl = true)
                    lastError = RISK_CONTROL_MESSAGE
                    Diag.warn(TAG, "$path 触发酷狗风控（HTTP $code，eventid=${eventId ?: "无"}），上游回复：${redactForLog(body)}")
                } else {
                    Diag.warn(TAG, "$path 需要先登录（HTTP $code）")
                    markNeedsLogin()
                }
                return AuthCheck.Blocked
            }
            AuthFailure.LoginExpired -> {
                // P0 token 自动刷新：失效时先用现有 token 换新一次。成功 → 重写
                // AuthStore 并重试原请求；失败 → 保持「需要登录」，由 UI 引导重新扫码。
                if (allowRefresh && tryRefreshLogin(staleToken)) {
                    Diag.info(TAG, "$path 登录态已自动刷新，重试原请求")
                    return AuthCheck.Refreshed(retry())
                }
                recordAuthFailure(needsLogin = true, riskControl = false)
                lastError = "登录已失效，请重新扫码登录"
                Diag.warn(TAG, "$path 登录态已失效（HTTP $code），自动刷新未成功")
                return AuthCheck.Blocked
            }
            AuthFailure.None -> {
                recordAuthFailure(needsLogin = false, riskControl = false)
                return AuthCheck.Pass
            }
        }
    }

    /**
     * 拼请求地址。参数顺序固定：业务参数 → token / userid → 绕缓存的时间戳。
     *
     * 没有任何参数时返回不带 `?` 的地址。
     */
    private fun buildUrl(base: String, path: String, params: Map<String, String>, noCache: Boolean): String {
        val parts = ArrayList<String>(params.size + 3)
        params.entries.forEach { (k, v) -> parts.add("${enc(k)}=${enc(v)}") }
        AuthStore.token?.let { if (it.isNotBlank()) parts.add("token=${enc(it)}") }
        AuthStore.userId?.let { if (it.isNotBlank()) parts.add("userid=${enc(it)}") }
        // noCache：追加时间戳让 URL 必然不同，配合 x-apicache-bypass 头
        // 绕过 rust apicache 的 2 分钟回放（对齐 MD3 的 noCache 语义）
        if (noCache) parts.add("t=${System.currentTimeMillis()}")
        return base + path + if (parts.isEmpty()) "" else "?" + parts.joinToString("&")
    }

    /**
     * 带上 User-Agent 与登录态 cookie。
     *
     * 登录态同时走 cookie：部分接口只认 cookie 不认 query。
     * vip_token：VIP 账号取流音质依赖它（上游 md3 同款，kugou_api_client.dart:227）。
     */
    private fun HttpURLConnection.applyAuth() {
        setRequestProperty("User-Agent", "KugouLite-SPW")
        val cookie = buildString {
            AuthStore.token?.let { append("token=$it; ") }
            AuthStore.userId?.let { append("userid=$it; ") }
            AuthStore.vipToken?.let { append("vip_token=$it; ") }
        }
        if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie.trim())
    }

    /**
     * 用现有 token 换新 token（P0 自动刷新 / P1 手动导入共用）。
     *
     * 显式传参而不是读 [AuthStore]：手动导入要校验的是**用户输入**的
     * token/userid 真伪，不是当前登录态。noCache=true：刷新结果绝不能吃
     * 边车 apicache 的旧响应。
     */
    fun refreshLogin(token: String, userId: String): RefreshedLogin? {
        if (token.isBlank() || userId.isBlank()) return null
        val body = getJsonAllowBizError(
            "/login/token",
            mapOf("token" to token, "userid" to userId),
            noCache = true,
        ) ?: return null
        return parseRefreshResponse(body.body)
    }

    /** 刷新防并发重入：多个线程同时撞上 20017 时只发一次刷新请求。 */
    private val refreshLock = Any()

    // ---------------------------------------------------------------- 行为开关与单测注入点（2026-12-13）

    /**
     * 自动刷新退避用的时钟（毫秒）。生产是系统时钟；单测注入固定时钟，退避用例不必真等。
     */
    @Volatile
    internal var refreshClockForTest: () -> Long = { System.currentTimeMillis() }

    /** 刷新失败退避的上限（毫秒）。 */
    private const val REFRESH_BACKOFF_MAX_MS = 60_000L

    /** 自动刷新连续失败 [failures] 次之后，下一次尝试至少要隔多久：2 秒起每次翻倍，60 秒封顶。 */
    internal fun refreshBackoffMs(failures: Int): Long =
        (2_000L shl (failures - 1).coerceIn(0, 5)).coerceAtMost(REFRESH_BACKOFF_MAX_MS)

    /** 单测隔离用：清掉自动刷新的退避状态，并把注入的时钟换回系统时钟。 */
    internal fun resetRefreshStateForTest() {
        synchronized(refreshLock) {
            refreshFailedKey = null
            refreshFailures = 0
            refreshFailedAtMs = 0L
        }
        refreshClockForTest = { System.currentTimeMillis() }
    }

    /** 「快速失败」判定窗口的默认值（毫秒），见 [fastFailRetryWindowMs]。 */
    const val DEFAULT_FAST_FAIL_RETRY_MS = 3_000L

    /** [fastFailRetryWindowMs]：请求从发出到拿到 5xx 不超过这个时长才算「快速失败」。 */
    @Volatile
    internal var fastFailRetryWindowMs: Long = DEFAULT_FAST_FAIL_RETRY_MS

    /** 幂等读白名单（5xx 时允许原样重发一次的端点），见 [retriesOnServerError]。 */
    private val RETRYABLE_READ_PATHS = setOf(
        "/search", "/song/url", "/search/lyric", "/lyric", "/album/detail", "/album/songs",
        "/artist/audios", "/artist/detail", "/artist/albums", "/user/playlist",
        "/playlist/track/all", "/playlist/track/all/new", "/playlist/tags", "/top/playlist",
        "/rank/list", "/rank/audio", "/everyday/recommend", "/recommend/songs", "/home/discover",
        "/top/song", "/top/album", "/user/history", "/everyday/history", "/everyday/style/recommend",
        "/search/hot", "/search/suggest", "/search/special", "/search/album", "/search/artist",
        "/song/ranking", "/server/now", "/user/vip/detail", "/kmr/audio/mv", "/video/detail", "/video/url",
        "/personal/fm",
    )

    /**
     * 这个请求是不是「幂等读」：只有白名单里的端点才算，且 `/personal/fm` 带 `action`（反馈上报）是写。
     * 写请求即使走 GET 也一律不算 —— 原样重发一次可能建两个歌单、关注两次。
     */
    internal fun retriesOnServerError(path: String, params: Map<String, String>): Boolean =
        path in RETRYABLE_READ_PATHS && "action" !in params

    /**
     * 这条 5xx 回包是不是「边车自己没把请求送达上游」：request.rs 的 `transport_error` /
     * `transport_error_with`，HTTP 502 + `{"status":0,"msg":…}`，不带 error_code。
     *
     * 2026-12-13 把「快速失败的 5xx」收窄到这一种。此前只看状态码，幂等读的任何 5xx 都原样再发一遍 ——
     * 可上游给的错误是**确定的结论**（带 error_code，即使 HTTP 是 500），既有契约一直是「失败即停、不再多打」
     * （「我的歌单」后续页失败立即停，UserPlaylistPagingTest 逐条数着请求数）。按状态码重试，
     * 那些用例里每次失败都多出一次请求，全部变红。
     */
    internal fun isTransportErrorBody(code: Int, body: String): Boolean {
        if (code != 502) return false
        val root = runCatching { JsonLite.asObject(JsonLite.parse(body)) }.getOrNull() ?: return false
        return (root["status"] as? Number)?.toLong() == 0L &&
            root.containsKey("msg") &&
            !root.containsKey("error_code") &&
            !root.containsKey("errcode")
    }

    /**
     * 「快速失败的 5xx」：幂等读、状态码 5xx、而且从发出到拿到回包没超过 [fastFailRetryWindowMs]。
     * 只重试一次，且只对这类失败重试（2026-12-13，主控证据 N-G1）。
     *
     * 边车空闲后第一个上游请求会**立刻**失败：连接池里那条连接早被对端悄悄关掉，请求写进去
     * 当场报错（request.rs `do_send` 出错 → `transport_error` → 502），下一个请求换到新连接就好。
     * 真机 2026-12-12 22:52:31，空闲 27 分钟后的第一个请求 `/search/lyric` 立刻 502，用户这一首
     * 就没有歌词。根因在边车，Kotlin 侧能做的就是把这一下原样补发一次。
     *
     * 为什么要卡时长：慢失败（上游超时，边车 20 秒才回 502）再等一轮，只会让切歌取词这种
     * 同步路径多卡十几秒 —— 那种交给调用方自己的退避重试。
     */
    private fun isFastServerError(path: String, params: Map<String, String>, code: Int, body: String, sentAtNanos: Long): Boolean =
        code in 500..599 &&
            retriesOnServerError(path, params) &&
            isTransportErrorBody(code, body) &&
            (System.nanoTime() - sentAtNanos) / 1_000_000L < fastFailRetryWindowMs

    /** 「我的歌单」整份结果在内存里复用的默认时长（毫秒），见 [userPlaylistsCacheTtlMs]。 */
    const val DEFAULT_USER_PLAYLISTS_CACHE_MS = 30_000L

    /** [userPlaylistsCacheTtlMs]：「我的歌单」结果复用多久；单测可调（调成 0 即每次都重拉）。 */
    @Volatile
    internal var userPlaylistsCacheTtlMs: Long = DEFAULT_USER_PLAYLISTS_CACHE_MS

    /** 读超时的默认值（毫秒），见 [readTimeoutMs]。 */
    const val DEFAULT_READ_TIMEOUT_MS = 12_000L

    /**
     * 上报类请求（听歌上报 / 播放历史上传）专用的读超时，见 [reportReadTimeoutMs]。
     * 2026-12-17：边车 `/v2/post` 单段从 10 秒放宽到 20 秒；35 秒给「建会话已快速完成 + post 20 秒」留足余量。
     */
    const val REPORT_READ_TIMEOUT_MS = 35_000L


    /** [readTimeoutMs]：普通请求的读超时（毫秒）；单测调小以验证慢回包分支，不必真等十几秒。 */
    @Volatile
    internal var readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS

    /** [reportReadTimeoutMs]：上报类请求的读超时（毫秒）；单测可调。 */
    @Volatile
    internal var reportReadTimeoutMs: Long = REPORT_READ_TIMEOUT_MS

    /**
     * 这条请求该用多长的读超时（毫秒）。
     *
     * 上报类请求单独给（2026-12-13，CSCC）：边车处理 `/user/listen/report` 要先建会话，
     * 三段各用 20 秒超时（`/v2/post` 2026-12-17 从 10 秒放宽）；`/playhistory/upload` 是 20 秒。
     * 普通的 12 秒读超时比边车建会话一段的最长等待还短 —— 边车空闲后第一个上游请求卡住时，
     * Kotlin 12 秒就报 `Read timed out` 走人，边车还在替它等到 20 秒，调用方 2 秒后的重试
     * 于是和上一发重叠在同一把会话上。这两条上报跑在专用单线程上，等久一点不会卡到任何人，
     * 所以让它们等到边车自己给出结论。根因（空闲连接不探活、失败即丢会话）在边车，这里不改。
     */
    private val REPORT_PATHS = setOf("/user/listen/report", "/playhistory/upload")

    internal fun readTimeoutMsFor(path: String): Long =
        if (path in REPORT_PATHS) reportReadTimeoutMs else readTimeoutMs

    /**
     * 最近一次自动刷新失败（2026-12-13，主控证据 N-G3「登录失效风暴」）：失败时的登录态键、
     * 连续失败次数、失败时刻（毫秒）。三者只在 [refreshLock] 内读写。
     *
     * 早期刷新失败没有任何退避：`/login/token` 回了一小时 HTML，期间 68 次刷新失败 ——
     * 每个撞上失效的请求都原样再打一次，并发时逐线程各打一次。
     */
    private var refreshFailedKey: String? = null
    private var refreshFailures = 0
    private var refreshFailedAtMs = 0L

    /**
     * 退避状态按「边车地址 + 旧 token」记：换了 token（重新登录 / 手动导入）立刻不受影响。
     * 带上边车地址是为了单测隔离（每个用例一个假边车端口）；生产里边车换端口只发生在重启之后。
     */
    private fun refreshStateKey(): String = "${SidecarManager.baseUrl}|${AuthStore.token}"

    /**
     * 自动刷新当前登录态：成功则重写 [AuthStore]（保留昵称）并返回 true。
     *
     * [staleToken] 是**这条失效请求发出去时**带的 token（见 [get] / [post] 里的 `tokenSent`）。
     *
     * 2026-12-13 之前这里写的是「synchronized + 双检查」，但双检查比的是锁里现读的
     * `AuthStore.token` 和两行之前由它算出的 `oldToken` —— 永远相等，是死代码。
     * 于是三个请求同时撞上 20017 时会刷新三次：第一个线程刷完，后两个各拿「刚刷新出来的
     * token」再刷一次；第一个线程还在用旧结果重试，token 已经被换了两轮。
     */
    private fun tryRefreshLogin(staleToken: String?): Boolean = synchronized(refreshLock) {
        // ① 这条请求发出之后登录态已经被别人换过（另一个线程刷新过、用户重新登录或退出）：
        //    不再刷新，调用方直接用当前登录态重试。
        if (AuthStore.token != staleToken) return true
        // ② 同一个旧 token 刚刷新失败、还在退避期内：不再对它逐请求重发 /login/token
        val key = refreshStateKey()
        if (key == refreshFailedKey &&
            refreshClockForTest() - refreshFailedAtMs < refreshBackoffMs(refreshFailures)
        ) {
            Diag.info(TAG, "token 自动刷新处于退避期（已连续失败 $refreshFailures 次），本次不再刷新")
            return false
        }
        val oldToken = AuthStore.token?.takeIf { it.isNotBlank() } ?: return false
        val oldUserId = AuthStore.userId?.takeIf { it.isNotBlank() } ?: return false
        val refreshed = refreshLogin(oldToken, oldUserId)
        if (refreshed == null) {
            // 上游拒绝、边车无响应、回了非 JSON（N-G3）都算失败：记下来，按退避再来
            refreshFailedKey = key
            refreshFailures += 1
            refreshFailedAtMs = refreshClockForTest()
            Diag.info(
                TAG,
                "token 自动刷新失败（上游拒绝或边车无响应），保持需要登录状态" +
                    "（连续第 $refreshFailures 次，${refreshBackoffMs(refreshFailures) / 1000} 秒后才再试）",
            )
            return false
        }
        // ③ 刷新请求在途期间登录态被别人动过（退出登录 / 重新扫码 / 手动导入）：这次的结果属于
        //    **旧**登录态。存回去会把用户刚退出的账号又救活，或把新登录的账号覆盖成旧的。丢弃。
        if (AuthStore.token != oldToken) {
            Diag.info(TAG, "token 自动刷新完成，但登录态在刷新期间已被更改，丢弃这次刷新结果")
            return false
        }
        refreshFailedKey = null
        refreshFailures = 0
        AuthStore.save(refreshed.token, refreshed.userId, AuthStore.nickname, refreshed.vipToken)
        Diag.info(TAG, "token 自动刷新成功：用户 ${AuthStore.nickname ?: refreshed.userId}")
        return true
    }

    /**
     * 手动导入 token（P1）：保存前先经 [refreshLogin] 校验真伪。
     *
     * 校验失败**绝不落盘**（返回 null，[lastError] 置「token 无效」供 UI 展示）；
     * 校验通过时落盘的是**刷新后的新 token**（服务端可能下发了新凭证），
     * 并返回 userid 供 UI 展示。
     *
     * @param verify 注入点：默认打真实接口，单测传假实现秒级验证编排逻辑。
     */
    fun importManualToken(
        token: String,
        userId: String,
        verify: (String, String) -> RefreshedLogin? = ::refreshLogin,
    ): String? {
        if (token.isBlank() || userId.isBlank()) {
            lastError = "token 与 userid 不能为空"
            return null
        }
        val refreshed = verify(token.trim(), userId.trim()) ?: run {
            lastError = "token 无效"
            Diag.warn(TAG, "手动导入校验失败，不落盘")
            return null
        }
        // 昵称只在同一个账号内沿用（2026-12-13）：手动导入走的是 login_by_token，回包不带昵称。
        // 早期一律抄 AuthStore.nickname —— 导入的是另一个账号时，新账号顶着旧账号的名字显示，
        // 日志里的「用户 X」也跟着错。
        val keptNickname = AuthStore.nickname.takeIf { AuthStore.userId == userId.trim() }
        AuthStore.save(refreshed.token, userId.trim(), keptNickname, refreshed.vipToken)
        recordAuthFailure(needsLogin = false, riskControl = false)
        lastError = null
        Diag.info(TAG, "手动导入 token 已通过校验并保存：用户 ${AuthStore.nickname ?: userId}")
        return userId.trim()
    }

    // ---------------------------------------------------------------- 底层

    /**
     * 把任意接口返回的歌曲对象解析成 [Song]。
     *
     * ## 为什么字段名有这么多种
     *
     * 酷狗不同接口返回的歌曲字段命名**不统一**（实测）：
     *
     * | 接口 | 命名风格 | 歌名字段 | 取流键 |
     * |---|---|---|---|
     * | `/search` | PascalCase | `OriSongName` | `FileHash` |
     * | `/everyday/recommend` | snake_case | `songname` | `hash` |
     * | `/rank/audio` | snake_case | `songname` | **无 hash**，用 `album_audio_id` |
     *
     * 所以这里按「先 PascalCase、后 snake_case」的顺序逐个探测。
     * **不要**只按一种命名写死 —— 那会导致某些列表永远为空。
     *
     * ## 榜单歌曲的特殊之处
     *
     * `/rank/audio` 的歌曲对象**根本没有 hash 字段**，只有：
     * `audio_id` / `album_audio_id` / `album_id`。实测
     * `GET /song/url?album_audio_id=967249675` 能直接拿到 CDN 直链，
     * 所以 hash 为空时保留 `albumAudioId` 作为替代取流键。
     * hash 和 albumAudioId 都没有的条目直接丢弃（无法播放，不该出现在列表里）。
     */
    private fun parseSong(item: Any?): Song? {        val obj = JsonLite.asObject(item) ?: return null

        // hash_128：刷歌推荐（/home/discover）song_info 的 hash 字段名。
        // 早期只找 hash/FileHash → Song.hash 空 → 歌词 key 回退 album_audio_id →
        // /search/lyric 对 album_audio_id 404 → 整个区块点歌没有歌词（取流不受影响）。
        val hash = firstString(obj, "FileHash", "hash", "File_hash", "filehash", "hash_128").orEmpty()
        val albumAudioId = firstString(
            obj,
            "album_audio_id",
            "albumAudioId",
            "album_audioid",
            "mixsongid",
            "MixSongID",
            "EMixSongID",
        ).orEmpty()

        // 两个取流键都没有 => 这首歌点不了，不要放进列表。
        if (hash.isBlank() && albumAudioId.isBlank()) return null

        val rawName = firstString(
            obj, "FileName", "filename", "ori_audio_name", "OriSongName", "name", "audio_name",
        ) ?: "未知曲目"

        // 歌名字段因接口而异：
        //   /search             OriSongName（纯歌名）
        //   /everyday/recommend songname（纯歌名）
        //   /playlist/track/all **name**，格式是「歌手 - 歌名」
        //   /artist/audios      **audio_name**（纯歌名）+ author_name（歌手）
        //
        // 所以对 name 这种复合格式，要拆出歌名部分；同时下面 singer 也会
        // 从 name 里拆 —— 歌单接口**没有单独的歌手字段**。
        val composite = firstString(obj, "name")?.takeIf { it.contains(" - ") }

        val title = firstString(
            obj, "OriSongName", "songname", "SongName", "official_songname", "audio_name",
        )
            ?: composite?.substringAfter(" - ")?.trim()?.takeIf { it.isNotBlank() }
            ?: rawName

        val fileName = if (rawName == title && composite == null) {
            // 没有「歌手 - 歌名」结构时，用 title 兜底
            title
        } else {
            rawName
        }

        val singer = firstString(obj, "SingerName", "singername", "singer_name", "author_name")
            ?: JsonLite.asArray(obj["Singers"]).orEmpty()
                .mapNotNull { JsonLite.asString(JsonLite.asObject(it)?.get("name")) }
                .joinToString("、")
                .ifBlank {
                    JsonLite.asArray(obj["authors"]).orEmpty()
                        .mapNotNull { JsonLite.asString(JsonLite.asObject(it)?.get("author_name")) }
                        .joinToString("、")
                }
                // 歌单接口：从「歌手 - 歌名」里拆歌手
                .ifBlank { composite?.substringBefore(" - ")?.trim().orEmpty() }
                .ifBlank { "未知歌手" }

        val size = firstLong(obj, "FileSize", "filesize", "file_size", "size")

        // 歌手 ID：搜索接口在 Singers[].id，也可能是 SingerId 数组或单值
        val artistIds = buildList {
            JsonLite.asArray(obj["Singers"]).orEmpty().forEach { item ->
                JsonLite.asString(JsonLite.asObject(item)?.get("id"))
                    ?.takeIf { it.isNotBlank() }
                    ?.let { add(it) }
            }
            if (isEmpty()) {
                JsonLite.asArray(obj["SingerId"]).orEmpty().forEach { item ->
                    JsonLite.asString(item)?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
            if (isEmpty()) {
                firstString(obj, "SingerId", "author_id")?.let { add(it) }
            }
        }

        // 结构化的逐位歌手列表，让界面上每个名字单独可点。
        //
        // 优先用 Singers[]（含 name + id）；其次 authors[]；
        // 都没有就把拼接好的 singer 字符串按「、」拆开（此时没有 id，
        // 名字照常显示但不可点）。
        val artists = buildList {
            JsonLite.asArray(obj["Singers"]).orEmpty().forEach { item ->
                val o = JsonLite.asObject(item) ?: return@forEach
                val name = JsonLite.asString(o["name"])?.trim().orEmpty()
                if (name.isNotBlank()) {
                    add(ArtistRef(name = name, id = JsonLite.asString(o["id"]).orEmpty()))
                }
            }
            if (isEmpty()) {
                JsonLite.asArray(obj["authors"]).orEmpty().forEach { item ->
                    val o = JsonLite.asObject(item) ?: return@forEach
                    val name = JsonLite.asString(o["author_name"])?.trim().orEmpty()
                    if (name.isNotBlank()) {
                        add(
                            ArtistRef(
                                name = name,
                                id = JsonLite.asString(o["author_id"])
                                    ?: JsonLite.asString(o["id"]).orEmpty(),
                            ),
                        )
                    }
                }
            }
            if (isEmpty() && singer != "未知歌手") {
                // 只有拼接字符串可用：拆开后都不带 id。
                //
                // 分隔符只有酷狗自己拼接多歌手用的「、」「/」「,」「，」。
                // 「&」**不是**分隔符（2026-12-12，交接文档遗留缺陷）：Simon & Garfunkel、
                // Mumford & Sons 这类组合名里它就是名字的一部分，拆开就成了两位
                // 查无此人、也不可点的「歌手」。宁可整串当一个歌手显示。
                singer.split('、', '/', ',', '，')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { add(ArtistRef(name = it)) }
            }
        }

        return Song(
            fileName = fileName,
            title = title,
            singer = singer,
            hash = hash,
            durationSec = parseDurationSec(obj, size),
            imageUrl = firstString(obj, "Image", "img", "album_image", "transparent_url")
                ?: JsonLite.asString(JsonLite.dig(obj["trans_param"], "union_cover")),
            fileSize = size,
            payType = firstInt(obj, "PayType", "pay_type"),
            mediaPrivilege = firstInt(obj, "media_privilege", "mediaPrivilege", "privilege"),
            displayFlag = JsonLite.asObject(obj["trans_param"])
                ?.let { JsonLite.asInt(it["display"], -1) } ?: -1,
            albumName = firstString(obj, "AlbumName", "album_name", "remark"),
            albumAudioId = albumAudioId,
            artistIds = artistIds,
            artists = artists,
            albumId = firstString(obj, "album_id", "AlbumID", "albumid").orEmpty(),
            mixSongId = firstString(obj, "mixsongid", "mix_song_id", "MixSongID").orEmpty(),
            fileId = firstLong(obj, "fileid", "file_id", "FileID"),
            // FM 续流游标要用（见 Song.songId 文档）。
            // 注意 songid 在 JSON 里常是**数字**（如 318.0），asString 会经
            // numberToPlainString 转成 "318"，不要改成只认字符串的写法。
            songId = firstString(obj, "songid", "song_id", "SongId", "SongID").orEmpty(),
        )
    }

    /**
     * 解析时长，统一成**秒**。
     *
     * ## 单位不一致（实测）
     *
     * | 接口 | 字段 | 单位 | 样例 |
     * |---|---|---|---|
     * | `/search` | `Duration` | 秒 | 299 |
     * | `/playlist/track/all` | `timelen` | **毫秒** | 270027 |
     *
     * ## 为什么不能只靠量级判断
     *
     * 最初用「> 100000 视为毫秒」，但歌单里有大量**几十秒的片段**
     * （如「青柠 (36秒片段)」`timelen=36101`），36101 < 100000 会被
     * 误判成 36101 秒 → 渲染出 `601:41` 这种荒谬时长。
     *
     * 现在用**文件大小交叉校验**：mp3 的码率下限约 32 kbps，
     * 所以「秒数 × 4000 字节/秒」是保守上界。若换算出的秒数对应的大小
     * 远超实际文件，就说明这个数值是毫秒。
     *
     * @param fileSize 同一对象里的 `size` 字段（字节），没有则传 0
     */
    private fun parseDurationSec(obj: Map<String, Any?>, fileSize: Long): Int {
        // ⚠️ 字段名四种风格都要覆盖（各接口不一致，漏一个就显示 --:--）：
        //   /search              timeLength
        //   /playlist/track/all  timelen（毫秒）
        //   /everyday/recommend  **time_length**（秒）—— 真机验证踩到：只找 timelen
        //                        时每日推荐全部显示 --:--
        //   /everyday/style/recommend、/user/history 的 info  timelen（毫秒）
        val raw = firstPositiveIntOrZeroSkips(
            obj,
            // ⚠️ 各接口风格全覆盖；后面的音质后缀键（G14）与高品质键补齐收藏页
            // 歌单的缺失——裸键缺失或为 0 时这些才是真值。
            "Duration", "duration", "timelen", "timeLength", "time_length", "timelength",
            "timelength_128", "timelength_320", "timelength_flac", "timelength_high",
            "HQDuration", "SuperDuration", "duration_128", "duration_320",
        )
        if (raw <= 0) return 0

        // 有文件大小时用它交叉校验（N02）。
        //
        // 早期用 `raw > fileSize / 4000`（≈32kbps 下限）判断单位，对低码率
        // 长音频会误判：300 秒 / 400KB（约 10kbps，语音评书常见）算出
        // `300 > 100` → 走毫秒分支 → 300/1000 = 0 秒 → 界面 `--:--`。
        //
        // 正确做法：两种解释各算一个「隐含码率」，取更合理的那一个。
        // 若 raw 当秒，码率 = fileSize / raw；若当毫秒，码率 = fileSize / (raw/1000)。
        // 音频码率下限约 4kbps（0.5 KB/s），低于它的解释显然不成立。
        if (fileSize > 0) {
            val asSec = raw.toLong()
            val asMs = raw.toLong() / 1000
            // 0.5 KB/s ≈ 4kbps，再低不可能是有效音频
            val minBytesPerSec = 500L
            val secPlausible = asSec > 0 && fileSize / asSec >= minBytesPerSec
            val msPlausible = asMs > 0 && fileSize / asMs >= minBytesPerSec
            return when {
                // 只有一种解释成立
                secPlausible && !msPlausible -> asSec.toInt()
                msPlausible && !secPlausible -> asMs.toInt()
                // 两种都成立（极短高码率 / 极长低码率）：按量级取更常见的
                secPlausible && msPlausible -> if (raw > 100_000) asMs.toInt() else asSec.toInt()
                // 两种都不成立：保持原值，宁可显示可疑数字也不要归零
                else -> raw
            }
        }

        // 没有文件大小：退回量级判断（100000 秒 ≈ 27 小时）
        return if (raw > 100_000) raw / 1000 else raw
    }

    // 可见性放宽到 internal（原本 private，firstInt / firstLong 同理）：UserPlaylistPaging 的纯函数要用同一份字段探测，复制一份会出现两套口径。
    /** 按顺序取第一个非空字符串字段。 */
    internal fun firstString(obj: Map<String, Any?>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { JsonLite.asString(obj[it])?.takeIf { s -> s.isNotBlank() } }

    internal fun firstInt(obj: Map<String, Any?>, vararg keys: String): Int =
        keys.firstNotNullOfOrNull { k -> obj[k]?.let { JsonLite.asInt(it) } } ?: 0

    /**
     * 按顺序取第一个 **正数** 整型字段（G14）：0/负数/空串（asInt 归 0）一律跳过。
     *
     * 裸键（timelen 等）在 VIP/受限曲目上常见「占位 0」，会挡住后面的音质后缀键
     * （timelength_128 等）真值——firstInt 的「取第一个非 null」语义在这里是错的。
     * 仿 [firstPositiveLong]（N02 先例）。
     */
    private fun firstPositiveIntOrZeroSkips(obj: Map<String, Any?>, vararg keys: String): Int =
        keys.firstNotNullOfOrNull { k ->
            obj[k]?.let { JsonLite.asInt(it) }?.takeIf { it > 0 }
        } ?: 0

    internal fun firstLong(obj: Map<String, Any?>, vararg keys: String): Long =
        keys.firstNotNullOfOrNull { k -> obj[k]?.let { JsonLite.asLong(it) } } ?: 0L

    /**
     * 按顺序取第一个**正数**字段（N20）。
     *
     * 与 [firstLong] 的区别：0 / 空串 / 非数字都视为「不可用」，继续尝试下一个键。
     * 上游常给 `time_length: ""`，若按「键是否存在」判定就会遮蔽后面有效的
     * `timelen`，导致整页时长变 `--:--`。
     */
    private fun firstPositiveLong(obj: Map<String, Any?>, vararg keys: String): Long =
        keys.firstNotNullOfOrNull { k ->
            obj[k]?.let { JsonLite.asLong(it) }?.takeIf { it > 0L }
        } ?: 0L

    /**
     * 供同包内的其它 API 单元（如 [WelfareApi]）复用的 POST 入口。
     *
     * [post] 是 private 的：它承担登录态注入、`20028/20017/20018`
     * 的「需要登录」判定、超时与异常兜底这一整套策略，不能复制第二份
     * —— 复制出去后任何一处修了另一处就漏。所以只开一个 internal 的
     * 薄壳，把同一套行为借出去。
     */
    internal fun postRaw(path: String, params: Map<String, String> = emptyMap()): Any? =
        post(path, params)

    /**
     * 供同包内的其它 API 单元（如 [DiscoverApi]）复用的 GET 入口。
     *
     * [get] 是 private 的：它承担了登录态注入、`20028/20017/20018`
     * 的「需要登录」判定、超时与异常兜底这一整套策略，不能复制第二份
     * —— 复制出去后任何一处修了另一处就漏。所以只开一个 internal 的
     * 薄壳，把同一套行为借出去。
     *
     * @return 解析后的 JSON 树（结构见 [JsonLite]）；失败返回 null，
     *         失败原因写在 [lastError] / [lastNeedsLogin]
     */
    internal fun getRaw(path: String, params: Map<String, String> = emptyMap(), noCache: Boolean = false): Any? =
        get(path, params, noCache)

    /**
     * 福利模块专用：**非 2xx 也保留解析后的 JSON body**。
     *
     * ## 为什么要有这个入口（签到「请求无响应」的根因）
     *
     * rust 边车复刻了参考实现（MD3Music 本地服务器 / KuGouMusicApi）的错误封装：
     * 上游业务错误（`status=0` 或 `error_code!=0`，例如 131001 今日已领取、
     * 30002 广告次数用光、130012 听歌已领、20028 需二次验证）会被包装成
     * **HTTP 502 + 原始 JSON body** 返回（见 `request.rs::create_request` 的
     * `body_is_error` → `answer.status = 502` 分支）。真机日志铁证：
     * ```
     * [api] /youth/day/vip 返回 502：{"status":0,"error_code":131001}
     * [welfare] sign → ✗ 签到请求无响应，请稍后重试
     * ```
     * MD3 的 dio `_post` 在 DioException catch 里返回 `e.response.data`，
     * 所以 MD3 仍能读到 error_code 判「今日已领取 → 继续 upgrade → 签到成功」；
     * 而 [post]/[get] 对非 2xx 一律 return null，error_code 全部丢失。
     * 本入口与 MD3 的 `_getAllowNonOk`/`_post` catch 语义对齐：
     * 只要有可解析的 JSON 就返回，HTTP 状态码一并带上。
     *
     * 注意与 [get]/[post] 的两个刻意差异：
     * 1. 不做 20017/20018「需要登录」拦截——福利模块要自己看到 20018
     *    才能给用户「登录已过期」文案（与 MD3 一致）。
     * 2. body 不可解析/无响应仍返回 null 并写 [lastError]，网络异常同样兜底。
     */
    internal class UpstreamBody(val httpStatus: Int, val body: Any?) {
        /**
         * 20028 二次验证事件 id：rust 边车在业务错误的 502 body 里注入
         * `edt/sid/ssaCode`（等价参考实现 request.js 的行为），MD3 前端读的
         * 就是这个 `ssaCode` 字段。
         */
        val ssaCode: String
            get() = JsonLite.asString(JsonLite.dig(body, "ssaCode")).orEmpty()
    }

    /** POST 版 [UpstreamBody]（福利签到两步全走它）。参数拼 query，与 [post] 同构。 */
    internal fun postJsonAllowBizError(
        path: String,
        params: Map<String, String> = emptyMap(),
    ): UpstreamBody? {
        val http = SidecarManager.baseUrl
        if (http == null) {
            lastError = SIDECAR_DOWN_ERROR
            Diag.warn(TAG, "边车未就绪，跳过 $path")
            return null
        }
        val query = buildString {
            append(params.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" })
            AuthStore.token?.let { if (it.isNotBlank()) append("&token=${enc(it)}") }
            AuthStore.userId?.let { if (it.isNotBlank()) append("&userid=${enc(it)}") }
            // 写请求固定带时间戳（2026-12-13，N）：边车 apicache 的键是 host + url、不分方法，
            // 而这个入口是福利模块四个写 POST 的唯一通道。同一天同一账号的两次签到 URL 完全
            // 相同，不带戳的话 2 分钟内的第二次根本到不了上游。
            append("&t=${System.currentTimeMillis()}")
        }
        val full = "$http$path" + if (query.isBlank()) "" else "?$query"

        var conn: HttpURLConnection? = null
        return try {
            conn = (URI(full).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMsFor(path).toInt()
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("User-Agent", "KugouLite-SPW")
                // 与 [post] 同一条纪律：写请求既不读缓存也不写缓存（2026-12-13 补，此前漏了）
                setRequestProperty("x-apicache-bypass", "1")
                setRequestProperty("Content-Length", "0")
                val cookie = buildString {
                    AuthStore.token?.let { append("token=$it; ") }
                    AuthStore.userId?.let { append("userid=$it; ") }
                }
                if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie.trim())
            }
            conn.outputStream.use { }
            parseUpstreamBody(conn, path)
        } catch (e: IOException) {
            lastError = "网络错误：${e.message}"
            Diag.warn(TAG, "$path 网络错误：${e.message}")
            null
        } catch (e: RuntimeException) {
            lastError = "请求处理失败：${e.javaClass.simpleName}"
            Diag.warn(TAG, "$path 运行时异常：${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * GET 版 [UpstreamBody]。[noCache]=true 时带 `x-apicache-bypass` + `t=` 戳
     * （对齐 MD3 `getVerifyInfo`/`verifyUserInfo` 的 noCache=true：验证码状态
     * 决不能吃边车 120s apicache 的旧响应）。
     */
    internal fun getJsonAllowBizError(
        path: String,
        params: Map<String, String> = emptyMap(),
        noCache: Boolean = false,
    ): UpstreamBody? {
        val http = SidecarManager.baseUrl
        if (http == null) {
            lastError = SIDECAR_DOWN_ERROR
            Diag.warn(TAG, "边车未就绪，跳过 $path")
            return null
        }
        val query = buildString {
            append(params.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" })
            AuthStore.token?.let { if (it.isNotBlank()) append("&token=${enc(it)}") }
            AuthStore.userId?.let { if (it.isNotBlank()) append("&userid=${enc(it)}") }
            if (noCache) append("&t=${System.currentTimeMillis()}")
        }
        val full = "$http$path" + if (query.isBlank()) "" else "?$query"

        var conn: HttpURLConnection? = null
        return try {
            conn = (URI(full).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMsFor(path).toInt()
                requestMethod = "GET"
                setRequestProperty("User-Agent", "KugouLite-SPW")
                if (noCache) {
                    setRequestProperty("x-apicache-bypass", "1")
                    setRequestProperty("Cache-Control", "no-cache")
                }
                val cookie = buildString {
                    AuthStore.token?.let { append("token=$it; ") }
                    AuthStore.userId?.let { append("userid=$it; ") }
                }
                if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie.trim())
            }
            parseUpstreamBody(conn, path)
        } catch (e: IOException) {
            lastError = "网络错误：${e.message}"
            Diag.warn(TAG, "$path 网络错误：${e.message}")
            null
        } catch (e: RuntimeException) {
            lastError = "请求处理失败：${e.javaClass.simpleName}"
            Diag.warn(TAG, "$path 运行时异常：${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 读取并解析响应体（2xx 用输入流，其余用错误流），非 2xx 不再丢弃。 */
    private fun parseUpstreamBody(conn: HttpURLConnection, path: String): UpstreamBody? {
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        if (text.isBlank()) {
            lastError = "空响应"
            Diag.warn(TAG, "$path 返回 $code（空响应体）")
            return null
        }
        val json = try {
            JsonLite.parse(text)
        } catch (e: JsonLite.Malformed) {
            lastError = "响应不是有效 JSON：${e.message}"
            Diag.warn(TAG, "$path 响应解析失败：${e.message}")
            return null
        }
        return UpstreamBody(code, json)
    }

    private fun get(
        path: String,
        params: Map<String, String>,
        noCache: Boolean = false,
        allowRefresh: Boolean = true,
        canRetry: Boolean = true,
    ): Any? {
        // 2026-12-17：lastNeedsLogin / lastRiskControl 永远只描述「最近一次调用」。
        // 旧实现只在 checkAuth 里更新它们：本轮若是 IOException / 边车未就绪 / 运行时异常，
        // checkAuth 根本不会跑，上一轮留下的 true 就会被 streamUrl 当成「这次登录失效」，
        // 跳过收藏页解锁轮（甚至在取流时多判一次失败）。每个请求入口先清零本轮标记。
        //
        // 2026-12-19：清的同时也清「本次调用的结论」（[AuthOutcome]）。只清全局量是不够的 ——
        // 那正是这次的缺陷：另一个线程的这次清零会把正在飞的那次调用已判定的登录失效 / 风控抹掉。
        // 每条请求都清（含 5xx 重试、刷新后重发的递归）：上一条请求的结论不该留给下一条；
        // 公开入口（[withAuthOutcome]）收尾时才把结论同步给全局量。
        recordAuthFailure(needsLogin = false, riskControl = false)
        val http = SidecarManager.baseUrl
        if (http == null) {
            lastError = SIDECAR_DOWN_ERROR
            Diag.warn(TAG, "边车未就绪，跳过 $path")
            return null
        }
        // 这条请求发出去时带的 token：回来若报登录失效，刷新逻辑据此认出「之后已被别人换过」
        val tokenSent = AuthStore.token

        val full = buildUrl(http, path, params, noCache)

        var conn: HttpURLConnection? = null
        return try {
            val sentAtNanos = System.nanoTime()
            conn = (URI(full).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMsFor(path).toInt()
                requestMethod = "GET"
                // 绕过 rust apicache（server.rs 按此头跳过缓存命中），配合 query 里的 t= 戳
                if (noCache) setRequestProperty("x-apicache-bypass", "1")
                applyAuth()
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""

            // 登录 / 验证失败的判定（分类与处置见 checkAuth）。
            //
            // - `20028`：本次请求需要验证。未登录时取流就是它；**已登录**时是风控
            // - `20017` / `20018`：**登录态失效**（token 过期或被踢）。
            //   实测 `/user/playlist` 与 `/user/detail` 在 token 过期时返回
            //   `{"status":0,"error_code":20017}` 且 HTTP 502。
            //
            // 早期只判 20028，导致 token 过期时 UI 显示「暂无歌单」，
            // 用户会以为账号里真的没有歌单。
            when (val auth = checkAuth(body, code, path, allowRefresh, tokenSent) {
                get(path, params, noCache, allowRefresh = false)
            }) {
                AuthCheck.Blocked -> return null
                is AuthCheck.Refreshed -> return auth.retried
                AuthCheck.Pass -> {}
            }

            if (code !in 200..299) {
                lastError = "服务返回 $code"
                // 上游回复脱敏后再记（2026-12-13）：读请求的非 2xx 此前只记状态码，
                // 排查「边车空闲后第一个请求 502」时看不到边车到底回了什么。
                Diag.warn(TAG, "$path 返回 $code：${redactForLog(body)}")
                if (canRetry && isFastServerError(path, params, code, body, sentAtNanos)) {
                    Diag.info(TAG, "$path 返回 $code（快速失败），原样重试一次")
                    return get(path, params, noCache, allowRefresh, canRetry = false)
                }
                return null
            }

            if (body.isBlank()) {
                lastError = "空响应"
                return null
            }
            JsonLite.parse(body)
        } catch (e: IOException) {
            lastError = "网络错误：${e.message}"
            Diag.warn(TAG, "$path 网络错误：${e.message}")
            null
        } catch (e: SecurityException) {
            lastError = "网络权限被拒绝"
            Diag.warn(TAG, "$path 权限错误：${e.message}")
            null
        } catch (e: JsonLite.Malformed) {
            // 上游返回 HTML 错误页 / 截断 JSON 时不能把解析异常抛给调用方（N08）：
            // 本模块契约是「失败返回 null 并写 lastError」。
            lastError = "响应不是有效 JSON：${e.message}"
            Diag.warn(TAG, "$path 响应解析失败：${e.message}")
            null
        } catch (e: RuntimeException) {
            // 兜底：任何运行时异常都不许穿透 API 层
            lastError = "请求处理失败：${e.javaClass.simpleName}"
            Diag.warn(TAG, "$path 运行时异常：${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * MV 链路专用：GET 并返回**已解析的 JSON 根对象**。
     *
     * ## 为什么单独开一个入口，而不是让 [MvApi] 直接用 [get]
     *
     * [get] 是 private，且它的契约是「失败返回 null 并写 lastError」——
     * 对 MV 来说这正是想要的（拿不到就当这首歌没有 MV，藏掉菜单项）。
     * 但 MV 需要的返回值是 `Map<String, Any?>` 而不是 `Any?`（可能是数组或标量），
     * 所以在这里做一次类型收敛：非对象根一律当失败，避免上层到处写 as?
     *
     * 另外 MV 接口**不需要登录**，所以这里不触发 token 刷新逻辑的重试分支，
     * 也不做 needsLogin 判定 —— 未登录用户同样能看 MV。
     */
    internal fun getJsonForMv(
        path: String,
        params: Map<String, String>,
        noCache: Boolean = false,
    ): Map<String, Any?>? {
        val root = get(path, params, noCache)
        val obj = JsonLite.asObject(root)
        if (obj == null && root != null) {
            Diag.warn(TAG, "$path 返回根节点不是对象：${root.javaClass.simpleName}")
        }
        return obj
    }

    /**
     * 发一个 POST 请求。
     *
     * ## 为什么把参数放在 query 而不是 body
     *
     * 上游的写接口（`/playlist/tracks/add` 等）虽然声明为 POST，
     * 但参数解析走的是 `q_str(q, ...)` —— 即从 **query string** 取，
     * 不是从 body。所以这里仍然拼 query，只是把方法换成 POST。
     *
     * 这与参考实现 `playlist_tracks_add.js` 的行为一致。
     *
     * ## 写请求一律绕过边车缓存（2026-12-12）
     *
     * rust 边车的 apicache 只认 `host + url`，**不分 GET / POST**：200 的响应一律
     * 缓存 120 秒。写请求一旦被缓存，2 分钟内「同一个 URL」的第二次提交根本不会
     * 发出去，拿到的是上一次的回包（加歌 → 删歌 → 再加同一首，第三次就是空操作）。
     * 所以这里固定带 `x-apicache-bypass`，不给调用方「忘了传」的机会。
     *
     * 登录态处置与 [get] 同一套（[checkAuth]）：早期这里是手抄的一份判定，
     * 没有自动刷新 token，风控与失效也混在一起。
     */
    private fun post(
        path: String,
        body: Map<String, String>,
        allowRefresh: Boolean = true,
    ): Any? {
        // 与 get() 同口径（2026-12-17）：每次请求先清零上一条请求的登录/风控结论（见 get() 里的说明）。
        recordAuthFailure(needsLogin = false, riskControl = false)
        val http = SidecarManager.baseUrl
        if (http == null) {
            lastError = SIDECAR_DOWN_ERROR
            Diag.warn(TAG, "边车未就绪，跳过 $path")
            return null
        }
        val full = buildUrl(http, path, body, noCache = true)

        // 与 get() 同理：记下发出时的 token，供登录失效时的刷新逻辑比对
        val tokenSent = AuthStore.token

        var conn: HttpURLConnection? = null
        return try {
            conn = (URI(full).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMsFor(path).toInt()
                requestMethod = "POST"
                doOutput = true
                // 绕过 rust apicache：写请求既不读缓存，也不写缓存
                setRequestProperty("x-apicache-bypass", "1")
                setRequestProperty("Content-Length", "0")
                applyAuth()
            }
            // 显式写空 body，避免部分服务端拒绝无 body 的 POST
            conn.outputStream.use { }

            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""

            when (val auth = checkAuth(text, code, path, allowRefresh, tokenSent) {
                post(path, body, allowRefresh = false)
            }) {
                AuthCheck.Blocked -> return null
                is AuthCheck.Refreshed -> return auth.retried
                AuthCheck.Pass -> {}
            }

            if (code !in 200..299) {
                lastError = "服务返回 $code"
                // 上游的失败原因要留痕，但先抹掉可能出现的凭证
                Diag.warn(TAG, "$path 返回 $code：${redactForLog(text)}")
                return null
            }
            if (text.isBlank()) {
                lastError = "空响应"
                return null
            }
            JsonLite.parse(text)
        } catch (e: IOException) {
            lastError = "网络错误：${e.message}"
            Diag.warn(TAG, "$path 网络错误：${e.message}")
            null
        } catch (e: SecurityException) {
            lastError = "网络权限被拒绝"
            Diag.warn(TAG, "$path 权限错误：${e.message}")
            null
        } catch (e: JsonLite.Malformed) {
            // 同 get()：解析异常不得穿透 API 层（N08）
            lastError = "响应不是有效 JSON：${e.message}"
            Diag.warn(TAG, "$path 响应解析失败：${e.message}")
            null
        } catch (e: RuntimeException) {
            lastError = "请求处理失败：${e.javaClass.simpleName}"
            Diag.warn(TAG, "$path 运行时异常：${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    /**
     * G15：上报一条「真实播放结束」事件到 /user/listen/report（CSCC）。
     * mixsongid 必须是 Song.mixSongId 真字段（二轮审查：trackId 在 hash 缺失
     * 时回退 album_audio_id，纯数字但不是 mixsongid，直接上报必错账）；
     * playedMs 为本会话累计真实播放毫秒。
     * R17：网络与 CSCC 三段式签名全在 rust 侧，这里只拼 query 经边车 HTTP。
     * 失败返回 false（ListenReporter 保留累计值下轮重试），不抛异常。
     */
    /** 配套的 start 事件：开一次播放会话（参数同 end，不带 duration/state）。失败只返回 false。 */
    fun reportListenStart(mixsongid: String): Boolean =
        reportListenEnd(mixsongid, 0L, event = "start")

    fun reportListenEnd(mixsongid: String, playedMs: Long, event: String = "end"): Boolean {
        // 调用方（TrackWatcher.feedListenReporter）已按 Song.mixSongId 分路；此守卫兜底
        if (mixsongid.isBlank() || !mixsongid.all { it.isDigit() }) {
            lastError = "上报跳过：mixsongid 无效（" + mixsongid + "）"
            Diag.warn(TAG, lastError!!)
            return false
        }
        val resp = get(
            "/user/listen/report",
            buildMap {
                put("mixsongid", mixsongid)
                put("event", event)
                if (event == "end") {
                    put("duration", playedMs.toString())
                    put("state", "完整播放")
                }
            },
            noCache = true,
        )
        @Suppress("UNCHECKED_CAST")
        val m = resp as? Map<String, Any?> ?: return false
        val status = (m["status"] as? Number)?.toInt() ?: 0
        if (status == 200 || status == 1) return true
        lastError = "上报被拒：status=" + status + " msg=" + m["msg"]
        Diag.warn(TAG, lastError!!)
        return false
    }

    /**
     * 提交云端播放历史（/playhistory/upload → rust `/playhistory/v1/upload_songs`）。
     *
     * 2026-12-06 根因更正：这才是**播放历史列表的写入口**——历史页读的
     * `/playhistory/v1/get_songs`（user.rs handle_history）与它是同一份存储；
     * 此前只做的 /user/listen/report（CSCC start/end）只记真实播放时长，
     * 对历史列表没有作用（MD3 `play_history_sync_service.dart` 头注释写明三条链路分工）。
     *
     * @param mxid 歌曲云端 id。MD3 实证传 `Song.albumAudioId`（它上传的歌就出现在
     *   历史页里）；调用方负责保证是纯数字（rust extras.rs 会转 i64，无效则上游拒收）。
     * @param otSec 本段播放**开始**时刻，秒级。服务端要求秒（传毫秒会报错，MD3 注释）；
     *   rust extras.rs 读本地 query 参数名 `time`（不是 `ot`——那是上游 body 字段名，
     *   本地层不识别，见 extras.rs:132 与 MD3 kugou_api_client.dart:4606 注释）。
     *   重试必须保留原始 ot（历史记「什么时候播的」，不是重试时间）。
     *
     * 成败判定对齐 MD3 `isBizOk`：error_code 非 0 即败；status 有值且非 1/200 即败。
     */
    fun uploadPlayHistory(mxid: String, otSec: Long): Boolean {
        if (mxid.isBlank() || !mxid.all { it.isDigit() }) {
            lastError = "历史上传跳过：mxid 无效（" + mxid + "）"
            Diag.warn(TAG, lastError!!)
            return false
        }
        val resp = get(
            "/playhistory/upload",
            buildMap {
                put("mxid", mxid)
                put("time", otSec.toString())
            },
            noCache = true,
        )
        @Suppress("UNCHECKED_CAST")
        val m = resp as? Map<String, Any?> ?: return false
        val errorCode = (m["error_code"] as? Number)?.toInt()
        if (errorCode != null && errorCode != 0) {
            lastError = "历史上传被拒：error_code=" + errorCode + " msg=" + m["msg"]
            Diag.warn(TAG, lastError!!)
            return false
        }
        val status = (m["status"] as? Number)?.toInt()
        if (status == null || status == 1 || status == 200) return true
        lastError = "历史上传被拒：status=" + status + " msg=" + m["msg"]
        Diag.warn(TAG, lastError!!)
        return false
    }

    /**
     * 向 Rust 边车推送轻量播放事件（`/playback/report/event`）。
     *
     * 三链路（CSCC 播放事件、播放历史持久化同步、30s 心跳听歌时长等级差量）的状态机、
     * 概念版/标准版路由回退、队列落盘与后台三线程调度全部下沉在 Rust 边车中执行；
     * 本接口在 Rust 侧仅做微秒级入队并立即返回 200，不阻塞 Kotlin。
     */
    fun sendPlaybackEvent(
        trackId: String,
        mixsongid: String,
        mxid: String,
        playing: Boolean,
        deltaMs: Long,
        restartSegment: Boolean,
        thresholdSec: Int,
        hash: String = "",
        title: String = "",
        singer: String = "",
        albumName: String = "",
        albumId: String = "",
        cover: String = "",
        durationSec: Int = 0,
    ): Boolean {
        val resp = get(
            "/playback/report/event",
            buildMap {
                put("track_id", trackId)
                if (mixsongid.isNotBlank()) put("mixsongid", mixsongid)
                if (mxid.isNotBlank()) put("mxid", mxid)
                put("playing", if (playing) "1" else "0")
                put("delta_ms", deltaMs.coerceAtLeast(0L).toString())
                put("restart", if (restartSegment) "1" else "0")
                put("threshold_sec", thresholdSec.coerceAtLeast(0).toString())
                if (hash.isNotBlank()) put("hash", hash)
                if (title.isNotBlank()) put("title", title)
                if (singer.isNotBlank()) put("singer", singer)
                if (albumName.isNotBlank()) put("album_name", albumName)
                if (albumId.isNotBlank()) put("album_id", albumId)
                if (cover.isNotBlank()) put("cover", cover)
                if (durationSec > 0) put("duration_sec", durationSec.toString())
            },
            noCache = true,
        )
        @Suppress("UNCHECKED_CAST")
        val m = resp as? Map<String, Any?> ?: return false
        val status = (m["status"] as? Number)?.toInt() ?: 0
        return status == 1 || status == 200
    }

    /** 通知 Rust 边车结账并落盘当前活跃播放段（停播、关闭开关或插件卸载时调用）。 */
    fun flushPlaybackReport(): Boolean {
        val resp = get("/playback/report/flush", emptyMap(), noCache = true)
        @Suppress("UNCHECKED_CAST")
        val m = resp as? Map<String, Any?> ?: return false
        val status = (m["status"] as? Number)?.toInt() ?: 0
        return status == 1 || status == 200
    }
}
