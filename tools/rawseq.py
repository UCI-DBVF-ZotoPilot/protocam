"""Reading ProtoCam RAW sequences (RawSequenceRecorder), shared by the tools.

A sequence directory (files/raw/seq_<millis>/ on the phone, copied to the PC
deliberately: it is camera footage) holds:
  header.txt   key=value: format, size, CFA, levels, optics, colour calibration
  frames.csv   per kept frame: index, sensor timestamp, strides, bytes, and the
               capture result's exposure, ISO, frame duration, rolling-shutter
               skew, dynamic black level, WB gains, focus distance
  frame_NNNNN.raw  plane 0 exactly as delivered (row stride included)
  drops.csv    arrivals that were not kept (optional)
  lens_shading.csv  the phone's lens shading gain map (optional)

Formats ("XY" in RAWXY is bits per pixel):
  RAW10       4 pixels in 5 bytes: bytes 0..3 = bits 9..2, byte 4 = bits 1..0
              (pixel 0 in the lowest two bits)
  RAW12       2 pixels in 3 bytes: bytes 0..1 = bits 11..4, byte 2 = bits 3..0
              (pixel 0 in the low nibble)
  RAW_SENSOR  one little-endian 16-bit word per pixel (a.k.a. RAW16)
  RAW_PRIVATE vendor layout; not decodable here

numpy is used when installed; every function also works in pure Python.
"""

import csv
import os
import struct

try:
    import numpy as np
except ImportError:  # pure-Python fallback
    np = None


# Channel (0 R, 1 Gr, 2 Gb, 3 B) of CFA positions (0,0), (1,0), (0,1), (1,1),
# by SENSOR_INFO_COLOR_FILTER_ARRANGEMENT (mirrors RawStats.cfaLayout).
CFA_LAYOUTS = {0: (0, 1, 2, 3), 1: (1, 0, 3, 2), 2: (2, 3, 0, 1), 3: (3, 2, 1, 0)}


def read_header(seq_dir):
    header = {}
    with open(os.path.join(seq_dir, "header.txt"), encoding="utf-8") as f:
        for line in f:
            if "=" in line:
                key, value = line.rstrip("\n").split("=", 1)
                header[key.strip()] = value.strip()
    return header


def numbers(text):
    """Floats in a header or CSV value ("64 64 64 64", "[1, 2]", "BlackLevelPattern([..])")."""
    out = []
    for token in (text or "").replace("[", " ").replace("]", " ").replace(",", " ").replace("(", " ").replace(")", " ").split():
        try:
            out.append(float(token))
        except ValueError:
            pass
    return out


def read_frames(seq_dir):
    with open(os.path.join(seq_dir, "frames.csv"), encoding="utf-8") as f:
        return list(csv.DictReader(f))


def black_levels(header, row=None):
    """Per CFA position black level: the frame's dynamic level, else the header pattern, else 64."""
    for text in ((row or {}).get("blackLevel"), header.get("blackLevelPattern")):
        values = numbers(text)
        if len(values) >= 4:
            return values[:4]
    return [64.0] * 4


def read_frame_bytes(seq_dir, row):
    with open(os.path.join(seq_dir, "frame_%05d.raw" % int(row["index"])), "rb") as raw:
        return raw.read()


def unpack_raw10_row(row, width):
    if np is not None:
        groups = np.frombuffer(bytes(row[: width // 4 * 5]), dtype=np.uint8).reshape(-1, 5).astype(np.uint16)
        high = groups[:, :4] << 2
        low = np.stack([(groups[:, 4] >> (2 * lane)) & 3 for lane in range(4)], axis=1)
        return (high | low).reshape(-1)
    out = []
    for g in range(width // 4):
        b = row[g * 5: g * 5 + 5]
        low = b[4]
        out.extend((b[lane] << 2) | ((low >> (2 * lane)) & 3) for lane in range(4))
    return out


def unpack_raw12_row(row, width):
    if np is not None:
        groups = np.frombuffer(bytes(row[: width // 2 * 3]), dtype=np.uint8).reshape(-1, 3).astype(np.uint16)
        p0 = (groups[:, 0] << 4) | (groups[:, 2] & 0xF)
        p1 = (groups[:, 1] << 4) | (groups[:, 2] >> 4)
        return np.stack([p0, p1], axis=1).reshape(-1)
    out = []
    for g in range(width // 2):
        b0, b1, b2 = row[g * 3], row[g * 3 + 1], row[g * 3 + 2]
        out.append((b0 << 4) | (b2 & 0xF))
        out.append((b1 << 4) | (b2 >> 4))
    return out


def unpack_raw16_row(row, width):
    if np is not None:
        return np.frombuffer(bytes(row[: width * 2]), dtype="<u2").astype(np.uint16)
    return list(struct.unpack_from("<%dH" % width, row))


UNPACKERS = {"RAW10": unpack_raw10_row, "RAW12": unpack_raw12_row, "RAW_SENSOR": unpack_raw16_row}


def mosaic_rows(data, fmt, width, height, row_stride):
    """Yields each row of raw values (list, or numpy uint16 array)."""
    unpack = UNPACKERS.get(fmt)
    if unpack is None:
        raise ValueError("%s frames are not decodable (vendor layout)" % fmt)
    for y in range(height):
        yield unpack(data[y * row_stride:(y + 1) * row_stride], width)


def pack_raw10(values, width, height, stride):
    """Inverse of the RAW10 unpack (mirrors Raw10.pack in the app)."""
    out = bytearray(stride * height)
    for y in range(height):
        for g in range(width // 4):
            base = y * stride + g * 5
            low = 0
            for lane in range(4):
                v = values[y * width + g * 4 + lane]
                out[base + lane] = v >> 2
                low |= (v & 3) << (2 * lane)
            out[base + 4] = low
    return bytes(out)


def pack_raw12(values, width, height, stride):
    """Inverse of the RAW12 unpack (mirrors Raw12.pack in the app)."""
    out = bytearray(stride * height)
    for y in range(height):
        for g in range(width // 2):
            base = y * stride + g * 3
            v0, v1 = values[y * width + g * 2], values[y * width + g * 2 + 1]
            out[base] = v0 >> 4
            out[base + 1] = v1 >> 4
            out[base + 2] = (v0 & 0xF) | ((v1 & 0xF) << 4)
    return bytes(out)


def read_lens_shading(seq_dir):
    """(columns, rows, gains[channel][row][column]) with channels R, Geven, Godd, B; or None."""
    path = os.path.join(seq_dir, "lens_shading.csv")
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8") as f:
        reader = csv.DictReader(f)
        entries = [(int(r["row"]), int(r["column"]), [float(r[k]) for k in ("r", "geven", "godd", "b")]) for r in reader]
    rows = max(e[0] for e in entries) + 1
    columns = max(e[1] for e in entries) + 1
    gains = [[[1.0] * columns for _ in range(rows)] for _ in range(4)]
    for row, column, values in entries:
        for c in range(4):
            gains[c][row][column] = values[c]
    return columns, rows, gains
