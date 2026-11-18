"""Split one long qualification run into power-source segments.

Usage: python tools/power-segments.py test-logs/<run>.log

Uses the cumulative `QUAL kind=progress` lines (every 10 s, each carrying
`power=`) to count intervals and missing slots per 10 s window, then sums the
windows by power source. A window whose power differs from the previous one
is a transition window and is reported separately.
"""
import re
import sys

prog = re.compile(r'QUAL kind=(progress|result).*?elapsedMs=(\d+).*?sensor\{samples=\d+, intervals=(\d+), '
                  r'missing=(\d+).*?power=([a-z]+)')
gap = re.compile(r'Sensor timestamp gap: .*?inferredMissing=(\d+), sinceFirstMs=(\d+)')

windows, gaps = [], []
for line in open(sys.argv[1], encoding='utf-8', errors='replace'):
    m = prog.search(line)
    if m:
        windows.append((int(m.group(2)), int(m.group(3)), int(m.group(4)), m.group(5)))
    m = gap.search(line)
    if m:
        gaps.append(int(m.group(2)))

totals = {}
prev_e = prev_i = prev_m = 0
prev_p = None
for e, i, miss, p in windows:
    key = p if prev_p in (None, p) else f'transition {prev_p}->{p}'
    di, dm = i - prev_i, miss - prev_m
    print(f'{prev_e / 1000:6.0f}-{e / 1000:4.0f} s  power={p:8s} intervals={di:5d} missing={dm:3d}')
    t = totals.setdefault(key, [0, 0, 0])
    t[0] += di; t[1] += dm; t[2] += (e - prev_e)
    prev_e, prev_i, prev_m, prev_p = e, i, miss, p
print()
for k, (i, miss, ms) in totals.items():
    print(f'{k:24s} {ms / 1000:6.0f} s  intervals={i:6d}  missing={miss:4d}')
print('gapsAtMs:', gaps)
