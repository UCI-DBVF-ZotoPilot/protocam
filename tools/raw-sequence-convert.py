"""Convert a ProtoCam RAW sequence (RawSequenceRecorder) into images.

A sequence directory holds header.txt, frames.csv and frame_NNNNN.raw files,
written on the phone under the lab app's private files (files/raw/seq_*).
Copying one to the PC is a deliberate, separate step (it is camera footage).

For each frame this writes:
  frame_NNNNN.pgm          16-bit mosaic, raw DN values (maxval = white level)
  frame_NNNNN_preview.pgm  half-size 8-bit mono preview (2x2 quad mean,
                           black-subtracted, gamma 1/2.2), unless --no-preview

Usage:
  python tools/raw-sequence-convert.py SEQ_DIR [OUT_DIR] [--max-frames N] [--no-preview]
  python tools/raw-sequence-convert.py --self-test

Pure Python (numpy is used when installed); full 4096x3072 frames take a few
seconds each without numpy.
"""

import csv
import os
import struct
import sys

try:
    import numpy as np
except ImportError:  # pure-Python fallback
    np = None


def read_header(seq_dir):
    header = {}
    with open(os.path.join(seq_dir, "header.txt"), encoding="utf-8") as f:
        for line in f:
            if "=" in line:
                key, value = line.rstrip("\n").split("=", 1)
                header[key.strip()] = value.strip()
    return header


def unpack_raw10_row(row, width):
    """RAW10: 4 pixels per 5 bytes; bytes 0..3 = bits 9..2, byte 4 = bits 1..0 (pixel 0 lowest)."""
    if np is not None:
        groups = np.frombuffer(bytes(row[: width // 4 * 5]), dtype=np.uint8).reshape(-1, 5).astype(np.uint16)
        high = groups[:, :4] << 2
        low = np.stack([(groups[:, 4] >> (2 * lane)) & 3 for lane in range(4)], axis=1)
        return (high | low).reshape(-1).tolist()
    out = []
    for g in range(width // 4):
        b = row[g * 5: g * 5 + 5]
        low = b[4]
        out.extend((b[lane] << 2) | ((low >> (2 * lane)) & 3) for lane in range(4))
    return out


def pack_raw10(values, width, height, stride):
    """Inverse of unpack (mirrors Raw10.pack in the app), for the self-test."""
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


def frame_rows(data, fmt, width, height, row_stride):
    for y in range(height):
        row = data[y * row_stride:(y + 1) * row_stride]
        if fmt == "RAW10":
            yield unpack_raw10_row(row, width)
        else:  # RAW_SENSOR: 16-bit little-endian
            yield list(struct.unpack_from("<%dH" % width, row))


def write_pgm16(path, rows, width, height, maxval):
    with open(path, "wb") as f:
        f.write(b"P5\n%d %d\n%d\n" % (width, height, maxval))
        for row in rows:
            f.write(struct.pack(">%dH" % width, *row))  # PGM 16-bit is big-endian


def write_preview(path, mosaic, width, height, black, white):
    """Half-size mono: mean of each 2x2 quad, black-subtracted, gamma 1/2.2, 8-bit."""
    span = max(1.0, white - black)
    with open(path, "wb") as f:
        f.write(b"P5\n%d %d\n255\n" % (width // 2, height // 2))
        for y in range(0, height - 1, 2):
            top, bottom = mosaic[y], mosaic[y + 1]
            line = bytearray(width // 2)
            for x in range(0, width - 1, 2):
                mean = (top[x] + top[x + 1] + bottom[x] + bottom[x + 1]) / 4.0
                level = min(1.0, max(0.0, (mean - black) / span))
                line[x // 2] = int(round(255 * level ** (1 / 2.2)))
            f.write(line)


def convert(seq_dir, out_dir, max_frames=None, preview=True):
    header = read_header(seq_dir)
    fmt = header.get("format", "RAW10")
    white = int(header.get("whiteLevel", "1023") or 1023)
    black = 64.0
    pattern = header.get("blackLevelPattern", "")
    numbers = [int(t) for t in pattern.replace("[", " ").replace("]", " ").replace(",", " ").split() if t.isdigit()]
    if numbers:
        black = sum(numbers[:4]) / len(numbers[:4])
    os.makedirs(out_dir, exist_ok=True)
    converted = 0
    with open(os.path.join(seq_dir, "frames.csv"), encoding="utf-8") as f:
        for row in csv.DictReader(f):
            if max_frames is not None and converted >= max_frames:
                break
            index = int(row["index"])
            width, height = int(row["width"]), int(row["height"])
            stride = int(row["rowStride"])
            with open(os.path.join(seq_dir, "frame_%05d.raw" % index), "rb") as raw:
                data = raw.read()
            mosaic = list(frame_rows(data, fmt, width, height, stride))
            write_pgm16(os.path.join(out_dir, "frame_%05d.pgm" % index), mosaic, width, height, white)
            if preview:
                write_preview(os.path.join(out_dir, "frame_%05d_preview.pgm" % index), mosaic, width, height, black, white)
            converted += 1
            print("frame %d: %dx%d %s ts=%s" % (index, width, height, fmt, row["timestampNs"]))
    print("converted %d frame(s) to %s" % (converted, out_dir))
    return converted


def self_test():
    import tempfile
    width, height, stride = 8, 4, 12
    values = [(i * 37) % 1024 for i in range(width * height)]
    packed = pack_raw10(values, width, height, stride)
    rows = list(frame_rows(packed, "RAW10", width, height, stride))
    assert [v for r in rows for v in r] == values, "RAW10 round trip failed"
    # Known bytes from the app's Raw10Test: 0x3FF, 0x000, 0x155, 0x2AA.
    assert unpack_raw10_row(bytes([0xFF, 0x00, 0x55, 0xAA, 0b10010011]), 4) == [0x3FF, 0x000, 0x155, 0x2AA]
    with tempfile.TemporaryDirectory() as tmp:
        seq = os.path.join(tmp, "seq_test")
        os.makedirs(seq)
        with open(os.path.join(seq, "header.txt"), "w") as f:
            f.write("format=RAW10\nwhiteLevel=1023\nblackLevelPattern=[64, 64, 64, 64]\n")
        with open(os.path.join(seq, "frames.csv"), "w") as f:
            f.write("index,timestampNs,rowStride,pixelStride,width,height,bytes,exposureNs,iso,frameDurationNs\n")
            f.write("0,1000,%d,0,%d,%d,%d,8000000,100,10000000\n" % (stride, width, height, len(packed)))
        with open(os.path.join(seq, "frame_00000.raw"), "wb") as f:
            f.write(packed)
        out = os.path.join(tmp, "out")
        assert convert(seq, out) == 1
        with open(os.path.join(out, "frame_00000.pgm"), "rb") as f:
            data = f.read()
        body = data[len(b"P5\n8 4\n1023\n"):]
        assert list(struct.unpack(">%dH" % (width * height), body)) == values, "PGM content mismatch"
        assert os.path.getsize(os.path.join(out, "frame_00000_preview.pgm")) == len(b"P5\n4 2\n255\n") + 8
    print("self-test passed (numpy=%s)" % ("yes" if np is not None else "no"))


if __name__ == "__main__":
    args = sys.argv[1:]
    if args == ["--self-test"]:
        self_test()
        sys.exit(0)
    if not args:
        print(__doc__)
        sys.exit(2)
    seq_dir = args[0]
    out_dir = args[1] if len(args) > 1 and not args[1].startswith("--") else seq_dir.rstrip("/\\") + "_converted"
    max_frames = None
    if "--max-frames" in args:
        max_frames = int(args[args.index("--max-frames") + 1])
    convert(seq_dir, out_dir, max_frames, preview="--no-preview" not in args)
