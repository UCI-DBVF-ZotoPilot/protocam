# Audits the Play and lab debug APKs for hidden-API / vendor-backend leakage.
# Usage (from the project root, after assemblePlayDebug assembleLabDebug):
#   powershell -ExecutionPolicy Bypass -File tools\audit-dex.ps1
# Exit code 0 = Play APK clean and lab APK contains the expected lab markers.

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

$root = Split-Path -Parent $PSScriptRoot
$playApk = Join-Path $root 'app\build\outputs\apk\play\debug\app-play-debug.apk'
$labApk = Join-Path $root 'app\build\outputs\apk\lab\debug\app-lab-debug.apk'

# Strings that must never appear in any Play DEX file.
$forbiddenInPlay = @(
    'HiddenApiBypass',
    'org/lsposed',
    'org.lsposed',
    'mLogicalCameraSettings',
    'qualcomm_hidden',
    'qualcomm_session_exact',
    'qualcomm_vendor_only',
    'QualcommCaptureBackend',
    'org.quic.camera',
    'org.codeaurora',
    'overrideSensorFrameDuration',
    'dynamicFPSConfig',
    'disableFPSLimits',
    'FrameRateCalibration',
    'QualcommRegularSessionDiagnostic',
    'sensorLineRateHz',
    'vendor_frame_override',
    'dynamic_fps_flag',
    'regular_vendor_path',
    'OP611FL1',
    'getAllVendorKeys',
    'VendorKeyCatalog',
    'QualcommHfrProbeBackend',
    'CustomHFRConfigurations',
    'ExactRangeMutation',
    'LabCameraHooksImpl',
    'configureStreamsChecked',
    'mSurfaceSet',
    'CameraConstrainedHighSpeedCaptureSessionImpl'
)
# Strings that must appear in the lab DEX files (proves the audit can see them).
$requiredInLab = @(
    'HiddenApiBypass',
    'mLogicalCameraSettings',
    'qualcomm_hidden',
    'overrideSensorFrameDuration',
    'getAllVendorKeys'
)

function Get-DexText([string]$apkPath) {
    $zip = [System.IO.Compression.ZipFile]::OpenRead($apkPath)
    try {
        $builder = New-Object System.Text.StringBuilder
        $names = @()
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName -match '^classes\d*\.dex$') {
                $names += $entry.FullName
                $stream = $entry.Open()
                $memory = New-Object System.IO.MemoryStream
                $stream.CopyTo($memory)
                $stream.Dispose()
                # Latin-1 keeps a 1:1 byte-to-char mapping so ASCII needles match.
                [void]$builder.Append(
                    [System.Text.Encoding]::GetEncoding(28591).GetString($memory.ToArray())
                )
                $memory.Dispose()
            }
        }
        return @{ Text = $builder.ToString(); Dex = $names }
    } finally {
        $zip.Dispose()
    }
}

$failed = $false
$play = Get-DexText $playApk
$lab = Get-DexText $labApk
Write-Output "Play APK: $playApk"
Write-Output "  dex files: $($play.Dex -join ', ')"
foreach ($needle in $forbiddenInPlay) {
    $present = $play.Text.Contains($needle)
    if ($present) { $failed = $true }
    Write-Output ("  {0,-32} {1}" -f $needle, $(if ($present) { 'PRESENT  <-- FAIL' } else { 'absent' }))
}
Write-Output "Lab APK: $labApk"
Write-Output "  dex files: $($lab.Dex -join ', ')"
foreach ($needle in $requiredInLab) {
    $present = $lab.Text.Contains($needle)
    if (-not $present) { $failed = $true }
    Write-Output ("  {0,-32} {1}" -f $needle, $(if ($present) { 'present' } else { 'MISSING  <-- FAIL' }))
}

if ($failed) {
    Write-Output 'DEX AUDIT: FAIL'
    exit 1
}
Write-Output 'DEX AUDIT: PASS'
exit 0
