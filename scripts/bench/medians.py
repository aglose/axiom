#!/usr/bin/env python3
"""medians.py <phases-*.tsv>...

Medians over several runs of phases.sh or capture-matrix.sh: per phase the wall time (with the fastest
and the slowest run and the 95th percentile, which is the slowest one below 20 runs), peak RSS, peak
cgroup usage without page cache and, if the log has it, CPU time; per `axiom run` the timeline from the
run-*.metrics next to each log (logs-<time>/).
"""
import math, os, statistics, sys


def rows(path):
    with open(path) as f:
        for line in f:
            if line.startswith("#") or not line.strip():
                continue
            yield dict(field.split("=", 1) for field in line.rstrip("\n").split("\t") if "=" in field)


def number(row, key):
    try:
        return int(row.get(key, ""))
    except ValueError:
        return None


def median(values):
    values = [v for v in values if v is not None]
    return statistics.median(values) if values else None


def p95(values):
    return sorted(values)[math.ceil(0.95 * len(values)) - 1] if values else None


def seconds(ms):
    return "-" if ms is None else "%.1f s" % (ms / 1000.0)


def size(b):
    return "-" if b is None else "%.2f GiB" % (b / 2**30) if b >= 2**30 else "%d MiB" % (b / 2**20)


logs = sys.argv[1:]
if not logs:
    sys.exit(__doc__)
order, phases, runs = [], {}, {}
for log in logs:
    for row in rows(log):
        name = row.get("phase", "?")
        if name not in phases:
            order.append(name)
        phases.setdefault(name, []).append(row)
    metrics_dir = os.path.join(os.path.dirname(log), os.path.basename(log).replace("phases-", "logs-")[:-len(".tsv")])
    if os.path.isdir(metrics_dir):
        for name in sorted(os.listdir(metrics_dir)):
            if name.startswith("run-") and name.endswith(".metrics"):
                with open(os.path.join(metrics_dir, name)) as f:
                    values = dict(line.rstrip("\n").split("=", 1) for line in f if "=" in line)
                runs.setdefault(name[len("run-"):-len(".metrics")], []).append(values)

width = max([len(n) for n in order] + [9])
print("medians of %d logs" % len(logs))
print("  %-*s %4s %9s %19s %9s %10s %12s %8s" % (
    width, "phase", "runs", "wall", "fastest - slowest", "p95", "peak RSS", "cgroup peak", "CPU min"))
for name in order:
    walls = [number(r, "wallMs") for r in phases[name]]
    known = [w for w in walls if w is not None]
    cpu = median(number(r, "cpuMs") for r in phases[name])
    print("  %-*s %4d %9s %19s %9s %10s %12s %8s" % (
        width, name, len(phases[name]), seconds(median(walls)),
        "%s - %s" % (seconds(min(known)), seconds(max(known))) if known else "-", seconds(p95(known)),
        size(median(number(r, "rssPeak") for r in phases[name])),
        size(median(number(r, "cgroupPeakNoCache") for r in phases[name])),
        "-" if cpu is None else "%.2f" % (cpu / 60000.0)))
if runs:
    keys = ["requested", "failed", "totalMs", "firstFailureMs", "normalDoneMs", "heavyDoneMs", "jvmAliveMs", "jvmCpuMs", "memoryLowestBytes"]
    print()
    print("  %-*s %s" % (width, "axiom run", " ".join("%17s" % k for k in keys)))
    for name in order:
        if name in runs:
            print("  %-*s %s" % (width, name, " ".join(
                "%17s" % ("-" if m is None else "%d" % m) for m in (median(number(v, k) for v in runs[name]) for k in keys))))
