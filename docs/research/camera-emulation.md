# OV9281 / Arducam emulation assessment

## Verdict

ProtoCam can emulate much of the **appearance, geometry, cadence, and encoded
interface** of the target camera. It cannot turn the phone sensor into a true
OV9281. The non-emulatable boundaries are global exposure, monochrome/NIR
spectral response, and deterministic hardware triggering/strobe timing.

The target profile is an Arducam 1280×720/100 FPS, approximately 70° horizontal
FOV UVC module based on the 1/4-inch, 3 µm-pixel monochrome global-shutter
OV9281. The sensor supports 8/10-bit RAW, 1280×800 up to 120 FPS, NIR response,
ROI, frame synchronization, and strobe features. Sources: [OMNIVISION OV9281](https://www.ovt.com/products/ov9281/),
[OV9281 product brief](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf),
and [Arducam module](https://www.arducam.com/arducam-100fps-global-shutter-usb-camera-board-1mp-720p-ov9281-uvc-webcam-module-with-low-distortion-m12-lens-without-microphones-for-computer-laptop-android-device-and-raspberry-pi.html).

## Estimated fidelity

These are engineering estimates, not measured scores. They assume paired
calibration against the exact Arducam module and that the phone lens covers at
least the target 70° horizontal FOV.

| Dimension | Estimated fidelity | Principal limit |
| --- | ---: | --- |
| Exact 100 Hz cadence | 98–100% | Already demonstrated; exposure timing still differs |
| Resolution and 8/10-bit quantization | 95–100% | Direct crop/resample/quantize |
| Static FOV, geometry, distortion | 90–98% | Cannot synthesize rays outside the phone FOV |
| Vignetting/lens shading | 85–95% | Flat-field calibration |
| MTF/sharpness appearance | 70–90% | Detail absent at capture cannot be recovered |
| Visible-light grayscale, controlled light | 80–92% | Paired radiometric/spectral fit |
| Visible-light response, unseen spectra | 55–80% | RGB-to-mono metamerism |
| OV9281 NIR response | 0–20% | Phone IR-cut filtering discards the signal |
| Noise/linearity/dynamic-range appearance | 70–90% | Can add noise, cannot recover clipping/sensitivity |
| Global-shutter look, static/slow motion | 80–95% | Rolling skew is small in easy scenes |
| Global-shutter look, fast motion | 20–60% at 100 Hz | Missing simultaneous exposure and occlusion data |
| Trigger/synchronization equivalence | 10–40% | No FSIN/strobe-grade timing from the app layer |

If forced into one score, a controlled visible-light “OV9281-compatible look”
is plausibly **75–88%**; general handheld scenes **60–75%**; machine-vision
equivalence involving NIR, fast motion, or triggers only **30–50%**.

## Proposed calibration and processing

Define the target explicitly as either bare OV9281 RAW or the complete Arducam
UVC output; the latter may include board processing and compression.

1. Rigidly mount both cameras, preferably through a beam splitter.
2. Calibrate intrinsics and distortion with ChArUco/checkerboard captures,
   following [Zhang calibration](https://www.microsoft.com/en-us/research/wp-content/uploads/2016/02/tr98-71.pdf).
3. Measure 70° FOV, slanted-edge MTF, vignetting, PRNU, flare, and field PSF.
4. Capture dark/flat frames over exposure, gain, and temperature; fit photon
   transfer, read noise, DSNU/PRNU, saturation, and linearity following
   [EMVA 1288](https://www.emva.org/wp-content/uploads/EMVA1288Linear_4.0Release.pdf).
5. Measure spectral response from roughly 400–950 nm and publish near-zero NIR
   confidence where the phone provides no source information.
6. Measure rolling-shutter skew, blur, latency, and jitter with moving edges,
   an LED timecode/strobe, and a photodiode.
7. Validate downstream feature tracking, optical flow, fiducial pose, and
   detection—not only image similarity.

Recommended real-time order:

```text
Camera2 linear source
→ geometry/FOV remap
→ RGB-to-target-mono response
→ target MTF and vignetting
→ response curve and clipping
→ shot/read/fixed-pattern noise
→ 8/10-bit quantization
→ encoder surface
```

Store this as a versioned `EmulationProfile` containing calibration hashes,
intrinsics/remap mesh, radiometric transform, lens shading/MTF, noise model,
shutter model, target SKU, and per-frame confidence.

## Implementation direction

Keep Camera2 session creation in Kotlin. For the first GPU pass, retain the
clean Java-managed buffer ownership and import its `HardwareBuffer`, or use a
`SurfaceTexture` EGL path. ProtoCam’s retained JNI/AHardwareBuffer prototype is
the correct place to revisit EGL/Vulkan fence ownership, but its native reader
must first resolve the measured rare delivery misses.

Warp + monochrome transform + vignetting + compact MTF/noise work should be
feasible at 1280×720/100 on the GPU. Dense 240→100 row-time-aware optical flow
for rolling-to-global-shutter approximation should be optional and expose a
confidence/fallback signal. Rolling-shutter research still reports difficult
nonlinear-motion cases; see [CVPR 2024 intermediate distortion-flow correction](https://openaccess.thecvf.com/content/CVPR2024/papers/Cao_Rolling_Shutter_Correction_with_Intermediate_Distortion_Flow_Estimation_CVPR_2024_paper.pdf).

The highest-fidelity alternative is the actual UVC OV9281 module. Android can
surface UVC cameras through its external-camera provider, although AOSP warns
that the generic path is not intended for demanding high-speed/manual-sensor
work. Try Camera2 enumeration first, then direct USB host/UVC access if 100 FPS
is unavailable. Source: [Android external USB cameras](https://source.android.com/docs/core/camera/external-usb-cameras).

The honest product name should be **OV9281-compatible emulation profile**, not
a claim that the phone physically becomes an OV9281.

## Raising machine-vision equivalence above 50%

The scalable route is not a more aggressive cosmetic filter. Optimize for the
downstream task and map every source/target sensor through a canonical
scene-linear model. A stream with only moderate pixel similarity can exceed
80% agreement on a specific fiducial, pose, or detection task when that task is
adapted and validated across both sensors.

| Capture and processing tier | General equivalence | Favorable visible/static task | Fast motion | NIR task |
| --- | ---: | ---: | ---: | ---: |
| ISP YUV + paired calibration + task adapter | 55–72% | 70–85% | 35–60% | 5–20% |
| Phone RAW + physics model + learned residual | 65–82% | 80–92% | 40–65% | 5–25% |
| 240 FPS + row-time correction + gyro | 65–82% | 80–90% | 55–78% | unchanged |
| RAW + synchronized RGB/NIR auxiliary sensor | 72–88% | 82–94% | 50–75% | 65–88% |
| Rolling camera + synchronized event sensor | 72–88% | 80–92% | 70–90% | spectrum-dependent |
| Actual external target module | 92–100% | 95–100% | 95–100% | 95–100% |

Minimum practical gates:

- **Above 60%:** exact target module during calibration, rigid paired rig,
  LED timing target, measured geometry/radiometry/noise/timing, task-specific
  validation, gyro time-offset calibration, and confidence rejection.
- **Above 70% across visible scenes:** RAW or minimally processed source,
  physics-based canonical mapping, paired illumination/gain/temperature/motion
  dataset, small learned residual, 240→100 row-aware correction for motion,
  and labeled target-domain task samples.
- **Above 80% broadly:** add the missing physical signal—NIR auxiliary sensing,
  event/global-shutter sensing, or the actual target. Stock phone software may
  exceed 80% for one narrow visible-light task, but not across NIR, triggers,
  and arbitrary fast motion.

For temporal improvement, capture 240 FPS with calibrated row time, align the
gyro clock, estimate bidirectional flow, warp each row to a common global
timestamp, fuse with occlusion masks, then resample to 100 Hz. This is supported
by research such as [rolling-shutter temporal super-resolution](https://openaccess.thecvf.com/content/ICCV2021/html/Fan_Inverting_a_Rolling_Shutter_Camera_Bring_Rolling_Shutter_Images_to_ICCV_2021_paper.html)
and [JAMNet](https://openaccess.thecvf.com/content/CVPR2023/html/Fan_Joint_Appearance_and_Motion_Learning_for_Efficient_Rolling_Shutter_Correction_CVPR_2023_paper.html),
but the first ProtoCam implementation should be offline until its 720p240 cost
and failure envelope are measured.

Use a physically constrained learned residual, not an unconstrained GAN:

```text
source RAW → measured source inverse → canonical scene-linear image
→ deterministic target geometry/spectrum/exposure/noise model
→ small uncertainty-aware residual → task model
```

“Unprocessing” the source pipeline improves cross-sensor modeling; see
[Unprocessing Images for Learned Raw Denoising](https://openaccess.thecvf.com/content_CVPR_2019/html/Brooks_Unprocessing_Images_for_Learned_Raw_Denoising_CVPR_2019_paper.html).
Every output should carry confidence and reject clipped, NIR-unsupported,
out-of-FOV, high-occlusion, flickering, or calibration-out-of-range regions.

### Scalable multi-sensor profile

Avoid pairwise source→target models, which grow approximately with N². Give
each sensor a `SensorProfile` mapping to and from a canonical domain, with
optional pair-specific residuals only where measurements justify them:

```text
identity: sensor/module/lens/firmware/calibration version
array: active size, modes, pitch, CFA, bit depth
geometry: intrinsics, distortion, FOV, crop, readout, extrinsics
timing: shutter, line/row time, skew, trigger, timestamp source
radiometry: black/white, gain, response, spectral basis, tone map
noise: shot/read models, PRNU/DSNU, row/column noise, hot pixels
optics: focus/aperture, MTF/PSF grid, vignetting, flare
ISP: demosaic, denoise, sharpening, compression and YUV matrix
models: canonical transforms, residual hash, task adapters
validity: lux/spectrum/exposure/gain/temperature/motion bounds
uncertainty: OOD model, calibration and rejection thresholds
provenance: rig, target serial, dataset and tool hashes
```

The calibration dataset should jointly capture RAW and ISP output, darks,
flats, step exposures, spectral/color charts, slanted edges, point sources,
geometry boards, multiple temperatures/focus distances, independent motion,
camera motion, and LED/flicker timing. Split evaluation by physical scene,
illuminant, and motion sequence—not adjacent frames—and report downstream task
agreement against the real target alongside pixel metrics.

The recommended product modes are therefore:

1. **Appearance emulation** — geometry, mono response, optics, and noise.
2. **Task-compatible emulation** — a named vision task plus calibrated
   confidence/rejection; this is the strongest software-only value.
3. **Physical target mode** — direct external OV9281/UVC input for authoritative
   global-shutter, NIR, and trigger behavior.
