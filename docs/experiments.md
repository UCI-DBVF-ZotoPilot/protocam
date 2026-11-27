# ProtoCam 100 FPS experiment record

## Proven device-specific capture path

On the tested device, physical camera `2` can deliver a temporally exact
1280x720 stream at 100 FPS even though Camera2 only advertises fixed 120/240
FPS high-speed modes. The working path keeps the framework-created constrained
high-speed request, rewrites its validated AE range to `[100, 100]`, disables
Qualcomm dynamic-FPS stepping, and applies a calibrated manual frame-duration
override:

- `org.codeaurora.qcamera3.sessionParameters.dynamicFPSConfig = [100.0, 0.0]`
- `org.quic.camera.manualExposure.disableFPSLimits = [1]`
- `org.quic.camera.manualExposure.overrideSensorFrameDuration = [10_005_157]`
- actual reported `SENSOR_FRAME_DURATION = 10_000_000 ns`

The Qualcomm control on this camera subtracts about 5,157 ns (one apparent
sensor-line quantum) from the requested override. Asking for exactly
10,000,000 ns therefore undershoots; asking for 10,005,157 ns produces the
desired 10,000,000 ns cadence.

Launch the calibrated path with:

```powershell
adb shell am start -n com.sam6fa50.protocam/.MainActivity `
  --es camera_id 2 --ei high_speed_fps 100
```

These defaults are applied only to the explicit camera-2/100-FPS experiment.
The imported regular Camera2 path is unchanged.

## Validation results

All gap counts use source timestamps, not callback arrival time. A missing slot
is inferred when a timestamp delta rounds to more than one 10,000,000 ns frame
period.

| Variant | Scale | Sensor gaps | Output gaps | Result |
| --- | ---: | ---: | ---: | --- |
| Dynamic-FPS controller, no calibrated override | Repeated long probes | Present | Present | Deterministic 20 ms holes; rejected |
| Advertised fixed 120 FPS control | Long probe | 0 | 0 | Clean control |
| Calibrated 100 FPS, direct MediaCodec Surface | 155 sensor + 155 encoder windows (~15,500 intervals each) | 0 | 0 | Production candidate |
| Calibrated 100 FPS, simple launch/direct MediaCodec | 51 encoder windows (~5,100 intervals) | 0 | 0 | Defaults verified |
| Calibrated 100 FPS, JNI `AImageReader` (async/fence-aware) | 111 windows (~11,100 intervals) | 0 | 2 | Diagnostic only; two 20 ms PRIVATE-delivery holes at native frames 5,827 and 9,340 |
| Calibrated 100 FPS, Java `ImageReader` matched control | 119 sensor + 119 reader windows (~11,900 intervals each) | 0 | 0 | Clean; isolates the two misses to the native reader route |

The calibrated direct encoder and Java PRIVATE-reader measurements showed only
10,000,000 ns periods or the device clock's adjacent quantized values
9,999,948/10,000,052 ns. No capture failures, buffer-loss callbacks, or codec
errors accompanied the clean runs.

## Parameterized native-120 sensor mode

The camera-2 calibration is now expressed as a sensor-mode profile rather than
a 100-only constant. This mode runs at 192,000 sensor lines/second and the
Qualcomm request path subtracts the measured 5,157 ns correction before
whole-line quantization. Exact rates divide the line clock; other target rates
select the nearest whole-line cadence and are labeled with their effective FPS.

| Requested FPS | Measured sensor/encoder FPS | Gaps/errors |
| ---: | ---: | ---: |
| 64 | 64.000 | 0 |
| 75 | 75.000 | 0 |
| 80 | 80.000 | 0 |
| 90 | 90.014 | 0 |
| 96 | 96.000 | 0 |
| 100 | 100.000 | 0 |
| 110 | 110.029 | 0 |
| 120 | 120.000 | 0 |

A repeating burst that alternated adjacent sensor-line durations was also
tested as a way to make arbitrary average rates exact. The high-speed HAL held
one duration across the burst and collapsed result callbacks by the burst
length, so that approach was rejected rather than shipped.

## Recording validation

The interactive app now maintains a preview and warm MediaCodec encoder in the
same constrained-high-speed session. Takes are muxed to H.264/MP4 in
`Movies/ProtoCam`, beginning on a requested keyframe with timestamps normalized
to zero.

- 100 FPS take: 1280×720, 6.130 seconds, 6,096,365 bytes; MediaStore parsed it.
- UI-switched 96 FPS take: 488 samples, 5.083 seconds, 4,849,680 bytes;
  MediaStore parsed it as 1280×720 `video/mp4`.
- Preview + encoder remained gap-free at 64, 75, 80, 90.014, 96, 100,
  110.029, and advertised fixed 120 FPS.

## Variable-resolution and photo validation

At requested 100 FPS, Camera2 advertised seven high-speed sizes that also
passed AVC encoder capability checks. Each was cold-launched with simultaneous
preview and encoder surfaces:

| Resolution | Sensor FPS | Encoder FPS | Gaps/errors |
| ---: | ---: | ---: | ---: |
| 3840×2160 | 100.000 | 100.000 | 0 |
| 3840×1608 | 100.000 | 100.000 | 0 |
| 2580×1080 | 100.000 | 100.000 | 0 |
| 1920×1080 | 100.000 | 100.000 | 0 |
| 1280×720 | 100.000 | 100.000 | 0 |
| 720×480 | 100.000 | 100.000 | 0 |
| 640×480 | 100.000 | 100.000 | 0 |

Runtime UI switching from 1280×720 to 1920×1080 also remained gap-free. A
subsequent recorded take contained 515 samples over 5.150 seconds and MediaStore
parsed it as 1920×1080 `video/mp4`.

The initial photo path is deliberately an interruption-free preview snapshot:
the transformed TextureView is rendered at the selected dimensions and saved
as a pending MediaStore JPEG. At 1920×1080 in portrait, the validated output was
1080×1920 JPEG, 806,109 bytes. Encoder cadence remained exact while saving it.

## Backend separation and hidden-access isolation

The application now builds two compile-time variants:

- `play`: public Camera2 backend only, package `com.sam6fa50.protocam`.
- `lab`: qualified Qualcomm backends plus HiddenApiBypass, package
  `com.sam6fa50.protocam.lab`.

An actual DEX audit found no `HiddenApiBypass`, `mLogicalCameraSettings`,
Qualcomm backend IDs, or `org.quic.camera` strings in the Play APK. The same
audit found the expected LSPosed classes in the lab APK.

Matched 1280×720/100 FPS backend tests produced:

| Backend | Session range | Generated range | Result |
| --- | --- | --- | --- |
| `qualcomm_hidden` | `[60,120]` | post-mutated `[100,100]` | Sensor and encoder 100.000, zero gaps |
| `qualcomm_session_exact` | `[100,100]` | `[60,120]` | Immediate capture failures |
| `qualcomm_vendor_only` | `[60,120]` | `[60,120]` | Capture failures and buffer loss from frame zero |

The exact generated-request mutation is therefore required on this HAL.

The first public-backend probe also demonstrated why metadata must be treated
as advertised rather than verified: logical camera `0` advertised and
configured 1280×720/120 but produced no result or encoder buffers during the
observation window. The new mode detector and qualification store keep
advertised, locally working, and failed states separate and close a session
that produces no result within three seconds. Retest this mode after the phone
camera stack has been normally restarted.

## Power/thermal cohort note

The user connected the phone to AC power before the final long JNI validation.
Treat the final JNI and matched Java-reader runs as a separate powered cohort,
not as direct continuations of the earlier battery-only measurements. During
the captured end states, Android reported AC power, thermal status `2`, battery
temperature approximately 40.7-41.8 C, and battery level 32-35%. The matched
Java control was run under that same powered/thermal cohort.

After the backend P1/P2/baseline comparison, the user disconnected the phone
from external power. Treat all later measurements as a new battery-powered
cohort; do not merge their cadence/thermal statistics with the AC cohort.

The first final-build battery cohort at 1280x720/100 discovered 87 selectable
lab modes and successfully exercised the new detector/camera-selector path.
The request and results reported exact `[100,100]`, but six inferred sensor
slots were missing among approximately 938 results; encoder PTS gaps aligned
with those sensor gaps. Several later one-second windows returned to exact
100.000 FPS. Battery state was 85%, 33.1 C, AC=false, USB=false. This is a
smoke-functional result, not a completed temporal qualification, and must be
reproduced against a matched powered cohort.

## JNI/GPU prototype boundary

`--ez native_reader true` selects an opt-in NDK `AImageReader` created for
`AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_VIDEO_ENCODE`.
It returns its `ANativeWindow` as a Java `Surface`, consumes PRIVATE images in
C++, validates the first frame's actual `AHardwareBuffer` descriptor/usage,
records source timestamps, and returns producer acquire fences with
`AImage_deleteAsync`. This establishes the JNI/AHardwareBuffer handoff needed
for a later EGL or Vulkan consumer without replacing Java Camera2 session
creation. The device returned `1280x720`, format `34` (`PRIVATE`), stride
`1280`, usage `0x30122`, with `GPU_SAMPLED_IMAGE` present.

```powershell
adb shell am start -n com.sam6fa50.protocam/.MainActivity `
  --es camera_id 2 --ei high_speed_fps 100 `
  --ez native_reader true --ez keep_result_callback true
```

Do not use the native reader as the production capture sink yet: the matched
test above found two native delivery misses while sensor results remained
continuous. A GPU pass-through cannot improve already-clean sensor cadence and
would add a render queue, synchronization, heat, and backpressure. Its useful
next role is image processing after capture, with a strict source-timestamp and
release-fence test gate.

Pure NDK `ACamera*` is also not a replacement for the Java Camera2 controller:
the NDK camera implementation does not expose the constrained-high-speed
session route used by this device-specific solution.

## Other attempted controls

The investigation also tested encoder-only capture, Java PRIVATE readers,
larger reader queues, callback priority changes, AE lock, antibanding off,
manual AE, exact-range sweeps from 99 through 119 FPS, vendor timing overrides,
forced sensor mode, batching, minimal control sets, and regular-session vendor
keys. Unadvertised dynamic-controller rates retained occasional doubled
intervals; manual AE returned the sensor to its native 120 FPS mode; and the
regular Camera2 session remained capped at 30/60 FPS. The calibrated duration
override is the only tested path that produced exact 100 Hz sensor cadence and
clean direct output.

---

# Completion pass, 2026-11-16 (battery cohort)

Everything above this line is the historical record. Where it conflicts with
this section, this section is the current measurement. All runs below were
made on the OnePlus CPH2749 (`OP611FL1`, Android 16, build
`BP2A.250605.015`), camera 2, **on battery** (AC=false, USB=false, wireless
ADB). No external-power cohort could be run because nobody was present to
connect a charger. The Pixel 8 was not connected.

Evidence is produced by the app as machine-readable `QUAL` lines and collected
by `tools\run-capture.ps1` into `test-logs\<run>.log`. Gap counts always use
source timestamps (`SENSOR_TIMESTAMP`, encoder PTS, GPU input timestamps),
never callback arrival time.

## Split audit

| Check | Result |
| --- | --- |
| Unit, lint, and assemble tasks for both flavors | pass |
| Unit tests | 54 common tests per flavor plus 4 lab-only tests (calibration, device gating) |
| `playDebugRuntimeClasspath` | no `lsposed` / `hiddenapibypass` artifact |
| `labDebugRuntimeClasspath` | `org.lsposed.hiddenapibypass:hiddenapibypass:6.2` |
| Play DEX before this pass | **contained `org.codeaurora` and `dynamicFPSConfig`** (the regular-session Qualcomm diagnostic still lived in `MainActivity`) |
| Play DEX after this pass (`tools\audit-dex.ps1`, 20 forbidden strings) | all absent |
| Lab DEX | `HiddenApiBypass`, `mLogicalCameraSettings`, `qualcomm_hidden`, `overrideSensorFrameDuration` present |
| Package IDs | `com.sam6fa50.protocam` and `com.sam6fa50.protocam.lab`, installed side by side |

## Preview orientation: the old transform was wrong

The previous preview code assumed the TextureView shows the camera buffer
unrotated and added the full sensor-to-display rotation itself. Measuring the
texture's transform matrix on the device shows the camera service already
rotates the buffer by the sensor orientation:

```text
SurfaceTexture matrix (camera 2, back, sensorOrientation=90):
[ 0 -1  0  0 | -1  0  0  0 | 0  0  1  0 | 1  1  0  1 ]  ->  texture rotation 90, not mirrored
```

So the old code double-rotated and non-uniformly stretched the preview in
portrait. The new code decodes the measured matrix (`SurfaceTextureMatrix`),
then applies only the remaining rotation and one uniform scale
(`PreviewGeometry.textureViewTransform`). It re-derives the transform on every
preview frame if the view size, display rotation, or texture matrix changed.

The same mistake affected photos: the old code scaled a landscape buffer into
a portrait bitmap. Photos are now read at the texture-oriented source size and
rotated upright, so a 1280x720 source gives a 720x1280 portrait JPEG or a
1280x720 landscape JPEG with no distortion.

## Orientation matrix

`tools\orientation-matrix.ps1` (display rotation pinned per run with the
test-only `test_orientation` extra; no global rotation setting is changed).
Each run saves a photo, records a 3 s take, and reads the MP4 back.

Direct path (camera → encoder, real scene), 100 FPS:

| Display | Source | Texture rot. | Upright rot. | View transform (scaleX, scaleY @ rot) | Photo | MP4 container / rotation | Samples | Key frame at 0 |
| ---: | --- | ---: | ---: | --- | --- | --- | ---: | :---: |
| 0 | 640x480 | 90 | 90 | 1.518, 1.000 @ 0 | 480x640 | 640x480 / 90 | 300 | yes |
| 0 | 1280x720 | 90 | 90 | 1.139, 1.000 @ 0 | 720x1280 | 1280x720 / 90 | 300 | yes |
| 0 | 2580x1080 | 90 | 90 | 1.000, 1.180 @ 0 | 1080x2580 | 2580x1080 / 90 | 299 | yes |
| 90 | 640x480 | 90 | 0 | 0.750, 2.447 @ 270 | 640x480 | 640x480 / 0 | 302 | yes |
| 90 | 1280x720 | 90 | 0 | 0.563, 2.447 @ 270 | 1280x720 | 1280x720 / 0 | 300 | yes |
| 90 | 2580x1080 | 90 | 0 | 0.419, 2.447 @ 270 | 2580x1080 | 2580x1080 / 0 | 300 | yes |
| 180 | 640x480 | 90 | 270 | 1.435, 1.000 @ 180 | 480x640 | 640x480 / 270 | 299 | yes |
| 180 | 1280x720 | 90 | 270 | 1.076, 1.000 @ 180 | 720x1280 | 1280x720 / 270 | 300 | yes |
| 180 | 2580x1080 | 90 | 270 | 1.000, 1.248 @ 180 | 1080x2580 | 2580x1080 / 270 | 300 | yes |
| 270 | 640x480 | 90 | 180 | 0.750, 2.447 @ 90 | 640x480 | 640x480 / 180 | 299 | yes |
| 270 | 1280x720 | 90 | 180 | 0.563, 2.447 @ 90 | 1280x720 | 1280x720 / 180 | 300 | yes |
| 270 | 2580x1080 | 90 | 180 | 0.419, 2.447 @ 90 | 2580x1080 | 2580x1080 / 180 | 300 | yes |

The view transform is uniform by construction: for display 90 and 1280x720 the
texture content is 720x1280 stretched over a 2631x1075 view; scale
(0.5625, 2.447) followed by a 270° turn gives a 2631x1480 image, i.e. one
scale factor of 2.055 on both axes with a centre crop. Unit tests assert the
same property for arbitrary sizes.

GPU path (camera → GPU → encoder) with the test pattern (a disc of diameter
0.4 × source height drawn in source-pixel space, with bars marking source-up
and source-right). The preview pass is rendered off-screen and probed in-app;
the recorded MP4 is decoded with rotation metadata applied and probed again:

| Display | Source | Photo | MP4 container / rotation | Playback frame, disc, aspect | Source-up points (playback) | Preview probe |
| ---: | --- | --- | --- | --- | ---: | :---: |
| 0 | 640x480 | 480x640 | 640x480 / 90 | 480x640, 192x192, 1.0000 | 90 | ok |
| 0 | 1280x720 | 720x1280 | 1280x720 / 90 | 720x1280, 288x288, 1.0000 | 90 | ok |
| 0 | 2580x1080 | 1080x2580 | 2580x1080 / 90 | 1080x2580, 432x432, 1.0000 | 90 | ok |
| 90 | 640x480 | 640x480 | 640x480 / 0 | 640x480, 192x192, 1.0000 | 0 | ok |
| 90 | 1280x720 | 1280x720 | 1280x720 / 0 | 1280x720, 288x288, 1.0000 | 0 | ok |
| 90 | 2580x1080 | 2580x1080 | 2580x1080 / 0 | 2580x1080, 432x432, 1.0000 | 0 | ok |
| 180 | 640x480 | 480x640 | 640x480 / 270 | 480x640, 192x192, 1.0000 | 270 | ok |
| 180 | 1280x720 | 720x1280 | 1280x720 / 270 | 720x1280, 288x288, 1.0000 | 270 | ok |
| 180 | 2580x1080 | 1080x2580 | 2580x1080 / 270 | 1080x2580, 432x432, 1.0000 | 270 | ok |
| 270 | 640x480 | 640x480 | 640x480 / 180 | 640x480, 192x192, 1.0000 | 180 | ok |
| 270 | 1280x720 | 1280x720 | 1280x720 / 180 | 1280x720, 288x288, 1.0000 | 180 | ok |
| 270 | 2580x1080 | 2580x1080 | 2580x1080 / 180 | 2580x1080, 432x432, 1.0000 | 180 | ok |

"Preview probe ok" means the off-screen render of the exact preview mapping
contained a round disc (within 2%) with source-up pointing the expected way
and no mirroring. The disc diameter matches 0.4 × source height in every row.

Visual confirmation by screen capture exists only for portrait (one
direct-path capture and one GPU test-pattern capture, both correct). Part-way
through this pass the user asked that no further screen captures be taken, so
landscape and reverse orientations are validated by the logged applied
transforms and the in-app probes above, not by captures. Remaining orientation
gaps: the control overlay's fit in landscape was not visually checked, front
cameras were not exercised, and Pixel 8 cut-out/inset behaviour is untested.

During this work the system logger was seen to drop some app log lines while
the display rotated. The matrix therefore reads geometry from the photo
evidence line, which reports the applied state rather than relying on
transition logs.

## GPU transform stage: first results

1920x1080 source at 100 FPS → 1280x800 output (centre crop), test pattern,
portrait:

- The session has a single preview-class stream (the GPU SurfaceTexture); the
  HAL accepted it and delivered every frame at 100 FPS.
- Encoder PTS steps were exactly 10,000 µs; the recorded MP4 held 501 samples
  over 5.010 s, first sample a key frame at PTS 0, zero PTS gaps. Sensor
  timestamps therefore survive `eglPresentationTimeANDROID` unchanged.
- MP4: container 1280x800, rotation 90. MediaStore: `width=1280, height=800,
  orientation=90, duration=5010`. Decoded playback frame 800x1280 with a
  320x320 disc (expected 0.4 × 1080 × 800/1080 = 320).
- Photo (asynchronous pixel-buffer readback, no encoder stall): 800x1280.
- Mean GPU-thread time per frame 1.37 ms; sampled `glFinish` 1.12 ms mean,
  1.82 ms max. Sensor-to-GPU latency 45 ms mean.

Because the camera connects to a SurfaceTexture in asynchronous mode, the
input queue is one slot deep by design: a slow GPU thread never blocks the
camera, and backlog would appear as missing GPU-input timestamps beyond those
the sensor itself skipped (`gpuOnlyDrops` in the `QUAL` line).

## The intermittent missing-slot problem (open)

**Reproduced.** Every calibrated-rate run in this cohort lost slots. Each loss
is a `SENSOR_TIMESTAMP` step of exactly two (rarely three) frame periods
between results with consecutive frame numbers; encoder PTS gaps match one for
one; reported AE range stays `[100,100]` and `SENSOR_FRAME_DURATION` stays
10,000,000 ns; there are no capture failures and no buffer-loss callbacks.

Matched 58 s runs, 1280x720, same phone state:

| Run | Variable changed | Intervals | Missing | Conclusion |
| --- | --- | ---: | ---: | --- |
| 02 | baseline: preview + encoder, result callback kept | 5,778 | 11 | reproduced |
| 03 | result callback detached after 3 s (product default) | 6,002 (encoder) | 9 | not callback load |
| 04 | PRIVATE `ImageReader` only: no preview, no encoder | 5,781 | 7 | not codec backpressure, not preview coupling |
| 05 | **public fixed `[120,120]`**, no vendor override | 6,943 | **0** | advertised mode is clean in the same state |
| 06 | override 10,002,604 ns (mid-line) instead of 10,005,157 | 5,768 | 14 | not a line-quantization boundary effect |
| 07 | 96 FPS | 5,542 | 15 | all calibrated rates affected |
| 08 | 64 FPS | 3,701 | 4 | all calibrated rates affected |
| 09 / 10 | 1 / 4 busy-spin threads in the app | 5,771 / 5,780 | 9 / 10 | not app-visible CPU idle latency |
| 12 | AF, AWB, video stabilization, OIS, face detect, edge, NR all off | 5,774 | 14 | not 3A / stabilization |
| 13 | AE lock + antibanding off | 5,772 | 17 | not AE or flicker handling |
| 14 | framework told AC is connected (`dumpsys battery set ac 1`, reset afterwards; physical power unchanged) | 5,766 | 16 | not a framework charging policy |
| 15 | AE compensation at minimum (5 ms exposure) | 5,775 | 14 | not low-light exposure pressure |
| 16 | manual exposure 4 ms, ISO 200 | 5,770 | 20 | not AE at all |

**Where it happens.** In a full system logcat (`11_full_logcat_gap_hunt.txt`)
the camera HAL's stabilization module logs
`IS1028 ... Frame drop was detected. (# of missing frames, current frame SOF,
previous frame SOF)` at the gaps, often 25–45 ms after `OIS missing samples`
errors. The start-of-frame itself is missing, so the loss is inside the vendor
HAL or kernel, below CameraService. Nothing in the app process can restore it;
in particular a JNI consumer or JNI "hook" cannot.

**Timing structure.** Using the wall-clock time of 167 gap lines across 14
runs, the gaps lie on a lattice of period 1280.0 ms (mean resultant length
0.95; 1000, 1024, 1250 and 1300 ms all score below 0.12), in two phases about
100 ms apart, and the phase is preserved across separate app and camera
launches. The lattice is time-based at 100, 96 and 64 FPS alike. A
free-running 1.28 s process outside the camera session is therefore the clock;
the camera is the victim. The default cellular idle-mode paging cycle is
1.28 s, which makes modem paging the leading suspect, but the coupling
mechanism is unproven.

**What is not established.**

- *Power source.* The handoff recorded AC runs as gap-free and the first
  battery run as gappy, but the earlier records are ambiguous about which
  clean runs were really on AC, the build changed in between, and no real
  charger run exists in this cohort. Power source is untested, not confirmed.
- *Why 120 is immune.* The public 120 run differs from the calibrated path in
  sensor mode, request batch size, session range, and the override at once.
- *SoC-level power states.* The busy-spin test only excludes app-visible CPU
  idle.

**Disposition.** Temporal qualification of every calibrated rate is **open**.
The qualification store records these modes as `SMOKE_WORKING` with the loss
noted, never as `TEMPORALLY_QUALIFIED`, and the UI shows `LOST n` next to the
guarantee class. Next experiments are listed in `docs/history/codex-handoff.md`.

Two further matched runs: a request batch of 2 at 100 FPS still lost 18 of
5,769 slots (batch size alone does not confer immunity), and an otherwise
identical 100 FPS run lost only 1 of 5,789. **Loss is intermittent on a scale
of minutes**: in the cohorts below, seven consecutive ~21 s runs and one
105 s run were completely clean while runs minutes earlier and later lost
5–20 slots per minute. A single clean run therefore proves little, and an
earlier "gap-free" cohort may simply have been a quiet period.

## Cadence matrix (lab `qualcomm_hidden`, camera 2, 1280x720, battery, 38–41 °C, thermal status 2)

`tools\lab-qualification.ps1 -Phase cadence-short` and `-Phase cadence-long`
(randomized order: 90, 120, 64, 110, 100). Every run: zero capture failures,
zero buffer-loss callbacks, zero codec errors, zero non-monotonic timestamps.
"Slot FPS" is the cadence of the slot clock (delivered plus inferred-missing
slots); it shows the cadence is exact even when individual slots are lost.

| Requested | Effective | Slot FPS (measured) | Reported AE range | `SENSOR_FRAME_DURATION` | Intervals | Missing sensor / encoder | AVC level | Verdict |
| ---: | ---: | ---: | --- | ---: | ---: | --- | --- | --- |
| 64 | 64.000 | 64.0000 | [64, 64] | 15,625,000 | 10,416 | 9 / 9 | 4 | temporal loss |
| 64 (short) | | 64.0000 | [64, 64] | 15,625,000 | 1,336 | 1 / 1 | 4 | temporal loss |
| 75 (short) | 75.000 | 75.0000 | [75, 75] | 13,333,333 | 1,561 | 5 / 5 | 4.2 | temporal loss |
| 80 (short) | 80.000 | 80.0000 | [80, 80] | 12,500,000 | 1,668 | 2 / 2 | 4.2 | temporal loss |
| 90 | 90.014 | 90.0141 | [90, 90] | 11,109,375 | 10,502 | 19 / 19 | 4.2 | temporal loss |
| 90 (short) | | 90.0141 | [90, 90] | 11,109,375 | 1,876 | 4 / 4 | 4.2 | temporal loss |
| 96 (short) | 96.000 | 96.0000 | [96, 96] | 10,416,666 | 2,000 | 5 / 5 | 4.2 | temporal loss |
| 100 | 100.000 | 100.0000 | [100, 100] | 10,000,000 | 10,488 | **0 / 0** | 4.2 | clean run (see note) |
| 100 (short) | | 100.0000 | [100, 100] | 10,000,000 | 2,077 | 11 / 11 | 4.2 | temporal loss |
| 110 | 110.029 | 110.0287 | [110, 110] | 9,088,541 | 10,549 | 2 / 2 | 4.2 | temporal loss |
| 110 (short) | | 110.0287 | [110, 110] | 9,088,541 | 2,298 | 0 / 0 | 4.2 | smoke-working |
| 120 | 120.000 | 120.0000 | [120, 120] | 8,333,333 | 10,543 | **0 / 0** | 4.2 | temporally qualified |
| 120 (short) | | 120.0000 | [120, 120] | 8,333,333 | 2,505 | 0 / 0 | 4.2 | smoke-working |

Every requested rate produced exactly its expected slot cadence, reported AE
range, and frame duration, including the line-quantized 90.0141 and 110.0287.
What fails is completeness, not rate.

Note on the clean 100 FPS long run: at the time, the store marked
1280x720/100 `TEMPORALLY_QUALIFIED` from that one run. That was the store
being too generous for an intermittent fault. It now requires three
consecutive clean long runs once loss has ever been observed for a mode, so
the calibrated rates remain `SMOKE_WORKING` and only public 120 is qualified.

## Resolution matrix (100 FPS unless stated, direct path)

| Source | Intervals | Missing sensor / encoder | Bit rate | AVC level | Process PSS | Verdict |
| --- | ---: | --- | ---: | --- | ---: | --- |
| 640x480 | 2,089 | 0 / 0 | 8 Mb/s | 3.2 | 161 MB | smoke-working |
| 720x480 | 2,089 | 0 / 0 | 8 Mb/s | 3.2 | 162 MB | smoke-working |
| 1280x720 | 2,089 | 0 / 0 | 8 Mb/s | 4.2 | 171 MB | smoke-working |
| 1920x1080 | 2,089 | 0 / 0 | 17 Mb/s | 5.1 | 182 MB | smoke-working |
| 2580x1080 | 2,090 | 0 / 0 | 23 Mb/s | 5.2 | 195 MB | smoke-working |
| 3840x1608 | 2,008 | **78 / 77** | 51 Mb/s | 6 | 201 MB | temporal loss (different pattern, see below) |
| 3840x2160 | 2,088 | 0 / 0 | 69 Mb/s | 6 | 234 MB | smoke-working |
| 1920x1080 @ 96 | 2,005 | 0 / 0 | 17 Mb/s | 5.1 | 179 MB | smoke-working |
| 1920x1080 @ 120 | 2,503 | 0 / 0 | 21 Mb/s | 5.1 | 170 MB | smoke-working |
| 1920x1080, 105 s | 10,464 | 25 / 25 | 17 Mb/s | 5.1 | 186 MB | temporal loss |
| 3840x2160, 105 s | 10,452 | 37 / 37 | 69 Mb/s | 6 | 251 MB | temporal loss |

All seven source sizes configure, run at exact 100.000 FPS slot cadence, and
negotiate an encoder level. Bit rate scales with pixel rate from the 8 Mb/s
floor to 69 Mb/s at 4K.

4K/100 with a recorded take (during the 105 s run): MP4 container 3840x2160,
rotation 90, 1,990 samples over 19.98 s, first sample a key frame at PTS 0,
8 PTS gaps (the HAL skips above), finalized and readable; a photo taken while
recording saved at 2160x3840. The phone sustained 4K/100 for 105 s at
40.5 °C, thermal status 2, without capture or codec errors.

3840x1608 lost slots roughly every 250 ms in bursts, which is not the 1.28 s
lattice pattern. The earlier record lists this size as clean. Repeat results
are in "Second batch" below.

## GPU transform cost (100 FPS, 30 s each, battery, ~40 °C, thermal status 2)

| Source → output | Frame time mean / max | `glFinish` mean / max | Sensor→GPU latency mean | GPU-only drops | Process PSS | Battery current (device units) |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| 1280x720 → 1280x800 | 2.19 / 22.4 ms | 1.09 / 2.00 ms | 50.9 ms | 0 | 203 MB | 543 |
| 1920x1080 → 1280x800 | 2.22 / 25.0 ms | 0.97 / 1.42 ms | 50.7 ms | 0 | 216 MB | 550 |
| 1920x1080 → 1080x1920 (rotated 90°) | 2.41 / 27.1 ms | 1.23 / 1.69 ms | 51.0 ms | 0 | 229 MB | 574 |
| 1920x1080 → 1920x1080 (forced GPU) | 2.37 / 27.5 ms | 1.30 / 1.83 ms | 51.0 ms | 1 | 230 MB | 569 |
| 3840x2160 → 1920x1080 | 1.97 / 28.4 ms | 1.42 / 1.88 ms | 55.1 ms | 2 | 271 MB | 669 |
| 3840x2160 → 3840x2160 (forced GPU) | 3.35 / 28.5 ms | 2.64 / 5.30 ms | 57.0 ms | 1 | 311 MB | 753 |

- "Frame time" is wall time on the GPU thread from `updateTexImage` to the end
  of the frame, including the encoder and (every fourth frame) preview swaps.
  The mean is 20–34% of the 10 ms budget; the maxima are isolated (4–11
  frames of ~3,000 exceeded 10 ms).
- "GPU-only drops" are slots the sensor delivered but the GPU stage did not
  consume (the one-slot asynchronous queue replaced the frame). It was 0–2 per
  3,000 frames, on top of the HAL's own skips.
- Direct-path runs in the same state draw 444–601 in the same battery-current
  units and use 130–250 MB, so the GPU stage costs roughly 20–25% more current
  at 1080p and about 35 MB more memory. Battery temperature rose from 39.0 to
  40.4 °C across the seven GPU runs.
- The 1080x1920 take: container 1080x1920, rotation 0 (pixels already
  upright), 994 samples, key frame at PTS 0. The forced-GPU 4K take: container
  3840x2160, rotation 90, 992 samples.

**Boundary: the GPU path at public fixed 120 FPS delivers 60 FPS on this
HAL.** With a single preview-class stream and a fixed `[120,120]` range the
framework generates a batch of four requests and the HAL returns results,
buffers, and encoder frames at exactly 60.000 FPS (every interval 16.67 ms)
while still reporting `SENSOR_FRAME_DURATION` 8,333,333 ns. The direct path at
120 is unaffected. The app shows the measured 60 FPS, counts the missing
slots, and raises a "Cadence mismatch" status; it does not claim 120. On the
calibrated rates the request batch is one and the GPU path receives every
frame. Getting full-rate GPU processing on batched modes needs an
encoder-class input (a PRIVATE `ImageReader` whose buffers are imported into
EGL through the retained JNI/`AHardwareBuffer` path), which is future work.

## Second batch: Play backend, regressions, switching, lifecycle

### Warm cohort (battery, 40.6–40.9 °C, thermal status 2), 1280x720, ≥ 10,000 intervals

| Requested | Intervals | Missing sensor / encoder | Verdict |
| ---: | ---: | --- | --- |
| 64 | 10,417 | 7 / 7 | temporal loss |
| 90 | 10,497 | 24 / 24 | temporal loss |
| 100 | 10,463 | 26 / 26 | temporal loss |
| 110 | 10,511 | 40 / 40 | temporal loss |
| 120 | 10,545 | 0 / 0 | clean |

Together with the first long cohort this gives two randomized long passes of
the core set. Loss on the calibrated rates ranged from 0 to 40 slots per
~10,500 (0–0.4%); public 120 was clean in both lab passes. The two passes were
at 40.2–40.6 °C and 40.6–40.9 °C, so they do not separate "cool" from "warm";
the only cool data are the 30–32 °C runs 01–05, which show the same behaviour.

### Play artifact (`public_camera2`)

Catalog exported with `--ez dump_catalog true`: 38 legal modes on four
back-facing cameras, all `sensorOrientation=90`.

| Camera | Physical IDs | 120 FPS sources | 240 FPS sources |
| --- | --- | --- | --- |
| 0 (logical) | 2, 3, 4 | 3840x2160, 3840x1608, 2580x1080, 1920x1080, 1280x720, 720x480, 640x480 | 1920x1080, 1280x720, 720x480, 640x480 |
| 2 | – | same seven | same four |
| 3 | – | 1920x1080, 1280x720, 720x480, 640x480 | same four |
| 4 | – | same four | same four |

AVC encoders: `c2.qti.avc.encoder` and `OMX.qcom.video.encoder.avc`
(128–8192 px, 2x2 alignment, up to 220 Mb/s) plus software encoders limited
to 2048 px.

| Test | Result |
| --- | --- |
| Default launch, no stored observations | Chose logical camera 0, 1280x720/120 (camera 0 and 2 advertise the same number of modes; the ID only breaks the tie). Session configured; **no capture result within 3,000 ms** → stored `FAILED_TRANSIENT` with the reason. This reproduces the earlier camera-0 observation on a freshly started camera stack. |
| Side effect of that failure | Closing camera 0 blocks inside the camera service. With the build used for this row the close ran on the UI thread and the app froze; subsequent launches hung in `openCamera` and in `CameraManager` queries. `cameraserver` and the camera provider restarted on their own about 70 s later. Open and close now run on a control thread (results under "Final tests"). |
| Next default launch | Chose camera 2, 1280x720/120 directly (camera 0 carries a failure); 1,191 intervals at exactly 120.000, zero missing. Metadata was not trusted a second time. |
| `--ei high_speed_fps 100` | Logged "100 FPS is not legal on camera 2; using 120" and ran 120. The Play build never runs an unadvertised cadence. |
| `--es capture_backend qualcomm_hidden` | "This build only contains public_camera2; "qualcomm_hidden" is not available"; no crash. |
| Camera 2, 1280x720/120, 90 s with a 10 s take and a photo | 10,783 intervals, **2 missing** (one 25 ms interval, 1.08 s after the photo). MP4: 1280x720, rotation 90, 1,198 samples, key frame at PTS 0, the same single gap. Photo 720x1280. So public 120 is not perfectly immune either: one event in about 38,800 intervals across four long 120 FPS runs. |

### Lab regressions and diagnostics

| Test | Result |
| --- | --- |
| P1 `qualcomm_session_exact`, 100 FPS | Capture failures, no result within 3 s → `FAILED_TRANSIENT`; UI alive. Still a failure. |
| P2 `qualcomm_vendor_only`, 100 FPS | Same. Still a failure. |
| Regular-session timing diagnostic (`--ei high_speed_fps 0`) | 60.011 FPS, frame duration 16,666,666 ns: the ordinary session ignores a 10 ms frame-duration request. |
| Qualcomm regular-session diagnostic (`--ez regular_vendor_path true`) | 29.7 FPS with reported range `[100,100]`: still not a product path. |
| JNI `AImageReader` sink (`--ez native_reader true`) | 688 intervals at 100.000, zero missing in 7 s. |
| 3840x1608/100, repeated twice | 108 of 1,981 and 101 of 1,987 slots missing (about 5%), at 40.6 °C and thermal status 2. Reproducible in this state, and a different pattern from the 1.28 s lattice. This size is **not** currently sustainable at 100 FPS; the earlier clean result was not reproduced. 3840x2160 did not show this. |

### Runtime switching, selector lock, lifecycle

One process, re-selected with successive `am start` extras (the same code path
as the on-screen selectors):

| Step | Observed |
| --- | --- |
| 100 @ 1280x720 → 96 @ 1920x1080 → 120 @ 1280x720 | Each switch: camera closed, `Release order: recorder -> preview-surface`, reopened about 60 ms later. |
| → 100 @ 1920x1080 with 1280x800 GPU output | `GPU transform pipeline ready`; then back to direct with `Release order: gpu-pipeline -> recorder`. |
| → 100 @ 1280x720 with an automatic photo and a 4 s take | Photo saved; MP4 1280x720, rotation 90, 399 samples, key frame at PTS 0, zero PTS gaps. |
| New extras sent during the take | `Ignoring new launch extras while recording`; the take finished normally. |
| HOME then relaunch, twice | Camera closed and resources released on each stop; reopened on each start; no errors. |

Overlay fit, measured numerically from the laid-out views in each rotation
(safe area = root minus system-bar and cut-out insets):

| Display | Root | Status panel | Control panel | Inside safe area | Overlap |
| ---: | --- | --- | --- | :---: | :---: |
| 0 | 1272x2772 | [28,169]–[862,561] | [69,2128]–[1203,2688] | yes | no |
| 90 | 2772x1272 | [169,169]–[1003,561] | [889,628]–[2023,1188] | yes | no |
| 180 | 1272x2772 | [28,169]–[862,561] | [69,1987]–[1203,2547] | yes | no |
| 270 | 2772x1272 | [28,169]–[862,561] | [748,628]–[1882,1188] | yes | no |

### Photo during capture

Direct-path photos read the preview texture on the UI thread and do not touch
the camera-to-encoder path: across 31 automated direct-path photos, one
encoder gap fell within 120 ms after a photo, which is the chance rate.

GPU-path photos originally **did** cost a frame: in 5 of 13 cases (4 of 4 at
2580x1080) an encoder gap followed about 40 ms after the photo, because the
10–33 MB pixel copy ran on the GPU thread. The copy now runs on a worker while
the pixel buffer stays mapped. Results after the change are under "Final
tests".

## Final tests (last build)

### GPU-path photo after moving the pixel copy off the GPU thread

| Source → output | Photo | Encoder gap within 200 ms after the photo | GPU-only drops in the run |
| --- | --- | --- | ---: |
| 2580x1080 → 2580x1080 (forced GPU), run 1 | 1080x2580 | none | 0 |
| same, run 2 | 1080x2580 | at +44 ms | 1 |
| same, run 3 | 1080x2580 | at +61 ms | 2 |
| same, run 4 | 1080x2580 | at +48 ms | 1 |
| 3840x2160 → 3840x2160 (forced GPU), run 1 | 2160x3840 | none | 1 |
| same, run 2 | 2160x3840 | none | 0 |
| 1920x1080 → 1280x800 | 800x1280 | none | 0 |

The change did not remove the cost at 2580x1080: three of four photos were
still followed by one lost slot. The remaining stall is in the capture frame
itself (the extra off-screen render and the pixel-pack readback), and it is
size-dependent rather than simply proportional to area. **Open:** a GPU-path
photo can cost one frame at some output sizes. Direct-path photos do not.

### Observation store behaviour

After clearing the lab store: a 120 FPS run of 10,543 intervals with zero loss
was stored `TEMPORALLY_QUALIFIED`; a 60 s 100 FPS run that lost 17 of 5,971
slots was stored `SMOKE_WORKING` with the loss and its time; a GPU-path run at
120 (which this HAL delivers at 60) reported `gpu-path-loss-not-stored` and
left the camera mode's record untouched.

### Camera-0 failure, automatic fallback, and recovery (Play, fresh store)

With open and close on the control thread and reopening driven by
`CameraManager.AvailabilityCallback`:

| Time | Event |
| --- | --- |
| 23:24:42.9 | Default selection: logical camera 0, 1280x720/120; opened and configured. |
| 23:24:46.0 | No capture result within 3,000 ms → stored `FAILED_TRANSIENT`. |
| 23:24:46.0 | `Falling back (1/2) to camera 2, 120 FPS, 1280×720`. |
| 23:24:51.0 | Close watchdog: camera 0 had not closed after 5,000 ms; local cleanup forced. The UI thread was never blocked. |
| 23:25:51.3 | Camera stack restarted by the system; the abandoned camera-0 close returned and was ignored; the queued open of camera 2 failed with `CAMERA_DISCONNECTED`. |
| 23:25:56.7 | `Camera 2 is available again; reopening` → opened. |
| 23:25:57.1 | First result; one second later stored `SMOKE_WORKING`; 95 consecutive one-second encoder windows at 120.000 FPS, zero gaps, until the run ended. |

The next launch read both observations and opened camera 2 directly (943
intervals at 120.000, zero missing). The failed mode was never retried
automatically. Each camera-0 attempt leaves the phone's camera service stuck
for about 65–70 s until the system restarts it; that is HAL behaviour and
affects every camera client on the phone for that minute.

A final lab sanity run on the last build (default launch, photo, 5 s take):
1280x720/100 opened as `qualcomm_hidden`, photo 720x1280, MP4 1280x720 with
rotation 90 starting at a key frame at PTS 0, and 2 of 1,186 slots lost (the
open HAL problem).

## Device state at the end of the pass

OnePlus CPH2749 (`OP611FL1`), wireless ADB:

- Installed, final build of 2026-11-16 23:24: `com.sam6fa50.protocam`
  (`play`, 1.0) and `com.sam6fa50.protocam.lab` (`lab`, 1.0-lab). Both
  force-stopped.
- `stay_on_while_plugged_in=0`, `accelerometer_rotation=1`, `user_rotation=1`
  — all as found. Battery state override (`dumpsys battery set`) was reset
  after its one use. Battery 58%, 38.5 °C, not charging.
- Lab observation store: 1280x720/120 temporally qualified; calibrated modes
  smoke-working with recorded loss. Play store: camera 0 1280x720/120
  `FAILED_TRANSIENT` (expires 10 minutes after the observation), camera 2
  1280x720/120 smoke-working.
- Test media created by this pass (file names timestamped 2026-11-16 21:14
  or later): 70 takes (461 MB) in `Movies/ProtoCam` and 82 photos in
  `Pictures/ProtoCam`. They were left in place, alongside 3 takes and 1 photo
  from earlier work.

Pixel 8: not connected; neither artifact is installed on it.

Host: `test-logs\` holds 130+ run logs, the orientation matrices
(`orient_matrix.csv`, `orient_direct_matrix.csv`), the full logcat used for
the gap hunt, and two portrait screen captures taken before the user asked
for no further captures.

## Gap burst structure (offline re-analysis, 2026-11-17)

`tools\gap-bursts.py` re-reads every run log in `test-logs\` and uses the
sensor-clock `sinceFirstMs` of each `Sensor timestamp gap` line, which is more
precise than logcat wall time. It excludes 3840x1608 (a different loss
pattern) and the GPU-path 120 FPS runs (systematic 60 FPS delivery). The
1.28 s lattice reported above has a second level:

- Within one run the gaps form **bursts**: usually 2–5 missing slots spread
  over about 2.4–3.6 s. Inside a burst consecutive gaps are about 1.2 s apart
  (160 of 246 intra-burst spacings fall between 1,050 and 1,350 ms), often as a
  doublet about 100 ms apart (63 spacings in the 100 ms bin).
- **Burst onsets repeat at 9 × 1,280 ms = 11.52 s.** Of 102 onset-to-onset
  spacings, 56 fall within 9.00 ± 0.04 lattice periods. Most others are 8.1,
  9.9, 10.0, 17–18 (one burst skipped), or fall in the irregular minutes at
  the start of warm runs. Pooled over runs, the mean resultant length at
  11.52 s is 0.78, against 0.42 at 10.24 s and 0.51 at 12.8 s.
- The super-period is the same at 64, 90, 100, and 110 FPS (for example
  110 FPS: 11,533 / 11,497 / 11,524 / 11,497 ms; 100 FPS at 3840x2160:
  11,520 / 11,510 / 11,509 ms). It is therefore set by absolute time, not by
  the camera's frame grid. At 64 FPS only one slot per burst is usually lost.

**What this means.** A free-running external schedule with a 1.28 s period,
active for about three of every nine periods, makes the camera drop the frame
whose start-of-frame lands in its window. 1.28 s is the common LTE/NR idle
paging cycle. In the 3GPP idle-mode measurement table (TS 36.133 Table
4.2.2.3-1) a 1.28 s measurement period together with an 11.52 s detection
period is the row for a 0.32 s DRX cycle, not for 1.28 s DRX. Those values are
upper bounds a modem must meet, not the schedule it actually runs. The
structure is therefore consistent with modem cell measurement but does not
identify it.

Wi-Fi is an equally live suspect: every run used wireless ADB with logcat
streaming, and the ~100 ms doublet is close to the 102.4 ms Wi-Fi beacon
interval. The radio A/B/A experiment now needs four cells: baseline;
cellular off with Wi-Fi on; Wi-Fi off over USB ADB with cellular on; both off.

**Consequences.**

- Choosing a session start phase cannot avoid the bursts (handoff idea 5):
  the burst windows are fixed in absolute time and drift across the frame
  grid at every rate.
- The 11.52 s structure explains the "bursts separated by quiet minutes"
  seen in some cohorts only partly. Those quiet minutes are runs in which no
  frame boundary fell in the window, or periods in which the external
  schedule was inactive (for example connected-mode radio periods).

## Power-source A/B over USB ADB (2026-11-17)

All runs: lab `qualcomm_hidden`, camera 2, 1280x720/100, USB ADB (no wireless
ADB, so no Wi-Fi log traffic), Wi-Fi/Bluetooth/cellular all on, 37–39 °C,
thermal status 1 throughout.

| Run | Power | Intervals | Missing |
| --- | --- | ---: | ---: |
| `radio_1_baseline_usb` | USB | 6,490 | 0 |
| `radio_1b_baseline_usb` | USB | 6,488 | 0 |
| `radio_1c_baseline_usb` | USB | 6,489 | 0 |
| `power_1_unplug_ab`, 0–42 s | USB | 4,207 | 0 |
| `power_1_unplug_ab`, ~45–150 s | battery (cable out) | ~11,000 | 0 |
| `power_1_unplug_ab`, 150–292 s | battery | ~14,100 | 40 |
| `power_1_unplug_ab`, 292–302 s | USB again | 1,006 | 0 (one gap at 302.9 s) |

During the unplugged part ADB was disconnected and the app logged to the
phone's own buffer; `tools\power-segments.py` splits the run using the
`power=` field of the 10 s `QUAL kind=progress` lines.

The first sequence looked like "external power suppresses the loss". **The
second sequence refutes that:**

| `power_2_wall_charger` (17:42:03–17:49:04) | Power | Intervals | Missing |
| --- | --- | ---: | ---: |
| 0–91 s | PC USB | 9,022 | 18 |
| 101–221 s | wall charger (`power=ac`) | 12,081 | 0 |
| 221–272 s | wall charger | 5,018 | 13 |
| 272–322 s | PC USB | 5,013 | 15 |
| 322–423 s | PC USB | 10,061 | 0 |

**Conclusion: the power source is not the switch.** Loss comes in
**episodes**, independent of what is plugged in. Clustering every gap of both
sequences by wall-clock time:

| Episode | Duration | Missing | Power at the time |
| --- | ---: | ---: | --- |
| none, 17:26:56–17:33:58 | (≈7 min clean) | 0 | USB, then battery |
| 17:33:58–17:36:25 | 147 s | 40 | battery, then USB for its last ~10 s |
| (not running 17:36–17:42) | | | |
| 17:42:06–17:43:42 | 96 s | 20 | USB, then wall charger for its last ~9 s |
| none, 17:43:42–17:45:49 | (≈2 min clean) | 0 | wall charger |
| 17:45:49–17:47:21 | 92 s | 25 | wall charger, then USB for its last ~45 s |
| none, 17:47:21–17:49:04 | (≈2 min clean) | 0 | USB |

- Episode starts and ends do not coincide with plug changes. The first
  sequence's "onset 110 s after unplugging" was a coincidence.
- Inside an episode the structure is the one described under "Gap burst
  structure": bursts on the 1.28 s lattice, onsets 8 or 9 periods apart
  (10.24 / 11.52 s), 2–6 missing slots per 10 s.
- Temperature (36–38 °C), thermal status 1, and power-save mode were steady.
  Wi-Fi log traffic was absent throughout (USB ADB).
- The earlier "USB/AC clean, battery lossy" observations in this project's
  history are explained by episodes as well: a clean run only means no episode
  fell inside it.

**Interpretation.** An external process with a 1.28 s period that turns on
for one to a few minutes at a time and then goes quiet. A cellular modem
moving between idle-mode paging/measurement (lossy) and other states (clean)
fits this, but this is still inference. The decisive test is airplane mode,
and given the episode lengths each cell must last at least about 7 minutes.

Practical consequence: no power arrangement makes calibrated rates reliable.
Expect episodes of loss at any time.

## Airplane-mode A/B (2026-11-17, USB ADB, PC USB power)

Lab `qualcomm_hidden`, camera 2, 1280x720/100, 7-minute cells
(`qualify_seconds 420`). The cell script refuses to launch unless
`airplane_mode_on` reads the expected value.

| Cell | Radios | Time | Intervals | Missing | Lossy 10 s windows |
| --- | --- | --- | ---: | ---: | ---: |
| `air_A_radios_on` | cellular, Wi-Fi, BT on | 17:52:59–18:00:11 | 42,154 | 106 | 40 of 43 |
| `air_B_airplane_wifi_on` | airplane mode, Wi-Fi on (`wifi_on=2`), BT off | 18:05:20–18:12:31 | 42,253 | **0** | 0 of 43 |

Cell B's sensor deltas were 9,999,948–10,000,052 ns throughout. Cell B ran
slightly cooler (35.4 °C, thermal status 0; cell A thermal status 1).
`air_0_partial_airplane_then_on` (an aborted ~50 s start) had one isolated gap
at 17:51:55, probably still in airplane mode; the exact switch-off time is
unknown.

| `air_C_radios_on_again` | airplane mode off, Wi-Fi on, BT off | 18:13:56–18:21:08 | 42,227 | 33 | 9 of 43 |

**Cell C.** All 33 losses fell in the first 82 s after the cellular radio came
back (18:13:59–18:15:21), at an exact **2,560 ms** spacing (590, 3150, 5710,
8270 … 82510 ms, one 800 ms exception). The remaining 5.7 minutes were clean.
2.56 s is a standard LTE/NR paging DRX cycle (256 radio frames), as 1.28 s is
(128 frames). The camera's loss period changed when the modem's schedule
changed.

**Conclusion.** The cellular modem's activity schedule is what drops sensor
frames on the calibrated (vendor-override) rates:

- Cellular off, Wi-Fi on: zero loss in 42,253 intervals, against 106 in the
  matched cell just before.
- Cellular back on: loss reappeared at once, on a different exact period that
  is itself a standard paging cycle, then stopped. That matches the episodic
  behaviour seen all day.
- Bluetooth is not required (cell C had it off and was lossy). Wi-Fi alone is
  not sufficient (cell B had it on and was clean). Power source does not
  matter ("Power-source A/B" above).

The coupling path (shared supply transient, bus/interconnect arbitration,
interrupt latency in the camera subsystem, or RF pickup on the sensor link)
is inside the SoC/board and cannot be identified or fixed from an app.
Advertised 120 FPS, whose sensor mode the vendor tuned, mostly rides through
it (1 interval in ~38,800).

**Working hypothesis (not yet proven): a coupling inside the Qualcomm
platform.** The application processor, camera subsystem, cellular modem, and
power management on this phone are all one vendor's Snapdragon platform,
sharing power rails, clocks, the on-chip interconnect/DDR, and interrupt
paths. The leading explanation: each modem wake-up for paging and measurement
disturbs one of these shared resources. The vendor-tuned advertised modes
have enough timing margin to ride it out; the calibrated, untuned override
modes do not, so a start-of-frame is lost. The paging-like periods (1.28 s
and 2.56 s) suggest receive-only idle wake-ups, not transmission, which
argues against RF interference from the transmitter. But board-level RF
pickup, and camera-HAL software latency on shared CPUs, are not yet excluded.
Tests that would separate these are listed in `docs/history/codex-handoff.md`.

**What this means for users of the lab build.** For gap-free calibrated
capture, enable airplane mode (Wi-Fi may stay on). Otherwise expect episodic
loss of up to about 0.25%, which the app reports as `LOST n`.

## Recorder findings from beacon-LED detection (2026-11-18)

The beacon-detection pipeline (offline, PC GPU) lives in its own project,
`%USERPROFILE%\projects\dbvf_beacon_detect`, which has the full results
(`FINDINGS.md`). It found a 1 Hz red LED at about 37 ft in a hand-swayed
1280x720 at 100 FPS lab clip. These are the points that concern ProtoCam's
recorder:

- **Frame timing is genuine.** Container PTS = sensor timestamp. 747 frames
  over 7.4601 s; 739 of 746 intervals are exactly 10.000 ms, the rest within
  0.1 ms. No gaps, no duplicates.
- **`KEY_I_FRAME_INTERVAL = 1`** puts a keyframe every 100 frames, the same
  rate as a 1 Hz beacon. It caused spurious 1-5 Hz detections until it was
  regressed out.
- **An 8 Mbps bitrate erases faint point sources.** In an offline sweep
  (synthetic LEDs injected into the real clip, re-encoded on PC with x264
  and NVENC as stand-ins for the Qualcomm encoder), a 12 DN LED kept 6-25%
  of its luma step at 8 Mbps, about 50-60% at 20 Mbps, and about 70-75% at
  50 Mbps (the best case is 80%).
  - All-intra at 50 Mbps kept only 12%.
  - Red chroma survives at only 0-2% at 4:2:0, so the red LED was recorded
    as gray.

**New lab tooling: encoder overrides.** These are launch extras parsed by
`EncoderSettings`. They use only the public MediaCodec API, the Play audit
passes, and the defaults are unchanged.

| Extra | Values |
| --- | --- |
| `encoder_codec` | `avc` or `hevc` |
| `encoder_bitrate_mbps` | float, 1-400 |
| `encoder_gop_frames` | N frames; `0` = all-intra; `-1` = keyframe only at the start of each take |
| `encoder_profile` | `baseline`, `main` or `high` |
| `encoder_rate_mode` | `cbr` or `vbr` |

The overrides show in every mode tag (`encoder={...}`), in the "Encoder
negotiated" log line, and as a file-name suffix such as `_enc-50M-gopfirst`.
Example:

```powershell
powershell -ExecutionPolicy Bypass -File tools\run-capture.ps1 -Name led_50M_gopfirst -Flavor lab -Seconds 20 `
  -Extras '--es camera_id 2 --ei high_speed_fps 100 --ei auto_record_seconds 12 --ef encoder_bitrate_mbps 50 --ei encoder_gop_frames -1'
```

Still to do on the phone: confirm the sweep's trend with the Qualcomm encoder
(the bitrate it actually accepts at 720p100, and whether it holds 100 FPS at
50-100 Mbps).

## CV capture preset, first device take (2026-11-19)

Run `test-logs/p01_cv.log`: lab `qualcomm_hidden`, camera 2, 1280x720 source
to 1280x800 output (GPU path), 100 FPS, `--es capture_preset cv`, 60 s
automated take. Indoors, USB power, thermal status 0. **Airplane mode was
off.**

**Measured, from the ISP audit (6,149 frames):**

| Control | Requested | Reported | Honoured |
| --- | --- | --- | --- |
| Noise reduction | OFF | 0 (OFF) in 6,149 of 6,149 | yes |
| Edge | OFF | 0 (OFF) in 6,149 | yes |
| Video stabilization | OFF | 0 (OFF) in 6,149 | yes |
| Optical stabilization | OFF (advertised) | 1 (ON) in 6,149 | **no** |
| Tone map | sRGB preset | 1 (FAST) in 6,149; the preset curve is not offered (modes 0, 1, 2) | **not applied** |
| AE lock | on after 3 s | true from frame 291 onward (5,859 frames) | yes |
| AWB lock | on after 3 s | false in 6,149 | **no** (or not reported) |
| AF | off at converged 0.151 D | AF mode 0 (OFF) from frame 291 | yes |
| Exposure while held | constant | 8.000 ms, ISO 6400, 0.151 D throughout | yes (`heldConstant=true`) |

Exposure was already pinned at 8 ms before the lock, and AE moved only ISO,
which sat at its 6400 maximum in this dim room.

**Encoder:**
- Configured with 61.44 Mbps CBR, AVC High (profile 8), keyframe interval
  -1, and QP max 22 for I and P frames. The codec reported 61.44 Mbps as
  negotiated.
- The take came to 5,983 samples and 404.8 MB in 59.99 s: **54.0 Mbps
  measured, ratio 0.879**. That is 12% under, outside the handoff's 10%.
  CBR undershoots on this content; the QP cap can only push the bitrate up.
- `keyFrames=1 at [0]`; the MP4 check also found `syncSamples=1`, and the
  take started on a keyframe at PTS 0.
- About 6.7 MB per second of video, so a 7-minute take is about 2.8 GB.

**Loss:**
- 16 missing slots in the take (19 over the 70 s session).
- Every one was a sensor-side skip: the gap lies between consecutive frame
  numbers, and `gpuOnlyDrops=0`. They fall on the known 1.28 s lattice
  (8.54 s, 9.82 s; 20.06 s, 21.34 s, …), which is the cellular-modem
  signature with airplane mode off.
- The GPU stage dropped nothing. It had 12 frames over the 10 ms budget
  (maximum 28.4 ms), and the queue absorbed them.

**Logging gap:**
- The `Encoder negotiated`, `Video encoder output format` and first-result
  lines are missing from the dump, though the code ran (the negotiated
  bitrate reached the `Take encoded` line).
- Assumed cause: logd dropped them at startup. Not investigated.

**Fix after this run:** the sRGB tone curve now falls back to
`TONEMAP_MODE_CONTRAST_CURVE` with a 64-point sampled sRGB curve, within
0.5 DN of the formula (unit test). Not yet run on the phone.

**Still to measure:**
- a take with airplane mode on, to check `LOST 0` and that the contrast
  curve is honoured;
- whether OIS and AWB can be held another way, for example manual white
  balance from the converged colour-correction gains.

### Rerun in airplane mode, with the sampled sRGB curve (2026-11-19)

Run `test-logs/p01_cv_b.log`: same setup and command as `p01_cv`, airplane
mode on (every QUAL line), and the APK with the contrast-curve fallback.

**Measured:**
- **Loss:** none. The sensor, GPU input, encoder and MP4 PTS all show 0
  missing over the 70 s session and the 60 s take; all 5,998 samples are
  10.000 ms apart, at 100.0000 FPS.
- **GPU stage:** frame-time maximum 11.24 ms (2 frames over 10 ms), no
  drops.
- **Tone map:** the request logged `tone=srgb-curve(64 points)`. All 6,162
  frames reported mode 0 (CONTRAST_CURVE) with a 64-point curve, so the
  sampled sRGB curve is honoured.
- **Settings held:**
  - NR, edge and EIS were off in all 6,162 frames.
  - OIS still reported ON in all 6,162, and AWB lock reported false in all
    6,162 (same as the first take).
  - AE was locked from frame 300 onward: 8.000 ms and ISO 6400 throughout,
    `heldConstant=true`.
- **Bitrate:** 57.3 Mbps measured against 61.44 negotiated, **ratio
  0.933**, within 10%. File size 429.8 MB per minute.
- **Keyframes:** `keyFrames=1 at [0]`, `syncSamples=1`, starting on a
  keyframe at PTS 0.

**Handoff P0-1 acceptance:**
- Met: bitrate within 10%, a single keyframe at 0, NR, edge and EIS off in
  every frame, constant exposure, ISO and focus, and `LOST 0` in airplane
  mode.
- **Not met:** OIS is reported ON despite an advertised OFF request. AWB lock
  is never reported true.

**Observed, worth acting on:** AF converged and locked at 5.76 D (about
17 cm), whatever happened to be close to the lens at the time. The first take
locked at 0.15 D. For distant targets (a drone at 9 m), pass
`--ef focus_diopters 0` (infinity) instead of trusting convergence. This is
an assumption from the numbers, not a measured blur.

## Take sidecar, first device take (2026-11-19)

Run `test-logs/p04_take.log`, files in `test-logs/takes/ProtoCam/`. Lab,
camera 2, 1280x720 to 1280x800 (GPU), 100 FPS, CV preset,
`take_labels 'beacon=off;notes=p04_sidecar_test'`, automated 20 s take,
airplane mode on, Bluetooth on.

**The take stopped after 2.22 s (222 samples), not 20 s.**
- The activity was stopped about 10:30:00.4: a display change, the camera
  closed, `QUAL kind=end`. It restarted at 10:30:04.4.
- The cause was a phone alarm ringing (the user confirmed): the alarm
  screen took the foreground and stopped the activity. Field takes should
  have alarms and do-not-disturb exceptions off.
- The sidecar was still written, which exercises the stop-by-lifecycle path.

**Measured from the sidecar:**
- **Files:** all four were written within 80 ms of the MP4 being saved:
  JSON 4.6 KB, frames 20 KB, drops 98 B, IMU 199 KB.
- **Frames:**
  - 222 of 222 samples matched their capture result; 4 results matched no
    sample (captured before the first keyframe).
  - 0 missing slots, so `_drops.csv` has only its header.
  - Sensor deltas were 9,999,948-10,000,052 ns.
  - Result latency (arrival minus sensor timestamp) was 35.9 ms median,
    32.5-42.5 ms.
- **Clock:** `cameraTimestampSource=realtime`, so camera, IMU and arrival
  times share the boot-time clock. `take-join.py` joined them with no offset.
- **IMU** (STMicro LSM6DSV gyro and accelerometer, `minDelay` 2,084 µs):
  1,057 gyro and 1,055 accelerometer samples over 2.25 s, about 470 Hz. The
  game and plain rotation vectors arrived at about 200 and 230 Hz. 219 of
  222 frames got interpolated gyro data. The first 3 frames (about 30 ms,
  the camera-to-encoder latency) predate the IMU log, which starts when
  recording is requested.
- **Encoder:** 55.9 Mbps measured against 61.44 negotiated (0.910), with
  `keyFrameIndices=[0]`.
- **ISP over 226 result frames:** NR, edge and EIS off; tonemap 0 (contrast
  curve); OIS 1 (on); AWB lock never true. AE locked for the last 81 frames
  at 8 ms and ISO 1787, with focus locked at 0.954 D.
- **Labels and state:** `atStart` and `atStop` both held
  `beacon=off, notes=p04_sidecar_test`. The device state recorded airplane
  mode on, Wi-Fi off, Bluetooth on, USB power, 26%, 25.9 °C, thermal 0.

**Still to do:**
- a full-length take (P0-1's 60 s, or P0-2's 7 minutes);
- an IMU pre-roll, if the first 30 ms matter.

### 60 s rerun: the MP4 failed to finalize (2026-11-19)

Run `test-logs/p04_take60.log`: same setup, labels
`beacon=off;notes=p04_take60`, a 60 s automated take, airplane mode on.

**Measured:**
- **Take:** it ran the full length. 5,998 samples and 459.7 MB in 59.98 s:
  61.31 Mbps measured against 61.44 negotiated (ratio 0.998),
  `keyFrames=1 at [0]`.
- **ISP:** NR, edge and EIS off in all 6,167 frames; OIS on; AE held at
  8 ms, ISO 2381 for 5,867 frames; focus locked at 1.547 D.
- **No interruption:** no activity stop during the take. The automation
  timer stopped it. The user's second alarm went off after the run.
- **Finalize failed:** `MediaMuxer.stop()` threw `IllegalStateException`
  ("muxer would have stopped already"). The media log (`adb logcat -d -s
  MPEG4Writer:* MediaMuxer:* MediaMuxer-JNI:*`) shows `MPEG4Writer: Missing
  codec specific data`, then "Video track stopped with an error" and
  `stop() err: -1007`.
- **Consequence:** the recorder deleted the unfinalized file, and the take
  session skipped the sidecar ("no saved video").

**Cause, inferred and not proven:** the track format given to
`MediaMuxer.addTrack` had no SPS/PPS (`csd-0`/`csd-1`). The log line showing
the encoder's output format is missing from the dump again (startup lines
are lost, as in `p01_cv`), so this cannot be confirmed. Three earlier CV
takes with the same settings finalized normally (`p01_cv`, `p01_cv_b`,
`p04_take`).

**Fix:**
- The recorder now keeps the encoder's `BUFFER_FLAG_CODEC_CONFIG` buffer.
  When the output format has no `csd-0`, it fills `csd-0`/`csd-1` from it,
  using a tested Annex B SPS/PPS split (`CodecConfig`).
- It logs a short `Muxer track: csd-0=…B, csd-1=…B, source=format|codec-config|missing`
  line at each take start, so the next failure shows which case happened.
- Not yet run on the phone.

### 60 s rerun with the codec-config fallback: saved (2026-11-19)

Run `test-logs/p04_take60b.log`, files in `test-logs/takes/ProtoCam/`.
Same setup, labels `beacon=off;notes=p04_take60b`, airplane mode on,
Bluetooth on, fixed APK.

**Measured:**
- **Muxer:** `Muxer track: csd-0=22B, csd-1=9B, source=format,
  codecConfig=31B`. The encoder's output format carried the SPS/PPS this
  time, so the fallback was not exercised. The `p04_take60` failure stays
  unexplained; the new line will name the case if it recurs.
- **Take:**
  - 6,001 samples in 60.01 s, 59.6 Mbps measured against 61.44 negotiated
    (0.970), `keyFrameIndices=[0]`.
  - MP4 check: 0 PTS gaps, every delta 10.000 ms.
- **Sidecar:**
  - 6,001 of 6,001 samples matched results (9 unmatched, from before the
    first keyframe), 0 missing slots, `resultsCoverTake=true`.
  - IMU: 28,162 gyro and 28,162 accelerometer samples over 60.09 s
    (468.7 Hz), plus 12,017 game-rotation and 14,076 rotation samples.
  - `take-join.py`: camera clock realtime; 5,996 of 6,001 frames have gyro
    data (the first 5 predate the IMU log).
- **ISP:** NR, edge and EIS off; OIS on in all 6,010 frames. AE held at
  8 ms and ISO 2722, `heldConstant=true`.

**An unplanned take at 10:36:13** (`ProtoCam_20261119_103613_973_…`, on the
previous APK):
- When the user returned to ProtoCam from recents after the alarm, Android
  redelivered the last launch intent. Its `auto_record_seconds 60` and its
  labels (`notes=p04_take60`) recorded a second 60 s take nobody asked for.
- That take saved normally: 5,998 samples, 0 missing, 61.26 Mbps, one
  keyframe, IMU at 468 Hz.
- Its audit reported `heldConstant=false`: in the frame where AE locked,
  manual focus had not landed yet (1.664 D, then 1.620 D for the rest).

**Fixes, gate passed, not yet run on the phone:**
- Launch extras are ignored when the activity starts with
  `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` (reopened from recents).
- The audit counts focus as held only on frames reporting AF off.

**P0-4 acceptance:** frames, the per-frame CSV and IMU samples join on the
sensor clock with a Python script, and the clock base is documented. Met.
