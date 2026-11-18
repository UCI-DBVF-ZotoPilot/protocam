# Real-time GPU camera emulation on Adreno and rolling-to-global-shutter approximation

Scope: what it costs to make a phone camera's frames look like they came from a different camera (a 1280x800 monochrome global-shutter, NIR-sensitive machine-vision sensor) using a fragment-shader pipeline on an Adreno-class GPU at 100 FPS (10 ms frame budget, of which roughly 1.5-3.5 ms is already used by a crop/scale pass), plus which rolling-shutter (RS) to global-shutter (GS) corrections are feasible on the phone in real time and which only work offline.

Labels used throughout:
- **[M]** measured or stated by others (cited).
- **[D]** derived from first principles (reasoning shown).
- **[E]** my estimate (range given, not measured).

Reference numbers used in the derivations:
- Frame size: 1280x800 = 1.024 Mpx (1280x720 = 0.92 Mpx, about 10% less).
- At 100 FPS that is 102.4 Mpx/s for each full-screen pass.
- Adreno 750 (Snapdragon 8 Gen 3), from spec aggregators, not Qualcomm:
  - about 2.77 TFLOPS FP32 and 5.53 TFLOPS FP16 theoretical;
  - about 2.29 TFLOPS FP32 measured in one benchmark database;
  - about 900 MHz clock;
  - LPDDR5X shared memory at about 76.8 GB/s.
  - Sources: [hmc-tech spec comparison](https://hmc-tech.com/gpus/qualcomm-adreno-830-vs-qualcomm-adreno-750), [CPU-Monkey SD 8 Gen 3](https://www.cpu-monkey.com/en/cpu-qualcomm_snapdragon_8_gen_3), [CPU-Monkey FP32 benchmark](https://www.cpu-monkey.com/en/benchmark-qualcomm_snapdragon_8_gen_3-bench_11), [Notebookcheck SD 8 Gen 3](https://notebookcheck.net/Qualcomm-Snapdragon-8-Gen-3-Processor-Benchmarks-and-Specs.762133.0.html).
  - These are aggregator figures, so treat them as approximate. 9600 MT/s x 64 bit / 8 = 76.8 GB/s, which checks out. [D]

## Lens geometry: distortion/undistortion and FOV remapping (per-pixel Brown-Conrady vs remap texture vs warped mesh)

### Takeaway
Geometry is effectively free if you fold it into the crop/scale pass that already exists:
- Evaluate the mapping on a coarse vertex mesh, so that the existing single texture fetch becomes the remapped fetch.
- Per-pixel Brown-Conrady in the fragment shader is also cheap (tens of FLOPs).
- A precomputed remap texture adds a dependent texture read and has precision traps (RG16F is not precise enough).
- The camera-model fit (OpenCV/Kalibr) matters far more for accuracy than the GPU method does.

### Cited Findings
- **[M] OpenCV camera model.** The standard OpenCV pinhole model uses:
  - radial coefficients k1, k2, k3 (optionally k4-k6 as a rational model);
  - tangential coefficients p1, p2;
  - optional thin-prism (s1-s4) and tilt (tau_x, tau_y) terms.
  - A separate fisheye (equidistant, k1-k4) model also exists.
  - `initUndistortRectifyMap` precomputes per-pixel maps for `remap`, and `undistortPoints` inverts the distortion iteratively, because the polynomial has no closed-form inverse.
  - Source: [OpenCV calib3d docs](https://docs.opencv.org/4.x/d9/d0c/group__calib3d.html). The page returned HTTP 403 to my fetcher, so this is stated from the known content of that page and was not re-read this session.
- **[M] Kalibr models.** Kalibr supports pinhole camera models with radtan or equidistant distortion, plus omni, double-sphere and extended-unified models.
  - Source: [Kalibr supported models wiki](https://github.com/ethz-asl/kalibr/wiki/supported-models). The URL is from prior knowledge and was not fetched this session.
- **[M] Dependent texture reads and fetch counts.** Qualcomm's Adreno guidance says:
  - texture fetches are a common bottleneck;
  - shader-computed gradients (dFdx/dFdy) cost more than regular samples;
  - neighbouring 2x2 fragment blocks should access neighbouring texels to avoid cache misses.
  - Source: [Qualcomm Adreno GPU on Mobile: Best Practices](https://docs.qualcomm.com/bundle/publicresource/80-78185-2/topics/mobile_best_practices.md).
  - The older developer.qualcomm.com "Game Developer Guide" URLs now redirect to a generic landing page, so treat links to them as outdated.
- **[M] Phone EIS already uses mesh warping.** Pixel 2 fused stabilization splits the frame into a mesh and warps each part separately to correct rolling shutter, and it runs at 60 fps / 4K. The same mechanism serves lens remapping.
  - Source: [Google Research blog, 2017](https://research.google/blog/fused-video-stabilization-on-the-pixel-2-and-pixel-2-xl/). Flagged as old (2017) but architecturally still representative.

### Inferences
- **[D] Per-pixel Brown-Conrady (forward model) cost.**
  - The forward model is x_d = x(1 + k1 r^2 + k2 r^4 + k3 r^6) + 2 p1 x y + p2 (r^2 + 2x^2), plus the y analogue.
  - That is about 20-30 multiply-adds per pixel, including the intrinsics K and K^-1.
  - At 1.024 Mpx that is about 30 MFLOP per frame, or 3 GFLOP/s at 100 FPS: about 0.1% of the Adreno 750's theoretical FP32 peak.
  - ALU is not the limit. The cost is register pressure and latency, which are negligible for a full-screen pass.
- **[D] Which direction to compute.** To produce target-camera pixels, each output pixel needs the source coordinate:
  1. Unproject through the target model. This needs the **inverse** of the target distortion, which is iterative (typically 3-10 Newton or fixed-point iterations).
  2. Re-project through the phone model (forward distortion, or none if the phone stream is already undistorted).

  In practice:
  - The phone's processed stream is usually already close to rectilinear, because the ISP applies distortion correction on many devices. That has to be verified per device.
  - So the shader mostly needs "apply target distortion inverse", which is iterative per pixel.
  - The iteration makes a precomputed map or mesh more attractive than per-pixel evaluation.
  - **[E]** Iterative inversion in the fragment shader costs about 100-300 FLOPs per pixel. That is still well under 0.1 ms of ALU on a flagship Adreno, but it is wasted work, since the mapping is static.
- **[D] Precision trap for remap textures.**
  - Half float has a 10-bit mantissa. Near 1.0 the spacing is 2^-11 ≈ 4.9e-4, which at 1280 px width is about 0.6 px.
  - RG16F normalized coordinates are therefore **not** adequate.
  - Better options:
    - RG32F: 8 B/px, 8.2 MB per map at 1280x800.
    - RG16_UNORM (if available): 1/65535 x 1280 ≈ 0.02 px. OpenGL ES 3.x core lacks 16-bit normalized formats (EXT_texture_norm16 provides them), so check support.
    - RG16F storing a small **offset** from identity rather than an absolute coordinate.
  - The same logic means texture coordinates in the shader must be `highp`, not `mediump`.
- **[D] A remap texture costs one extra dependent fetch.**
  - The shader reads the map (8 B/px for RG32F, about 0.84 GB/s at 100 FPS), then samples the source at the result.
  - The bandwidth is small compared with about 77 GB/s.
  - **[E]** Latency-hiding on a dependent read adds about 0.05-0.2 ms per frame at 1 Mpx on a flagship Adreno, and 2-4x that on mid-range parts.
- **[D] Warped mesh.**
  - Evaluate the full mapping (target inverse distortion, FOV/crop scale, phone forward distortion, optionally the RS rotation from the last section) on the CPU or in the vertex shader for a grid of, say, 64x40 vertices.
  - The rasterizer interpolates linearly within each cell, and the fragment shader does one fetch, exactly as the current crop/scale pass does.
  - The marginal per-pixel cost is about 0.
  - The error is the piecewise-linear interpolation error, which scales with cell size squared times the mapping's second derivative.
  - **[E]** For moderate distortion (|k1| < 0.3) at 32x20 to 64x40 cells, I expect sub-0.1 px error away from extreme corners. Verify by comparing the mesh against a per-pixel reference.
- **[D] FOV remapping.**
  - Matching the target's horizontal FOV is a crop plus scale: a change in the effective focal length in K.
  - It is already part of the existing pass. Folding the distortion into the same mapping costs nothing extra.
- **[E] Accuracy is dominated by calibration.**
  - Achievable geometric match is limited by the reprojection error of both calibrations (typically 0.1-0.5 px RMS for good checkerboard calibrations) and by any phone EIS/OIS-induced shifts.
  - Disable EIS or video stabilization in the capture request, or the phone's mapping changes every frame.

### Gaps
- I found no published per-pass timing of mesh-warp vs remap-texture vs per-pixel distortion on Adreno. A small A/B test with GPU timer queries (EXT_disjoint_timer_query) is needed.
- Whether a given phone's camera stream is pre-undistorted by the ISP is device-specific and was not researched.

## Optics: approximating target MTF/PSF (Gaussian vs measured PSF, separable vs non-separable, spatially varying, downsampling blur) and vignetting/lens shading

### Takeaway
A Gaussian or measured-and-Gaussian-fit PSF, implemented as a separable two-pass blur with the bilinear "linear sampling" trick, costs well under 1 ms at 1 Mpx even for sigma up to about 3 px. Very small blurs (sigma ≤ 1 px) can be folded into an existing pass as a 3x3 kernel. Vignetting is a handful of ALU ops and should be folded into any pass. Spatially varying blur is feasible only approximately: blend two blur levels by a radial weight, or use LOD-based tricks.

### Cited Findings
- **[M] Separable blur and the linear sampling trick.**
  - A separable Gaussian decomposes into two 1D passes with an intermediate image.
  - Exploiting bilinear filtering to fetch two weighted texels per tap roughly halves the texture fetches (for example, 9 taps become 5 fetches per pass).
  - One report gives about 60% speedup from 9 to 5 taps. The gain depends on whether the pass is bandwidth-bound.
  - Sources: [Intel: An Investigation of Fast Real-Time GPU-Based Image Blur Algorithms](https://intel.com/content/www/us/en/developer/articles/technical/an-investigation-of-fast-real-time-gpu-based-image-blur-algorithms.html), [Rákos, RasterGrid "Efficient Gaussian blur with linear sampling" (2010)](https://www.rastergrid.com/?p=199), [Jam3 glsl-fast-gaussian-blur](https://github.com/Jam3/glsl-fast-gaussian-blur/).
  - Rákos is from 2010 and old, but the technique is still standard.
- **[M] Small kernels.** One benchmark found that a naive single-pass blur was faster for 3x3 kernels, while separable won at 5x5 and above.
  - Source: [JVM-gaming GPU blur performance analysis](https://jvm-gaming.org/t/gpu-blur-performance-analysis/57735). This is a forum post on desktop hardware, so weak evidence for Adreno.
- **[M] Weight generators exist** for two-pass linear-sampled Gaussian kernels.
  - Source: [lisyarus blur coefficients generator](https://lisyarus.github.io/blog/posts/blur-coefficients-generator.html).
- **[M] Linear filtering of FP16 textures is supported** (GL_OES_texture_half_float_linear). Qualcomm lists R10G10B10A2 and R11G11B10 as preferred render-target formats, with RGBA16 when more depth is needed.
  - Source: [Qualcomm Adreno best practices](https://docs.qualcomm.com/bundle/publicresource/80-78185-2/topics/mobile_best_practices.md).
- **[M] Packed formats are faster than FP16.** The Qualcomm FAQ states that 1010102 and 111110 packed formats perform better than FP16, and that half-to-float conversion in the shader is free.
  - Source: [Qualcomm Adreno FAQ (legacy URL, now redirects)](https://developer.qualcomm.com/sites/default/files/docs/adreno-gpu/snapdragon-game-toolkit/gdg/gpu/faq.html). The content was seen only via search snippet, so it is partially verified.

### Inferences
- **[D] Fetch count per pass.**
  - Gaussian support is about ±3 sigma. With linear sampling, the fetches per 1D pass are about ceil((6 sigma + 1) / 2).
  - sigma = 1 px gives about 4 fetches per pass, 8 total. sigma = 3 px gives about 10 per pass, 20 total.
  - At 1.024 Mpx and 100 FPS, sigma = 3 px is about 2 G texel-fetches per second. Most hits come from L1, because neighbouring fragments share texels.
- **[E] Separable two-pass Gaussian cost** at 1 Mpx, single-channel R16F or R8 intermediate:
  - flagship Adreno (7xx/8xx): about 0.15-0.4 ms total for sigma ≤ 3 px, including the extra pass's tile resolve and load;
  - mid-range Adreno (6xx): about 0.4-1.2 ms.
- **[D] Bandwidth of the extra intermediate.**
  - An R16F intermediate is written and read once: 2 x 2 B x 1.024 Mpx ≈ 4.1 MB per frame, about 0.41 GB/s at 100 FPS.
  - That is under 1% of peak DRAM bandwidth.
- **[D] Non-separable kernels** (measured PSF, astigmatism, coma).
  - An NxN kernel needs N^2 taps: a 7x7 needs 49 fetches, or about 16 with bilinear pairing that only approximates arbitrary weights.
  - Feasible at 1 Mpx: **[E]** 0.3-1 ms on flagship.
  - In practice a measured PSF of a low-cost M12 lens on a 3 µm pixel is often well approximated by a Gaussian plus a small halo. Fit sigma to the measured slanted-edge MTF50 (ISO 12233 method) rather than storing the full PSF.
  - For a Gaussian PSF, MTF(f) = exp(-2 pi^2 sigma^2 f^2), so MTF50 (cycles/px) = sqrt(ln 2 / (2 pi^2)) / sigma ≈ 0.187 / sigma. **[D]**
  - The net blur to apply is the target PSF deconvolved by the phone PSF. For Gaussians, sigma_add = sqrt(sigma_target^2 - sigma_phone^2), clamped at 0.
  - The phone's processed, sharpened output may have MTF above 1 at mid frequencies, so measure the phone stream's MTF after downscaling, not the lens spec. **[D]**
- **[D] Downsampling-based blur.**
  - The crop/scale from the phone's stream to 1280x800 is itself a low-pass.
  - Choosing the downscale filter (bilinear vs multi-tap) sets the "free" baseline blur.
  - Rendering through a lower mip level (textureLod with fractional LOD) gives cheap but box-like, anisotropic and aliasing-prone blur. That is acceptable only for a rough approximation.
- **[E] Spatially varying blur** (sharper centre, softer corners). Approaches:
  1. Compute two images (sharp, plus the separable blur at corner sigma) and lerp per pixel by a radial weight map. Exact only at the two endpoints, but visually plausible. Cost: the blur passes plus one extra fetch.
  2. Vary sigma per pixel inside the separable passes. This is only approximately correct, because separability fails when sigma varies along the orthogonal axis, but it is commonly used. Cost: same as a uniform blur with max-sigma tap count.
  3. A non-separable per-pixel kernel. This is the most expensive option.

  Option 1 is my recommendation if corner softness matters.
- **[D] Vignetting and lens shading.**
  - Natural vignetting follows approximately cos^4(theta) of the field angle, where tan(theta) = r_px / f_px (radiometry of an ideal thin lens). Real lenses deviate, so a radial polynomial gain 1 + a r^2 + b r^4 + c r^6 fitted to a flat-field capture is the usual practical model.
  - Cost: about 10 ALU ops and 0 fetches, so fold it into the geometry/colour pass.
  - The phone ISP has already applied its own lens shading correction, so emulate only the **target's** falloff on top of the approximately flat phone output.
  - A measured gain map stored as a small texture (for example 64x40, bilinearly upsampled) costs 1 fetch and captures non-radial shading.

### Gaps
- I found no published Adreno timings for separable blur at 720p/800p; the estimates above are uncalibrated.
- I found no source for typical MTF50 of OV9281-class M12 modules, which must be measured on the actual target camera.

## Spectral/colour: fitting RGB-to-monochrome weights to a target sensor's spectral response; NIR from IR-cut sensors

### Takeaway
- A single linear weight vector w (3 numbers), fitted by least squares over training spectra (reflectances x illuminants), is the standard approach. It costs about 3 multiply-adds, plus linearization of the phone's sRGB output.
- It can match a target sensor's visible-band response only approximately: metamerism means different spectra that look identical to the phone can differ for the target.
- Response beyond about 650-700 nm is not observable through a phone's IR-cut filter. No weighting can recover NIR content. It can only be guessed from scene statistics.

### Cited Findings
- **[M] Least-squares mapping and the Luther condition.**
  - The least-squares linear mapping from camera responses P to target responses X over a training set has the closed form M = (P^T P)^-1 P^T X, the Moore-Penrose pseudoinverse.
  - Exact mapping requires the source sensitivities to span the target's (the Luther-type condition), which real cameras do not satisfy.
  - Source: [Finlayson et al., "Designing Color Filters that Make Cameras More Colorimetric" (arXiv 2003.12645)](https://ar5iv.arxiv.org/html/2003.12645). That paper treats the RGB-to-XYZ case; the RGB-to-mono case is the 3x1 specialization.
- **[M] Estimated sensitivities are only approximately metameric** to the true ones, because cameras do not obey the Luther condition.
  - Sources: [Kinoshita & Kiya, arXiv 2106.01861](https://arxiv.org/pdf/2106.01861); [Prasad, Nguyen & Brown, ICCV Workshops 2013](https://openaccess.thecvf.com/content_iccv_workshops_2013/W25/papers/Prasad_Quick_Approximation_of_2013_ICCV_paper.pdf), which estimate camera sensitivities from a colour checker with positivity constraints.
- **[M] Phone IR-cut filters block NIR** to restore colour fidelity. One patent cites older filters with below about 1% transmittance from 850-1300 nm, and says current high-end phones need stronger blocking.
  - Source: [US patent 10527764, "Infrared cut filter, camera module..."](https://image-ppubs.uspto.gov/dirsearch-public/print/downloadPdf/10527764).
  - The exact cutoff wavelength (often quoted as about 650 nm) was **not** confirmed by any source I found.
- **[M] Target sensor NIR performance.** The vendor describes this class of monochrome global-shutter sensor (3 µm OmniPixel3-GS pixel, 1280x800) as having "best-in-class NIR QE", without wavelength-specific numbers in the product brief.
  - Source: [OmniVision product brief v1.4](https://www.ovt.com/wp-content/uploads/2024/05/OV9281-PB-v1.4-WEB.pdf).
  - For comparison, OmniVision's Nyxel parts quote 60% QE at 850 nm and 40% at 940 nm (OS02C10), but those are different sensors.
  - Source: [edge-ai-vision on Nyxel 2](https://www.edge-ai-vision.com/2020/03/omnivision-unveils-nyxel-2-technology-extends-lead-in-no-light-near-infrared-cmos-image-sensing-performance-for-machine-and-night-vision/).

### Inferences
- **[D] Fitting procedure.**
  1. Collect target spectral sensitivity s_t(λ) and phone RGB sensitivities S(λ). Get these from datasheet curves, or estimate them with a monochromator or colour-checker method.
  2. Build a training set of spectra E(λ)R(λ): for example Munsell/Macbeth reflectances x illuminants of interest (D65, A, LED, 850 nm IR flood).
  3. Compute P = phone linear RGB responses and t = target responses.
  4. Solve w = (P^T P)^-1 P^T t. Optionally add a positivity or ridge term.
  5. Report the residual distribution: the metamerism error.
  - The fit should be done on **linear** phone values. The camera stream is sRGB- or HLG-encoded and tone-mapped, so the shader must first invert the transfer curve (a 1D LUT or a pow approximation).
  - The ISP's tone curve is scene-adaptive (local tone mapping), so exact inversion is impossible on processed streams. This is the same issue the "Unprocessing" paper addresses with approximate inverses (see the noise section).
- **[D] Shader cost.**
  - The dot product is 3 MADs. Linearization is a pow per channel (or a 256- or 1024-entry LUT fetch).
  - Total: about 10-20 ALU ops per pixel. Fold it into the first pass, so the cost is about 0.
  - Writing a single-channel (R16F or R8) intermediate from this point onward cuts bandwidth by 2-4x versus RGBA.
- **[D] Cheap baseline.** Sampling only the Y plane of the camera's YUV stream gives fixed BT.601/709 luma weights on gamma-encoded values. That is the cheapest option but is neither linear nor fitted to the target.
- **[D] NIR is unrecoverable.**
  - The phone integrates E(λ)R(λ)S_c(λ) over about 400-650/700 nm. The target additionally integrates about 700-1000 nm, where many materials differ sharply from their visible appearance: vegetation (red edge), fabrics and dyes, skin, and IR LED illumination.
  - Information outside the phone's passband is absent, not attenuated.
  - Any "NIR emulation" is a learned scene prior: plausible-looking but not measurement-faithful, and unbounded in error for active IR illumination or IR-reflective materials.
- **[D] Two regimes.**
  - If the target module has its own IR-cut filter: the visible-band fit can be reasonably good, with metamerism residuals.
  - If the target is used with no filter or an IR-pass filter and IR illumination: the phone cannot emulate it.
  - The engineering decision should hinge on which configuration the target is used in.

### Gaps
- No measured QE curve for the target sensor was found in public sources (the full datasheet is required).
- No typical phone IR-cut transmission curve was found.
- I found no published RGB-to-NIR-mono fit residuals for typical scenes.

## Noise: Poisson-Gaussian synthesis, fixed-pattern noise, quantization; GPU RNG cost

### Takeaway
- The physically based model is variance = K·μ + σ_read^2 + σ_q^2. This is the EMVA 1288 linear model, and the same form appears in "Unprocessing Images".
- ELD (Wei et al. 2020) adds row noise and heavy-tailed read noise.
- All of it is cheap in a fragment shader: a PCG-style integer hash plus Box-Muller is about 20-40 ALU ops per pixel and folds into the final pass, for about 0.05-0.2 ms.
- The hard part is not GPU cost. The phone input already carries ISP-denoised, spatially correlated noise, so only the variance *deficit* can be added, and per-pixel signal level must be estimated from tone-mapped data.

### Cited Findings
- **[M] EMVA 1288 linear model.**
  - The model lumps all non-photon, non-quantization temporal noise into a single dark-noise variance.
  - It assumes a linear response, temporal noise consisting only of dark plus photon shot noise, and pixel-independent noise.
  - Quantization noise is σ_q^2 = 1/12 DN^2 and matters mainly when dark noise is small.
  - Sources: [EMVA 1288 Linear Release 4.0 (2021) PDF](https://www.emva.org/wp-content/uploads/EMVA1288Linear_4.0Release.pdf), [Wikipedia EMVA1288](https://en.wikipedia.org/wiki/EMVA1288), [IBIC 2016 paper](https://epaper.kek.jp/ibic2016/papers/tupg76.pdf).
  - The 1/12 term was confirmed via secondary sources, not the standard's own text.
- **[M] Unprocessing Images (Brooks et al., CVPR 2019).**
  - The paper models raw noise as shot plus read noise, rather than additive white Gaussian, with variance = shot_noise·signal + read_noise.
  - It synthesizes noisy raw by inverting the ISP: tone curve, gamma, colour correction, white balance.
  - Sources: [CVF paper](https://openaccess.thecvf.com/content_CVPR_2019/papers/Brooks_Unprocessing_Images_for_Learned_Raw_Denoising_CVPR_2019_paper.pdf), [code](https://github.com/timothybrooks/unprocessing).
  - The log-linear sampling of shot/read levels is described in the paper's Section 4 but was not verified in this session.
- **[M] ELD (Wei et al., CVPR 2020).**
  - The model covers photon shot noise, read noise with a Tukey-lambda (heavy-tailed) distribution, row noise (Gaussian per row), and quantization noise.
  - A network trained only on this synthetic noise matched one trained on real data.
  - The authors withheld the noise model and calibration code for licensing reasons.
  - Sources: [CVF abstract](https://openaccess.thecvf.com/content_CVPR_2020/html/Wei_A_Physics-Based_Noise_Formation_Model_for_Extreme_Low-Light_Raw_Denoising_CVPR_2020_paper.html), [ELD repo](https://github.com/GuideWsp/ELD), [Cao et al. CVPR 2023 (ISO-dependent extension)](https://openaccess.thecvf.com/content/CVPR2023/papers/Cao_Physics-Guided_ISO-Dependent_Sensor_Noise_Modeling_for_Extreme_Low-Light_Photography_CVPR_2023_paper.pdf).
- **[M] GPU hash functions.**
  - Jarzynski & Olano (JCGT 2020) benchmark GPU hashes for speed (a full-screen quad evaluating the hash per pixel) and quality (TestU01).
  - PCG (and the multidimensional pcg3d/pcg4d they introduce) lies on the Pareto frontier.
  - The previously common Wang hash does not.
  - Sources: [JCGT paper](https://www.jcgt.org/published/0009/03/02/paper.pdf), [Nathan Reed commentary](https://reedbeta.com/blog/hash-functions-for-gpu-rendering).
  - I did not extract the paper's absolute timings.
- **[M] Precision.** Qualcomm says mediump (16-bit) fragment code can be up to 2x faster and more power-efficient on Adreno. Avoid unneeded float/half and int/float conversions: a stray float constant in an int expression grew from 1 to about 8 instructions.
  - Source: [Qualcomm Adreno best practices](https://docs.qualcomm.com/bundle/publicresource/80-78185-2/topics/mobile_best_practices.md).

### Inferences
- **[D] Per-pixel RNG cost.**
  - pcg3d(uvec3(x, y, frame)) is about 12-20 integer ops (multiplies, xors, shifts) and yields three 32-bit uniforms.
  - Box-Muller turns two uniforms into two normals with 1 log, 1 sqrt, and 1 sin/cos pair (transcendentals run on the special-function unit), plus a few MADs.
  - Total: about 25-40 ops per pixel for one or two Gaussian samples.
  - At 1 Mpx and 100 FPS that is about 4 G ops/s, around 0.1-0.2% of peak. **[E]** About 0.05-0.15 ms on flagship Adreno, about 0.1-0.4 ms on mid-range.
  - The hash needs `highp uint`: integer hashing cannot run in mediump.
- **[D] Cheaper RNG alternatives.**
  - (a) A pre-generated Gaussian noise texture (for example 256x256 R16F, random per-frame offset or rotation): 1 fetch, almost free, but risks visible tiling or temporal patterns at 100 FPS.
  - (b) Irwin-Hall (sum of 4 uniforms, rescaled): no transcendentals, but truncated tails (|z| ≤ 3.46).
- **[D] Poisson shot noise.**
  - For expected photoelectrons λ above about 10-20, Gaussian with variance λ is accurate.
  - For low λ (dark scenes, short exposure at 100+ FPS), exact Poisson sampling by inversion needs a data-dependent loop, which causes divergent branching on GPU and is avoided.
  - Anscombe-domain synthesis is a good approximation: y = 2·sqrt(λ + 3/8) + N(0,1), then invert.
  - Anscombe-domain synthesis keeps constant variance in that domain. It is accurate to within a few percent for λ ≳ 4 and biased below that (the bias needs the exact unbiased inverse; see Makitalo & Foi, IEEE TIP 2011, not fetched this session).
  - Cost: about 2 sqrt plus a few MADs.
- **[D] Fixed-pattern noise.**
  - PRNU (gain) and DSNU (offset): store as a static R16F texture pair, or a single RG16F at 1280x800 = 4 MB. Apply as y = μ·(1 + PRNU) + DSNU: 1 fetch plus 2 MADs.
  - Alternatively generate them procedurally from a hash of (x, y) with a fixed seed: 0 fetches, about 15 ops.
  - Row noise: hash(row, frame) gives one normal per row. Column FPN: hash(col, fixed seed). Each is about 15 ops with no texture fetch.
- **[D] Quantization.**
  - Emulating 10-bit output: y_q = floor(y·1023 + 0.5)/1023, about 2 ops.
  - Emulating 8-bit output: the same with 255.
  - Optional dither: add uniform or triangular (TPDF) noise of 1 LSB before rounding, using the same hash. About 0 extra cost if a hash is already computed.
  - If the target camera outputs 8-bit with no dither, emulate *without* dither to reproduce banding faithfully. For a 10-bit target, store results in R16F or RGB10_A2 so the 10-bit levels survive (R8 would destroy them).
- **[D] Signal level and existing noise.**
  - To add physically scaled noise, the shader needs the per-pixel expected signal in target electrons:
    1. linearize the phone value (inverse tone curve);
    2. scale by an exposure/gain factor that maps phone-linear to target electrons, given the target's full-well capacity, QE, pixel area and exposure time;
    3. then apply σ_add^2(μ) = max(0, σ_target^2(μ) − σ_phone^2(μ)).
  - σ_phone^2(μ) must be measured on the actual phone stream at the operating ISO and exposure, using flat patches.
  - ISP denoising makes phone noise low-variance but spatially correlated (blotchy). Adding white noise on top yields "white plus residual blotches", not exactly the target's white noise.
  - Real-time removal of the phone's correlated residual is impractical. Request noise-reduction mode OFF or MINIMAL if the device honors it.

### Gaps
- No absolute ms timings for PCG/Box-Muller on Adreno were found. The JCGT paper reports desktop GPU timings, and I did not extract them.
- No source was found giving σ_phone for processed YUV streams at high-FPS modes.
- ELD's calibration code is unavailable, so Tukey-lambda parameters for the target sensor would need to be calibrated directly (EMVA-style photon transfer measurement on the target camera).

## Pass structure and precision: multi-pass FBO chains, FP16, tile-based bandwidth, measured costs

### Takeaway
At 1 Mpx and 100 FPS, DRAM bandwidth and ALU are not the constraint for any of these stages: each extra single-channel pass moves about 0.4 GB/s, against about 77 GB/s peak. The real costs are:
- the number of full-screen passes, because each one adds tile load/store, a pipeline bubble and synchronization;
- dependent fetches;
- precision pitfalls.

A 2-3 pass design fits comfortably in the remaining 6.5-8.5 ms:
1. Geometry + colour + vignetting merged into the existing crop/scale pass.
2. Horizontal blur.
3. Vertical blur + noise + FPN + quantization.

### Cited Findings
- **[M] Tile-memory and render-pass hygiene.** Qualcomm recommends:
  - merging consecutive passes that write the same format;
  - invalidating or discarding framebuffer contents early (glInvalidateFramebuffer / glClear / LOAD_OP_DONT_CARE) to avoid GMEM loads, and minimizing GMEM stores;
  - in Vulkan, chaining subpasses so they execute per tile without resolving to system memory, with the dependency-by-region flag. Reported gain: over 10% frame time.
  - VK_QCOM_tile_memory_heap / tile_shading keep intermediates in GMEM.
  - UBWC framebuffer compression is disabled by compute shaders, linear tiling, and mutable-format images.
  - Source: [Qualcomm Adreno GPU on Mobile: Best Practices](https://docs.qualcomm.com/bundle/publicresource/80-78185-2/topics/mobile_best_practices.md).
- **[M] Intermediate textures cost bandwidth.** Qualcomm warns that storing intermediates in textures for later fetch can be expensive in memory bandwidth.
  - Source: [legacy Qualcomm shader best practices page via search snippet](https://developer.qualcomm.com/sites/default/files/docs/adreno-gpu/snapdragon-game-toolkit/gdg/gpu/best_practices_shaders.html). The URL now redirects, so it is outdated.
- **[M] Texture bandwidth thresholds.** Android GPU Inspector guidance for Adreno suggests average texture read bandwidth at or below about 1 GB/s and peaks at or below about 3 GB/s, with L1 texture miss rate under 10%.
  - Source: [Android AGI: texture memory bandwidth](https://developer.android.com/agi/sys-trace/texture-memory-bw).
  - These are game-oriented heuristics, not hard limits.
- **[M] FP16 throughput.** mediump can be up to 2x faster on Adreno. Spec aggregators list Adreno 750 FP16 peak at 2x FP32.
  - Sources: [Qualcomm best practices](https://docs.qualcomm.com/bundle/publicresource/80-78185-2/topics/mobile_best_practices.md), [hmc-tech](https://hmc-tech.com/gpus/qualcomm-adreno-830-vs-qualcomm-adreno-750).
- **[M] Packed render-target formats.** R10G10B10A2 and R11G11B10 are the preferred formats, and the FAQ reports them faster than FP16.
  - Source: [Qualcomm best practices](https://docs.qualcomm.com/bundle/publicresource/80-78185-2/topics/mobile_best_practices.md).

### Inferences
- **[D] Per-pass traffic at 1280x800 and 100 FPS** (one read plus one write per pixel):

  | Format | Per frame | At 100 FPS | Share of 77 GB/s |
  |---|---|---|---|
  | RGBA8 | 8 B/px → 8.2 MB | 0.82 GB/s | about 1% |
  | RGBA16F | 16 B/px → 16.4 MB | 1.64 GB/s | about 2% |
  | R16F mono | 4 B/px → 4.1 MB | 0.41 GB/s | about 0.5% |
  | R8 mono | 2 B/px → 2 MB | 0.2 GB/s | about 0.25% |

  - So use a single-channel mono intermediate after the colour-to-mono stage.
  - R16F preserves linear values and sub-LSB noise before final quantization. R8 is too coarse for linear-light intermediates: it bands in shadows.
  - Use R16F (or R11F_G11F_B10F if R16F is unavailable as a render target; it is renderable with EXT_color_buffer_half_float / ES 3.2).
- **[D] ALU headroom.**
  - The whole emulation chain is about 300-500 ops per pixel even with per-pixel distortion inversion.
  - That is about 0.3-0.5 G ops per frame, or 30-50 G ops/s, around 1-2% of a flagship Adreno's FP32 peak.
- **[E] Fixed per-pass overhead** for a full-screen 1 Mpx pass in GLES (draw, resolve, cache flush, and the GPU bubble between dependent passes): about 0.05-0.2 ms on flagship Adreno, about 0.15-0.5 ms on mid-range.
- **[D] The existing 1.5-3.5 ms crop/scale pass is a warning sign.** On these numbers, a single texture fetch plus a write at 1 Mpx should take well under 1 ms on a flagship GPU, so that time is probably dominated by something other than shading, for example:
  - external-OES YUV sampling and conversion;
  - synchronization with the camera producer (SurfaceTexture updateTexImage, fences);
  - a lower-tier GPU or low GPU clock (thermal or power governor);
  - eglSwapBuffers/present pacing being counted.

  Measure with GPU timer queries before attributing budget to shading.
- **[E] Recommended pipeline and estimated GPU time** at 1280x800, 100 FPS, on a flagship Adreno (7xx/8xx). Mid-range (Adreno 6xx) is about 2-4x these. Stage costs are marginal on top of the existing pass where folded:

  | Stage | Implementation | Extra fetches/px | Est. cost (flagship) |
  |---|---|---|---|
  | Lens distortion + FOV + RS rotation | Warped mesh (32x20 to 64x40) in existing crop/scale pass | 0 | about 0-0.05 ms |
  | (alternative) per-pixel distortion | Fragment ALU, iterative inverse | 0 | about 0.05-0.15 ms |
  | (alternative) remap texture | RG32F map, dependent fetch | 1 dependent | about 0.1-0.3 ms |
  | Linearize + RGB→mono weights | 1D LUT or pow + dot | 0-1 | about 0-0.05 ms |
  | Vignetting | Radial polynomial or small gain texture | 0-1 | about 0-0.03 ms |
  | Gaussian PSF, sigma ≤ 1 px | 3x3 in the same pass (4 bilinear taps) | 4 | about 0.05-0.15 ms |
  | Gaussian PSF, sigma 1-3 px | 2 separable passes, linear sampling, R16F | 8-20 | about 0.15-0.4 ms |
  | Spatially varying PSF | Lerp sharp/blurred by radial weight | +1 | about +0.05 ms |
  | Shot + read noise | pcg3d + Box-Muller (or Anscombe) | 0 | about 0.05-0.15 ms |
  | PRNU/DSNU, row/column FPN | Texture or hashed | 0-1 | about 0.02-0.08 ms |
  | Quantize 8/10-bit ± dither | ALU | 0 | about 0 |
  | **Total added** | 2-3 passes total | | **about 0.3-1.0 ms flagship; about 0.8-3 ms mid-range** |

  - This fits within the 6.5-8.5 ms headroom with a large margin, assuming the existing pass's cost is not shading-bound.
- **[D] Vulkan option.** In Vulkan, the blur and noise passes cannot be merged into subpasses, because a blur reads neighbouring pixels, which input attachments cannot do (they read only the same pixel). Merging is possible only for per-pixel stages. So GLES vs Vulkan makes little difference for this chain.

### Gaps
- I found **no published measured timings** of comparable real-time camera filters (blur, noise, LUT) on Android/Adreno at 720p/800p. The table above is first-principles plus estimate and must be validated with EXT_disjoint_timer_query or Snapdragon Profiler / AGI.
- The Adreno texture fill rate (texels/clock) for the 7xx/8xx generations was not found in a primary source.

## Rolling shutter to global shutter: what a 100-240 FPS RS camera with known line time allows; gyro row-wise correction vs flow-based methods; real-time vs offline

### Takeaway
On a phone in real time:
- **Feasible:** gyro-driven, rotation-only, row-wise warping using the known readout skew. This is what phone EIS does (Pixel 2 fused stabilization; Karpenko et al. 2011). It folds into the same mesh warp as lens geometry at about 0 GPU cost.
- **Not corrected:** translation and parallax, independently moving objects, and propeller- or vibration-type motion faster than the gyro rate.
- **Learned flow-based correction is offline only:** JAMNet (CVPR 2023), Cao et al. distortion-flow (CVPR 2024), RSSR (ICCV 2021). The fastest run at about 26-34 ms per 640x480 frame on an RTX 3090, which is orders of magnitude from a 10 ms budget at 1 Mpx on a phone GPU.
- High FPS helps mainly because a short readout skew (≤ the frame period) shrinks the distortion proportionally.

### Cited Findings
- **[M] Gyro-based joint stabilization and RS correction (Karpenko, Jacobs, Baek, Levoy, Stanford tech report 2011).**
  - Models a rotating RS camera, using MEMS gyroscopes to compute one warp that does both stabilization and RS correction.
  - Ran in real time on the phone GPU (iPhone 4).
  - Calibrates focal length, RS readout duration, gyro-camera time offset, and gyro drift from one short recording.
  - Sources: [Stanford project page](https://graphics.stanford.edu/papers/stabilization/), [paperswelove summary](https://paperswelove.org/papers/digital-video-stabilization-and-rolling-shutter-co-40fe41bc/). The full PDF was unreachable (certificate error).
  - Old (2011 hardware) but still the canonical method.
- **[M] Pixel 2 fused video stabilization (Google, 2017).**
  - RS readout takes "tens of milliseconds" top to bottom.
  - Gyro sampled at 200 Hz gives per-scanline motion.
  - Requires tight timestamp alignment between sensor, gyro and OIS lens position.
  - The frame is split into a mesh and each part is warped separately.
  - Efficient enough for 60 fps / 4K.
  - Source: [Google Research blog](https://research.google/blog/fused-video-stabilization-on-the-pixel-2-and-pixel-2-xl/).
- **[M] Learned RS correction runtimes** (Cao et al., CVPR 2024, Table 1; Fastec-RS at 640x480; runtime on an RTX 3090):

  | Method | Frames | Params | Runtime | PSNR Fastec / Carla |
  |---|---|---|---|---|
  | DSUN | 2 | 3.91 M | 131 ms | 26.73 dB |
  | SUNet | 2 | 12.0 M | 92 ms | 27.06 dB |
  | JAMNet (CVPR 2023) | 2 | 4.73 M | 28 ms | 28.70 / 30.70 dB |
  | Cao 2F | 2 | 2.87 M | 26 ms | 28.88 / 31.33 dB |
  | JCD | 3 | 7.51 M | 225 ms | — |
  | AdaRSC | 3 | 4.25 M | 302 ms | — |
  | QRSC | 3-5 | — | 401-1149 ms | — |
  | Cao 3F | 3 | 3.15 M | 34 ms | 30.00 / 32.10 dB |
  | VideoRS | — | — | 1.3x10^6 ms | — |
  | DiffSfM (classical) | — | — | 4.7x10^5 ms | — |

  - Sources: [Cao et al. arXiv 2404.06350](https://arxiv.org/html/2404.06350v1), [JAMNet repo (28 ms claim)](https://github.com/gitcvfb/jamnet), [JAMNet CVPR 2023 paper](https://openaccess.thecvf.com/content/CVPR2023/papers/Fan_Joint_Appearance_and_Motion_Learning_for_Efficient_Rolling_Shutter_Correction_CVPR_2023_paper.pdf).
- **[M] Stated limitations of learned RS correction.**
  - Cao et al. state the method "still can not fully address the RS distortions encountered in real-world scenarios", citing dataset scale and unknown camera parameters.
  - Two-frame models degrade because content missing from the RS frame must be hallucinated.
  - Source: [Cao et al. arXiv 2404.06350](https://arxiv.org/html/2404.06350v1).
- **[M] RSSR, "Inverting a Rolling Shutter Camera" (Fan & Dai, ICCV 2021).**
  - Recovers a high-framerate GS video from two consecutive RS frames.
  - Uses bidirectional undistortion flows under a constant-velocity motion model, related to optical flow, with softmax splatting to synthesize GS frames at arbitrary scanline times.
  - Supervised only by the middle-scanline GS ground truth.
  - The TPAMI 2023 extension adds acceleration estimation, which shows constant velocity as a known limitation.
  - Sources: [ICCV paper](https://openaccess.thecvf.com/content/ICCV2021/papers/Fan_Inverting_a_Rolling_Shutter_Camera_Bring_Rolling_Shutter_Images_to_ICCV_2021_paper.pdf), [code](https://github.com/gitcvfb/rssr), [TPAMI extension arXiv 2210.03040](https://ar5iv.labs.arxiv.org/html/2210.03040).
  - No RSSR runtime was found in the sources I read.

### Inferences
- **[D] What a known line time gives.**
  - Row y is exposed at t(y) = t_0 + y·t_line, with total skew t_s = H·t_line.
  - A pure camera rotation ω produces a row-dependent image shift of about f·ω·(t(y) − t_ref) pixels.
  - Example: f ≈ 900 px for about 70° HFOV at 1280 px, ω = 1 rad/s (moderate handheld shake), t_s = 4 ms. The top-to-bottom skew is then about 900 x 1 x 0.004 ≈ 3.6 px, an easily visible shear.
  - At 240 FPS the skew must be ≤ 4.17 ms; at 100 FPS, ≤ 10 ms, unless the sensor uses a shorter readout. Sensors in high-FPS modes usually read out faster (often with binning or cropping), so RS distortion falls roughly in proportion to the frame period.
  - The exact skew is reported per frame by Camera2 as SENSOR_ROLLING_SHUTTER_SKEW (Android CaptureResult key; documented on developer.android.com, not fetched this session).
- **[D] Gyro row-wise rotation correction.**
  1. Integrate the gyro (typically 200-500 Hz on phones; Pixel 2 used 200 Hz) to an orientation R(t).
  2. For each mesh row band at time t(y), compute the homography H_y = K·R(t_ref)·R(t(y))^-1·K^-1.
  3. Bake it into the vertex positions of the same mesh used for lens geometry.
  - GPU cost: about 0 marginal. CPU cost: microseconds per frame.
  - Accuracy depends on gyro-to-frame timestamp sync (sub-millisecond needed), gyro bias, calibrated skew, and focal length.
  - The phone's own EIS/OIS must be off or accounted for, as Google notes, otherwise lens shifts confound the model.
  - This removes the global rotational wobble or shear, which is the dominant RS artifact for handheld or head-mounted cameras.
- **[D] Failure modes of rotation-only correction.**
  - **Translation with near-field parallax:** depth-dependent and not observable from a gyro.
  - **Independently moving objects:** their RS skew remains.
  - **Vibration above about half the gyro rate**, or with timing jitter (aliasing).
  - **Exposure-time motion blur:** a GS camera with the same exposure has the same blur, so this is not an RS issue, but the blur cannot be removed.
- **[E] Flow-based correction on a phone.**
  - JAMNet and Cao take 26-34 ms at 640x480 on an RTX 3090.
  - An RTX 3090 has roughly 12-13x the Adreno 750's FP32 throughput and about 12x its memory bandwidth (about 35 TFLOPS and 936 GB/s, from my recollection of public specs, not cited this session).
  - 1280x800 is 3.3x the pixels of 640x480.
  - A naive port is therefore about 26 ms x 3.3 x 12 ≈ 1 s per frame on the GPU.
  - An INT8-quantized port on the Hexagon NPU might gain 5-10x, giving about 100-300 ms per frame.
  - Either way it is about 10-100x over a 10 ms budget, so learned RS correction is **offline only** (workstation GPU at about 3-15 FPS for 1 Mpx).
- **[E] Classical dense optical flow** (for example DIS-flow-class methods) at reduced resolution plus a constant-velocity RS model could plausibly run at 10-30 ms on a phone at quarter resolution.
  - It would fail on textureless regions, occlusions and large motion.
  - It would consume most of the frame budget.
  - It is not recommended for a 100 FPS real-time pipeline.
- **[D] A different framing: emulating global shutter from a phone means removing RS artifacts that the phone introduces.** At 100-240 FPS with short skew and gyro correction, the residual non-GS behaviour is limited to:
  - translation/parallax shear: about f·v·t_s/Z pixels for camera speed v and depth Z;
  - moving-object skew.

  For downstream algorithms sensitive to RS (VIO/SLAM), an alternative to correcting images is to give the consumer the per-row timestamps and RS model, which many VIO systems support. Whether that is an option depends on the downstream use.

### Gaps
- No runtime was found for RSSR (ICCV 2021).
- I found no published on-device (mobile GPU or NPU) runtimes for any learned RS-correction network.
- No primary source was fetched for typical phone gyro rates above 200 Hz, or for SENSOR_ROLLING_SHUTTER_SKEW values in high-FPS modes. The actual skew must be logged from the target phone's capture results.
- Karpenko et al.'s exact on-device frame rate was not confirmed, because the PDF was unreachable.
