# ProtoCam: code cleanup pass, then UI refresh and camera emulation

## Context

ProtoCam was produced in one large AI pass (the "Fable one-shot") and then
extended during a long diagnostic session. It works, and its measured
behaviour is documented (`README.md`, `EXPERIMENTS.md`, `CODEX_HANDOFF.md`),
but code written that way tends to accumulate speculative abstractions,
duplicated logic, dead experiment paths, defensive code for cases that cannot
occur, and comments that narrate history instead of explaining intent.

The intermittent frame-loss investigation is **closed for now and
reopenable**: the trigger is the cellular modem. All device work in this pass
happens with **airplane mode on**, so calibrated rates should be loss-free;
any loss seen now is a regression signal.

## Phase 1 (this pass): make the code as simple as the use case permits

Goal: every remaining line is necessary, idiomatic Kotlin/Android, and
sensible for this app. Simplicity is measured against the product's real use
case, not against generality nobody needs.

The use case being preserved:

- Two flavors. `play` uses public Camera2 only; `lab` adds the Qualcomm
  hidden-API backend. The Play APK must stay free of vendor and hidden code
  (`tools\audit-dex.ps1` must pass).
- High-speed capture with honest cadence reporting: detection, mode catalog
  and selection, the qualification store, `LOST n`, and `QUAL` evidence lines.
- Photo and video recording, the direct and GPU paths, source versus output
  resolution, orientation handling, watchdogs, and camera-service recovery.
- Lab diagnostics that the docs and tools still depend on.

### Step 1: review before touching anything

Review every source file (main, lab, play, tests, native, resources, build
scripts, and the PowerShell/Python tools). For each finding, record:

- file and line;
- category: dead code, redundant/duplicated, over-abstracted, non-idiomatic,
  unnecessary defensive code, misleading or stale comment, correctness risk,
  test gap;
- the proposed change;
- **behaviour risk**: none (pure refactor, deletion of unreachable code),
  low (observable only in logs or diagnostics), or real (could change what
  the camera, recorder, UI, or store does).

Write the results to `CODE_REVIEW.md` before changing code.

### Step 2: change incrementally

1. Apply **no-risk** changes in small batches. After each batch: unit tests
   (play and lab), lint, both assembles, and the DEX audit.
2. Apply **low/real-risk** changes one at a time. Each needs a stated
   verification, and device verification needs the user's explicit consent
   with the exact ADB commands shown first.
3. Never remove something a doc, tool, or test relies on without updating that
   dependant in the same change. If removing a diagnostic would lose a
   documented capability, flag it instead of deleting it.
4. Keep `CODE_REVIEW.md` current: mark each finding done, deferred (with the
   reason), or rejected (with the reason).

### Standing rules

- No git repository: snapshot the source tree (`snapshots\`) before the first
  code change. No destructive resets.
- Do not change global device settings. `stay_on_while_plugged_in` stays `0`.
- No phone screen captures. Show every ADB command before it runs, never read
  personal data off the phone, and run nothing on the phone without consent.
- Do not replace the lab hidden mutation with JNI reflection. Hidden-API
  access stays in `src/lab`.
- Never trade physical timing truth for a nicer-looking number.

### Done when

- `CODE_REVIEW.md` lists every finding with its disposition.
- The gate passes: unit tests for both flavors, lint for both, both
  assembles, and `audit-dex.ps1`.
- Any behaviour-risk change has been verified on the device or is explicitly
  marked unverified.
- `README.md` and `CODEX_HANDOFF.md` describe the code as it now is.

## Phase 1 status

Done (2026-11-17): see `CODE_REVIEW.md`. Commits `a46a9a4` through `3071884`;
device smoke test passed.

## Phase 2 (current): complete UI refresh

Status (2026-11-17): **done.** Implemented as specified below (commit
`4ef28b0`); gate clean (play 77 / lab 81 tests including 12 Roborazzi
renders, lint 0 issues, DEX audit PASS). Device-verified with airplane mode
on: lab 100 FPS 0 of 2,487 missing; Play default camera 2 at 120, 0 of 1,188
missing; GPU path with photo and take correct (only loss: the known
test-pattern probe stall, 8 GPU-stage frames); the 24-run orientation matrix
(`test-logs/ui2_orient_matrix.csv`) correct in all four rotations, both
paths, three source sizes. The preview is now full-bleed (1272x2772 view
in portrait) and the geometry code adapted with no change. On-screen
appearance was checked from local renders only (no phone captures).

### Decisions (user, 2026-11-17)

| Topic | Decision |
| --- | --- |
| Direction | **Pro camera**: full-bleed viewfinder, prominent shutter/record, a compact rail of quick controls, settings in a bottom sheet. |
| Telemetry | **Compact HUD, tap to expand.** One line always visible; full detail on tap. Loss is never hidden. |
| Rotation | **Re-layout per orientation.** No orientation lock; the "never force an orientation" rule stands. |
| Technology | **Jetpack Compose (Material 3)**, with screens rendered to PNG on the development computer (Roborazzi) for visual review, because phone screen captures are off-limits. |

### Specification (defaults chosen by the agent; the user may redirect)

Layout:

- Dark theme only (a viewfinder app), edge-to-edge, content inside the
  system-bar and cutout insets.
- **Portrait:** HUD pill at top-left, settings button at top-right. At the
  bottom, a row of four quick-control chips (Camera, FPS, Source, Output) above
  the capture row: Photo button, large Record button, and a balancing spacer.
- **Landscape (either side):** HUD top-left; chips and capture controls in a
  vertical rail on the side away from the camera cutout, Record centred.
- The preview stays a `TextureView` hosted in Compose (`AndroidView`). All
  existing preview-geometry, GPU-preview, and photo code paths are unchanged.

Quick controls:

- Each chip shows its current value (`Cam 2`, `100 FPS`, `1280×720 ✓`,
  `→ source`) and opens a bottom sheet listing the legal choices from the one
  `ModeCatalog`. Rows show qualification markers (`✓`, `✓✓`, `✕?`, `✕`) and
  the effective rate when it differs from the request (`90 → 90.014`).
- Chips are disabled while recording, as the spinners are today.

Capture:

- Photo: a white circular button. Briefly disabled while saving.
- Record: a large red circle, which becomes a rounded red square with an
  elapsed-time label while recording. Disabled until the recorder is ready.
- A short confirmation banner after each save ("Saved to Movies/ProtoCam").

HUD:

- Compact line: `measured FPS · guarantee short name · LOST n`, for example
  `100.000 · exact · LOST 0`. Neutral when clean, amber when `LOST > 0`, red
  on a mode failure. Before the first window: `…`.
- Expanded (tap): status headline, backend, camera, `src → out (direct|gpu)`,
  `req → effective`, measured, guarantee class, `LOST n`, and the cellular
  hint (`RadioAdvisory`) when it applies. Tap again to collapse.

Settings sheet:

- "Rescan modes" (replaces the long-press on the status panel), plus read-only
  build info: flavor, backend ID and version.

Behaviour that must not change:

- The launch extras and `onNewIntent` runtime re-selection, automation
  (`auto_record_seconds`, `auto_photo_at_seconds`), the `QUAL` lines, the
  qualification store, and the "Photo saved" evidence fields that
  `tools\orientation-matrix.ps1` reads (`display`, `view`, `appliedGeometry`,
  plus the photo size and `appliedRotation`).

Structure:

- Move UI state into one immutable `CameraUiState`, held as Compose state by
  the activity, and the screen into stateless composables
  (`CameraScreen(state, actions)`), so every state can be rendered in tests.
- Extract launch-extra parsing into a pure, unit-tested `LaunchRequest`
  (review item C1). `MainActivity` keeps camera, controller, geometry, and
  photo glue only.
- Replace `uiLayoutReport` with Roborazzi renders: portrait and both
  landscapes; idle, recording, loss, mode failure, and expanded HUD; and each
  sheet.

Verification:

- Gate as in Phase 1, plus the Roborazzi render task. Renders are reviewed as
  images on the computer; nothing is captured from the phone.
- Device smoke test (user consent, ADB commands shown first, airplane mode
  on): lab 100 FPS with `qualify_seconds`, Play default, GPU path with photo
  and take, and `tools\orientation-matrix.ps1` with screenshots off.

## Phase 3 (current): OV9281 appearance emulation

### Decisions (user, 2026-11-17)

| Topic | Decision |
| --- | --- |
| First deliverable | **OV9281 appearance profile**, real time on the phone. |
| Calibration hardware | **None yet.** The first profile uses datasheet and published values, labelled *uncalibrated*, with hooks for paired calibration later. |
| Research | Start from `CAMERA_EMULATION_RESEARCH.md`, then run **broadened research** (the brief plus the open questions below), then **rescope** from the findings. |
| Placement | **On the phone, real time**, inside the existing GPU transform stage, recorded straight to MP4 at 100 FPS. |

### Research outcome (2026-11-17)

Report: `reports/OV9281 phone emulation scoping.md` (notes in
`research_notes/OV9281 phone emulation scoping/`). Findings that changed the
scope:

1. **The Arducam B0332 board has no IR-cut filter**, so the real module
   records near-infrared light. The report assumed the phone's cameras block
   NIR; **that is not yet verified on this phone** (user, 2026-11-17) and is
   now parked objective P2.
2. **The module reaches 100–120 FPS only as 8-bit MJPEG** through a bridge
   chip with gamma, sharpening, and auto-exposure. The target is a processed
   8-bit image, so the phone's lack of RAW matters much less.
3. **High-speed sessions forbid RAW, manual exposure, and linear tone curves**
   (framework code). Exposure, and therefore motion blur, cannot be matched.
   The report's escape hatch, a regular session at 100–120 FPS, is already
   measured closed on this phone (regular sessions top out at 60 FPS).
4. **No public radiometric data exists for the OV9281.** Noise and spectral
   values are back-derived from datasheet dB figures (full well ≈ 6,300 e⁻,
   read noise ≈ 2.5 e⁻, QE(940)/QE(850) ≈ 0.45) and must be labelled
   uncalibrated.
5. **GPU cost is not the constraint** (estimated 0.3–1.0 ms for the whole
   chain on a flagship Adreno). The existing pass's 1.5–3.5 ms are whole-frame
   wall-clock times, not GPU time, so the pass should be measured first.

### Rescoped plan (replaces the draft scope)

Order of work on the phone:

1. **3a: Instrumentation.** GPU timer queries (`EXT_disjoint_timer_query`)
   around each GL pass. Per-frame logging of `SENSOR_EXPOSURE_TIME`,
   `SENSOR_SENSITIVITY`, `SENSOR_ROLLING_SHUTTER_SKEW`, and whether
   `TONEMAP_CURVE` is populated in the high-speed session. Compute the phone's
   field of view in each high-speed mode from its intrinsics and the mode's
   crop. If it is narrower than 70°, the target FOV is not reachable and the
   app must say so. A read-only capability probe (RAW formats and rates,
   high-speed sizes and rates including any 480 FPS entries, vendor keys
   mentioning RAW / HFR / sensor modes / IR) to feed P1, P2, and P5.
2. **3b: Profile and pipeline structure (review item C3).** A versioned
   `EmulationProfile` (pure Kotlin, unit-tested): every parameter from the
   report's table with its value, range, source tag (`Doc`/`Meas`/`Phys`/`Est`)
   and confidence. Calibration changes data, not code: an optional profile
   file in the app's external files directory overrides the built-in one, and
   launch extras override single parameters for sweeps. The GPU stage splits
   into a geometry pass and a photometric pass, keeping the sensor-timestamp
   guarantee.
3. **3c: Geometry.** Replace the crop/scale quad with a warped mesh (about
   64x40): 70° HFOV (fx ≈ 914 px), 1280x720 with a switchable top or centre
   crop, placeholder Brown–Conrady distortion. Mesh vertices keep full float
   precision (no RG16F remap textures).
4. **3d: Mono photometric pass.** With AE/AWB locked: approximate
   linearization (reported tone curve when present, otherwise an sRGB-like
   inverse), fitted RGB→mono weights (not the camera's Y plane), target
   vignetting, optional 3x3 PSF, OV9281-style gamma, mild sharpening, 8-bit
   quantization, neutral chroma for the encoder.
5. **3e: Product surface.** "OV9281-compatible (uncalibrated)" as an Output
   choice. The HUD and evidence lines name the profile ID, version, and
   calibration status. Every take logs the exposure mismatch (phone exposure
   versus the target's). The UI states the hard limits: no global
   shutter under fast motion, no trigger timing; NIR unverified (P2).
6. **3f: Gyro rolling-shutter rotation correction** folded into the geometry
   mesh, using the logged skew and gyro–frame time alignment. It can only
   correct rotation, not translation or moving objects.
7. **3g: Sensitivity-sweep harness.** Script recording emulated clips across
   each uncertain parameter's range. Running the downstream pipelines on them
   is outside this repository and needs the downstream teams.

### 3a results (device, 2026-11-17, airplane mode on, USB power)

All four measurement runs were clean: 0 missing sensor or encoder frames,
thermal status 0. Logs are in `test-logs/3a_m*.log`; the capability dump is
`test-logs/3a_caps_lab.txt` (`test-logs/` is git-ignored, so these stay local).

| Run | Mode | Result |
| --- | --- | --- |
| M1 | lab, camera 2, 1920x1080 → 1280x720 GPU, 100 FPS, 20 s | 1,990 frames at 100.000 FPS |
| M2 | lab, 1280x720 same-size forced GPU, 100 FPS, 20 s | 1,991 frames at 100.000 FPS |
| M3 | lab, 1280x720 direct, 100 FPS, 15 s, capability dump | 1,490 frames at 100.000 FPS |
| M4 | Play, public 120 FPS, 10 s | 1,192 frames at 120.000 FPS |

**GPU cost** (mean, with min–max), M1 then M2:

| Measure | M1 (1080p → 720p) | M2 (720p same size) |
| --- | --- | --- |
| Encoder pass, GPU time | 0.24 ms (0.21–0.73) | 0.22 ms |
| Preview pass, GPU time | 0.69 ms (0.69–0.86) | 0.69 ms |
| `updateTexImage`, CPU | 0.23 ms (max 3.99) | 0.22 ms |
| Encoder `eglSwapBuffers`, CPU | 0.53 ms (max 4.79) | 0.54 ms |

- The earlier 1.5–3.5 ms "per frame" is mostly CPU-side waiting. Actual GPU
  work is under 1 ms.
- Scaling 1080p down to 720p costs nothing measurable.
- The preview pass draws a 1272x2772 view on every 4th frame. It costs about
  3x the encoder pass, which matters for P4 (emulated preview).
- At 480 FPS (2.08 ms per frame) the encoder pass still fits. CPU waits and
  the preview need care.

**Per-frame metadata in high-speed sessions:**
- Exposure is pinned at 8.000 ms in every run, including public 120 FPS
  (96% of the 8.33 ms frame).
- ISO followed the scene: 2,677–6,400.
- Rolling-shutter skew is 5.625 ms at lab 100 FPS and 6.0 ms at public
  120 FPS. The OV9281's global shutter has 0.
- The tone map is mode FAST, and the curve *is* reported, with 256 points,
  in both lab and public high-speed sessions. 3d can linearize with the
  reported curve rather than an sRGB guess.

**Field of view:**
- The crop region is the full 4096x3072 array in every high-speed mode
  (binned or scaled, not cropped).
- At a 1280x720 output that gives 72.5° x 44.8°. **The 70° target is
  reachable**, by trimming about 2.5° horizontally.

**Capability dump** (`--ez dump_capabilities true`):

The dump is written to the app's private `files/capabilities.txt` and read
with `run-as`. Logcat lost about 100 lines while the HAL flooded it during
camera open, and it truncates lines near 4 KB.

| ID | Camera | Sensor | Focal length | Full FOV | CFA |
| --- | --- | --- | --- | --- | --- |
| 0 | Logical (2/3/4) | — | — | — | — |
| 1 | Front, `infinitifront` | — | — | — | — |
| 2 | Main, `infinitimain` | 8192x6144 quad-Bayer, binned to 4096x3072 | 5.59 mm | 72.5° x 57.6° | RGGB |
| 3 | Ultrawide | — | 2.31 mm | 94.7° x 78.3° | BGGR |
| 4 | Tele | — | 12.19 mm | 24.3° x 18.3° | BGGR |

- Every camera reports LEVEL_3 with the RAW capability.
- No camera reports MONOCHROME, and no camera has an IR colour-filter
  arrangement. That does not settle P2, because the IR-cut filter is
  physical.
- Public RAW (`RAW_SENSOR`, `RAW10`, `RAW_PRIVATE`) is 4096x3072 at 30 FPS
  only.
- `com.oplus.custom.support.raw.size` lists RAW sizes up to the full
  8192x6144.
- The public high-speed table stops at 240 FPS (1080p, 720p, 480p) and at
  120 FPS for 4K.
- **480 FPS exists in the HAL's own tables (P5):**
  - The main sensor's `org.quic.camera2.customhfrfps.info.CustomHFRConfigurations`
    lists 1920x1080 and 1280x720 at `[30,480]`, `[60,480]` and `[480,480]`.
  - Its `org.quic.camera2.sensormode.info.SensorModeTable` (41 modes) contains
    `2048x1152@480`, at position 23 counting from 0 in table order. The HAL's
    own index numbering is still unconfirmed.
  - The same table has `2048x1152@240`, `4096x2304@120` and `3840x2160@120`.
  - Ultrawide and tele top out at 240, in `1920x1080@240` and `2048x1152@240`
    modes.
- 1,409 vendor tags are declared, and each camera populates about 80.
- Tags that are declared but not advertised to apps, and are worth trying
  (session parameters unless noted):
  - `org.codeaurora.qcamera3.sessionParameters.ForceSensorMode`
  - `…sessionParameters.EnableIdealRAW`
  - `…sessionParameters.RawCbSourceType`
  - `…sessionParameters.McxRawCallbackInfo`
  - `…sessionParameters.SensorModesInConfig`
  - `com.qti.chi.rawcbinfo.IdealRaw` and `com.qti.chi.rawcbinfo.RawSize`
  - `org.quic.camera2.properties_perPipeline.Batch` and `.UsecaseFPS`
  - `org.codeaurora.qcamera3.sensor_meta_data.sensor_mode_index` and
    `.sensor_mode_info`
  - `com.oplus.skiprawstream.list` and `com.oplus.isShortRaw`
  - Already in use by the lab backend: `org.quic.camera.manualExposure.disableFPSLimits`
    and `.overrideSensorFrameDuration`

**Counter quirk:** public 120 FPS reports `frameNumberJumps` on every
interval while 0 frames are missing. Frame numbers in batched public
requests evidently do not step by 1. Log the delta distribution before
treating the counter as a failure signal.

Deferred until a real module exists: physically scaled noise synthesis and
fixed-pattern noise; measured or spatially varying PSF; MJPEG artifact
emulation; exposure-bracketed tone-curve calibration and local-tone-mapping
check; auto-exposure dynamics; the paired-rig equivalence study; a direct USB
(libusb/libuvc) capture spike of the real module on the phone.

Stopped (technical choices only): on-device learned de-rendering in the
real-time path; learned or dense-flow rolling-shutter correction in the
real-time path; unpaired image translation (CycleGAN-style) for geometric
consumers; synthesizing NIR appearance from RGB; using the camera's Y plane
as OV9281 mono; the AOSP external-camera HAL as a 100 FPS route; RG16F
absolute remap textures. **RAW and vendor session modes are not stopped:**
the user overruled that; see the parked objectives.

### Parked objectives (user, 2026-11-17)

The end goal is emulating various cameras. These are standing objectives,
not abandoned ideas; do not mark any of them impossible without exhausting
the routes listed.

- **P1: RAW (or linear) data at high frame rates. Do not give up.**
  Routes to investigate, all within legal bounds (public AOSP source,
  publicly released vendor code, our own device):
  - The high-speed RAW rejection (`SurfaceUtils.checkHighSpeedSurfaceFormat`)
    is client-side Java in the app process. The lab build already mutates
    framework objects with HiddenApiBypass, so test what `cameraserver` and
    the HAL accept when the client check is bypassed (for example calling
    the configure path with RAW outputs and the high-speed operating mode).
  - `cameraserver`'s own checks (`CameraDeviceClient`,
    `SessionConfigurationUtils`, `Camera3Device`) in AOSP source, to see
    which constraints are enforced server-side.
  - Vendor operating modes and session keys (Qualcomm vendor tags; the
    `SessionConfiguration` operating-mode integer); publicly released CamX /
    CHI material on CodeLinaro; vendor tags already found on this phone.
  - LSPosed hooks in a lab-only module where hidden APIs are not enough.
  - If needed, a client-side reimplementation of the Camera2 framework
    (talking to `ICameraDeviceUser` directly) with our own constraints.
  - RAW in ordinary sessions at the highest rate the HAL allows, as a
    measured baseline. Public RAW is 4096x3072 at 30 FPS; the vendor RAW
    size list reaches 8192x6144.
  - 3a found Qualcomm RAW-callback session parameters that are declared but
    not advertised to apps: `EnableIdealRAW`, `RawCbSourceType`,
    `McxRawCallbackInfo`, and `com.qti.chi.rawcbinfo.*`. They may deliver
    RAW alongside a processed stream. Next RAW experiment: a lab session with
    those parameters set, logging what the HAL accepts and returns.
- **P2: NIR sensitivity of this phone's cameras.** Unverified. Test each
  camera with an IR LED (TV remote, 850/940 nm source) and in RAW where
  available; check front, ultrawide, and macro cameras separately.
- **P3: RAW photography merged with the transform pipeline.** Real time is
  not required. Running RAW captures (bursts or sequences) through the same
  emulation profile offline or on-device strengthens the app's purpose.
- **P4: Emulated camera preview.** The on-screen preview should show the
  emulated output, not only the encoded file. High priority.
- **P5: 480 FPS.** Confirmed in the HAL's own tables (3a). The main sensor's
  vendor `CustomHFRConfigurations` lists 1280x720 and 1920x1080 at
  `[480,480]`, and its sensor-mode table has `2048x1152@480`. Only the public
  list stops at 240. Routes, in order:
  1. The lab backend's existing post-validation AE-range rewrite, targeting
     `[480,480]` from a validated 240 session. The batch size the framework
     derives from 240 may need matching.
  2. `sessionParameters.ForceSensorMode` set to the 480 mode.
  3. The per-pipeline `Batch` / `UsecaseFPS` properties.

  GPU budget at 480 FPS: 2.08 ms per frame; the encoder pass is 0.24 ms.
- **P6: Arbitrary frame-rate capture.** For later; the backend, profile, and
  catalog refactors were designed to allow it.

Needs the user (outside the code):

- Buy an Arducam B0332 (the no-microphone variant) for calibration and
  validation; one day on a Linux PC with `v4l2-ctl` settles the frame rate,
  crop placement, exposure default, and timestamp validity.
- Ask the downstream teams which SKU/filter they use, under what lighting
  (any IR?), and at what exposure and frame rate their pipelines were tuned.

Known physical limits (stated in the UI and docs): NIR response unverified
(P2: no IR colour filter reported, but the IR-cut filter is physical), no true
global shutter under fast motion, no hardware trigger/strobe timing, motion
blur set by the phone's auto-exposure.
