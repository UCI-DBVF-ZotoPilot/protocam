# ProtoCam

## About
ProtoCam is an Android camera app that records 100 FPS video with an exact, sensor-timed frame clock. 
More importantly, it uses the Android Camera framework to get RAW10 images; uncompressed footage that 
is superior for understanding the recording without compression artifacts. Right now, it's used to emulate
the ArduCam (based on OV9281) camera until we can actually work with that camera. This app also has shown
the implications of using a compressed feed that we'll get over USB vs. uncompressed CSI. 

## End Architecture
beacon -> **camera (ProtoCam for now)** -> detector -> pose -> MAVLink -> ArduPilot
Decisions that were made:
[dbvf-beacon docs/overview.md](https://github.com/UCI-DBVF-ZotoPilot/dbvf-beacon/blob/main/docs/overview.md).

## How 100 FPS was attained (extraneous, but extremely interesting so I figured I'd put this in)

1. **The phone wouldn't do it through the normal API.** Android's public camera API only allows
   the high-speed rates a phone advertises (here 120 and 240 FPS), and 100 FPS was not one of them.
   ([research/hidden-api.md](docs/research/hidden-api.md)).
2. **Adjusted builds for generality** The **lab** build adjusts the camera's internal frame-rate
   request so it runs at a rate that divides the sensor's line clock exactly (64-100 FPS),
   using hidden and Qualcomm vendor APIs on our test phone (OnePlus CPH2749, camera 2). The **Play**
   build uses only the public API and is audited on every build (`tools/audit-dex.ps1`) so none of
   the lab code leaks into it. This was because at the time, I figured it would be interesting to 
   potentially generalize this into capture software to emulate a camera to a usable degree of accuracy
3. **Measure exact framerate.** Every take logs measured FPS and lost frames. A rate counts as
   qualified only after 10,000 frame intervals with zero loss.
4. **Qualcomm architecture revealed an interesting bug** There was a bug in the hardware that for 
   some reason, caused rare single skipped frames, in bursts. It turned turned out to follow the 
   modem's activity. With airplane mode on, a 7-minute 100 FPS run lost nothing. Field takes are 
   therefpre, shot in airplane mode. I still don't know why this happens, but I'm willing to chalk it 
   up to the specific design of this phone's internals. Most of its components are from Qualcomm,
   allowing a reasonable hypothesis that the internal wiring of these components could cause them to
   impact each other. The camera subsystem is Qualcomm's Spectra camera subsystem, on-board the 
   Snapdragon chip, which also houses the CPU, GPU, modem, etc. and these are subsystems known to
   compete for memory and also communicate through the same interrupt channels, and maybe more
   relevantly, share power rails. It is entirely possible that somehow, the issue causing the 
   frame loss was due to a hardware bug pertaining to these shared elements.
   ([experiments.md](docs/experiments.md#airplane-mode-ab-2026-11-17-usb-adb-pc-usb-power))
5. **The camera encoder was damaging to visual data.** The first LED clip showed that the default encoder
   (8 Mbps, a keyframe every second) damaged faint blinks and lost color. So the lab build gained
   encoder controls and a **CV capture preset**: high bitrate, one keyframe per take, and denoising,
   sharpening and stabilization off, with the camera's settings locked and logged per frame. This 
   essentially is a control to stop the encoder from further interfering; compression is already
   damaging as is.
6. **Matching the drone camera and logging everything.**
   - A GPU stage crops to **1280x800**, the OV9281's format.
   - Each take writes a **sidecar** with per-frame timing, drops and IMU data on the same clock
     ([take-format.md](docs/take-format.md)).
   - **RAW10** (uncompressed sensor data) records at exactly 100 FPS, so measurements can avoid
     compression entirely.

## Quick start

Android Studio's JDK (the shell has no `java` on PATH):

```powershell
$env:JAVA_HOME = "$env:LOCALAPPDATA\Programs\Android Studio\jbr"
.\gradlew.bat :app:testLabDebugUnitTest :app:assembleLabDebug :app:assemblePlayDebug
powershell -ExecutionPolicy Bypass -File tools\audit-dex.ps1     # must print DEX AUDIT: PASS
```

Record a scripted 100 FPS take on the lab build (logs go to `test-logs\`):

```powershell
powershell -ExecutionPolicy Bypass -File tools\run-capture.ps1 -Name demo -Flavor lab -Seconds 20 `
  -Extras '--es camera_id 2 --ei high_speed_fps 100 --ei auto_record_seconds 12 --es capture_preset cv'
```

How to drive the app, every launch extra, the cadence labels and the code architecture:
[docs/app-reference.md](docs/app-reference.md).

## Layout

```
app/src/main   shared app: camera session, recorder, GPU transform, RAW probe, take sidecars, UI
app/src/lab    lab flavour: Qualcomm backend and hidden-API hooks (exact 100 FPS on the test phone)
app/src/play   Play flavour: public Camera2 only (audited: no vendor code in the APK)
tools/         ADB capture scripts, dex audit, Python readers (take-join, RAW converters)
docs/
  app-reference.md   using the app, launch extras, cadence classes, architecture
  experiments.md     dated device log: every measurement
  take-format.md     take sidecar format (JSON + CSVs)
  code-review.md     refactoring plan and its status
  research/          hidden API, camera emulation, OV9281 emulation scoping
  history/           agent prompts and hand-overs, kept for the record
```

## Status

- **Measured on the phone:**
  - lab build, camera 2: exact 100 FPS (every gap 10.000 ms) with 0 lost frames in 60 s takes,
    in airplane mode;
  - CV capture preset and take sidecars (frames, drops and IMU joined on the sensor clock);
  - RAW10 at 100 FPS via launch extras (1000/1000 frames).
- **Built, not yet run on the phone:**
  - RAW10 burst and manual exposure/ISO from the UI;
  - drop provenance and the GPU stress test.

## Next steps

1. Device-check the UI RAW10 burst (5-10 s, 0 drops) and manual exposure.
2. Lossless Y8 or RAW10 region-of-interest takes for beacon measurements (P0-3).
3. The remaining GPU pipeline split ([docs/code-review.md](docs/code-review.md)).

**Data:** take files and RAW sequences stay on the phone or the lab PC (`test-logs/` and
`snapshots/` are gitignored). Copying RAW frames off the phone is a deliberate, confirmed step.
