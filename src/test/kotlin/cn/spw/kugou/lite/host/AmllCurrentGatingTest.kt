package cn.spw.kugou.lite.host

import java.lang.management.ManagementFactory
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 投喂门禁：**桥的 selection 必须始终是「当前曲目」**，不能被队列预取污染。
 *
 * ## 真机缺陷（2026-11-28，决定性证据）
 *
 * 早期 [LyricsRegistry.put] 末尾无条件调 `AmllBridge.offer(trackId, raw)`。
 * 但 put 不只在切歌时调用：`PlaybackBridge` 建完队列后会**后台批量预取**
 * 整条队列的歌词，每次预取完成都会 put，每次 put 都覆盖桥的 selection。
 *
 * 于是 selection = 「最后一个预取完成的曲目」，与宿主在播什么无关：
 *
 *     17:25:59 [cache] 已缓存 30C94AE2...-flac.flac   ← 当前曲目，先完成
 *     17:26:01 [cache] 已缓存 AE1A3D1E...-flac.flac   ← 预取
 *     17:26:04 [cache] 已写入逐字歌词 573A19A2...-flac.lrc  ← 预取，最后完成
 *     17:27:37 [amll] 身份未就绪或已切歌，暂不提交：
 *              选择=kugou-573A19A2... 当前=kugou-30C94A...
 *
 * 桥被 573A（最后预取完的）占了 selection，而宿主在播 30C94A。
 * 桥自己的 id 精确校验（R5）正确地拒绝了提交 —— 但没有任何机制把
 * selection 纠正回当前曲目，于是**一次都没投喂成功**（真机 `已提交 TTML` = 0）。
 *
 * ## 修法
 *
 * 1. `put` 只在 `trackId == currentTrackId` 时投喂（预取不再污染 selection）；
 * 2. `markCurrent` 时若该曲歌词已在表里，补一次投喂
 *    （歌词常在成为当前曲目**之前**就到，尤其预取与缓存命中路径）。
 *
 * ## 与宿主直投链路（F28/F29）的关系
 *
 * **没有任何影响**：宿主只按 MediaItem.id 查 [LyricsRegistry.get]，既不读
 * 桥的 selection，也不读 currentTrackId 门禁。两条链路只在 put 里汇合一次，
 * 且歌词写表（`byId[id] = text`）在门禁之前，恒不发生短路。
 */
class AmllCurrentGatingTest {

    private lateinit var server: MBeanServer

    /** 宿主当前曲目身份。worker 线程读，所以 volatile。 */
    @Volatile
    private var identity: HostIdentity? = null

    /** 两行 KRC（毫秒词元），TtmlCodec 可转成合法 TTML。 */
    private val krc =
        "[1000,2000]<0,500,0>你<500,500,0>好\n" +
            "[3500,1000]<0,500,0>世<500,500,0>界"

    /**
     * 判断某次提交是否对应原始曲目 [rawId]。
     *
     * 背景：接上 AMLL 的 External Playback 之后，提交身份会变成 `external:...`
     * 形式（见 AmllExternalPlayback.computeTrackId），字面上不再等于 kugou-xxx。
     * 但那个 external id 的尾部就嵌着原始 uri，所以这里两种都认：
     * 没有外部推送时是原值，有推送时是「长度:值」串尾部的原值。
     *
     * 本类要验的是「投喂给了哪首歌」这个门禁语义，不该被身份编码形式绑架。
     */
    private fun TtmlCall.isFor(rawId: String): Boolean =
        trackId == rawId || (trackId.startsWith("external:") && trackId.endsWith(":" + rawId) ||
            trackId.startsWith("external:") && trackId.contains(rawId))

    @BeforeTest
    fun setUp() {
        server = ManagementFactory.getPlatformMBeanServer()
        dropRegistered()
        AmllBridge.close()
        identity = null
        // LyricsRegistry 是 object，跨测试类共享：显式清空当前曲目，避免互相污染。
        LyricsRegistry.markCurrent("")
        // 同理，外部播放源也是进程级单例：别的测试类推过的曲目必须清掉，
        // 否则提交身份会被换成 external:* ，本类的原始 trackId 断言全错。
        AmllExternalPlayback.reset()
        AmllBridge.configure(
            object : HostIdentityProvider {
                override fun current(): HostIdentity? = identity
            },
        )
    }

    @AfterTest
    fun tearDown() {
        AmllBridge.close()
        dropRegistered()
        identity = null
        LyricsRegistry.markCurrent("")
    }

    private fun dropRegistered() {
        runCatching { if (server.isRegistered(TTML_NAME)) server.unregisterMBean(TTML_NAME) }
        runCatching { if (server.isRegistered(FOOTER_NAME)) server.unregisterMBean(FOOTER_NAME) }
    }

    private fun installTtml(record: Recorder) {
        if (server.isRegistered(TTML_NAME)) runCatching { server.unregisterMBean(TTML_NAME) }
        server.registerMBean(
            StandardMBean<LegacyTtmlReceiver>(LegacyReceiver(record), LegacyTtmlReceiver::class.java, false),
            TTML_NAME,
        )
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(POLL_MS)
        }
        assertTrue(condition(), "等待超时（${WAIT_MS}ms）：$what")
    }

    /** 等两个以上 reconcile 周期，用于「不该发生」的断言。 */
    private fun settle() = Thread.sleep(1_200L)

    // ---------------------------------------------------------------- 用例 1

    /**
     * **核心回归**：精确复现真机时序 —— 当前曲目歌词先到、身份稍后才就绪，
     * 中途穿插队列预取。桥必须最终投喂**当前曲目**，不能被预取抢走 selection。
     *
     * 旧实现下这条必红：预取把 selection 换成 PREFETCH，身份就绪后
     * `identity.trackId != selected.trackId` 恒成立，一次都不投喂。
     */
    @Test
    fun `预取歌词不得抢走当前曲目的投喂权`() {
        val record = Recorder()
        installTtml(record)

        val current = "kugou-GATE-CURRENT"
        // 1) 宿主已经切到 current，但 TrackWatcher 的身份还没读到（真机常见：
        //    切歌瞬间 PlaybackController 反射失败，identity 短暂为 null）。
        LyricsRegistry.markCurrent(current)
        identity = null

        // 2) 当前曲目的歌词先到 → 此时身份未就绪，投不出去是正常的
        LyricsRegistry.put(current, krc)
        settle()

        // 3) 队列后台预取另外两首（宿主仍在播 current）。
        //    旧实现：selection 被换成 PREFETCH-B，永久丢失当前曲目。
        LyricsRegistry.put("kugou-GATE-PREFETCH-A", krc)
        LyricsRegistry.put("kugou-GATE-PREFETCH-B", krc)
        settle()

        // 4) 身份终于就绪
        identity = HostIdentity(current, "/m/gate.flac")

        awaitTrue(
            "身份就绪后必须投喂当前曲目——旧实现里 selection 已被预取抢占，" +
                "桥会一直打印「已切歌」而永不投喂（真机：选择=573A 当前=30C94A）",
        ) {
            record.submits.any { it.isFor(current) }
        }
        assertTrue(
            record.submits.none { it.trackId.contains("kugou-GATE-PREFETCH") },
            "预取曲目绝不能被投喂，实际投喂过：${record.submits.map { it.trackId }}",
        )
    }

    // ---------------------------------------------------------------- 用例 2

    /**
     * 歌词**先于切歌**就绪（预取 / 缓存命中路径）：切到这首时必须补投喂。
     *
     * 否则门禁会把这条正常路径也挡死 —— 预取时 current 不是它，等切过去
     * 时 put 早已发生，再没有人调 offer。
     */
    @Test
    fun `切歌时补投喂已在表里的歌词`() {
        val record = Recorder()
        installTtml(record)

        val other = "kugou-GATE-OTHER"
        val later = "kugou-GATE-LATER"
        LyricsRegistry.markCurrent(other)
        identity = HostIdentity(other, "/m/other.flac")

        // 1. 预取：先把 later 的歌词登记进来，此时它不是当前曲目 → 不投喂
        LyricsRegistry.put(later, krc)
        settle()
        assertTrue(
            record.submits.none { it.isFor(later) },
            "未切到该曲目前不得投喂，实际：${record.submits.map { it.trackId }}",
        )

        // 2. 宿主真的切到这首
        identity = HostIdentity(later, "/m/later.flac")
        LyricsRegistry.markCurrent(later)

        awaitTrue("切歌时应补投喂已在表里的歌词") {
            record.submits.any { it.isFor(later) }
        }
        assertTrue(record.submits.last().isFor(later), "最后一次提交必须对应 $later，实际=${record.submits.last().trackId}")
    }

    // ---------------------------------------------------------------- 用例 3

    /**
     * 补投喂给 AMLL 的必须是**原始 KRC**，不是注册表里的增强 LRC。
     *
     * 判据同 [AmllWiringSmokeTest]：raw KRC 走 fromKrc 分支，每字一个带 begin 的 span；
     * 增强 LRC 会被当成普通 LRC，整行只有一个无时间 span。
     *
     * 这条约束必须同时成立在两条投喂路径上（put 直投、markCurrent 补投），
     * 所以 byId 之外还要存一份 raw。
     */
    @Test
    fun `切歌补投喂仍传原始KRC`() {
        val record = Recorder()
        installTtml(record)

        val id = "kugou-GATE-RAW"
        LyricsRegistry.markCurrent("kugou-GATE-ELSEWHERE")
        identity = HostIdentity("kugou-GATE-ELSEWHERE", "/m/elsewhere.flac")

        LyricsRegistry.put(id, krc) // 预取：只登记，不投喂
        settle()
        identity = HostIdentity(id, "/m/raw.flac")
        LyricsRegistry.markCurrent(id)

        awaitTrue("应补投喂") { record.submits.any { it.isFor(id) } }
        val ttml = record.submits.first { it.isFor(id) }.ttml
        val timedSpans = Regex("""<span begin="\d{2}:\d{2}:\d{2}\.\d{3}""").findAll(ttml).count()
        assertTrue(
            timedSpans >= 2,
            "补投喂也必须传原始 KRC（每字带毫秒 span）；若为 0 说明传成了增强 LRC。TTML=$ttml",
        )
    }

    // ---------------------------------------------------------------- 用例 4

    /**
     * 门禁不得影响宿主直投链路（R5/R6 前提）：非当前曲目的歌词照样要进表。
     *
     * 宿主扩展点按 MediaItem.id 查表，与「是否当前曲目」无关；预取的歌词
     * 必须能被宿主查到，否则预取就白做了。
     */
    @Test
    fun `非当前曲目的歌词仍进注册表供宿主查询`() {
        val record = Recorder()
        installTtml(record)
        LyricsRegistry.markCurrent("kugou-GATE-BUSY")
        identity = HostIdentity("kugou-GATE-BUSY", "/m/busy.flac")

        val shelved = "kugou-GATE-SHELVED"
        LyricsRegistry.put(shelved, krc)
        settle()

        val stored = LyricsRegistry.get(shelved)
        assertTrue(
            stored != null && stored.isNotBlank(),
            "宿主直投链路必须照常拿到歌词——门禁只管是否投喂 AMLL，不管登记",
        )
        assertTrue(
            stored.contains("[00:01.00]"),
            "注册表应存增强 LRC（1000ms → [00:01.00]），实际：$stored",
        )
    }

    private companion object {
        const val WAIT_MS = 2_000L
        const val POLL_MS = 20L
        val TTML_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
        val FOOTER_NAME: ObjectName = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
    }
}
