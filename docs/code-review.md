# ProtoCam code review (cleanup pass, 2026-11-17)

Scope: every Kotlin source in `main`, `lab`, `play`, `test`, `testLab`,
`androidTest`; the native prototype; resources; the manifest; Gradle files;
and the scripts in `tools\`. Brief: [docs/history/cleanup-and-roadmap-prompt.md](history/cleanup-and-roadmap-prompt.md).
Source snapshot taken before any change: `snapshots\pre-cleanup-src.zip`. Git
history starts at the baseline commit, which already includes A1.

Risk levels: **none** = pure refactor or removal of unreachable/unused code;
**low** = changes only logs or diagnostics; **real** = could change what the
camera, recorder, UI, or store does, or removes a documented capability.

Status: `done`, `pending`, `decision` (needs the user), `deferred` (with
phase), `kept` (reviewed, no change, with reason).

## Summary

The product core is sound and should stay as it is: the camera state machine
and watchdogs, cadence accounting, the qualification store, pure mode
selection, geometry math, MP4 verification, and the lab hidden mutation are
small, tested, and doing real work. Most of the excess is **diagnostic
scaffolding left over from the frame-loss investigation**, now closed, and a
handful of speculative interface members.

Biggest wins, each decided by the user because it removed a documented lab
capability (section A; all four approved and done):

| Decision | Approx. lines removed | Also simplifies |
| --- | ---: | --- |
| A1 diagnostic-session framework | ~750 | `requestedFps`, `cadence`, `identity` become non-null; many `== null` branches go |
| A2 investigation experiment knobs + JNI reader | ~450 (+ NDK build) | no native `.so` in either APK; no NDK needed to build |
| A3 lab P1/P2 strategies + sweep extras | ~120 | `QualcommCaptureBackend` becomes the single proven strategy |

Section B lists no-risk changes, applied in batches.

## Outcome

- App source (Kotlin, C++, XML under `app/src`): **9,028 → 7,421 lines**,
  53 → 43 files. No native code, no NDK, and no `.so` in either APK.
- `CaptureConfig.requestedFps`, `.cadence`, and `.identity` are non-null.
  The lab backend is a single `object` with one strategy and no launch extras,
  so the `ExperimentExtras` plumbing (in `CaptureConfig` and the backend
  contract) is gone; `MainActivity` reads its `Intent` directly, and the three
  automation switches the scripts use live in `RunOptions`.
- Every step passed the gate: unit tests (play 57, lab 61), lint for both,
  both assembles, `toolsudit-dex.ps1`.
- **Device smoke test (2026-11-17 20:20, OnePlus CPH2749, airplane mode on,
  build `ac2eb04`), all passed:**

  | Run | Result |
  | --- | --- |
  | lab `qualcomm_hidden`, camera 2, 1280x720/100, 25 s | 0 of 2,489 missing, deltas exactly 10,000,000 ns, exact-range rewrite logged, verdict `SMOKE_WORKING` |
  | Play default launch | opened physical camera 2 at public 120, 0 of 1,191 missing |
  | lab GPU path 1920x1080/100 → 1280x800, test pattern, photo, 5 s take | sensor 0 missing; preview probe upright and round (`previewOk=true`); photo 800x1280; MP4 1280x800 rot 90, 499 samples, key frame at PTS 0, 0 PTS gaps, playback disc round; no errors |

  The GPU run's only loss was 13 frames that the GPU stage never consumed, all
  in one 140 ms stall in the same millisecond as the test-pattern preview
  probe. That probe is a deliberate synchronous readback that runs only with
  `test_pattern`. Every later window was 100.000 FPS, and the photo and take
  cost nothing. Not a cleanup regression; a candidate for phase 3 (C3):
  make the probe asynchronous or exclude its window from `gpuOnlyDrops`.
- Git: `a46a9a4` baseline (already includes B1, B2, A1), `bb8bb8e` A2,
  `8155912` A3, `ac2eb04` A4.

## A. Decisions (lab capability removals)

| ID | What | Loses | Keeps | Risk | Status |
| --- | --- | --- | --- | --- | --- |
| A1 | Remove `DiagnosticSession`/`DiagnosticHost`, `RegularTimingDiagnostic` (`high_speed_fps 0`), lab `QualcommRegularSessionDiagnostic` (`regular_vendor_path`), both `FlavorDiagnostics`, `CameraDiagnostics` (text capability report), `CaptureConfig.diagnostic`, and MainActivity's `regularDiagnosticCameraId` path. | Re-running two negative results (regular session 60 FPS; vendor regular path 29.7 FPS) and the full stream/vendor-key text dump. | `dump_catalog` (legal modes, guarantees, encoder limits). | real (lab only) | done |
| A2 | Remove experiment switches whose questions are answered: `private_reader`, `native_reader`, `keep_result_callback` (subsumed by `qualify_seconds`), `ae_lock`, `antibanding_off`, `manual_ae`, `minimal_realtime_controls`, `ae_compensation`, `request_batch_size`, `cpu_keepalive_threads`. With `native_reader` goes the JNI `AImageReader` prototype (`experimental/nativecapture`, `cpp/`, `Android.mk`, NDK config); the Play APK currently ships its `.so`. | Re-running the exclusion matrix in `docs/experiments.md` without restoring code from the snapshot. | `qualify_seconds`, `auto_record_seconds`, `auto_photo_at_seconds` (used by `tools\`). | real (lab only) | done |
| A3 | Remove lab strategies `qualcomm_session_exact` (P1) and `qualcomm_vendor_only` (P2), and the lab sweep extras `dynamic_fps_flag`, `vendor_frame_override`, `vendor_frame_duration_ns`, `force_sensor_mode`, `exact_fps_range`. | Regression re-runs of the two failed strategies and calibration sweeps. | The proven `qualcomm_hidden` sequence, unchanged, including the single hidden-API call. | real (lab only) | done |
| A4 | `android:allowBackup="false"` and delete the template `backup_rules.xml` / `data_extraction_rules.xml`. The only app data is the per-device-keyed observation store, which is pointless to restore elsewhere. | Cloud backup of that store. | — | low | done |

Every removed capability stays recoverable from `snapshots\pre-cleanup-src.zip`.
`docs/experiments.md` keeps the results.

## B. No-risk and low-risk changes

### B1. Unused members and dead code

| ID | Location | Change | Risk | Status |
| --- | --- | --- | --- | --- |
| B1.1 | `CaptureBackend.displayName` (+2 impls) | Remove: never read. | none | done |
| B1.2 | `ExperimentExtras.None` | Remove: never used. | none | done |
| B1.3 | `HighSpeedCapturePlan.backendId`, `.cadenceGuarantee` | Remove: set, never read (the guarantee comes from `cadenceFor`). | none | done |
| B1.4 | `CadenceGuarantee.SYNTHESIZED_OUTPUT` | Remove: nothing produces it (README called it "reserved"). | none | done |
| B1.5 | `CaptureBackend.supportsTarget` | Drop from the interface; common code never calls it. Stays a plain function on `PublicCamera2Backend` and private in the lab backend. | none | done |
| B1.6 | `ModeCatalog.backendId`, `ModeCatalog.usableModeCount` | Remove: never read. | none | done (test assertion on it dropped; `usableModes` still tested) |
| B1.7 | `CameraSessionController`: `sessionPlan`, `previewSurface`, `activeCaptureOutput`, `activeDiagnostic` | Remove write-only fields; `SessionResources` already owns release. | none | done |
| B1.8 | `CameraSessionController.RUN_CAMERA_DIAGNOSTICS = true`, `CameraDiagnostics.DUMP_ALL_VENDOR_KEYS = false` | Remove constant flags (dead branches). Moot if A1 is taken. | none | done |
| B1.9 | `GlTransformPipeline.Listener.onGpuWindow`, `Stats.textureOrientation` | Remove: no implementer / never read. | none | done |
| B1.10 | `OutputTransformSpec.zoom` | Remove: never set (speculative). Phase 3 can add it back with a real caller. | none | done |
| B1.11 | `SessionResources.isEmpty`, `Entry.order` | Remove: unused; Kotlin's `sortedWith` is stable, so registration order already breaks ties. | none | done (test now checks a second `releaseAll()` is empty) |
| B1.12 | `FrameRateCalibration.deviceCodename`, `.targetFrameDurationNs`, `FrameRateCalibrations.frameDurationNs` | Remove (test-only / unused); adjust `FrameRateCalibrationTest`. | none | done |
| B1.13 | `VideoRecorder.Listener.onRecordingFinished(uri, samples, nominalDurationUs)` | Drop the two unused parameters (the controller ignores them). | none | done |
| B1.14 | `VideoRecorder.outputResolution`, `CaptureMeasurement.startElapsedMs` | Make private (no outside reader). | none | done |
| B1.15 | `androidTest/ExampleInstrumentedTest` + espresso/androidx-junit dependencies + `testInstrumentationRunner` | Remove the template test. It asserts the Play package name, so it would fail for `lab`; nothing else uses instrumentation. | none | done |
| B1.16 | `constraintlayout` dependency | Remove: no layout uses it. | none | done |
| B1.17 | `values-night/themes.xml`, template comments in `themes.xml` | Delete the duplicate (identical to `values/`); drop the template comments. | none | done |

### B2. Duplication and non-idiomatic code

| ID | Location | Change | Risk | Status |
| --- | --- | --- | --- | --- |
| B2.1 | `MainActivity`: `(upright - output.rotationDegrees + 360) % 360` in three places | One helper. | none | done |
| B2.2 | `MainActivity`: "recording ended" UI reset in `onRecordingFinished`, `onRecorderError`, failed start | One helper. | none | done |
| B2.3 | `MainActivity.bind` and `handleModeFailure` compare camera/fps/resolution field by field | `ModeChoice.sameMode(...)`. | none | done |
| B2.4 | `MainActivity.uiLayoutReport` uses fully qualified `android.graphics.Rect` | Import it. | none | done |
| B2.5 | `AdvertisedCaptureMode` duplicates `DetectedCaptureMode` minus one field; the scan cache is a raw `Pair<List, Map>` | One mode class (`qualification` defaults to advertised); a small `Scan` data class. | none | done |
| B2.6 | `CaptureModeCatalog.resolutionsFor` (in `CaptureModeCatalog.kt`, alongside `CaptureResolution`) is used only by the lab backend; the name collides with `ModeCatalog` | Move it into the lab backend as a private function; rename the file `CaptureResolution.kt`. Public API only, so no DEX-audit impact. | none | done |
| B2.7 | `VideoRecorder`: `recommendedBitRate(...)` computed three times in one log line | Compute once. | none | done |
| B2.8 | `PhotoSaver` and `VideoRecorder` each build `ProtoCam_<time>_<tag>.<ext>` | One `MediaNames.fileName(tag, ext)`. | none | done |
| B2.9 | `CameraSessionController`: startup request and repeating request repeat the AE range / experiment / backend-settings block | Fold into one builder extension, keeping the call order. Moot for the experiment lines if A2 is taken. | none | done (moot: after A2 only the AE range and backend-settings lines repeat; no helper needed) |
| B2.10 | `kotlin.math.abs` / `java.util.concurrent.atomic.AtomicBoolean` / `android.os.Process` written fully qualified | Imports. | none | done |
| B2.11 | Comment in common `CameraSessionController` names "the OnePlus" | Say "the qualified lab phone" (no vendor names in common code). | none | done |

### B3. Correctness and robustness notes (no change proposed now)

| ID | Location | Note | Status |
| --- | --- | --- | --- |
| B3.1 | `GlTransformPipeline.releaseGl` | Calls `eglTerminate` on the default display. On Android the display is shared per process. It has been harmless in every run, but if a GPU-path teardown ever disturbs the UI renderer, drop that call first. | kept |
| B3.2 | `GlTransformPipeline.release` / `setPreviewTarget` | Block the main thread for up to 2 s / 1 s on purpose, so EGL surfaces are gone before their consumers. Bounded, so acceptable. | kept |
| B3.3 | `VideoRecorder.finishMuxerLocked` | Calls listener callbacks while holding `stateLock`. Safe today because every callback only posts to another thread; keep it that way. | kept |

## C. Deferred

| ID | What | Why later | Phase |
| --- | --- | --- | --- |
| C1 | `MainActivity` is still ~1,270 lines: launch-extra parsing, preview geometry, photo capture, and selector binding could each be their own class. | The UI refresh replaces most of this file; restructuring it now would be churn. Phase 2 should start from a launch-request parser and a preview-geometry controller. | partly (Phase 2: `LaunchRequest` and all UI state extracted; preview geometry and photo glue still live in `MainActivity`, 1,133 lines) |
| C2 | `photoButton.isEnabled` doubles as the "photo in progress" flag; `uiLayoutReport` exists only because screen captures are off. | Both belong to the UI redesign. | done (Phase 2: explicit `photoBusy` flag; `uiLayoutReport` replaced by Roborazzi renders) |
| C3 | `GlTransformPipeline` (900 lines) mixes EGL/session plumbing, the shader, snapshot readback, and the test-pattern probe. | Split when emulation passes are added, so the split follows real requirements (multi-pass, per-pass parameters). | 3 |
| C4 | GPU path at public 120 FPS gets 60 FPS; GPU-path photo can drop a frame. | Product defects, not cleanup (see `docs/history/codex-handoff.md`). | 3 |

## D. Reviewed and kept

| Area | Reason |
| --- | --- |
| `CameraSessionController` state machine, control thread, watchdogs, availability-driven reopen | Each part answers a measured failure (service stalls of ~70 s, wedged opens). |
| `CadenceMeter`, `CaptureMeasurement`, `QUAL` lines | Core of the honest-cadence promise; small and tested. |
| `CaptureQualificationStore` | Tested state machine; the encoding is simple and versioned. |
| `ModeSelection`, `ModeCatalog` ranking | Pure and tested; the ranking rules each have a test. |
| `OutputTransform` math, `SurfaceTextureMatrix`, `PreviewGeometry` | Pure and tested; replaced the earlier stretching bugs. |
| `Mp4Verifier`, `GeometryProbe` | Make orientation and recording claims checkable without screen captures. |
| `EncoderCapabilities` | Memoized, off the hot path. |
| `QualcommCaptureBackend` hidden mutation | Project rule: stays as is, lab-only. |
| `tools\*.ps1`, `gap-bursts.py`, `power-segments.py` | Small and in use; none depend on the A-list extras. |

---

# Pass 2: review, simplification and repair (2026-11-18)

Scope: everything changed since Phase 1 (`3071884`..`HEAD`, about 6,300
lines across 58 files): the RAW probe and recorder, the emulation profile and
geometry, the two-pass GPU stage, the Compose UI, the lab probes and hooks,
the capability dump, and the new Python tools. Unchanged Phase 1 files were
re-skimmed for interactions only. Same risk levels and statuses as above.
The UI (`ui/`) is reviewed only for what the coming overhaul must keep; its
redesign is the overhaul's job.

## Summary

The new capability code works. Every device result in the roadmap came from
it, and the gate is clean. Pass 1's problem has come back in a new form:
experiments grew in place, and three classes now carry most of the excess.

| Class | Lines | Problem |
| --- | ---: | --- |
| `RawProbe` | 841 | A real RAW capture path (plan, forced or public high speed, recorder, evidence) and one-off experiment switches in one class with about 30 mutable fields. It is the base of the RAW capture mode (checkpoint A2). |
| `MainActivity` | 1,217 | Back up from Phase 2's goal of "glue only". Selection state, output and profile resolution, preview geometry, photo flow and automation share about 40 mutable fields. The coming UI overhaul needs the selection logic outside the activity. |
| `GlTransformPipeline` | 1,129 | EGL lifecycle, both shaders, mesh upload, statistics, the asynchronous snapshot, the preview probe and GPU timers in one class. 3d adds photometric stages, and B3 may add a RAW input, so it needs seams first. |

Smaller items:
- **Dead experiment variants:** six of the eight HFR probe backends are
  measured negative.
- **Duplicated helpers:** value formatting, format names, backend selection.
- **Unhandled probe lifecycle:** two correctness gaps in how the RAW probe
  starts and stops.
- **Docs:** `README.md` and `docs/history/codex-handoff.md` predate profiles and RAW.

## P2-A. Decisions (lab capability removals)

| ID | Location | Change | Risk | Status |
| --- | --- | --- | --- | --- |
| P2-A1 | `lab/QualcommHfrProbeBackend.kt`, `lab/CaptureBackendRegistry.kt:13-27` | Remove the six variants that measured negative: `_x2`, `_x4`, `_vd`, `_vd_x4`, `_fd`, `_fd_dyn` (roadmap P5 table). Keep the base probe (it yields "burst at 480") and `_fsm` (never run). `DurationControl` goes, about 70 lines in total. | real (removes documented lab variants) | done (user approved 2026-11-18). The remaining two behave exactly as before: the base probe had one copy and no duration key. Roadmap P5 table notes the removal. |
| P2-A2 | `RawProbe.kt` `RawProbeRequest.omitRaw`, `.privateUsage` | Remove the one-off configure-test controls: `omitRaw`, and the `video`/`none` values of `privateUsage`. Only `preview` is used by the working path. Keep `configureOnly` (it ran X0–X2) and `vendorSpec` (P1 step 4 still needs it). | real (removes documented probe options) | done (user approved 2026-11-18). Every documented command already passed `preview`, so they behave the same; only a run without the extra changes, from `video` to `preview` usage. Roadmap BASE updated. The next probe run (P2-C1/C2) re-checks the path on the phone. |

## P2-S. Structural refactors (one at a time, device-verified)

| ID | Location | Change | Risk | Verification | Status |
| --- | --- | --- | --- | --- | --- |
| P2-S1 | `RawProbe.kt` (whole file) | Split into: a `RawCapture` session (backend plan; forced, public or regular path; private outputs and encoder; recorder; per-frame metadata; `QUAL kind=raw`); the statistics and DNG sampler; and the lab-only configure-only diagnostic. Cadence tracking reuses one small tracker instead of 14 counters. This is the base for checkpoint A2 (RAW mode in the UI). | real | Rerun B1 (300 frames), B2 (ring), B3 (shading) and X0/X3 with identical evidence lines. | pending |
| P2-S2 | `MainActivity.kt:535-760` (selection, outputs), `:583` (profile), `:940` (automation), `:1048-1180` (preview geometry) | Extract a pure `CaptureSelection` state holder (catalog, choice, output options, `resolveOutput`, `onSelect`); a `ProfileRepository` (built-in, file, extras); `PreviewGeometryController`; and the automation runner. The activity keeps lifecycle and wiring. The new UI binds to `CaptureSelection`, and a profile choice becomes a normal selector. | real | Unit tests for `CaptureSelection`; orientation matrix (24 runs); lab 100 FPS and Play default smoke. | pending |
| P2-S3 | `gpu/GlTransformPipeline.kt` | Split into an EGL core, a geometry pass, a photometric pass, stats, snapshot reader and preview probe. Shader sources move to `gpu/Shaders.kt`. The photometric pass takes all its uniforms from `PhotometricSettings`, so 3d adds stages without touching EGL code. | real | 3b T1–T3 again (pattern probe, 20 s timing, profile) with the same GPU times ±10%. Adds the golden-image test (P2-T1). | **partial 2026-11-19** (with handoff P0-2): `EglCore`, `Shaders`, `GpuTimer` and `GpuFrameStats` (per-phase timing, slow-frame causes) extracted, and the sampled `glFinish` removed (pipeline 1,129 to 841 lines). Still to do: the snapshot reader and preview probe, a separate photometric pass, and the golden test. |

## P2-B. No-risk and low-risk changes

| ID | Location | Change | Risk | Status |
| --- | --- | --- | --- | --- |
| P2-B1 | `lab/ConfigureOnlyProbe.kt` | Rename to `LabCameraHooksImpl`: it now also builds forced high-speed sessions. Merge the two class-hierarchy reflection walks (`findMethod`, `field`) into one helper. Update the DEX-audit marker list in the same change. | none | done (DEX-audit marker renamed with it) |
| P2-B2 | `CapabilityProbe.kt:155` `describe`, `:170` `formatName`; `RawProbe.kt:834` `describe` | One shared camera-value formatter; format names come from `RawFormats.name`, extended with the non-RAW formats. | none (log text identical) | done (`CameraValues`; `RawFormats.name` delegates) |
| P2-B3 | `RawProbe.kt:376-379` `targetRange` | Remove the `plan` branch: `buildRequest` already prefers the planned range, so it cannot be reached. | none | rejected: the branch is reachable. `createEncoder` calls `targetRange` after the plan exists, and it is the encoder rate there. |
| P2-B4 | `lab/` and `play/` `CaptureBackendRegistry.select` | One `CaptureBackends.select(backends, manager, requestedId)` in `main`; the flavor registries pass their lists. Messages unchanged. | none | rejected: about 15 lines saved, but keeping Play's documented message (quoted in `docs/experiments.md`) would need a message hook. Two small explicit flavor objects are clearer. |
| P2-B5 | `RawProbe.kt:187-208` | The frame-cadence and image-cadence counters (first, last, min, max, ×2) become one `DeltaTracker` used twice; it is pure and tested. Folds into P2-S1 if that is taken. | none | pending |

## P2-C. Correctness

| ID | Location | Finding | Change | Risk | Status |
| --- | --- | --- | --- | --- | --- |
| P2-C1 | `MainActivity.kt:266` `onNewIntent` → `startDetection` → `startRawProbe` | A second `raw_probe` intent while one runs starts a second probe that opens the camera concurrently. | Keep the active probe; ignore (with a log line) or queue a new one until it finishes. | low (lab automation) | done, device-checked (2026-11-18): a second `raw_probe` intent 3 s in logged "already running; new request ignored", one result at 100.000 FPS, 0 failures. |
| P2-C2 | `MainActivity.onDestroy`, `RawProbe` | The probe is never cancelled. After the activity dies it holds the camera until its timer fires (up to 120 s), so a relaunch's controller open conflicts. | `RawProbe.cancel()` from `onDestroy`, through the normal finish path (the recorder still writes its CSVs). | low | done, device-checked: Back during a 20 s ring run gave `kind=failed reason=cancelled: activity destroyed` at about 4.7 s; the ring still wrote its 20 frames. A probe started right after ran clean at 100.000 FPS. A camera that opens after cancellation is closed at once. |
| P2-C3 | `CaptureBackendRegistry` (Play), `ModeSelection` | **Known trap:** a fresh Play install prefers logical camera 0, whose high-speed session hangs the camera service for 1–2 minutes (roadmap "Zoom below 1x"). | Rank logical multi-cameras below physical ones for automatic high-speed selection. | — | rejected, finding stale: `ModeCatalog.preferredMode` has ranked untested logical multi-cameras below physical ones since the baseline commit, tested by `untestedLogicalMultiCameraRanksBelowPhysicalCamera`. Seen on the phone (2026-11-18, `3r_c4_play_store`): Play reports `backendPreferredCamera=0` but chose camera 2 at 120. The roadmap sentence calling it a trap is corrected. |
| P2-C4 | `ModeCatalog` / qualification | The advertised 240 FPS modes deliver 30 or 7.5 FPS on this phone, but are offered as normal choices until a run fails. | Store a failed observation automatically when the measured rate is far below the request (it already happens for some failures; check that 240 → 30 counts). Showing them as untested is the UI overhaul's job. | real | done, device-checked (2026-11-18): new `RateCollapse` rule. A direct-path run of at least 2 s delivering under 75% of the planned rate is stored failed with verdict `rate-collapse` (test `rateCollapseNeedsAFarShortfallOverARealRun`). Play camera 2 1280x720@240 measured 30.357 FPS and was stored `FAILED_TRANSIENT` (reason "rate collapse: delivered 30.36 of 240.000 FPS"); the catalog now lists it failed. Each 240 size is judged when it is first run, and the GPU path still never stores (by design). |
| P2-C5 | `emulation/EmulationProfile.kt` | `outputHeight` 800 with the default `cropOffsetRows` 8 is accepted, but the crop then runs past the sensor (8 + 800 > 800). | Add a cross-parameter check to `resolve` (logged problem, never fatal), with a test. | none (logs) | done (`cropPastTheSensorIsReported`; mirrored in `raw-emulate.py`) |
| P2-C6 | `RawSequenceRecorder.finish` | If the writer does not drain within 120 s, the shared memory stays mapped on purpose (a writer may still use it) but silently. | Log it, with the count of pending frames. | none (logs) | done |
| P2-C7 | `lab/ConfigureOnlyProbe.kt:134` | `mCurrentSession` cannot be set, so the device does not route idle/close callbacks for forced sessions. Every run closed cleanly so far (the camera close covers it). | Keep it, and document it next to the hook. Revisit if a forced session ever fails to close. | — | kept |

## P2-T. Test gaps

| ID | Gap | Proposed test | Status |
| --- | --- | --- | --- |
| P2-T1 | No automated check of the shaders' output | Golden-image test: a synthetic source through the GPU stage, read back, compared with `tools/raw-emulate.py`'s math within ±1 DN (readiness step 3). Lands with P2-S3. | pending |
| P2-T2 | Selection, output and profile resolution live in the activity, untested | Unit tests after P2-S2. | pending |
| P2-T3 | Recorder pool, ring and drop policy is only device-tested | Extract the policy (which buffer, drop or evict) into a pure class with tests; the Android `Image` copy stays thin. | pending |
| P2-T4 | New RAW launch extras only partly covered | `LaunchRequestTest` cases for the record, ring, size and shading extras and their clamps. | done (`parsesRawProbeExtrasWithClamps`) |
| P2-T5 | numpy branch of the Python tools is untested (numpy not installed) | Self-tests already compare paths when numpy is present. Needs numpy on the PC (user's choice). | decision |

## P2-D. Documentation

| ID | Change | Status |
| --- | --- | --- |
| P2-D1 | `README.md` and `docs/history/codex-handoff.md`: add emulation profiles, the two-pass GPU stage, the RAW probe, recorder and launch extras, the Python tools, and the lab hooks, describing the code as it is after this pass. | pending |
| P2-D2 | `docs/history/cleanup-and-roadmap-prompt.md` is over 1,000 lines mixing the brief, device results and the roadmap. Split it: `ROADMAP.md` (objectives, readiness, checkpoint, next steps) and device results appended to `docs/experiments.md`, linked both ways. | pending |

## P2-U. Kept for the UI overhaul (not changed in this pass)

- A profile selector and a datasheet-driven profile editor (needs P2-S2).
- A "RAW10 sequence" capture mode (needs P2-S1).
- Showing physical limits and the uncalibrated status (3e).
- Hiding or marking the 240 FPS modes on this device (with P2-C4).

## Proposed order

1. **Batch 1, no risk: done (2026-11-18).** P2-B1, B2, C5, C6 and T4 are
   applied; B3 and B4 were rejected on a closer look. Gate: play 114 / lab
   121 tests, lint 0, DEX audit PASS, both Python self-tests pass.
2. **Decisions P2-A1 and P2-A2: done (2026-11-18)**, about 100 lines removed.
   Gate: play 114 / lab 121, lint 0, DEX audit PASS.
3. **Correctness: done (2026-11-18).** P2-C1, C2 and C4 are fixed and
   device-checked; P2-C3 turned out to be handled already.
4. **Structural**, one at a time with device verification: P2-S2 (the UI
   overhaul needs it), then P2-S3 with P2-T1 (3d needs it), then P2-S1 with
   P2-T3 (the RAW mode needs it).
5. **Docs** P2-D1 and P2-D2 last, so they describe the final code.
