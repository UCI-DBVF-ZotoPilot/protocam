# Lab qualification cohorts. Each run keeps per-frame sensor results and
# writes a QUAL evidence line (sensor + encoder cadence, gaps, failures,
# reported AE range, frame duration, power, thermal, memory).
#
#   powershell -ExecutionPolicy Bypass -File tools\lab-qualification.ps1 -Phase cadence-long -Tag ac_cool
#
# Phases:
#   cadence-short  every rate at 1280x720, ~20 s each
#   cadence-long   64/90/100/110/120 at 1280x720, >= 10,000 intervals each,
#                  randomized order (repeat with -Repeat N)
#   resolution     100 FPS at all seven source sizes (~20 s) plus 96/120 at 1080p
#   resolution-long 100 FPS at 1920x1080 and 3840x2160, >= 10,000 intervals,
#                  the 4K run with a recorded 20 s MP4
#   gpu            GPU transform cost at 720p, 1080p and 4K sources
#
# Use -Tag to name the cohort (for example battery_cool, battery_warm, ac_cool,
# ac_warm) so cohorts are never merged. Then:
#   powershell -ExecutionPolicy Bypass -File tools\summarize-runs.ps1 -Pattern '<tag>_*'

param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('cadence-short', 'cadence-long', 'resolution', 'resolution-long', 'gpu')]
    [string]$Phase,
    [string]$Tag = 'cohort',
    [int]$Repeat = 1,
    [string]$CameraId = '2',
    [string]$Serial = ''
)

$runner = Join-Path $PSScriptRoot 'run-capture.ps1'

function Invoke-Run([string]$name, [int]$seconds, [string]$extras) {
    $argsList = @('-ExecutionPolicy', 'Bypass', '-File', $runner, '-Name', $name, '-Flavor', 'lab',
        '-Seconds', "$seconds", '-Extras', $extras)
    if ($Serial) { $argsList += @('-Serial', $Serial) }
    $out = & powershell @argsList
    $qual = $out | Select-String 'QUAL kind=(result|end)' | Select-Object -Last 1
    $summary = if ($qual) {
        $text = $qual.ToString()
        $sensor = [regex]::Match($text, 'sensor\{samples=\d+, intervals=(\d+), missing=(\d+)')
        $encoder = [regex]::Match($text, 'encoder\{samples=\d+, intervals=(\d+), missing=(\d+)')
        $verdict = [regex]::Match($text, 'verdict=([\w-]+)').Groups[1].Value
        "sensor={0}/{1} encoder={2}/{3} verdict={4}" -f $sensor.Groups[1].Value, $sensor.Groups[2].Value,
            $encoder.Groups[1].Value, $encoder.Groups[2].Value, $verdict
    } else {
        'NO QUAL LINE'
    }
    Write-Output ("{0,-48} {1}" -f $name, $summary)
}

function Extras([int]$fps, [string]$size, [int]$qualify, [string]$more = '') {
    $w, $h = $size.Split('x')
    "--es camera_id $CameraId --ei high_speed_fps $fps --ei capture_width $w --ei capture_height $h --ei qualify_seconds $qualify $more"
}

for ($pass = 1; $pass -le $Repeat; $pass++) {
    $suffix = if ($Repeat -gt 1) { "_p$pass" } else { '' }
    switch ($Phase) {
        'cadence-short' {
            foreach ($fps in 64, 75, 80, 90, 96, 100, 110, 120) {
                Invoke-Run "${Tag}_short_${fps}_1280x720$suffix" 25 (Extras $fps '1280x720' 21)
            }
        }
        'cadence-long' {
            foreach ($fps in (64, 90, 100, 110, 120 | Get-Random -Count 5)) {
                $qualify = [int][math]::Ceiling(10300 / $fps) + 2
                Invoke-Run "${Tag}_long_${fps}_1280x720$suffix" ($qualify + 4) (Extras $fps '1280x720' $qualify)
            }
        }
        'resolution' {
            foreach ($size in '640x480', '720x480', '1280x720', '1920x1080', '2580x1080', '3840x1608', '3840x2160') {
                Invoke-Run "${Tag}_res_100_$size$suffix" 25 (Extras 100 $size 21)
            }
            foreach ($fps in 96, 120) {
                Invoke-Run "${Tag}_res_${fps}_1920x1080$suffix" 25 (Extras $fps '1920x1080' 21)
            }
        }
        'resolution-long' {
            Invoke-Run "${Tag}_reslong_100_1920x1080$suffix" 109 (Extras 100 '1920x1080' 105)
            Invoke-Run "${Tag}_reslong_100_3840x2160$suffix" 109 (Extras 100 '3840x2160' 105 '--ei auto_record_seconds 20 --ei auto_photo_at_seconds 12')
        }
        'gpu' {
            Invoke-Run "${Tag}_gpu_720p_to_1280x800$suffix" 35 (Extras 100 '1280x720' 30 '--ei output_width 1280 --ei output_height 800')
            Invoke-Run "${Tag}_gpu_1080p_to_1280x800$suffix" 35 (Extras 100 '1920x1080' 30 '--ei output_width 1280 --ei output_height 800')
            Invoke-Run "${Tag}_gpu_1080p_to_1080x1920$suffix" 35 (Extras 100 '1920x1080' 30 '--ei output_width 1080 --ei output_height 1920 --ei auto_record_seconds 10')
            Invoke-Run "${Tag}_gpu_1080p_same_size$suffix" 35 (Extras 100 '1920x1080' 30 '--ez force_gpu true')
            Invoke-Run "${Tag}_gpu_4k_to_1920x1080$suffix" 35 (Extras 100 '3840x2160' 30 '--ei output_width 1920 --ei output_height 1080')
            Invoke-Run "${Tag}_gpu_4k_same_size$suffix" 35 (Extras 100 '3840x2160' 30 '--ez force_gpu true --ei auto_record_seconds 10')
            Invoke-Run "${Tag}_gpu_1080p120_public_to_1280x720$suffix" 35 (Extras 120 '1920x1080' 30 '--ei output_width 1280 --ei output_height 720')
        }
    }
}
