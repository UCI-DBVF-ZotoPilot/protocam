# Cross-camera equivalence validation, and appearance emulation vs domain adaptation vs synthetic data

Scope: (a) how to check that images from camera A (colour rolling-shutter phone camera) can stand in for camera B (monochrome global-shutter machine-vision camera such as the OV9281) in downstream machine-vision tasks; (b) evidence on pixel-level appearance emulation vs task-level domain adaptation vs sim-to-real for closing the cross-camera gap.

Research date: 2026-11-17. Labels used on every claim: **[measured]** = reported by others, with citation; **[derivable]** = follows from cited facts or basic optics/geometry; **[estimate]** = my judgement, with a range. **[background]** = well-known literature fact from prior knowledge that I did not re-fetch this session. The URL points to the canonical source; check it before quoting.

Search budget note: about 16 tool calls. Several primary PDFs could not be read in full (the TUM RS-VIO paper came back as binary). Gaps are flagged below.

---

## 1. Downstream-task validation: which metrics and protocols are standard, and how to design paired captures and splits

### Takeaway
No single standard defines "camera A substitutes for camera B". The accepted practice is to run the same downstream pipeline on both cameras, use paired or synchronized captures where possible, report per-task metrics (fiducial detection rate and pose error against external ground truth, feature repeatability and matching score, VIO ATE/RPE drift, detection AP), and split the evaluation by scene, illuminant and motion regime. Published fiducial benchmarks show that rankings change with tag family, marker size, occlusion and blur. Equivalence therefore has to be shown per operating condition, not as one headline number.

### Cited Findings
- **Fiducial benchmarks** measure detection rate (recall), false-positive rate on background-only images, pose error, and runtime. Results depend heavily on tag family. TopoTag's recall table shows AprilTag 36h11 at 100% recall, other AprilTag families (16h5, 25h7, 36h9) at about 76–80%, and ArUco variants at about 99–100%. AprilTag 16h5 produced many more false positives than ArUco on background-only images. [measured] — [TopoTag, arXiv 1908.01450 (2019)](https://arxiv.org/pdf/1908.01450)
- Kalaitzakis et al., "Fiducial Markers for Pose Estimation" (J. Intell. Robot. Syst., 2021), compares ARTag, AprilTag, ArUco and STag on pose accuracy, detection rate and computational cost, including simulated shadows and motion blur. It is the standard comparative protocol in robotics. [measured; full text not read this session] — [record](https://bvbvf1.bib-bvb.de/vufind/PrimoRecord/cdi_proquest_journals_2505578515)
- A good detection rate can coexist with bad orientation estimates: AprilTag and WhyCode show orientation ambiguity that produces wrong control signals. Detection rate alone is therefore not a sufficient equivalence metric; pose error (especially rotation) must be reported too. [measured] — [Springer & Kyas, arXiv 2203.10180](https://arxiv.org/abs/2203.10180?context=cs)
- A 2026 preprint (BlobBoards) reports detection rates of 80% for its own boards, 74% for AprilTag and 58% for ArUco on its benchmark, with the biggest gap on the smallest markers. Under 50% occlusion its boards were still found 69% of the time, versus 0% for AprilTag and ArUco. It also claims 70–89% lower median translation error than AprilTag. These are self-reported and not peer-reviewed as of Nov 2026. The useful point is that small markers and occlusion are where detectors diverge most, so an equivalence test should stress those. [measured, self-reported] — [arXiv 2608.28830](https://arxiv.org/pdf/2608.28830)
- AprilTag 2 (Wang & Olson, IROS 2016, pp. 4193–4198, DOI 10.1109/IROS.2016.7759617) is the reference detector. It reports higher detection rate, fewer false positives and lower computation than AprilTag 1, and better performance on small and decimated images. Image resolution and decimation therefore materially change detection rate, which matters when comparing a 1280×800 camera with a phone stream. [measured; exact numbers not extracted] — [Wang & Olson 2016 PDF](https://april.eecs.umich.edu/pdfs/wang2016iros.pdf)
- **VIO with paired GS/RS ground truth:** the TUM Rolling-Shutter VIO dataset (Schubert et al., IROS 2019) records **time-synchronized global-shutter and rolling-shutter images** with an IMU and mocap ground truth over 10 sequences of 30–57 m. RS row time is about 29.47 µs, and timestamps mark mid-exposure. This is the closest published template for a paired GS-vs-RS capture rig and protocol. [measured] — [TUM RS-VIO dataset page](https://cvg.cit.tum.de/data/datasets/rolling-shutter-dataset); [paper arXiv 1911.01015](https://arxiv.org/pdf/1911.01015)
- The standard VIO metrics are ATE RMSE after SE(3)/Sim(3) alignment and RPE/drift per distance, computed on EuRoC/TUM-format ground truth. The TUM RS dataset ships in EuRoC/DSO-style format so that the same tooling applies. [measured (format); metric convention background] — [TUM RS-VIO dataset page](https://cvg.cit.tum.de/data/datasets/rolling-shutter-dataset)
- **Feature repeatability:** the standard protocol is HPatches (Balntas et al., CVPR 2017). It reports repeatability, matching mAP and homography estimation accuracy, split into **illumination** and **viewpoint** sequences, which is the right template for an "illuminant vs motion" split. [background] — [HPatches, arXiv 1704.05939](https://arxiv.org/abs/1704.05939)
- **Cross-camera detection AP** is reported against an "oracle" trained on target-camera data. On KITTI→Cityscapes car AP, source-only Faster R-CNN scored 28.8, a progressive DA method 43.9, and the oracle 55.8. Reporting source-only / adapted / oracle is the standard way to express how much of the camera gap remains. [measured] — [Hsu et al., arXiv 1910.11319 (WACV 2020)](https://arxiv.org/pdf/1910.11319)

### Inferences
- [derivable] Protocol template for "phone emulating OV9281":
  1. Mount the phone camera and the target OV9281 rigidly side by side, or behind a beam splitter for identical viewpoint. Hardware-trigger or timestamp-align them, following the TUM RS-VIO pattern of time-synchronized GS + RS.
  2. Get ground truth from mocap or from a ChArUco board with known geometry.
  3. Run the identical pipeline (same detector, same parameters) on target images, raw phone images and emulated phone images.
  4. Report per-condition metrics: AprilTag/ArUco/ChArUco detection rate vs distance, angle and tag pixel size; false positives per 1k background frames; rotation and translation error vs ground truth; ORB/SIFT/SuperPoint repeatability and matching score; VIO ATE/RPE; and AP if there is a learned detector.
  5. The decision statistic is the **gap to the target camera**, with emulated-vs-raw improvement as a secondary measure, not raw scores.
- [derivable] Split by **scene, illuminant (lux and spectrum), exposure time and angular velocity**, never by adjacent frames. Adjacent video frames are near-duplicates, so frame-level random splits inflate apparent equivalence and leak information into any learned emulation model.
- [derivable] Equivalence should be framed as a pre-registered margin (for example "detection rate within ±2 percentage points and median pose error within ±10% of target at each distance bin") and tested with paired statistics (TOST-style equivalence test or bootstrap CI on paired differences), not as "no significant difference".
- [estimate] A sensible minimum for a fiducial equivalence study is 5–10 distance/angle bins × 3–4 illuminants × 2–3 motion levels, with several hundred tag observations per cell. A few thousand paired frames in total; collection would take days, not weeks.

### Gaps
- I did not extract the actual numeric detection-rate-vs-distance curves from AprilTag 2, AprilTag 3 (Krogius et al., IROS 2019) or Kalaitzakis 2021; full texts were not fetched.
- I found no published "cross-camera fiducial equivalence" protocol, i.e. a paper that validates one camera as a substitute for another for AprilTag pose. The protocol above is assembled from adjacent practice.
- I did not find beam-splitter-rig cross-sensor validation papers for robotics tasks this session. Beam-splitter rigs are common in event-camera and HDR datasets, but none was verified here.

---

## 2. Published evidence on the camera/sensor domain gap (cross-camera generalization, rolling vs global shutter, mono vs colour)

### Takeaway
A camera change alone causes a measurable gap in learned detectors, with tens of AP points between source-only and oracle in driving benchmarks, where scene shift is also mixed in. For geometric pipelines (VIO/SLAM, fiducial pose), **rolling shutter is the dominant camera-induced error source under motion**. RS-aware modelling can bring RS accuracy close to GS; ignoring RS causes significant drift. Direct controlled evidence on monochrome vs Bayer colour for feature tracking or VO is thin. The physical argument (no CFA interpolation, larger pixels, more light per pixel) favours mono, but I found no benchmark quantifying it.

### Cited Findings
- Sensor-domain variation had been under-studied relative to scene and environment variation as a cause of the synthetic-to-real and cross-dataset gap. [measured/opinion of authors] — [Carlson et al., Sensor Transfer, RA-L 2019](https://ri.cmu.edu/?p=130149)
- Cross-camera detection gap: KITTI→Cityscapes car AP 28.8 (source-only) vs 55.8 (oracle) for Faster R-CNN. Note that this setup mixes camera and scene shift. [measured] — [arXiv 1910.11319](https://arxiv.org/pdf/1910.11319)
- MeGA-CDA attributes cross-domain detection gaps partly to intrinsic and extrinsic camera properties (resolution, distortion, orientation, mounting location). [measured/opinion] — [arXiv 2103.04224](https://arxiv.org/pdf/2103.04224)
- Online DA work frames camera-parameter changes (radial and tangential distortion) as a cause of appearance shift for detectors. [opinion of authors] — [arXiv 2204.05289](https://arxiv.org/pdf/2204.05289)
- The conventional ISP is tuned for human viewing and can destroy information useful to machine perception. Example: chroma denoising removes high-frequency colour detail. A learned RAW→label pipeline beat classifiers trained directly on RAW by more than 5% top-5 accuracy on in-the-wild captures, and stayed robust in extreme low light on a phone prototype. [measured] — [Diamond et al., "Dirty Pixels", ACM TOG 2021](https://light.princeton.edu/dirty-pixels); [arXiv 1701.06487](https://arxiv.org/pdf/1701.06487v2)
- **Rolling vs global shutter for VIO:** Schubert et al. (IROS 2019) report that their RS-aware direct VIO reaches accuracy similar to GS VIO run on GS data, while **ignoring rolling shutter leads to significant drift**. Exact ATE numbers were not extracted this session because the PDF was unreadable. [measured; numbers not verified] — [arXiv 1911.01015](https://arxiv.org/pdf/1911.01015)
- TUM RS-VIO row readout is about 29.47 µs per row. [measured] — [TUM RS-VIO dataset page](https://cvg.cit.tum.de/data/datasets/rolling-shutter-dataset)
- Mono vs colour: monochrome sensors measure luminance at every pixel without CFA interpolation, so they avoid demosaicing error and look sharper. These are vendor and application-note claims, not controlled benchmarks. [measured-weak / vendor] — [Opto Engineering](https://www.opto-e.com/en/basics/monochrome-vs-color-sensors); [The Imaging Source](https://www.theimagingsource.com/en-us/resource/glossary/monochrome-vs-color-cameras-in-machine-vision/)
- In digital image correlation (sub-pixel tracking), the choice of demosaicing algorithm affects accuracy and aliasing, and a colour camera reaches parity with a monochrome camera of *lower* resolution. [measured] — [core.ac.uk DIC paper](https://core.ac.uk/download/82982642.pdf)
- OV9281: 1280×800 monochrome global shutter, 3 µm pixels, 120 fps at full resolution over 2-lane MIPI. [measured / datasheet] — [Arducam OV9281 datasheet](https://cdn.arducam.com/downloads/modules/OV9281/OV9281_MIPI_Camera_Module_Standalone_DS.pdf)

### Inferences
- [derivable] Size of RS skew: horizontal skew between top and bottom row ≈ ω · t_readout · f_px. With a phone readout of 10–30 ms [estimate for typical phone main cameras in video modes], ω = 1 rad/s (moderate handheld rotation) and f ≈ 1000 px, that is about 10–30 px across the frame. Translational skew of a fiducial or feature scales with its vertical extent in the frame. The OV9281 global shutter has zero such skew. No amount of per-pixel appearance emulation (tone, noise, colour→mono) can remove geometric RS skew from a single frame without motion information.
- [derivable] If the TUM RS camera reads about 1024 rows at 29.47 µs/row, readout is about 30 ms. That is comparable to phone sensors, so TUM RS-VIO is a reasonable proxy dataset for "phone-like RS vs machine-vision GS". I did not verify the row count.
- [derivable] For a 1280×800 3 µm mono sensor vs a phone sensor with about 0.7–1.2 µm pixels (binned to about 1.4–2.4 µm effective) [estimate], per-pixel light collection and the RS/GS difference are larger structural differences than tone or colour. They show up in noise at short exposures, which is what a GS machine-vision camera uses to freeze motion.
- [estimate] For geometric tasks (fiducial pose, VIO), expect the cross-camera gap to be dominated by (1) RS geometry under motion, (2) motion blur, i.e. the exposure time the phone's auto-exposure chooses, (3) lens distortion and calibration quality, and (4) noise/SNR. Colour→mono and tone curve matter least. Confidence: moderate; based on the RS-VIO result plus optics, not on a direct ablation.

### Gaps
- No controlled benchmark found that compares mono vs Bayer-colour (same optics, same scene) for ORB/SIFT/SuperPoint repeatability or VO drift.
- Exact ATE/drift numbers from Schubert et al. 2019 (GS vs RS with and without RS modelling) not extracted.
- No published study found that isolates "phone camera vs machine-vision camera" for AprilTag pose accuracy under motion.

---

## 3. Methods: physics-based camera augmentation, learned image translation (CycleGAN-style), feature-level DA, small labelled target sets — gains and costs

### Takeaway
On the one controlled head-to-head found, **physics-based, learned-parameter sensor-effect augmentation beat CycleGAN/UNIT/MUNIT translation**, and the GAN translators mostly *hurt* detection AP. GAN translation has documented failure modes: hallucinated or removed content, and steganographic hiding of information. These make it risky wherever geometry or photometry must be preserved. The strongest and most consistent evidence is for **fine-tuning on real target-domain data** on top of synthetic or augmented pretraining.

### Cited Findings
- **Physics-based learned sensor augmentation vs GAN translation** (Faster R-CNN, car AP50, train GTASim10k):

  | Method | KITTI AP (Δ) | Cityscapes AP (Δ) |
  |---|---|---|
  | Baseline | 51.01 | 30.13 |
  | CycleGAN | 48.75 (−2.25) | 29.30 (−0.83) |
  | UNIT | 51.21 (+0.21) | 28.05 (−2.08) |
  | MUNIT | 45.50 (−5.51) | 26.20 (−3.93) |
  | Randomized sensor effects | 48.94 (−2.07) | 34.89 (+4.76) |
  | Learned sensor effects | 52.67 (+1.66) | 35.48 (+5.35) |

  Effects modelled: chromatic aberration, Gaussian blur, exposure, Poisson-Gaussian noise, LAB colour-balance shift. The learned method needed fewer augmented images than randomization. **The blur parameter collapsed toward zero, so Gaussian blur did not capture real blur; the authors name motion blur as future work.** No comparison against real-target-data training was made. [measured] — [Carlson et al., RA-L 2019, arXiv 1809.06256](https://ar5iv.labs.arxiv.org/html/1809.06256)
- Gains from sensor-effect augmentation are modest and inconsistent across target cameras: randomized effects *hurt* on KITTI (−2.07) but helped on Cityscapes (+4.76). [measured] — [same](https://ar5iv.labs.arxiv.org/html/1809.06256)
- **GAN translation risks:** distribution-matching losses (CycleGAN especially) add or remove features to match target-domain statistics. In a medical test, the fraction of translated images classified as containing tumours rose with the tumour prevalence in the target set. A plain L1 (paired) loss was least affected. [measured] — [Cohen, Luck & Honari, MICCAI 2018, arXiv 1805.08841](https://arxiv.org/pdf/1805.08841)
- CycleGAN models can covertly encode unmatched information in low-amplitude patterns to satisfy cycle consistency (steganography), and can hallucinate classes absent from the source. [measured] — [StegoGAN, CVPR 2024](https://openaccess.thecvf.com/content/CVPR2024/papers/Wu_StegoGAN_Leveraging_Steganography_for_Non-Bijective_Image-to-Image_Translation_CVPR_2024_paper.pdf)
- CycleGAN's cycle loss does not prevent geometric inconsistencies when object sizes differ between domains; an extra mask loss was needed (2026 preprint). [measured, preprint] — [DRHeC, arXiv 2609.36779](https://arxiv.org/pdf/2609.36779)
- Structure-preserving variants add losses (normal consistency, feature/perceptual loss) to CycleGAN to keep geometry and layout. This is evidence that vanilla CycleGAN does not preserve fine geometry. [measured] — [arXiv 2602.21740](https://arxiv.org/pdf/2602.21740); [Cruz et al., PMLR v155](https://proceedings.mlr.press/v155/cruz21a/cruz21a.pdf)
- Appearance transfer has helped feature-based metric localisation when geometric verification (RANSAC) follows, and combining real-to-real with synthetic-to-real correspondences was more robust. [measured] — [Porav et al., arXiv 1803.03341 (ICRA 2018)](https://arxiv.org/pdf/1803.03341)
- **Feature-level adversarial adaptation** for localisation reportedly matched or beat models trained on real data. [measured, authors' claim] — [arXiv 2011.04122](https://arxiv.org/pdf/2011.04122)
- **Synthetic + real fine-tuning:** domain-randomized synthetic pretraining followed by fine-tuning on real KITTI beat real-only training. Secondary summary figures: about 98.5 AP vs 96.4 real-only (small margin, not verified against the paper). Freezing early layers was found harmful. [measured] — [Tremblay et al., CVPRW 2018, arXiv 1804.06516](https://arxiv.org/abs/1804.06516); [CVF PDF](https://openaccess.thecvf.com/content_cvpr_2018_workshops/papers/w14/Tremblay_Training_Deep_Networks_CVPR_2018_paper.pdf)
- A review of mixing real and synthetic data notes that SYNTHIA and GTA5 synthetic sets were always mixed with real data in their papers to get an improvement. [measured/review] — [arXiv 2007.08781](https://arxiv.org/pdf/2007.08781)
- Feature-level UDA can recover a large part of a cross-camera detection gap (28.8 → 43.9 vs oracle 55.8), but still leaves about 12 AP. [measured] — [arXiv 1910.11319](https://arxiv.org/pdf/1910.11319)
- CyCADA (Hoffman et al., ICML 2018) combines pixel-level (CycleGAN) and feature-level adaptation with a semantic-consistency loss, added specifically to stop translation from changing content. It is the canonical "pixel + feature" DA reference. [background] — [arXiv 1711.03213](https://arxiv.org/abs/1711.03213)

### Inferences
- [derivable] For non-learned geometric pipelines (AprilTag detector, ORB/KLT tracking, VIO), "domain adaptation" in the ML sense does not apply. The levers are (a) making the input physically closer (exposure, blur, noise, RS) or (b) making the algorithm robust or aware (RS-aware VIO, detector parameter tuning). Schubert 2019 shows option (b) works for RS. Appearance emulation can only address photometric factors.
- [derivable] An emulation pipeline built from *differentiable/physical parameters* (gain, exposure, noise model, PSF, colour→mono spectral weighting) is auditable and cannot hallucinate structure. A CycleGAN-style translator can, per Cohen 2018 and StegoGAN 2024. For any task where pixel geometry feeds pose (fiducials, VIO), learned unpaired translation is a liability unless constrained by paired data and an L1/structure loss.
- [estimate] Expected benefit of physics-based appearance emulation for a learned downstream model: low single-digit AP points, with occasional negative transfer (Carlson: −2 to +5 AP). Fine-tuning on even a modest real target set typically gives larger and more reliable gains. Range: emulation −2…+5 AP; real-target fine-tune +5…+20 AP over source-only, depending on gap size. Moderate confidence, extrapolated from driving benchmarks.

### Gaps
- No head-to-head found of "phone→machine-vision emulation" vs "fine-tune on small real target set" for the same task.
- No quantitative scaling curve found (AP vs number of labelled target images) for cross-camera adaptation specifically. Few-shot/semi-supervised DA literature exists but was not retrieved this session.
- No study found that measures AprilTag/feature repeatability on CycleGAN-translated images vs real target images.

---

## 4. Global-shutter monochrome machine-vision datasets usable as target-domain references

### Takeaway
Several well-established VI datasets use monochrome global-shutter machine-vision cameras close in class to the OV9281 (about 0.4–1 MP mono GS at 20 Hz+). TUM RS-VIO is uniquely useful because it pairs GS and RS frames. I found no public VI dataset recorded specifically with an OV9281.

### Cited Findings
- **TUM VI** (Schubert et al., IROS 2018): 2× IDS uEye UI-3241LE-M-GL **monochrome global shutter**, 20 Hz, 200 Hz IMU. [measured] — [TUM-VIE/related listing via search](https://ar5iv.labs.arxiv.org/html/2108.07329); [TUM VI arXiv 1804.06120](https://arxiv.org/pdf/1804.06120)
- **TUM RS-VIO** (IROS 2019): time-synchronized GS and RS images, IMU, mocap ground truth, 10 sequences of 30–57 m, EuRoC/DSO format. [measured] — [dataset page](https://cvg.cit.tum.de/data/datasets/rolling-shutter-dataset)
- **EuRoC MAV** (Burri et al., IJRR 2016): stereo MT9V034 **monochrome global shutter** WVGA at 20 Hz, ADIS16448 IMU at 200 Hz, Vicon/Leica ground truth. [background] — [EuRoC page](https://projects.asl.ethz.ch/datasets/doku.php?id=kmavvisualinertialdatasets)
- The UZH Event-Camera Dataset provides global-shutter intensity frames with IMU and mocap ground truth. [measured] — [arXiv 1610.08336](https://arxiv.org/pdf/1610.08336v1)
- The Monado SLAM dataset (2025) includes a comparison table of VI datasets by global-shutter, mono and hardware-sync properties, a useful index for picking target references. [measured] — [arXiv 2508.00088](https://arxiv.org/html/2508.00088v1)
- An open hardware VIO module uses an OV9281 GS camera with a BMI088 IMU; recordings were not confirmed to be public. [measured] — [aras_vio_end_effector](https://github.com/Rooholla-KhorramBakht/aras_vio_end_effector)
- OV9281 sensor spec: 1280×800, 3 µm, mono GS, 120 fps. [measured] — [Arducam datasheet](https://cdn.arducam.com/downloads/modules/OV9281/OV9281_MIPI_Camera_Module_Standalone_DS.pdf)

### Inferences
- [derivable] EuRoC (MT9V034, 6 µm, 752×480) and TUM VI (IDS 3241, about 5.3 µm, 1024×1024) are similar to the OV9281 in shutter and colour type, but differ in resolution, pixel size and optics. They are good references for "mono GS appearance and noise statistics" but not pixel-exact OV9281 references. An OV9281 target set would still need to be captured for final validation.
- [derivable] TUM RS-VIO is the best public proxy for measuring how much of a GS→RS VIO gap remains after any emulation or RS-correction step, before building a custom rig.

### Gaps
- No public OV9281-specific dataset (VI or fiducial) was found.
- Not verified: OpenLORIS, Hilti SLAM, 4Seasons, UZH-FPV camera specs (some use mono GS sensors); these were not checked this session.

---

## 5. Bottom line: when does appearance emulation help, and when are task adaptation or real target data clearly better?

### Takeaway
Pixel-level appearance emulation (tone, noise, colour→mono, blur) is worth building only as a **cheap, physically parameterized augmentation or preprocessing layer**. The evidence says it yields small, sometimes negative gains for learned models, and it cannot fix the dominant geometric differences (rolling shutter, lens, resolution). For geometric pipelines, RS-aware algorithms and matched exposure settings matter more. For learned models, fine-tuning on even a small set of real target-camera images is the most reliable lever. Learned unpaired translation (CycleGAN-style) is the riskiest option for geometry- and photometry-sensitive tasks.

### Cited Findings
- Physics-based sensor-effect augmentation: +1.7 to +5.4 AP with learned parameters; randomized parameters gave −2.1 to +4.8. GAN translators (CycleGAN/UNIT/MUNIT) gave −5.5 to +0.2 AP on the same task. [measured] — [Carlson et al., RA-L 2019](https://ar5iv.labs.arxiv.org/html/1809.06256)
- GAN translation can hallucinate or remove content to match target statistics and hide information steganographically. [measured] — [Cohen et al. MICCAI 2018](https://arxiv.org/pdf/1805.08841); [StegoGAN CVPR 2024](https://openaccess.thecvf.com/content/CVPR2024/papers/Wu_StegoGAN_Leveraging_Steganography_for_Non-Bijective_Image-to-Image_Translation_CVPR_2024_paper.pdf)
- RS-aware modelling brings RS VIO close to GS accuracy; ignoring RS causes significant drift. A *task/algorithm-level* fix works where appearance emulation cannot. [measured] — [Schubert et al. IROS 2019](https://arxiv.org/pdf/1911.01015)
- Synthetic pretraining plus real fine-tuning beats real-only, and synthetic data alone generally needs real data mixed in. [measured] — [Tremblay et al. CVPRW 2018](https://arxiv.org/abs/1804.06516); [review arXiv 2007.08781](https://arxiv.org/pdf/2007.08781)
- Feature-level UDA closes about 55% of a cross-camera AP gap in one benchmark (28.8→43.9 vs oracle 55.8). [measured; percentage derivable] — [arXiv 1910.11319](https://arxiv.org/pdf/1910.11319)
- An ISP tuned for human viewing can discard task-relevant information. Feeding the model data closer to the sensor (RAW/linear), rather than emulating another camera's processed look, improved accuracy. [measured] — [Dirty Pixels, ACM TOG 2021](https://light.princeton.edu/dirty-pixels)

### Inferences
- [derivable] **Emulation helps when** (a) the downstream model is learned and the target-camera data is scarce or unlabelled, (b) the differences are photometric (noise level, gain, tone curve, colour→mono spectral weighting, exposure), and (c) parameters are physical or fitted to paired data, not adversarially learned. Typical gain is small (low single-digit AP).
- [derivable] **Emulation cannot help, and task-level fixes win, when** the gap is geometric or temporal: rolling-shutter skew, motion blur set by exposure time, lens distortion/PSF, resolution and pixel size. These need either a different capture setup (short exposure, high frame rate, RS-aware estimation) or the real target camera.
- [estimate] **Collecting real target data wins clearly when** a few hundred to a few thousand labelled or paired target frames can be captured in days. The OV9281 is a cheap (~tens of USD) module [estimate], so the cost of real target data is low relative to the engineering effort of a high-fidelity emulator and its validation. Confidence: moderate-high.
- [derivable] Decision rule: build only a thin, physically parameterized photometric emulation (exposure/gain, noise, colour→mono, optional blur kernel fitted from paired captures). Validate it with the paired-capture protocol in Section 1 against real OV9281 frames. Treat RS and motion separately via RS-aware algorithms or by restricting motion. Do not invest in learned unpaired translation for geometric tasks.
- [estimate] An honest expected outcome: for fiducial detection and static or slow-motion feature tracking, a phone with matched exposure, mono conversion and resolution scaling may come within a few percent of OV9281 detection rate and pose error. Under fast motion the RS gap will remain large unless the phone pipeline is made RS-aware. Range of uncertainty: wide; must be measured.

### Gaps
- No direct published evidence on phone-camera → mono-GS-machine-vision emulation for any task; all conclusions are extrapolated from sim-to-real and cross-dataset driving work plus RS-VIO results.
- Few-shot target fine-tuning scaling curves for cross-camera shift were not retrieved.
- Several sources are 2018–2021 (Carlson 2019, Cohen 2018, Tremblay 2018). They are still the canonical references, but newer diffusion-based translation methods (2023–2026) were not evaluated here. Flag as possibly outdated for the "learned translation" option specifically, though the hallucination risk argument still applies (StegoGAN 2024).
