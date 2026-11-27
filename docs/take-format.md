# Take sidecar format (format version 1)

Every video ProtoCam records gets a set of sidecar files. They record what
the camera, ISP, encoder and phone did during the take, plus who labelled it
what. The files are written when the take ends.

| File | Where | Content |
| --- | --- | --- |
| `<take>.mp4` | `Movies/ProtoCam/` | The video. Container PTS start at 0; the codec PTS before that offset is the sensor timestamp in µs. |
| `<take>.json` | `Documents/ProtoCam/` | Take metadata (below). |
| `<take>_frames.csv` | `Documents/ProtoCam/` | One row per MP4 sample. |
| `<take>_drops.csv` | `Documents/ProtoCam/` | One row per gap between samples, with where the frames were lost. |
| `<take>_imu.csv` | `Documents/ProtoCam/` | Gyroscope, accelerometer and rotation-vector samples. |

`<take>` is the MP4 name without `.mp4`, for example
`ProtoCam_20261119_100752_524_src1280x720_out1280x800_100fps_cv`. The
sidecars live in Documents because Android's Movies collection accepts only
video files. Fetch them over USB (MTP), or with:

```powershell
adb pull /sdcard/Documents/ProtoCam
```

A reference reader that joins frames and IMU data is
`tools/take-join.py` (standard library only; run `--self-test` to check it).

## Clocks

| Value | Clock |
| --- | --- |
| `sensor_timestamp_ns`, the codec PTS × 1000 | The camera clock: start of exposure of the first row. `clocks.cameraTimestampSource` is `realtime` (the boot-time clock) or `unknown` (monotonic, but on an undeclared base). |
| `result_arrival_boottime_ns`, IMU `timestamp_ns`, `clocks.startBoottimeNs` | Boot time (`SystemClock.elapsedRealtimeNanos`; `SensorEvent.timestamp` uses the same base). |
| `clocks.startMonotonicNs` | Monotonic (`System.nanoTime`), sampled together with `startBoottimeNs`. |

**Checking the camera clock when the source is `unknown`.** Compute the
median of `result_arrival_boottime_ns - sensor_timestamp_ns`:
- If it is a plausible pipeline latency (0-500 ms), the camera uses boot
  time.
- If it is plausible only after subtracting
  `startBoottimeNs - startMonotonicNs` (the time spent suspended), the camera
  uses the monotonic clock.

`take-join.py` makes this check and prints its verdict.

**Mid-exposure time.** The sensor timestamp marks the start of the first
row's exposure. To get mid-frame, mid-exposure time, add exposure / 2 plus
the rolling-shutter skew / 2. The skew is 5.625 ms on the OnePlus camera 2
at 100 FPS, and is reported in QUAL lines.

## `<take>_frames.csv`

| Column | Meaning |
| --- | --- |
| `sample_index` | Index of the sample in the MP4 video track, from 0. |
| `container_pts_us` | PTS in the MP4 (the first sample is 0). |
| `source_pts_us` | Codec PTS: the sensor timestamp truncated to µs. Always present. |
| `key_frame` | 1 for a sync sample. |
| `bytes` | Encoded size of the sample. |
| `sensor_timestamp_ns` | From the matching capture result (within 1 µs of `source_pts_us`); empty when results were not collected. |
| `frame_number` | Camera frame number. It does **not** advance over a HAL slot skip, so gaps show only in timestamps. |
| `exposure_ns`, `iso`, `focus_diopters` | As reported for that frame. |
| `result_arrival_boottime_ns` | When the app received the result. |

Per-frame results are collected for the whole take when the CV preset
(`capture_preset cv`) is on, or with `qualify_seconds`. In the standard
preset the result callback stops about 3 s after start, so most rows carry
only the sample columns. `cadence.resultsCoverTake` says which case applies.

## `<take>_drops.csv`

| Column | Meaning |
| --- | --- |
| `after_sample_index`, `after_source_pts_us` | The sample before the gap. |
| `missing_slots` | Frame slots missing, from the planned frame period. |
| `provenance` | `sensor-skip`: results covered the gap and none arrived, so the camera never delivered the frames. `not-encoded`: the camera delivered results in the gap but no sample was written (lost in the GPU stage or the encoder). `unknown`: results were not being collected. |
| `results_in_gap` | Capture results with timestamps inside the gap. |
| `frame_number_delta` | Frame-number step across the gap, when both ends have results. |

## `<take>_imu.csv`

| Column | Meaning |
| --- | --- |
| `sensor` | `gyro` (rad/s), `accel` (m/s², gravity included), `game_rotation` and `rotation` (unit quaternion x, y, z, w). |
| `timestamp_ns` | `SensorEvent.timestamp` (boot time). |
| `x`, `y`, `z`, `w` | Values in the device coordinate frame (`w` only for rotation vectors). |
| `accuracy` | `SensorManager.SENSOR_STATUS_*`. |

Samples arrive at the fastest rate the device allows (about 470 Hz for the gyroscope and accelerometer on the OnePlus CPH2749, lab build; Play caps at 200 Hz). Logging starts when recording is requested, so the first few frames (about 30 ms, the camera-to-encoder latency) can predate the first IMU sample. The rates achieved
are in `imu.sensors[].samples` over the take's span.

## `<take>.json`

| Key | Content |
| --- | --- |
| `format`, `formatVersion` | `"protocam-take"`, `1`. The version changes only when a field changes meaning or is removed. |
| `video` | `fileName`, `relativePath`. |
| `files` | Names of the `frames`, `drops` and `imu` CSVs. |
| `device` | Manufacturer, model, device, OS release, SDK, build ID, fingerprint. |
| `app` | Package, flavor (`lab` or `play`), version name. |
| `capture` | Backend and version, camera ID, source and output size, pipeline, rotation, mirror, scale mode, mono, test pattern, emulation profile (compact text) and `cropOffsetRows`, requested and effective FPS, cadence guarantee, zoom, preset, requested ISP controls, backend plan detail. |
| `cadence` | `missingSlots`, `gapEvents`, `missingByProvenance`, `resultsCoverTake`, and results seen, matched and unmatched. |
| `encoder` | MIME, profile, rate mode, `gopFrames`, `keyFrameIntervalS`, `qpMax`, requested, negotiated and measured bitrate (bit/s), samples, bytes, `durationUs`, `keyFrameIndices` (all of them). |
| `isp` | Per-frame counts of each reported mode (`nr`, `edge`, `eis`, `ois`, `tonemap`, `aeMode`, `aeLock`, `awbLock`, `afMode`, keyed by the Camera2 constant), and exposure, ISO and focus ranges over the frames with exposure held (`heldConstant`). Covers the frames whose results were seen during the take. |
| `clocks` | See above. |
| `deviceState` | `start` and `stop`: airplane mode, Wi-Fi, Bluetooth, power source, battery percent and temperature, thermal status, power save. |
| `labels` | `atStart` and `atStop`: operator labels (`beacon`, `mode`, `distance_m`, `height_m`, `notes`, plus any key from `take_labels`). |
| `imu` | Whether IMU data was logged, the sample count, first and last timestamps, and per sensor its label, name, vendor, `minDelayUs` and samples. |

Labels are set in Settings, under **Take labels**, or by launch:
`--es take_labels "beacon=on;mode=mseq63;distance_m=9"`. They persist between
takes until changed. Notes can be edited during a take, and the values at
stop go into `atStop`.
