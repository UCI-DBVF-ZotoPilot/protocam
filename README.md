# ProtoCam

**What and why.** ProtoCam is an Android camera app that records 100 FPS video with an exact,
sensor-timed frame clock. It stands in for the drone's OV9281 camera until that camera is in hand:
the beacon detector relies on timing, so a late or repeated frame would look like a blink.

**Where it fits:** beacon → **camera (ProtoCam for now)** → detector → pose → MAVLink → ArduPilot.
Project overview, repo map and decisions:
[dbvf-beacon docs/overview.md](https://github.com/TEAM_ORG/dbvf-beacon/blob/main/docs/overview.md).

**Quick start** (Android Studio's JDK; the shell has no `java` on PATH):

```powershell
$env:JAVA_HOME = "$env:LOCALAPPDATA\Programs\Android Studio\jbr"
.\gradlew.bat :app:testLabDebugUnitTest :app:assembleLabDebug :app:assemblePlayDebug
powershell -ExecutionPolicy Bypass -File tools\audit-dex.ps1     # must print DEX AUDIT: PASS
```

**Layout**

```
app/src/main   shared app: Camera2 session, recorder, GPU transform, RAW probe, take sidecars, Compose UI
app/src/lab    lab flavour: vendor (Qualcomm) backend, hidden-API hooks; exact 100 FPS on the qualified phone
app/src/play   Play flavour: public Camera2 only (audited: no vendor code in the APK)
tools/         ADB capture scripts, dex audit, Python readers (take-join, RAW converters)
docs/          experiments.md (device log), take-format.md, code-review.md, research/, history/
```

**Status.**
- **Measured on the phone:**
  - lab build, camera 2: exact 100 FPS (every gap 10.000 ms) with 0 lost frames in 60 s takes;
  - CV capture preset and take sidecars (frames, drops and IMU joined on the sensor clock);
  - RAW10 at 100 FPS via adb extras (1000/1000 frames).
- **Built, not yet run on the phone:**
  - RAW10 burst and manual exposure/ISO from the UI;
  - drop provenance and the GPU stress test.
- The device log is [docs/experiments.md](docs/experiments.md).

**Next:**
1. Device-check the UI RAW10 burst (5-10 s, 0 drops) and manual exposure.
2. Lossless Y8 or RAW10 ROI takes for beacon measurements (P0-3).
3. The remaining GPU pipeline split ([docs/code-review.md](docs/code-review.md)).

**Data:** take files and RAW sequences stay on the phone or the lab PC (`test-logs/` and
`snapshots/` are gitignored); copying RAW frames off the phone is a deliberate, confirmed step.

## The app in detail

ProtoCam is an Android Camera2 photo and high-frame-rate video application
whose UI, recording, photos, resolution, orientation, and mode discovery are
independent of the capture backend.

Two artifacts are built from one source tree:

| Flavor | Package | Backends | Hidden API |
| --- | --- | --- | --- |
| `play` | `com.sam6fa50.protocam` | `public_camera2` only | none; LSPosed and all vendor code are absent from the APK |
| `lab` | `com.sam6fa50.protocam.lab` | `qualcomm_hidden` (default on the qualified OnePlus only), `public_camera2` | `HiddenApiBypass`, lab only |

The lab build is the temporal-accuracy reference. The Play build accepts only
exact fixed frame-rate ranges that Camera2 itself advertises and never selects
an unadvertised cadence.

## Using the app

The UI is Jetpack Compose (Material 3, dark): a full-bleed viewfinder with a
compact cadence HUD, four quick-control chips, and the capture buttons. In
portrait the chips and buttons sit at the bottom; in landscape they form a rail
on the side away from the camera cutout.

- **HUD (top-left).** One line, always visible: measured FPS · guarantee ·
  `LOST n` (for example `100.000 · exact · LOST 0`). It turns amber when any
  slot is lost and red when a mode fails. Tap it for the full detail: status,
  backend, camera, source → output (`direct`/`gpu`), requested → effective,
  measured, guarantee class, `LOST n`, and on calibrated rates (lab build)
  "Cellular on: brief frame loss possible (airplane mode avoids it)" while
  airplane mode is off. `QUAL` log lines record `airplaneMode=on|off`.
- **Camera / FPS / Source / Output chips.** Each opens a sheet of the legal
  choices from one detected mode catalog. *Source* is a real camera mode the
  backend can legally drive. *Output* is the encoded size: "Source size" feeds
  the camera straight into the encoder; any other choice routes through the GPU
  transform stage. FPS rows show the effective rate when it differs
  (`90 → 90.014`).
- Source entries carry a local observation marker: none = advertised only,
  `✓` = smoke-working (frames arrived at the planned cadence for about a
  second), `✓✓` = temporally qualified (≥ 10,000 intervals with zero loss),
  `✕?` / `✕` = transient / reproducible failure.
- **Photo** (white button) saves an interruption-free JPEG to
  `Pictures/ProtoCam`. **Record** (red button; a square with a timer while
  recording) writes H.264/MP4 to `Movies/ProtoCam`. File names state the source
  size, output size, and rate, e.g.
  `ProtoCam_<time>_src1920x1080_out1280x800_100fps.mp4`. A short banner
  confirms each save.
- All chips are locked while a take is recording.
- **Settings** (gear): "Rescan modes" forgets local mode observations and
  detects again; the sheet also shows the package, version, and backend.

Photos are snapshots of the video stream (the full source frame on the direct
path, the exact output frame on the GPU path). They are **not** RAW or
full-sensor still captures.

The interface follows device rotation and is never forced to landscape. The
preview uses one uniform scale (centre-crop on the direct path, fit on the GPU
path); geometry is never stretched. Recordings carry MP4 rotation metadata so
they play upright as held; pixels are not rotated unless an output rotation is
selected.

## Cadence guarantees

| Class | Meaning |
| --- | --- |
| `PUBLICLY_ADVERTISED` | An exact fixed range advertised by Camera2 (for example `[120,120]`). |
| `QUALIFIED_SENSOR_EXACT` | A device-calibrated rate that divides the sensor line clock exactly. |
| `QUALIFIED_LINE_QUANTIZED` | A device-calibrated rate rounded to whole sensor lines; the effective rate is shown. |
| `BEST_EFFORT` | Label for runs with no cadence plan (diagnostic sessions). |

A guarantee class describes the *plan*. Whether a particular run actually kept
every slot is reported separately as measured cadence and lost-slot counts.

### OnePlus CPH2749, camera 2 (lab `qualcomm_hidden`)

| Requested | Effective | Guarantee |
| ---: | ---: | --- |
| 64, 75, 80, 96, 100 | exact | `QUALIFIED_SENSOR_EXACT` |
| 90 | 90.014 | `QUALIFIED_LINE_QUANTIZED` |
| 110 | 110.029 | `QUALIFIED_LINE_QUANTIZED` |
| 120, 240 | exact | `PUBLICLY_ADVERTISED` |

**Known limitations (open, measured on battery; see `docs/experiments.md`).**

- On the calibrated rates the camera HAL intermittently skips single sensor
  frames (a double-length interval between consecutive frame numbers), on a
  1.28 s time lattice, in bursts separated by quiet minutes: 0–0.4% of slots
  per ~10,500-interval run. The slot cadence itself stays exact. Nothing the
  app controls changes it, and neither does the power source. The trigger is
  the cellular modem: with airplane mode on (Wi-Fi may stay on) a 7-minute
  100 FPS run lost nothing, while matched runs with cellular on lost up to
  0.25%. For gap-free calibrated capture, use airplane mode.
  Advertised 120 FPS lost one interval in about 38,800.
- 3840x1608 at 100 FPS currently loses about 5% of slots; the other six
  source sizes do not.
- The GPU path at public fixed 120 FPS receives only 60 FPS from this HAL
  (the direct path gets all 120). The app reports "Cadence mismatch".
- A photo on the GPU path can cost one frame at some output sizes; direct-path
  photos do not.
- Logical camera 0 advertises high-speed modes but never delivers a frame, and
  closing it stalls the phone's camera service for about a minute. Logical
  multi-cameras are therefore tried after physical cameras unless they have
  worked locally or are chosen explicitly. If one fails anyway, the app
  records the failure, falls back to another camera, stays responsive, and
  reopens when the service returns.

The app reports loss (`LOST n`, measured FPS, `QUAL` lines); it never hides it
behind the guarantee label. A mode is called temporally qualified only after a
gap-free run of at least 10,000 intervals, and after any observed loss only
after three consecutive such runs.

## Source versus output resolution

```text
direct:  camera (source size) ──────────────────────────────► encoder
                              └──────────────────────────────► preview

gpu:     camera (source size) ─► SurfaceTexture ─► crop / uniform scale /
         rotate / mirror / per-pixel stage ─► encoder (output size, sensor
         timestamp preserved with eglPresentationTimeANDROID) ─► preview
```

- Source sizes come only from Camera2's high-speed tables, intersected with
  AVC encoder support. An output size is never presented as a sensor readout.
- The GPU stage uses public EGL/GLES/SurfaceTexture APIs only. It supports
  centre-crop or fit, 0/90/180/270 rotation, mirroring, an optional
  monochrome stage, and a geometry test pattern. It is the insertion point for
  camera emulation and ML preprocessing.
- Output sizes are checked against encoder size, alignment, and rate limits.

## Command-line control

Build both artifacts and run every gate:

```powershell
$env:JAVA_HOME = "$env:LOCALAPPDATA\Programs\Android Studio\jbr"   # Android Studio's bundled JDK
.\gradlew.bat testPlayDebugUnitTest testLabDebugUnitTest `
  lintPlayDebug lintLabDebug assemblePlayDebug assembleLabDebug
powershell -ExecutionPolicy Bypass -File tools\audit-dex.ps1
```

Render every UI state (portrait and landscape, idle, recording, loss,
failure, sheets) to `app\build\roborazzi\` for review, without the phone:

```powershell
.\gradlew.bat recordRoborazziPlayDebug
```

Launch extras (explicit values always win over detection; a second
`am start` re-selects at runtime):

| Extra | Meaning |
| --- | --- |
| `--es capture_backend <id>` | Force a backend. |
| `--es camera_id <id>` `--ei high_speed_fps <n>` | Camera and requested rate. |
| `--ei capture_width/height` | Camera **source** size. |
| `--ei output_width/height`, `--ei output_rotation 0|90|180|270`, `--ez output_mirror`, `--es output_scale crop|fit`, `--es output_effect mono`, `--ez force_gpu`, `--ez test_pattern` | GPU **output** stage. |
| `--ei qualify_seconds <n>` | Keep per-frame sensor results and emit a `QUAL kind=result` line after `n` seconds. |
| `--ei auto_record_seconds <n>`, `--ei auto_photo_at_seconds <n>` | Automated take / photo. |
| *(Settings, lab)* **Capture mode: RAW10 burst** | Record runs the proven 100 FPS RAW10 recording (4096x3072 full sensor, forced high-speed session, vendor plan) for 1-10 s (at most 1,000 frames, about 15.9 MB a frame), then reopens video. The headline shows frames written, dropped, the largest sensor gap and free space. The sequence goes to app storage `files/raw/seq_<time>/` (`header.txt` with `trigger=ui-raw10-burst`, labels and device state; `frames.csv`; `frame_NNNNN.raw`) and replaces the previous one. **Exposure (ms) and ISO** fields apply to video and RAW (blank = auto). |
| `--ez rescan_modes true`, `--ez dump_qualification true` | Clear / print stored observations. |
| `--es capture_preset cv\|standard` | Capture preset; overrides the **CV capture** switch in Settings. `cv` gives 0.6 bits/pixel/frame, one keyframe per take, AVC High, QP ≤ 22, ISP noise reduction, edge enhancement and stabilization off, hot pixel and shading FAST, the fixed sRGB tone curve, and AE/AWB/AF locked about 3 s after start. It keeps per-frame results and logs `ISP audit` lines (what every frame reported) plus `Take encoded` (measured bitrate and keyframe indices). |
| `--es encoder_codec avc\|hevc`, `--ef encoder_bitrate_mbps <n>`, `--ef encoder_bpp <n>`, `--ei encoder_gop_frames <n>` (0 all-intra, -1 first only), `--es encoder_profile baseline\|main\|high`, `--es encoder_rate_mode cbr\|vbr`, `--ei encoder_qp_max <1-51>` | Encoder overrides; each wins over the preset. Non-default values are added to the file name (`_enc-…`). |
| `--es take_labels "beacon=on;mode=mseq63;distance_m=9"` | Operator labels written into each take's sidecar (also editable in Settings, kept between takes). Sidecars (`<take>.json`, per-frame, drops and IMU CSVs) go to `Documents/ProtoCam/`; format in [docs/take-format.md](docs/take-format.md), reader `tools/take-join.py`. |
| `--ei gpu_stress_ms <n> --ei gpu_stress_every <frames>` | Test only: stall the GPU thread to provoke GPU-stage drops, to check drop provenance (`not-encoded` in `_drops.csv`). |
| `--el exposure_ns <n>`, `--ei iso <n>` (400 if only exposure is given), `--ef focus_diopters <d>`, `--es tone_curve device\|srgb\|linear` | Manual ISP controls; each wins over the preset. Whether the device obeyed shows in the `ISP audit` line. |

Scripted runs (logs are written to `test-logs\`):

```powershell
powershell -ExecutionPolicy Bypass -File tools\run-capture.ps1 -Name demo -Flavor lab -Seconds 110 `
  -Extras '--es camera_id 2 --ei high_speed_fps 100 --ei qualify_seconds 105'
powershell -ExecutionPolicy Bypass -File tools\orientation-matrix.ps1 -Flavor lab
powershell -ExecutionPolicy Bypass -File tools\summarize-runs.ps1 -Pattern 'cad_*'
```

`run-capture.ps1` never takes a screen capture unless
`PROTOCAM_ALLOW_SCREENSHOTS=1` is set, because captures include notifications.

## Architecture

Common (`src/main`) — no vendor names, tags, calibration, or hidden access:

- `MainActivity` — hosts the Compose screen and glues it to the camera stack
  (controller, preview geometry, photo).
- `ui/` — `CameraScreen` (stateless composables), `CameraUiState` and
  `HudFormatter` (pure), `Theme`. Every screen state is rendered to PNG on the
  development computer by `CameraScreenRenderTest` (Roborazzi).
- `LaunchRequest` — every launch extra, parsed in one place.
- `CameraSessionController` — camera/session state machine, watchdogs, close
  order, qualification evidence.
- `CaptureBackend` / `PublicCamera2Backend` — the backend contract (capabilities
  and cadence guarantees) and the portable implementation.
- `CameraModeDetector` / `ModeCatalog` / `ModeSelection` — the single legal-mode
  catalog (enumerated off the UI thread, cached) and pure selection policy.
- `CaptureQualificationStore` — advertised / smoke-working /
  temporally-qualified / failed-transient / failed-reproducible observations
  with reason, timestamp, backend version, OS build, duration, and expiry.
- `CadenceMeter`, `CaptureMeasurement`, `Mp4Verifier`, `GeometryProbe`,
  `DeviceStateProbe` — measurement.
- `OutputTransform` (`OutputTransforms`, `PreviewGeometry`,
  `SurfaceTextureMatrix`) — all geometry as pure, unit-tested math.
- `gpu/GlTransformPipeline` — the GPU transform stage.
- `VideoRecorder`, `EncoderCapabilities`, `PhotoSaver`, `MediaNames`,
  `SessionResources`.

Lab (`src/lab`): `QualcommCaptureBackend` (the only hidden-API access),
`FrameRateCalibration`, the lab registry.

Play (`src/play`): a registry containing only `PublicCamera2Backend`.

See [docs/experiments.md](docs/experiments.md) for measurements,
[docs/research/hidden-api.md](docs/research/hidden-api.md) for why the hidden mutation
remains lab-only, [docs/research/camera-emulation.md](docs/research/camera-emulation.md)
for the emulation assessment,
[docs/history/camera-emulation-and-ml-research-prompt.md](docs/history/camera-emulation-and-ml-research-prompt.md)
for the follow-on research brief, and [docs/history/codex-handoff.md](docs/history/codex-handoff.md) for
the current state and next steps.
