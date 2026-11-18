"""Emulate the OV9281 (Arducam B0332) from a ProtoCam RAW sequence (objective P3).

Offline counterpart of the phone's GPU emulation stage, but from linear RAW
instead of ISP output, so no tone curve has to be undone. Per frame:

  1. RAW -> linear mono, in 2x2 quad space (no demosaic): each quad's four
     CFA samples are black-subtracted, normalized to the white level and mixed
     with the profile's monoWeightR/G/B (normalized to sum 1; G split evenly
     between Gr and Gb). A 4096x3072 RAW gives a 2048x1536 mono image. No
     white balance: a mono sensor sees the raw channel response, not a
     colour-corrected one.
  2. Geometry: every output pixel -> OV9281 distortion inverted (profile k1,
     k2, p1, p2, principal point, horizontal FOV; same model as the app's
     CameraModel.target) -> ray -> the phone lens (header lensIntrinsics and
     lensDistortion when present, else a pinhole from focal length and sensor
     size) -> quad position, sampled bilinearly. Outside the phone's view is
     black; the covered fraction is reported.
  3. Optics: the phone's lens shading is divided out when lens_shading.csv is
     present (channel-weighted, exact for grey scenes), then the OV9281
     vignetting (cornerIllumination, quadratic in radius) and PSF (Gaussian,
     psfSigmaCentre) are applied.
  4. Exposure: AE scales the frame so the 8-bit mean lands on aeTarget
     (locked on the first frame by default, like a settled AE; --ae track
     follows the scene; --gain fixes it).
  5. Sensor (--noise): electrons via conversionGain and analogGain; shot
     noise, PRNU and DSNU fixed patterns (seeded), dark current over
     exposureTime, read noise; clipped and quantized to 10 bits.
  6. Output: gamma 1/gamma to 8 bits, unsharp mask (sharpen), written as one
     Y4M mono video (ffmpeg: ffmpeg -i emulated.y4m -c:v libx264 out.mp4) and
     optional 8-bit PGMs. emulate.txt records every value used.

All profile values are the uncalibrated OV9281 profile (documented, physics-
derived or estimated, see EmulationProfile.kt) until a real module is
measured. Not modelled yet: the phone's rolling shutter (its per-frame skew
is in frames.csv), spectral NIR response beyond the RGB weights, MJPEG
compression.

Usage:
  python tools/raw-emulate.py SEQ_DIR [OUT_DIR] [--profile FILE] [--set k=v,k=v]
         [--max-frames N] [--ae lock|track] [--gain K] [--noise] [--seed N]
         [--pgm] [--no-video]
  python tools/raw-emulate.py --self-test

numpy makes this seconds per frame; pure Python works but takes about a
minute per full frame.
"""

import argparse
import math
import os
import random
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rawseq  # noqa: E402
from rawseq import np  # noqa: E402

# BEGIN OV9281_B0332 (mirror of EmulationProfiles.OV9281_B0332; EmulationProfileSyncTest checks it)
PROFILE_VERSION = 1
DEFAULT_PROFILE = {
    "outputWidth": 1280.0,
    "outputHeight": 720.0,
    "cropOffsetRows": 8.0,
    "frameRate": 100.0,
    "horizontalFov": 70.0,
    "principalX": 640.0,
    "principalY": 400.0,
    "k1": -0.10,
    "k2": 0.0,
    "p1": 0.0,
    "p2": 0.0,
    "fNumber": 2.8,
    "cornerIllumination": 0.60,
    "psfSigmaCentre": 0.6,
    "psfSigmaCorner": 1.0,
    "monoWeightR": 0.33,
    "monoWeightG": 0.37,
    "monoWeightB": 0.30,
    "nirQeRatio940to850": 0.45,
    "nirQe850": 0.35,
    "gamma": 2.2,
    "sharpen": 0.5,
    "aeTarget": 119.0,
    "exposureTime": 10.0,
    "analogGain": 1.0,
    "fullWell": 6300.0,
    "readNoise": 2.5,
    "conversionGain": 6.5,
    "blackLevel": 64.0,
    "prnu": 0.01,
    "dsnu": 3.5,
    "darkCurrent": 10.0,
    "jpegQuality": 85.0,
}
# END OV9281_B0332

UNDISTORT_ITERATIONS = 20  # as CameraModel.undistort
SENSOR_ROWS = 800  # the outputHeight range maximum in EmulationProfiles.OV9281_B0332


# ----------------------------------------------------------------- profile

def load_profile(profile_file=None, settings=None):
    """Built-in values, then a properties file (key=value, # comments), then --set: later wins."""
    values = dict(DEFAULT_PROFILE)
    by_lower = {k.lower(): k for k in values}
    problems = []

    def apply(entries, origin):
        for entry in entries:
            entry = entry.split("#", 1)[0].strip()
            if not entry:
                continue
            if "=" not in entry:
                problems.append("%s: %r is not key=value" % (origin, entry))
                continue
            key, raw = (s.strip() for s in entry.split("=", 1))
            name = by_lower.get(key.lower())
            try:
                number = float(raw)
            except ValueError:
                number = None
            if name is None:
                problems.append("%s: unknown parameter %r" % (origin, key))
            elif number is None or not math.isfinite(number):
                problems.append("%s: %s=%r is not a number" % (origin, key, raw))
            else:
                values[name] = number

    if profile_file:
        with open(profile_file, encoding="utf-8") as f:
            apply(f.read().splitlines(), "file")
    if settings:
        apply(settings.split(","), "set")
    # As EmulationProfiles.resolve: the output is a crop of the sensor's 800 rows.
    if values["cropOffsetRows"] + values["outputHeight"] > SENSOR_ROWS:
        problems.append("cropOffsetRows %g + outputHeight %g runs past the sensor's %d rows" % (
            values["cropOffsetRows"], values["outputHeight"], SENSOR_ROWS))
    return values, problems


# ---------------------------------------------------------------- geometry

def target_model(p, width, height):
    """Mirrors CameraModel.target: square pixels from the horizontal FOV; principal point in
    profile-output pixels (principalY in the full array, less the crop), scaled with the width."""
    fx = width / 2.0 / math.tan(math.radians(p["horizontalFov"]) / 2.0)
    scale = width / p["outputWidth"]
    return {
        "fx": fx, "fy": fx,
        "cx": p["principalX"] * scale,
        "cy": (p["principalY"] - p["cropOffsetRows"]) * scale,
        "k1": p["k1"], "k2": p["k2"], "k3": 0.0, "p1": p["p1"], "p2": p["p2"],
    }


def source_model(header, raw_width, raw_height):
    """The phone camera in quad coordinates (quad (i, j) centred on raw pixel (2i+1, 2j+1))."""
    intrinsics = rawseq.numbers(header.get("lensIntrinsics"))
    distortion = rawseq.numbers(header.get("lensDistortion"))
    pre = rawseq.numbers(header.get("preCorrectionActiveArray"))  # left top right bottom
    pre_width = (pre[2] - pre[0]) if len(pre) == 4 and pre[2] > pre[0] else raw_width
    scale = raw_width / pre_width
    if len(intrinsics) >= 4 and intrinsics[0] > 0 and intrinsics[1] > 0:
        fx, fy, cx, cy = (v * scale for v in intrinsics[:4])
        origin = "lensIntrinsics"
    else:
        focal = rawseq.numbers(header.get("focalLengthsMm"))
        physical = rawseq.numbers(header.get("sensorPhysicalSizeMm"))
        array = rawseq.numbers(header.get("pixelArray"))
        if not focal or len(physical) < 2 or len(array) < 2:
            raise ValueError("header has neither lensIntrinsics nor focal length + sensor size")
        pitch = physical[0] / array[0] * (array[0] / raw_width)
        fx = fy = focal[0] / pitch
        cx, cy = raw_width / 2.0, raw_height / 2.0
        origin = "pinhole(focal %.3f mm, pitch %.3f um)" % (focal[0], pitch * 1000)
    k = distortion if len(distortion) >= 5 and any(abs(v) > 0 for v in distortion[:5]) else [0.0] * 5
    return {
        "fx": fx / 2.0, "fy": fy / 2.0, "cx": cx / 2.0 - 0.5, "cy": cy / 2.0 - 0.5,
        "k1": k[0], "k2": k[1], "k3": k[2], "p1": k[3], "p2": k[4],
        "origin": origin + (", lensDistortion" if any(k) else ", no distortion"),
    }


def distort(x, y, m):
    """Brown-Conrady (Android's LENS_DISTORTION model; k3 = 0 is the app's CameraModel)."""
    r2 = x * x + y * y
    radial = 1.0 + m["k1"] * r2 + m["k2"] * r2 * r2 + m["k3"] * r2 * r2 * r2
    return (x * radial + 2.0 * m["p1"] * x * y + m["p2"] * (r2 + 2.0 * x * x),
            y * radial + m["p1"] * (r2 + 2.0 * y * y) + 2.0 * m["p2"] * x * y)


def undistort(xd, yd, m):
    x, y = xd, yd
    for _ in range(UNDISTORT_ITERATIONS):
        dx, dy = distort(x, y, m)
        x += xd - dx
        y += yd - dy
    return x, y


def source_position(u, v, target, source):
    """Output pixel centre (u, v) -> quad-space position in the phone image."""
    x, y = undistort((u - target["cx"]) / target["fx"], (v - target["cy"]) / target["fy"], target)
    sx, sy = distort(x, y, source)
    return sx * source["fx"] + source["cx"], sy * source["fy"] + source["cy"]


def build_map(target, source, width, height, quad_width, quad_height):
    """Per output pixel: (quad x, quad y) or None outside. Pure lists; numpy reuses them."""
    positions = []
    covered = 0
    for j in range(height):
        for i in range(width):
            qx, qy = source_position(i + 0.5, j + 0.5, target, source)
            if 0.0 <= qx <= quad_width - 1 and 0.0 <= qy <= quad_height - 1:
                positions.append((qx, qy))
                covered += 1
            else:
                positions.append(None)
    return positions, covered / float(width * height)


# ---------------------------------------------------------- photometrics

def channel_weights(p):
    """Normalized mono weights per channel R, Gr, Gb, B (as PhotometricSettings)."""
    r, g, b = p["monoWeightR"], p["monoWeightG"], p["monoWeightB"]
    total = r + g + b
    if total <= 0:
        r, g, b, total = 0.2126, 0.7152, 0.0722, 1.0
    return [r / total, g / total / 2.0, g / total / 2.0, b / total]


def quad_mono(data, fmt, width, height, stride, layout, black, white, weights):
    """Linear mono per 2x2 quad: sum over CFA positions of weight * (v - black) / (white - black)."""
    coef = [weights[layout[pos]] / max(1.0, white - black[pos]) for pos in range(4)]
    offset = sum(coef[pos] * black[pos] for pos in range(4))
    quad_width, quad_height = width // 2, height // 2
    rows = rawseq.mosaic_rows(data, fmt, width, height, stride)
    if np is not None:
        out = np.empty((quad_height, quad_width), dtype=np.float32)
        for qy in range(quad_height):
            top = np.asarray(next(rows), dtype=np.float32)
            bottom = np.asarray(next(rows), dtype=np.float32)
            out[qy] = (coef[0] * top[0::2][:quad_width] + coef[1] * top[1::2][:quad_width] +
                       coef[2] * bottom[0::2][:quad_width] + coef[3] * bottom[1::2][:quad_width] - offset)
        return out
    c0, c1, c2, c3 = coef
    out = []
    for _ in range(quad_height):
        top, bottom = next(rows), next(rows)
        out.append([c0 * top[2 * q] + c1 * top[2 * q + 1] + c2 * bottom[2 * q] + c3 * bottom[2 * q + 1] - offset
                    for q in range(quad_width)])
    return out


def shading_gain(shading, weights, layout, qx, qy, quad_width, quad_height):
    """Channel-weighted phone lens-shading gain at a quad position (map spans the frame)."""
    columns, rows, gains = shading
    gx = qx / max(1.0, quad_width - 1) * (columns - 1)
    gy = qy / max(1.0, quad_height - 1) * (rows - 1)
    x0, y0 = min(int(gx), columns - 2) if columns > 1 else 0, min(int(gy), rows - 2) if rows > 1 else 0
    ax, ay = gx - x0, gy - y0
    total = 0.0
    # Android's map channels are R, Geven, Godd, B; weights are R, Gr, Gb, B.
    for channel, weight in enumerate(weights):
        g = gains[channel]
        x1, y1 = min(x0 + 1, columns - 1), min(y0 + 1, rows - 1)
        value = ((g[y0][x0] * (1 - ax) + g[y0][x1] * ax) * (1 - ay) +
                 (g[y1][x0] * (1 - ax) + g[y1][x1] * ax) * ay)
        total += weight * value
    return total


def pixel_gains(positions, width, height, target, p, shading, weights, layout, quad_width, quad_height):
    """Fixed per-pixel multiplier: phone shading divided out (if known) times OV9281 vignetting."""
    corner = p["cornerIllumination"]
    far = max(math.hypot(x - target["cx"], y - target["cy"])
              for x, y in ((0, 0), (width, 0), (0, height), (width, height)))
    gains = []
    for j in range(height):
        for i in range(width):
            r = math.hypot(i + 0.5 - target["cx"], j + 0.5 - target["cy"]) / far
            gain = 1.0 - (1.0 - corner) * r * r
            position = positions[j * width + i]
            if shading is not None and position is not None:
                gain *= shading_gain(shading, weights, layout, position[0], position[1], quad_width, quad_height)
            gains.append(gain)
    return gains


def gaussian_taps(sigma):
    if sigma < 0.3:
        return [1.0]
    radius = int(math.ceil(3 * sigma))
    taps = [math.exp(-(k * k) / (2 * sigma * sigma)) for k in range(-radius, radius + 1)]
    total = sum(taps)
    return [t / total for t in taps]


def blur(image, width, height, taps):
    """Separable convolution, edges clamped. image: flat list or 2D numpy array."""
    if len(taps) == 1:
        return image
    radius = len(taps) // 2
    if np is not None:
        padded = np.pad(image, ((0, 0), (radius, radius)), mode="edge")
        rows = sum(t * padded[:, k:k + width] for k, t in enumerate(taps))
        padded = np.pad(rows, ((radius, radius), (0, 0)), mode="edge")
        return sum(t * padded[k:k + height, :] for k, t in enumerate(taps))
    horizontal = [0.0] * (width * height)
    for j in range(height):
        base = j * width
        row = image[base:base + width]
        for i in range(width):
            acc = 0.0
            for k, t in enumerate(taps):
                x = min(max(i + k - radius, 0), width - 1)
                acc += t * row[x]
            horizontal[base + i] = acc
    out = [0.0] * (width * height)
    for j in range(height):
        for i in range(width):
            acc = 0.0
            for k, t in enumerate(taps):
                y = min(max(j + k - radius, 0), height - 1)
                acc += t * horizontal[y * width + i]
            out[j * width + i] = acc
    return out


class Emulator:
    def __init__(self, seq_dir, p, width=None, height=None, noise=False, seed=1, ae="lock", gain=None):
        self.seq_dir = seq_dir
        self.p = p
        self.header = rawseq.read_header(seq_dir)
        self.rows = rawseq.read_frames(seq_dir)
        if not self.rows:
            raise ValueError("sequence has no kept frames")
        self.fmt = self.header.get("format", "RAW10")
        self.white = float(self.header.get("whiteLevel") or 1023)
        first = self.rows[0]
        self.raw_width, self.raw_height = int(first["width"]), int(first["height"])
        self.quad_width, self.quad_height = self.raw_width // 2, self.raw_height // 2
        self.width = int(width or p["outputWidth"])
        self.height = int(height or p["outputHeight"])
        self.layout = rawseq.CFA_LAYOUTS.get(int(float(self.header.get("cfaArrangement") or 0)))
        if self.layout is None:
            raise ValueError("cfaArrangement %s is not a Bayer layout" % self.header.get("cfaArrangement"))
        self.weights = channel_weights(p)
        self.target = target_model(p, self.width, self.height)
        self.source = source_model(self.header, self.raw_width, self.raw_height)
        self.positions, self.coverage = build_map(self.target, self.source, self.width, self.height,
                                                  self.quad_width, self.quad_height)
        self.shading = rawseq.read_lens_shading(seq_dir)
        self.gains = pixel_gains(self.positions, self.width, self.height, self.target, p, self.shading,
                                 self.weights, self.layout, self.quad_width, self.quad_height)
        self.taps = gaussian_taps(p["psfSigmaCentre"])
        self.noise = noise
        self.seed = seed
        self.ae = ae
        self.fixed_gain = gain
        self.exposure_gain = gain
        self.dn_max = 1023.0 - p["blackLevel"]
        self.gain_history = []
        if np is not None:
            self._prepare_numpy()
        if noise:
            self._prepare_patterns()

    def _prepare_numpy(self):
        count = self.width * self.height
        qx = np.zeros(count, dtype=np.float32)
        qy = np.zeros(count, dtype=np.float32)
        inside = np.zeros(count, dtype=bool)
        for index, position in enumerate(self.positions):
            if position is not None:
                qx[index], qy[index] = position
                inside[index] = True
        x0 = np.minimum(np.floor(qx).astype(np.int64), self.quad_width - 2)
        y0 = np.minimum(np.floor(qy).astype(np.int64), self.quad_height - 2)
        self.np_map = (x0, y0, (qx - x0).astype(np.float32), (qy - y0).astype(np.float32), inside)
        self.np_gains = np.asarray(self.gains, dtype=np.float32).reshape(self.height, self.width)

    def _prepare_patterns(self):
        count = self.width * self.height
        if np is not None:
            rng = np.random.default_rng(self.seed)
            self.prnu_pattern = rng.standard_normal(count).astype(np.float32).reshape(self.height, self.width)
            self.dsnu_pattern = rng.standard_normal(count).astype(np.float32).reshape(self.height, self.width)
            self.rng = rng
        else:
            fixed = random.Random(self.seed)
            self.prnu_pattern = [fixed.gauss(0.0, 1.0) for _ in range(count)]
            self.dsnu_pattern = [fixed.gauss(0.0, 1.0) for _ in range(count)]
            self.rng = random.Random(self.seed + 1)

    def remap(self, mono):
        """Bilinear sample of the quad image at every output pixel, times the fixed gains."""
        if np is not None:
            x0, y0, ax, ay, inside = self.np_map
            flat = mono
            v = ((flat[y0, x0] * (1 - ax) + flat[y0, x0 + 1] * ax) * (1 - ay) +
                 (flat[y0 + 1, x0] * (1 - ax) + flat[y0 + 1, x0 + 1] * ax) * ay)
            v = np.where(inside, v, 0.0).reshape(self.height, self.width)
            return (v * self.np_gains).astype(np.float32)
        out = []
        quad_width, quad_height = self.quad_width, self.quad_height
        for position, gain in zip(self.positions, self.gains):
            if position is None:
                out.append(0.0)
                continue
            qx, qy = position
            x0 = min(int(qx), quad_width - 2)
            y0 = min(int(qy), quad_height - 2)
            ax, ay = qx - x0, qy - y0
            top, bottom = mono[y0], mono[y0 + 1]
            value = ((top[x0] * (1 - ax) + top[x0 + 1] * ax) * (1 - ay) +
                     (bottom[x0] * (1 - ax) + bottom[x0 + 1] * ax) * ay)
            out.append(value * gain)
        return out

    def _ae_gain(self, linear):
        """Gain putting the 8-bit mean on aeTarget (approximated through the mean of linear values)."""
        if np is not None:
            mean = float(np.mean(np.clip(linear, 0.0, None)))
        else:
            mean = sum(max(0.0, v) for v in linear) / len(linear)
        goal = (self.p["aeTarget"] / 255.0) ** self.p["gamma"]
        return min(1e3, max(1e-3, goal / mean)) if mean > 0 else 1.0

    def emulate(self, row):
        data = rawseq.read_frame_bytes(self.seq_dir, row)
        black = rawseq.black_levels(self.header, row)
        mono = quad_mono(data, self.fmt, self.raw_width, self.raw_height, int(row["rowStride"]),
                         self.layout, black, self.white, self.weights)
        linear = blur(self.remap(mono), self.width, self.height, self.taps)
        if self.fixed_gain is None:
            measured = self._ae_gain(linear)
            if self.exposure_gain is None:
                self.exposure_gain = measured
            elif self.ae == "track":
                # Exponential approach in log space, like an AE loop settling over a few frames.
                self.exposure_gain = math.exp(0.8 * math.log(self.exposure_gain) + 0.2 * math.log(measured))
        self.gain_history.append(self.exposure_gain)
        return self._sensor_and_output(linear, self.exposure_gain)

    def _sensor_and_output(self, linear, k):
        p = self.p
        black, dn_max, gamma = p["blackLevel"], self.dn_max, p["gamma"]
        to_electrons = p["conversionGain"] / p["analogGain"]  # e- per DN10
        dark = p["darkCurrent"] * p["exposureTime"] / 1000.0
        sharpen = p["sharpen"]
        if np is not None:
            dn = np.clip(linear * k, 0.0, None) * dn_max
            if self.noise:
                electrons = np.minimum(dn * to_electrons, p["fullWell"]) * (1.0 + p["prnu"] * self.prnu_pattern)
                electrons = electrons + dark + p["dsnu"] * self.dsnu_pattern
                electrons = electrons + self.rng.standard_normal(electrons.shape) * np.sqrt(np.clip(electrons, 0, None))
                electrons = electrons + self.rng.standard_normal(electrons.shape) * p["readNoise"]
                dn = electrons / to_electrons
            dn10 = np.floor(np.clip(dn + black, 0.0, 1023.0) + 0.5)
            level = np.clip((dn10 - black) / dn_max, 0.0, 1.0)
            y = 255.0 * level ** (1.0 / gamma)
            if sharpen > 0:
                y = y + sharpen * (y - blur(y, self.width, self.height, [0.25, 0.5, 0.25]))
            return np.floor(np.clip(y, 0.0, 255.0) + 0.5).astype(np.uint8).tobytes()
        values = []
        for index, v in enumerate(linear):
            dn = max(0.0, v * k) * dn_max
            if self.noise:
                electrons = min(dn * to_electrons, p["fullWell"]) * (1.0 + p["prnu"] * self.prnu_pattern[index])
                electrons += dark + p["dsnu"] * self.dsnu_pattern[index]
                electrons += self.rng.gauss(0.0, 1.0) * math.sqrt(max(0.0, electrons))
                electrons += self.rng.gauss(0.0, 1.0) * p["readNoise"]
                dn = electrons / to_electrons
            dn10 = math.floor(min(1023.0, max(0.0, dn + black)) + 0.5)
            level = min(1.0, max(0.0, (dn10 - black) / dn_max))
            values.append(255.0 * level ** (1.0 / gamma))
        if sharpen > 0:
            smooth = blur(values, self.width, self.height, [0.25, 0.5, 0.25])
            values = [y + sharpen * (y - s) for y, s in zip(values, smooth)]
        return bytes(int(math.floor(min(255.0, max(0.0, y)) + 0.5)) for y in values)

    def frame_rate(self):
        """(numerator, denominator) from the median sensor interval, else the profile rate."""
        stamps = sorted(int(r["timestampNs"]) for r in self.rows)
        deltas = sorted(b - a for a, b in zip(stamps, stamps[1:]) if b > a)
        fps = 1e9 / deltas[len(deltas) // 2] if deltas else self.p["frameRate"]
        milli = int(round(fps * 1000))
        return (milli // 1000, 1) if milli % 1000 == 0 else (milli, 1000)

    def describe(self):
        skews = [int(r["rollingShutterSkewNs"]) for r in self.rows if (r.get("rollingShutterSkewNs") or "").isdigit()]
        lines = [
            "sequence=%s format=%s raw=%dx%d quads=%dx%d frames=%d" % (
                self.seq_dir, self.fmt, self.raw_width, self.raw_height, self.quad_width, self.quad_height, len(self.rows)),
            "output=%dx%d frameRate=%d/%d" % ((self.width, self.height) + self.frame_rate()),
            "target fx=%.2f cx=%.2f cy=%.2f k1=%.4f k2=%.4f p1=%.4f p2=%.4f" % tuple(
                self.target[k] for k in ("fx", "cx", "cy", "k1", "k2", "p1", "p2")),
            "source(quads) fx=%.2f fy=%.2f cx=%.2f cy=%.2f k=[%.4f %.4f %.4f %.4f %.4f] from %s" % tuple(
                [self.source[k] for k in ("fx", "fy", "cx", "cy", "k1", "k2", "k3", "p1", "p2")] + [self.source["origin"]]),
            "coverage=%.4f (fraction of output pixels inside the phone's view)" % self.coverage,
            "monoWeights R,Gr,Gb,B=%s (no white balance)" % ",".join("%.4f" % w for w in self.weights),
            "phoneShading=%s" % ("divided out (lens_shading.csv)" if self.shading else "not corrected (no map recorded)"),
            "psfTaps=%d noise=%s seed=%d ae=%s" % (len(self.taps), self.noise, self.seed,
                                                    "fixed %.4f" % self.fixed_gain if self.fixed_gain else self.ae),
            "exposureGain first=%s last=%s" % (
                ("%.4f" % self.gain_history[0]) if self.gain_history else "n/a",
                ("%.4f" % self.gain_history[-1]) if self.gain_history else "n/a"),
            "phoneRollingShutterSkewNs median=%s (not corrected; the OV9281 is global shutter)" % (
                sorted(skews)[len(skews) // 2] if skews else "unknown"),
            "profile (uncalibrated OV9281 B0332 v%d): " % PROFILE_VERSION + ",".join("%s=%g" % kv for kv in sorted(self.p.items())),
        ]
        return "\n".join(lines) + "\n"


def run(seq_dir, out_dir, p, max_frames=None, pgm=False, video=True, **options):
    emulator = Emulator(seq_dir, p, **options)
    os.makedirs(out_dir, exist_ok=True)
    rows = emulator.rows[:max_frames] if max_frames else emulator.rows
    video_file = None
    if video:
        num, den = emulator.frame_rate()
        video_file = open(os.path.join(out_dir, "emulated.y4m"), "wb")
        video_file.write(b"YUV4MPEG2 W%d H%d F%d:%d Ip A1:1 Cmono\n" % (emulator.width, emulator.height, num, den))
    frames = []
    try:
        for row in rows:
            frame = emulator.emulate(row)
            frames.append(frame)
            if video_file:
                video_file.write(b"FRAME\n" + frame)
            if pgm:
                with open(os.path.join(out_dir, "frame_%05d.pgm" % int(row["index"])), "wb") as f:
                    f.write(b"P5\n%d %d\n255\n" % (emulator.width, emulator.height) + frame)
            print("frame %s emulated (gain %.4f)" % (row["index"], emulator.exposure_gain))
    finally:
        if video_file:
            video_file.close()
    with open(os.path.join(out_dir, "emulate.txt"), "w", encoding="utf-8") as f:
        f.write(emulator.describe())
    print(emulator.describe(), end="")
    return emulator, frames


# --------------------------------------------------------------- self-test

def _write_synthetic(seq, width=64, height=48, scene=None, extra_header=""):
    os.makedirs(seq)
    values = []
    for y in range(height):
        for x in range(width):
            level = scene(x, y) if scene else 0.5
            values.append(int(round(64 + level * (1023 - 64))))
    stride = width // 4 * 5 + 4
    packed = rawseq.pack_raw10(values, width, height, stride)
    with open(os.path.join(seq, "header.txt"), "w") as f:
        f.write("format=RAW10\nwidth=%d\nheight=%d\ncfaArrangement=0\nwhiteLevel=1023\n"
                "blackLevelPattern=64 64 64 64\nfocalLengthsMm=5.59\nsensorPhysicalSizeMm=8.192 6.144\n"
                "pixelArray=4096 3072\n%s" % (width, height, extra_header))
    with open(os.path.join(seq, "frames.csv"), "w") as f:
        f.write("index,timestampNs,rowStride,pixelStride,width,height,bytes,exposureNs,iso,frameDurationNs,"
                "rollingShutterSkewNs,blackLevel,wbGains,focusDiopters\n")
        for index in range(3):
            f.write("%d,%d,%d,0,%d,%d,%d,8000000,100,10000000,9000000,64 64 64 64,2 1 1 1.8,0.5\n" % (
                index, 1000 + index * 10_000_000, stride, width, height, len(packed)))
            with open(os.path.join(seq, "frame_%05d.raw" % index), "wb") as raw:
                raw.write(packed)


def self_test():
    import tempfile
    # Geometry: distortion round trip, and the output centre maps to the source centre.
    m = {"k1": -0.1, "k2": 0.01, "k3": 0.0, "p1": 0.001, "p2": -0.002}
    x, y = undistort(*distort(0.3, -0.2, m), m)
    assert abs(x - 0.3) < 1e-9 and abs(y + 0.2) < 1e-9, (x, y)
    p, problems = load_profile(settings="outputHeight=800,cropOffsetRows=0,bogus=1,k1=x")
    assert p["outputHeight"] == 800 and len(problems) == 2, problems
    assert any("past the sensor" in x for x in load_profile(settings="outputHeight=800")[1])
    flat = dict(p, cornerIllumination=1.0, psfSigmaCentre=0.0, sharpen=0.0, k1=0.0)
    with tempfile.TemporaryDirectory() as tmp:
        # A uniform grey scene with flat optics comes out uniform at the AE target.
        seq = os.path.join(tmp, "seq_flat")
        _write_synthetic(seq)
        emulator, frames = run(seq, os.path.join(tmp, "out_flat"), flat, video=True,
                               width=24, height=15)
        assert len(frames) == 3 and len(frames[0]) == 24 * 15
        assert emulator.coverage == 1.0, emulator.coverage
        assert set(frames[0]) == {int(p["aeTarget"])}, sorted(set(frames[0]))
        y4m = open(os.path.join(tmp, "out_flat", "emulated.y4m"), "rb").read()
        assert y4m.startswith(b"YUV4MPEG2 W24 H15 F100:1 Ip A1:1 Cmono\n"), y4m[:60]
        assert y4m.count(b"FRAME\n") == 3
        # The default profile: vignetting darkens corners, output is deterministic.
        seq2 = os.path.join(tmp, "seq_default")
        _write_synthetic(seq2, scene=lambda x, y: 0.2 + 0.6 * x / 63.0)
        _, a = run(seq2, os.path.join(tmp, "out_a"), dict(p), video=False, width=24, height=15)
        _, b = run(seq2, os.path.join(tmp, "out_b"), dict(p), video=False, width=24, height=15)
        assert a == b
        centre = a[0][7 * 24 + 12]
        assert a[0][0] < centre and a[0][-1] < a[0][7 * 24 + 23], (a[0][0], centre)
        # Left-to-right ramp survives the geometry (not mirrored).
        assert a[0][7 * 24 + 2] < a[0][7 * 24 + 21]
        # Noise changes values but keeps the mean near the noiseless one.
        _, n = run(seq2, os.path.join(tmp, "out_n"), dict(p), video=False, width=24, height=15, noise=True, seed=3)
        assert n[0] != a[0]
        assert abs(sum(n[0]) / len(n[0]) - sum(a[0]) / len(a[0])) < 4.0
    print("self-test passed (numpy=%s)" % ("yes" if np is not None else "no"))


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("seq_dir", nargs="?")
    parser.add_argument("out_dir", nargs="?")
    parser.add_argument("--profile", help="properties file (key=value) over the built-in OV9281 values")
    parser.add_argument("--set", dest="settings", help="overrides, e.g. outputHeight=800,cropOffsetRows=0")
    parser.add_argument("--max-frames", type=int)
    parser.add_argument("--ae", choices=("lock", "track"), default="lock")
    parser.add_argument("--gain", type=float, help="fixed exposure gain instead of AE")
    parser.add_argument("--noise", action="store_true")
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--pgm", action="store_true", help="also write 8-bit PGM frames")
    parser.add_argument("--no-video", action="store_true")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args(argv)
    if args.self_test:
        self_test()
        return 0
    if not args.seq_dir:
        parser.print_help()
        return 2
    p, problems = load_profile(args.profile, args.settings)
    for problem in problems:
        print("profile: " + problem)
    out_dir = args.out_dir or args.seq_dir.rstrip("/\\") + "_ov9281"
    run(args.seq_dir, out_dir, p, max_frames=args.max_frames, pgm=args.pgm, video=not args.no_video,
        noise=args.noise, seed=args.seed, ae=args.ae, gain=args.gain)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
