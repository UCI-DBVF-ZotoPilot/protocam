# OV9281 sensor and Arducam OV9281 UVC module: parameters for an uncalibrated emulation profile

Research date: 2026-11-17. Labels used on every number:
- **[DS]**: OmniVision datasheet or product brief value, or a Linux kernel driver constant
- **[VENDOR]**: module vendor or reseller listing (Arducam, Leopard, Waveshare, Luxonis, resellers)
- **[3P-MEAS]**: third-party measured or observed on real hardware
- **[EST]**: my estimate or derivation, with a range

Source-access note: arducam.com product pages, manuals.plus and core-electronics.com.au returned HTTP 403 to automated fetches. Arducam module facts below therefore come from search-result excerpts of those pages, plus the Welectron reseller page, which I fetched in full. The OmniVision PDFs, the Arducam MIPI datasheet and the Leopard datasheet were downloaded, and their text was extracted locally with pdftotext.

## Q1. OV9281 sensor: physical, electrical and radiometric parameters

### Takeaway
OmniVision publishes geometry, timing, 8/10-bit output, CRA 9°, dark current (80 e-/s at 50 °C), max SNR 38 dB, dynamic range 68 dB, and sensitivity at 850 nm and 940 nm. It does **not** publicly publish a QE curve, full-well capacity, read noise, PRNU/DSNU or shutter efficiency. Full-well capacity (about 6.3 k e-) and read noise (about 2.5 e-) can be back-derived from the SNR and DR figures. The 850:940 nm sensitivity ratio fixes the NIR QE ratio at about 0.45.

### Cited Findings
**Geometry and format**
- Pixel 3 µm x 3 µm; active array **1296 x 816**; output image sizes 1280x800, 1280x720, 640x480, 640x400; image area 3896 µm x 2453 µm; optical format 1/4"; progressive scan; monochrome (b&w); OmniPixel3-GS pixel; part number OV09281-H64A, 64-pin CSP [DS] — [OV9281 Product Brief v1.4, May 2024](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf)
- The kernel driver reports native size 1296x816 and an active/crop rectangle of 1280x800 at left=8, top=8. Its 1280x720 mode uses crop (8, 8, 1280, 720), so it takes the **top** 720 lines and is not centered. 640x400 is the full 1280x800 area binned or subsampled. Chip ID register 0x300A = 0x9281 [DS] — [Linux drivers/media/i2c/ov9282.c (master, fetched 2026-11-17)](https://raw.githubusercontent.com/torvalds/linux/master/drivers/media/i2c/ov9282.c)
- Active area 3.84 x 2.4 mm, diagonal 4.53 mm (1280x800 x 3 µm) [VENDOR, computed] — [Commonlands OV9281 page, updated July 2026](https://commonlands.com/pages/image-sensors/ov9281)

**Shutter, timing and frame rate**
- High-speed global shutter. 1280x800 at **120 fps** and VGA at **180 fps** over 2-lane MIPI and DVP. Supports ROI selection, context switching (settings alternate per frame), frame sync (FSIN), strobe control, LED PWM, and dynamic defective-pixel correction [DS] — [PB v1.4](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf)
- 2x2 monochrome binning; horizontal and vertical 2:1 and 4:1 subsampling [DS] — [PB v1.4](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf)
- QVGA (320x240) at 210 fps with binning; QQVGA (160x120) at 400 fps with binning plus skipping [VENDOR] — [Arducam OV9281 MIPI module datasheet Rev 1.0, Jun 2019](https://cdn.arducam.com/downloads/modules/OV9281/OV9281_MIPI_Camera_Module_Standalone_DS.pdf)
- Exposure range: minimum 1 row period; maximum frame length − 12 row periods, where frame length (VTS) is set by registers {0x380E, 0x380F} [DS] — [OV9281/OV9282 Product Brief v1.1, Sep 2017 (Infineon-hosted copy)](https://community.infineon.com:443/gfawx74859/attachments/gfawx74859/jpusbsuperspeed/235/2/OmniVision_OV9281.pdf)
- Driver constants [DS]:
  - Link frequency 400 MHz on 2 lanes; pixel rate **160 MHz for Y10**, **200 MHz for Y8**.
  - HBLANK minimum is 176 px with a continuous MIPI clock, 250 px with a non-continuous clock. For 640x400 it is 816/890.
  - VBLANK minimums: 110 (800-line mode), 41 (720-line mode), 22 (400-line mode). VBLANK maximum 51540; default 1022.
  - Exposure: min 1 line, default 642 lines, maximum = frame length − 25 (OV9282_EXPOSURE_OFFSET = 25). Register 0x3500 holds the value shifted left by 4, i.e. 1/16-line fractional bits.
  - Analog gain register 0x3509: 0x10–0xFF, default 0x10.
  - Strobe: output enable at bit 3 of reg 0x3006; duration via reg 0x3925.
  - Compatible strings: "ovti,ov9281", "ovti,ov9282".
  — [ov9282.c](https://raw.githubusercontent.com/torvalds/linux/master/drivers/media/i2c/ov9282.c)
- Real-world maximum fps on an OV9282 (same die as the OV9281, CRA variant) with the Luxonis driver: 1280x800 at 129 fps, 1280x720 at 143 fps (crop), 640x400 at 255 fps (binning) on RVC2; 120 and 240 fps on RVC4. Manual exposure minimum 10 µs; auto exposure minimum 20 µs; minimum fps 1.6 [3P-MEAS/VENDOR] — [Luxonis OV9282 sensor page (undated)](https://docs.luxonis.com/hardware/sensors/OV9282)

**ADC and output**
- 10-bit ADC (block diagram); output formats 8/10-bit RAW; automatic black level calibration (ABLC) [DS] — [PB v1.4](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf)
- Kernel media bus formats are MEDIA_BUS_FMT_Y10_1X10 (default) and Y8_1X8 [DS] — [ov9282.c](https://raw.githubusercontent.com/torvalds/linux/master/drivers/media/i2c/ov9282.c)

**Radiometric and noise figures (published)**
- Max S/N ratio **38 dB**; dynamic range **68 dB** [DS] — [PB v1.1, Sep 2017](https://community.infineon.com:443/gfawx74859/attachments/gfawx74859/jpusbsuperspeed/235/2/OmniVision_OV9281.pdf). The aggregator [GoPhotonics](https://gophotonics.com/products/cmos-image-sensors/omnivision-technologies/21-118-ov9281) repeats these values. The newer PB v1.4 (May 2024) **drops** the SNR, DR, sensitivity and dark-current lines. They are not contradicted, just omitted.
- Sensitivity: **13000 mV/(µW·cm⁻²·s) at 850 nm**; **6500 mV/(µW·cm⁻²·s) at 940 nm** [DS] — [PB v1.1](https://community.infineon.com:443/gfawx74859/attachments/gfawx74859/jpusbsuperspeed/235/2/OmniVision_OV9281.pdf)
- Dark current **80 e-/s at 50 °C** junction temperature [DS] — [PB v1.1](https://community.infineon.com:443/gfawx74859/attachments/gfawx74859/jpusbsuperspeed/235/2/OmniVision_OV9281.pdf)
- "Best-in-class near-infrared (NIR) quantum efficiency (QE)" is qualitative only; no QE numbers or curve are given in either public brief [DS] — [PB v1.4](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf)
- Chief ray angle **9° linear** for the OV9281 (the OV9282 is 26.78° non-linear) [DS] — [PB v1.1](https://community.infineon.com:443/gfawx74859/attachments/gfawx74859/jpusbsuperspeed/235/2/OmniVision_OV9281.pdf); 9° also in [PB v1.4](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf)
- Electrical [DS]: analog 2.8 V, core 1.2 V, I/O 1.8 V; active 156 mW; standby 150 µA; input clock 6–27 MHz. Operating range −30 to +85 °C junction; "stable image" range 0 to +50 °C junction — [PB v1.1](https://community.infineon.com:443/gfawx74859/attachments/gfawx74859/jpusbsuperspeed/235/2/OmniVision_OV9281.pdf)
- A nearby OmniVision NIR technology (Nyxel 2, on a **2.9 µm** pixel, not stated to be in the OV9281) claims 70% QE at 850 nm and 50% at 940 nm. This is context for the upper bound of the same vendor's NIR-enhanced pixels, not an OV9281 value — [Edge AI Vision, Mar 2020](https://www.edge-ai-vision.com/2020/03/omnivision-unveils-nyxel-2-technology-extends-lead-in-no-light-near-infrared-cmos-image-sensing-performance-for-machine-and-night-vision/)
- A Chinese module maker claims "high quantum efficiency of up to 70%" for its OV9281 module, with no wavelength given. Treat as unreliable [VENDOR] — [Hampo listing](https://hampotech.en.made-in-china.com/product/AFqTwQYVHbkJ/China-Ov9281-CMOS-Sensor-1MP-IR-Camera-Global-Shutter-High-Speed-Camera-Module.html)
- Luxonis gives about 80% peak QE as a rough figure for its mono sensor family in general, not specific to the OV9282 [VENDOR] — [Luxonis sensors page](https://docs.luxonis.com/hardware/platform/sensors/sensors)

### Inferences
**Derived noise model** (all [EST]; assumes OmniVision's dB figures use the 20·log10 convention and a shot-noise-limited SNRmax):
- Full-well / saturation capacity: SNRmax 38 dB → 79.4:1 → FWC ≈ 79.4² ≈ **6,300 e-** (plausible range **4,500–10,000 e-**).
- Read (temporal dark) noise: DR 68 dB → 2,512:1 → σ_read ≈ 6,300 / 2,512 ≈ **2.5 e- rms** at the gain where DR was measured, probably 1x (plausible range **2–6 e-**).
  - Caveat: 68 dB exceeds what a 10-bit output can represent (about 60 dB). The DR was therefore likely quoted at the pixel or analog level, so a 10-bit emulated output at 1x gain will be quantization-limited.
- Conversion at 1x analog gain with 10-bit output: about 6,300 e- / ~960 usable DN (after a black level of about 64 DN, assumed) ≈ **6–7 e-/DN** (range 4–10 e-/DN).
  - The black level of about 64 DN (10-bit) or 16 DN (8-bit) is a common OmniVision ABLC target. It is not published for the OV9281: [EST], range 16–64 DN at 10-bit.

**Sensitivity → QE·CG** ([EST], first-principles conversion of the [DS] sensitivity figures):
- 1 µW/cm² at 850 nm = 4.28e12 photons·s⁻¹·cm⁻². Pixel area 9e-8 cm² → 3.85e5 photons/s per pixel. 13 V/s ÷ 3.85e5 → **QE(850)·CG ≈ 34 µV/e-**.
- At 940 nm: 4.26e5 photons/s per pixel, 6.5 V/s → **QE(940)·CG ≈ 15 µV/e-**.
- **QE(940)/QE(850) ≈ 0.45**. This ratio is independent of the unknown conversion gain, which makes it the most trustworthy QE constraint available.
- If CG ≈ 90–110 µV/e- (typical for a 3 µm GS pixel with a ~0.6 V swing at ~6.3 k e-), then QE(850) ≈ **31–38%** and QE(940) ≈ **14–17%**.

**Estimated QE curve** ([EST]; shape typical of a 2016–2017 FSI 3 µm NIR-enhanced mono global-shutter pixel, anchored to the 0.45 ratio above):

| λ (nm) | QE estimate | plausible range |
|---|---|---|
| 400 | 30% | 15–45% |
| 450 | 50% | 35–65% |
| 500–550 (peak) | 60% | 50–75% |
| 650 | 52% | 40–65% |
| 750 | 42% | 30–55% |
| 850 | 35% | 25–45% |
| 940 | 16% | 11–22% (keep ≈0.45 × QE850) |
| 1000 | 8% | 4–12% |

**Other estimates** (all [EST]):
- PRNU ≈ **1%** (0.5–2%).
- DSNU ≈ **2–5 e-** at short exposure, room temperature.
- Dark current: 80 e-/s at 50 °C [DS], scaled by halving roughly every 6–8 °C. That gives about **5–15 e-/s at 25 °C**, which is negligible at the ≤10 ms exposures typical at 100 fps.
- Global shutter efficiency / PLS: not published. Plausible PLS for a 3 µm FSI storage-node GS pixel of this generation is 1/500 to 1/5,000 (shutter efficiency 99.8–99.98%), worse in NIR than visible. For emulation, model leakage only during readout of bright scenes, or ignore it.
- Analog gain register 0x10–0xFF most likely encodes gain = reg/16, i.e. **1.0x–15.9x** analog. This is an inference from the 0x10 minimum and default, not documented in the driver.
- Line time at the minimum HTS (1456 px at 160 MHz) ≈ **9.1 µs**:
  - 1280x800: 910 lines → 120.8 fps.
  - 1280x720: 761 lines → 144 fps, matching Luxonis's 143.
  - 640x400: 422 lines → about 260 fps, matching Luxonis's 255.
  - Exposure quantum is 1 line (≈9 µs) with 1/16-line register resolution.
- CRA 9° linear is narrow. Short-EFL wide-FOV M12 lenses usually have a larger CRA, so expect extra corner shading beyond cos⁴. Emulate the combined relative illumination at the corners (70° HFOV, ~79° DFOV) as **50–75%** of center.

### Gaps
- No public OV9281 QE/spectral-response curve was found from OmniVision, Arducam, Luxonis or any paper. The full OmniVision datasheet (rumored "v1.53 preliminary" copy at sinotimes-tech.com) could not be retrieved because the connection was reset twice. That document likely contains a QE plot and electrical characteristics.
- No EMVA 1288 report, photon-transfer curve or published measurement of full well, read noise, PRNU, DSNU or PLS exists in any source I found. The FWC and read-noise numbers above are derivations from datasheet dB figures, not measurements.
- The PB v1.1 sensitivity unit is printed as "mV/µW.cm-2.sec". I interpreted it as output voltage rate per irradiance. OmniVision does not document the measurement conditions (gain, lens F-number, IR filter).

## Q2. Third-party characterization (EMVA 1288, papers, vendors)

### Takeaway
I found no EMVA 1288 data or peer-reviewed noise or spectral characterization of the OV9281/OV9282. The only third-party "measured" information is behavioral: achievable frame rates and exposure limits (Luxonis), real-world UVC descriptors from a clone OV9281 USB camera, and a buyer reporting a 73 fps ceiling.

### Cited Findings
- Luxonis OV9282 (OAK) driver limits: 1280x800 at 129 fps, 720p at 143 fps, 400p at 255 fps; manual exposure minimum 10 µs, auto 20 µs; auto-exposure maximum 33/30/25 ms depending on anti-banding (off/50 Hz/60 Hz). No QE, full-well, noise or FOV values are published on the page [3P/VENDOR] — [Luxonis OV9282 page](https://docs.luxonis.com/hardware/sensors/OV9282)
- Leopard Imaging LI-OV580-OV9281ST (USB 3.0 stereo, OV580 bridge):
  - 8-bit RAW output without compression; 1280x800 at 100 fps (dual); 640x400 at 200 fps.
  - Lens: EFL 2.0 mm, F/2.5, HFOV 103°, TV distortion "< -88%" (sic, as printed); no IR-cut filter.
  - Sensitivity listed as "TBD".
  [VENDOR] — [Leopard datasheet Rev 1.3](https://leopardimaging.com/wp-content/uploads/pdf/LI-OV580-OV9281ST_datasheet.pdf)
- Waveshare OV9281 USB Camera (A), a different product: EFL 1.65 mm, F2.2, ~105° FOV, SNR 46 dB (module-level claim) [VENDOR] — [Waveshare OV9281-1MP-USB-Camera-A](https://www.waveshare.com/product/modules/cameras-audio-video/usb-cameras/ov9281-1mp-usb-camera-a.htm) (values via search excerpt)
- A buyer of the Arducam-type 100 fps OV9281 UVC camera reports "even with mjpeg compression enabled I can't exceed 73 fps" (single anecdotal report) [3P-MEAS] — [desertcart listing review](https://www.desertcart.com.cy/products/348353753-100fps-mono-global-shutter-usb-camera-720p-ov9281-uvc-webcam)
- The EMVA 1288 search turned up only generic standard material, nothing OV928x-specific — e.g. [Teledyne EMVA 1288 overview](https://www.teledynevisionsolutions.com/learn/learning-center/machine-vision/emva-1288-overview-imaging-performance/)

### Inferences
- [EST] Because nobody has published an EMVA characterization, an "uncalibrated" profile must rely on the Q1 derivations. The emulator should expose FWC, read noise, QE(λ) and PRNU as tunable parameters with the ranges above. Later calibration against a real unit (photon-transfer curve from flat-field captures in raw YUY2 mode) would be the first upgrade.
- [EST] The 73 fps anecdote is likely limited by host, USB or exposure rather than the sensor. Auto exposure longer than 1/fps caps frame rate. The clone's descriptors show "exposure_auto_priority" exists, so emulate auto exposure reducing frame rate in dim light as an optional behavior.

### Gaps
- No arXiv or journal paper measuring OV9281 QE or noise was found. Searches for eye-tracking or stereo papers using the OV9281 found none that reported sensor-level radiometry.
- Did not check e-con Systems or Innodisk OV9281 cameras individually. Search results surfaced none with EMVA data.

## Q3. Arducam OV9281 UVC modules: formats, frame rates, processing, controls, optics

### Takeaway
The Arducam B0332 ("100fps"/"120fps Global Shutter USB Camera Board, 1MP 720p OV9281 UVC Webcam, low-distortion M12 lens, no microphones") is a USB 2.0 UVC device. It offers only **MJPG and YUY2**, with no GREY/Y8/Y10/Y16. High frame rates (100–120+ fps) are **MJPG-only**; YUY2 is limited to **10 fps** at 1280x800/1280x720. HFOV is 70°, there is no IR filter (sensitive to visible and NIR), the lens is fixed and not interchangeable, and the board exposes standard webcam-style UVC controls through an on-board bridge/ISP.

### Cited Findings
**Identity and variants**
- B0332: 1MP OV9281, 1/4", "Global Shutter Low Distortion", USB, M12 lens, manual focus, no microphone. The Arducam docs list a color sibling, **B0385 (OV9782)**, with identical columns [VENDOR] — [Arducam UVC Specs and Selection Guide](https://docs.arducam.com/UVC-Camera/USB2-UVC-Camera-Kit/Specs-and-Selection-Guide/)
- Arducam sells product pages titled both "100fps…" and "120fps…" for the OV9281 UVC board, plus a dual-microphone variant **UB0232** ("1MP OV9281 Global Shutter USB Camera Board with Low Distortion M12 Lens Dual Microphones UVC USB2.0") [VENDOR] — [Arducam 100fps page](https://www.arducam.com/product/arducam-100fps-global-shutter-usb-camera-board-1mp-720p-ov9281-uvc-webcam-module-with-low-distortion-m12-lens-without-microphones-for-computer-laptop-android-device-and-raspberry-pi/), [Arducam 120fps page](https://www.arducam.com/product/arducam-120fps-global-shutter-usb-camera-board-1mp-720p-ov9281-uvc-webcam-module-with-low-distortion-m12-lens-without-microphones-for-computer-laptop-android-device-and-raspberry-pi/), [UB0232 page](https://www.arducam.com/arducam-1mp-ov9281-global-shutter-usb-camera-board-with-low-distortion-m12-lens-dual-microphones-uvc-usb2-0-webcam-module-for-computer-laptop-android-device-and-raspberry-pi-ub0232.html) (all 403 to fetch; titles and snippets via search)

**Formats and frame rates (conflicting listings)**
- Arducam product page (search excerpt): Data format MJPG/YUY2. MJPG **100 fps** at 1280x800 / 800x600 / 640x480 / 320x240. YUY2 **10 fps** at 1280x800 / 1280x720 [VENDOR] — [Arducam 100fps product page](https://www.arducam.com/arducam-100fps-global-shutter-usb-camera-board-1mp-720p-ov9281-uvc-webcam-module-with-low-distortion-m12-lens-without-microphones-for-computer-laptop-android-device-and-raspberry-pi.html). Core Electronics and Newegg repeat the same figures — [Core Electronics AC-B0332](https://core-electronics.com.au/catalog/product/view/sku/AC-B0332)
- Welectron listing (fetched in full) and the B0332 manual (search excerpt):
  - MJPG **120 fps** at 1280x800 / 720P / 800x600 / 640x480 / 320x240; also "100fps@1280x800/800x600/640x480/320x240".
  - **210 fps at 640x400 / 320x240** (Features section).
  - YUY2 10 fps at 1280x800 / 1280x720.
  [VENDOR] — [Welectron B0332](https://www.welectron.com/Arducam-B0332-120fps-Global-Shutter-USB-Camera-Board); [manuals.plus B0332 manual](https://manuals.plus/arducam/b0332-usb-global-shutter-low-distortion-camera-module-manual)
- Real UVC descriptors from a **clone** OV9281 USB camera (CMT-120FPS-OV9281-C411, Realtek bridge VID:PID 0bda:3035, USB 2.0, UVC 1.00). This is not confirmed to be the same board or firmware as the Arducam B0332, but its format table matches the Welectron/manual frame-rate list closely [3P-MEAS] — [GitHub gist "lsusb-ov9281_camera.txt", Aug 2020](https://gist.github.com/kralo/8c03c9a133c8a4c4c506862a3930bcff):
  - YUY2 (YUYV, 16 bpp): 1280x800 at 10 fps; 640x400 at 30 fps.
  - MJPEG 120/60/30 fps at 1280x800, 1280x720, 1024x768 and 800x600.
  - MJPEG 210/120/90/60 fps at 640x400, 352x288, 320x240 and 160x120.
  - Isochronous alternate settings up to 3x1024 B per microframe.

**Processing and controls**
- That clone's UVC controls: CT exposes auto-exposure mode, AE priority, exposure time absolute and roll. PU exposes brightness, contrast, hue, saturation, sharpness, gamma, WB temperature (+auto), backlight compensation, gain and power-line frequency. v4l2 ranges [3P-MEAS] — [gist](https://gist.github.com/kralo/8c03c9a133c8a4c4c506862a3930bcff):

  | Control | Range | Default |
  |---|---|---|
  | brightness | −64..64 | 0 |
  | contrast | 0..100 | 32 |
  | saturation | 0..100 | 64 |
  | hue | −180..180 | 0 |
  | gamma | 100..500 | 300 |
  | gain | 1..128 | 64 |
  | sharpness | 0..100 | 50 |
  | backlight_compensation | 0..2 | 0 |
  | white_balance_temperature | 2800..6500 | 4600 |
  | power_line_frequency | 0..2 | 1 |
  | exposure_auto | 0..3 | 1 (manual) |
  | exposure_absolute | 50..10000 | 166 |
  | exposure_auto_priority | bool | 0 |

- Arducam B0332 adjustable parameters per listing: "Contrast / Saturation / Exposure / White Balance". Also a reserved external trigger port, a modifiable serial number, USB 5 V at max 200 mA, −20 to +70 °C, 38x38 mm board, 1 m cable, and "Win7/8/10, Linux, Mac, and OS with UVC driver" [VENDOR] — [Welectron B0332](https://www.welectron.com/Arducam-B0332-120fps-Global-Shutter-USB-Camera-Board)
- Arducam's UVC Linux guide recommends `v4l2-ctl --list-formats-ext` and `v4l2-ctl -l` to enumerate formats and controls, and notes that some Arducam UVC boards expose multiple video nodes [VENDOR] — [Arducam UVC on Linux](https://docs.arducam.com/UVC-Camera/USB2-UVC-Camera-Kit/Quick-Start-Guide/Linux/)

**Optics and filter**
- FOV **70° (H)**, M12 mount, "No IR-CUT filter, sensitive to IR" (Welectron: "No IR filter, sensitive to IR"), focusing range 1 m to infinity, lens not interchangeable [VENDOR] — [Welectron B0332](https://www.welectron.com/Arducam-B0332-120fps-Global-Shutter-USB-Camera-Board); Arducam page via search excerpt
- Other OV9281 module SKUs from the same vendor family use different filters: one Arducam OV9281 board lists a built-in 650 nm IR-cut filter (visible only), and Hampo modules use an 850 nm IR-pass filter. Filter is SKU-dependent [VENDOR] — [Core Electronics OV9281 module](https://core-electronics.com.au/ov9281-monochrome-global-shutter-1mp-camera-module.html); [Hampo](https://hampotech.en.made-in-china.com/product/AFqTwQYVHbkJ/China-Ov9281-CMOS-Sensor-1MP-IR-Camera-Global-Shutter-High-Speed-Camera-Module.html)

### Inferences
- [EST, high confidence] **100+ fps at 1280x720/800 requires MJPG.**
  - USB 2.0 high-bandwidth isochronous tops out at 3x1024 B per 125 µs = 24.6 MB/s.
  - 1280x800 YUY2 (2 B/px) needs 20.5 MB/s at 10 fps, so even 15 fps would not fit.
  - The listings and the clone descriptors all cap YUY2 at 10 fps (1280x800) and 30 fps (640x400).
- [EST] YUY2 from a mono sensor almost certainly carries luma in Y with constant chroma (U = V ≈ 128). Saturation, hue and white-balance controls therefore have no visible effect. Emulate YUY2 output as Y-only with neutral chroma.
- [EST] MJPEG stream: model JPEG artifacts at a quality around 80–90 (bridge-chip typical), with 4:2:2 subsampling on neutral chroma. No vendor figure exists.
- [EST] An on-board ISP is implied by the gamma, sharpness, contrast, brightness and backlight-compensation controls (defaults gamma 300 → likely 1/2.2–1/3 style curve, sharpness 50/100). The output is **not** linear raw. An emulator should apply, in order:
  1. Black-level subtraction
  2. Digital gain
  3. Gamma ≈ 2.2 (range 1.8–3.0, with an unknown encoding of "300")
  4. Mild unsharp-mask sharpening
  5. Auto exposure targeting mid-grey (~18% → ~110–128 DN of 255)
  6. 8-bit quantization
- [EST] UVC exposure_absolute is in 100 µs units, so the clone's 50..10000 range means **5 ms–1 s**. A 5 ms floor seems inconsistent with a global-shutter high-speed camera, since the sensor can do ~10 µs. Either the firmware maps units differently or short exposures are unavailable through UVC. Treat the minimum UVC exposure as **0.1–5 ms** (uncertain), and the maximum as 1/fps under exposure_auto_priority = 0.
- [EST] Gain 1..128 with default 64 likely maps onto the sensor's 1x–15.9x analog gain plus digital gain. A linear map is an assumption.
- [EST] Because Arducam's own page says 100 fps and the manual/reseller says 120/210 fps, the firmware likely changed across revisions. An emulator should offer both a "100 fps" and a "120 fps" descriptor profile.

### Gaps
- No Arducam-published `v4l2-ctl --list-formats-ext` or `-l` dump for the B0332 itself was found. The USB VID:PID, bridge chip and exact control ranges for the Arducam board are unconfirmed; the clone's values are a proxy.
- The B0332 datasheet PDF (linked from arducam.com and Core Electronics) returned 403. EFL, F-number, V/D FOV and distortion for the stock lens could not be read from it.
- Whether a separate 850 nm IR-pass or IR-cut variant of the Arducam UVC board exists was not confirmed; only the no-filter B0332 is documented.
- How the 1280x720 mode is cropped in the UVC firmware is unknown (the kernel driver uses the top 720 lines; the UVC bridge may center the crop).

## Q4. Stock M12 lens: focal length, F-number, distortion, MTF

### Takeaway
Arducam publishes only "70° (H), low distortion, M12, no IR filter" for the B0332 lens. A 70° HFOV on the 3.84 mm-wide active area implies an EFL of about **2.7–2.8 mm**. That is consistent with Arducam's OV9281 MIPI module lens M27280M07S (EFL 2.8 mm, F2.8, "75° H", low distortion), which may be the same or a sibling lens. No TV-distortion or MTF figure was found.

### Cited Findings
- Arducam OV9281 MIPI module default lens **M27280M07S**: EFL 2.8 mm, F.NO 2.8, FOV 75° horizontal, no IR-cut filter, focusing range 30 cm to infinity (manual), "M12 mount low distortion lens". The lens specification table in that PDF is an image and was not extractable [VENDOR] — [Arducam OV9281 MIPI datasheet Rev 1.0, Jun 2019](https://cdn.arducam.com/downloads/modules/OV9281/OV9281_MIPI_Camera_Module_Standalone_DS.pdf)
- B0332 lens: 70° (H), low distortion, M12, no IR filter, 1 m to infinity focus [VENDOR] — [Welectron B0332](https://www.welectron.com/Arducam-B0332-120fps-Global-Shutter-USB-Camera-Board)
- Representative low-distortion M12 options for the OV9281 from Commonlands, computed for this sensor. These are reference lenses, not the Arducam stock lens [VENDOR, July 2026] — [Commonlands OV9281](https://commonlands.com/pages/image-sensors/ov9281):
  - 3.0 mm f/2.1: 65.2° H / 43.6° V / 74.1° D.
  - 4.4 mm f/3.2: 47.1° / 30.5° / 54.5°, with −0.5% TV distortion.
- Sensor CRA 9° linear [DS] — [PB v1.4](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf)

### Inferences
- [EST] Pinhole EFL from 70° HFOV: f = 1.92 mm / tan 35° ≈ **2.74 mm** (range 2.6–2.9 mm). In pixels, **fx = fy ≈ 914 px** (range 870–970 px) at 1280x800, with principal point ≈ (640, 400) ± 20 px (assembly tolerance).
- [EST] Implied FOV for f = 2.74 mm (rectilinear):
  - 1280x800: **V ≈ 47°**, **D ≈ 79°**.
  - 1280x720 crop: V ≈ 43°.
  - With f = 2.8 mm: H ≈ 69°, V ≈ 46°, D ≈ 78°. The MIPI module's 75° H claim for a 2.8 mm lens implies some barrel distortion or generous rounding.
- [EST] Distortion: "low distortion" M12 lenses at ~70° HFOV typically measure **−1% to −5% TV distortion** (barrel). Suggested Brown–Conrady starting point: k1 ≈ −0.05 to −0.15 (normalized coordinates), k2 ≈ 0 ± 0.05, p1 = p2 ≈ 0. These are placeholders to be replaced by checkerboard calibration.
- [EST] F-number ≈ **f/2.8** (range f/2.0–f/2.8), based on the sibling MIPI lens. Depth of field at f = 2.74 mm, N = 2.8, CoC = 6 µm (2 px): hyperfocal ≈ f²/(N·c) ≈ 0.45 m. Focused near 1 m, everything from about 0.3 m to infinity is acceptably sharp. Defocus blur is therefore a minor effect except at close range.
- [EST] Without an IR-cut filter, NIR focus shift on a visible-corrected M12 lens means slight blur under 850/940 nm illumination. Emulate with an extra ~0.5–1 px Gaussian under NIR-dominant lighting (very uncertain).
- [EST] MTF: inexpensive M12 lenses of this class are typically specified for 1–3 MP sensors. At the OV9281 Nyquist frequency (167 lp/mm for 3 µm pixels), expect center MTF ≈ 0.3–0.5 and corner MTF ≈ 0.15–0.3. Emulate with a Gaussian PSF of σ ≈ 0.5–0.8 px at center, growing to 0.8–1.2 px at the corners.

### Gaps
- No published EFL, F-number, TV distortion, relative illumination, CRA or MTF for the B0332's stock lens. Arducam's own pages are inaccessible to automated fetch, and the B0332 datasheet PDF returned 403.
- The model number of the B0332 lens is unconfirmed. M27280M07S is the MIPI module's lens and is only assumed similar.
