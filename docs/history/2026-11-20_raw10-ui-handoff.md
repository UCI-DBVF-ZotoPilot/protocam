# Handoff: expose RAW10 and 1280x800 capture as UI in ProtoCam (lab first)

From: the marker-compare / payload-detection session (2026-11-20). For: the "FABLE_ONESHOT_PROMPT
execution" session (ProtoCam).

## Why

The payload-detection work lost most of its signal to compression.
- **H.264, 8 Mbps:** the phone footage kept only **7-33%** of the beacon detector's score.
- **MJPEG:** even intra-only MJPEG lost **60-70%** on 1-3 px LED blobs.
- **The real clips:** the daylight clip (16:09) and the night clips were H.264 MP4s, not RAW10.

ProtoCam can already capture RAW10 at exactly 100 FPS, but only through adb launch extras. The user
wants **RAW10 capture and 1280x800 output reachable from the UI**, so the measurement takes can be
shot uncompressed.

## What already works (from CLEANUP_AND_ROADMAP_PROMPT.md ~L808-1010, EXPERIMENTS.md, README.md)

**RAW10 at 100 FPS** (lab build, camera 2, airplane mode), via the Qualcomm backend's own high-speed
plan:

```
BASE = --ez raw_probe true --es capture_backend qualcomm_hidden --ez raw_force_hs true
       --ei raw_session_type 1 --es raw_private_size 1280x720
       --ez raw_private_encoder true --ei raw_fps 100 --es raw_camera 2
stream + stats:  BASE --es raw_format raw10 --ei raw_seconds 10
record:          BASE --es raw_format raw10 --ei raw_seconds 11 --ei raw_record_frames 1000
```

- **Results:** Q1b gave 991 frames at exactly 100.000 FPS, 0 lost. B1b recorded **1000/1000 frames,
  0 dropped, every gap 10.000 ms** (15.7 GB at about 1,574 MB/s wall, right at the write limit).
- **Frames:** full mosaic **4096x3072 RAW10** (15.7 MB each, row stride 5120), plus per-frame
  metadata (sensor timestamp, exposure, ISO, frame duration).
- **Output:** `files/raw/seq_<millis>/` (`header.txt`, `frames.csv`, `frame_NNNNN.raw`). Each
  recording deletes the previous one.
- **Offline conversion:** `tools/raw-sequence-convert.py`.
- **Code:** `RawProbe.kt`, `RawSequenceRecorder.kt`, `Raw10.kt`, `RawSequence.kt`, `LaunchRequest.kt`
  (the `EXTRA_RAW_*` keys), `LabCameraHooksImpl.kt`, `QualcommCaptureBackend.finalizeGeneratedRequests`.

**1280x800 output:** the GPU path (`output_width` / `output_height` extras), for example a 1920x1080
source at 100 FPS centre-cropped to 1280x800. MP4 files are named
`ProtoCam_<time>_src1920x1080_out1280x800_100fps.mp4`. This path is **encoded** video.

## What to build (lab flavor first; keep the Play build compiling and audited)

1. **Capture mode in Settings / the main screen:**
   - **Video (encoded):** today's behaviour.
   - **RAW10 burst (lab only):** start the RawProbe forced path with the plan above from a button;
     choose a duration (1-10 s, at most 1000 frames).
     - Show live frame count, dropped frames, gaps and storage left.
     - Keep the 1280x720 private preview on screen.
     - Warn that a new burst deletes the previous sequence, or keep N sequences with an explicit
       delete.
2. **Output size selector:** 1280x720 / **1280x800 (OV9281 format)**, mapped to the GPU path's
   output size (source 1920x1080 at 100 FPS, centre crop).
3. **Exposure and ISO** for RAW10 (`raw_exposure_ns`, `raw_iso`) as manual fields, because AE
   fights the measurements (daylight wants about 0.03-0.1 ms).
4. **Optional, decide first: an on-device 1280x800 RAW window.**
   - RAW10 is 4096x3072 of the phone sensor. A 1280x800 *crop* of it is a narrower field of view
     than the OV9281's 70°. Matching the OV9281 needs a bin plus crop, so it is better done offline
     in the converter, keeping full RAW.
   - Storage is the real limit: full RAW10 is about 1.57 GB/s. A cropped or binned RAW window
     would allow longer takes.
   - Report the trade-off before implementing.
5. **Take metadata:** carry the mode, output size, exposure and ISO into the take sidecar
   (TAKE_FORMAT.md), so the detector side knows what it got.

## Constraints from the user's standing rules (memory)

- Show every adb command; never read personal files off the phone; no phone screenshots.
- **Lab first.** The Play build must keep compiling and pass its audit.
- RAW frames are camera footage: copying them to the PC is a deliberate, user-confirmed step.
- **Never close capability goals** (RAW, NIR, FPS limits): park them with bypass routes.

## Done when

From the lab UI alone, without adb extras, the user can:
- record a 5-10 s **RAW10 100 FPS** burst with **0 dropped frames**, visible in the UI;
- record **1280x800 100 FPS** encoded video;
- set exposure and ISO manually.

Both must be logged in the take sidecar, with a device run proving each.
