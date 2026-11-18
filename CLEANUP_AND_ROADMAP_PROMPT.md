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

## Phase 3 (after): more camera-emulation work

Builds on the GPU transform stage (`gpu/GlTransformPipeline`) and the research
brief in `CAMERA_EMULATION_AND_ML_RESEARCH_PROMPT.md`. Out of scope for this
pass. Phase 1 should keep the GPU stage's insertion point clean.
