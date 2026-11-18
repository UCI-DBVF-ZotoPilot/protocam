# ProtoCam

ProtoCam is an Android Camera2 photo and high-frame-rate video application
whose UI, recording, photos, resolution, orientation, and mode discovery are
independent of the capture backend.

Two artifacts are built from one source tree:

| Flavor | Package | Backends | Hidden API |
| --- | --- | --- | --- |
| `play` | `com.sam6fa50.protocam` | `public_camera2` only | none; LSPosed and all vendor code are absent from the APK |
| `lab` | `com.sam6fa50.protocam.lab` | `qualcomm_hidden` (default on the qualified OnePlus only), `qualcomm_session_exact`, `qualcomm_vendor_only`, `public_camera2` | `HiddenApiBypass`, lab only |

The lab build is the temporal-accuracy reference. The Play build accepts only
exact fixed frame-rate ranges that Camera2 itself advertises and never selects
an unadvertised cadence.

## Using the app

- **Camera / frame rate / source / output selectors.** All four are built
  from one detected mode catalog. *Source* is a real camera mode the backend
  can legally drive. *Output* is the encoded size: "→ source size" feeds the
  camera straight into the encoder; any other choice routes through the GPU
  transform stage.
- Source entries carry a local observation marker: none = advertised only,
  `✓` = smoke-working (frames arrived at the planned cadence for about a
  second), `✓✓` = temporally qualified (≥ 10,000 intervals with zero loss),
  `✕?` / `✕` = transient / reproducible failure.
- **Photo** saves an interruption-free JPEG to `Pictures/ProtoCam`.
  **Record / Stop** writes H.264/MP4 to `Movies/ProtoCam`. File names state
  the source size, output size, and rate, e.g.
  `ProtoCam_<time>_src1920x1080_out1280x800_100fps.mp4`.
- All selectors are locked while a take is recording.
- The status panel always shows backend, camera, source → output (and
  `direct`/`gpu`), requested → effective FPS, measured FPS, the cadence
  guarantee class, and `LOST n` if any temporal slot was observed missing.
- On calibrated rates (lab build) the status panel adds "Cellular on: brief
  frame loss possible (airplane mode avoids it)" while airplane mode is off.
  `QUAL` log lines record `airplaneMode=on|off`.
- Long-press the status panel to forget local mode observations and rescan.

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

**Known limitations (open, measured on battery; see `EXPERIMENTS.md`).**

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
$env:JAVA_HOME = '%USERPROFILE%\AppData\Local\Programs\Android Studio\jbr'
.\gradlew.bat testPlayDebugUnitTest testLabDebugUnitTest `
  lintPlayDebug lintLabDebug assemblePlayDebug assembleLabDebug
powershell -ExecutionPolicy Bypass -File tools\audit-dex.ps1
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
| `--ez rescan_modes true`, `--ez dump_qualification true` | Clear / print stored observations. |
| `--ez private_reader`, `--ez native_reader`, `--ez keep_result_callback`, `--ez ae_lock`, `--ez antibanding_off`, `--ez manual_ae`, `--ez minimal_realtime_controls`, `--ei ae_compensation`, `--ei request_batch_size`, `--ei cpu_keepalive_threads` | Public-Camera2 experiments. |
| lab only: `--ef dynamic_fps_flag`, `--ez vendor_frame_override`, `--el vendor_frame_duration_ns`, `--ei force_sensor_mode`, `--ei exact_fps_range` | Qualcomm experiments (owned by the lab backend). |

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

- `MainActivity` — views only: selectors, status, photo/record buttons.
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
- `experimental/nativecapture` + `cpp/` — retained JNI `AImageReader` timing
  prototype (diagnostic only).

Lab (`src/lab`): `QualcommCaptureBackend` (the only hidden-API access),
`FrameRateCalibration`, the lab registry.

Play (`src/play`): a registry containing only `PublicCamera2Backend`.

See [EXPERIMENTS.md](EXPERIMENTS.md) for measurements,
[HIDDEN_API_RESEARCH.md](HIDDEN_API_RESEARCH.md) for why the hidden mutation
remains lab-only, [CAMERA_EMULATION_RESEARCH.md](CAMERA_EMULATION_RESEARCH.md)
for the emulation assessment,
[CAMERA_EMULATION_AND_ML_RESEARCH_PROMPT.md](CAMERA_EMULATION_AND_ML_RESEARCH_PROMPT.md)
for the follow-on research brief, and [CODEX_HANDOFF.md](CODEX_HANDOFF.md) for
the current state and next steps.
