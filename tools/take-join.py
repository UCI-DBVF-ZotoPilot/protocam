#!/usr/bin/env python3
"""Join a ProtoCam take's frames with its IMU log on the sensor clock.

Reads <take>.json, <take>_frames.csv and <take>_imu.csv (format in
docs/take-format.md), checks which clock the camera timestamps use, and writes
<take>_frames_imu.csv: one row per MP4 sample with the gyroscope and
accelerometer interpolated at the frame's sensor timestamp. Standard library
only.

  python tools/take-join.py Documents/ProtoCam/ProtoCam_..._cv.json
  python tools/take-join.py --self-test
"""
import argparse
import bisect
import csv
import json
import os
import statistics
import sys
import tempfile

# A result reaches the app tens of ms after its exposure starts; anything in
# this window means the camera and the boot-time clock agree.
PLAUSIBLE_LATENCY_NS = (0, 500_000_000)


def read_csv(path):
    with open(path, newline="", encoding="utf-8") as handle:
        return list(csv.DictReader(handle))


def load(json_path):
    with open(json_path, encoding="utf-8") as handle:
        meta = json.load(handle)
    folder = os.path.dirname(os.path.abspath(json_path))
    files = meta.get("files", {})
    frames = read_csv(os.path.join(folder, files["frames"]))
    imu_path = os.path.join(folder, files.get("imu", ""))
    imu = read_csv(imu_path) if files.get("imu") and os.path.exists(imu_path) else []
    return meta, frames, imu


def clock_offset(meta, frames):
    """Nanoseconds to add to a camera timestamp to put it on the boot-time clock, and how it was decided."""
    source = meta.get("clocks", {}).get("cameraTimestampSource")
    latencies = [
        int(f["result_arrival_boottime_ns"]) - int(f["sensor_timestamp_ns"])
        for f in frames
        if f.get("result_arrival_boottime_ns") and f.get("sensor_timestamp_ns")
    ]
    median = statistics.median(latencies) if latencies else None
    if source == "realtime":
        return 0, "realtime (declared)", median
    if median is not None and PLAUSIBLE_LATENCY_NS[0] <= median <= PLAUSIBLE_LATENCY_NS[1]:
        return 0, "boottime (measured: result latency %.1f ms)" % (median / 1e6), median
    clocks = meta.get("clocks", {})
    boot, mono = clocks.get("startBoottimeNs"), clocks.get("startMonotonicNs")
    if median is not None and boot is not None and mono is not None:
        suspended = boot - mono
        if PLAUSIBLE_LATENCY_NS[0] <= median - suspended <= PLAUSIBLE_LATENCY_NS[1]:
            return suspended, "monotonic (measured; shifted by %d ns)" % suspended, median
    if median is not None:
        return median, "estimated from result arrival (includes pipeline latency)", median
    return None, "unknown (no per-frame results)", None


def series(imu, label):
    rows = [r for r in imu if r["sensor"] == label]
    times = [int(r["timestamp_ns"]) for r in rows]
    values = [(float(r["x"]), float(r["y"]), float(r["z"])) for r in rows]
    return times, values


def interpolate(times, values, t):
    """Linear interpolation at t; None outside the logged span."""
    if not times or t < times[0] or t > times[-1]:
        return None
    i = bisect.bisect_left(times, t)
    if times[i] == t:
        return values[i]
    t0, t1 = times[i - 1], times[i]
    w = (t - t0) / (t1 - t0)
    return tuple(a + (b - a) * w for a, b in zip(values[i - 1], values[i]))


def frame_time_ns(frame):
    """The sample's sensor timestamp: from the result, else the codec PTS (µs)."""
    if frame.get("sensor_timestamp_ns"):
        return int(frame["sensor_timestamp_ns"]), "result"
    return int(frame["source_pts_us"]) * 1000, "pts"


def join(json_path, out_path=None):
    meta, frames, imu = load(json_path)
    offset, verdict, latency = clock_offset(meta, frames)
    gyro = series(imu, "gyro")
    accel = series(imu, "accel")
    out_path = out_path or json_path[: -len(".json")] + "_frames_imu.csv"
    covered = 0
    with open(out_path, "w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow(["sample_index", "container_pts_us", "camera_timestamp_ns", "timestamp_from",
                         "boottime_ns", "gyro_x", "gyro_y", "gyro_z", "accel_x", "accel_y", "accel_z"])
        for frame in frames:
            t, origin = frame_time_ns(frame)
            boot = t + offset if offset is not None else None
            g = interpolate(*gyro, boot) if boot is not None else None
            a = interpolate(*accel, boot) if boot is not None else None
            covered += g is not None
            writer.writerow([frame["sample_index"], frame["container_pts_us"], t, origin,
                             boot if boot is not None else "",
                             *(g if g else ("", "", "")), *(a if a else ("", "", ""))])
    cadence = meta.get("cadence", {})
    print("take: %s" % meta.get("video", {}).get("fileName"))
    print("frames: %d, with results: %d, missing slots: %s %s" % (
        len(frames), sum(1 for f in frames if f.get("sensor_timestamp_ns")),
        cadence.get("missingSlots"), cadence.get("missingByProvenance")))
    print("camera clock: %s" % verdict)
    print("imu rows: %d (gyro %d, accel %d); frames with gyro: %d" % (len(imu), len(gyro[0]), len(accel[0]), covered))
    print("labels at stop: %s" % meta.get("labels", {}).get("atStop"))
    print("wrote %s" % out_path)
    return {"frames": len(frames), "covered": covered, "verdict": verdict, "offset": offset, "out": out_path}


def self_test():
    folder = tempfile.mkdtemp()
    base = os.path.join(folder, "take")
    t0, period = 600_000_000_000_000, 10_000_000
    with open(base + "_frames.csv", "w", newline="", encoding="utf-8") as handle:
        handle.write("sample_index,container_pts_us,source_pts_us,key_frame,bytes,sensor_timestamp_ns,"
                     "frame_number,exposure_ns,iso,focus_diopters,result_arrival_boottime_ns\n")
        for i in range(100):
            ts = t0 + i * period
            arrival = ts + 45_000_000
            handle.write("%d,%d,%d,%d,1000,%d,%d,8000000,6400,0.15,%d\n" % (i, i * 10_000, ts // 1000, int(i == 0), ts, 50 + i, arrival))
    with open(base + "_imu.csv", "w", newline="", encoding="utf-8") as handle:
        handle.write("sensor,timestamp_ns,x,y,z,w,accuracy\n")
        for k in range(-50, 600):
            ts = t0 + k * 2_000_000  # 500 Hz
            handle.write("gyro,%d,%f,0,0,,3\n" % (ts, k * 0.001))
            handle.write("accel,%d,0,0,9.81,,3\n" % (ts + 1_000_000))
    meta = {"format": "protocam-take", "formatVersion": 1, "video": {"fileName": "take.mp4"},
            "files": {"frames": "take_frames.csv", "drops": "take_drops.csv", "imu": "take_imu.csv"},
            "clocks": {"cameraTimestampSource": "unknown", "startBoottimeNs": t0, "startMonotonicNs": t0},
            "cadence": {"missingSlots": 0, "missingByProvenance": {}}, "labels": {"atStop": {"beacon": "on"}}}
    with open(base + ".json", "w", encoding="utf-8") as handle:
        json.dump(meta, handle)
    result = join(base + ".json")
    assert result["frames"] == 100, result
    assert result["offset"] == 0 and result["verdict"].startswith("boottime"), result
    rows = read_csv(result["out"])
    # Frame 10 is at t0 + 100 ms = IMU sample k=50, gyro_x = 0.050.
    assert abs(float(rows[10]["gyro_x"]) - 0.050) < 1e-9, rows[10]
    # A monotonic camera clock while the boot clock ran 5 s ahead (suspend time).
    meta["clocks"]["startBoottimeNs"] = t0 + 5_000_000_000
    with open(base + ".json", "w", encoding="utf-8") as handle:
        json.dump(meta, handle)
    for name in ("_frames.csv",):
        text = open(base + name, encoding="utf-8").read().splitlines()
        shifted = [text[0]]
        for line in text[1:]:
            parts = line.split(",")
            parts[10] = str(int(parts[10]) + 5_000_000_000)
            shifted.append(",".join(parts))
        open(base + name, "w", encoding="utf-8").write("\n".join(shifted) + "\n")
    result = join(base + ".json")
    assert result["offset"] == 5_000_000_000 and result["verdict"].startswith("monotonic"), result
    print("self-test passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("json", nargs="?", help="the take's <take>.json")
    parser.add_argument("--out", help="output CSV (default <take>_frames_imu.csv)")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    elif args.json:
        join(args.json, args.out)
    else:
        parser.print_help()
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
