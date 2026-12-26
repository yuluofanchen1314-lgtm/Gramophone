#requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9._:-]+$')][string]$Serial,
    [Parameter(Mandatory)][string]$Fixture,
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$package = 'local.personal.gramophone.debug'
$runner = "$package.test/org.akanework.gramophone.PlaybackProbe"
$adb = Join-Path $env:ANDROID_HOME 'platform-tools/adb.exe'
$config = Get-Content -LiteralPath $Fixture -Raw | ConvertFrom-Json
if ($config.first -isnot [long] -or $config.second -isnot [long] -or
    $config.first -le 0 -or $config.second -le 0 -or
    $config.first -eq $config.second) { throw 'Expected two distinct positive MediaStore IDs' }
foreach ($key in 'body','line1','line2') {
    if ($config.$key -isnot [string] -or $config.$key -notmatch '^[a-fA-F0-9]{64}\z') {
        throw "Invalid SHA-256 for $key"
    }
}
function Invoke-Phone {
    $output = & $adb -s $Serial @args
    if ($LASTEXITCODE) { throw "ADB failed ($LASTEXITCODE): $output" }
    $output
}
if ((Invoke-Phone get-state) -ne 'device') { throw 'Connect and authorize the selected phone' }
if ([int](Invoke-Phone shell getprop ro.build.version.sdk) -lt 26) { throw 'Requires Android 8+' }
if (!(Invoke-Phone shell pm path $package)) { throw 'Install the personal debug app first' }
if ((Invoke-Phone shell run-as $package id) -notmatch 'uid=') { throw 'Debug build required' }
function Get-PlayerState {
    $sessions = (Invoke-Phone shell dumpsys media_session) -join "`n"
    $start = $sessions.IndexOf("package=$package`n")
    if ($start -lt 0) { return }
    $session = ($sessions.Substring($start) -split '\n\s*package=', 2)[0]
    if ($session -match '(?s)state=PlaybackState \{state=(\w+)\(\d+\), position=(\d+),.*?metadata: size=\d+, description=([^\n]+).*?queueTitle=[^\n]*?, size=(\d+)') {
        [pscustomobject]@{State=$Matches[1]; Position=[long]$Matches[2]; Track=$Matches[3]; Count=[int]$Matches[4]}
    }
}
function Open-Player {
    $launch = Invoke-Phone shell am start -W -f 0x10000000 -n "$package/org.akanework.gramophone.ui.MainActivity"
    if ($launch -notcontains 'Status: ok') { throw "Launch failed: $launch" }
}
function Wait-ForPlayer {
    foreach ($attempt in 1..15) {
        Start-Sleep -Milliseconds 400
        $state = Get-PlayerState
        if ($state -and $state.Count -gt 0) { return $state }
    }
    throw 'No restored player session. Pause the first test track in a single-item queue.'
}
function Assert-Ready {
    if (!(Invoke-Phone shell dumpsys power | Select-String -SimpleMatch 'mWakefulness=Awake') -or
        (Invoke-Phone shell dumpsys window policy | Select-String '^\s*showing=true')) {
        throw 'Unlock the selected test phone and leave it awake'
    }
    if (Invoke-Phone shell dumpsys media_session | Select-String 'state=PlaybackState \{state=(PLAYING|BUFFERING|CONNECTING)') {
        throw 'Pause active playback before testing'
    }
}
Assert-Ready
if (!$SkipBuild) {
    Push-Location -LiteralPath $root
    try {
        & .\gradlew.bat :app:assembleDebugAndroidTest --offline --max-workers=4 --configuration-cache --console=plain
        if ($LASTEXITCODE) { throw 'Android test build failed' }
    } finally { Pop-Location }
}
$apkDir = Join-Path $root 'app/build/outputs/apk/androidTest/debug'
$metadata = Get-Content -Raw -LiteralPath (Join-Path $apkDir 'output-metadata.json') | ConvertFrom-Json
if ($metadata.applicationId -ne "$package.test" -or $metadata.elements.Count -ne 1) {
    throw 'Wrong or ambiguous test APK. Check personal package.properties.'
}
$apk = Join-Path $apkDir ([IO.Path]::GetFileName($metadata.elements[0].outputFile))
$digest = (Get-FileHash -LiteralPath $apk).Hash
$installed = Invoke-Phone shell pm list packages "$package.test"
$matchesApk = $false
if ($installed -contains "package:$package.test") {
    $path = (Invoke-Phone shell pm path "$package.test" | Select-Object -First 1) -replace '^package:', ''
    if ($path -match '^/data/app/[A-Za-z0-9_.=~/-]+/base\.apk$') {
        $hash = & $adb -s $Serial shell sha256sum $path
        $matchesApk = !$LASTEXITCODE -and ($hash -split '\s+')[0] -eq $digest
    }
}
if (!$matchesApk) {
    Write-Host 'Installing the debug test package. Confirm on the phone if prompted.'
    Invoke-Phone install -r -t $apk
} else {
    Write-Host 'Test APK unchanged. Skipping installation.'
}
if (!(Invoke-Phone shell pm list instrumentation | Select-String -SimpleMatch "$runner (target=$package)")) {
    throw 'Missing test instrumentation'
}
Assert-Ready
Open-Player
$before = Wait-ForPlayer
$expectedCount = 1
if ($env:GRAMOPHONE_TEST_QUEUE_COUNT) {
    if ($env:GRAMOPHONE_TEST_QUEUE_COUNT -notmatch '^[1-9][0-9]{0,2}$') { throw 'Invalid temporary queue size' }
    $expectedCount = [int]$env:GRAMOPHONE_TEST_QUEUE_COUNT
}
if ($before.State -notin 'PAUSED','NONE','STOPPED' -or $before.Count -ne $expectedCount) {
    throw "Expected a paused queue with $expectedCount track(s)"
}
$reports = Join-Path $root 'build/phone-probe'
$folder = Join-Path $reports (Get-Date -Format 'yyyyMMdd-HHmmss-fff')
New-Item -ItemType Directory -Path $folder -ErrorAction Stop | Out-Null
$log = Join-Path $folder 'result.log'
Write-Host "Report: $folder"
function Write-ProbeLog([string]$Line) {
    Add-Content -LiteralPath $log -Value $Line -Encoding utf8
    Write-Host $Line
}
$flags = foreach ($key in 'first','second','body','line1','line2') { '-e'; $key; [string]$config.$key }
if ($env:GRAMOPHONE_TEST_QUEUE_COUNT) {
    $flags += @('-e', 'temporaryCount', [string]$expectedCount)
}
if ($null -ne $config.coverRgb) {
    if ($config.coverRgb -isnot [string] -or $config.coverRgb -notmatch '^[a-fA-F0-9]{6}\z') {
        throw 'Expected a six-digit RGB value for coverRgb'
    }
    $flags += @('-e', 'coverRgb', $config.coverRgb)
}
try {
    $started = $false
    & $adb -s $Serial shell am instrument -w @flags $runner | ForEach-Object {
        Write-ProbeLog $_
        if ($_ -eq 'READY_FOR_LAUNCH' -and !$started) {
            $started = $true
            Open-Player
        }
    }
    if ($LASTEXITCODE -or !$started) { throw 'Instrumentation did not start' }
    $lines = Get-Content -LiteralPath $log
    foreach ($line in $lines) {
        if ($line -match '^FRAME (stream|index|nas|resources|cover|reading|description|end|before|after|failure)$') {
            $name = $Matches[1]
            $destination = Join-Path $folder "$name.png"
            & $adb -s $Serial exec-out run-as $package cat "cache/gp-probe-$name.png" > $destination
            if ($LASTEXITCODE -or (Get-Item -LiteralPath $destination).Length -lt 1000) {
                throw "Could not retrieve $name.png"
            }
        }
    }
    Open-Player
    $after = Wait-ForPlayer
    if ($after.Count -ne $before.Count -or $after.State -notin 'PAUSED','NONE','STOPPED' -or
        $after.Track -cne $before.Track -or [math]::Abs($after.Position - $before.Position) -gt 500) {
        throw "Restart did not restore the original paused track. Count=$($after.Count) Position=$($after.Position)"
    }
    Write-ProbeLog "PASS restarted with $($after.Count) paused track(s) at $($after.Position) ms"
    if ($lines -notcontains 'PROBE_PASS') { throw 'See failure details in result.log' }
    Write-ProbeLog 'RESULT PASS'
} catch {
    Write-ProbeLog "RESULT FAIL $($_.Exception.Message)"
    throw
} finally {
    # Only remove known generated files from timestamped reports owned by this command.
    Get-ChildItem -LiteralPath $reports -Directory | Where-Object {
        $_.Name -match '^\d{8}-\d{6}-\d{3}$' -and !$_.LinkType -and
            (Test-Path -LiteralPath (Join-Path $_.FullName 'result.log') -PathType Leaf)
    } | Sort-Object Name -Descending | Select-Object -Skip 5 | ForEach-Object {
        $old = $_.FullName
        Get-ChildItem -LiteralPath $old -File | Where-Object {
            $_.Name -match '^(result\.log|(stream|index|nas|resources|cover|reading|description|end|before|after|failure)\.png)$' -and !$_.LinkType
        } | ForEach-Object { Remove-Item -LiteralPath $_.FullName }
        if (!(Get-ChildItem -Force -LiteralPath $old)) { [IO.Directory]::Delete($old, $false) }
    }
}
