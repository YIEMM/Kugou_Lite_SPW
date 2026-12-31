package cn.spw.kugou.lite.host

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * 歌词文本的内存注册表 —— 宿主 [KugouLyricsExtension] 的数据源。
 *
 * ## 为什么必须走这条路
 *
 * 反汇编宿主 `PlaybackService$loadLyrics$2`：
 *
 * 1. 遍历所有 `PlaybackExtensionPoint`，调 `updateLyrics(MediaItem)` /
 *    `onBeforeLoadLyrics(MediaItem)`
 * 2. 任一返回非 null 字符串 → **直接当歌词用**，跳过后续文件读取
 * 3. 全返回 null 才回退 `TagParser.readLyrics(Vri(path))`
 *
 * 而 `TagParser.readLyrics` 只在 `PlaybackLyricsLoader.onLoaded` 时调用一次。
 * 我们的音频/歌词是在「检测到切歌」之后才下载写盘的，那一刻宿主已经读过
 * 并记住「无歌词」，之后不会重读 —— 所以补文件内容、原子写、内嵌 USLT 都
 * 无法根治（用户反馈「有几率无歌词，重新读取缓存就有」）。
 *
 * 走扩展点则完全绕开文件：歌词在内存里，宿主什么时候问都拿得到。
 */
object LyricsRegistry {

    /** trackId → 纯文本逐行 LRC（供宿主解析）。 */
    private val byId = ConcurrentHashMap<String, String>()

    /**
     * trackId → **原始**歌词文本（KRC 原文，未转增强 LRC）。
     *
     * ## 为什么要单独存一份
     *
     * [byId] 里必须存增强 LRC（宿主逐字高亮要吃厘秒标记），而 AMLL 桥要吃
     * **原始 KRC**（毫秒词元，TtmlCodec.fromKrc 直出毫秒级 TTML；拿增强 LRC
     * 去转会退化成 fromLrc 分支，每个词被压到 10ms 精度，逐字高亮肉眼可见偏）。
     *
     * 早期桥的入口只有 [put]（当场拿到 raw，随用随走），所以不需要这份缓存。
     * 加投喂门禁后，投喂点分散到 [put] 与 [markCurrent] 两处，[markCurrent]
     * 手上只有 trackId，回头取 raw 时 [byId] 已被转成增强 LRC —— 因此必须留原件。
     */
    /** AMLL 轮询 Snapshot 的周期（AmllRuntime 里是 1 秒 fixed delay）；略微留余量。 */
    private const val AMLL_POLL_MS = 1_200L

    private val rawById = ConcurrentHashMap<String, String>()

    /**
     * 延迟投喂用的单线程。
     *
     * 不能直接在宿主切歌回调里 sleep：那会拖住整个切歌流程（连点时尤其明显）。
     * 单线程也保证两次延迟投喂不会并发，顺序与触发顺序一致。
     */
    /**
     * R-4（审查）：轮询等待 AMLL「看见」[trackId]，抽成独立函数以便测试。
     *
     * 语义（真机缺陷 2026-11-28 22:21 快速连切案）：最多等 [timeoutMs]
     * （默认 [AMLL_POLL_MS]，AMLL 1 秒轮询周期 + 余量）；期间每
     * [pollIntervalMs] 复查一次 currentUri，已切歌（null 或非本曲）立即
     * 返回 false 放弃本轮；等满后终态复核仍是本曲才返回 true。
     *
     * currentUriProvider / sleeper 可注入（internal 可见性）：单测用假时钟
     * 验证「切歌立即退出」与「等满提交」两条路径；真实链路用默认实现，
     * 行为零变化。
     */
    internal fun waitUntilVisible(
        trackId: String,
        pollIntervalMs: Long = 100L,
        timeoutMs: Long = AMLL_POLL_MS,
        currentUriProvider: () -> String? = { AmllExternalPlayback.currentUri() },
        sleeper: (Long) -> Unit = { Thread.sleep(it) },
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val cur = runCatching { currentUriProvider() }.getOrNull()
            if (cur == null || cur != trackId) return false  // 已切歌：放弃这一轮
            sleeper(pollIntervalMs)
        }
        // 等满后终态复核：仍停在这首才算可见。
        return runCatching { currentUriProvider() }.getOrNull() == trackId
    }

    private val deferred = ResettableScheduledExecutor("kugou-amll-defer")

    /** 插件停用时由 [cn.spw.kugou.lite.KugouLitePlugin.stop] 调用；下次投喂会懒重建。 */
    internal fun shutdownDeferredForUnload() { deferred.shutdown() }

    /** 曲目元信息（推给 AMLL 外部播放源用）；缺失时按空值处理。 */
    private val metaById = ConcurrentHashMap<String, TrackMeta>()

    /**
     * G19：markCurrent 代际计数。每次切歌重绑递增；feedBridge 的延迟投喂任务
     * 携带排程时的代际，提交前复核——期间发生过新切歌（代际已变）即作废，
     * 不再让陈旧 offer 占单线程队列逐个 1.2s 排队（真机 02:29 五连切窗口）。
     */
    private val markGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** 仅供测试：当前代际。 */
    internal fun markGenerationForTest(): Long = markGeneration.get()

    /** 仅供测试：该代际的投喂任务是否已过期（期间发生过新切歌）。 */
    internal fun feedIsStaleForTest(gen: Long): Boolean = markGeneration.get() != gen

    /** 仅供测试：该 id 是否已被判定「确实没有歌词」（remove 不许制造假终态）。 */
    internal fun noLyricsContainsForTest(trackId: String): Boolean = hasNoLyrics(trackId)

    /** 该曲目是否已判定「确实没有歌词」（接口明确返回空，或返回的不是歌词，见 [onNonLyric]）。 */
    internal fun hasNoLyrics(trackId: String): Boolean = noLyrics.contains(trackId)

    /** 曲目显示信息。AMLL 允许 title/artist 为空，但 uri 必须非空。 */
    data class TrackMeta(
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        // ①封面直供：http 直链（song.coverUrl(500)），AMLL 端空串=不加载封面。
        val coverUrl: String = "",
    )

    /** 仅测试：观察元信息是否为本轮写入（null = 未登记）。 */
    internal fun metaTitleForTest(trackId: String): String? = metaById[trackId]?.title

    /** 登记曲目元信息（切歌时调用，供外部播放源推送）。 */
    fun putMeta(
        trackId: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        coverUrl: String? = null,
    ) {
        if (trackId.isBlank()) return
        // G6：全空登记必须忽略。metaById 的「缺失」是 publishExternal 暂缓推送
        // 的判据；若允许 putMeta(全空) 覆盖，任何调用方传空参（测试 tearDown、
        // 未来调用点的兜底分支）都会让缺失语义失效，外部源重新拿到全空 Snapshot。
        // title/artist/album 全空且时长为 0 的记录没有信息量，跳过是安全的
        //（正常补登必带真实数据；带真实数据时不判空，幂等覆盖照常）。
        if (title.isBlank() && artist.isBlank() && album.isBlank() &&
            durationMs <= 0L && coverUrl.isNullOrBlank()) return
        metaById[trackId] = TrackMeta(title, artist, album, durationMs, coverUrl.orEmpty())
    }

    /** 已确认「这首没有歌词」的 id，避免等待者空等到超时。 */
    private val noLyrics = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 等待/唤醒用的监视器。 */
    private val monitor = Object()

    /**
     * 当前曲目 id。
     *
     * **仅供诊断/日志用，绝不参与歌词匹配**：用户反馈「歌词都是上一首的」
     * 就是因为它曾被当成兜底 —— 宿主问新歌歌词时新歌还没下载完，
     * 兜底拿到的是上一首，于是错歌词。
     */
    @Volatile
    var currentTrackId: String = ""

    /** 登记歌词；KRC 会转成纯文本逐行 LRC（不带逐字标记）。 */
    fun put(trackId: String, raw: String?) {
        if (trackId.isBlank() || raw.isNullOrBlank()) return
        // 上游回的不一定是歌词（纯音乐的提示文本、报错体）：没有一行带时间就不是，见 [onNonLyric]
        if (!cn.spw.kugou.lite.sidecar.KrcLyrics.isLyricText(raw)) {
            onNonLyric(trackId, raw)
            return
        }
        // **必须用增强 LRC（保留 <mm:ss.xx> 逐字标记）**，不能转纯文本。
        //
        // 宿主的歌词模型是 LyricsLine + LyricsCell（逐字单元），喂带标记的
        // 增强 LRC 才有逐字高亮。早期这里误用了 toPlainLrc（那是给 USLT
        // 内嵌纯文本用的），导致走扩展点时逐字歌词退化成整行高亮。
        val text = if (cn.spw.kugou.lite.sidecar.KrcLyrics.isKrc(raw)) {
            cn.spw.kugou.lite.sidecar.KrcLyrics.toEnhancedLrc(raw)
        } else raw
        if (text.isNotBlank()) {
            byId[trackId] = text
            // 留一份原件：补投喂路径（markCurrent）回头取 raw 时只能靠它。
            rawById[trackId] = raw.trim()
            noLyrics.remove(trackId)
            wakeAll()
            // AMLL into SPW 桥：把**原始歌词**（KRC 原文）投给 AMLL 的 JMX 接收器。
            //
            // ## 为什么传 raw 而不是上面的 text
            //
            // 宿主自己的直投链路吃增强 LRC（厘秒），但 AMLL 吃 TTML，而 TTML 的逐字
            // 时间是从**原始 KRC 的毫秒词元**转出来的（TtmlCodec.fromKrc）。拿 text
            // （增强 LRC）去转能成，但每个词会被压到 10ms 精度 —— 逐字高亮肉眼可见
            // 的偏。所以这里传 raw，让桥自己做毫秒级转换。
            //
            // ## 为什么必须 fail-safe
            //
            // 这一行跑在**宿主切歌回调线程**上，而它上面三行是插件自己的歌词直投
            // 链路（F28/F29）。AMLL 未安装、MBean 刚被注销、签名不匹配、TTML 转换
            // 抛异常……任何一种都只与 AMLL 有关，**绝不能**让它冒泡把宿主直投链路
            // 打断（R5/R6 的红线前提是「普通歌词必须照常」）。而且必须放在
            // byId 写入与 wakeAll 之后：即便 offer 出问题，宿主该拿到的歌词已经在了。
            //
            // ## 为什么必须判「是不是当前曲目」
            //
            // 真机缺陷（2026-11-28）：这里早期无条件 offer，但 put 不只在切歌时
            // 调用 —— PlaybackBridge 建完队列后会**后台批量预取**整条队列的歌词，
            // 每次预取完成都 put，每次 put 都覆盖桥的 selection。于是 selection
            // 变成「最后一个预取完成的曲目」，与宿主在播什么无关：
            //
            //     17:25:59 [cache] 已缓存 30C94AE2...-flac.flac  ← 当前曲目，先完成
            //     17:26:01 [cache] 已缓存 AE1A3D1E...-flac.flac  ← 预取
            //     17:26:04 [cache] 已写入逐字歌词 573A19A2...-flac.lrc ← 预取，最后
            //     17:27:37 [amll] 已切歌，暂不提交：
            //              选择=kugou-573A19A2... 当前=kugou-30C94A...
            //
            // 桥的 R5 精确校验正确地拒绝了提交，但没有机制把 selection 纠正回
            // 当前曲目，于是**一次都没投喂成功**（真机「已提交 TTML」累计 0 次）。
            //
            // 门禁放在这里而不是桥内部：桥只能做「selection 与 identity 比对」，
            // 它无从判断选择本身是否合理；而「哪首是当前曲目」只有注册表知道。
            if (trackId == currentTrackId) feedBridge(trackId)
        }
    }

    /**
     * 把某曲的原始歌词投给 AMLL 桥（fail-safe：任何异常都不许冒泡）。
     *
     * 独立的动机：投喂点现在有两处（[put] 与 [markCurrent]），两处都必须
     * fail-safe —— 它们跑在宿主切歌回调线程上，AMLL 的任何问题都绝不能
     * 打断宿主直投链路（R5/R6 的红线前提是「普通歌词必须照常」）。
     */
    private fun feedBridge(trackId: String) {
        // A-4（审查）：AMLL 停用（R23 amllBridge=false 或外部源未注册）时不走桥。
        // 旧路径：publishExternal 被 enabled 门禁挡下返回 false → 走「未换曲」分支
        // 直接 offer → worker 被 offer 起来 → 但 Snapshot 从未推送，AMLL 侧 current
        // 恒不匹配 → selectLyrics 被拒 → rejected 记录 + worker 500ms 空转。歌词
        // 被静默吞掉还白起一条线程。停用是用户显式选择（R23），跳过是正确行为，
        // 但必须记 debug 日志（R22 可诊断）——宿主直投链路不受影响，AMLL 用原生。
        if (!AmllExternalPlayback.isEnabledForTest) {
            cn.spw.kugou.lite.diag.Diag.debug(
                "LyricsRegistry", "AMLL 停用，跳过桥投喂（宿主直投不受影响）：$trackId")
            return
        }
        // 顺序很重要：AMLL 必须**先**知道当前是哪首歌，才会接受我们的 TTML。
        //
        // 真机证据：它自己调 WorkshopApi.playback.getCurrentMediaItem() 在 PF4J
        // 插件环境里恒返回 null，于是 TtmlInbox 的 current()?.matches(track) 恒假，
        // 每一次 selectLyrics 都被拒（5 次点歌、真实 path 与空 path 两条变体全拒）。
        // 推 Snapshot 是唯一能绕开那条 null 路径的官方通道。
        //
        // 即使当前曲目没有歌词（纯音乐/清唱/歌词尚未返回），也必须先推送外部播放
        // 快照更新 AMLL 的当前曲目（歌名、歌手、封面、时长、播放列表），否则 AMLL
        // 会永久卡死在上一首有歌词的曲目上。无歌词时仅跳过下方 TTML 投喂。
        val fresh = publishExternal(trackId)
        val raw = rawById[trackId] ?: return
        // 换到新曲目后必须让 AMLL 先「看见」它，再提交 TTML。
        //
        // 真机证据（19:18:28.933 切歌 → 29.227 提交被拒 → 下一轮才接受）：
        // AMLL 的 AmllRuntime 用 1 秒 fixed delay 轮询 Snapshot，我们推送后它
        // 最多还要 1 秒才更新 externalTrack；这期间提交的 trackId 对不上它眼里的
        // 「当前曲目」，必然被 TtmlInbox 那条 current()?.matches 拒掉。
        // 同一首歌只要下一轮就正常，说明不是契约问题而是这个竞态。
        //
        // 等待放在独立线程：本方法跑在宿主切歌回调上，阻塞它 1 秒会拖住整个切歌
        // 流程（尤其连点时）。只有换曲才等；同一首歌重复投喂立即提交。
        if (!fresh) {
            runCatching { AmllBridge.offer(trackId, raw) }
            return
        }
        runCatching {
            val gen = markGeneration.get()
            deferred.execute {
                runCatching {
                    // 等待改为分段轮询（真机缺陷 2026-11-28 22:21）：固定 sleep
                    // 1.2s 会在快速连切时让单线程队列串行堆积——5 首连切，
                    // 最后一首的 offer 要等 ~6s，期间 selection/offerLyrics 滞后，
                    // 外部模式 AMLL 歌词整段空白（G8 症状A 同源）。轮询版：
                    // 每 100ms 查一次 currentUri，一致即提交（最快 0ms 级）；
                    // 已切走立即退出，积压的旧待办被快速排空。
                    // AMLL 要 ≥1s 才轮到我们刚推的 Snapshot；期间每 100ms 复查一次，
                    // 一旦发现已切歌立即放弃（积压待办被快速排空），仍在本曲则等满
                    // AMLL_POLL_MS 后提交（保留原防竞态语义）。
                    if (!waitUntilVisible(trackId)) return@execute
                    // G19：等待期间又发生了新切歌（代际已变）→ 本任务已过期，
                    // 作废让位；真正的当前曲目会在它自己的 markCurrent 里投喂。
                    // 不作废的话，陈旧 offer 会抢在最新曲目之前落进桥的单槽
                    // selection，被 R5 门禁拒绝后表现为整段「暂不提交」风暴。
                    if (markGeneration.get() != gen) {
                        cn.spw.kugou.lite.diag.Diag.debug(
                            "LyricsRegistry", "作废过期投喂任务（等待期间发生新切歌）：$trackId")
                        return@execute
                    }
                    AmllBridge.offer(trackId, raw)
                }
            }
        }
    }

    /**
     * 标记某曲目「确实没有歌词」，让等待者立即放弃而不是空等。
     *
     * 宿主扩展点在切歌时会阻塞等待；若接口明确返回空，必须尽快放行。
     */
    fun markNoLyrics(trackId: String) {
        if (trackId.isBlank()) return
        noLyrics.add(trackId)
        wakeAll()
    }

    /**
     * 登记进来的文本不是歌词（没有一行带时间，判据见 [cn.spw.kugou.lite.sidecar.KrcLyrics.isLyricText]）。
     *
     * ## 为什么会有这种文本（2026-12-13，线上日志实证）
     *
     * 上游歌词接口对纯音乐 / 无填词的歌回的是一段提示（「纯音乐」「此歌曲为没有填词的纯音乐，请您欣赏。」），
     * 接口出错时回的是报错体。它们此前被原样登记给宿主扩展点：宿主解析不出任何一行，却显示成「歌词=true」；
     * AMLL 桥再把它当成歌词，整首每 500ms 转一次 TTML（线上同一首歌 355 行「歌词转不出 TTML」）。
     *
     * ## 怎么处理
     *
     * 不登记、不投桥，并按「这首确实没有歌词」处理（同 [markNoLyrics]）：宿主的查询立刻返回，不再干等。
     * 已经有真歌词的那首不动 —— 后到的提示文本（另一次查询的空结果）不能把好歌词顶掉，也不能把它判成无歌词。
     * 之后真歌词到了照常覆盖（[put] 会解除无歌词标记）。
     */
    private fun onNonLyric(trackId: String, raw: String) {
        if (byId.containsKey(trackId)) {
            cn.spw.kugou.lite.diag.Diag.debug("LyricsRegistry", "忽略非歌词文本（该曲目已有歌词）：$trackId")
            return
        }
        if (noLyrics.add(trackId)) {
            // 只在「变成无歌词」时记一条：同一首会被预取、切歌、缓存补登记各调一次，不刷屏
            cn.spw.kugou.lite.diag.Diag.info(
                "LyricsRegistry",
                "歌词接口返回的不是歌词（没有带时间的行），按无歌词处理：$trackId（${raw.trim().length} 字符）",
            )
            wakeAll()
        }
    }

    /** 供扩展点及测试查询增强 LRC。 */
    fun get(trackId: String): String? =
        if (trackId.isBlank()) null else byId[trackId]

    /**
     * 供宿主扩展点查询歌词：
     * 当开启实验开关 [cn.spw.kugou.lite.sidecar.Settings.directKrcLyrics] 且原文为 KRC 时，
     * 直接返回原始 KRC（保留毫秒逐字与 `[language:]` 译文）；否则返回增强 LRC。
     */
    fun getForHost(trackId: String): String? {
        if (trackId.isBlank()) return null
        if (cn.spw.kugou.lite.sidecar.Settings.directKrcLyrics) {
            val raw = rawById[trackId]
            if (!raw.isNullOrBlank() && cn.spw.kugou.lite.sidecar.KrcLyrics.isKrc(raw)) {
                return raw
            }
        }
        return byId[trackId]
    }

    /**
     * G7 三件套①第三件：缓存淘汰时同步移除该曲的全部登记。
     *
     * 为什么必须清：音频文件被 LRU 淘汰后，登记若还留着，宿主按 id 查询会拿到
     * 「幽灵歌词」（音频已不在，歌词与任何可播内容都对不上）；rawById/metaById
     * 也成了悬空数据。删文件与清登记必须在同一刀里完成，否则就是新的错配源。
     */
    fun remove(trackId: String) {
        if (trackId.isBlank()) return
        byId.remove(trackId)
        rawById.remove(trackId)
        metaById.remove(trackId)
        noLyrics.remove(trackId)
    }

    /**
     * 等待某个曲目的歌词就绪（最多 [timeoutMs]）。
     *
     * ## 为什么需要
     *
     * 真机日志（2026-11-15）：
     *
     *     12:34:23 宿主查询 id=kugou-4EA48315 命中=false 长度=0   ← 无歌词
     *     12:35:07 宿主查询 id=kugou-4EA48315 命中=true  长度=2583 ← 有歌词
     *
     * 宿主在切歌瞬间就问歌词，而歌词接口还在路上。宿主只在 onLoaded 时问
     * **一次**，问空就永远无歌词。所以这里短暂等待：歌词一登记立刻唤醒，
     * 超时则放弃（返回 null，让宿主回退读文件，不影响播放）。
     *
     * @return 歌词；超时或曲目无歌词返回 null
     */
    fun awaitLyrics(trackId: String, timeoutMs: Long): String? {
        if (trackId.isBlank()) return null
        byId[trackId]?.let { return it }

        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(monitor) {
            while (true) {
                byId[trackId]?.let { return it }
                // 已明确判定「这首没有歌词」就不必再等
                if (noLyrics.contains(trackId)) return null
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0L) return null
                runCatching { monitor.wait(remain) }
            }
        }
    }

    /** 等待并按当前设置（增强 LRC 或实验性原始 KRC）返回宿主所需歌词。 */
    fun awaitLyricsForHost(trackId: String, timeoutMs: Long): String? {
        if (trackId.isBlank()) return null
        getForHost(trackId)?.let { return it }
        val ready = awaitLyrics(trackId, timeoutMs) ?: return null
        return getForHost(trackId) ?: ready
    }

    /** 唤醒所有等待者（登记/判定后调用）。 */
    private fun wakeAll() {
        synchronized(monitor) { monitor.notifyAll() }
    }

    /**
     * 当前曲目的歌词 —— **仅供测试/诊断**，不要在宿主查询路径上使用。
     *
     * 宿主问歌词时应当按它给的 id 精确查；用这个兜底会导致歌词错位。
     */
    internal fun current(): String? = get(currentTrackId)

    /**
     * 队列换歌时更新当前曲目，并**补投喂**该曲已在表里的歌词。
     *
     * ## 为什么必须补投喂
     *
     * 加投喂门禁（[put] 只在 trackId == currentTrackId 时投）之后，一条正常
     * 路径会被挡死：**歌词常在成为当前曲目之前就到**——
     *
     * - 队列预取：整条队列的歌词在建队列时就下载登记好了；
     * - 缓存命中：backfillMetadata 在 bind 之前补登记；
     * - 切歌抢跑：[TrackWatcher] 的 ensureLyricsReady 与 markCurrent 谁先谁后
     *   并不固定（网络快则 put 先，慢则 markCurrent 先）。
     *
     * 这些情况下 put 发生时 currentTrackId 还不是它，门禁不放行；等真的切到
     * 这首时，put 早已过去，再没有人调 offer —— 表现为「预取过的歌永远不投喂」。
     *
     * 所以在切换当前曲目时补一刀。它同时保证了另一件事：用户在队列里来回
     * 切歌时，每次切回都有一次新的 offer，桥的 revision 抬升，会重新投喂。
     *
     * fail-safe：[feedBridge] 内部 runCatching，本方法跑在宿主切歌回调线程上。
     */
    fun markCurrent(trackId: String) {
        // G19：先抬代际再投喂——排队中的旧曲目任务据此自判过期让位。
        markGeneration.incrementAndGet()
        currentTrackId = trackId
        if (trackId.isNotBlank()) feedBridge(trackId)
    }

    /**
     * 把曲目作为 AMLL 外部播放源推送（fail-safe，异常绝不影响宿主切歌）。
     *
     * 元信息尽量取，取不到就给空串 —— AMLL 只强制要求 provider / sessionId / uri 非空，
     * title 与 artist 允许为空（会显示为未知曲目，但歌词照常生效）。
     */
    /** @return true = 这次推送换了曲目（AMLL 需要一轮轮询才能看见新身份） */
    private fun publishExternal(trackId: String): Boolean = runCatching {
        val meta = metaById[trackId]
        // G6（A-3，真机 2026-11-28 案）：playQueue 的 markCurrent 先于 TrackWatcher
        // 的 putMeta 到达（点歌首播那首必然如此），此时推全空 Snapshot——title 空、
        // durationMs=0，AMLL 端进度钳制失效外推跑飞。缺 meta 就暂缓：下一次
        // markCurrent（TrackWatcher 轮询 700ms 内会补登并重推）自然补上。
        val metaBlank = meta == null || (meta.title.isBlank() && meta.artist.isBlank() &&
            meta.album.isBlank() && meta.durationMs <= 0L && meta.coverUrl.isBlank())
        if (metaBlank) {
            cn.spw.kugou.lite.diag.Diag.debug(
                "LyricsRegistry", "暂缓外部播放推送（元数据未登记，等补登）：$trackId")
            return@runCatching false
        }
        val isNew = AmllExternalPlayback.currentUri() != trackId
        AmllExternalPlayback.publish(
            trackId = trackId,
            title = meta?.title.orEmpty(),
            artist = meta?.artist.orEmpty(),
            album = meta?.album.orEmpty(),
            durationMs = meta?.durationMs ?: 0L,
            positionMs = 0L,
            playing = true,
            coverUrl = meta?.coverUrl,
        )
        isNew
    }.getOrDefault(false)
}
