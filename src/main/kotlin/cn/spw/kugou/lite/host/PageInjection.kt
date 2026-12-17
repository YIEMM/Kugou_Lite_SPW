package cn.spw.kugou.lite.host

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import cn.spw.kugou.lite.diag.Diag
import cn.spw.kugou.lite.ui.KugouLitePage
import cn.spw.kugou.lite.ui.KugouLiteTitleButton
import cn.spw.kugou.lite.ui.PageState
import cn.spw.kugou.lite.sidecar.Settings
import java.util.concurrent.atomic.AtomicInteger

/**
 * 注入层：**标题栏入口 + 导航内页面**。
 *
 * ## 设计修正（重要）
 *
 * 早期版本在 `MainWindowContent` 上 `afterComposable` 插入一个铺满整个窗口的浮层。
 * 这在真机上暴露了两个问题，已彻底废弃：
 *
 * 1. **浮层顶栏与宿主标题栏重叠**。浮层从 (0,0) 开始铺满，它自己的「关闭」按钮正好压在
 *    宿主右上角的 □/✕ caption 按钮上。用户点击时命中哪一个取决于 Compose 的命中测试顺序，
 *    实测导致宿主窗口消失（进程仍存活）——这不是崩溃，是点到了宿主的最小化/关闭。
 *    教训：**注入内容绝不能与宿主 caption 区重叠**。
 * 2. **浮层不是「导航内部」**。宿主的标题栏、侧栏、底部播放条都被盖住，
 *    视觉上完全脱离宿主，与「插件页面应该是播放器的一部分」的预期不符。
 *
 * 现方案改为两段式，与网易云工坊插件（`spw-netease-plugin`）验证过的做法一致：
 *
 * - **入口**：在 `CaptionButtons`（宿主标题栏右侧「账户 / 刷新应用库」那一条 Row）里，
 *   以 `afterComposable` 追加一个宿主原生 `BasicCaptionButton`。它是**行内同级子项**，
 *   由宿主 Row 布局管理，因此永远不可能与 □/✕ 重叠。
 * - **页面**：用 `replaceComposable` 替换宿主导航页 `ModConfigScreen` 的调用点
 *   （唯一调用方是 `ComposableSingletons$AppNavigation_desktopKt`），并且**只在本插件自己的
 *   路由**（`ScreenRoute$ModConfigContent.pluginId == cn.spw.kugou.lite`）时才绘制酷狗页面，
 *   其它插件、路由缺失、类型不认识一律**回调宿主原方法**。
 *
 * 这样酷狗页面就渲染在宿主导航内容区里，标题栏、侧栏、底部播放条全部保留，
 * 页面外框由宿主 `BasicScreen` 提供，外观与宿主自己的二级页面完全一致。
 *
 * ## 为什么「页面」要挂在 ModConfigScreen 而不是新建路由
 *
 * 宿主的 `ScreenRoute` 是编译进宿主的固定集合（`ScreenRoute$Workshop`、`$ModManagement`、
 * `$ModConfigContent` 等），导航分发是对这些类型的 `when`。插件**无法新增**路由类型，
 * 也无法让宿主的导航分发认识一个新类型。`ModConfigScreen` 是宿主给所有工坊插件预留的
 * 「本插件配置页」容器，它的路由里带 `pluginId`，所以这是唯一能进入导航内部的官方通道。
 *
 * ## 硬约束
 *
 * - 宿主把插件组合期抛出的异常升级成 `FATAL_FAILURE` / `PLUGIN_FATAL` 并**终止进程**，
 *   而 Compose 编译器禁止在 `@Composable` 调用外套 try-catch
 *   （`ILLEGAL_RUN_CATCHING_AROUND_COMPOSABLE`），因此**组合期兜底在框架层面不可能**。
 *   安全必须靠设计保证：所有反射 ABI 在安装阶段预检（[HostSalt.validate]），
 *   页面组件全部是宿主原生组件，不做任何可能抛异常的数据访问。
 * - 绘制前必须校验路由，非本插件路由一律让宿主原方法接管。
 */
object PageInjection {

    private const val TAG = "inject"

    /** 本插件在宿主工坊里的插件 ID，与 `build.gradle.kts` 的 `spmod` 配置一致。 */
    const val PLUGIN_ID = "cn.spw.kugou.lite"

    /**
     * 导航页挂载点：宿主 `ModConfigScreen`。
     *
     * `resolve_target.py` 实测（1.19.3）：
     * - 声明类 `androidx/compose/ui/<假名 0B8F>`（`ModConfigScreenKt`）
     * - 方法 `<假名 037F>`，源码 `ModConfigScreen.kt:49`
     * - 业务参数 `[ScreenRoute$ModConfigContent, <ViewModel 混淆名>]`
     * - **唯一调用方** `com/xuncorp/voxzen/ui/navigation/ComposableSingletons$AppNavigation_desktopKt`
     */
    private const val PAGE_CLASS = "com.xuncorp.voxzen.ui.screen.workshop.ModConfigScreen"
    private const val PAGE_FUNCTION = "ModConfigScreen"

    /** 宿主路由类（未混淆，可直接用类名）。 */
    private const val ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$ModConfigContent"

    /**
     * 标题栏按钮锚点：宿主 `DebugCaptionButton`。
     *
     * 它的**唯一调用方**是 `CaptionButtons`（`androidx/compose/ui/<假名 0A88>`，
     * `MainTitleBar.desktop.kt:25`），而 `CaptionButtons` 正是宿主标题栏右侧
     * 「账户 / 刷新应用库」那一条按钮 Row。`afterComposable` 追加的是 Row 的行内同级子项。
     */
    private const val TITLE_ANCHOR_CLASS = "com.xuncorp.voxzen.ui.main.titlebar.DebugCaptionButton"
    private const val TITLE_ANCHOR_FUNCTION = "DebugCaptionButton"

    // BUG-32 / N24：install 与 uninstall 用同一把锁互斥（installAsync 线程与
    // 插件 stop() 可并发，旧实现幂等守卫无锁，可能双重注册 hook 或边装边卸）；
    // 句柄字段加 @Volatile —— pageHandle 曾是非 volatile，安装线程的写入对
    // 组合期线程没有可见性保证。
    private val guard = InstallGuard(
        onSkip = { Diag.info("[$TAG] 已安装，跳过") },
        onStale = { Diag.info("[$TAG] 安装请求已作废：发起之后插件停用过，不再注入") },
    )

    @Volatile
    private var pageHandle: HookHandle? = null

    @Volatile
    private var titleHandle: HookHandle? = null

    @Volatile
    private var defaultsCompat: AutoCloseable? = null

    /** 上一次 PageHook 的归属判定，用于避免逐帧写日志。 */
    @Volatile
    private var lastWasOurs: Boolean? = null

    /** 宿主 `ModConfigScreen` 的原始静态方法，用于「非本插件路由」时回调。 */
    @Volatile
    private var original: java.lang.reflect.Method? = null

    /**
     * 后台安装。
     *
     * **必须异步**：全量扫描宿主归档约 8 秒，同步跑会卡住宿主启动
     * （实测 20:57:23.2 开始扫，20:57:31.4 才扫完）。
     */
    fun installAsync() {
        // 安装号必须在起线程**之前**领（2026-12-13）：线程跑起来才领，就检测不出
        // 「发起之后、线程被排到之前插件被停用」这一段 —— 卸载已经清过场，迟到的安装线程
        // 却照样把整套 hook 装回去，而停用状态下不会再有第二次 stop 来卸它
        // （后果见 InstallGuardStaleInstallTest）。
        // 2026-12-17（A4）：把「先领号再启动」抽成可单测的接线函数（见 startWithInstallTicket）。
        startWithInstallTicket(guard, { r -> Thread(r, "kugou-lite-install").apply { isDaemon = true }.start() }) { ticket ->
            runCatching { guard.install(ticket) { installLocked() } }
                .onFailure { Diag.error("[$TAG] 异步安装异常", it) }
        }
    }


    /**
     * 安装全部注入。失败回滚并写诊断，**绝不抛异常**。
     *
     * 顺序很重要：先解析页面挂载点（它决定功能是否可用），再解析标题栏入口
     * （没有入口就没有打开方式，但页面本身仍然可用）。
     */
    fun install(): Boolean {
        // N24 / BUG-32：安装与卸载由 [InstallGuard] 同一把锁互斥（installAsync 线程
        // 与插件 stop() 可并发，旧实现幂等守卫无锁，可能双重注册 hook 或边装边卸）。
        // 「已安装快速返回 true」的幂等语义保留，守卫判定在锁内，并发 install 只有一个
        // 真正执行注册；安装中途失败的回滚（uninstall）重入同一把 monitor，可重入不自锁。
        return guard.install { installLocked() }
    }

    /** 前置：调用方必须已持有守卫锁（[InstallGuard] 保证）。 */
    private fun installLocked(): Boolean {
        return runCatching {
            val idx = HostTargets.index(WorkshopApi::class.java)

            // ---- 1. 原生组件 ABI 预检：缺失就整体放弃，绝不在组合期才发现 ----
            HostSalt.validate()
            if (!HostSalt.isAvailable()) {
                Diag.error("[$TAG] 宿主原生组件不完整，放弃注入（宿主版本可能不受支持）")
                return false
            }

            // ---- 2. 页面挂载点 ----
            val page = HostTargets.resolveByUniqueCaller(idx, PAGE_CLASS, PAGE_FUNCTION)
            if (page == null) {
                Diag.error("[$TAG] 页面挂载点解析失败：" + HostTargets.explain(idx, PAGE_CLASS, PAGE_FUNCTION))
                return false
            }
            Diag.info(
                "[$TAG] 页面 target=${page.className}.${page.methodName} " +
                    "inClass=${page.inClass} params=${page.parameterTypes}"
            )
            original = bindOriginal(page)
            pageHandle = WorkshopApi.hookRegistrar.replaceComposable(
                className = page.className,
                methodName = page.methodName,
                inClass = page.inClass,
                parameterTypes = page.parameterTypes,
                priority = 100,
                content = PageHook,
            )
            PageState.pageInstalled.value = true
            Diag.info("[$TAG] replaceComposable 注册成功（$PAGE_CLASS）")

            // ---- 2b. 放开替换守卫的默认参数掩码 ----
            // 宿主导航调用 ModConfigScreen 时 viewModel 走默认值 → defaultMask=2，
            // 而宿主替换守卫**拒绝非零掩码**，会静默回退执行原组件。
            // 这一步只对「本插件这一个 site」做最小手术，必须成功，否则替换形同虚设。
            defaultsCompat = HostReplacementDefaults.prepare(
                WorkshopApi.hookRegistrar, original!!, page.inClass,
            )
            if (defaultsCompat == null) {
                Diag.error("[$TAG] 默认参数掩码兼容准备失败，替换不会生效，放弃安装")
                uninstall()
                return false
            }

            // ---- 3. 标题栏入口 ----
            val title = HostTargets.resolveByUniqueCaller(idx, TITLE_ANCHOR_CLASS, TITLE_ANCHOR_FUNCTION)
            if (title == null) {
                Diag.warn("[$TAG] 标题栏入口解析失败：" + HostTargets.explain(idx, TITLE_ANCHOR_CLASS, TITLE_ANCHOR_FUNCTION))
            } else {
                Diag.info(
                    "[$TAG] 标题栏 target=${title.className}.${title.methodName} " +
                        "inClass=${title.inClass} params=${title.parameterTypes}"
                )
                titleHandle = WorkshopApi.hookRegistrar.afterComposable(
                    className = title.className,
                    methodName = title.methodName,
                    inClass = title.inClass,
                    parameterTypes = title.parameterTypes,
                    priority = 100,
                    content = TitleButtonHook,
                )
                PageState.titleInstalled.value = true
                Diag.info("[$TAG] afterComposable 注册成功（$TITLE_ANCHOR_CLASS）")
            }

            // ---- 4. 左侧栏原生条目（可选增强，失败只降级） ----
            // 用户要的是「像音乐库一样常驻在左侧栏」；标题栏按钮保留作为备用入口。
            runCatching { SidebarInjection.install() }
                .onFailure { Diag.warn("[$TAG] 侧栏入口注入失败，已降级为仅标题栏入口：" + (it.message ?: it.javaClass.simpleName)) }

            // ---- 5. 播放栏进度线上的缓冲条（可选增强，失败只降级） ----
            runCatching { BufferBarInjection.install() }
                .onFailure { Diag.warn("[$TAG] 缓冲条注入失败：" + (it.message ?: it.javaClass.simpleName)) }
            true
        }.onFailure {
            Diag.error("[$TAG] 安装异常", it)
            uninstall()
        }.getOrDefault(false)
    }

    /**
     * 取出宿主原方法句柄。
     *
     * `replaceComposable` 的语义是「替换该调用点」，所以插件有义务在不想绘制时
     * **自己回调原方法**，否则其它插件的配置页会变成空白。
     * 这里按解析出的类名/方法名/参数列表反射取静态方法 —— 参数列表由 `HostTargets` 给出，
     * 不写死任何混淆名。
     */
    private fun bindOriginal(page: HostTargets.Target): java.lang.reflect.Method? = runCatching {
        val type = Class.forName(page.className, false, HostTargets::class.java.classLoader)
        val want = page.parameterTypes.map { name ->
            when (name) {
                "boolean" -> Boolean::class.javaPrimitiveType
                "int" -> Int::class.javaPrimitiveType
                "long" -> Long::class.javaPrimitiveType
                "float" -> Float::class.javaPrimitiveType
                else -> Class.forName(name, false, HostTargets::class.java.classLoader)
            }
        }
        val params = want + listOf(
            androidx.compose.runtime.Composer::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val m = type.getDeclaredMethod(page.methodName, *params.toTypedArray())
        check(java.lang.reflect.Modifier.isStatic(m.modifiers)) { "宿主配置页入口必须是静态方法" }
        m.isAccessible = true
        m
    }.onFailure { Diag.warn("[$TAG] 原方法句柄获取失败：" + (it.message ?: it.javaClass.simpleName)) }
        .getOrNull()

    /** 卸载。**幂等**。与 [install] 同锁互斥（N24 / BUG-32）。 */
    fun uninstall() {
        guard.uninstall { uninstallLocked() }
    }

    /** 前置：调用方必须已持有守卫锁（[InstallGuard] 保证）。 */
    private fun uninstallLocked() {
        runCatching { SidebarInjection.uninstall() }.onFailure { Diag.error("[$TAG] 侧栏卸载异常", it) }
        runCatching { BufferBarInjection.uninstall() }.onFailure { Diag.error("[$TAG] 缓冲条卸载异常", it) }
        runCatching { NavigatorBridge.uninstall() }.onFailure { Diag.error("[$TAG] 导航桥卸载异常", it) }
        runCatching { pageHandle?.unhook() }.onFailure { Diag.error("[$TAG] 页面卸载异常", it) }
        runCatching { defaultsCompat?.close() }.onFailure { Diag.error("[$TAG] 默认参数兼容还原异常", it) }
        runCatching { titleHandle?.unhook() }.onFailure { Diag.error("[$TAG] 标题栏卸载异常", it) }
        pageHandle = null
        defaultsCompat = null
        titleHandle = null
        original = null
        lastWasOurs = null
        PageState.pageInstalled.value = false
        PageState.titleInstalled.value = false
        PageState.close()
        Diag.info("[$TAG] 已卸载")
    }

    /**
     * 页面 Hook。
     *
     * 用**显式对象子类**而不是内联 lambda：确保 `Content` 是具名 override 方法，
     * 避免 lambda 被放进 `ComposableSingletons$XxxKt` 后在插件 ClassLoader 下初始化失败。
     *
     * 逻辑：
     * 1. 读第 0 个业务参数（当前 `ScreenRoute`）；
     * 2. 不是 `ModConfigContent` 或 `pluginId` 不是本插件 → 回调宿主原方法，原样绘制；
     * 3. 是本插件 → 画酷狗页面。
     */
    private object PageHook : ComposableHook() {
        @Composable
        override fun Content(call: UiHookCall) {
            // 组合期读一次宿主 Navigator 并缓存 —— 页面 hook 位于宿主导航组合树内，
            // 所以这里能读到 LocalNavigator。标题栏按钮点击时用缓存值导航。
            NavigatorBridge.rememberHostNavigator()
            val route = runCatching { call.arguments.firstOrNull() }.getOrNull()
            // 注意：这里**不能**逐帧写日志。Content 每次组合都会执行，
            // 落盘 IO 会拖慢宿主帧率，且日志会迅速膨胀。只在判定结果变化时记一次。
            val ours = isOurPageRoute(route)
            if (ours != lastWasOurs) {
                lastWasOurs = ours
                Diag.info(
                    "[$TAG] PageHook 路由切换 ours=" + ours +
                        " route=" + (route?.javaClass?.name ?: "null")
                )
            }
            if (!ours) {
                drawOriginal(call, currentComposer)
                return
            }
            KugouLitePage()
        }
    }

    /**
     * 标题栏按钮 Hook。
     *
     * 只在宿主 `CaptionButtons` 那一行里追加一个原生 caption 按钮。
     * 按钮内容是**自绘的频谱/音符图标**（`Canvas`），因为宿主不提供可复用的图标资源；
     * 但按钮的**外框、尺寸、悬停态、无障碍语义**全部来自宿主 `BasicCaptionButton`，
     * 所以视觉与宿主其它 caption 按钮一致，且严格参与 Row 布局。
     */
    private object TitleButtonHook : ComposableHook() {
        @Composable
        override fun Content(call: UiHookCall) {
            // 标题栏同样位于宿主组合树内，在这里读 Navigator 可以覆盖
            // 「用户从未打开过页面 hook 就点了按钮」的情形。
            NavigatorBridge.rememberHostNavigator()
            // 默认隐藏（用户要求 2026-12-05）：侧栏「酷狗音乐」已经是主入口，
            // 标题栏再放一个图标属于重复入口，而且会挤进宿主自己的 chrome。
            //
            // 注意这里只是**不画**，hook 本身照常注册 —— 这样用户改开关后
            // 下一次重组立即生效（无需重装插件），宿主那行 Row 也不会因缺少
            // 子项而塌陷。详见 Settings.titleButton 的注释。
            if (Settings.titleButton) {
                KugouLiteTitleButton()
            }
        }
    }

    /**
     * `getPluginId()` 反射句柄缓存（R21 审计一处：热路径反射）。
     *
     * [PageHook.Content] 每次组合都会调 [isOurPageRoute]，原来的
     * `route.javaClass.getMethod("getPluginId")` 每帧跑一次反射查找。
     * 按「声明类」缓存句柄：宿主路由类对象进程内稳定；若插件 ClassLoader
     * 重建（工坊里禁用 → 再启用），类对象是新的，键不同自然失效。
     */
    @Volatile
    private var pluginIdGetter: java.lang.reflect.Method? = null

    /** [pluginIdGetter] 的声明类（判等失效用）。 */
    @Volatile
    private var pluginIdGetterClass: Class<*>? = null

    /**
     * 取 `getPluginId()` 句柄：命中缓存直接返回；未命中（首次或类对象更换）
     * 才做一次 getMethod。查找失败**不缓存**（R22）：异常直接抛给上层的
     * runCatching 降级，下次仍按原语义重试 —— 宿主版本变更导致的失败不会
     * 因缓存而固化。
     */
    private fun pluginIdGetterOf(cls: Class<*>): java.lang.reflect.Method {
        val cached = pluginIdGetter
        if (cached != null && pluginIdGetterClass === cls) return cached
        val found = cls.getMethod("getPluginId")
        pluginIdGetter = found
        pluginIdGetterClass = cls
        return found
    }

    /**
     * 判断当前路由是否属于本插件。
     *
     * 三重校验，任一不满足都返回 false（宁可回调原方法，也不误画）：
     * 1. 路由对象非空且类名精确等于宿主 `ScreenRoute$ModConfigContent`；
     * 2. 能反射取到 `getPluginId()`（句柄按声明类缓存，R21）；
     * 3. 插件 ID 精确等于 [PLUGIN_ID]。
     *
     * 这些全部是普通反射，不涉及 Compose，异常由 `runCatching` 吃掉 ——
     * 本函数**不是** `@Composable`，所以包 try-catch 完全合法。
     *
     * 从 `private` 放开成 `internal`：侧栏选中态也要用同一份判定
     * （见 [NavigatorBridge.isOurPageOpen]），否则两处规则会漂移。
     */
    internal fun isOurPageRoute(route: Any?): Boolean {
        if (route == null) return false
        return runCatching {
            if (route.javaClass.name != ROUTE_CLASS) return false
            val getter = pluginIdGetterOf(route.javaClass)
            val id = getter.invoke(route) as? String
            id == PLUGIN_ID
        }.getOrDefault(false)
    }

    /**
     * 回调宿主原始配置页。
     *
     * <p>宿主导航调用点用的是默认 ViewModel（`defaultMask` 第 1 位为 1 → 掩码 2），
     * 但为了不丢宿主显式传入的 ViewModel，这里按「第 1 个参数是否为 null」决定掩码：
     * null 表示宿主走了默认值，传 2；非 null 表示显式传入，传 0。</p>
     *
     * <p>**`composer` 必须由调用方传入**：`currentComposer` 是 `@Composable` getter，
     * 只能在 composable 上下文里读。本函数是普通函数，读它编译不过。</p>
     *
     * <p>**这里也不能包 try-catch**：本函数内部虽然不直接写 `@Composable` 调用，
     * 但 `method.invoke` 的目标就是宿主 composable 入口，Compose 编译器会把
     * `runCatching` 判定为「包住 composable 调用」并报
     * `ILLEGAL_RUN_CATCHING_AROUND_COMPOSABLE`。宿主的 `replaceComposable` 语义本就
     * 要求「无有效注册时执行原组件」，所以直接调用、让异常按普通 Compose 异常传播，
     * 与宿主自身行为一致。</p>
     */
    private fun drawOriginal(call: UiHookCall, composer: androidx.compose.runtime.Composer) {
        val method = original ?: return
        val args = call.arguments
        val viewModel = args.getOrNull(1)
        method.invoke(
            null, args.getOrNull(0), viewModel, composer, 0,
            if (viewModel == null) 2 else 0,
        )
    }
}

/**
 * 安装守卫（BUG-32 / N24）：安装与卸载的互斥与幂等。
 *
 * ## 为什么单独提一个类
 *
 * [PageInjection] 的 install 依赖宿主 WorkshopApi（compileOnly，单测运行期不在
 * classpath），并发行为无法直接单测。把「互斥 + 已安装快速返回 + 幂等卸载」
 * 这段纯并发语义抽成无宿主依赖的 [InstallGuard]，真实安装逻辑作为动作传入，
 * 并发测试直接打在守卫上。
 *
 * ## 语义
 *
 * - [install][InstallGuard.install]：已安装时**不执行动作**快速返回 true；
 *   否则在锁内执行动作，以其返回值决定是否置位。并发 install 只有一个真正执行。
 * - [uninstall][InstallGuard.uninstall]：与 install 互斥，动作总是执行（卸载本身
 *   幂等，句柄为 null 时 unhook 是空操作），执行后清位 —— 与旧行为一致（未安装也走一遍清理）。
 * - 锁是对象 monitor，可重入：install 动作中途失败回调 uninstall 不会自锁。
 * - **迟到的安装作废**（2026-12-13）：异步安装带着发起时领的号（[ticket]）进来；
 *   拿到锁时号已经被卸载改掉，说明这期间插件停用过，不执行动作（见 [install] 的带号重载）。
 */
internal class InstallGuard(
    private val onSkip: () -> Unit = {},
    private val onStale: () -> Unit = {},
) {

    private val lock = Any()

    @Volatile
    private var installed = false

    /**
     * 安装号：每卸载一次 +1。带号进来的安装请求，号对不上就是「发起之后停用过」。
     *
     * 号在**锁外**改：卸载线程一进来就先改号再去排队等锁。放进锁里改的话，
     * 「安装进行中 → 停用（等锁）→ 紧接着重新启用」这一次新发起的安装会领到旧号，
     * 排到锁时被误判成作废，插件明明启用了却什么都没装上。
     */
    private val epoch = AtomicInteger(0)

    /** 已进入卸载（已改号、等待/正在持锁执行）的次数。ticket() 必须等它归零才发新号。 */
    private val pendingUninstalls = AtomicInteger(0)
    /** 只保护 epoch/pendingUninstalls 的「开始卸载」原子性与 ticket() 的等待/唤醒，不参与 install 的长锁。 */
    private val stateLock = java.lang.Object()

    /** 仅测试：观察卸载已进入「等锁/清场」状态，避免测试靠睡眠猜时序。 */
    internal fun pendingUninstallsForTest(): Int = pendingUninstalls.get()

    /**
     * 领安装号，给异步安装用（[PageInjection.installAsync]）。
     *
     * 调用方必须在**起安装线程之前**领：线程跑起来才领，就检测不出「发起之后、
     * 线程被排到之前」被停用的那一段，而那正是要防的情形。
     */
    fun ticket(): Int {
        synchronized(stateLock) {
            // 2026-12-17（A4）：停用正在进行时（安装 A 持锁、卸载线程改完号在等锁），紧随其后的
            // 启用若立刻拿到「新代」号，可能先于卸载线程抢到 lock 装好 hook，随后卸载线程再把它拆掉：
            // 插件明明启用了却什么都没装上。新号只在一个卸载都已清场后发放。
            while (pendingUninstalls.get() > 0) {
                stateLock.wait()
            }
            return epoch.get()
        }
    }


    /** 已安装快速返回 true（不执行动作）；否则锁内执行 [action]，以其返回值决定是否置位。 */
    fun install(action: () -> Boolean): Boolean = install(ticket(), action)

    /**
     * 带号的安装：号与当前不一致（发起之后停用过）→ 不执行动作，返回 false。
     * 已安装的快速返回仍在最前面：迟到的旧请求碰上「重新启用后已经装好」，直接算成功。
     */
    fun install(ticket: Int, action: () -> Boolean): Boolean {
        synchronized(lock) {
            if (installed) {
                onSkip()
                return true
            }
            if (ticket != epoch.get()) {
                onStale()
                return false
            }
            val ok = action()
            // 动作执行期间发生过卸载（动作里回滚过，就是本守卫可重入的那条路）：
            // hook 已经卸了，不能置位 —— 否则之后的 install 全走「已安装，跳过」
            installed = ok && ticket == epoch.get()
            return ok
        }
    }

    /**
     * 与 [install][InstallGuard.install] 互斥；[action] 总是执行（幂等卸载），执行后清位。
     * 同时让在途的安装请求作废（见 [epoch]）。
     */
    fun uninstall(action: () -> Unit) {
        // epoch 与 pending 必须在同一临界区里改：否则 ticket() 可能在改 epoch 之后、pending++ 之前
        // 拿到新号，绕过下面的等待。stateLock 只做瞬时状态操作，不等待 install 的慢动作锁。
        synchronized(stateLock) {
            epoch.incrementAndGet()
            pendingUninstalls.incrementAndGet()
        }
        try {
            synchronized(lock) {
                action()
                installed = false
            }
        } finally {
            synchronized(stateLock) {
                pendingUninstalls.decrementAndGet()
                stateLock.notifyAll()
            }
        }
    }
}

/**
 * 异步安装的可测试接线（2026-12-17，A4）：**先**领安装号再交给 [start] 启动执行器。
 * [PageInjection.installAsync] 用它包住「起线程」，单测用同步/延迟执行的 start 即可锁定顺序：
 * 如果哪天有人把 ticket() 挪进线程/回调里，先停用再放行就会装回一个已停用的插件。
 */
internal fun startWithInstallTicket(
    guard: InstallGuard,
    start: (Runnable) -> Unit,
    body: (ticket: Int) -> Unit,
) {
    val ticket = guard.ticket()
    start(Runnable { body(ticket) })
}
