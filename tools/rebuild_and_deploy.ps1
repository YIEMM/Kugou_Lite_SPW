param(
    [switch]$Fast,
    [switch]$NoDaemon
)

$ErrorActionPreference = 'Stop'

$ProjectDir = 'F:\out_git\Slat_Player_Connect_Kugou_Plugin\Kugou_Lite_SPW'
$env:JAVA_HOME = 'C:\Users\Y.I\AppData\Roaming\.hmcl\java\windows-x86_64\graalvm-25.0.3-jdk'
$env:GRADLE_USER_HOME = Join-Path $ProjectDir '.gradle-home'

$CloseScript = 'F:\out_git\Slat_Player_Connect_Kugou_Plugin\.dsh-import-tmp\close_spw.ps1'
$StartScript = 'F:\out_git\Slat_Player_Connect_Kugou_Plugin\.dsh-import-tmp\start_spw.ps1'

Set-Location $ProjectDir

# 若桥接 C/C++ 源码比 kugou_bridge.dll 更新，自动重编原生桥接库
$NativeDir = Join-Path $ProjectDir 'src\main\resources\native'
$BridgeDir = Join-Path $ProjectDir 'sidecar\bridge'
$BridgeDll = Join-Path $NativeDir 'kugou_bridge.dll'
$NeedBridge = -not (Test-Path $BridgeDll)
if (-not $NeedBridge) {
    $DllTime = (Get-Item $BridgeDll).LastWriteTimeUtc
    $LatestSrc = Get-ChildItem $BridgeDir -File | Where-Object { $_.Extension -in '.c', '.cpp', '.h' } |
        Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if ($LatestSrc -and $LatestSrc.LastWriteTimeUtc -gt $DllTime) {
        $NeedBridge = $true
    }
}
if ($NeedBridge) {
    Write-Host '=== 0a/4 检测到原生桥接源码更新，重编 kugou_bridge.dll ===' -ForegroundColor Yellow
    & (Join-Path $BridgeDir 'build_bridge.ps1') -OutDir $NativeDir
    if ($LASTEXITCODE -ne 0) {
        throw "kugou_bridge.dll 编译失败，退出码: $LASTEXITCODE"
    }
}

# 若 Rust 边车源码或 Cargo 配置比 kugou_server.dll 更新，自动重编 kugou_server.dll
$RustDir = Join-Path $ProjectDir 'sidecar\rust'
$RustDll = Join-Path $NativeDir 'kugou_server.dll'
$NeedRust = -not (Test-Path $RustDll)
if (-not $NeedRust) {
    $RustDllTime = (Get-Item $RustDll).LastWriteTimeUtc
    $RustInputs = @()
    $RustSrcDir = Join-Path $RustDir 'src'
    if (Test-Path $RustSrcDir) {
        $RustInputs += Get-ChildItem $RustSrcDir -Recurse -File -Filter '*.rs'
    }
    foreach ($meta in @('Cargo.toml', 'Cargo.lock', 'build.rs')) {
        $metaPath = Join-Path $RustDir $meta
        if (Test-Path $metaPath) {
            $RustInputs += Get-Item $metaPath
        }
    }
    $LatestRust = $RustInputs | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if ($LatestRust -and $LatestRust.LastWriteTimeUtc -gt $RustDllTime) {
        $NeedRust = $true
    }
}
if ($NeedRust) {
    Write-Host '=== 0b/4 检测到 Rust 边车源码更新，重编 kugou_server.dll ===' -ForegroundColor Yellow
    & (Join-Path $RustDir 'build_desktop.ps1') -OutDir $NativeDir
    if ($LASTEXITCODE -ne 0) {
        throw "kugou_server.dll 编译失败，退出码: $LASTEXITCODE"
    }
}

# 若 verify_helper 源码更新，自动重编 verify_helper.exe 并拷入 native/
$HelperDir = Join-Path $ProjectDir 'sidecar\webview_helper'
$HelperExe = Join-Path $NativeDir 'verify_helper.exe'
$NeedHelper = -not (Test-Path $HelperExe)
if (-not $NeedHelper) {
    $HelperTime = (Get-Item $HelperExe).LastWriteTimeUtc
    $HelperInputs = @()
    $HelperSrcDir = Join-Path $HelperDir 'src'
    if (Test-Path $HelperSrcDir) {
        $HelperInputs += Get-ChildItem $HelperSrcDir -Recurse -File -Filter '*.rs'
    }
    foreach ($meta in @('Cargo.toml', 'Cargo.lock')) {
        $metaPath = Join-Path $HelperDir $meta
        if (Test-Path $metaPath) {
            $HelperInputs += Get-Item $metaPath
        }
    }
    $LatestHelper = $HelperInputs | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if ($LatestHelper -and $LatestHelper.LastWriteTimeUtc -gt $HelperTime) {
        $NeedHelper = $true
    }
}
if ($NeedHelper) {
    Write-Host '=== 0c/4 检测到 verify_helper 源码更新，重编 verify_helper.exe ===' -ForegroundColor Yellow
    Push-Location $HelperDir
    try {
        cargo build --release
        if ($LASTEXITCODE -ne 0) {
            throw "verify_helper.exe 编译失败，退出码: $LASTEXITCODE"
        }
        $BuiltHelper = Join-Path $HelperDir 'target\release\verify_helper.exe'
        Copy-Item -Path $BuiltHelper -Destination $HelperExe -Force
    } finally {
        Pop-Location
    }
}

$GradleArgs = @()
if ($Fast) {
    Write-Host '=== 1/4 极速打包插件（跳过 smokeTest，复用 Daemon）===' -ForegroundColor Cyan
    $GradleArgs += @('plugin', '-x', 'buildVerifyHelper')
} else {
    Write-Host '=== 1/4 运行冒烟测试并打包插件（复用 Daemon）===' -ForegroundColor Cyan
    $GradleArgs += @('smokeTest', 'plugin', '-x', 'buildVerifyHelper')
}
if ($NoDaemon) {
    $GradleArgs += '--no-daemon'
}

& '.\gradlew.bat' @GradleArgs
if ($LASTEXITCODE -ne 0) {
    throw "Gradle 构建失败，退出码: $LASTEXITCODE"
}

Write-Host '=== 2/4 关闭 Salt Player ===' -ForegroundColor Cyan
if (Test-Path $CloseScript) {
    & $CloseScript
} else {
    Write-Warning "未找到关闭脚本: $CloseScript，跳过关闭步骤"
}

Write-Host '=== 3/4 完整解压 .spmod 到 SPW 插件目录 ===' -ForegroundColor Cyan
$BuildGradle = Get-Content (Join-Path $ProjectDir 'build.gradle.kts') -Raw
if ($BuildGradle -match 'version\s*=\s*"([^"]+)"') {
    $PluginVersion = $Matches[1]
} else {
    throw '无法从 build.gradle.kts 解析版本号'
}
$SpmodName = "plugin-cn.spw.kugou.lite-$PluginVersion.spmod"
$UnpackedName = "plugin-cn.spw.kugou.lite-$PluginVersion"
$Src = Join-Path $ProjectDir "build\libs\$SpmodName"
if (-not (Test-Path $Src)) {
    throw "未找到构建产物: $Src"
}
Write-Host "部署版本: $PluginVersion ($SpmodName)" -ForegroundColor Green

python -c "import glob, os, shutil, zipfile; src=r'$Src'; dst_dir=os.path.expandvars(r'%APPDATA%\Salt Player for Windows\workshop\plugins'); [shutil.rmtree(p, ignore_errors=True) if os.path.isdir(p) else os.remove(p) for p in glob.glob(os.path.join(dst_dir, 'plugin-cn.spw.kugou.lite-*'))]; dst_zip=os.path.join(dst_dir, r'$SpmodName'); unpacked=os.path.join(dst_dir, r'$UnpackedName'); shutil.copy2(src, dst_zip); os.makedirs(unpacked, exist_ok=True); z=zipfile.ZipFile(dst_zip); z.extractall(unpacked); print('extracted:', len(z.namelist())); z.close()"
if ($LASTEXITCODE -ne 0) {
    throw "Python 解压失败，退出码: $LASTEXITCODE"
}

Write-Host '=== 4/4 重启 Salt Player ===' -ForegroundColor Cyan
if (Test-Path $StartScript) {
    & $StartScript
} else {
    Write-Warning "未找到启动脚本: $StartScript，请手动启动 Salt Player"
}

Write-Host '=== 部署完成 ===' -ForegroundColor Green
