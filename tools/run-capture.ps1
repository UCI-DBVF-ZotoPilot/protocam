# Launches one ProtoCam capture run over ADB and collects its evidence.
#
#   powershell -ExecutionPolicy Bypass -File tools\run-capture.ps1 `
#     -Name lab_720p100 -Flavor lab -Seconds 110 `
#     -Extras '--es camera_id 2 --ei high_speed_fps 100 --ei qualify_seconds 105'
#
# Writes test-logs\<Name>.log (all ProtoCam logcat lines) and prints the QUAL,
# MP4, photo, geometry, and failure lines. Never changes global settings.

param(
    [Parameter(Mandatory = $true)][string]$Name,
    [ValidateSet('lab', 'play')][string]$Flavor = 'lab',
    [int]$Seconds = 15,
    [string]$Extras = '',
    [string]$Serial = '',
    [switch]$Screenshot,
    [int]$ScreenshotAtSeconds = 0,
    [switch]$KeepRunning,
    [switch]$NoForceStopFirst
)

$ErrorActionPreference = 'Continue'
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'   # default Android Studio SDK location
$root = Split-Path -Parent $PSScriptRoot
$logDir = Join-Path $root 'test-logs'
New-Item -ItemType Directory -Force $logDir | Out-Null
$package = if ($Flavor -eq 'lab') { 'com.sam6fa50.protocam.lab' } else { 'com.sam6fa50.protocam' }
$component = "$package/com.sam6fa50.protocam.MainActivity"
$target = @()
if ($Serial) { $target = @('-s', $Serial) }

function Adb { & $adb @target @args }

if (-not $NoForceStopFirst) { Adb shell am force-stop $package | Out-Null }
Adb logcat -c | Out-Null
$before = (Adb shell dumpsys battery) -join "`n"
# An explicit marker extra keeps ADB runs visible over the lock screen.
$command = "am start -n $component --ez adb_run true $Extras"
Adb shell $command | Out-Null

$shotPath = Join-Path $logDir "$Name.png"
# Screenshots include the status bar and any incoming notification, so they
# are disabled unless the operator explicitly opts in for this shell.
if ($Screenshot -and $env:PROTOCAM_ALLOW_SCREENSHOTS -ne '1') {
    Write-Output 'screenshot skipped: set PROTOCAM_ALLOW_SCREENSHOTS=1 to allow screen captures'
    $Screenshot = $false
}
if ($Screenshot) {
    $wait = if ($ScreenshotAtSeconds -gt 0) { $ScreenshotAtSeconds } else { [Math]::Min($Seconds, 6) }
    Start-Sleep -Seconds $wait
    Adb shell screencap -p /sdcard/Download/protocam_shot.png | Out-Null
    Adb pull /sdcard/Download/protocam_shot.png $shotPath 2>&1 | Out-Null
    Adb shell rm /sdcard/Download/protocam_shot.png | Out-Null
    $remaining = $Seconds - $wait
    if ($remaining -gt 0) { Start-Sleep -Seconds $remaining }
} else {
    Start-Sleep -Seconds $Seconds
}

$after = (Adb shell dumpsys battery) -join "`n"
$thermal = (Adb shell dumpsys thermalservice 2>$null | Select-String 'Thermal Status' | Select-Object -First 1)
if (-not $KeepRunning) {
    Adb shell am force-stop $package | Out-Null
    Start-Sleep -Milliseconds 500
}
$lines = Adb logcat -d -v threadtime -s ProtoCam:* AndroidRuntime:E
$logPath = Join-Path $logDir "$Name.log"
function Field([string]$text, [string]$key) {
    $m = [regex]::Match($text, "(?m)^\s*$key\s*:\s*(.+)$")
    if ($m.Success) { $m.Groups[1].Value.Trim() } else { 'n/a' }
}
$header = @(
    "# run=$Name flavor=$Flavor seconds=$Seconds",
    "# command=$command",
    "# before: level=$(Field $before 'level') tempTenthsC=$(Field $before 'temperature') ac=$(Field $before 'AC powered') usb=$(Field $before 'USB powered') wireless=$(Field $before 'Wireless powered')",
    "# after:  level=$(Field $after 'level') tempTenthsC=$(Field $after 'temperature') ac=$(Field $after 'AC powered') usb=$(Field $after 'USB powered') $thermal"
)
($header + $lines) | Set-Content -Encoding utf8 $logPath

Write-Output ($header -join "`n")
$interesting = $lines | Select-String -Pattern 'QUAL kind=(result|end|raw)|RAW kind=(start|plan|burst|result|failed|record|record-start|configure|forced-session)|MP4 |Photo saved|geometry|Mode failed|Capture failed|Qualification |FATAL|AndroidRuntime|Preview transform|texture matrix|Falling back|not responding|timestamp gap|PTS gap|GPU input gap|Encoder negotiated|Recording saved|Mode catalog ready|Release order'
$gapLines = @($interesting | Where-Object { $_ -match 'timestamp gap|PTS gap|GPU input gap' })
$other = @($interesting | Where-Object { $_ -notmatch 'timestamp gap|PTS gap|GPU input gap' })
$other | ForEach-Object { ($_.ToString() -replace '^\S+\s+\S+\s+\d+\s+\d+\s+\w\s+', '') }
if ($gapLines.Count -gt 0) {
    Write-Output "--- gap lines: $($gapLines.Count) (first 6) ---"
    $gapLines | Select-Object -First 6 | ForEach-Object { ($_.ToString() -replace '^\S+\s+\S+\s+\d+\s+\d+\s+\w\s+', '') }
}
if ($Screenshot) { Write-Output "screenshot=$shotPath" }
Write-Output "log=$logPath"
