# ProtoCam engineering handoff

Last updated: 2026-11-16, end of the completion pass (America/Los_Angeles).

Read this with `README.md` (what the app is and how to drive it),
`EXPERIMENTS.md` (measurements; the section "Completion pass, 2026-11-16" is
current), `HIDDEN_API_RESEARCH.md`, and `CAMERA_EMULATION_RESEARCH.md`.
`FABLE_ONESHOT_PROMPT.md` is the brief this pass executed.

There is still no Git repository. `snapshots\pre-fable-pass-src.zip` holds the
source as it was before this pass.

## State in one paragraph

Both flavors build and pass every gate. The backend split is complete: common
and Play code contain no vendor names, tags, calibration, or hidden access,
and the Play DEX audit is clean. `MainActivity` is a view layer over a session
controller, a single mode catalog, pure selection/geometry math, a hardened
qualification store, and a timestamp-preserving GPU transform stage for
arbitrary output sizes. The qualified lab request sequence is unchanged and
still produces exact slot cadence at every rate. **Temporal qualification of
the calibrated rates is open:** on battery the HAL intermittently drops single
sensor frames (0–0.4% of slots per long run, in bursts). Public fixed 120 FPS
lost one interval in about 38,800. Only the OnePlus was tested, only on
battery; the Pixel 8 was never connected.

## Environment

- Workspace `%USERPROFILE%\AndroidStudioProjects\ProtoCam`, Windows/PowerShell.
- JBR `%USERPROFILE%\AppData\Local\Programs\Android Studio\jbr`
- ADB `%USERPROFILE%\AppData\Local\Android\Sdk\platform-tools\adb.exe`
- No native code (no NDK needed); compile/target SDK 37; min SDK 36; AGP 9.5.1
  with built-in Kotlin.
- Python (only used for ad-hoc analysis): `C:\Espressif\tools\python\python.exe`.

Build gate:

```powershell
$env:JAVA_HOME = '%USERPROFILE%\AppData\Local\Programs\Android Studio\jbr'
.\gradlew.bat testPlayDebugUnitTest testLabDebugUnitTest `
  lintPlayDebug lintLabDebug assemblePlayDebug assembleLabDebug
powershell -ExecutionPolicy Bypass -File tools\audit-dex.ps1
```

If Gradle ignores a newly added source directory, the configuration cache is
stale; rerun the task once with `--rerun`.

## Rules that still hold

- Never silently change global device settings. `stay_on_while_plugged_in`
  must remain `0` (verified `0` at the start and end of this pass).
- **Do not take or open screen captures of the phone.** The user asked for
  this during the pass because captures include private notifications.
  `tools\run-capture.ps1 -Screenshot` is inert unless
  `PROTOCAM_ALLOW_SCREENSHOTS=1`; do not set it without the user's say-so.
  Use app logs, the in-app geometry/UI probes, and file metadata instead.
- **Show the user every ADB command, and never read personal data off the
  phone** (user request, 2026-11-17). Stay within: install, `am start` /
  `am force-stop` of the two ProtoCam packages, `logcat -c`,
  `logcat -d -s ProtoCam:*`, `dumpsys battery`, `dumpsys thermalservice`,
  `settings get`. No `pull`, `ls`, `content query`, unfiltered logcat, or
  `dumpsys telephony.registry` without asking first.
- Do not replace the lab hidden mutation with JNI reflection. Do not weaken
  the qualified request sequence without a matched cadence comparison.
- Do not reintroduce fixed camera IDs as product policy, forced landscape, or
  non-uniform preview scaling.
- Keep vendor work in `src/lab` (or a new vendor source set). Re-run
  `tools\audit-dex.ps1` after any structural change.

## Source map

Common, `app/src/main`:

| File | Role |
| --- | --- |
| `MainActivity.kt` | Hosts the Compose screen; holds `CameraUiState`; glue to the controller, preview geometry, photo; runtime re-selection via `onNewIntent`. |
| `ui/CameraScreen.kt`, `ui/CameraUiState.kt`, `ui/Theme.kt` | Stateless Compose UI (HUD, quick-control chips and sheets, capture buttons, settings), pure UI state and HUD formatting. Rendered by `CameraScreenRenderTest` (Roborazzi, `gradlew recordRoborazziPlayDebug`). |
| `LaunchRequest.kt` | Parses every launch extra (unit-tested). |
| `CameraSessionController.kt` | Camera/session state machine; open, configure, first-result and close watchdogs; failure classification; `QUAL` evidence; recording hooks. |
| `CaptureBackend.kt` | Backend contract (`CaptureBackend`, `HighSpeedCapturePlan`, `CadenceDescription`, `BackendSelection`) and `PublicCamera2Backend`. |
| `CameraModeDetector.kt` | Off-thread, cached enumeration; `ModeCatalog` (the one legal-mode catalog). |
| `ModeSelection.kt` | Pure selection policy for the initial choice, overrides, selector changes, and fallback. |
| `CaptureQualificationStore.kt` | Observation states, reasons, timestamps, backend version, OS build, duration, expiry, manual clear. |
| `CaptureConfig.kt` | `OutputSpec`, `ExperimentOptions`, `CaptureConfig` (mode tag and file tag). |
| `OutputTransform.kt` | `OutputTransforms` (crop/fit/rotate/mirror affine), `SurfaceTextureMatrix` decoder, `PreviewGeometry`. |
| `gpu/GlTransformPipeline.kt` | EGL/GLES transform stage: encoder + preview passes, async snapshot, test pattern, preview probe, stats. |
| `VideoRecorder.kt`, `EncoderCapabilities.kt`, `Mp4Verifier.kt` | Encoder/muxer with orientation hint and file tags; cached codec limits; read-back verification. |
| `CadenceMeter.kt`, `CaptureMeasurement.kt`, `GeometryProbe.kt`, `DeviceStateProbe.kt` | Measurement. |
| `SessionResources.kt` | Release order after the device closes: GPU pipeline → recorder → preview surface → readers. |
| `PhotoSaver.kt`, `MediaNames.kt` | Photo storage; shared media file names. |

Lab, `app/src/lab`: `QualcommCaptureBackend.kt` (vendor tags, the
only hidden-API call), `FrameRateCalibration.kt`,
`CaptureBackendRegistry.kt`. Lab-only tests are in `app/src/testLab`.

Play, `app/src/play`: `CaptureBackendRegistry.kt` (public backend only).

Tools, `tools\`: `run-capture.ps1` (one run → `test-logs\<name>.log`),
`lab-qualification.ps1` (cadence/resolution/GPU cohorts),
`orientation-matrix.ps1`, `summarize-runs.ps1`, `audit-dex.ps1`.

## What changed in behaviour

- **Preview and photo orientation were wrong before and are fixed.** The
  camera service already rotates the preview texture by the sensor
  orientation; the old code rotated again and stretched. Geometry is now
  derived from the measured texture matrix.
- Rotation no longer recreates the activity (`configChanges`), so a rotation
  does not restart the camera or cut a take. Takes carry MP4 rotation
  metadata.
- Mode detection runs off the UI thread and is cached per process. An unknown
  or unavailable backend shows a message instead of crashing.
- A failed mode becomes a stored observation; unless the mode was requested
  explicitly, the app moves to the next-best legal mode at most twice per
  launch and never retries the failed mode automatically.
- Capture failures flagged `REASON_FLUSHED` and isolated buffer losses no
  longer blacklist a mode; a mode fails only on no results within 3 s, a
  failed/timed-out session configuration, or persistent startup failures.
- The lab registry picks `qualcomm_hidden` automatically only when
  `Build.DEVICE == "OP611FL1"`.
- New output selector and GPU stage; file names and logs name source and
  output separately.
- Cleanup pass (2026-11-17, `CODE_REVIEW.md`): the diagnostic sessions, the
  answered experiment switches, the JNI reader prototype, the failed lab
  strategies P1/P2, and every lab sweep extra were removed. The lab backend is
  the single proven `qualcomm_hidden` sequence. Everything removed is in
  `snapshots\pre-cleanup-src.zip`; P1/P2 and the lab extras are also in git
  at commit `bb8bb8e` (the diagnostics predate the repository).
- `openCamera`, session close, and device close run on a control thread, with
  watchdogs on the main thread and reopening driven by
  `CameraManager.AvailabilityCallback`.
- Temporal qualification needs ≥ 10,000 gap-free intervals, and three
  consecutive such runs once loss has ever been recorded for the mode.
  GPU-path sessions never write observations about the camera mode.

## Resolved (reopenable) — intermittent missing sensor frames on calibrated rates

Full evidence is in `EXPERIMENTS.md`. Summary:

- Single slots vanish at the sensor/HAL (frame numbers stay consecutive, the
  HAL logs SOF-level frame drops). Not app-fixable; JNI cannot help.
- Present at 64/75/80/90/96/100/110 (0–0.4% of slots per long run, in
  bursts separated by quiet minutes). Public fixed 120 lost one interval in
  about 38,800.
- Excluded by matched runs: result-callback load, codec backpressure, preview
  coupling, app-visible CPU idle, 3A/OIS/EIS, AE (lock, compensation, manual),
  the override's position within a sensor line, request batch size 2, and the
  framework's notion of charging.
- Gaps sit on a 1280.0 ms lattice whose phase survives app and camera
  restarts; gap counts vary from 1 to 20 per 58 s between otherwise identical
  runs. A free-running external process (cellular paging at 1.28 s is the
  leading suspect) is the clock.
- **Power source is not the switch** (2026-11-17, two sequences over USB ADB:
  PC USB, battery, wall charger). Loss comes in 1.5–2.5 min episodes
  separated by 2–7 clean minutes, whatever is plugged in; episode edges do
  not line up with plug changes. See `EXPERIMENTS.md`, "Power-source A/B".
- **Cause identified: the cellular modem** (2026-11-17, airplane-mode
  A/B/A, 7 min each): radios on 106 missing; airplane mode with Wi-Fi on
  0 of 42,253; cellular back on 33 missing at an exact 2.56 s period
  during the 82 s after reconnecting. Bluetooth not required, Wi-Fi
  not sufficient. Working hypothesis: modem wake-ups disturb a resource
  shared within the Qualcomm platform (rails, clocks, interconnect,
  interrupts), and only the untuned calibrated modes lack the margin to
  survive it. Not proven; see the next experiments.
- Since 2026-11-17 18:25 the app shows a cellular hint on calibrated rates
  while airplane mode is off (`RadioAdvisory`, `RadioAdvisoryTest`) and
  logs `airplaneMode=` in `QUAL` lines. Verified on the phone: the first
  reading is logged and appears in `QUAL`. Not verified: the on-screen
  text itself (no screen captures) and the live airplane-mode toggle path.

**Status (2026-11-17): resolved for now, deliberately reopenable.** The
trigger is the cellular modem (airplane-mode A/B/A). The coupling path is not
proven. Day-to-day work happens with airplane mode on, which removes the loss.

**Deferred: Perfetto system trace (vetted, not run).** The user has disabled
the phone's tracing daemon (`traced`) as part of a debloat, so this cannot run
until they choose to re-enable it. The plan, as reviewed:

- Config: `tools\perfetto-camera-modem.pbtxt`. Hardware IRQs by name, softirq,
  IPI, CPU idle/frequency, clock, interconnect, RPMh, regulator,
  suspend/wakeup, and atrace `camera`. Explicitly no scheduler, process,
  package, logcat, network, or input data. Streamed to file
  (`write_into_file`), 240 s.
- Protocol: airplane mode on (Wi-Fi on) for the first 60 s as an in-trace
  control, then the user turns airplane mode off. Reconnecting reliably
  produced ~80 s of loss at 2.56 s spacing (cell C).
- Commands: install a build with `sensorTsNs=` in the gap log (added
  2026-11-17, built in the cleanup pass). Then `getprop persist.traced.enable`;
  `settings get global airplane_mode_on` (must be 1); force-stop;
  `logcat -c`; `perfetto --txt -c - -o
  /data/misc/perfetto-traces/protocam-camera-modem.pftrace` with the config
  on stdin; start the lab app at camera 2 / 100 FPS / `qualify_seconds 230`;
  after ~245 s, the filtered ProtoCam logcat, force-stop, `pull` of that one
  trace file, and `rm` of it. Every command needs the user's consent first.
- Analysis: Perfetto trace processor (`pip install perfetto`, which
  downloads Google's `trace_processor`; needs consent) or ui.perfetto.dev
  (in-browser, no upload). Align each gap by `sensorTsNs` (sensor clock; the
  trace's clock snapshots convert BOOTTIME/MONOTONIC). Check whether the camera
  start-of-frame IRQ is absent at each gap, and what fired 20–50 ms before it,
  against the same windows in the control minute.
- Vetting notes: Perfetto needs `traced` and `traced_probes`. A user build may
  refuse clock/interconnect/RPMh events, so check the trace stats for setup
  errors. Firmware-side rail switching (AOP/RPMh) is invisible to Linux: the
  trace gives exact timing correlation, not the electrical mechanism.

Further experiments if reopened (items marked *user* need a person):

0. Separate the coupling path (in order of value):
   a. *user* — Cellular data load: Wi-Fi off, a large download running over
      cellular during a 7-minute 100 FPS cell. A continuously connected modem
      does not do idle paging wake-ups. Clean or reduced loss means sleep/wake
      transitions (platform power management) are the trigger. More loss
      under heavy upload means transmit power/RF. Loss in step with CPU load
      means interrupt latency.
   b. Perfetto trace restricted to IRQ, cpu-idle, and cpu-frequency events
      (no scheduler or process data, so no app names): check whether each
      missing start-of-frame coincides with modem IPC interrupts
      (glink/smp2p/ipcc) or clock/idle transitions. Needs the user's
      explicit OK.
   c. Calibrated 119 FPS against advertised 120 (needs a lab curated-rate
      change): loss at 119 but not 120 means the untuned override mode is the
      fragile part, not the frame rate.
   d. Cross-device: other Snapdragon phones running the lab path; Pixel 8
      (Tensor SoC with a separate modem) only for advertised modes.
1. *user* — Does the network configuration change it? LTE-only versus 5G
   allowed, another SIM/carrier, or a location with strong versus weak
   signal (weak signal means more neighbour-cell measurement). 7-minute
   cells, as in `EXPERIMENTS.md`, "Airplane-mode A/B".
2. Repeat the airplane-mode A/B/A once more on another day, to rule out a
   coincidental quiet episode.
3. Perfetto trace (sched, irq, power) for 30 s during a 100 FPS run; look for
   an IRQ or kernel thread phase-locked to 1280 ms and for what runs
   20–50 ms before each missing start-of-frame.
4. A calibrated run just below 120 (add 118 or 119 to the lab curated rates)
   to separate "override path" from "frame rate" as the vulnerability.
5. ~~Start-phase choice~~ — ruled out offline: the burst windows are fixed in
   absolute time and drift across the frame grid at every rate, so no
   session start phase avoids them.

The trigger is known but not fixable from the app. Do not describe any
calibrated rate as temporally qualified unless the run was made with cellular
off, and keep `LOST n` in the status line.

## Open problem 2 — other measured defects and boundaries

- **3840x1608 at 100 FPS loses about 5% of slots** (three runs, 40 °C,
  thermal status 2), in a pattern unlike the 1.28 s lattice. The other six
  sizes do not. Not yet known whether it is thermal; retest cool and on AC.
- **GPU-path photo can cost one frame** at some output sizes (3 of 4 at
  2580x1080 even after moving the pixel copy to a worker; 0 of 3 at other
  sizes). The stall is in the capture frame's off-screen render plus
  pixel-pack readback. Ideas: read back at reduced size, or take the photo
  from a second small FBO pass spread over two frames.
- **GPU path at public fixed 120 delivers 60 FPS on this HAL.** Full-rate GPU
  processing of batched modes needs an encoder-class input (PRIVATE
  `ImageReader` + `AHardwareBuffer` import through the retained JNI path).
  Expect the same question on the Pixel 8, whose high-speed modes are all
  public fixed ranges.
- **Logical camera 0 advertises high-speed modes that never deliver a frame**,
  and closing it wedges the phone's camera service for 65–70 s. The app now
  records the failure, falls back, keeps its UI responsive, and reopens when
  the service returns, but every attempt still costs that minute for all
  camera clients on the phone. Because the Play failure record is transient
  (10-minute expiry) the first launch after expiry tries camera 0 again; a
  second failure makes it `FAILED_REPRODUCIBLE` (7 days). **Since
  2026-11-17** the catalog ranks advertised-only modes on a logical
  multi-camera below physical cameras, after local observations and recorded
  failures and ahead of the backend's hint. A fresh install therefore opens a
  physical camera first, and camera 0 is tried only if chosen explicitly or
  if nothing else is left (`ModeSelectionTest`). This is unit-tested only: the
  phone was disconnected and the build is not installed.

## Not validated in this pass

- **Pixel 8:** never connected. Nothing in Goal 5 was measured. The lab
  fallback to `public_camera2` on non-OnePlus devices is unit-tested only.
- **External power, and cool versus warm:** all long runs were on battery at
  38–41 °C; the only cooler data are short runs at 30–32 °C.
- **Landscape and reverse orientations:** validated from logged applied
  transforms, in-app geometry probes, file metadata, and a numeric overlay-fit
  check, not from screen captures (see the rule above).
- **Permission-denied flow and front cameras:** not exercised (no front
  camera advertises a high-speed mode on this phone).
- **Request `SENSOR_TIMESTAMP` versus image timestamps frame by frame:** only
  compared at one-second window granularity.

## How to continue

```powershell
# Qualified lab baseline, 105 s of evidence
powershell -ExecutionPolicy Bypass -File tools\run-capture.ps1 -Name baseline -Flavor lab -Seconds 110 `
  -Extras '--es camera_id 2 --ei high_speed_fps 100 --ei qualify_seconds 105'

# Whole cohorts (tag every cohort; never merge them)
powershell -ExecutionPolicy Bypass -File tools\lab-qualification.ps1 -Phase cadence-long -Tag ac_cool
powershell -ExecutionPolicy Bypass -File tools\summarize-runs.ps1 -Pattern 'ac_cool_*'

# Pixel 8 (pass its serial): install both, export the catalog, run the matrix
adb -s <serial> install -r app\build\outputs\apk\play\debug\app-play-debug.apk
adb -s <serial> install -r app\build\outputs\apk\lab\debug\app-lab-debug.apk
powershell -ExecutionPolicy Bypass -File tools\run-capture.ps1 -Serial <serial> -Name pixel_catalog `
  -Flavor lab -Seconds 20 -Extras '--ez dump_catalog true --ei qualify_seconds 15'
powershell -ExecutionPolicy Bypass -File tools\orientation-matrix.ps1 -Serial <serial> -Flavor play `
  -CameraId <id> -Fps 120 -Sources '<legal sizes from the catalog>'
```

`dump_catalog` logs every camera, facing, sensor orientation, physical IDs,
each legal rate with its guarantee, each source size with its observation
state, and the AVC encoder limits.

## Installed on devices

OnePlus CPH2749: both packages are from the Phase 2 Compose UI build at
commit `4ef28b0` (play 77 / lab 81 tests, lint 0 issues, `audit-dex.ps1`
PASS), installed 2026-11-17 20:45 and verified with airplane mode on: smoke
runs and the full orientation matrix passed (see
`CLEANUP_AND_ROADMAP_PROMPT.md`, Phase 2 status).

- Both packages force-stopped. Global settings are as found
  (`stay_on_while_plugged_in=0`, auto-rotate on); airplane mode was
  switched only by the user, and was off at the end. The logcat buffer is
  still 16 MB from an earlier `adb logcat -G 16M` (the user chose to keep
  it).
- Pixel 8: nothing installed; it was not connected.
- The pass left 70 test takes (461 MB) in `Movies/ProtoCam` and 82 photos in
  `Pictures/ProtoCam` on the OnePlus (file names timestamped 2026-11-16 21:14
  or later).

Details are in the last section of `EXPERIMENTS.md`.
