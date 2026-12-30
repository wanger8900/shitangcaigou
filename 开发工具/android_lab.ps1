#requires -Version 7.0
<#
食堂采购 · 安卓自动化实验台（android_lab.ps1）
把原来每轮手工重复的「同步源码到临时工程 → 编译 → 安装 → 起隔离服务 → 跑指定仪器测试 → 拉日志/截图」收成一条命令。
只使用本机临时目录（%TEMP%\canteen-android）与专用模拟器 emulator-5554，不触碰正式数据、不改桥程序与配置。

示例：
  pwsh -File 开发工具\android_lab.ps1 env
  pwsh -File 开发工具\android_lab.ps1 build -Unit -Log "交付X\证据\测试日志\安卓洁净构建与JVM单测.log" -Clean
  pwsh -File 开发工具\android_lab.ps1 instrument -Class ReworkR1UiTest -Log "交付X\证据\测试日志\安卓返工UI.log"
  pwsh -File 开发工具\android_lab.ps1 instrument -Class Stage3WeeklyReviewInstrumentedTest -FreshServer -Port 18767 -Log "交付X\证据\测试日志\x.log"
  pwsh -File 开发工具\android_lab.ps1 shots -ShotsDest "交付X\截图\安卓实测"
#>
[CmdletBinding()]
param(
  [Parameter(Position = 0)]
  [ValidateSet('env', 'sync', 'build', 'unit', 'install', 'instrument', 'serve', 'stopserver', 'emulator', 'shots')]
  [string]$Cmd = 'env',

  # instrument：要跑的测试类或 类#方法，可写全限定名或短名（自动补 com.canteen.purchase.）
  [string[]]$Class = @(),
  [string]$Log = '',
  [int]$Port = 18766,
  [string]$ServerScript = 'stage2_local_server.py',
  [string]$ServerArgs = '',
  [switch]$FreshServer,
  [string]$ServerUrl = '',
  [switch]$Reinstall,
  [switch]$Clear,
  [string]$Apk = '',
  [string]$TestApk = '',
  [string]$ShotsDest = '',
  [string]$ShotsPath = '/sdcard/Android/data/com.canteen.purchase/files/',
  [string]$Serial = 'emulator-5554',
  [string]$Avd = 'canteen_test',
  [ValidateSet('start', 'wait', 'stop', 'startwait')]
  [string]$EmuAction = 'startwait',
  [string]$Lab = (Join-Path $env:TEMP 'canteen-android'),
  [switch]$Clean,
  [switch]$Unit
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8

# ---------- 路径 ----------
$Root = Split-Path -Parent $PSScriptRoot
$AndroidSrc = Join-Path $Root 'android'
$Proj = Join-Path $Lab 'stage2-project'
$Sdk = Join-Path $Lab 'toolchain\android-sdk'
$Jdk = ''
$JdkRoot = Join-Path $Lab 'toolchain\jdk'
if (Test-Path -LiteralPath $JdkRoot) { $Jdk = (Get-ChildItem -LiteralPath $JdkRoot -Directory | Select-Object -First 1).FullName }
$GradleHome = Join-Path $Lab 'gradle-home'
$AvdHome = Join-Path $Lab 'avd'
$Adb = Join-Path $Sdk 'platform-tools\adb.exe'
$Emulator = Join-Path $Sdk 'emulator\emulator.exe'
$Py = Join-Path $Root '.venv\Scripts\python.exe'
$AppPkg = 'com.canteen.purchase'
$TestPkg = 'com.canteen.purchase.test'
$Runner = 'com.canteen.purchase.test/androidx.test.runner.AndroidJUnitRunner'
$MainApkDefault = Join-Path $Proj 'app\build\outputs\apk\debug\app-debug.apk'
$TestApkDefault = Join-Path $Proj 'app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk'

function Need-Path([string]$P, [string]$What) {
  if (-not (Test-Path -LiteralPath $P)) { throw "缺少$What：$P" }
}

function Get-Elapsed([datetime]$Start) { [math]::Round(((Get-Date) - $Start).TotalSeconds, 1) }

function Set-AndroidEnv {
  $env:JAVA_HOME = $Jdk
  $env:ANDROID_HOME = $Sdk
  $env:ANDROID_SDK_ROOT = $Sdk
  $env:ANDROID_AVD_HOME = $AvdHome
  $env:GRADLE_USER_HOME = $GradleHome
  $env:PATH = "$Jdk\bin;$Sdk\platform-tools;$env:PATH"
}

function Invoke-Adb {
  param([Parameter(ValueFromRemainingArguments = $true)][string[]]$AdbArgs)
  & $Adb -s $Serial @AdbArgs
}

function Sync-Sources {
  Need-Path $AndroidSrc '安卓源码目录'
  if (-not (Test-Path -LiteralPath $Proj)) {
    Write-Output "INIT temp project from repo android/"
    New-Item -ItemType Directory -Force -Path $Proj | Out-Null
    Copy-Item -Path (Join-Path $AndroidSrc '*') -Destination $Proj -Recurse -Force
  }
  # 目录：复制到父目录下（与既有同名目录合并覆盖），避免 目标\源目录名 的嵌套
  $dirPairs = @(
    @('app\src\main', 'app\src'),
    @('app\src\test', 'app\src'),
    @('app\src\androidTest', 'app\src'),
    @('gradle', '.')
  )
  foreach ($p in $dirPairs) {
    $src = Join-Path $AndroidSrc $p[0]
    if (Test-Path -LiteralPath $src) {
      $dstParent = Join-Path $Proj $p[1]
      if (-not (Test-Path -LiteralPath $dstParent)) { New-Item -ItemType Directory -Force -Path $dstParent | Out-Null }
      Copy-Item -LiteralPath $src -Destination $dstParent -Recurse -Force
    }
  }
  # 单文件：直接覆盖到目标路径
  foreach ($f in @('app\build.gradle.kts', 'build.gradle.kts', 'settings.gradle.kts', 'gradle.properties', 'gradlew.bat', 'gradlew')) {
    $src = Join-Path $AndroidSrc $f
    if (Test-Path -LiteralPath $src) {
      $dst = Join-Path $Proj $f
      $dstParent = Split-Path -Parent $dst
      if (-not (Test-Path -LiteralPath $dstParent)) { New-Item -ItemType Directory -Force -Path $dstParent | Out-Null }
      Copy-Item -LiteralPath $src -Destination $dst -Force
    }
  }
  Write-Output "SYNC OK -> $Proj"
}

function Get-ListenerPids([int]$P) {
  $conns = Get-NetTCPConnection -LocalPort $P -State Listen -ErrorAction SilentlyContinue
  if (-not $conns) { return @() }
  return @($conns | Select-Object -ExpandProperty OwningProcess -Unique)
}

function Stop-ServerOnPort([int]$P) {
  foreach ($procId in (Get-ListenerPids $P)) {
    $info = Get-CimInstance Win32_Process -Filter "ProcessId=$procId" -ErrorAction SilentlyContinue
    $cmd = if ($info) { $info.CommandLine } else { '' }
    if ($cmd -match 'stage2_local_server|clock_server') {
      Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
      Write-Output "SERVER STOP pid=$procId port=$P"
    }
    else {
      Write-Output "WARN 端口 $P 被非测试服务占用，未处理：PID=$procId $($cmd.Substring(0, [Math]::Min(90, $cmd.Length)))"
    }
  }
  Start-Sleep -Milliseconds 500
}

function Start-FreshServer([int]$P, [string]$Script, [string]$ExtraArgs) {
  Stop-ServerOnPort $P
  $scriptPath = if (Test-Path -LiteralPath $Script) { $Script } else { Join-Path $Root $Script }
  if (-not (Test-Path -LiteralPath $scriptPath)) { throw "找不到测试服务脚本：$Script" }
  $dataDir = Join-Path $Lab ("server-data\{0}-{1}" -f $P, (Get-Date -Format 'MMdd-HHmmss'))
  if (Test-Path -LiteralPath $dataDir) { Remove-Item -LiteralPath $dataDir -Recurse -Force }
  New-Item -ItemType Directory -Force -Path $dataDir | Out-Null
  $outLog = "$dataDir\server.out.log"
  $errLog = "$dataDir\server.err.log"
  $argList = @($scriptPath, '--port', "$P", '--data-dir', $dataDir, '--seed-test-users')
  if ($ExtraArgs) { $argList += ($ExtraArgs -split '\s+' | Where-Object { $_ }) }
  $proc = Start-Process -FilePath $Py -ArgumentList $argList -PassThru -WindowStyle Hidden -RedirectStandardOutput $outLog -RedirectStandardError $errLog
  $ready = $false
  for ($i = 0; $i -lt 60; $i++) {
    Start-Sleep -Milliseconds 500
    if (Get-ListenerPids $P) { $ready = $true; break }
    if ($proc.HasExited) { break }
  }
  if (-not $ready) { throw "隔离服务未在端口 $P 监听；查看 $errLog" }
  Write-Output "SERVER READY port=$P pid=$($proc.Id) data=$dataDir"
}

function Get-TestClassFq([string]$Short) {
  if ($Short -match '^com\.canteen\.purchase\.') { return $Short }
  return "com.canteen.purchase.$Short"
}

function Write-LogLine([string]$Path, [string]$Text) {
  if (-not $Path) { return }
  $dir = Split-Path -Parent $Path
  if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  Add-Content -LiteralPath $Path -Value $Text -Encoding utf8
}

# ---------- 命令 ----------
switch ($Cmd) {
  'env' {
    [pscustomobject]@{
      Root       = $Root
      Lab        = $Lab
      Project    = $Proj
      JDK        = $Jdk
      SDK        = $Sdk
      Adb        = $Adb
      Emulator   = $Emulator
      GradleHome = $GradleHome
      Avd        = $Avd
    } | Format-List | Out-String | Write-Output
    foreach ($p in @($Lab, $Proj, $Jdk, $Sdk, $Adb, $Emulator)) {
      Write-Output ("{0}  {1}" -f $(if (Test-Path -LiteralPath $p) { 'OK  ' } else { 'MISS' }), $p)
    }
    if (Test-Path -LiteralPath $Adb) { & $Adb devices }
  }

  'sync' { Sync-Sources }

  'build' {
    Sync-Sources
    Set-AndroidEnv
    $tasks = @()
    if ($Clean) { $tasks += 'clean' }
    if ($Unit) { $tasks += 'testDebugUnitTest' }
    $tasks += 'assembleDebug', 'assembleDebugAndroidTest'
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $lines = & (Join-Path $Proj 'gradlew.bat') -p $Proj --offline @tasks 2>&1
    $code = $LASTEXITCODE
    $sw.Stop()
    if ($Log) {
      $dir = Split-Path -Parent $Log
      if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
      $lines | Set-Content -LiteralPath $Log -Encoding utf8
    }
    $lines | Select-Object -Last 12 | ForEach-Object { Write-Output "$_" }
    $status = if ($code -eq 0) { 'BUILD_OK' } else { 'BUILD_FAIL' }
    Write-Output ("{0} tasks={1} gradle_seconds={2:N0} log={3}" -f $status, ($tasks -join ','), $sw.Elapsed.TotalSeconds, $Log)
    if ($code -ne 0) {
      $errs = @($lines | Where-Object { "$_" -match '(^e: |error:|FAILURE:)' } | Select-Object -First 12)
      if ($errs) { Write-Output '---- first errors ----'; $errs | ForEach-Object { Write-Output "$_" } }
      exit 1
    }
  }

  'unit' {
    Sync-Sources
    Set-AndroidEnv
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $lines = & (Join-Path $Proj 'gradlew.bat') -p $Proj --offline testDebugUnitTest 2>&1
    $code = $LASTEXITCODE
    $sw.Stop()
    if ($Log) {
      $dir = Split-Path -Parent $Log
      if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
      $lines | Set-Content -LiteralPath $Log -Encoding utf8
    }
    $lines | Select-Object -Last 6 | ForEach-Object { Write-Output "$_" }
    $dir = Join-Path $Proj 'app\build\test-results\testDebugUnitTest'
    $t = 0; $f = 0; $e = 0; $s = 0
    if (Test-Path -LiteralPath $dir) {
      foreach ($x in (Get-ChildItem -LiteralPath $dir -Filter '*.xml')) {
        $doc = [xml](Get-Content -LiteralPath $x.FullName -Raw -Encoding UTF8)
        $t += [int]$doc.testsuite.tests; $f += [int]$doc.testsuite.failures; $e += [int]$doc.testsuite.errors; $s += [int]$doc.testsuite.skipped
      }
    }
    $status = if ($code -eq 0 -and $f -eq 0 -and $e -eq 0) { 'JVM_UNIT_OK' } else { 'JVM_UNIT_FAIL' }
    Write-Output ("{0} tests={1} failures={2} errors={3} skipped={4} wall_seconds={5}" -f $status, $t, $f, $e, $s, [math]::Round($sw.Elapsed.TotalSeconds, 1))
    if ($code -ne 0) { exit 1 }
  }

  'install' {
    Need-Path $Adb 'adb'
    $mainApk = if ($Apk) { $Apk } else { $MainApkDefault }
    $testApk = if ($TestApk) { $TestApk } else { $TestApkDefault }
    Need-Path $mainApk '主 APK'
    Need-Path $testApk '测试 APK'
    foreach ($k in 'window_animation_scale', 'transition_animation_scale', 'animator_duration_scale') { Invoke-Adb shell settings put global $k 0 | Out-Null }
    if ($Reinstall) {
      Invoke-Adb uninstall $AppPkg 2>$null | Out-Null
      Invoke-Adb uninstall $TestPkg 2>$null | Out-Null
    }
    $o1 = Invoke-Adb install -r $mainApk 2>&1
    $o2 = Invoke-Adb install -r $testApk 2>&1
    Write-Output ("INSTALL main={0} test={1}" -f (($o1 | Select-Object -Last 1) -replace '^Success$', 'OK'), (($o2 | Select-Object -Last 1) -replace '^Success$', 'OK'))
  }

  'instrument' {
    Need-Path $Adb 'adb'
    if (-not $Class -or $Class.Count -eq 0) { throw 'instrument 需要用 -Class 指定至少一个测试类' }
    $url = $ServerUrl
    if ($FreshServer) {
      Start-FreshServer $Port $ServerScript $ServerArgs
      if (-not $url) { $url = "http://10.0.2.2:$Port" }
    }
    if ($Log) {
      $dir = Split-Path -Parent $Log
      if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
      if (Test-Path -LiteralPath $Log) { Remove-Item -LiteralPath $Log -Force }
    }
    $failed = 0
    foreach ($c in $Class) {
      $fq = Get-TestClassFq $c
      $sw = [Diagnostics.Stopwatch]::StartNew()
      if ($Clear) { Invoke-Adb shell pm clear $AppPkg | Out-Null }
      $a = @('shell', 'am', 'instrument', '-w')
      if ($url) { $a += @('-e', 'syncServerUrl', $url) }
      $a += @('-e', 'class', $fq, $Runner)
      $out = & $Adb -s $Serial @a 2>&1
      $sw.Stop()
      $text = ($out | Out-String)
      $ok = ($text -match 'OK \(\d+ tests?\)') -and ($text -notmatch 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|shortMsg=')
      if ($ok) { $status = 'OK' } else { $status = 'FAIL'; $failed++ }
      if ($Log) {
        Write-LogLine $Log ("=== $fq ===")
        Add-Content -LiteralPath $Log -Value ($out | Out-String) -Encoding utf8
      }
      $tail = ($out | Where-Object { "$_" -match '\S' } | Select-Object -Last 3) -join ' | '
      Write-Output ("RESULT {0} {1} wall_seconds={2} :: {3}" -f $fq, $status, [math]::Round($sw.Elapsed.TotalSeconds, 1), $tail)
      if (-not $ok) {
        $out | Where-Object { "$_" -match 'FAILURES|AssertionError|Exception|at com\.canteen' } | Select-Object -First 8 | ForEach-Object { Write-Output "   $_" }
      }
    }
    if ($failed -gt 0) { Write-Output "INSTRUMENT_FAIL count=$failed"; exit 1 } else { Write-Output 'INSTRUMENT_OK' }
  }

  'serve' {
    Start-FreshServer $Port $ServerScript $ServerArgs
  }

  'stopserver' { Stop-ServerOnPort $Port }

  'emulator' {
    Need-Path $Adb 'adb'
    if ($EmuAction -in @('start', 'startwait')) {
      $devs = (& $Adb devices) -join "`n"
      if ($devs -match [regex]::Escape($Serial)) {
        Write-Output "EMULATOR already running ($Serial)"
      }
      else {
        Need-Path $Emulator 'emulator.exe'
        $env:ANDROID_HOME = $Sdk; $env:ANDROID_SDK_ROOT = $Sdk; $env:ANDROID_AVD_HOME = $AvdHome
        $emuLog = Join-Path $Lab 'emulator.log'
        Start-Process -FilePath $Emulator -ArgumentList @('-avd', $Avd, '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'swiftshader_indirect', '-no-snapshot-load') -WindowStyle Hidden -RedirectStandardOutput $emuLog -RedirectStandardError "$emuLog.err" | Out-Null
        Write-Output "EMULATOR starting avd=$Avd log=$emuLog"
      }
    }
    if ($EmuAction -in @('wait', 'startwait')) {
      & $Adb wait-for-device
      $booted = $false
      for ($i = 0; $i -lt 120; $i++) {
        $b = (& $Adb -s $Serial shell getprop sys.boot_completed 2>$null | Out-String).Trim()
        if ($b -eq '1') { $booted = $true; break }
        Start-Sleep -Milliseconds 1000
      }
      if ($booted) { Write-Output "EMULATOR booted ($Serial)" } else { throw '模拟器 120 秒内未启动完成' }
    }
    if ($EmuAction -eq 'stop') {
      & $Adb -s $Serial emu kill 2>$null | Out-Null
      Write-Output 'EMULATOR stop requested'
    }
  }

  'shots' {
    Need-Path $Adb 'adb'
    if (-not $ShotsDest) { throw 'shots 需要用 -ShotsDest 指定归档目录' }
    $tmp = Join-Path $Lab ("shots-pull-{0}" -f (Get-Date -Format 'HHmmss'))
    if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    $src = if ($ShotsPath.EndsWith('/')) { $ShotsPath + '.' } else { $ShotsPath }
    $o = Invoke-Adb pull $src $tmp 2>&1
    $o | Select-Object -Last 2 | ForEach-Object { Write-Output "$_" }
    New-Item -ItemType Directory -Force -Path $ShotsDest | Out-Null
    Copy-Item -Path (Join-Path $tmp '*') -Destination $ShotsDest -Recurse -Force
    $n = (Get-ChildItem -LiteralPath $ShotsDest -Recurse -File).Count
    Write-Output ("SHOTS copied -> {0} (total files now {1})" -f $ShotsDest, $n)
  }
}