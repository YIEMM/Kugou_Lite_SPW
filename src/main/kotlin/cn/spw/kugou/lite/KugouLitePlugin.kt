package cn.spw.kugou.lite

import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.WorkshopApi
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.host.PageInjection
import cn.spw.kugou.lite.sidecar.ApiExec
import cn.spw.kugou.lite.sidecar.AudioCache
import cn.spw.kugou.lite.sidecar.CacheIndex
import cn.spw.kugou.lite.ui.CoverLoader
import cn.spw.kugou.lite.sidecar.AuthStore
import cn.spw.kugou.lite.sidecar.CacheQuota
import cn.spw.kugou.lite.sidecar.DiscoverConfig
import java.io.File
import cn.spw.kugou.lite.sidecar.Settings
import cn.spw.kugou.lite.sidecar.SidecarManager
import cn.spw.kugou.lite.ui.PageNav

/**
 * Kugou Lite 插件入口。
 *
 * `start()` 里只做装配，所有失败都降级为诊断日志 ——
 * 插件启动期抛异常会让 SPW 把插件标为损坏并禁用。
 */
class KugouLitePlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext) {

    override fun start() {
        Diag.info("=== start ===")
        runCatching {
            Diag.info("pluginId=${pluginContext.pluginId}")
            Diag.info("pluginVersion=${pluginContext.pluginVersion}")
            Diag.info("spwVersion=${pluginContext.spwVersion}")
            Diag.info("channel=${pluginContext.spwChannel}")
        }.onFailure { Diag.error("读取插件上下文失败", it) }

        // P3：初始化在线能力（原生边车目录 + 登录态）。
        // 全部包在 runCatching 里：在线功能是可选增强，失败不能影响插件本体。
        runCatching {
            val dir = Diag.dataDir
            Diag.info("dataDir=${dir.absolutePath}")
            SidecarManager.configure(dir)
            AuthStore.configure(dir)
            Settings.configure(dir)
            cn.spw.kugou.lite.sidecar.CustomWidgetStore.configure(dir)
            DiscoverConfig.configure(dir)
            cn.spw.kugou.lite.sidecar.RecentPlaylistStore.configure(dir)
        cn.spw.kugou.lite.sidecar.WelfareApi.configure(dir)
        // 关注状态的本地记忆（服务端 user_status 不回落，见裁决 R3）
        cn.spw.kugou.lite.ui.FollowStore.configure(dir)
            // 音频下载缓存：宿主要用本地文件路径才能可靠播放（见 AudioCache 类文档）。
            // 缓存根目录可被设置覆盖（用户需求：存储位置灵活变更）；启动时按容量上限 LRU 淘汰。
            val cacheRoot = Settings.cacheDirOverride.takeIf { it.isNotBlank() }?.let(::File) ?: dir
            // cacheRoot 必须落日志：override 失效/乱码时缓存会静默写到错误位置且无从发现（F36 审计 R9）
            Diag.info("缓存根目录=${cacheRoot.absolutePath}${if (Settings.cacheDirOverride.isBlank()) "（默认）" else "（override）"}")
            AudioCache.configure(cacheRoot)
            CoverLoader.configure(cacheRoot)
            // 封面限流配额应用设置值（用户需求：限流参数可在设置中调整）
            cn.spw.kugou.lite.ui.CoverRateLimiter.DEFAULT.visiblePerSecond = Settings.coverRateVisible
            cn.spw.kugou.lite.ui.CoverRateLimiter.DEFAULT.invisiblePerSecond = Settings.coverRateInvisible
            // 容量上限 LRU 淘汰移到后台执行（F36-R3），见 startCacheQuotaMaintenance
            startCacheQuotaMaintenance(cacheRoot)
            // 旧缓存改名（见 CacheMigration）：文件名从「哈希-音质」改成「曲名 - 歌手」。
            // 扫描要豁免宿主队列正在引用的文件，所以先装配队列路径的来源；延后一点排，
            // 等宿主把上次的队列恢复出来。之后每次换队列，TrackWatcher 会再排。
            // waitForHostQueue：到点时宿主队列还是空的（可能恢复得比我们慢），隔一会儿再看，
            // 不然被恢复的队列引用着的旧文件会被改掉名字（见 AudioCache.startupSweepDecision）。
            AudioCache.hostQueuePaths = { cn.spw.kugou.lite.host.TrackWatcher.hostQueueLocalPaths() }
            AudioCache.scheduleLegacySweep(delayMs = 10_000L, waitForHostQueue = true)
            // 登录态不需要注入给边车：Rust 版是进程内服务，KugouApi 每次请求
            // 都从 AuthStore 读 token 并通过 Cookie 头传给本地服务（见 KugouApi.get）。
            Diag.info("在线能力已就绪：登录=${AuthStore.isLoggedIn}")
        }.onFailure { Diag.error("初始化在线能力失败", it) }

        // CLASS_TRANSFORM 是注入前提；未授权就降级为「只读模式」，不崩溃
        val granted = runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)
        }.getOrDefault(false)
        Diag.info("CLASS_TRANSFORM granted=$granted")

        if (granted) {
            // 全量扫描宿主归档要 8 秒左右，必须异步，否则会卡住启动
            PageInjection.installAsync()
        } else {
            Diag.warn("未授权 class-transform，页面注入跳过。请到插件设置勾选后重启。")
        }

        // 自动签到（用户选择「自动 + 失败提示」）：异步、每天一次、失败只记录不弹窗。
        // 用 ApiExec 后台线程，绝不阻塞启动或组合树。
        runCatching {
            val welfare = cn.spw.kugou.lite.sidecar.WelfareApi
            if (welfare.autoSignIn && AuthStore.isLoggedIn) {
                cn.spw.kugou.lite.sidecar.ApiExec.run(onResult = {}) {
                    // 关键：插件刚加载时边车往往尚未启动，必须先拉起边车再发签到请求，
                    // 否则会直接命中「签到请求无响应」并误把今日锁死为已尝试。
                    if (!SidecarManager.isRunning()) {
                        runCatching { SidecarManager.ensureStarted() }
                    }
                    if (!SidecarManager.isRunning()) {
                        Diag.warn("[welfare] 自动签到暂缓：边车未就绪")
                        return@run
                    }
                    val day = cn.spw.kugou.lite.sidecar.receiveDayFrom(welfare.serverTimestampSec())
                    val uid = AuthStore.userId.orEmpty()
                    if (!welfare.alreadyTriedToday(uid, day)) {
                        val (ok, msg) = welfare.signIn(day)
                        // 仅当确实触达服务端（非本地无响应）或成功时才记「今日已尝试」，避免网络/边车瞬断锁死一整天
                        if (ok || !msg.contains("无响应")) {
                            welfare.markTriedToday(uid, day)
                        }
                        if (ok) {
                            welfare.markSigned(uid, day)
                        }
                        welfare.lastResult = (if (ok) "自动签到 ✓ " else "自动签到 ✗ ") + msg
                        Diag.info("[welfare] ${welfare.lastResult}")
                    }
                }
            }
        }.onFailure { Diag.warn("[welfare] 自动签到跳过：${it.message}") }

        // 「AMLL适配」总开关接线（R23）。
        //
        // ## 为什么在这里 configure
        //
        // 桥的身份来源是 TrackWatcher。放在本方法末尾（在线能力、权限、
        // 页面注入都已就绪）而不是最前面，保证：
        // - Settings 已 configure，开关读得到；
        // - 走到这里插件本体已经能正常工作，桥出问题只影响 AMLL 增强。
        //
        // ## 开关管住全部 AMLL 互通（歌词投喂 + 底栏 + 外部播放源）
        //
        // 打开时：桥接线；外部播放源不在这里注册（等第一次 publish 才注册，
        // 避免还没播歌就抢走 AMLL 的界面控制权）。
        //
        // 关闭时做两件事：
        // 1. 不接线：identityProvider 保持 null，桥的 worker 即便被 offer 唤醒，
        //    也只会每轮读到「无身份」而静默空转 —— 一字节 TTML 都不会投喂；
        // 2. **必须**调 AmllExternalPlayback.setEnabled(false)（内部会 close()）。
        //    这是 R23 的核心：
        //    只关桥不注销外部播放源的话，上一轮会话（或本次启动更早的某条路径）
        //    注册的 MBean 会继续挂着，AMLL 仍停在「外部播放」模式 ——
        //    用户反馈过这个副作用：歌词能显示，但封面 / 进度 / 播放控制 /
        //    播放列表全异常。注销后 AMLL 立刻恢复原生界面。
        //    同时把门闩关掉，防止后续切歌的 publish() 又把它注册回来。
        //
        // ## 为什么 fail-safe
        //
        // AMLL 是可选增强。configure 抛异常（JMX 不可用、AMLL 类没在这条
        // classpath 上等）绝不能把插件标成损坏 —— 同本方法开头所有 runCatching
        // 的理由一致。
        runCatching {
            if (Settings.amllBridge) {
                // 先把门闩打开：本次是「允许互通」，后续切歌 publish 才能注册。
                cn.spw.kugou.lite.host.AmllExternalPlayback.setEnabled(true)
                cn.spw.kugou.lite.host.AmllPlayerExtensions.setEnabled(true)
                cn.spw.kugou.lite.host.AmllBridge.configure(
                    object : cn.spw.kugou.lite.host.HostIdentityProvider {
                        override fun current(): cn.spw.kugou.lite.host.HostIdentity? =
                            cn.spw.kugou.lite.host.TrackWatcher.currentIdentity()
                    },
                )
                Diag.info("[amll] AMLL适配已开启：桥已接线（身份来源=TrackWatcher.currentIdentity），频谱扩展已注册，外部播放源待点歌后注册")
            } else {
                // 关闸 + 注销：两步都要，缺一步 MBean 就会复活或残留。
                cn.spw.kugou.lite.host.AmllPlayerExtensions.setEnabled(false)
                cn.spw.kugou.lite.host.AmllCoverBridge.resetProbe()
                cn.spw.kugou.lite.host.AmllExternalPlayback.setEnabled(false)
                Diag.info("[amll] AMLL适配已关闭（设置 amllBridge=false）：不接线，外部播放源与扩展已注销，AMLL 走原生界面")
            }
        }.onFailure { Diag.warn("[amll] AMLL适配接线失败（不影响插件）：${it.message}") }

        // 重启接管（交接文档 HANDOFF-2026-12-migration.b1.md 九-11）：
        // SPW 重启后宿主自己恢复了上次的队列，而切歌监听原先只在点开插件页点歌之后才
        // 启动，且只认本进程登记过的队列 —— 恢复出来的队列里，空占位的歌切过去没有声音，
        // 缓冲条、邻位淘汰豁免、预载也都不工作。
        // 现在插件一启动就起监听：监听读到宿主当前曲目是我们的、而本进程还没登记过队列，
        // 就把恢复的队列接管过来（规则见 TrackWatcher.tryTakeover）。当前曲目有地址时
        // 什么都不动；是空占位才补地址，而且不起播。
        //
        // 放在最后：AMLL 桥在此之前已接线，首轮轮询读到的身份才交得出去。
        // 接管只在单测里验证过、没上真机；出问题时把 TrackWatcher.takeoverEnabled 置为 false。
        runCatching {
            if (cn.spw.kugou.lite.host.TrackWatcher.takeoverEnabled) {
                cn.spw.kugou.lite.host.TrackWatcher.start()
            }
        }.onFailure { Diag.warn("启动切歌监听失败（不影响插件）：${it.message}") }

        Diag.info("=== start 完成 ===")
    }

    /**
     * 启动期缓存容量维护（F36-R3）：把 [CacheQuota.enforce] 挪到 ApiExec 后台执行。
     *
     * ## 为什么必须异步
     *
     * enforce 要 `listFiles` + 逐文件求和 + 删除：上限可设 100 GB
     * （`Settings.cacheLimitGb`），全量填充时是数千个文件，同步跑在 start()
     * 里会阻塞插件启动。同文件 [PageInjection.installAsync] 的注释已经吃过
     * 一遍这个亏（「全量扫描宿主归档要 8 秒左右，必须异步，否则会卡住启动」）
     * —— 缓存目录全量求和是同类量级的磁盘扫描，必须同样处理。
     *
     * ## 与「缓存目录变更 / 清除缓存」的并发关系
     *
     * 三者都提交到 ApiExec 同一个线程池（固定 3 线程）：启动期 enforce 跑的时候
     * 用户还没看到界面，实践中不会与页面触发的清除/目录变更重叠；即便真的重叠
     * 也无害 —— 两侧都是纯删除（enforce 按配额删、clear 全删、迁移是改名搬走），
     * 文件已不存在时 `File.delete()` 只是返回 false，`runCatching` 吃掉，
     * 最坏情况是少删几个文件，下次启动 enforce 会再补一刀，不存在数据竞争。
     * enforce 不再阻塞 start() 之后它才跑，最坏情况只是启动头几秒里
     * 缓存暂时超限（与原同步版相比只是淘汰晚发生，无害）。
     *
     * 淘汰完成后的日志文案与原同步版本保持一致；失败降级也照旧
     * 只记 warn 不影响启动（R22）。
     */
    private fun startCacheQuotaMaintenance(cacheRoot: File) {
        cn.spw.kugou.lite.sidecar.ApiExec.run(onResult = { result ->
            // 与原同步版本相同的降级语义：检查失败不影响启动。
            result.onFailure { Diag.warn("缓存容量检查失败（不影响启动）：${it.message}") }
        }) {
            val limit = Settings.cacheLimitGb * 1024L * 1024L * 1024L
            // G7 三件套（用户原话：LRU 淘汰必须原子清除 mp3 + lrc/krc + LyricsRegistry
            // 登记；或淘汰前检查该文件是否在当前播放队列邻位 ±4 首，在则跳过）：
            // ① 邻位豁免：TrackWatcher.keepNamesAroundCurrent 取当前曲 ±4 首已缓存
            //    文件名进 keepNames（启动期队列未登记 → 空集 = 零豁免，与旧行为一致）。
            // ② sidecar 连带：evictAudioWithSidecars 删音频时原子删同名 lrc/krc（返回值只含音频）。
            // ③ 登记清除：unregisterEvicted 把被淘汰音频的歌词登记同步移除（防悬空）。
            // 封面目录无 sidecar/歌词概念，仍走通用 enforce。
            val keep = runCatching { cn.spw.kugou.lite.host.TrackWatcher.keepNamesAroundCurrent() }
                .getOrDefault(emptySet())
            val droppedAudio = CacheQuota.evictAudioWithSidecars(File(cacheRoot, "audio-cache"), limit, keep)
            // 封面目录的索引记录「封面网址 → 文件名」，被淘汰掉等于丢了全部缩略图的归属
            val coverKeepStems = keep.mapTo(HashSet()) { CacheQuota.coverStemKey(it) }
            val droppedCover = CacheQuota.enforce(
                File(cacheRoot, "cover-cache"), limit, keepNames = setOf(CacheIndex.FILE_NAME),
                keepStems = coverKeepStems,
            )
            cn.spw.kugou.lite.host.CacheEvictionGuard.unregisterEvicted(droppedAudio)
            val dropped = droppedAudio + droppedCover
            if (dropped.isNotEmpty()) Diag.info("缓存容量 ${Settings.cacheLimitGb}GB：LRU 淘汰 ${dropped.size} 个文件（音频 ${droppedAudio.size} 个含随附歌词，封面 ${droppedCover.size} 个）")
        }
    }

    override fun stop() {
        Diag.info("=== stop ===")
        PageInjection.uninstall()
        // **先停 AMLL 桥，再停 TrackWatcher**：桥的 worker 每 500ms 会向身份来源
        // 要一次当前曲目，而身份来源就是 TrackWatcher。顺序颠倒的话，那 500ms 的
        // 窗口里 worker 仍会去读一个「已经 stop 掉」的监听器 —— 白跑一轮反射，
        // 且 close() 的撤回可能撞上宿主正在清空播放状态。
        //
        // close() 本身也是 fail-safe（内部全 runCatching）：AMLL 没装时它就是
        // 一次空操作，绝不能因此中断后续 stop 流程。
        runCatching { cn.spw.kugou.lite.host.AmllBridge.close() }
        runCatching { cn.spw.kugou.lite.host.AmllPlayerExtensions.setEnabled(false) }
        runCatching { cn.spw.kugou.lite.host.AmllCoverBridge.resetProbe() }
        // 同时注销外部播放源（R23）：插件卸载后若 MBean 还挂着，AMLL 会一直
        // 认为「有个外部音源在播」，界面停留在外部播放模式（封面/进度/播放
        // 控制异常），而我们已经不再推送 —— 那是最坏的状态：既没增强，又坏了原生。
        // 走 setEnabled(false) 而不是裸 close()：顺手关闸，防止 daemon 线程里
        // 还在路上的 publish 把它注册回来。
        runCatching { cn.spw.kugou.lite.host.AmllExternalPlayback.setEnabled(false) }
        // 必须停掉切歌监听：它是 daemon 线程，插件停止后仍会按 700ms 轮询，
        // 直到宿主进程退出（N18 附带问题 / BUG-31 家族）。
        runCatching { cn.spw.kugou.lite.host.TrackWatcher.stop() }
        // 2026-12-17（A4）：五个常驻调度器统一关闭（都是可按需懒重建的 Resettable*）。
        // 旧实现从不 shutdown，插件停用后线程仍留到进程退出；一次性 shutdown 又会让「停用→立即启用」提交被拒。
        runCatching { cn.spw.kugou.lite.host.TrackWatcher.shutdownReportExecutorForUnload() }
        runCatching { cn.spw.kugou.lite.host.PlaybackBridge.shutdownDelayedPlayExecutorForUnload() }
        runCatching { cn.spw.kugou.lite.host.PreloadScheduler.shutdownExecutorForUnload() }
        runCatching { cn.spw.kugou.lite.host.LyricsRegistry.shutdownDeferredForUnload() }
        runCatching { cn.spw.kugou.lite.host.BufferIndicator.shutdownTimerForUnload() }
        // 旧缓存扫描线程也是 daemon，停插件时一并收掉
        runCatching { AudioCache.shutdownSweeper() }

        ApiExec.shutdown()
        SidecarManager.stop()
        PageNav.reset()
    }
}
