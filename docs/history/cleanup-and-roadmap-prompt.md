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
   NIR; **that was wrong for this phone**. An IR remote's LED is visible on
   every camera (user, 2026-11-17), so some NIR leaks through. How much is
   still unmeasured (parked objective P2).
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
3. **3c: Geometry (code done, see 3c status).** Replace the crop/scale quad with a warped mesh (about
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
   shutter under fast motion, no trigger timing; NIR response weak and
   unmeasured (P2).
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

### 3b status (2026-11-17): done and device-checked

**Profile model** (`emulation/EmulationProfile.kt`, pure Kotlin, unit-tested):
- `EmulationProfiles.OV9281_B0332` (`ov9281-b0332@1`, uncalibrated) carries
  every parameter in the report's table.
- Each parameter has its value, min–max range, basis (`DOC`/`MEAS`/`PHYS`/`EST`)
  and confidence. Where the report gives two confidences, the lower is used.
- Overrides are applied in order (later wins): the built-in profile, then
  `<external files>/profiles/ov9281-b0332.properties` (`key=value` lines,
  pushed over ADB for calibration), then `--es profile_params "k=v,k=v"`.
- Out-of-range overrides are kept for sweeps but flagged. Bad entries are
  logged, never fatal.
- Select it with `--es emulation_profile ov9281`. A profile always routes
  through the GPU.
- Status and evidence lines gain
  `profile=ov9281-b0332@1 uncalibrated overrides=[…]`.

**GPU stage** (`GlTransformPipeline`) is now two passes:
1. Geometry pass: crop/scale/rotate/mirror and the test pattern, from the
   camera texture into an output-size RGBA8 texture.
2. Photometric pass: from that texture to the encoder surface (sensor
   timestamp unchanged), the preview, and snapshots.

- The preview now draws from the recorded output texture, so it shows
  exactly what is encoded. That covers **P4 for everything the photometric
  pass does**.
- Photometric work must depend only on output-pixel position, so all
  targets stay identical.
- The photometric pass so far does mono only: Rec. 709 for the Mono effect,
  or the profile's normalized weights. 3d adds linearization (from the
  reported tone curve), vignetting, PSF, gamma, and sharpening.
- GPU timers now report `gpuGeometryNs` and `gpuEncoderNs` separately.
- RGBA8 is enough for an 8-bit camera source. Move to RGBA16F only if a
  later linear-light step needs it.

**Device checks (2026-11-17, airplane mode on; logs `test-logs/3b_t*.log`):**

| Check | Result |
| --- | --- |
| T1, test pattern, 1280x720 GPU at 100 FPS | Preview probe passed: rotation 90, round disc, `previewOk=true`. The geometry texture's row order is right. Sensor 0 missing. 11 GPU-only frames were lost at frame 45, from the synchronous test-only probe; earlier pattern runs lost 6–8 at the same frame. |
| T2, timing, 1080p → 720p GPU at 100 FPS, 20 s | 1,990 frames, 0 missing (sensor, GPU, encoder). |
| T3, `--es emulation_profile ov9281 --es profile_params gamma=2.4,monoWeightR=0.5` | 0 missing. The profile resolved and was tagged as `ov9281-b0332@1 uncalibrated overrides=[gamma=2.4,monoWeightR=0.5] outOfRange=[monoWeightR]`. Normalized mono weights: 0.427/0.316/0.256. |

T2 GPU cost, against M1's single pass:

| Pass | T2 (split stage) | M1 (single pass) |
| --- | --- | --- |
| Geometry | 0.24 ms | — |
| Encoder | 0.15 ms | 0.24 ms (did both jobs) |
| Preview | 0.49 ms | 0.69 ms |

The encoder path costs 0.15 ms more of GPU time. Mean CPU frame time rose
from 1.67 to 2.18 ms, still with 0 drops at 100 FPS.

### 3c status (2026-11-17): code done, not yet run on the phone

**Camera model** (`emulation/GeometryMesh.kt`, pure, unit-tested):
- `CameraModel` is a pinhole with Brown–Conrady distortion (k1, k2, p1, p2).
  The inverse distortion uses fixed-point iteration, tested to round-trip to
  1e-9.
- `CameraModel.target(profile)`:
  - fx = fy from the horizontal FOV (70° → 914 px at 1280);
  - cx from `principalX`;
  - cy = `principalY` − `cropOffsetRows`. `principalY` is in the full
    800-row array, so the top crop gives 392 and the centred crop 360,
    matching the report.
- The phone is modelled as a centred, distortion-free pinhole. Its FOV comes
  from the optics and the full-array crop: 72.5° x 44.8° for a 1280x720
  stream.

**Geometry pass:**
- Draws a `GeometryMesh`. Each vertex carries its output position and the
  source position that lands there.
- The old crop/scale/rotate/mirror is the one-cell affine case (exact,
  because the map is linear). There is one code path, and
  `uImgFromOut`/`uOutFromTarget` are gone.
- With a profile, the mesh is a 64x36 camera-model grid: output pixel →
  inverse target distortion → ray → phone pixel.
- The camera model requires rotation 0 with no mirror and a known phone
  FOV. Otherwise it falls back to the affine mesh, with the reason noted.
- The pipeline-ready line logs `geometry=camera(fx=…, cx=…, cy=…, k1=…) grid=64x36 coverage=…`.
- With a profile and no explicit size, the output defaults to the profile's
  1280x720.

**Coverage:** with k1 = −0.10 the target's corner rays reach slightly past
the phone's 72.5° view (unit-tested: coverage between 0.8 and 1.0), so the
extreme corners render black. That is a physical limit of this phone against
this lens. 3e should state it in the UI. Lowering |k1| via `profile_params`
shows the trade-off.

**Device checks (2026-11-17; logs `test-logs/3c_c*.log`):**

| Check | Result |
| --- | --- |
| C1, profile | 0 missing frames. `geometry=camera(fx=914.0, cx=640.0, cy=392.0, k1=-0.100, …, sourceFx=873.4) grid=64x36 coverage=0.915`. Geometry pass 0.239 ms of GPU time, the same as the affine quad, so the mesh costs nothing measurable. |
| C2, profile + test pattern | The preview probe found no pattern. That is expected: the profile's mono pass removes the pattern's colours. |
| C3, test pattern without profile | `geometry=affine grid=1x1`, `previewOk=true`: the plain path is unchanged. |

C2 and C3 each lost 7 GPU-only frames to the synchronous test-only probe.

### Readiness assessment (2026-11-18): is OV9281 @ 100 FPS emulated "decently"?

**Answer: not yet, and not yet provable.**
- **Timing** is production-grade and proven.
- **Geometry** is modelled, but its accuracy on the emulated output was never
  measured, and its numbers are datasheet estimates.
- **Appearance:** apart from mono conversion, the OV9281's look is absent
  from the live path. Tone, vignetting, blur, noise and AE are still the
  phone ISP's. The offline RAW tool has them, but nothing real has gone
  through it yet.
- **Fixed by physics:** no NIR, and rolling shutter. Exposure was on this
  list too, but the lab path now controls it (step 1 below, proven
  2026-11-18).

**What "decent" should mean.** No standard defines camera substitution. The
scoping report's rule is equivalence through the downstream task, per
condition, against a pre-registered margin. Three tiers:

| Tier | Claim | Provable without a B0332? |
| --- | --- | --- |
| T1 internal validity | The output equals what the profile specifies (FOV, distortion, tone, vignetting, noise, rate) | **Yes.** Measure the emulated output itself. |
| T2 plausibility | Every parameter traced to the datasheet, physics or an estimate with a range, and the parameters that matter ranked by a sensitivity sweep | **Yes**, except that running downstream pipelines needs the teams or an in-repo stand-in (AprilTag/ORB). |
| T3 external validity | Downstream task metrics within a margin of a real B0332 | **No.** It needs the module and a paired capture. |

"Decent" = T1 + T2 + the physical limits stated in the UI. "Equivalent" needs
T3.

**Scorecard, live path** (camera → GPU → H.264, lab `qualcomm_hidden`, 100
FPS):

| Property | OV9281 / B0332 target | Now | Evidence | State |
| --- | --- | --- | --- | --- |
| Frame rate | 100 FPS | 100.000 FPS, 0 missing | QUAL lines across many runs | **Done, proven** |
| Timestamps | Per-frame | Sensor timestamps kept into the MP4 | 3a/3b | **Done** |
| Resolution and crop | 1280x720 of 1280x800, top crop | Implemented | 3c C1 | Done; crop placement is an estimate |
| Field of view | 70° HFOV | fx = 914 from the phone's 72.5° | 3c C1 | Done; coverage 0.915 (corners black with k1 = −0.10) |
| Distortion | M12 barrel, unpublished | Brown–Conrady, k1 = −0.10 placeholder | Unit tests only | **Unmeasured on output; value an estimate** |
| Principal point | Unpublished | Centre-ish estimate | — | Estimate (non-720 bug fixed today) |
| Mono response | Panchromatic, no IR-cut | Profile weights on gamma-encoded RGB | 3b T3 | **Partial:** weights estimated, applied before linearization |
| NIR | Strong (no IR-cut) | Phone leaks a little (IR remote visible) | P2 | **Physical limit**; faithful only under low-NIR light |
| Tone curve and gamma | Bridge gamma, about 2.2 (estimate) | Phone ISP tone curve | Curve reported, 256 points (3a) | **Missing (3d)** |
| Vignetting | about 60% corners (estimate) | Flat (the ISP corrects shading) | RAW corners at 27% before correction (B3) | **Missing (3d)** |
| Sharpness / PSF | M12 PSF plus bridge sharpening | Phone ISP sharpening and denoise | — | **Missing (3d);** can add blur, cannot undo the phone's processing |
| Noise | 3 µm pixels, about 2.5 e⁻ read noise (estimate) | Phone's denoised output at ISO 2,700–6,400 indoors | — | **Missing;** needs the phone's noise curve for a top-up |
| Auto-exposure | Bridge AE, target unknown (about 119 DN estimated) | Phone AE | — | **Missing;** a digital-gain AE emulation is possible |
| Exposure and motion blur | Varies with AE, ≤ 10 ms | Pinned at 8.000 ms in the capture path; **manual exposure and ISO proven on the lab forced path** (0.1–9.5 ms at 100 FPS) | Step 1 results | **Controllable (lab)**; not yet wired into the capture path |
| Shutter | Global | Rolling, 5.6–6.0 ms skew | 3a, RAW metadata | **Not corrected** (3f gyro rotation correction not built) |
| Output encoding | MJPEG, quality about 85 (estimate), or Y8 | H.264, 20 Mbps, neutral chroma | — | **Different artifact class;** no Y8 or MJPEG output |

**Offline RAW path** (`tools/raw-emulate.py`): linear source, phone shading
divided out, plus geometry, vignetting, PSF, AE, noise, gamma and sharpening,
so it covers most of the rows marked missing above. Unproven: no real
sequence has been emulated, the numpy path is untested, and rolling
shutter, NIR and exposure are the same physical gaps.

**What is left to prove "decent" (T1 + T2), in order of value per effort:**

1. **Manual exposure on the lab forced high-speed path: DONE, it works
   (2026-11-18; logs `test-logs/3r_e*.log`).**
   - The run used the RAW probe with `qualcomm_hidden` at 100 FPS on
     camera 2, with `--el raw_exposure_ns N --ei raw_iso N` (AE off). The
     probe now keeps the AE frame-rate range, which high-speed request
     lists require, and uses the planned 10 ms frame duration.
   - Every frame reported exactly the requested exposure and ISO, at
     100.000 FPS with 0 failures.
   - The RAW signal proves the sensor really changed. Green signal above
     black (64.1):

     | Setting | Signal above black | Ratio to 8 ms / ISO 4000 | Expected |
     | --- | --- | --- | --- |
     | auto (8 ms pinned, ISO 4,169–4,392) | 28.1 DN | — | — |
     | 8 ms, ISO 4000 | 26.5 DN | 1.00 | 1.00 |
     | 4 ms, ISO 4000 | 13.3 DN | 0.50 | 0.50 |
     | 2 ms, ISO 4000 | 6.6 DN | 0.25 | 0.25 |
     | 8 ms, ISO 1000 | 6.5 DN | 0.245 | 0.25 |
     | 9.5 ms, ISO 4000 | 32.0 DN | 1.21 | 1.19 |
     | 0.1 ms, ISO 4000 | 0.4 DN | 0.015 | 0.012 |

   - The 0.1 ms request comes back as 98,958 ns, which is 19 lines of
     5.21 µs (1,920 lines fill the 10 ms frame): the exposure resolution.
   - Exposure is no longer a physical limit on the lab path. The OV9281's
     whole range up to the 10 ms frame time is reachable, so motion blur
     and AE can be matched.
   - Follow-up: wire exposure and ISO into the capture path's
     `qualcomm_hidden` requests as profile-driven AE emulation (choose the
     exposure and gain the Arducam's AE would, from the scene). The same
     sensor feeds the ISP stream, so it applies to the encoded video. Not
     yet checked on the encoded video itself.
2. **3d live photometric pass**, generic and profile-driven (now with real
   exposure control, step 1):
   - linearize with the reported 256-point tone curve;
   - mono weights in linear light;
   - vignetting;
   - PSF blur, plus counter-blur for the phone's sharpening;
   - AE emulation by digital gain to `aeTarget`;
   - gamma, sharpening, 8-bit.

   The GPU cost is well under 1 ms. The offline tool is the reference
   implementation.
3. **Golden-image test for T1 on the shaders.** Push a synthetic source
   (the existing test pattern plus a grey ramp) through the GPU stage, read
   the output back, and compare it with the Python reference within ±1 DN.
   This proves the shaders implement the model, with no camera in the loop.
4. **Camera-in-the-loop T1 checks**, each producing an evidence line:
   - checkerboard video → OpenCV calibration of the emulated output, which
     must recover fx ≈ 914, cx, cy, k1 ≈ −0.10 within tolerance;
   - a flat field (a white screen) → output vignetting ratio about 0.60;
   - a step chart or exposure ramp → output tone curve equal to the
     profile's gamma.

   These need OpenCV and numpy on the PC (not installed).
5. **Phone noise curve from RAW** (a static scene, 50 RAW10 frames per ISO
   step, per-pixel temporal variance against mean), so the live and
   offline paths add only the noise the phone does not already have.
   Measure the ISP output's residual noise the same way.
6. **Output fidelity option:** a high-bitrate or lossless-ish H.264, or a
   Y8 frame dump, so the encoder's artifacts are not mistaken for the
   camera's. MJPEG q85 can be produced offline from Y8.
7. **T2 sensitivity sweep (3g):** record the profile's uncertain
   parameters across their ranges and run an in-repo AprilTag/ORB stand-in
   until the downstream teams run their own pipelines. This ranks what to
   calibrate first.
8. **State the limits in the UI (3e; part of the coming UI overhaul):**
   uncalibrated, NIR, rolling shutter, exposure, corner coverage.
9. **Strategic alternative to steps 2 and 5:** RAW-sourced live emulation
   (checkpoint item B3). RAW10 already streams at exactly 100 FPS beside the
   encoder. Unpacking it on the GPU (15.7 MB per frame, 1.57 GB/s upload)
   bypasses the ISP's tone curve, denoising and sharpening entirely, which
   the ISP path can only approximate. A one-day spike decides it.

Then T3 needs the B0332 and the downstream teams; see "Needs the user".

**Broadening toward datasheet-driven custom cameras** (the user's next goal
once the OV9281 is decent) reuses steps 2–4 directly:
- every new 3d stage is a profile parameter;
- the golden test and the T1 checks are profile-agnostic;
- the profile model already carries basis and confidence per value.

What broadening adds:
- a datasheet → profile interpreter (FOV from focal length and sensor size,
  pixel pitch → noise scale, dB figures → full well and read noise, frame
  rate and readout → shutter);
- profiles for other sensors;
- a profile editor in the new UI.

### Zoom below 1x (2026-11-17)

- Only logical camera 0 goes below 1x: `zoomRatioRange=[0.67, 20.0]`. It
  switches to the ultrawide (camera 3, 94.7°). The physical cameras 1–4
  are all `[1.0, 10.0]`.
- **Logical camera 0 in a constrained high-speed session hangs the camera
  service.**
  - Zoom 0.6 (below the advertised minimum) failed with 10 capture failures.
  - Zoom 1.0 and 0.67 then got no results. The camera never reported
    closed, and the next opens stalled for 1–2 minutes until the service
    recovered on its own.
  - Camera 0 is now recorded as `FAILED_REPRODUCIBLE`.
- **The logical camera itself is the cause, not the zoom.** Z5 (camera 0 at
  120 FPS public, no zoom key) hung the same way. This phone's camera 0
  advertises constrained high speed but cannot run it.
- The Play catalog's `backendPreferredCamera=0` is **not** a trap, despite
  what this note said earlier. Default selection has always ranked untested
  logical multi-cameras below physical ones (`ModeCatalog.preferredMode`,
  tested). Seen 2026-11-18: Play reports `backendPreferredCamera=0` and
  picks camera 2 at 120 (CODE_REVIEW P2-C3).
- Sub-1x zoom in high speed is unavailable on this phone through camera 0.
  Regular-session (≤60 FPS) zoom below 1x on camera 0 is untested.
- For wide-angle emulation, physical camera 3 directly is the dependable
  route: 120/240 FPS public high speed and 30 FPS RAW. Its 94.7° field of
  view covers the OV9281's 70° plus distortion completely. 3c's camera
  model handles any source FOV.

### Frame-rate table → selectable modes (assessed 2026-11-17)

The public catalog already offers everything in the public high-speed table:
- cameras 0 and 2: 120 FPS at 3840x2160, 3840x1608, 2580x1080, 1920x1080,
  1280x720, 720x480 and 640x480, and 240 FPS at 1920x1080, 1280x720, 720x480
  and 640x480;
- cameras 3 and 4: 120 and 240 FPS at 1920x1080, 1280x720, 720x480 and
  640x480.

**Correction (2026-11-18):** the advertised **240 FPS modes do not work on
this phone**. **Now detected automatically:** a direct-path run that delivers
under 75% of its rate is stored failed (`rate-collapse`, CODE_REVIEW P2-C4).
Play 1280x720@240 measured 30.36 FPS and is now marked failed in the catalog. Through the app's normal public path they deliver 30 FPS
(direct) or 7.5 FPS (GPU), so they should not be offered as working modes.
They should be marked unqualified once a run fails, or hidden on this device
until P5 finds the gate. See P1, "240 FPS is broken".

The vendor tables add exactly one new selectable rate:
- **480 FPS at 1280x720 and 1920x1080 on the main camera** (IDs 0 and 2).
- It should appear in the lab catalog as an *experimental, unqualified* rate
  only after a P5 route has worked. Until then a "480" chip would only
  produce a failed session.

Nothing else is new:
- No new sizes: the HFR configurations reuse the public sizes.
- `CustomHFRFpsTable` and `com.oplus.available.stream.fps.ranges` cap
  regular sessions at 60 and 30 FPS.
- The ultrawide and tele modes (1920x1080@240 and 2048x1152@240) match what
  is already offered.
- The sensor-mode table (2048x1152@240/480, 4096x2304@120, 3840x2160@120) is
  the readout behind the existing modes. It is worth showing as mode detail,
  not as new choices.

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

- **P1: RAW (or linear) data at high frame rates. Achieved at 100 and 120
  FPS (2026-11-18):** RAW10 at 4096x3072 streams in a constrained high-speed
  session:
  - at exactly 100.000 FPS via the `qualcomm_hidden` plan (10 s, every gap
    10.000 ms, 0 failures), and records to app-private storage at the full
    rate;
  - at exactly 120.000 FPS via the public range (20 s, 0 failures).

  Both use the lab forced path; details below. Next: a first-class capture
  mode, P3 offline emulation, and pushing past 120.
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
  - Their value types, from the typed dump (`test-logs/3b_caps_types.txt`):
    - `EnableIdealRAW`: `byte[]`
    - `RawCbSourceType`: `int[]`
    - `McxRawCallbackInfo`: `byte[]`
    - `com.qti.chi.rawcbinfo.IdealRaw` and `.RawSize`: `byte[]`
    - `com.oplus.skiprawstream.list`: `int[]`
    - `com.oplus.isShortRaw`: `byte[]`

    The experiment can now set correctly typed values. Start with
    `EnableIdealRAW=[1]` in a regular session that has a RAW output, then
    the same in a high-speed session.
  - **RAW probe results** (`--ez raw_probe true`, lab, 6 s each, 2026-11-17;
    logs `test-logs/3p_r*.log`):

    | Run | Result |
    | --- | --- |
    | Camera 2, `RAW_SENSOR` | **4096x3072 at 29.84 FPS.** 2×2 binned from the 8192x6144 sensor (`rawBinning=true`). 10-bit, black level 64, white level 1023. Occasional single drops (66 ms gaps). 25 MB DNG saved to the app's private files. |
    | Camera 2, `RAW10` | Same cadence. Every image delivered; the packed format is cheaper to consume. |
    | Camera 2, manual 2 ms / ISO 800 | Exact: `exposureNs=1999999`, `iso=800`; the frame duration stays 33.3 ms. **Manual exposure works in RAW sessions**, which high-speed sessions forbid. |
    | Camera 2, high-speed session (type 1) | Rejected inside the app process before configuring: `IllegalArgumentException: Surface format(32) is not for preview or hardware video encoding!` (`SurfaceUtils`). |
    | Camera 2, `EnableIdealRAW=[1]` | Fatal camera device error 4. |
    | Camera 2, `RawCbSourceType=[1]` | No visible effect, and no vendor RAW-callback results. |
    | Camera 3 (ultrawide), `RAW_SENSOR` | 4096x3072 at 29.67 FPS. |

    **Usable RAW today:** 30 FPS at 4096x3072 with manual exposure, on every
    rear camera. That is enough to start P3 (RAW → emulation, offline) and
    to make the P2 measurement. The probe already logs per-channel R/Gr/Gb/B
    means and per-channel brightest-pixel positions, so an IR remote in
    frame gives its channel mix directly.

  - **RAW in a high-speed session, past the in-app check** (lab
    `ConfigureOnlyProbe`, 2026-11-17; logs `test-logs/3p_k*.log` and
    `test-logs/3p_s*.log`):

    | Test | Result |
    | --- | --- |
    | K1–K4, configure only (`configureStreamsChecked` via HiddenApiBypass, camera 2) | The service and HAL **accepted** all four: 1280x720 preview-type alone in high speed; **RAW 4096x3072 + 1280x720 in high speed at `[240,240]`**; RAW alone in high speed; RAW + 1280x720 in a regular session. The `Surface format(32)` rejection is purely app-side. |
    | Reconfigure an open high-speed session to add RAW | HAL error `-38` (Function not implemented). RAW must be in the first configuration. |
    | 1280x720 `PRIVATE` `ImageReader` with no video or preview usage, high speed | HAL error `-38`. High-speed configurations need a preview or video consumer. With `USAGE_VIDEO_ENCODE` it is accepted. |
    | Configure RAW + 1280x720, then wrap it in the framework's high-speed session class (constructed via reflection) | The session object works and reports `onConfigured`. Assigning it to `CameraDeviceImpl.mCurrentSession` is refused on this build (field type mismatch), so that link is skipped. |
    | S7: that wrapped path with 1280x720 only (control) | Streams, but at 7.5 results/s (133 ms apart, burst of 4, 33.3 ms frame duration), not 240. The hand-built path does not yet get the HAL's HFR batching. |
    | **S8: wrapped path with RAW_SENSOR + 1280x720** | **Every capture failed:** 56 failures and 112 lost buffers, 0 frames of either stream. |
    | S9: the same with RAW10 | Every capture failed: 88 failures and 176 lost buffers. |

    The first reading of these runs ("the HFR pipeline has no RAW port") was
    **wrong**. The 7.5/s control and the RAW failures above were all at
    240 FPS, and **this phone's 240 FPS mode is broken for any app**: see the
    next table.

  - **Fixing the control, then RAW at 120 FPS** (2026-11-18; logs
    `test-logs/3p_n*.log`, `test-logs/3p_s1[0-3]*.log`,
    `test-logs/3p_main_public240*.log`):

    | Run | Result |
    | --- | --- |
    | N1/N2: public path, video-usage reader or encoder only, 240 | 7.5 results/s. Same as the forced path, so the bypass was not the cause. |
    | N5: public path, preview-usage reader + encoder, 240 | 30.5 FPS: groups of 4 frames 4.166 ms apart every 133 ms; 33.3 ms reported frame duration. |
    | **Main app, public 240, 1280x720, camera 2 (direct)** | **30.49 FPS**, the same groups. No earlier log had ever run 240. |
    | Main app, public 240, GPU path (one output, batch 8) | 7.5 FPS. |
    | N6: public path, preview reader + encoder, **120** | **120.000 FPS**, 8.333 ms frame duration, 0 failures. |
    | N7: forced path, same outputs, 120 | **120.000 FPS**, 0 failures. The forced path is sound. |
    | S10: forced path + **RAW_SENSOR** 4096x3072, 120 | **RAW at 112 FPS mean**, minimum gap 8.333 ms. The gaps came from the probe's own synchronous statistics. 2 failures, 6 lost buffers. Plausible RAW values (black 64, scene 70–85 DN). |
    | **S11: forced path + RAW10, 120, 6 s** | **120.000 FPS**, every gap 8.333 ms, 0 failures, 0 lost buffers. |
    | S12: forced path + RAW_SENSOR, 120, 15 s | Ran about 12 s at speed, then fatal camera error 4. 16-bit RAW at 120 is about 3 GB/s. |
    | **S13: forced path + RAW10, 120, 20 s** | **2,394 RAW frames at 120.000 FPS**, every gap 8.333 ms, 0 failures, 0 lost buffers. Thermal status 0, battery 30.5 °C. Preview and encoder ran alongside. |

    **What works:** RAW10 at 4096x3072, 120 FPS, sustained, in a constrained
    high-speed session, alongside a 1280x720 preview and encoder. It needs:
    - RAW in the *first* configuration (lab `configureStreamsChecked`);
    - the framework's high-speed session class wrapped around that
      configuration;
    - RAW added to the generated burst.

    The forced path needs a preview-type (or video-usage) private output.
    App result callbacks arrive once per 2-request batch; the RAW images
    themselves arrive for every frame. The `mCurrentSession` link is still
    unset (field type mismatch), so device idle and close callbacks do not
    reach this session.

    **240 FPS is broken on this phone for third-party apps.** The advertised
    240 modes deliver 30 FPS groups, or 7.5 FPS with one output, through the
    fully public path. The symptom matches the 480 probe: the sensor runs
    fast inside each batch, but requests are paced at 30 per second. A
    likely cause is that Oplus gates HFR above 120 FPS. The session keys
    include `com.oplus.camera.mode` and `com.oplus.is.sdk.camera.package`,
    which typically select the OEM camera app's slow-motion mode or
    allow-list packages.

  - **RAW at exactly 100.000 FPS through the Qualcomm backend, with
    recording** (2026-11-18; logs `test-logs/3q_q*.log`). Read this first
    when resuming P1 work.

    How it works:
    - The RAW probe's forced path takes the capture backend's own
      high-speed plan (`--es capture_backend qualcomm_hidden --ei raw_fps 100`).
    - That plan is: session and request range `[60,120]` (the advertised
      range containing 100), the dynamic-FPS session key with stepping off,
      `disableFPSLimits`, the calibrated
      `overrideSensorFrameDuration=10005157`, and the post-validation
      rewrite of every generated request to `[100,100]`.
    - RAW is added to the burst last.

    | Run | Result |
    | --- | --- |
    | Q1 (first try): RAW10, live statistics on the camera thread | Exact 10 ms spacing, but 88 FPS (6 failures, 22 lost buffers). The cause was synchronous RAW10 statistics, ~0.3 s per sample. |
    | **Q1b: RAW10, statistics off-thread on a copy, 10 s** | **991 frames, exactly 100.000 FPS, every gap 10,000,000 ns (min = max), 0 failures, 0 lost buffers.** Preview and encoder alongside; reported frame duration 10.000 ms. |
    | Q2b: RAW_SENSOR (16-bit), 6 s | 98.8 FPS, 0 failures, one 60 ms gap. A 25 MB DNG written from inside the 100 FPS session. |
    | **Q3: RAW10 recording, 100 frames** | **100/100 written**, consecutive timestamps exactly 10 ms apart, all 100 with metadata (exposure, ISO, frame duration). 1.57 GB. Disk write 2,160 MB/s, sustained wall throughput 1,587 MB/s; the stream stayed at 100.000 FPS with 0 lost buffers. |

    Continuous RAW10 at 100 FPS needs 1,573 MB/s. That is at the measured
    write throughput, so long recordings are borderline: test 300+ frames
    next.

    The commands (lab build, airplane mode on, camera 2):

    ```
    BASE = --ez raw_probe true --es capture_backend qualcomm_hidden --ez raw_force_hs true
           --ei raw_session_type 1 --es raw_private_size 1280x720
           --ez raw_private_encoder true --ei raw_fps 100 --es raw_camera 2
    (The logged runs also passed `--es raw_private_usage preview`. Preview usage
    is now the only one, and the extra is gone: CODE_REVIEW P2-A2.)
    stream + stats:  BASE --es raw_format raw10 --ei raw_seconds 10
    record:          BASE --es raw_format raw10 --ei raw_seconds 4 --ei raw_record_frames 100
    16-bit + DNG:    BASE --ei raw_seconds 6
    120 FPS public:  same without capture_backend, with --ei raw_fps 120
    ```

    `tools/run-capture.ps1 -Serial REDACTED-SERIAL -Flavor lab -Extras "..."`
    runs any of these.

    Where things are:
    - Sequences go to `files/raw/seq_<millis>/` in the lab app's private
      storage: `header.txt` (format, size, CFA, white level, black pattern,
      backend, plan), `frames.csv` (index, sensor timestamp, strides, bytes,
      exposure, ISO, frame duration), and `frame_NNNNN.raw` (plane 0 as
      delivered, RAW10 row stride 5120).
    - Each recording deletes the previous sequence. DNGs from the probe
      sit in `files/raw/`.
    - On the phone now: `seq_1794990202015` (Q3, 1.57 GB) and five DNGs
      (~25 MB each).
    - To inspect them: `adb shell run-as com.sam6fa50.protocam.lab ls -l files/raw/`.
      Copying frames to the PC is a deliberate step: they are camera
      footage.

    Offline conversion:
    `python tools/raw-sequence-convert.py SEQ_DIR [OUT] [--max-frames N]`
    writes 16-bit mosaic PGMs plus half-size mono previews. Pure Python;
    numpy is used when installed. `--self-test` checks the unpacker against
    the app's `Raw10Test`.

    Code:
    - `RawProbe.kt`: forced and public paths, backend plan, off-thread
      statistics and DNG.
    - `RawSequenceRecorder.kt`: writer thread, header and CSV, newest
      sequence only.
    - `Raw10.kt`, `Raw12.kt` (with `RawFormats`): unpack and pack, tested.
    - `RawStats.kt`: one sampler core for RAW_SENSOR, RAW10 and RAW12.
    - `RawSequence.kt` (pure, tested): per-frame metadata, cadence and gap
      analysis, storage and pool limits. `RawSequenceHeader.kt`: the header.
    - Lab: `LabCameraHooksImpl.kt`, formerly `ConfigureOnlyProbe.kt` (`configureStreamsChecked`, session
      wrapping, `mSurfaceSet` target add), with `ExactRangeMutation` used
      via `QualcommCaptureBackend.finalizeGeneratedRequests`.

  - **RAW10 pipeline hardened (2026-11-18; device-checked, results below).**

    Recorder (`RawSequenceRecorder`):
    - Every image is copied into a preallocated direct buffer and released
      at once, so storage can no longer starve the camera. Before, recorded
      images stayed open until written.
    - Stream mode keeps the first N arrivals. If the disk falls behind and
      no buffer is free, the frame is dropped and listed in `drops.csv` with
      its reason; the stream keeps its rate. `raw_record_buffers` sets the
      pool (default 16, about 255 MB for RAW10).
    - Ring mode (`--ez raw_record_ring true`) keeps the newest N frames in
      memory and writes them when the probe ends ("save the last N"). The
      window is gap-free whatever the disk speed. N is capped by a 1.2 GB
      memory budget: 75 RAW10 frames, 0.75 s at 100 FPS.
    - The pool is `SharedMemory` (ashmem). ART counts
      `ByteBuffer.allocateDirect` against the app's 256 MB Java heap, which
      stopped the first ring at 16 buffers.
    - A recording run stops the burst and drains for 300 ms before closing,
      so the last frames' results (metadata) arrive.
    - N is cut to the phone's free space minus a 2 GB reserve (the
      `raw_record_frames` cap went from 600 to 12,000).
    - `frames.csv` adds per-frame rolling-shutter skew, dynamic black level,
      WB gains and focus distance.
    - `header.txt` adds what offline work needs without the phone: physical
      size, arrays, focal length, aperture, lens intrinsics and distortion,
      colour transforms, forward and calibration matrices, illuminants,
      exposure and ISO ranges, and the recorder's own settings.
    - `summary.txt` holds the summary and the cadence (gaps, missing frames).

    Probe:
    - One `QUAL kind=raw` evidence line per run: mode, cadence against the
      plan, failures, lost buffers, recorder drops, the recording summary,
      the device state, and a verdict (`clean`, `lossy`, `failed`,
      `no-frames`). `run-capture.ps1` now prints it and the `RAW` lines.
    - `--ez raw_shading_map true` asks for the lens shading map and saves the
      first one as `lens_shading.csv`. RAW carries the phone's uncorrected
      vignetting.
    - The camera stops before a ring is written.

    Offline P3 emulator, `tools/raw-emulate.py` (with the shared reader
    `tools/rawseq.py`), turns a sequence into an OV9281-style Y4M mono video
    at the recorded rate:
    - mono in 2x2 quad space (2048x1536 from 4096x3072, no demosaic, no
      white balance);
    - the app's `CameraModel.target` geometry against the phone lens
      (intrinsics and distortion from the header, else a pinhole);
    - phone shading divided out when recorded, then OV9281 vignetting, PSF,
      AE (locked, tracking, or fixed);
    - optional Poisson–Gaussian noise with seeded PRNU/DSNU;
    - 10-bit quantization, gamma, sharpening.

    `emulate.txt` records every value used. The self-test passes without
    numpy. `EmulationProfileSyncTest` keeps the script's profile copy equal
    to `EmulationProfiles.OV9281_B0332`.

    Bug found and fixed on the way: `CameraModel.target` scaled the principal
    x with the output width but left y absolute. Any output height other
    than the profile's 720 (640x360, say) got the wrong vertical centre. Both
    are now scaled; there's a test.

    Known gaps:
    - `--noise` adds the OV9281's full noise on top of the phone's own; a
      "top-up" needs the phone's photon-transfer curve (checkpoint item C3).
    - Rolling shutter is not corrected (the skew is recorded).
    - PSF is uniform (`psfSigmaCorner` unused).
    - The pure-Python path takes about a minute per full frame; numpy makes
      it seconds (not installed on this PC, so the numpy branch is untested).

    **Device results** (2026-11-18, lab build, airplane mode, USB power,
    camera 2, thermal status 0 throughout; logs `test-logs/3r_*.log`; BASE
    as above):

    | Run | Extras after BASE | Result |
    | --- | --- | --- |
    | B1 sustained stream | `--es raw_format raw10 --ei raw_seconds 5 --ei raw_record_frames 300` | **300/300 written, 0 dropped, every gap 10.000 ms, verdict clean.** 4.72 GB; disk 2,006 MB/s, wall 1,571 MB/s (1,573 needed). |
    | B1b 10 s | `... --ei raw_seconds 11 --ei raw_record_frames 1000` | **1,000/1,000 written, 0 dropped, 0 gaps, clean.** 15.7 GB; wall 1,574 MB/s. Full-rate RAW10 recording holds for at least 10 s with the 16-buffer pool. |
    | B2 ring (first try) | `--es raw_format raw10 --ei raw_seconds 6 --ei raw_record_frames 75 --ez raw_record_ring true` | Only 16 buffers: the Java-heap limit (fixed with SharedMemory). The last 2 frames lacked metadata (fixed with the drain). |
    | **B2 ring** | same | **75/75 consecutive frames, all with metadata, 0 gaps, clean**; ring written at 3,592 MB/s. |
    | **B3 shading map** | B2 plus `--ez raw_shading_map true` | **The high-speed session delivers the map** (17x13), still 100.000 FPS with 0 failures. Corner gains are about 3.6–3.8 against 1.00 at the centre, so the phone's RAW corners get about 27% of the centre's light. That is far below the OV9281's estimated 60%, so the map is essential for P3. |
    | X0 control | `--ez raw_probe true --ez raw_configure_only true --es raw_format raw10 --es raw_size 4096x3072 --es raw_camera 2` | Configure returned true. |
    | **X1 RAW12** | same with `--es raw_format raw12` | **Refused** (configure returned false). |
    | **X2 unbinned** | same with `--es raw_format raw10 --es raw_size 8192x6144` | **Refused** on camera 2 in a plain session. The vendor list probably needs the stock app's high-resolution vendor mode, or logical camera 0, which wasn't tried because it hangs the service. |
    | **X3 RAW_PRIVATE at 100** | BASE `--es raw_format raw_private --ei raw_seconds 4` | **Streams at exactly 100.000 FPS, clean.** The plane's bytes are readable, but `getRowStride` throws (crashed the first recording; fixed: strides 0 = unknown). Each frame is exactly 15,728,640 bytes = 4096 × 3072 × 10 bits. |
    | **X3d layout check** | X3 vs RAW10, back to back, statistics on the phone | RAW_PRIVATE decoded as RAW10 gives **the same per-channel means as RAW10** (R 75.1, Gr 78.0, Gb 78.0, B 68.0) and the same bright spot at (2360, 1492). **On this phone in this mode, RAW_PRIVATE is MIPI-packed RAW10.** |

    The phone now holds only the last X3c sequence (5 RAW_PRIVATE frames).
    Each recording replaces the previous one. For offline P3, record a fresh
    B3-style ring sequence and copy it to the PC deliberately (it is
    footage), then run `python tools/raw-emulate.py SEQ_DIR`.

  - **RAWXY: what XY means, and what this phone offers (2026-11-18).**
    - **XY is the number of bits stored per pixel.**
      - RAW10 packs 10-bit samples, 4 pixels in 5 bytes.
      - RAW12 packs 12-bit samples, 2 pixels in 3 bytes.
      - RAW_SENSOR (often called RAW16) puts each sample in a 16-bit word.
      - RAW_PRIVATE is the vendor's own layout.
      - Depth cameras add RAW_DEPTH and RAW_DEPTH10.
      - The same naming comes from MIPI CSI-2, the sensor-to-SoC link, whose
        data types are RAW6/7/8/10/12/14/16/20.
    - The container is not the sensor's precision. That is
      `SENSOR_INFO_WHITE_LEVEL`: 1023 on every camera here, so a 10-bit ADC.
      RAW10 and RAW_SENSOR carry the same 10-bit values. RAW10 is 15.7 MB
      a frame against 25.2 MB for 16-bit, which is why RAW10 holds 100.000
      FPS and 16-bit only 98.8.
    - Advertised on all five cameras: RAW_SENSOR, RAW10 and RAW_PRIVATE, at
      full binned size only (4096x3072; 3280x2464 on the front camera).
      **No RAW12, no RAW14, no other sizes.**
    - Vendor hints, not yet explored:
      - `com.oplus.custom.support.raw.size` lists 8192x6144, 8192x4608,
        6144x6144 and 8192x3760. These are the unbinned (likely remosaiced
        Quad-Bayer) RAW sizes the stock app uses for high-resolution
        photos. Expect a low frame rate.
      - Bit-depth tags exist: `bayer_exposure.bitDepth`, `BitSwitchMode`,
        `BlackLevelOffsetBPPTag` and `LCRRawformat`.
    - **Device answer (runs X1–X3d above):** RAW12 and 8192x6144 are refused
      in a plain session, and RAW_PRIVATE is RAW10 under another label. RAW10
      is everything this sensor gives at speed.
    - **For emulation, RAW10 is the right container.** The OV9281's own ADC
      is 10-bit (RAW8/RAW10 over MIPI). RAW12 would only add information if
      the sensor ran a 12-bit mode, and no advertised mode does. Forced
      RAW12 at the binned size would most likely be the same 10 bits,
      repacked.
    - The unbinned 8192x6144 RAW is worth one configure test, but not for
      speed. It samples the scene twice as finely, which helps PSF and MTF
      measurement and geometry calibration (checkpoint items C2, C4).
    - Built for testing: `--es raw_format raw12|raw_private|raw16`,
      `--es raw_size WxH` (unadvertised sizes only on the lab forced or
      configure-only path), RAW12 statistics, and RAW12 in both tools.

  - **Next P1 steps:**
    1. Add a lab UI choice ("RAW10 sequence, 100 FPS") that launches the
       same path (device tests done above), and record RAW evidence in the
       qualification store.
    2. P3 on real data: emulate a recorded sequence, compare against the
       ISP-path emulation of the same scene, and use the offline tool as
       the golden reference for 3d's shaders.
    3. Get past 120 (also P5): set the Oplus session keys
       (`com.oplus.camera.mode`, the package key) to the values the stock
       camera uses for slow motion. Find those values in the declared vendor
       tags and in publicly available Oplus/ColorOS documentation, not by
       extracting the stock app. If 240 recovers, RAW at 240 follows on the
       same forced path.
    4. RAW from the HFR pipeline's own tap: the `RawCb*` / `IdealRaw`
       contract in publicly released CHI code, and `RAW_PRIVATE` as the
       stream format.
    5. Smaller or cropped RAW in regular sessions. The sensor modes include
       4096x2304@60 and 2048x1152@240 readouts, but no RAW stream size other
       than 4096x3072 is advertised. Try vendor crop and binning controls.
    6. Read the publicly released CHI code for the RAW-callback (`RawCb*`,
       `IdealRaw`) contract before setting more values: `EnableIdealRAW`
       crashed the HAL.
- **P2: NIR sensitivity of this phone's cameras.** **Some NIR response
  confirmed (user, 2026-11-17).**
  - Test: an IR TV remote's LED was easily visible as a faint purple spot
    on camera 2 in ProtoCam, and the other cameras saw it as well.
  - The wavelength was not measured. Consumer remotes are usually 940 nm
    (some 850 nm), so 940 nm is the working assumption.
  - The purple tint fits NIR leaking through the IR-cut filter and
    registering in the colour-filter dyes, mostly red and blue.
  - The magnitude is unknown. A remote LED is a bright point source, so
    seeing it shows that NIR leaks through. It does not show that a scene
    lit by NIR would image usefully.
  - The OV9281 has no IR-cut filter. Its QE(940)/QE(850) is only about 0.45,
    and yet it is still strongly NIR-sensitive.
  - Next:
    1. Measure the response in RAW (public RAW, 4096x3072 at 30 FPS):
       remote LED and a white reference, per CFA channel, on each camera.
    2. Then image a scene lit by an 850/940 nm illuminator, if the
       downstream teams use one.
    3. Decide whether the profile gets an NIR-leak term: P2 data feeding
       3d's RGB→mono fit.
- **P3: RAW photography merged with the transform pipeline.** Real time is
  not required. Running RAW captures (bursts or sequences) through the same
  emulation profile offline or on-device strengthens the app's purpose.
  **Offline path built (2026-11-18):** `tools/raw-emulate.py`, details under
  P1. Waiting for a real sequence; on-device RAW-sourced emulation is
  checkpoint item B3.
- **P4: Emulated camera preview.** Met by 3b for everything the photometric
  pass does: the preview draws from the recorded output texture. Originally:
  the on-screen preview should show the
  emulated output, not only the encoded file. High priority.
- **P5: 480 FPS. The sensor reads out at 480 FPS; delivery is still capped
  at 30 frames per second.** The HAL's own tables list it (3a): the main
  sensor's vendor `CustomHFRConfigurations` has 1280x720 and 1920x1080 at
  `[480,480]`, and its sensor-mode table has `2048x1152@480`. Only the public
  list stops at 240.

  **Probe results.** Only `qualcomm_hfr_probe` and `_fsm` remain in the
  build; the other variants below were removed after these results
  (CODE_REVIEW P2-A1). Lab backends `qualcomm_hfr_probe*`, camera 2, 1280x720,
  10 s each, 2026-11-17; logs `test-logs/3b_h*.log`):

  | Variant | Result |
  | --- | --- |
  | Base: session `[480,480]`, burst generated from `[240,240]` (4 requests, preview + encoder), each request rewritten to `[480,480]` | The session configured and streamed with 0 failures. **Frames inside each group are exactly 2,083,333 ns apart (1/480 s)**, with 2.078 ms exposure. But only groups of 4 arrive, every 133 ms: 30 frames/s, and the result reports a 33.3 ms frame duration. |
  | `_x2` (8-request burst) | Groups of 8 every 266 ms: still 30 frames/s, plus 25 lost buffers. |
  | `_x4` (16 requests, = 480/30) | Fatal camera device error (error 4) within 0.6 s. |
  | `_vd` (Qualcomm `disableFPSLimits` + `overrideSensorFrameDuration` = 2,083,333 ns) | Every capture failed; no results. |
  | `_vd_x4` | Every capture failed; no results. |
  | `_fd` (public `SENSOR_FRAME_DURATION` = 1/480 s) | Same as the base probe; the key is ignored. |
  | `_fd_dyn` (`_fd` plus the dynamic-FPS lock) | Same as the base probe. |
  | Base through the GPU path (one output, so the framework builds 8-request batches) | Uniform 33.3 ms spacing: plain 30 FPS, no 480 FPS groups. |

  **Reading:** the session parameter does get a 480-capable readout mode
  (the 2.083 ms in-group spacing is the 480 FPS line timing). But the HAL
  paces requests at 30 per second, so it isn't running its HFR batch
  pipeline for this configuration. "Burst at 480" (4 consecutive 1/480 s
  frames per group) already works and may be useful for short-event
  capture.

  **Next routes, in order:**
  1. `sessionParameters.ForceSensorMode` (`byte[]`) and
     `SensorModesInConfig` (`byte[]`), to pin the 480 mode explicitly.
     **Built** as `qualcomm_hfr_probe_fsm` (`ForceSensorMode=[23]`, the
     2048x1152@480 table position). **Not run yet:** the camera service was
     stalled by the camera 0 tests both times it was attempted.
  2. The per-pipeline `UsecaseFPS` / `Batch` properties (`byte[]`).
  3. Read the publicly released CHI use-case selection on CodeLinaro to see
     how the HFR batch size is derived. The 5th column of
     `CustomHFRConfigurations` is 1 for every row, possibly a batch maximum.
  4. The lab `SessionConfiguration` operating-mode integer (vendor modes
     start at 0x8000), instead of the public high-speed mode.

  Budget: at 480 FPS a frame is 2.08 ms. The split GPU stage's encoder path
  (geometry plus encoder pass) is 0.39 ms of GPU time, but CPU-side frame
  time averages about 2 ms. A 480 output would need the preview skipped and
  the passes fused when the photometric pass does nothing.
- **P7: RAW12 (set aside by the user, 2026-11-18).**
  - Plan: reverse-engineer the Oplus camera stack for it, later. That
    reverses the earlier "no extracting the stock app" stance, by the user's
    choice.
  - Facts to weigh first:
    - every camera reports white level 1023, so a 10-bit readout;
    - RAW12 at the binned size was refused (X1);
    - RAW_PRIVATE turned out to be RAW10.
  - RAW12 adds information only if the sensor has a 12-bit mode (often a
    still or HDR mode). Look for such a mode in the sensor-mode table before
    investing.
- **P6: Arbitrary frame-rate capture.** For later; the backend, profile, and
  catalog refactors were designed to allow it.

## Checkpoint after RAW (2026-11-18): what the visual data can be used for

Everything still planned, grouped for the decision. Items are not ordered
within groups.

**A. Finish and prove the RAW path (P1):**
- A1. ~~Device test plan~~ done (2026-11-18): 1,000-frame sustained
  recording clean, ring clean, shading map delivered, RAW12 and unbinned
  sizes refused, RAW_PRIVATE = RAW10. Left open: unbinned RAW through
  camera 0 or the vendor high-resolution mode.
- A2. Lab UI mode "RAW10 sequence" and RAW entries in the qualification
  store.
- A3. Past 120 FPS: Oplus session keys (`com.oplus.camera.mode`, package
  key), with values from declared tags and public documentation.
- A4. The HFR pipeline's own RAW tap (`RawCb*`, `IdealRaw`,
  `RAW_PRIVATE`), after reading the public CHI code (`EnableIdealRAW`
  crashed the HAL).
- A5. Smaller or cropped RAW (vendor crop and binning) for higher rates and
  less bandwidth.
- A6. Loose ends:
  - 16-bit RAW at 120 fails after about 12 s;
  - `mCurrentSession` stays unset;
  - the `qualcomm_hfr_probe_fsm` 480 variant was never run;
  - the Play catalog prefers camera 0, whose high-speed session hangs the
    camera service.

**B. Emulation quality (the main purpose):**
- B1. P3 on real sequences, and the offline tool as the golden reference.
- B2. 3d photometric pass on the GPU, matching the offline tool:
  linearization from the reported tone curve, vignetting, PSF, gamma,
  sharpening.
- B3. RAW-sourced live emulation: unpack RAW10 in a shader (quad mono →
  geometry → encoder) instead of starting from ISP output. RAW already
  streams at exactly 100 FPS beside the encoder, so this removes tone-curve
  guessing entirely. The cost to measure is a 15.7 MB upload per frame.
- B4. Rolling → global shutter: the per-frame skew is now recorded; offline
  correction first.
- B5. 3e product surface: state coverage, the corner limit (barrel
  distortion pushes the corners outside the phone's view; about 4% of
  output pixels in the synthetic self-test) and the uncalibrated status in
  the UI.

**C. Measurement (turning visual data into numbers):**
- C1. P2 NIR: record the IR remote and a white reference in RAW, per CFA
  channel, on each camera. This decides an NIR-leak term in the mono
  weights.
- C2. Phone optics: PSF/MTF from a slanted edge, lens shading maps, and
  distortion against the declared intrinsics. The 8192x6144 RAW helps if
  X2 configures.
- C3. Phone noise: photon-transfer curve from RAW (read noise, gain, PRNU),
  so emulated noise is only the top-up beyond what the phone already adds.
- C4. With a real Arducam B0332: calibrate the profile (v2, calibrated) and
  run the downstream-task equivalence checks (AprilTag pose, feature
  tracking, optical flow, detection).

**D. Capability frontiers:**
- D1. P5 480 FPS: the ForceSensorMode run, `UsecaseFPS`/`Batch`, CHI
  use-case selection, the vendor operating mode. "Burst at 480" (groups of
  4 frames 2.083 ms apart) already works for short events.
- D2. P6 arbitrary frame rates.
- D3. RAW from the other cameras (ultrawide 3, tele 4; BGGR), for other
  fields of view.

**E. Product and generality (end goal: emulate various cameras):**
- E1. More emulation profiles beyond the OV9281, with the profile file
  format documented. Both tools take any profile through `--profile`.
- E2. The frame-rate table's selectable-mode icons (assessed earlier).
- E3. Datasets: paired phone RAW, ISP output and emulated sequences, as
  training or test data for downstream teams.

Needs the user (outside the code):

- Buy an Arducam B0332 (the no-microphone variant) for calibration and
  validation; one day on a Linux PC with `v4l2-ctl` settles the frame rate,
  crop placement, exposure default, and timestamp validity.
- Ask the downstream teams which SKU/filter they use, under what lighting
  (any IR?), and at what exposure and frame rate their pipelines were tuned.

Known physical limits (stated in the UI and docs): NIR response present but
attenuated and unmeasured (P2: an IR remote is visible on every camera; no
IR colour filter is reported), no true
global shutter under fast motion, no hardware trigger/strobe timing, motion
blur set by the phone's auto-exposure.

## Downstream handoff: blinking-beacon capture (received 2026-11-19)

Source: a handoff from the `dbvf_beacon_detect` project. ProtoCam lab is its
field camera until the OV9281 arrives, so its spec takes priority alongside
emulation. ProtoCam's rules still win: lab first, Play stays pure and
audited, honest loss reporting, and no phone screenshots.

How it overlaps with emulation:
- the fixed tone curve in the CV preset makes linearization known (3d);
- the Y8 burst is roadmap step 6 (output fidelity);
- the calibration capture feeds the checkerboard T1 check;
- the IMU log is the input to rolling-shutter correction (3f).

| Item | What | Status | Depends on |
| --- | --- | --- | --- |
| P0-1 | CV capture preset (encoder plus ISP, applied values logged) | **Device-checked 2026-11-19** (EXPERIMENTS.md, `p01_cv_b`): LOST 0 in airplane mode, NR, edge and EIS off, sampled sRGB curve honoured, 3A held, one keyframe, bitrate ratio 0.933. Open: OIS stays ON, AWB lock not reported, AF lock follows whatever is near (use `focus_diopters 0` for distance) | — |
| P0-4 | Per-take sidecar JSON, per-frame CSV, labels | **Device-checked 2026-11-19** (`p04_take`; the take was cut to 2.2 s by a phone alarm): 4 files, 222/222 frames matched, clock realtime, joined with no offset; drop provenance per gap (part of P0-2). 60 s takes `p04_take60b` and an unplanned one: 6,001/6,001 and 5,998/5,998 frames matched, 0 missing, IMU joined. One 60 s take (`p04_take60`) failed to finalize (missing SPS/PPS, cause open; fallback and log line added) | P0-1 (keeps per-frame results) |
| P0-2 | Drop provenance (HAL skip vs GPU-stage drop) and fewer GPU drops | **Code done 2026-11-19, not run on the phone**: per-gap provenance in the sidecar (P0-4), per-phase GPU timing with slow-frame causes in QUAL and `GPU slow frame` lines, `glFinish` removed from the hot path, test stalls via `gpu_stress_ms`/`gpu_stress_every` | GPU split (P2-S3, partly done) |
| P0-3 | Lossless Y8 burst from the GPU path; RAW10 ROI ring | after P0-2 | GPU split; recorder design reused |
| P1-3 | IMU log on the sensor clock | **Device-checked 2026-11-19**: gyro and accelerometer at about 470 Hz on the camera's clock; the first 30 ms of frames predate the log (no pre-roll) | — |
| P1-4 | Calibration capture helper | with P0-4 | P0-1 plus sidecar |
| P1-2 | GPU-path file-size inflation | device measurement only | P0-1 (take bitrate line) |
| P1-1 | ESP32 beacon BLE bridge | **decision**: lab-only? needs the Bluetooth permissions | firmware flashed |
| P2-1 / P2-2 | On-device lock-in, MJPEG emulation | design note only, later | P0 done |

**P0-1 as built** (`cv/CapturePreset.kt`, `cv/IspControlApplier.kt`,
`cv/IspAudit.kt`, `EncodedTakeStats.kt`, plus `EncoderSettings` from the
beacon session):

- **Turning it on:** `--es capture_preset cv`, or the CV capture switch in
  Settings, which is persisted. Every explicit `encoder_*`, `exposure_ns`,
  `iso`, `focus_diopters` or `tone_curve` extra wins field by field.
- **Encoder:**
  - 0.6 bits per pixel per frame (61.4 Mbps at 1280x800 and 100 FPS),
    clamped to the codec's advertised range, and logged if clamped;
  - a keyframe only at the start of the take;
  - AVC High, CBR, no B-frames;
  - `KEY_VIDEO_QP_MAX`, `_I_MAX` and `_P_MAX` set to 22.
- **Take log:** each take logs `Take encoded`: samples, bytes, measured vs
  requested vs negotiated bitrate (and their ratio), and the keyframe
  sample indices.
- **ISP controls:** noise reduction OFF, edge OFF, hot pixel FAST, shading
  FAST, EIS and OIS OFF, and the tone map set to the sRGB preset curve. Each
  is set only if the camera advertises the mode, and the `ISP controls
  requested` line says which were skipped. Without manual values, AE, AWB and
  AF converge for 3 s, then the burst is resubmitted with AE and AWB locked
  and AF off at the converged distance.
- **ISP audit:** it keeps per-frame results for the whole session and logs
  `ISP audit (result|take)`. That line gives the per-frame mode counts
  reported for NR, edge, EIS, OIS, tonemap, AE, AWB and AF, and the
  exposure, ISO and focus spread over the held frames.

**Deviations from the handoff, and why:**
- **sRGB tone curve, not linear, by default.** A gamma-1.0 curve in 8 bits
  throws away shadow precision, and night takes are shadow-limited. What the
  detector needs is a fixed, scene-independent curve, and the sRGB preset is
  one. `--es tone_curve linear` remains available.
- **Hot pixel FAST, not OFF.** The correction is static and cannot blink.
- **Lock after convergence when no manual values are given,** instead of
  requiring them. This makes the preset usable in the field without a PC.

**Open question the phone answers:**
- The public constrained high-speed session documents only a few honoured
  controls, and manual exposure was proven only on the forced session (RAW
  probe). The `ISP audit` line shows whether NR, edge, tonemap and AE-off
  are honoured on the capture path.
- Acceptance check: a 60 s take in the CV preset, airplane mode on. Pass
  means:
  - measured bitrate within 10% of negotiated;
  - `keyFrames=1 at [0]`;
  - NR, edge and stabilization off in every frame;
  - `heldConstant=true`;
  - `LOST 0`.

## Handoff: RAW10 and 1280x800 from the UI (received 2026-11-20)

**Why:** the payload-detection session lost most of its signal to
compression. 8 Mbps H.264 kept 7-33% of the detector's score, and intra-only
MJPEG lost 60-70% on 1-3 px LEDs. The real clips were H.264 MP4s. RAW10 at
exactly 100 FPS worked only through adb extras.

**Built 2026-11-20 (gate passed, not yet run on the phone):**
- **Settings, Capture mode** (lab only, shown when the lab hooks and the
  vendor plan are available):
  - **Video (encoded)** or **RAW10 burst (uncompressed, 100 FPS)**, with the
    burst length 1-10 s.
  - Record then closes the video session, waits for the camera to close, and
    runs the adb recipe: forced high-speed session, `qualcomm_hidden` plan
    from the lab registry, 1280x720 private output plus encoder, RAW10,
    `record_frames = 100 x seconds`, at most 1,000.
  - While it runs, the headline shows frames written, dropped, the largest
    sensor gap and free space. When it ends, the final counts appear as a
    banner and video reopens.
- **Exposure (ms) and ISO** fields in Settings, shared by video (through the
  ISP controls) and RAW bursts; blank means auto. Launch extras still win.
- **Sequence header:** `header.txt` gains `trigger=ui-raw10-burst`,
  `burstSeconds`, `labels` and `deviceState`; it already carries the
  requested exposure and ISO and the plan.
- **Play is unaffected:** `CaptureBackendRegistry.rawBurstBackend` returns
  null there. The DEX audit caught the backend name in the first draft; it
  now lives only in the lab registry.

**Already there:** a **1280x800** output is offered by the Output chip (GPU
path) whenever the encoder supports it, for example 1280x720 to 1280x800 on
camera 2 at 100 FPS. All the CV-preset device takes used it.

**Differences from the adb recipe:**
- DNG saving is off for UI bursts (`saveDng=false`), to keep the stats
  thread free during a recording.
- There is no live preview during a burst: the private output stays an
  ImageReader. Aim with the video preview first.

**Decision reported, not built: an on-device 1280x800 RAW window.**
- A 1280x800 crop of the 4096x3072 sensor sees about a third of the width:
  roughly a 23° HFOV against the OV9281's 70°.
- Matching the OV9281 needs a 3x bin plus a crop, which belongs offline in
  `raw-sequence-convert.py`, keeping the full RAW.
- The only reason to window on the phone is storage. Full RAW10 writes about
  1.57 GB/s, so 10 s is about 15.9 GB.
- A binned 1365x1024 window would be about 1/9 of the data, allowing
  roughly 90 s takes. That needs a vendor binning mode or CPU binning at
  100 FPS (A5 in the checkpoint), neither of which is proven.

**Open:**
- device runs: a 5-10 s burst with 0 drops from the UI, a 1280x800 video
  take from the UI, and manual exposure from the UI;
- RAW sequences live in app storage, so copying them to the PC uses
  `adb shell run-as` (a deliberate, user-confirmed step);
- a live preview during bursts.
