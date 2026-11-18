# ProtoCam code review (cleanup pass, 2026-11-17)

Scope: every Kotlin source in `main`, `lab`, `play`, `test`, `testLab`,
`androidTest`; the native prototype; resources; the manifest; Gradle files;
and the scripts in `tools\`. Brief: [CLEANUP_AND_ROADMAP_PROMPT.md](CLEANUP_AND_ROADMAP_PROMPT.md).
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
| A2 | Remove experiment switches whose questions are answered: `private_reader`, `native_reader`, `keep_result_callback` (subsumed by `qualify_seconds`), `ae_lock`, `antibanding_off`, `manual_ae`, `minimal_realtime_controls`, `ae_compensation`, `request_batch_size`, `cpu_keepalive_threads`. With `native_reader` goes the JNI `AImageReader` prototype (`experimental/nativecapture`, `cpp/`, `Android.mk`, NDK config); the Play APK currently ships its `.so`. | Re-running the exclusion matrix in `EXPERIMENTS.md` without restoring code from the snapshot. | `qualify_seconds`, `auto_record_seconds`, `auto_photo_at_seconds` (used by `tools\`). | real (lab only) | done |
| A3 | Remove lab strategies `qualcomm_session_exact` (P1) and `qualcomm_vendor_only` (P2), and the lab sweep extras `dynamic_fps_flag`, `vendor_frame_override`, `vendor_frame_duration_ns`, `force_sensor_mode`, `exact_fps_range`. | Regression re-runs of the two failed strategies and calibration sweeps. | The proven `qualcomm_hidden` sequence, unchanged, including the single hidden-API call. | real (lab only) | done |
| A4 | `android:allowBackup="false"` and delete the template `backup_rules.xml` / `data_extraction_rules.xml`. The only app data is the per-device-keyed observation store, which is pointless to restore elsewhere. | Cloud backup of that store. | — | low | done |

Every removed capability stays recoverable from `snapshots\pre-cleanup-src.zip`.
`EXPERIMENTS.md` keeps the results.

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
| C4 | GPU path at public 120 FPS gets 60 FPS; GPU-path photo can drop a frame. | Product defects, not cleanup (see `CODEX_HANDOFF.md`). | 3 |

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
