# Summarizes test-logs\<pattern>.log files produced by run-capture.ps1 into a
# Markdown table: one row per run, taken from its final QUAL evidence line.
#
#   powershell -ExecutionPolicy Bypass -File tools\summarize-runs.ps1 -Pattern 'cad_*'

param(
    [string]$Pattern = '*',
    [switch]$Csv
)

$root = Split-Path -Parent $PSScriptRoot
$logDir = Join-Path $root 'test-logs'

function Field([string]$text, [string]$pattern) {
    $m = [regex]::Matches($text, $pattern)
    if ($m.Count -gt 0) { $m[$m.Count - 1].Groups[1].Value } else { '-' }
}

$rows = foreach ($file in Get-ChildItem $logDir -Filter "$Pattern.log" | Sort-Object Name) {
    $text = Get-Content $file.FullName -Raw
    $qual = ([regex]::Matches($text, '(?m)^.*QUAL kind=(?:result|end).*$') | Select-Object -Last 1).Value
    if (-not $qual) { $qual = ([regex]::Matches($text, '(?m)^.*QUAL kind=progress.*$') | Select-Object -Last 1).Value }
    $failed = Field $text 'Capture failed \(stored=([A-Z_a-z]+)\)'
    [pscustomobject]@{
        Run        = $file.BaseName
        Backend    = Field $qual 'backend=([a-z0-9_]+)'
        Cam        = Field $qual 'camera=(\w+)'
        Source     = Field $qual 'source=(\d+x\d+)'
        Output     = Field $qual 'output=(\d+x\d+)'
        Path       = Field $qual 'pipeline=(\w+)'
        Req        = Field $qual 'requested=(\w+)'
        Eff        = Field $qual 'effective=([\d.]+)'
        SensorInt  = Field $qual 'sensor\{samples=\d+, intervals=(\d+)'
        SensorMiss = Field $qual 'sensor\{samples=\d+, intervals=\d+, missing=(\d+)'
        SlotFps    = Field $qual 'sensor\{.*?slotFps=([\d.]+)'
        EncInt     = Field $qual 'encoder\{samples=\d+, intervals=(\d+)'
        EncMiss    = Field $qual 'encoder\{samples=\d+, intervals=\d+, missing=(\d+)'
        GpuOnly    = Field $qual 'gpuOnlyDrops=([\w/]+)'
        GpuMs      = Field $qual 'frameMs\(mean/max\)=([\d./]+)'
        Fail       = Field $qual 'captureFailures=(\d+)'
        BufLost    = Field $qual 'bufferLost=(\d+)'
        Range      = Field $qual 'reportedRange=(\[[^\]]*\])'
        FrameDur   = Field $qual 'frameDurationNs=(\[[^\]]*\]|n/a)'
        Verdict    = Field $qual 'verdict=([\w-]+)'
        Power      = Field $qual 'power=(\w+)'
        TempC      = Field $qual 'batteryTempC=([\d.]+)'
        Thermal    = Field $qual 'thermalStatus=(-?\d+)'
        PssMb      = [string]([math]::Round(([double](Field $qual 'pssKb=(\d+)').Replace('-', '0')) / 1024))
        ModeFailed = $failed
        Mp4        = (Field $text 'container=(\d+x\d+)') + ' r' + (Field $text 'container=\d+x\d+, rotation=(\d+)') + ' n=' + (Field $text 'MP4 verify:.*?samples=(\d+)') + ' miss=' + (Field $text 'ptsMissing=(\d+)') + ' key0=' + (Field $text 'startsAtKeyframeAtZero=(\w+)')
        Level      = Field $text 'Encoder negotiated:.*?level=(\d+)'
        Mbps       = Field $text 'Encoder negotiated:.*?mbps=(\d+)'
    }
}

if ($Csv) {
    $rows | ConvertTo-Csv -NoTypeInformation
} else {
    $columns = 'Run', 'Backend', 'Cam', 'Source', 'Output', 'Path', 'Req', 'Eff', 'SensorInt', 'SensorMiss', 'SlotFps',
        'EncInt', 'EncMiss', 'GpuOnly', 'GpuMs', 'Fail', 'BufLost', 'Range', 'Verdict', 'Power', 'TempC', 'Thermal', 'PssMb', 'ModeFailed', 'Level', 'Mbps', 'Mp4'
    '| ' + ($columns -join ' | ') + ' |'
    '|' + (($columns | ForEach-Object { '---' }) -join '|') + '|'
    foreach ($row in $rows) {
        '| ' + (($columns | ForEach-Object { $row.$_ }) -join ' | ') + ' |'
    }
}
