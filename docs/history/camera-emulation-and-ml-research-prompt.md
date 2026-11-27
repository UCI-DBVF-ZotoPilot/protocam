# Research prompt: OV9281 camera emulation and ML data tooling for ProtoCam

Copy everything below the line into a research-capable agent. It is written to
stand alone; the agent does not need the ProtoCam source.

---

## Your role

You are a senior research engineer in computational imaging, sensor
characterization, and on-device machine learning. Produce a decision-grade
research report, not a tutorial. A small team will use it to decide what to
build, what to buy, and what to stop attempting.

## What already exists (treat as fixed facts)

ProtoCam is an Android Camera2 application with these measured properties:

- **Source capture.** A OnePlus CPH2749 (Qualcomm) phone delivers 1280x720
  through 3840x2160 at an exact, sensor-timed 100.000 FPS (also 64, 75, 80,
  96, and line-quantized 90.014 / 110.029) through a lab-only vendor path, and
  120/240 FPS through public Camera2 constrained-high-speed sessions. The
  phone sensor is a rolling-shutter Bayer colour sensor behind an IR-cut
  filter. In its native-120 mode it runs at 192,000 sensor lines per second.
- **Open timing issue.** On that phone the calibrated (non-advertised) rates
  intermittently lose single 10 ms slots at the sensor/HAL level, on a
  ~1.28 s time lattice, independent of anything the app controls. The publicly
  advertised 120 FPS mode is clean. Any proposal must state whether it needs
  gap-free 100 FPS or can tolerate/flag missing slots.
- **High-speed RAW is not available.** Constrained-high-speed sessions expose
  only processed ISP output (PRIVATE/YUV-class buffers to preview and video
  encoder surfaces). RAW capture exists only in ordinary 30 FPS-class sessions.
  Verify whether any current Android/Qualcomm/Google mechanism changes this
  and cite it; otherwise design around it.
- **GPU transform stage.** A public EGL/GLES pipeline sits between the camera
  and the H.264 encoder: `camera SurfaceTexture -> crop / uniform scale /
  rotate / mirror / per-pixel fragment stage -> encoder surface`, preserving
  the sensor timestamp on every frame (`eglPresentationTimeANDROID`). Measured
  cost at 1920x1080 -> 1280x800, 100 FPS is about 1.4 ms per frame. This
  fragment stage is the insertion point for emulation and preprocessing.
- **Outputs.** H.264/MP4 with source and output resolution named separately,
  JPEG snapshots, and per-run evidence logs (cadence, gaps, power, thermal).
- **A second phone** (Google Pixel 8) is available as a non-Qualcomm control.

## The target

An **Arducam OV9281 global-shutter monochrome USB (UVC) camera module**,
nominally 1280x720 at 100 FPS (sensor native 1280x800, up to 120 FPS) with an
M12 lens of roughly 70 degrees horizontal field of view. The user's downstream
consumers are machine-vision pipelines trained or tuned on that module.

The question is **not** "can the phone look like an OV9281?" It is: *for which
named downstream tasks, under which stated conditions, can phone-captured data
substitute for OV9281 data, with what measured error and what calibrated
confidence — and where is substitution physically impossible?*

## Rules for your report

1. **Cite everything.** Prefer primary sources: sensor and lens datasheets,
   OMNIVISION and Arducam documentation, Android Open Source Project and
   Android developer documentation, Qualcomm and Google documentation, EMVA
   1288, ISO 12233 / 15739, peer-reviewed papers (give venue and year), and
   maintained open-source repositories (give commit or release). Mark any
   claim you could not source as **unverified**.
2. **For every method or component give:** licence, hardware/device
   requirements, computational cost on a current phone SoC and on a
   workstation GPU, expected accuracy with the metric and dataset it was
   measured on, known failure modes, and a **falsifiable validation protocol**
   (what measurement would prove it does not work).
3. **Separate three kinds of statement:** measured by others (cite),
   derivable from physics (show the derivation), and your estimate (label it
   and give a range, not a point).
4. **Never present an unconstrained generative model (GAN/diffusion
   image-to-image without physical constraints) as physical emulation.** It
   may appear only as a labelled appearance-level baseline or augmentation.
5. **No single similarity percentage.** Report task-specific and
   condition-specific equivalence ranges.
6. State the date of your research and flag anything likely to be outdated.

## Part A — Physical model of the target module

Establish, with sources, and note where the datasheet and the shipped Arducam
module can differ:

- Exact module SKU(s), board revision, sensor (OV9281 vs OV9282 variants),
  interface (USB UVC vs MIPI CSI-2), firmware/bridge chip, and whether the UVC
  path adds processing or compression (MJPEG vs YUY2 vs raw Y8/Y10).
- Active array, output modes and their frame rates, pixel pitch, optical
  format, bit depth (8/10-bit), full-well and conversion gain if published,
  monochrome quantum efficiency curve, **NIR response**, presence or absence
  of an IR-cut or band-pass filter on the shipped module.
- Global-shutter behaviour: exposure range, parasitic light sensitivity /
  global-shutter efficiency, exposure and analogue/digital gain controls and
  their UVC mappings, black level, any automatic exposure in the bridge.
- Trigger and synchronization: FSIN, strobe output, external trigger modes,
  what the USB module actually exposes, timestamp source and jitter over UVC,
  host-side timestamping limits.
- Lens: focal length, f-number, distortion model and magnitude, field of view
  per mode (crop vs bin), focus mechanism, MTF or measured sharpness,
  vignetting, flare/ghosting, relative illumination.
- Noise: read noise, dark current, DSNU, PRNU, row/column fixed-pattern and
  temporal noise, hot pixels, temperature dependence. Give published numbers
  where they exist and an EMVA 1288 measurement plan where they do not.
- Transport and compression artefacts, dropped-frame behaviour, USB bandwidth
  limits at 100/120 FPS.

Then produce a table with three columns: **modelable from phone data**,
**modelable only with added calibration**, and **never sensed by the phone**
(at minimum: simultaneous global exposure, wavelengths blocked by the phone's
IR-cut filter, sub-pixel detail lost to the phone ISP's denoise/sharpen/
compression, and hardware trigger timing). For each "never sensed" row state
the physical reason and what auxiliary hardware would supply the signal.

## Part B — Calibration and emulation architecture

Evaluate and recommend, with protocols:

- **Rig:** rigid side-by-side stereo pair versus beam splitter. Parallax
  error versus scene depth, light loss, alignment tolerance, cost, and which
  calibrations each makes possible or impossible.
- **Timing calibration:** LED timecode arrays or binary LED counters,
  photodiode plus oscilloscope/logic analyser, measurement of phone rolling-
  shutter row time and readout direction, phone exposure-start timestamp
  semantics (`SENSOR_TIMESTAMP`, `SENSOR_INFO_TIMESTAMP_SOURCE`,
  `SENSOR_ROLLING_SHUTTER_SKEW`), camera-to-IMU time offset estimation, and
  UVC timestamp alignment.
- **Geometric:** intrinsics, distortion (which model, how many parameters),
  extrinsics, field-of-view coverage check, remap mesh generation, sub-pixel
  accuracy targets and how to verify them (ChArUco/AprilGrid, reprojection
  error budgets).
- **Radiometric:** camera response function recovery from ISP YUV, exposure
  and gain mapping between devices, black/white levels, tone-curve and gamma
  inversion, the limits of "unprocessing" ISP output, colour-to-monochrome
  mapping as a spectral-basis fit (not a fixed luma weighting), and the error
  introduced by metamerism under unseen illuminants.
- **Optics and noise:** MTF/PSF measurement (slanted edge, point source grid),
  target blur synthesis, vignetting, flare; noise synthesis (Poisson-Gaussian,
  heteroscedastic, fixed-pattern, row noise) and why adding target noise to
  already-denoised phone output is not equivalent to capturing with the
  target.
- **Temperature and drift:** sweeps, how often recalibration is needed, and
  drift detection.
- **Architecture:** `source frames -> measured source inverse -> canonical
  scene-linear representation -> deterministic target renderer -> small
  learned residual`. Justify deterministic physics first and a small,
  uncertainty-aware learned residual second. Quantify what the residual is
  allowed to change.
- **RAW versus ISP YUV:** what a 30 FPS RAW side-channel could contribute
  (e.g. radiometric calibration, noise model, ISP characterization) when the
  high-speed stream is ISP-only.
- **240 FPS to 100 FPS global-shutter synthesis:** row-time-aware resampling,
  optical flow choice and cost, gyro fusion, occlusion handling, independently
  moving objects, illumination flicker (mains 100/120 Hz, PWM LEDs) and its
  interaction with rolling readout, exposure-time mismatch (motion blur
  cannot be removed, only added), and hard uncertainty limits. Give the
  conditions under which this is expected to beat simply using the 100 FPS
  rolling stream, and a protocol that could show it does not.
- **Higher-fidelity hardware tiers,** each with BOM, integration effort, and
  expected gain: an external NIR-sensitive or global-shutter auxiliary
  sensor, an event camera, and **direct UVC capture of a real OV9281 on the
  phone** (Android external-camera HAL limits, USB host/libuvc-style access,
  achievable frame rate and timestamp quality, power draw).
- **`SensorProfile` schema:** propose a concrete, versioned, serializable
  schema (fields, units, types) covering identity, modes, geometry, timing,
  radiometry, spectral basis, noise, optics, ISP description, validity ranges
  (lux, spectrum, exposure, gain, temperature, motion), model hashes,
  calibration version and provenance (rig, target serial, dataset and tool
  hashes), per-task adapters, and uncertainty gates. Explain how N sensors map
  through a canonical domain instead of N² pairwise models, and when a
  pairwise residual is justified.
- **Confidence and out-of-distribution rejection:** concrete detectors and
  thresholds for clipped/saturated data, insufficient field of view,
  NIR-dependent scenes, excessive motion or occlusion, flicker, calibration
  drift, thermal state, missing temporal slots, and disagreement between
  models. Specify per-frame and per-region confidence outputs.

## Part C — Machine-learning compatibility, not visual imitation

- Define equivalence by **downstream task agreement against a real target
  module**: fiducial detection and pose (AprilTag/ArUco/ChArUco), optical
  flow, feature tracking and visual odometry, object detection, multi-object
  tracking, segmentation, stereo/depth, motion analysis, and "the user's own
  sensor pipeline" (give a template for evaluating an unknown pipeline as a
  black box). For each: metric, acceptance threshold rationale, and the
  minimum paired dataset size with a power/variance argument.
- Compare, with evidence: pixel-level translation, feature-level domain
  adaptation, task-specific student/distilled models, calibration-aware
  augmentation, sensor-transfer methods, and domain randomization centred on
  measured distributions. State which need paired data, which need target
  labels, and which are robust to the "never sensed" list.
- Require validation on **held-out physical scenes, illuminants, motions,
  exposure/gain settings, and temperatures** — never adjacent frames of
  training sequences. Specify the split protocol.
- Require reporting **accepted-frame accuracy together with confidence
  coverage** (risk–coverage curves, calibration error), so a system cannot
  look good by silently rejecting hard frames.
- Give honest expected ranges per task for these tiers: ISP YUV + calibration;
  + 30 FPS RAW side-channel; + 240 FPS row-aware synthesis and gyro; +
  auxiliary NIR/global-shutter/event sensor; real OV9281 over UVC.

## Part D — ML data-preprocessing features for ProtoCam

Research how the app becomes a valuable capture and preprocessing tool even
where physical emulation is impossible:

- Synchronized **original, transformed, and emulated** streams from one
  capture, with a shared timebase; storage and bitrate implications; lossless
  or visually lossless options for the original.
- **Metadata sidecars:** a concrete per-frame and per-take schema — sensor
  timestamp, exposure, ISO/gain, focus distance, lens state, OIS/EIS state,
  orientation, intrinsics and distortion, crop/scale/rotation actually
  applied, source and output mode, capture backend and cadence guarantee
  class, measured cadence and missing-slot list, IMU samples, thermal and
  power state, app/profile/model versions and hashes. Recommend a container
  (e.g. sidecar JSON Lines, MP4 timed-metadata track, MCAP/ROS bag) with
  trade-offs.
- **On-device lightweight inference:** detection, segmentation, pose/
  keypoints, fiducials, tracking, sparse/dense optical flow, quality scoring,
  blur/occlusion/flicker detection, ROI extraction, active-learning frame
  selection, provisional auto-labelling. For each give candidate models with
  licences, measured or published latency on comparable SoCs, and whether it
  can run at 100 FPS, on a subsampled stream, or only offline.
- **Review and correction UI** on the phone and uncertainty display; what is
  realistically reviewable on a phone versus a workstation.
- **Export:** COCO, YOLO, mask formats, keypoints, MOT-style tracking, and a
  lossless raw-plus-metadata bundle. **Labels must never be burned into source
  pixels.** Define how provisional and human-verified labels are
  distinguished.
- **Runtime engineering:** model/profile selection and versioning,
  quantization, LiteRT/TFLite GPU delegate, NNAPI status and its deprecation
  path, Qualcomm QNN/AI Engine Direct, Google Tensor paths, memory and thermal
  budgets, batching versus latency, scheduling beside a 100 FPS encode, and
  explicit **dropped-frame behaviour** (inference may skip frames; capture
  must not).
- **Privacy, consent, offline operation, reproducibility, and dataset
  provenance**, including face/licence-plate handling and what must stay on
  the device.

## Part E — Phone versus computer partition (give a recommendation)

Evaluate each item and place it explicitly, with the deciding measurement:

**Likely on the phone at capture time:** deterministic crop/scale/rotate/
distortion/radiometric transforms; low-cost monochrome, noise, and ISP
approximation; timestamp and metadata capture; applying a calibration
profile; lightweight inference, tracking, fiducials, quality and OOD scoring,
provisional labels, ROI selection, preview; immediate confidence gating; and
always recording the original evidence.

**Likely on a workstation, offline:** paired-dataset synchronization and
calibration solving; RAW linearization and spectral/noise/PSF estimation;
optical-flow / global-shutter reconstruction research; model training, domain
adaptation, and hyperparameter sweeps; large foundation-model labelling;
human review; deduplication and curation; profile compilation and
quantization; regression suites; sensor-to-sensor task evaluation; and signed
deployment artefacts.

**Likely hybrid:** the phone records immutable originals plus complete
metadata and lightweight labels; the workstation calibrates, trains,
validates, and emits a versioned `SensorProfile`, transform assets, and
compact task models; the phone applies them in real time while retaining
originals and confidence; the workstation periodically audits drift and
retrains.

For each placement give expected FPS, latency, power, and the failure mode if
it were placed on the other side.

## Required deliverables

1. **Executive verdict** (one page): what is achievable, what is not, and the
   single most valuable next step.
2. **Source table** of every reference with licence and date.
3. **Capability matrix:** tasks × tiers × conditions, each cell a range with
   its evidence class (measured / derived / estimated).
4. **Staged prototype roadmap** with entry and exit criteria per stage:
   (0) characterization rig and timing truth; (1) deterministic appearance
   emulation in the GPU stage; (2) task-compatible emulation for one named
   task with confidence gating; (3) multi-sensor `SensorProfile` pipeline;
   (4) physical-target mode with a real OV9281 over UVC.
5. **Hardware bill of materials** with part classes, indicative cost, and
   alternatives (rig, beam splitter, targets, LED timing board, photodiode,
   light sources including NIR, thermal control, auxiliary sensors).
6. **Datasets:** existing public datasets that are actually relevant (with
   licences) and the paired dataset that must be collected, with a capture
   protocol and size estimate.
7. **Metrics and acceptance thresholds** per task, and the regression suite
   that guards them.
8. **Expected FPS, latency, power, and thermal** for each on-phone component.
9. **Failure-mode catalogue** mapped to the confidence/OOD detectors that
   catch each one.
10. **Product-mode recommendation** for three named modes — **appearance
    emulation**, **task-compatible emulation**, and **physical-target mode** —
    including the exact wording the UI may and may not use (it must never
    claim the phone "is" an OV9281).
11. **Open questions and the cheapest experiment that would resolve each.**

Where evidence is thin, say so plainly and propose the measurement instead of
guessing.
