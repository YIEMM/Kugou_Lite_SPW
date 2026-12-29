import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File as JavaFile
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("java-library")
    id("org.jetbrains.kotlin.kapt")
    alias(libs.plugins.jetbrainsKotlinJvm)
    alias(libs.plugins.compose.compiler)
    id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
}

group = "cn.spw.kugou"
version = "0.4.0"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        // Kotlin 2.4.20 不再接受 -Xjvm-default=all
        freeCompilerArgs.add("-jvm-default=enable")
        optIn.add("com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi")
    }
}

dependencies {
    compileOnly(libs.spw.workshop.api)
    kapt(libs.spw.workshop.api)

    // Compose、Skiko 与 kotlin-stdlib 由宿主提供，必须 compileOnly（见上方说明）
    compileOnly(libs.compose.ui)
    compileOnly(libs.compose.ui.skiko)
    compileOnly(libs.skiko.runtime.all)
    compileOnly(libs.compose.foundation)
    compileOnly(kotlin("stdlib"))

    // SaltUI 由宿主运行时提供，同样 compileOnly。
    //
    // 2026-12-04 宿主 1.20.0 升级的教训：此前没有这个依赖，靠 HostSalt 里 537 行
    // 反射 + 手写签名常量去凑 com.moriafly.salt.ui.* 的入口。宿主换了 salt-ui 版本后
    // @Composable 入口名从「统一码位 U+037F」变成「源名-valueclass哈希」
    // （Card-T042LqI / Text--4IGK_g），反射全部失配，插件 UI 整块不注入。
    //
    // 直接编译调用后，方法名在编译期就锁死，不匹配会在类加载期直接
    // NoSuchMethodError，而不是运行到组合期才静默失败。
    compileOnly(libs.salt.ui)

    // MV 播放已改为插件自实现（本地回环 HTTP 流式代理 + 独立无边框 Web 应用窗口/浏览器），
    // 不再依赖外部「SPW Media Runtime」工坊插件或 spw-media-sdk。

    // ASM 是插件自己的依赖，要打包进 lib/
    implementation("org.ow2.asm:asm:9.10.1")

    testImplementation(kotlin("test"))
    testImplementation(libs.compose.runtime)
    // 元数测试要用 BoxScope / ColumnScope / PaddingValues 声明 composable lambda 类型
    testImplementation(libs.compose.foundation)
    // 离屏绘制测试（BufferCapsuleEdgeTest）要在测试进程里真的用 Skia 画一遍。
    // 只带 foundation 时 Compose 的桌面图形实现没注册（它在 ui-skiko-desktop 里），
    // 连 ImageBitmap / 画笔都建不出来。仅测试用，不进插件包（宿主自带）。
    testImplementation(libs.compose.ui.skiko)
    testImplementation(libs.skiko.runtime.all)
}

tasks.test {
    useJUnitPlatform()
    // 精简输出：只打印失败项与异常堆栈，避免 2000+ 条 PASSED 与 stdout 刷屏。
    testLogging {
        events("failed")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT
    }
    // 单元测试要读真实宿主归档；找不到时测试内部会 skip
    systemProperty(
        "spw.host.archive",
        System.getenv("SPW_HOST_ARCHIVE")
            ?: "E:/steam/steamapps/common/Salt Player for Windows/app/ffmpeg-x64.dll"
    )
    // 测试日志写到 build 目录，不写进用户的插件数据目录：
    // 否则每跑一次全量，真机的 kugou-lite.log 里就多出几十行测试输出，
    // 排查线上问题时分不清哪些是用户真实记录。
    // 与 diag/Diag.kt 的 LOG_DIR_PROPERTY 同一个键（构建脚本里引用不到插件类，只能写字面量）
    systemProperty(
        "cn.spw.kugou.lite.logDir",
        layout.buildDirectory.dir("test-logs").get().asFile.absolutePath
    )
}

/**
 * 日常开发快速回归（只跑核心契约与近期新增功能，避免每次更新都跑全量 264 个测试文件）。
 * 发布/大改前仍建议跑完整 `./gradlew.bat test`。
 */
tasks.register<Test>("smokeTest") {
    description = "快速核心回归测试（秒级）"
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    systemProperty(
        "spw.host.archive",
        System.getenv("SPW_HOST_ARCHIVE")
            ?: "E:/steam/steamapps/common/Salt Player for Windows/app/ffmpeg-x64.dll"
    )
    systemProperty(
        "cn.spw.kugou.lite.logDir",
        layout.buildDirectory.dir("test-logs").get().asFile.absolutePath
    )
    filter {
        includeTestsMatching("cn.spw.kugou.lite.sidecar.PhoneLoginApiTest")
        includeTestsMatching("cn.spw.kugou.lite.sidecar.RecognizeApiTest")
        includeTestsMatching("cn.spw.kugou.lite.sidecar.SystemLoopbackCaptureTest")
        includeTestsMatching("cn.spw.kugou.lite.ui.RecognizeDeckMathTest")
        includeTestsMatching("cn.spw.kugou.lite.ui.SaltControlsTest")
        includeTestsMatching("cn.spw.kugou.lite.host.HostTargetsTest")
        includeTestsMatching("cn.spw.kugou.lite.host.HostSaltAbiTest")
        includeTestsMatching("cn.spw.kugou.lite.sidecar.KrcLyricsTest")
        includeTestsMatching("cn.spw.kugou.lite.sidecar.FlacTagWriterTest")
        includeTestsMatching("cn.spw.kugou.lite.sidecar.TokenCryptorTest")
    }
    testLogging {
        events("failed")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT
    }
}

spmod {
    PluginClass = "cn.spw.kugou.lite.KugouLitePlugin"
    PluginId = "cn.spw.kugou.lite"
    PluginName = "Kugou Lite"
    PluginDescription = "把酷狗曲库接入 Salt Player：二维 Bento 网格发现页、私人 FM、搜索、歌单、榜单、MV 播放与热插拔自定义小组件。"
    PluginVersion = version.toString()
    PluginProvider = "YIEMM"
    PluginHasConfig = true
    // CLASS_TRANSFORM：页面注入必需
    // LIBRARY_READ：切歌监听要读「当前播放曲目」（WorkshopApi.playback()
    //                .getCurrentMediaItem()），缺它抛 PluginPermissionDeniedException
    PluginPermissions = listOf(
        PluginPermission.CLASS_TRANSFORM,
        PluginPermission.LIBRARY_READ,
    )
    PluginOpenSourceUrl = "https://github.com/YIEMM/Kugou_Lite_SPW"
}

/**
 * 原生组件校验。
 *
 * `src/main/resources/native/` 下的两个 dll 由 `sidecar/build_native.ps1`
 * 生成（Rust 边车 + JNI 桥接层）。它们**体积大且是构建产物**，
 * 因此不进版本库（见 `.gitignore`），但打包时必须存在。
 *
 * 这里在 `processResources` 之前做一次检查，把「忘了跑 build_native.ps1」
 * 变成一条清晰的构建失败提示，而不是打出一个缺 dll 的包、等用户装上才发现。
 */
val nativeDir = layout.projectDirectory.dir("src/main/resources/native")
val requiredNativeLibs = listOf("kugou_server.dll", "kugou_bridge.dll")

val checkNativeLibs = tasks.register("checkNativeLibs") {
    description = "校验 Rust 边车与 JNI 桥接 dll 是否已构建"
    group = "verification"

    doLast {
        val missing = requiredNativeLibs.filter { !nativeDir.file(it).asFile.isFile }
        if (missing.isNotEmpty()) {
            throw GradleException(
                """
                |缺少原生组件：${missing.joinToString(", ")}
                |
                |请先执行（需要 rustup + Visual Studio C++ 工具链）：
                |    cd sidecar
                |    .\build_native.ps1
                |
                |生成位置：src/main/resources/native/
                |""".trimMargin()
            )
        }
        val total = requiredNativeLibs.sumOf { nativeDir.file(it).asFile.length() }
        logger.lifecycle(
            "原生组件就绪：${requiredNativeLibs.joinToString(", ")}（共 ${"%.2f".format(total / 1024.0 / 1024.0)} MB）"
        )
    }
}

/**
 * WebView2 验证窗口 helper（best-effort 构建）。
 *
 * `sidecar/webview_helper/`（wry+tao 独立 exe）是 20028 二次验证的**主路径**：
 * 弹 WebView2 窗口跑腾讯滑块，票据经 IPC 自动回流，用户无需手动粘贴。
 * 产物与两个 dll 同机制放到 `src/main/resources/native/verify_helper.exe`
 * （构建产物，不进版本库）。
 *
 * ## 与 checkNativeLibs 的差异：失败不阻塞
 *
 * helper 是体验增强不是硬依赖：cargo 未安装 / MSVC 工具链缺失 / 编译失败时
 * **只告警不抛异常**，主构建照常出包；运行时 `runHelperForTicket` 解压不到
 * exe 会自动回退「浏览器 + 粘贴」兜底路径（ui/WelfareVerify.kt R15 注释）。
 * 所以它不能进 requiredNativeLibs 的硬校验。
 */
val buildVerifyHelper = tasks.register("buildVerifyHelper") {
    description = "Best-effort 构建 20028 验证窗口 helper（cargo release）；失败仅告警不阻塞"
    group = "build"

    val helperDir = layout.projectDirectory.dir("sidecar/webview_helper")
    val builtExe = helperDir.file("target/release/verify_helper.exe")
    val outExe = nativeDir.file("verify_helper.exe")

    inputs.files(fileTree(helperDir) { exclude("target") })
    outputs.file(outExe)

    doLast {
        val src = helperDir.asFile
        // cargo 需要它自己的环境（PATH 里的 rustup shim），用干净子进程跑
        val build = runCatching {
            val p = ProcessBuilder("cargo", "build", "--release")
                .directory(src)
                .redirectErrorStream(true)
                .start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            text to p.exitValue()
        }.getOrNull()

        when {
            build == null ->
                logger.warn("verify_helper：无法启动 cargo，跳过构建——运行时将回退浏览器验证路径")
            build.second != 0 ->
                logger.warn(
                    "verify_helper：cargo build 失败（exit={}），跳过——运行时将回退浏览器验证路径\n{}",
                    build.second,
                    build.first.takeLast(1500),
                )
            !builtExe.asFile.isFile ->
                logger.warn("verify_helper：cargo 成功但产物缺失，跳过——运行时将回退浏览器验证路径")
            else -> {
                outExe.asFile.parentFile.mkdirs()
                builtExe.asFile.copyTo(outExe.asFile, overwrite = true)
                logger.lifecycle(
                    "verify_helper.exe 已就绪（%.2f MB）".format(outExe.asFile.length() / 1024.0 / 1024.0)
                )
            }
        }
    }
}

/**
 * 构建信息注入（关于页展示 commit）。
 *
 * 为什么用生成资源而不是 BuildConfig：
 * 插件是 PF4J 包，没有 Android 的 BuildConfig 概念；生成一个 properties
 * 放进 classes 根目录，运行时用 classLoader 读，最简单且不影响增量编译。
 *
 * 拿不到 git 信息（例如源码包解压后构建）时降级为 "unknown"，绝不失败。
 */
val generateBuildInfo = tasks.register("generateBuildInfo") {
    description = "生成 build-info.properties（commit / branch / 构建时间）"
    group = "build"

    val outDir = layout.buildDirectory.dir("generated/buildinfo")
    outputs.dir(outDir)
    // 为什么禁用 up-to-date：commit 哈希无法表达为 gradle 输入（HEAD 变化不改变任何文件），
    // 缓存会把旧 commit 打进 spmod（真机教训：历史重写后关于页仍显示旧 45fe12）。
    outputs.upToDateWhen { false }

    doLast {
        fun git(vararg args: String): String = try {
            val proc = ProcessBuilder(listOf("git") + args)
                .directory(projectDir)
                .redirectErrorStream(true)
                .start()
            val text = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            if (proc.exitValue() == 0 && text.isNotEmpty()) text else "unknown"
        } catch (e: Exception) {
            "unknown"
        }

        val commit = git("rev-parse", "--short=8", "HEAD")
        val fullCommit = git("rev-parse", "HEAD")
        val branch = git("rev-parse", "--abbrev-ref", "HEAD")
        val status = git("status", "--porcelain")
        val state = when {
            status == "unknown" -> "unknown"
            status.isNotEmpty() -> "dirty"
            else -> "clean"
        }
        val time = LocalDateTime.now()
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

        val dir = outDir.get().asFile.apply { mkdirs() }
        JavaFile(dir, "build-info.properties").writeText(
            listOf(
                "commit=$commit",
                "fullCommit=$fullCommit",
                "branch=$branch",
                "state=$state",
                "builtAt=$time",
                "version=${project.version}",
            ).joinToString("\n")
        )
        logger.lifecycle("构建信息：$commit ($branch, $state) @ $time")
    }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(checkNativeLibs, generateBuildInfo)
    // helper 打包进 jar 的 native/（best-effort：失败不阻塞，见任务注释）
    dependsOn(buildVerifyHelper)
    // 把生成的 build-info.properties 直接放进资源根目录
    from(layout.buildDirectory.dir("generated/buildinfo"))
}
