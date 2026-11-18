# Fable one-shot prompt: ProtoCam completion, validation, and ML-camera roadmap

You are taking over `%USERPROFILE%\AndroidStudioProjects\ProtoCam` as the
primary autonomous Android camera, media, GPU, computer-vision, and ML systems
engineer. Treat this as a one-shot completion pass: inspect the actual source
and attached devices, implement as much of the plan as can be validated safely,
leave both artifacts buildable, and update the recovery documents with exact
measurements and remaining blockers.

Do not begin from assumptions. Read these files completely first:

1. `CODEX_HANDOFF.md`
2. `README.md`
3. `EXPERIMENTS.md`
4. `HIDDEN_API_RESEARCH.md`
5. `CAMERA_EMULATION_RESEARCH.md`
6. this file

There is currently no Git repository. Preserve the working source, do not
perform destructive resets, and update `CODEX_HANDOFF.md` after every major
validated phase so interruption does not destroy institutional knowledge.

## Primary objective

Finish ProtoCam as a robust camera application whose UI, recording, photo,
resolution, orientation, mode discovery, and future processing pipeline are
decoupled from capture backends. Keep the qualified OnePlus/Qualcomm laboratory
backend as the temporal-accuracy target. Maintain a separately compiled public
Camera2/Play artifact with no LSPosed dependency or hidden request mutation.

The architecture should make additional vendor backends possible without
putting vendor policy, vendor tags, sensor calibration, or hidden access back
into `MainActivity`.

## Current architecture and non-negotiable facts

- `play` package: `com.sam6fa50.protocam`
- `lab` package: `com.sam6fa50.protocam.lab`
- `CaptureBackend` and `HighSpeedCapturePlan` are the common contract.
- `PublicCamera2Backend` accepts only exact fixed Camera2-advertised ranges.
- Lab registry contains:
  - `qualcomm_hidden` — proven baseline and lab default;
  - `qualcomm_session_exact` — measured P1 failure;
  - `qualcomm_vendor_only` — measured P2 failure.
- HiddenApiBypass is `labImplementation` only.
- DEX/dependency audits have shown the Play artifact excludes LSPosed and the
  hidden Qualcomm implementation. Re-run the audit after structural changes.
- P1 session-exact configured but every request failed immediately.
- P2 vendor-only produced capture failures and buffer loss from frame zero.
- Matched `qualcomm_hidden` produced exact sensor and encoder 100.000 FPS with
  zero gaps. Therefore the post-generation exact-range mutation is causally
  required on the current OnePlus HAL and must remain in the lab backend.
- Do not replace the working lab mutation with JNI reflection. Android applies
  non-SDK enforcement to JNI too.
- `CameraModeDetector` now enumerates backend-compatible camera/rate/source-size
  combinations and intersects them with AVC support.
- `CaptureQualificationStore` separates advertised, locally working, and
  failed observations by build fingerprint. “Working” is a smoke observation,
  not a long-run temporal qualification.
- The UI has camera, FPS, and resolution selectors; all are locked while
  recording.
- The camera selector and initial choice must continue to use the same mode
  catalog. Do not reintroduce fixed camera IDs as product policy. Explicit ADB
  camera/FPS/resolution overrides must still work.

## Environment

- Android Studio JBR:
  `%USERPROFILE%\AppData\Local\Programs\Android Studio\jbr`
- ADB:
  `%USERPROFILE%\AppData\Local\Android\Sdk\platform-tools\adb.exe`
- NDK: `30.0.16248370`
- Build gate:

```powershell
$env:JAVA_HOME = '%USERPROFILE%\AppData\Local\Programs\Android Studio\jbr'
.\gradlew.bat testPlayDebugUnitTest testLabDebugUnitTest `
  lintPlayDebug lintLabDebug assemblePlayDebug assembleLabDebug
```

- Play APK:
  `app\build\outputs\apk\play\debug\app-play-debug.apk`
- Lab APK:
  `app\build\outputs\apk\lab\debug\app-lab-debug.apk`
- Qualified phone: OnePlus/OPlus CPH2749, physical camera ID `2`.
- The user also has a Pixel 8. Use it as the first non-OnePlus public-backend
  target when it is connected.
- Never silently change global `stay_on_while_plugged_in`; it must remain `0`.

## Prepend this architecture sequence to all feature work

1. **Audit the split before changing behavior.** Confirm both variants compile,
   list their runtime dependencies, inspect Play DEX for LSPosed/hidden-field
   strings, and verify distinct package IDs.
2. **Finish backend isolation.** Move the retained regular-session Qualcomm
   diagnostic and its `org.codeaurora` constants out of common `MainActivity`
   into `src/lab` or a lab-only experimental component. Common product code
   must express capabilities and cadence guarantees, not Qualcomm mechanisms.
3. **Reduce `MainActivity`.** Separate mode selection, camera/session lifecycle,
   preview transforms, measurement, and recording coordination into cohesive
   classes. Preserve callback/thread ownership and close order. Do not perform a
   stylistic rewrite that changes the qualified request sequence.
4. **Make detection one source of truth.** UI choices, default selection,
   backend planning, and active qualification must consume the same legal mode
   catalog. An advertised combination is not verified merely because session
   configuration succeeds.
5. **Harden qualification.** Store failure reason, timestamp, backend version,
   device fingerprint, OS build, and observation duration. Distinguish
   `advertised`, `smoke-working`, `temporally-qualified`, `failed-transient`, and
   `failed-reproducible`. Add expiry/manual rescan so a transient HAL wedge does
   not permanently blacklist a mode.
6. **Avoid UI-thread stalls.** Mode enumeration/codec probing and any expensive
   diagnostics should not block activity creation. Handle `openCamera` or HAL
   stalls with bounded state/watchdog behavior without leaking devices or
   surfaces.
7. **Prove baseline preservation.** After each architectural extraction, run a
   matched lab baseline before adding the next feature.

## Goal 1: variable source and output resolution

Complete and validate two clearly named concepts:

### A. Physical/source resolution

- Enumerate only resolution/FPS combinations legal for the active backend.
- Public backend: use exact fixed-range sizes from
  `getHighSpeedVideoSizesFor([fps,fps])`.
- Qualified backend: allow an advertised containing range only when its
  calibration/backend can legally produce the requested cadence.
- Intersect source modes with all required surface and codec capabilities.
- Actively configure and measure advertised candidates; cache observations.
- Never claim an arbitrary sensor readout when the app merely scales output.

The OnePlus 100 FPS lab path previously validated all seven source sizes with
exact 100.000 sensor and encoder cadence and zero observed gaps:

- 640x480
- 720x480
- 1280x720
- 1920x1080
- 2580x1080
- 3840x1608
- 3840x2160

Revalidate after the backend split. At minimum use long runs for 1280x720,
1920x1080, and 3840x2160 plus short qualification of the remaining four.

### B. Arbitrary/transformed output resolution

Implement a public GPU transform stage rather than asking Camera2 for illegal
sizes:

```text
legal Camera2 source SurfaceTexture / PRIVATE buffer
                -> timestamp-preserving EGL/GLES transform
                -> preview surface
                -> encoder surface at independently selected output size
```

Requirements:

- Prefer public EGL/GLES/SurfaceTexture primitives; JNI is optional for measured
  performance, not camera control.
- Preserve source timestamps with `eglPresentationTimeANDROID` or the equivalent
  public timestamp path.
- Support crop, scale, rotate, mirror policy, and aspect-ratio selection.
- Name source and output resolution separately in models, UI, logs, metadata,
  filenames, and tests.
- Detect encoder alignment/size restrictions.
- Measure GPU time, queue depth, dropped frames, temperature, power, and memory
  at 720p/100, 1080p/100, and the largest practical source/output combination.
- Retain direct camera-to-codec as the lowest-overhead path when no transform or
  emulation is requested.

This GPU stage is also the insertion point for future camera emulation and ML
preprocessing; do not create a disposable scaler architecture.

## Goal 2: correct portrait/landscape behavior

Thoroughly validate, do not merely inspect the matrix math.

- Never force landscape.
- Use sensor orientation plus display rotation.
- Preserve geometry with one uniform center-crop or explicit fit policy; never
  non-uniformly stretch.
- Verify all four display rotations when the device supports them.
- Test at least 4:3, 16:9, and one ultrawide source size.
- Overlay or photograph a known grid/circle target so aspect-ratio distortion
  is objectively visible.
- Validate preview, saved photo, recorded MP4 dimensions, playback rotation,
  crop, and metadata independently.
- Verify UI controls fit and remain operable in portrait and landscape across
  OnePlus and Pixel 8 display cutouts/insets.
- Save screenshots and a compact orientation matrix in `EXPERIMENTS.md`.

## Goal 3: thoroughly validate and optimize the split architecture

Acceptance gates:

- Both flavor unit/lint/build commands pass.
- Play runtime dependency graph contains no LSPosed/HiddenApiBypass.
- Play DEX contains no `mLogicalCameraSettings`, lab backend IDs, or hidden
  request-mutation implementation.
- Lab resolves HiddenApiBypass and selects `qualcomm_hidden` by default only on
  the qualified OnePlus device; Pixel 8 lab build must fall back to public.
- Play must never silently select an unadvertised cadence.
- Every status/log line states backend ID, camera ID, source resolution, output
  resolution, requested cadence, measured cadence, and guarantee class.
- Backend failures must not crash the UI or wedge automatic retry loops.
- Session/device/surface/reader/codec close order has tests or instrumentation.
- No camera or codec capability scan runs repeatedly on the hot path.
- Recording and photo behavior remain backend-independent.

Investigate the public OnePlus logical-camera-0 observation: it advertised and
configured 1280x720/120 but produced no result or encoder buffers. Reproduce
after a normal camera-stack/device restart using the new three-second watchdog.
Confirm it becomes a failed observation and the next launch selects another
usable camera/mode rather than trusting metadata again.

## Goal 4: deeply validate the lab APK as the target artifact

The lab APK—not the Play fallback—is the temporal/reference target.

Qualified cadence expectations:

| Requested | Expected effective FPS |
| ---: | ---: |
| 64 | 64.000 |
| 75 | 75.000 |
| 80 | 80.000 |
| 90 | about 90.014, line-quantized |
| 96 | 96.000 |
| 100 | 100.000 |
| 110 | about 110.029, line-quantized |
| 120 | 120.000 public fixed mode |

For each rate, verify sensor timestamps, encoder PTS, frame numbers, capture
failures, buffer loss, reported AE range, `SENSOR_FRAME_DURATION`, sample count,
MP4 duration, and actual file dimensions. Use at least 10,000 intervals for the
core 64/90/100/110/120 set, with repeated runs and randomized order.

Cross a practical resolution matrix rather than testing every Cartesian cell:

- every rate at 1280x720;
- 96/100/120 at 1920x1080;
- 100 at all seven known resolutions;
- 100 at 4K with a recorded MP4 if thermally sustainable;
- runtime camera/rate/resolution switches followed by photo and video capture.

Run separate cohorts and log them separately:

- external power;
- battery power;
- cool start;
- thermally warmed state.

Important latest observation: after the final detector/camera-selector build,
the battery-powered 1280x720/100 run detected 87 modes and started correctly,
but saw six aligned sensor/encoder missing slots among roughly 938 results.
Several later one-second windows returned to exact 100.000 FPS. Battery was
85%, 33.1 C, AC=false, USB=false. Earlier matched AC baseline runs were
gap-free. Reproduce this; determine whether the variable is power state,
request/result callback load, startup/transient mode switching, thermal/power
policy, codec backpressure, or HAL behavior. Do not claim complete temporal
qualification while this discrepancy remains unexplained.

The qualification cache must not equate “stream produced frames” with “zero
temporal loss.” Keep smoke-working and temporally-qualified states separate.

Validate:

- photo during active high-speed encode;
- photo dimensions/orientation and MediaStore metadata;
- MP4 begins at a keyframe, normalized PTS starts at zero, and muxer finalizes;
- encoder bitrate scaling and codec level negotiation at each large size;
- selector changes are disabled while recording and recover after errors;
- app/background/rotation/permission lifecycle does not leak or wedge camera.

## Goal 5: Pixel 8 and vendor-neutral evidence

When the Pixel 8 is connected:

1. Install both variants side-by-side.
2. Confirm lab selects the public backend rather than Qualcomm.
3. Export all camera IDs, logical/physical relationships, lens facing, sensor
   orientation, public fixed high-speed rates, legal sizes, ordinary stream
   minimum durations, encoder capabilities, and session keys.
4. Actively test each plausible public high-speed mode.
5. Record which modes are advertised, configure, deliver buffers, and maintain
   cadence.
6. Validate orientation, photo, video, and runtime selector changes.
7. Compare mode-selection behavior with OnePlus and remove any accidental
   camera-ID ordering assumption.

Do not add a Pixel-specific backend unless measured public limitations justify
one. If vendor tags are researched, keep that work in a new vendor source set.

## Goal 6: produce a dedicated research prompt for OV9281 emulation and ML

After stabilizing capture, write
`CAMERA_EMULATION_AND_ML_RESEARCH_PROMPT.md`. It must instruct a research agent
to search current primary literature, Android/Qualcomm/Google documentation,
sensor and lens datasheets, and credible open-source implementations. It must
request citations, licenses, device requirements, computational cost, expected
accuracy, and falsifiable validation protocols.

The research prompt must cover at least:

### Physical OV9281/Arducam target model

- exact module, OV9281 sensor, lens, FOV, focus, aperture, active array,
  resolution/mode, pixel pitch, bit depth, monochrome response, global shutter,
  exposure/gain controls, trigger/synchronization, timestamp behavior, USB/MIPI
  transport, compression, spectral/NIR response, IR filter, noise, PRNU/DSNU,
  row/column artifacts, MTF/PSF, distortion, vignetting, flare, temperature, and
  firmware/ISP behavior;
- separate information that can be modeled from information the phone never
  sensed, especially global exposure and blocked NIR wavelengths;
- calculate realistic task-specific and broad-use equivalence ranges rather
  than one cosmetic similarity percentage.

### Calibration and emulation architecture

- paired rigid rig versus beam splitter;
- LED/photodiode timing calibration;
- geometry, intrinsics, distortion, response curve, exposure/gain mapping,
  spectral basis, noise, optics, rolling-shutter row timing, camera/IMU time
  offset, and temperature sweeps;
- source -> canonical scene-linear representation -> target renderer;
- deterministic physics first, small learned residual second;
- RAW versus ISP YUV availability and the fact that high-speed RAW may not be
  exposed;
- 240-to-100 row-time-aware synthesis, optical flow, gyro fusion, occlusion,
  independently moving objects, flicker, and uncertainty limits;
- external event/global-shutter/NIR auxiliary sensors and direct USB/UVC OV9281
  support as explicit higher-fidelity tiers;
- scalable `SensorProfile` schema with provenance, validity range, model hashes,
  calibration version, task adapters, and uncertainty gates;
- confidence/OOD rejection for clipped data, insufficient FOV, NIR-dependent
  scenes, excessive motion/occlusion, calibration drift, and model disagreement.

### Machine-learning compatibility rather than visual imitation

- define equivalence using downstream task agreement: fiducial pose, optical
  flow, object detection, tracking, segmentation, stereo/depth, motion analysis,
  and the user's actual sensor pipeline;
- compare pixel translation, feature/domain adaptation, task-specific student
  models, calibration-aware augmentation, sensor transfer, and domain
  randomization centered on measured distributions;
- prohibit unconstrained GAN hallucination from being called physical
  emulation;
- require validation against a real target module on held-out physical scenes,
  illuminants, motions, exposure/gain values, and temperature conditions;
- report accepted-frame accuracy together with calibrated confidence coverage.

### ML data preprocessing features for ProtoCam

Research how the app can become a useful capture/preprocessing tool even when
full physical emulation is impossible:

- synchronized original, transformed, and emulated streams;
- metadata sidecars with timestamps, exposure, ISO, focus, orientation,
  intrinsics, crop, source/output mode, backend, guarantee, thermal/power state;
- on-device lightweight detection, segmentation, pose, fiducial detection,
  tracking, optical flow, quality scoring, blur/occlusion/flicker detection, ROI
  extraction, active-learning frame selection, and provisional auto-labeling;
- manual correction/review UI and uncertainty display;
- export to COCO, YOLO, masks, keypoints, tracking formats, and a lossless raw
  metadata bundle without burning labels into source pixels;
- model/profile selection, versioning, quantization, NNAPI/GPU/NPU delegation,
  memory/thermal budgets, batching, and dropped-frame behavior;
- privacy, consent, offline operation, reproducibility, and dataset provenance.

### Explicit phone-versus-computer partition

The research result must recommend what belongs where.

Likely **on phone / capture-time** responsibilities to evaluate:

- deterministic crop/scale/rotate/distortion/radiometric transforms;
- low-cost monochrome/noise/ISP approximation;
- timestamp and metadata capture;
- calibration-profile application;
- lightweight inference, tracking, fiducials, quality/OOD scoring, provisional
  labels, ROI selection, and preview;
- immediate confidence gating and recording of original evidence.

Likely **computer/offline** responsibilities to evaluate:

- paired dataset synchronization and calibration solving;
- RAW linearization, spectral/noise/PSF estimation;
- optical-flow/global-shutter reconstruction research;
- model training, domain adaptation, hyperparameter sweeps, large foundation
  model labeling, human review, dataset deduplication/curation;
- profile compilation, quantization, regression suites, sensor-to-sensor task
  evaluation, and signed deployment artifacts.

Likely **hybrid** workflow:

- phone records immutable originals plus complete metadata and lightweight
  labels;
- workstation calibrates/trains/validates and emits a versioned SensorProfile,
  transform assets, and compact task models;
- phone applies those artifacts in real time while retaining originals and
  confidence;
- workstation periodically audits drift and retrains.

The research prompt must ask for a staged prototype roadmap, hardware bill of
materials, datasets, metrics, licenses, expected FPS/latency/power, failure
modes, and a recommendation for appearance-emulation, task-compatible, and
physical-target modes.

## Final deliverables

Do not finish with only prose. Leave:

1. Passing Play and lab APKs.
2. Updated backend-separated source with no regression to the qualified lab
   request sequence.
3. Camera/mode/source/output selector behavior validated on available devices.
4. Orientation screenshots and a resolution/cadence/recording matrix.
5. Power/thermal-separated temporal reports, including the unresolved battery
   gaps and their disposition.
6. A Play DEX/dependency audit result.
7. Updated `README.md`, `EXPERIMENTS.md`, `HIDDEN_API_RESEARCH.md`, and
   `CODEX_HANDOFF.md`.
8. The new `CAMERA_EMULATION_AND_ML_RESEARCH_PROMPT.md` described above.
9. A concise final handoff listing exact remaining blockers, next commands, and
   which package/build is installed on each device.

If a requested capability is physically impossible through public Camera2,
state the boundary precisely and implement the best honestly labeled fallback.
Never trade away physical timing truth merely to make the UI say “100 FPS.”
