param(
    [string]$BackupRoot = (Join-Path $env:USERPROFILE 'Kugou_Lite_Account_Backup'),
    [string]$RestoreFrom = ''
)

$ErrorActionPreference = 'Stop'

$SpwRoot = Join-Path $env:APPDATA 'Salt Player for Windows'
if (-not (Test-Path $SpwRoot)) {
    throw "未找到 Salt Player 数据目录：$SpwRoot"
}

$AuthFile = Get-ChildItem -Path $SpwRoot -Filter 'auth.properties' -Recurse -File -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTimeUtc -Descending |
    Select-Object -First 1

if ($RestoreFrom) {
    if (-not (Test-Path $RestoreFrom)) {
        throw "未找到备份目录：$RestoreFrom"
    }
    $TargetDir = if ($AuthFile) { $AuthFile.DirectoryName } else {
        $Candidate = Join-Path $SpwRoot 'workshop\data\cn.spw.kugou.lite'
        New-Item -ItemType Directory -Path $Candidate -Force | Out-Null
        $Candidate
    }
    foreach ($name in @('auth.properties', 'token.key')) {
        $src = Join-Path $RestoreFrom $name
        if (Test-Path $src) {
            Copy-Item -Path $src -Destination (Join-Path $TargetDir $name) -Force
            Write-Host "已恢复: $name -> $TargetDir" -ForegroundColor Green
        }
    }
    Write-Host '恢复完成！请重启 Salt Player 生效。' -ForegroundColor Cyan
    exit 0
}

if (-not $AuthFile) {
    throw "在 $SpwRoot 下未找到 auth.properties（请确认当前插件已登录过酷狗账号）"
}

$DataDir = $AuthFile.DirectoryName
$KeyFile = Join-Path $DataDir 'token.key'
$Stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
$DestDir = Join-Path $BackupRoot "backup_$Stamp"
New-Item -ItemType Directory -Path $DestDir -Force | Out-Null

Copy-Item -Path $AuthFile.FullName -Destination (Join-Path $DestDir 'auth.properties') -Force
if (Test-Path $KeyFile) {
    Copy-Item -Path $KeyFile -Destination (Join-Path $DestDir 'token.key') -Force
} else {
    Write-Warning "未找到 token.key（若当前为旧版明文存储可忽略；加密存储则需同步备份 token.key）"
}

Write-Host "=== 账号登录态备份完成 ===" -ForegroundColor Green
Write-Host "来源目录: $DataDir"
Write-Host "备份目录: $DestDir"
Write-Host "提示: 备份放在 git 仓库外，请勿分享或上传其中的 auth.properties 和 token.key。" -ForegroundColor Yellow
Write-Host "恢复命令: & `"$PSCommandPath`" -RestoreFrom `"$DestDir`"" -ForegroundColor Cyan
