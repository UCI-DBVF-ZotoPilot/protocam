# Orientation validation matrix: display rotations x source aspect ratios,
# on the direct path (real camera) and the GPU path (test pattern).
#
#   powershell -ExecutionPolicy Bypass -File tools\orientation-matrix.ps1 -Flavor lab -Fps 100
#
# For each cell it records the measured texture rotation, the applied view
# transform, saved photo dimensions, MP4 container dimensions and rotation
# metadata, and (GPU path) the in-app preview and decoded-playback geometry
# probes. No screen capture is taken unless -Screenshots is passed.
#
# Display rotation is pinned per run with the app's test-only
# `test_orientation` extra, so no global rotation setting is touched.

param(
    [ValidateSet('lab', 'play')][string]$Flavor = 'lab',
    [int]$Fps = 100,
    [string]$CameraId = '2',
    [string]$Rotations = '0,90,180,270',
    [string]$Sources = '640x480,1280x720,2580x1080',
    [string]$Serial = '',
    [string]$Prefix = 'orient',
    [string]$Paths = 'direct,gpu',
    # Off by default: screen captures can include private notifications.
    [switch]$Screenshots
)

$runner = Join-Path $PSScriptRoot 'run-capture.ps1'

function Match1([string]$text, [string]$pattern) {
    $m = [regex]::Matches($text, $pattern)
    if ($m.Count -gt 0) { $m[$m.Count - 1].Groups[1].Value } else { '-' }
}

$rows = @()
foreach ($rotation in ($Rotations -split ',')) {
    foreach ($source in ($Sources -split ',')) {
        $w, $h = $source.Split('x')
        foreach ($path in ($Paths -split ',')) {
            $name = "${Prefix}_rot${rotation}_${source}_$path"
            $extras = "--es camera_id $CameraId --ei high_speed_fps $Fps --ei capture_width $w --ei capture_height $h --ei auto_photo_at_seconds 3 --ei auto_record_seconds 3 --ei test_orientation $rotation"
            if ($path -eq 'gpu') { $extras += ' --ez test_pattern true' }
            $argsList = @('-ExecutionPolicy', 'Bypass', '-File', $runner, '-Name', $name, '-Flavor', $Flavor,
                '-Seconds', '11', '-Extras', $extras)
            if ($Screenshots) { $argsList += @('-Screenshot', '-ScreenshotAtSeconds', '6') }
            if ($Serial) { $argsList += @('-Serial', $Serial) }
            $out = (& powershell @argsList) -join "`n"

            # Read geometry from the photo evidence line: it reports applied
            # state, so it is immune to log lines dropped during rotation.
            $photoLine = Match1 $out '(Photo saved:.*)'
            $scalePattern = 'viewScale=\(([^)]*)\)'
            $viewScale = Match1 $photoLine $scalePattern
            $viewRotation = Match1 $photoLine 'viewRotation=([\d.]+)'
            $container = Match1 $out 'container=(\d+x\d+)'
            $containerRotation = Match1 $out 'container=\d+x\d+, rotation=(\d+)'
            $playFrame = Match1 $out 'MP4 playback geometry: frame=(\S+),'
            $playDisc = Match1 $out 'MP4 playback geometry:.*?disc=(\S+),'
            $playAspect = Match1 $out 'MP4 playback geometry:.*?aspect=([\d.]+)'
            $texRot = Match1 $photoLine 'textureRotation=(\d+)'
            if ($path -eq 'gpu') { $texRot = Match1 $out 'rotationDegrees=(\d+)' }
            $viewXform = 'gl-fit'
            if ($path -eq 'direct') { $viewXform = $viewScale + '@' + $viewRotation }
            $row = [pscustomobject]@{
                Display   = $rotation
                Source    = $source
                Path      = $path
                TexRot    = $texRot
                Upright   = Match1 $photoLine 'upright=(\d+)'
                ViewXform = $viewXform
                Photo     = Match1 $out 'Photo saved:.*?size=(\d+x\d+)'
                Mp4       = $container + '/r' + $containerRotation
                Samples   = Match1 $out 'MP4 verify:.*?samples=(\d+)'
                KeyAt0    = Match1 $out 'startsAtKeyframeAtZero=(\w+)'
                Playback  = $playFrame + ' disc ' + $playDisc + ' a=' + $playAspect
                PlayRot   = Match1 $out 'MP4 playback geometry:.*?rotation=(-?\d+)'
                Round     = Match1 $out 'MP4 playback geometry:.*?round=(\w+)'
                Preview   = Match1 $out 'GPU preview geometry: (.*?), expectedRotation'
                PrevOk    = Match1 $out 'GPU preview geometry:.*?previewOk=(\w+)'
            }
            $rows += $row
            Write-Output ("done {0}: photo={1} mp4={2}" -f $name, $row.Photo, $row.Mp4)
        }
    }
}

$rows | Format-Table -AutoSize Display, Applied, Source, Path, TexRot, Upright, ViewXform, Photo, Mp4, Samples, KeyAt0, Playback, PlayRot, Round, PrevOk | Out-String -Width 260
$csv = Join-Path (Split-Path -Parent $PSScriptRoot) "test-logs\${Prefix}_matrix.csv"
$rows | Export-Csv -NoTypeInformation -Encoding utf8 $csv
Write-Output "matrix=$csv"
