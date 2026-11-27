# Hidden-API elimination assessment

## Verdict

ProtoCam may be able to remove `org.lsposed.hiddenapibypass` on this specific
OnePlus through public session parameters plus Qualcomm vendor tags. There is
no general public Camera2 replacement for the current post-generation request
mutation, and JNI/GPU does not solve it.

The working backend currently:

1. Generates a valid constrained-high-speed request list using an advertised
   containing range such as `[60,120]`.
2. Retains the framework's private CHS request marker.
3. Mutates each generated request's private metadata to `[target,target]`.

Creating the input request directly with `[100,100]` is rejected because AOSP
validates it against advertised high-speed ranges before marking generated
requests as CHS. Generated requests have no public builder/copy API. See the
[AOSP high-speed generator](https://android.googlesource.com/platform/frameworks/base/+/master/core/java/android/hardware/camera2/impl/CameraConstrainedHighSpeedCaptureSessionImpl.java),
[surface/range validation](https://android.googlesource.com/platform/frameworks/base/+/master/core/java/android/hardware/camera2/utils/SurfaceUtils.java),
and [CaptureRequest implementation](https://android.googlesource.com/platform/frameworks/base/+/master/core/java/android/hardware/camera2/CaptureRequest.java).

## Public experiment matrix

This device advertises both `android.control.aeTargetFpsRange` and Qualcomm
`dynamicFPSConfig` as session keys. Test these before attempting any new bypass:

| Variant | Session AE range | Generated request AE | Qualcomm controls |
| --- | --- | --- | --- |
| Baseline | Advertised | Post-mutated exact | dynamic `0` + disable limit + calibrated duration |
| P1 | Exact target | Advertised containing range | Same three |
| P2 | Advertised | Advertised containing range | Same three |
| P3 | Exact target | Advertised fixed `[120,120]` | Same three |
| P4 | Advertised | Advertised fixed `[120,120]` | Disable limit + calibrated duration; omit dynamic key |

P1 was the strongest candidate: session creation accepts independent session
parameters, while surface validation is performed without an exact per-frame
range. P2 isolated whether the calibrated duration control made the hidden
exact range redundant.

Require at least 10,000 sensor intervals for 64, 90, 100, 110, 61, and 119 FPS,
plus the supported-resolution matrix. A passing replacement needs zero sensor
and encoder gaps, expected line-quantized cadence, stable frame duration, and
no capture/HAL/codec failures.

## Rejected or restricted routes

- **JNI metadata access:** still subject to non-SDK enforcement and additionally
  depends on ART/native layouts. Android applies restrictions to reflection and
  JNI. See [non-SDK restrictions](https://developer.android.com/guide/app-compatibility/restrictions-non-sdk-interfaces).
- **NDK `ACamera*`:** AOSP configures native sessions with constrained-high-speed
  disabled. See [ACameraDevice.cpp](https://android.googlesource.com/platform/frameworks/av/+/master/camera/ndk/impl/ACameraDevice.cpp).
- **Parcel cloning:** does not preserve the private CHS marker.
- **Direct reflection/local shim:** can remove the Maven dependency but not the
  hidden-API reliance; normal target-37 enforcement blocks it.
- **Shizuku:** does not grant an ordinary app in-process access to these fields;
  moving the camera controller into another process is a different architecture.
- **Root/Xposed/custom framework/HAL:** valid laboratory or OEM routes, not a
  normal production backend.
- **120→target dropping/interpolation:** changes physical exposure timing and
  fails ProtoCam's temporal-accuracy requirement.

## Measured P1/P2 result

The backend split made all three variants selectable without changing the
working request path. Short matched 1280x720/100 tests used continuous capture
result callbacks:

- **P1 / `qualcomm_session_exact`:** the high-speed session configured with
  session `[100,100]` and generated-request `[60,120]`, but capture requests
  immediately failed (`reason=0`) and no frames were delivered.
- **P2 / `qualcomm_vendor_only`:** the session configured with `[60,120]`
  everywhere, but capture failures and buffer loss began at frame zero and
  continued.
- **Baseline / `qualcomm_hidden`:** the same instrumented run delivered exact
  100.000 FPS sensor and encoder cadence, zero gaps, and reported `[100,100]`.

This is a decisive no-go for P1/P2 on the current OnePlus HAL. The
post-generation exact-range mutation is causally required, not merely
correlated with the calibrated duration controls.

Decision: retain HiddenApiBypass only in the separately packaged lab backend.
The Play artifact is compiled without the dependency and without the Qualcomm
backend implementations. Do not replace the working lab mutation with a more
brittle JNI bypass.

## Status after the backend-isolation pass (2026-11-16)

- The hidden access is now confined to one private function,
  `QualcommCaptureBackend.overwriteCaptureRequestFpsRange`, in `src/lab`.
  The calibration table (`FrameRateCalibration`), every Qualcomm vendor-tag
  name, every Qualcomm experiment extra, and the retained regular-session
  diagnostic (`QualcommRegularSessionDiagnostic`) also live only in `src/lab`.
  Common code sees a `HighSpeedCapturePlan` with an opaque `backendState`.
- `tools\audit-dex.ps1` checks the Play DEX for `HiddenApiBypass`,
  `org.lsposed`, `mLogicalCameraSettings`, the three lab backend IDs,
  `org.quic.camera`, `org.codeaurora`, the vendor tag names, the calibration
  class and device codename, and the lab extras. The Play APK is clean; the
  lab APK contains them. Gradle resolves
  `org.lsposed.hiddenapibypass:hiddenapibypass:6.2` only for
  `labDebugRuntimeClasspath`.
- The lab registry selects `qualcomm_hidden` automatically only when
  `Build.DEVICE == "OP611FL1"` (the phone the calibration was measured on) and
  the session key is present. Any other device falls back to
  `public_camera2`. P1/P2 were removed from the code in the 2026-11-17
  cleanup; their results above stand.
- The qualified request sequence is unchanged: TEMPLATE_RECORD session
  parameters with the containing range and the three vendor controls, the
  framework-generated constrained-high-speed request list, the post-generation
  exact-range write, then `setRepeatingBurst`.

### What the frame-duration "correction" actually is

A sweep of the override (`--el vendor_frame_duration_ns`) showed that
10,002,604 ns (half a sensor line above 1920 lines) produces exactly the same
100.000 FPS cadence as the calibrated 10,005,157 ns. With a 192,000 Hz line
clock one line is 5,208.33 ns, so the HAL behaves as
`frame_length_lines = floor(requested_ns / line_ns)`: any request in
`[1920, 1921)` lines yields 10.000 ms, and a request of exactly 10,000,000 ns
lands on the boundary and can floor to 1919 lines (the originally observed
undershoot). The calibrated value sits 0.99 lines above the boundary. It is
kept as the qualified default; a mid-line value is an equally valid choice and
did not change the open frame-skip behaviour described in `docs/experiments.md`.

### JNI does not help with the open frame-skip issue

The intermittent missing slots on calibrated rates are visible in
`SENSOR_TIMESTAMP` with consecutive frame numbers, are identical with a
PRIVATE `ImageReader` as the only sink, and are logged by the HAL itself as
SOF-level frame drops. They are upstream of CameraService. A JNI consumer or
an in-process JNI "hook" sits above that layer and cannot restore an exposure
the HAL never delivered. Changing it would require root, a vendor-library or
HAL modification, or an OEM fix, none of which belongs in either artifact.
