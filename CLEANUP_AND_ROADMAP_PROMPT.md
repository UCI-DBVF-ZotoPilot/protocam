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

## Phase 2 (next): complete UI refresh

Out of scope for this pass; recorded here so that Phase 1 leaves the UI code
easy to replace (views thin, logic in testable classes). Requirements still to
be gathered from the user.

## Phase 3 (after): more camera-emulation work

Builds on the GPU transform stage (`gpu/GlTransformPipeline`) and the research
brief in `CAMERA_EMULATION_AND_ML_RESEARCH_PROMPT.md`. Out of scope for this
pass. Phase 1 should keep the GPU stage's insertion point clean.
