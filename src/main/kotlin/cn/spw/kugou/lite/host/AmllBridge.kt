package cn.spw.kugou.lite.host

import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.sidecar.TtmlCodec
import java.lang.management.ManagementFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.management.MBeanServer
import javax.management.ObjectName

/**
 * 宿主当前曲目的身份（Task 3 由 TrackWatcher 提供实现）。
 *
 * ## 为什么这里自带一份接口，而不是直接用 TrackWatcher.HostIdentity
 *
 * 简报原文要求 `configure(identityProvider: () -> TrackWatcher.HostIdentity?)`，但
 * `TrackWatcher.HostIdentity` 是 Task 3 才落地的类型，Task 2 单独提交时它还不存在——
 * 直接引用会让本任务无法独立编译（Compilation failure 会连带红掉整棵测试树）。所以
 * 这里定义桥自己的最小身份契约，Task 3 的 TrackWatcher 只需实现
 * [HostIdentityProvider]（或把 `TrackWatcher.currentIdentity` 包一层 lambda），
 * 两边零耦合；等 Task 3 的类型出现后也不需要回头改本文件的 ABI。
 */
fun interface HostIdentityProvider {
    /** 返回当前曲目的 (id, path)；宿主无曲目时返回 null。 */
    fun current(): HostIdentity?
}

/**
 * 宿主曲目身份：trackId 必须是 `kugou-` 开头的 MediaItem.id，audioPath 是 MediaItem.path。
 *
 * ## 为什么 path 必须原样来自 MediaItem
 *
 * AMLL 的 TrackIdentity.matches 规则是「一端 path 空、另一端非空就拒收」，且 Windows
 * 路径按不区分大小写比较。我们若把 audio-cache 里自己拼的路径传过去，哪怕指向同一个
 * 文件，只要字符串形态和宿主不一致，AMLL 端就会判定为另一首歌而整条拒收。所以身份
 * 只能由 TrackWatcher 观察到的宿主真实值提供，本桥不做任何路径加工。
 */
data class HostIdentity(val trackId: String, val audioPath: String)

/**
 * 诊断用：把 path 显示成「可判断但不刷屏」的形式。
 *
 * 为什么需要：AMLL 的 TrackIdentity.matches 同时比较 id 与 path ——
 * 只要有一端 path 为空、或两端 normalized 后不等，就直接判不匹配、拒收 TTML。
 * 而 path 常常是长绝对路径，原样打日志会淹没每 500ms 一轮的输出，
 * 这里只保留「空/非空」与首尾片段，既能判断是不是空、也能比对是否同一文件。
 */
internal fun String.describePath(): String {
    if (isBlank()) return "<空>"
    val t = trim()
    if (t.length <= 72) return t
    return t.take(40) + "…" + t.takeLast(28)
}

/**
 * AMLL into SPW 的进程内 JMX 客户端 —— TTML 投喂 + 底部信息栏（JDK-only）。
 *
 * ## 为什么是 JMX 而不是依赖 AMLL 的 JAR
 *
 * AMLL into SPW 与我们是两个独立的 PF4J 插件，各自有隔离的类加载器；双方唯一的公共
 * 面是**平台 MBeanServer**（`ManagementFactory.getPlatformMBeanServer()`）。契约只
 * 用 JDK 类型（String / String[] / long / boolean），所以本桥连 AMLL 的 jar 都不需要，
 * 也不会因为 AMLL 升级而编译不过。不监听端口、不发网络请求（R17 不适用：全程进程内）。
 *
 * ## 为什么必须有一个后台 worker，而不是在歌词落表时直接调用
 *
 * 三个原因叠加：
 * 1. AMLL 收到 submit 会**同步解析整份 XML**，在 LyricsRegistry.put 的调用线程（宿主
 *    切歌回调）里同步解析会把宿主卡住几百毫秒；
 * 2. AMLL 会随自身启停**注册/注销** MBean，可用性随时翻转，必须周期性重新检测；
 * 3. 宿主先切歌、身份（TrackWatcher 700ms 轮询）后追上，提交时机和身份变化天然错位，
 *    只能靠「每轮重新比对身份」来兜。
 *
 * 所以单守护线程 + 500ms reconcile（与上游 LyricsOutputRouter 同模式），且**所有**
 * MBean 调用都只发生在这条线程上——包括 close() 的撤回也需要先停线程，避免与
 * worker 抢同一首歌的提交/撤回顺序。
 *
 * ## 红线
 *
 * - R5：只提交 identity.trackId **精确等于** offer 的 trackId 的曲目，绝不拿 identity
 *   兜底别的 trackId（那正是「歌词错配到上一首」的成因）。
 * - R6：offsetMs 恒为 0，TTML 里的时间戳一个都不改（改时间轴等于改了逐字对齐）。
 * - 一切 JMX 异常都必须被 runCatching 吞掉：AMLL 不在、刚被注销、签名不匹配都属于
 *   **正常**运行态，本桥绝不能因此影响宿主自己的歌词直投链路。
 */
object AmllBridge : AutoCloseable {

    private const val TAG = "amll"

    /** reconcile 周期（毫秒）。AMLL 启停翻转的检测延迟上限就是它。 */
    private const val RECONCILE_MS = 500L

    /** TTML 接收器端点（docs/TTML互通.md，协议 1）。 */
    private val TTML_NAME: ObjectName? = objectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")

    /** 底部信息栏接收器端点（docs/底部信息栏接口.md，协议 1）。 */
    private val FOOTER_NAME: ObjectName? = objectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")

    /** submitTtml / selectLyrics 的签名串：3 个 String + long（逐字，不可写成基本类型缩写）。 */
    private val SIG_TTML = arrayOf("java.lang.String", "java.lang.String", "java.lang.String", "long")

    /** clearTtml 的签名串：2 个 String。 */
    private val SIG_CLEAR = arrayOf("java.lang.String", "java.lang.String")

    /** submitFooter 的签名串：4 个 String + 2 个 String[]（数组必须写 [Ljava.lang.String;）。 */
    private val SIG_FOOTER = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
        "[Ljava.lang.String;", "[Ljava.lang.String;",
    )

    /** clearFooter 的签名串：3 个 String。 */
    private val SIG_FOOTER_CLEAR = arrayOf("java.lang.String", "java.lang.String", "java.lang.String")

    /** 底栏 providerId / providerName：稳定且唯一，AMLL 按 id 替换、按 name 排序展示。 */
    private const val FOOTER_PROVIDER_ID = "cn.spw.kugou.lite"
    private const val FOOTER_PROVIDER_NAME = "Kugou Lite"

    private val lock = Any()

    /** 当前选择。【所有读写都在 lock 内】 */
    private var selection: Selection? = null

    /** 选择版本号：每次 offer/clear 递增，用来判定「这份结果是否还是当前选择」。 */
    private var revision = 0L

    /** 接收器当前持有的内容；null=没有已提交的内容，下次满足条件就提交。 */
    private var submitted: Pushed? = null

    /** 身份来源；null 表示宿主（或 Task 3 接线）还没配好。 */
    private var identityProvider: HostIdentityProvider? = null

    /** 上一轮接收器是否可用，仅用于「状态变化才记日志」，避免 500ms 一条刷屏。 */
    private var receiverUp = false

    /**
     * 接收器是否暴露 selectLyrics（可选扩展）。
     *
     * 缓存理由：getMBeanInfo 每次都是一次 MBeanServer 往返，500ms 一轮没必要重复问。
     * **失效理由**：AMLL 启停可能换版本重新注册，所以接收器一转为不可用就清空缓存，
     * 重新可用时重新探测——否则升版后永远走老接口。
     */
    private var selectSupported: Boolean? = null

    /**
     * FooterReceiver 是否暴露 submitExternalFooter / clearExternalFooter（协议 1 可选扩展）。
     * 按上游 `docs/底部信息栏接口.md` 建议通过 getMBeanInfo 探测并缓存，接收器不可用时失效。
     */
    private var externalFooterSupported: Boolean? = null

    /** 后台 worker；null 表示未启动（或已 close）。 */
    private var worker: ScheduledExecutorService? = null

    /** 一次选择：trackId + 原始歌词（KRC/LRC 原文，未转换）。 */
    private data class Selection(val trackId: String, val raw: String, val revision: Long)

    /** 接收器已接受的内容快照（internal：F1 测试需直接构造驱动 withdraw）。 */
    internal data class Pushed(val trackId: String, val audioPath: String, val revision: Long)

    /**
     * 已被接收器明确拒绝过的「版本」，用于避免每轮重试轰炸。
     *
     * 为什么需要它：worker 是 500ms 一轮的循环，而 `already` 去重只在**提交成功**时
     * 才记 Pushed。一旦 AMLL 持续拒绝（例如上游 currentIdentity 恒 null），
     * 每轮都会重新调一次 selectLyrics —— 真机实测 1.5 秒内就打了 8 次。
     * 那是无意义的上游调用，也会把日志刷满。
     *
     * 记 revision 而不是 trackId：同一首歌拿到新歌词（revision 变了）仍应重试，
     * 只有「同一份内容被拒过」才跳过。
     */
    private var rejected: Pair<String, Long>? = null

    /** 同一 selection 的重试计数：被拒后允许有限重试（见 MAX_REJECT_RETRIES）。 */
    private var rejectRetries = 0

    /** 同一 selection 被拒后的最大重试轮数（每轮含真实 path + 空 path 至多 2 次调用）。 */
    internal const val MAX_REJECT_RETRIES = 3

    // ------------------------------------------------------------ 公共 API（Task 3 冻结契约）

    /**
     * 登记当前选择（同 trackId 覆盖，携带递增 revision）。
     *
     * 由 LyricsRegistry.put 在**宿主切歌回调线程**上调用，所以这里只做加锁登记，
     * 一行 JMX 都不做；真正的提交交给 worker。fail-safe：任何异常都不许冒泡到
     * 宿主歌词链路。
     */
    fun offer(trackId: String, rawLyrics: String) {
        if (trackId.isBlank() || rawLyrics.isBlank()) return
        runCatching {
            val raw = rawLyrics.trim()
            synchronized(lock) {
                // 同一首歌拿到完全相同的原文（重放/重复登记）不必抬版本，否则每轮都会重发。
                if (selection?.trackId == trackId && selection?.raw == raw) return
                revision++
                selection = Selection(trackId, raw, revision)
                // 新内容 = 新的拒绝预算（R5 语义不变：提交身份仍精确匹配）
                if (rejected?.first != trackId) rejectRetries = 0
            }
            ensureStarted()
        }.onFailure { Diag.debug(TAG, "offer 异常（忽略）：${it.message}") }
    }

    /**
     * 配置身份来源（返回 null 表示宿主当前无曲目）。
     *
     * 参数可空：未接线时（例如插件在 JMX 可用之前就 offer 了歌词）桥应静默空转，
     * 而不是抛 NPE 或提交到「上一首」。
     */
    fun configure(provider: HostIdentityProvider?) {
        runCatching {
            synchronized(lock) { identityProvider = provider }
            ensureStarted()
        }.onFailure { Diag.debug(TAG, "configure 异常（忽略）：${it.message}") }
    }

    /**
     * 停止 worker 并尽力撤回已提交内容（插件 stop 时调用）。
     *
     * 可重复调用；调用后再次 offer/configure 会自动重启 worker（宿主可以停用再启用插件）。
     */
    override fun close() {
        runCatching {
            // 状态在 lock 内一次取净（synchronized 的返回值），避免在 inline lambda 里给
            // 局部 val 赋值——那会让后面 previous != null 的智能转换失效（编译器认为
            // 该变量被「可变的闭包」捕获）。
            val snapshot = synchronized(lock) {
                val pending = submitted
                val executor = worker
                submitted = null
                selection = null
                revision++
                // 重试预算一并清（真机无影响；单元测试跨类隔离依赖它——
                // close 后的全新 offer 必须拿到完整的 3 轮重试预算）
                rejected = null
                rejectRetries = 0
                // 转换结果随选择一起作废，别把上一首的 TTML 一直攥在手里
                converted = null
                identityProvider = null
                receiverUp = false
                selectSupported = null
                worker = null
                pending to executor
            }
            val previous = snapshot.first
            val closing = snapshot.second
            // **先停线程再撤回**：shutdownNow 会让 worker 里排队的那一轮作废，但已经在跑的
            // 那一轮跑完前仍可能再提交一份内容；先停可把窗口压到最小（测试里表现为「上个
            // 用例的提交漏到下一个用例」）。随后的撤回必须在 worker 之外单独发，否则它会
            // 被 shutdownNow 一起丢掉。
            closing?.shutdownNow()
            if (previous != null) {
                withdraw(ManagementFactory.getPlatformMBeanServer(), previous)
            }
        }.onFailure { Diag.debug(TAG, "close 异常（忽略）：${it.message}") }
    }

    // ------------------------------------------------------------ worker 生命周期

    /** 惰性启动单守护线程（首次 offer/configure 时）。 */
    private fun ensureStarted() {
        synchronized(lock) {
            if (worker != null) return
            val executor = Executors.newSingleThreadScheduledExecutor { task ->
                // 守护线程：绝不能拦住 JVM 退出（宿主关窗时插件可能还没来得及 close）。
                Thread(task, "amll-bridge").apply { isDaemon = true }
            }
            runCatching {
                // initialDelay=0：首轮立即跑，免得第一次投喂白等一个周期。
                executor.scheduleWithFixedDelay({ reconcileSafely() }, 0L, RECONCILE_MS, TimeUnit.MILLISECONDS)
            }.onFailure {
                Diag.warn(TAG, "AMLL 桥线程启动失败：${it.message}")
                executor.shutdownNow()
                return
            }
            worker = executor
        }
    }

    /** worker 入口：任何异常都在这里终结，绝不让线程死掉（死了就再也不会 reconcile）。 */
    private fun reconcileSafely() {
        runCatching { reconcile() }.onFailure { Diag.debug(TAG, "reconcile 异常（忽略）：${it.message}") }
    }

    /**
     * 一轮对账：可用性检测 → 撤回过期内容 → 提交当前选择 → 同步底栏。
     *
     * 只在这条 worker 线程上跑，所以 MBean 调用的先后顺序是确定的：同一首歌不会被
     * 旧结果覆盖新结果，也不会出现「先 clear 后 submit 又被 clear」的乱序。
     */
    private fun reconcile() {
        val server = ManagementFactory.getPlatformMBeanServer()
        val ttmlName = TTML_NAME
        if (ttmlName == null) return

        if (!usable(server, ttmlName)) {
            onUnavailable(server)
            return
        }
        onAvailable()

        val identity = currentIdentity()
        val selected = synchronized(lock) { selection }
        val pushed = synchronized(lock) { submitted }

        // 已提交的内容不再属于当前曲目（切歌 / 宿主清空 / clear()）→ 撤回，下一轮再谈提交。
        if (pushed != null && identity?.trackId != pushed.trackId) {
            withdraw(server, pushed)
            synchronized(lock) { if (submitted == pushed) submitted = null }
            return
        }
        if (selected == null) {
            return
        }
        // R5：id 必须精确相等。identity 追不上（切歌瞬间）时这一轮什么都不做，
        // 下一轮再看——绝不拿 identity 兜底 selected.trackId。
        if (identity == null || identity.trackId != selected.trackId) {
            Diag.debug(
                TAG,
                "身份未就绪或已切歌，暂不提交：选择=${selected.trackId} " +
                    "当前=${identity?.trackId ?: "无"} " +
                    "当前path=${identity?.audioPath?.describePath() ?: "无"}",
            )
            return
        }
        // 同版本 + 同路径 = 接收器已持有正确内容，不重复投喂（AMLL 每次都会重新解析 XML）。
        val already = pushed != null && pushed.revision == selected.revision && pushed.audioPath == identity.audioPath
        if (already) return

        // 这一版被拒过：允许有限重试（真机缺陷 2026-12-12《东京不太热》——
        // 提交早于 AMLL 1 秒 Snapshot 轮询被拒一次即锁死整首，AMLL 用它自己
        // 搜到的歌词顶上 = 全屏歌词错配）。MAX_REJECT_RETRIES 次内继续重试；
        // 超过后放弃（防轰炸：worker 500ms 一轮，3 轮重试 ≈ 最多 6 次上游调用），
        // 等换曲 / 新歌词（revision 变）自然重来。
        if (rejected == selected.trackId to selected.revision && rejectRetries >= MAX_REJECT_RETRIES) return

        val ttml = convertOnce(selected)
        if (ttml.isNullOrBlank()) {
            // 转不出有效行（纯文本 / 无时间戳 / 解析失败）：不提交。结果是记下来的（见 convertOnce），
            // 同一份原文不会再转第二次 —— 以前这里什么都不记，worker 500ms 一轮就每轮重转一遍。
            Diag.debug(TAG, "歌词转不出 TTML，跳过提交：${selected.trackId}")
            return
        }

        // AMLL 新版有 selectLyrics（跟随宿主选择语义），老版只有 submitTtml → 回退。
        val operation = if (supportsSelect(server, ttmlName)) "selectLyrics" else "submitTtml"

        // 若已通过 External Playback 推送了当前曲目，提交身份必须换成 external 形态。
        //
        // 为什么：AMLL 的 TrackIdentity.matches 开头有一条硬规则 ——
        //   if ((id.startsWith("external:") && path.isEmpty()) ||
        //       (other.id.startsWith("external:") && other.path.isEmpty()))
        //       return id == other.id && path.isEmpty() && other.path.isEmpty()
        // 只要一侧是 external 且 path 空，就强制要求两边 id 相同**且两边 path 都为空**。
        // 所以 external 模式下必须传 external trackId + 空 path，传真实 path 必失败。
        val externalId = AmllExternalPlayback.currentExternalTrackId()
        val submitId = externalId ?: selected.trackId
        val submitPath = if (externalId != null) "" else identity.audioPath

        val accepted = invoke(
            server, ttmlName, operation,
            arrayOf<Any>(submitId, submitPath, ttml, 0L),
            SIG_TTML,
        )
        if (!accepted) {
            // 兜底第一招：真实 path 被拒时，改投空 path 再试一次。
            //
            // 理由：AMLL 的 TrackIdentity.matches 在「两端 path 都为空」时只比 id。
            // 若 AMLL 侧当前曲目身份的 path 恰好是空串（它取宿主 media.path，而某些
            // 宿主路径下该字段可能就是空），那么我方传真实 path 会命中
            //   if (path.isBlank() || other.path.isBlank()) return 两边都空 && id 相等
            // 这条分支并判 false；改投空 path 反而能通过。
            //
            // 但若 AMLL 侧 currentIdentity() 根本是 null（getCurrentMediaItem 拿不到曲目），
            // 短路在 ?. 上，matches 压根没被调用，投空 path 同样无效 —— 那种情况只能等上游修。
            //
            // 真机日志会同时出现两条不同的拒绝记录，据此区分是哪种情况：
            //   只拒绝真实 path、随后提交成功 → AMLL 侧 path 为空，本兜底生效；
            //   两条都拒绝                    → AMLL 侧 current 为 null，属上游缺陷。
            // 兜底：external 模式下上面已是空 path，这里只在非 external 时补试空 path。
            val retriedEmpty = if (submitPath.isEmpty()) false else invoke(
                server, ttmlName, operation,
                arrayOf<Any>(selected.trackId, "", ttml, 0L),
                SIG_TTML,
            )
            if (retriedEmpty) {
                Diag.debug(
                    TAG,
                    "AMLL 接受空 path 兜底（$operation）：id=${selected.trackId} " +
                        "（原 path 被拒，说明 AMLL 侧当前曲目 path 为空）",
                )
            } else {
                // 真实 path 与空 path 都被拒。两种可能：
                //   a) AMLL 侧 currentIdentity() 为 null（getCurrentMediaItem 拿不到曲目），
                //      matches 根本没被调用 —— 上游缺陷，本地无解；
                //   b) TTML 解析失败或 offset 越界 —— 已逐条排除，但保留日志以防回归。
                // 不重试轰炸：下一轮若身份或选择变了自然会重新尝试。
                Diag.debug(
                    TAG,
                    "AMLL 拒绝真实 path 与空 path（$operation）：id=${selected.trackId} " +
                        "我方path=${identity.audioPath.describePath()}" +
                        " TTML长度=${ttml.length}" +
                        "（两条都拒 = AMLL 侧 currentIdentity 为 null，属上游缺陷）",
                )
                // 记下这一版，后续轮次不再重试（见 rejected 字段的说明）。
                if (rejected == selected.trackId to selected.revision) {
                    rejectRetries++
                } else {
                    rejected = selected.trackId to selected.revision
                    rejectRetries = 1
                }
                Diag.debug(TAG, "selectLyrics 被拒，重试计数 $rejectRetries/$MAX_REJECT_RETRIES：${selected.trackId}")
                return
            }
            rejected = null
            rejectRetries = 0
        }
        Diag.debug(TAG, "已提交 TTML（$operation）：${selected.trackId} 长度=${ttml.length}")

        // P0：外部模式下 AMLL 的歌词文档只来自我们 MBean 的 Lyrics 属性
        //（AmllRuntime.externalDocument），selectLyrics 通道被绕过 —— 所以 TTML
        // 转换成功后必须同步挂进 ExternalPlayback 的缓存，换曲时由 publish/clear
        // 的身份门禁自动失效。这与 selectLyrics 投喂不冲突：两通道并存，老版 AMLL
        //（无 External Playback）仍走 selectLyrics。
        runCatching { AmllExternalPlayback.offerLyrics(selected.trackId, ttml) }
            .onFailure { Diag.debug(TAG, "Lyrics 缓存异常（忽略）：${it.message}") }

        // 提交途中宿主可能又切歌了：这时不能把「已提交」记在当前选择名下，
        // 否则这份内容永远不会被撤回（漏清 = AMLL 里挂着上一首的歌词）。
        val stillCurrent = currentIdentity()?.trackId == selected.trackId
        synchronized(lock) {
            if (stillCurrent && selection?.revision == selected.revision) {
                submitted = Pushed(selected.trackId, identity.audioPath, selected.revision)
            }
        }
        if (!stillCurrent) {
            withdraw(server, Pushed(selected.trackId, identity.audioPath, selected.revision))
            return
        }
        // ⑤底栏：统一入口（external 活跃走 submitExternalFooter，否则 Host 形态）。
        submitFooterForTrack(server, FOOTER_NAME, selected.trackId, identity.audioPath,
            arrayOf("匹配来源", "歌曲 ID"), arrayOf("酷狗音乐", kugouHash(selected.trackId)))
    }

    // ------------------------------------------------------------ 转换

    /**
     * 同一份原文只转一次 TTML（2026-12-13，线上日志实证）。
     *
     * ## 缺陷本体
     *
     * worker 是 500ms 一轮的循环。提交成功时会记下 `submitted`，之后不再重转；但**转不出**的那一轮
     * 什么都不记，于是每一轮都重新解析一遍原文、再记一条日志 —— 线上同一首歌 3 分钟打了 355 行
     * `歌词转不出 TTML`，另一首 287 行，间隔稳定 514ms。转不出是确定性的（原文没变，结果不会变），
     * 重转只是白费 CPU 加刷日志。
     *
     * ## 修法
     *
     * 结果跟着「选择版本」走（[Selection.revision]：每次新内容递增，同一首原文一字没变的重复登记不递增）：
     * 同一版本只转一次，转得出转不出都记；换了版本才重转。只留最近一条 —— 同一时刻桥只服务一首歌。
     */
    private var converted: Pair<Long, String?>? = null

    /**
     * 只串行化「转换」这一步。不复用 [lock]：[offer] 跑在宿主切歌回调上，不该等一次整份歌词的转换；
     * 会同时走到这里的只有 worker 与测试线程的对账。
     */
    private val convertLock = Any()

    /** 取这一版选择的 TTML：先查缓存，没有才真转；真转的结果（包括转不出）记下来。 */
    private fun convertOnce(selected: Selection): String? = synchronized(convertLock) {
        val cached = synchronized(lock) { converted }
        if (cached != null && cached.first == selected.revision) {
            cached.second
        } else {
            val convert: (String) -> String? = convertForTest ?: TtmlCodec::toTtml
            val ttml = runCatching { convert(selected.raw) }.getOrNull()
            synchronized(lock) { converted = selected.revision to ttml }
            ttml
        }
    }

    // ------------------------------------------------------------ 可用性

    /**
     * 接收器可用判定：isRegistered && ProtocolVersion==1 && Active==true。
     *
     * 三步任何一步抛异常（刚被注销、属性不存在）都按「不可用」处理——AMLL 的启停
     * 是常态，不是错误。footer 端点可能从未注册，同样走这条判定。
     */
    private fun usable(server: MBeanServer, name: ObjectName): Boolean = runCatching {
        server.isRegistered(name) &&
            (server.getAttribute(name, "ProtocolVersion") as? Int) == 1 &&
            (server.getAttribute(name, "Active") as? Boolean) == true
    }.getOrDefault(false)

    /** selectLyrics 是否存在（含缓存；缓存只在可用性翻转时失效）。 */
    private fun supportsSelect(server: MBeanServer, name: ObjectName): Boolean {
        synchronized(lock) { selectSupported }?.let { return it }
        val found = runCatching {
            // 注意：MBeanOperationInfo.signature 是 MBeanParameterInfo[]，
            // 签名串要逐项取 .type；误用 toList() 会得到参数信息对象而不是类型名。
            server.getMBeanInfo(name).operations.any { op ->
                op.name == "selectLyrics" &&
                    op.signature.map { it.type } == SIG_TTML.toList()
            }
        }.getOrDefault(false)
        synchronized(lock) { selectSupported = found }
        return found
    }

    private fun onAvailable() {
        val becameUp = synchronized(lock) {
            val wasDown = !receiverUp
            receiverUp = true
            wasDown
        }
        if (becameUp) {
            Diag.info(TAG, "AMLL 接收器可用，开始投喂")
        }
    }

    /**
     * 接收器不可用：状态翻转记一次日志，并尽力撤回「上一轮提交过」的内容。
     *
     * AMLL 停用时数据本就会被自己清空，这里的 clear 只是尽力而为（invoke 会
     * InstanceNotFound 被吞掉），但必须把 submitted 置空——否则 AMLL 重新启用后
     * 我们会误以为它还持有这份内容，永远不再重新提交（真机表现：重开 AMLL 后
     * 逐字歌词再也不回来）。
     */
    private fun onUnavailable(server: MBeanServer) {
        // 同 close()：状态用 synchronized 的返回值取净，避免 inline lambda 内赋值 val。
        val snapshot = synchronized(lock) {
            val pending = submitted
            val up = receiverUp
            submitted = null
            receiverUp = false
            // 接收器可能换成新版本重新注册，探测缓存必须失效。
            selectSupported = null
            externalFooterSupported = null
            pending to up
        }
        val previous = snapshot.first
        val wasUp = snapshot.second
        if (wasUp) {
            Diag.info(TAG, "AMLL 接收器不可用，暂停投喂（普通歌词照常）")
        }
        if (previous != null) {
            invoke(server, TTML_NAME, "clearTtml",
                arrayOf<Any>(previous.trackId, previous.audioPath), SIG_CLEAR)
            clearFooter(server, previous)
        }
    }

    // ------------------------------------------------------------ 撤回 / 底栏

    /** 撤回 TTML + 底栏。返回 false 只表示「无可撤回」，不是错误。 */
    private fun withdraw(server: MBeanServer, pushed: Pushed) {
        withdraw(server, FOOTER_NAME, pushed)
    }

    /** 可注入 receiver 的撤回（F1 测试入口）：footerReceiver 传 null 则只撤 TTML。 */
    internal fun withdraw(server: MBeanServer, footerReceiver: ObjectName?, pushed: Pushed) {
        invoke(server, TTML_NAME, "clearTtml",
            arrayOf<Any>(pushed.trackId, pushed.audioPath), SIG_CLEAR)
        // ⑤+F1（审查发现）：撤回与提交同形态。分流判据**不能**用 pushed.trackId
        // 前缀——Pushed 一律以 kugou-xxx 构造，前缀判断永不命中（死分支），external
        // 模式撤回全走 Host 形态，AMLL 端 External↔Host matches 恒 false → 撤不干净。
        // 正确判据是「此刻外部源是否活跃」，与 submitFooterForTrack 对齐。
        clearFooterForTrack(server, footerReceiver, pushed.trackId, pushed.audioPath,
            external = AmllExternalPlayback.externalIdentitySnapshot() != null)
        Diag.debug(TAG, "已撤回：${pushed.trackId}")
    }

    // ---------------------------------------------------------------- 底栏（⑤ external 形态）

    /** submitExternalFooter 签名：6 String + 1 long + 2 String[]（FooterReceiverMBean 编译产物）。 */
    private val SIG_FOOTER_EXTERNAL = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
        "java.lang.String", "long", "java.lang.String",
        "[Ljava.lang.String;", "[Ljava.lang.String;",
    )

    /** clearExternalFooter 签名：5 String + 1 long。 */
    private val SIG_FOOTER_CLEAR_EXTERNAL = arrayOf(
        "java.lang.String", "java.lang.String", "java.lang.String",
        "java.lang.String", "long", "java.lang.String",
    )

    /**
     * 底栏提交统一入口（⑤）：external 活跃时改投 external 形态身份。
     *
     * 根因（真机 19:45:25.749「底栏信息被拒」）：TTML 提交早已换 external 形态身份，
     * 底栏仍以 Host 形态（kugou-id + 真实 path）提交，而 AMLL 端
     * PlaybackIdentity.matches 对 External↔Host 恒 false（interop/PlaybackIdentity.kt
     * :17-20 data class 全等语义）——形态不匹配永远拒收。endpoint 等五元组取自
     * AmllExternalPlayback.externalIdentitySnapshot()，与 Snapshot 同源保证全等。
     * 包级可见：供 FooterExternalSubmitTest 直接驱动（不经过 worker 线程）。
     */
    /**
     * 探测 FooterReceiver 是否暴露 submitExternalFooter / clearExternalFooter（按官方规范校验操作签名）。
     * 缓存随接收器不可用翻转清空（见 [onUnavailable]），避免升级 AMLL 后仍停留在旧结论。
     */
    private fun supportsExternalFooter(server: MBeanServer, target: ObjectName): Boolean {
        synchronized(lock) { externalFooterSupported }?.let { return it }
        val found = runCatching {
            val ops = server.getMBeanInfo(target).operations
            ops.any { op ->
                op.name == "submitExternalFooter" &&
                    op.signature.map { it.type } == SIG_FOOTER_EXTERNAL.toList()
            } && ops.any { op ->
                op.name == "clearExternalFooter" &&
                    op.signature.map { it.type } == SIG_FOOTER_CLEAR_EXTERNAL.toList()
            }
        }.getOrDefault(false)
        synchronized(lock) { externalFooterSupported = found }
        return found
    }

    internal fun submitFooterForTrack(
        server: MBeanServer,
        receiver: ObjectName?,
        trackId: String,
        audioPath: String,
        keys: Array<String>,
        values: Array<String>,
    ) {
        val target = receiver ?: return
        if (!usable(server, target)) return
        val identity = AmllExternalPlayback.externalIdentitySnapshot()
        if (identity != null) {
            if (!supportsExternalFooter(server, target)) {
                Diag.debug(TAG, "FooterReceiver 未暴露 external 底栏扩展，跳过提交：$trackId")
                return
            }
            val accepted = invoke(
                server, target, "submitExternalFooter",
                arrayOf<Any>(
                    FOOTER_PROVIDER_ID, FOOTER_PROVIDER_NAME,
                    identity.endpoint, identity.playbackProvider,
                    identity.sessionId, identity.trackRevision, identity.uri,
                    keys, values,
                ),
                SIG_FOOTER_EXTERNAL,
            )
            if (accepted) Diag.debug(TAG, "已提交底栏（external 形态）：$trackId")
            else Diag.debug(TAG, "底栏被拒（external 形态）：$trackId")
        } else {
            // Host 形态：对传入的 receiver 直接调 submitFooter（保持与 external 分支
            // 同一 target，测试与生产语义一致；不能走 FOOTER_NAME 常量——那会把
            // 提交发到真 AMLL 端点而不是调用方指定的接收器）。
            val accepted = invoke(
                server, target, "submitFooter",
                arrayOf<Any>(FOOTER_PROVIDER_ID, FOOTER_PROVIDER_NAME, trackId, audioPath, keys, values),
                SIG_FOOTER,
            )
            if (accepted) Diag.debug(TAG, "已提交底栏（Host 形态）：$trackId")
            else Diag.debug(TAG, "底栏被拒（Host 形态）：$trackId")
        }
    }

    /** 底栏撤回统一入口（⑤）：形态与提交保持一致，external 模式走 clearExternalFooter。 */
    internal fun clearFooterForTrack(
        server: MBeanServer,
        receiver: ObjectName?,
        trackId: String,
        audioPath: String,
        external: Boolean,
    ) {
        val target = receiver ?: return
        if (!usable(server, target)) return
        if (external) {
            if (!supportsExternalFooter(server, target)) return
            val identity = AmllExternalPlayback.externalIdentitySnapshot() ?: return
            invoke(
                server, target, "clearExternalFooter",
                arrayOf<Any>(
                    FOOTER_PROVIDER_ID, identity.endpoint, identity.playbackProvider,
                    identity.sessionId, identity.trackRevision, identity.uri,
                ),
                SIG_FOOTER_CLEAR_EXTERNAL,
            )
        } else {
            invoke(
                server, target, "clearFooter",
                arrayOf<Any>(FOOTER_PROVIDER_ID, trackId, audioPath),
                SIG_FOOTER_CLEAR,
            )
        }
    }

    /**
     * 提交底栏信息（TTML 提交成功后对同一 (trackId, path) 同步一次）。
     *
     * 底栏与 TTML 相互独立、各自撤回（AMLL 文档明确），但对我们来说两者描述的是
     * 「同一首歌的歌词从哪来」，所以始终成对提交/撤回。端点不存在时静默 no-op：
     * 老版本 AMLL 没有底栏，属正常降级。
     */
    private fun submitFooter(server: MBeanServer, identity: HostIdentity, trackId: String) {
        val footer = FOOTER_NAME ?: return
        if (!usable(server, footer)) return
        val accepted = invoke(
            server, footer, "submitFooter",
            arrayOf<Any>(
                FOOTER_PROVIDER_ID,
                FOOTER_PROVIDER_NAME,
                trackId,
                identity.audioPath,
                arrayOf("匹配来源", "歌曲 ID"),
                arrayOf("酷狗音乐", kugouHash(trackId)),
            ),
            SIG_FOOTER,
        )
        if (accepted) {
            Diag.debug(TAG, "已提交底栏信息：$trackId")
        } else {
            Diag.debug(TAG, "底栏信息被拒：$trackId")
        }
    }

    /** 撤回底栏信息；端点不在或返回 false 都静默（文档：false 可能只是无可撤回）。 */
    private fun clearFooter(server: MBeanServer, pushed: Pushed) {
        val footer = FOOTER_NAME ?: return
        if (!usable(server, footer)) return
        invoke(server, footer, "clearFooter",
            arrayOf<Any>(FOOTER_PROVIDER_ID, pushed.trackId, pushed.audioPath), SIG_FOOTER_CLEAR)
    }

    /**
     * 从 MediaItem.id 取酷狗侧的曲目标识：去掉我们自己加的 `kugou-` 前缀。
     *
     * 不另做查表/反解析：id 的前缀后就是 AudioCache 登记时用的 hash（或 albumAudioId），
     * 底栏只是给人看的「歌曲 ID」，多此一举地回查反而引入新的失败点。
     */
    private fun kugouHash(trackId: String): String =
        trackId.removePrefix("kugou-").ifBlank { trackId }

    // ------------------------------------------------------------ 工具

    /** 取宿主当前身份；provider 抛异常按「无曲目」处理（不能因此中断 reconcile）。 */
    private fun currentIdentity(): HostIdentity? = runCatching {
        synchronized(lock) { identityProvider }?.current()
    }.getOrNull()?.takeIf { it.trackId.isNotBlank() }

    /** 一次 MBean 操作；任何 JMX 异常都折算成 false（契约里 false 就是「没成功」）。 */
    private fun invoke(
        server: MBeanServer,
        name: ObjectName?,
        operation: String,
        arguments: Array<Any>,
        signature: Array<String>,
    ): Boolean {
        val target = name ?: return false
        return runCatching { server.invoke(target, operation, arguments, signature) as? Boolean }
            .getOrNull() == true
    }

    /** ObjectName 常量只在类初始化时构造一次；写错了（改字符串时手抖）也不许影响插件加载。 */
    private fun objectName(value: String): ObjectName? =
        runCatching { ObjectName(value) }.getOrElse {
            Diag.warn(TAG, "ObjectName 非法：$value")
            null
        }

    /** 测试缝（A-4）：读当前 selection（停用态必须为 null）。 */
    internal fun currentSelectionForTest(): Pair<String, Long>? = synchronized(lock) { selection?.let { it.trackId to it.revision } }

    /** 仅测试：替换 TTML 转换器（默认 [TtmlCodec.toTtml]）。worker 线程读，所以 volatile。 */
    @Volatile
    internal var convertForTest: ((String) -> String?)? = null

    /** 仅测试：在调用线程上同步跑一轮对账（worker 自己的轮次照常进行）。 */
    internal fun reconcileOnceForTest() = reconcileSafely()
}