"""Burst structure of sensor gaps in test-logs/*.log (see docs/experiments.md, 'Gap burst structure')."""
import re, glob, math, os, collections
os.chdir(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'test-logs'))
pat = re.compile(r'Sensor timestamp gap: result=(\d+).*?inferredMissing=(\d+), sinceFirstMs=(\d+).*?frameDurationNs=(\d+)')
skip = ('3840x1608', '120')
intra = []; inter = []; per_fd = collections.defaultdict(list); allR = []
def R(xs, P):
    c = sum(math.cos(2*math.pi*x/P) for x in xs); s = sum(math.sin(2*math.pi*x/P) for x in xs)
    return math.hypot(c, s)/len(xs)
for f in sorted(glob.glob('*.log')):
    if any(k in f for k in skip): continue
    t = []; fd = None
    for line in open(f, encoding='utf-8', errors='replace'):
        m = pat.search(line)
        if m: t.append(int(m.group(3))); fd = int(m.group(4))
    if len(t) < 4 or fd == 8333333: continue
    bursts = [[t[0]]]
    for a, b in zip(t, t[1:]):
        (bursts[-1].append(b) if b - a < 4000 else bursts.append([b]))
    starts = [b[0] for b in bursts]
    for b in bursts:
        intra += [y - x for x, y in zip(b, b[1:])]
    d = [y - x for x, y in zip(starts, starts[1:])]
    inter += d; per_fd[fd] += d
    allR.append((f, t))
    print(f"{f:42s} fd={fd:8d} bursts={[len(b) for b in bursts]} burstGaps={d}")
print("\nintra-burst spacing histogram (100 ms bins):")
h = collections.Counter(round(x, -2) for x in intra)
for k in sorted(h): print(f"  {k:5d} {'#'*h[k]}")
print(f"\nonsets within 9.00+-0.04 periods: {sum(1 for x in inter if abs(x/1280-9) <= 0.04)} of {len(inter)}; "
      f"intra 1050-1350 ms: {sum(1 for x in intra if 1050 <= x < 1350)} of {len(intra)}; "
      f"intra 50-150 ms: {sum(1 for x in intra if 50 <= x < 150)}")
print("\ninter-burst spacing / 1280:",sorted(round(x/1280, 2) for x in inter))
# periodogram of super-period using all gaps per run, pooled
print("\npooled mean resultant length by trial period (gaps within each run):")
for P in [10240, 11000, 11264, 11400, 11500, 11520, 11560, 11600, 12000, 12800, 1280, 1152]:
    num = 0; den = 0
    for f, t in allR:
        c = sum(math.cos(2*math.pi*x/P) for x in t); s = sum(math.sin(2*math.pi*x/P) for x in t)
        num += math.hypot(c, s); den += len(t)
    print(f"  P={P:6d} R={num/den:.3f}")
