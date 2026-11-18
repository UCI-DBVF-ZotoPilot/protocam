"""Convert a ProtoCam RAW sequence (RawSequenceRecorder) into images.

See tools/rawseq.py for the sequence layout and the RAW10/RAW12/RAW_SENSOR
formats. Copying a sequence to the PC is a deliberate, separate step (it is
camera footage).

For each frame this writes:
  frame_NNNNN.pgm          16-bit mosaic, raw DN values (maxval = white level)
  frame_NNNNN_preview.pgm  half-size 8-bit mono preview (2x2 quad mean,
                           black-subtracted, gamma 1/2.2), unless --no-preview

For OV9281-style emulated video use tools/raw-emulate.py instead.

Usage:
  python tools/raw-sequence-convert.py SEQ_DIR [OUT_DIR] [--max-frames N] [--no-preview]
  python tools/raw-sequence-convert.py --self-test

Pure Python (numpy is used when installed); full 4096x3072 frames take a few
seconds each without numpy.
"""

import os
import struct
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rawseq  # noqa: E402
from rawseq import np  # noqa: E402


def write_pgm16(path, rows, width, height, maxval):
    with open(path, "wb") as f:
        f.write(b"P5\n%d %d\n%d\n" % (width, height, maxval))
        for row in rows:
            if np is not None and hasattr(row, "astype"):
                f.write(row.astype(">u2").tobytes())
            else:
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
                mean = (int(top[x]) + int(top[x + 1]) + int(bottom[x]) + int(bottom[x + 1])) / 4.0
                level = min(1.0, max(0.0, (mean - black) / span))
                line[x // 2] = int(round(255 * level ** (1 / 2.2)))
            f.write(line)


def convert(seq_dir, out_dir, max_frames=None, preview=True):
    header = rawseq.read_header(seq_dir)
    fmt = header.get("format", "RAW10")
    white = int(float(header.get("whiteLevel", "1023") or 1023))
    os.makedirs(out_dir, exist_ok=True)
    converted = 0
    for row in rawseq.read_frames(seq_dir):
        if max_frames is not None and converted >= max_frames:
            break
        index = int(row["index"])
        width, height = int(row["width"]), int(row["height"])
        data = rawseq.read_frame_bytes(seq_dir, row)
        mosaic = list(rawseq.mosaic_rows(data, fmt, width, height, int(row["rowStride"])))
        write_pgm16(os.path.join(out_dir, "frame_%05d.pgm" % index), mosaic, width, height, white)
        if preview:
            black = sum(rawseq.black_levels(header, row)) / 4.0
            write_preview(os.path.join(out_dir, "frame_%05d_preview.pgm" % index), mosaic, width, height, black, white)
        converted += 1
        print("frame %d: %dx%d %s ts=%s" % (index, width, height, fmt, row["timestampNs"]))
    drops = os.path.join(seq_dir, "drops.csv")
    if os.path.exists(drops):
        with open(drops, encoding="utf-8") as f:
            print("note: %d arrival(s) were not kept (drops.csv)" % (sum(1 for _ in f) - 1))
    print("converted %d frame(s) to %s" % (converted, out_dir))
    return converted


def self_test():
    import tempfile
    width, height = 8, 4
    for fmt, stride, maxval, pack in (("RAW10", 12, 1023, rawseq.pack_raw10), ("RAW12", 14, 4095, rawseq.pack_raw12)):
        values = [(i * 37) % (maxval + 1) for i in range(width * height)]
        packed = pack(values, width, height, stride)
        rows = list(rawseq.mosaic_rows(packed, fmt, width, height, stride))
        assert [int(v) for r in rows for v in r] == values, "%s round trip failed" % fmt
    # Known bytes from the app's Raw10Test and RawSequenceTest.
    assert [int(v) for v in rawseq.unpack_raw10_row(bytes([0xFF, 0x00, 0x55, 0xAA, 0b10010011]), 4)] == [0x3FF, 0x000, 0x155, 0x2AA]
    assert [int(v) for v in rawseq.unpack_raw12_row(bytes([0xAB, 0x12, 0x3C]), 2)] == [0xABC, 0x123]
    values = [(i * 37) % 1024 for i in range(width * height)]
    stride = 12
    packed = rawseq.pack_raw10(values, width, height, stride)
    with tempfile.TemporaryDirectory() as tmp:
        seq = os.path.join(tmp, "seq_test")
        os.makedirs(seq)
        with open(os.path.join(seq, "header.txt"), "w") as f:
            f.write("format=RAW10\nwhiteLevel=1023\nblackLevelPattern=64 64 64 64\n")
        with open(os.path.join(seq, "frames.csv"), "w") as f:
            f.write("index,timestampNs,rowStride,pixelStride,width,height,bytes,exposureNs,iso,frameDurationNs,"
                    "rollingShutterSkewNs,blackLevel,wbGains,focusDiopters\n")
            f.write("0,1000,%d,0,%d,%d,%d,8000000,100,10000000,,,,\n" % (stride, width, height, len(packed)))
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
