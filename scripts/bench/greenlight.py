#!/usr/bin/env python3
"""greenlight.py CHECKOUT [RUNS] — macOS scan RSS and elapsed medians, plus diagnostic parity."""
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import statistics
import subprocess
import sys
import tempfile
import time


def scan(flags):
    args = [binary, "check", ".", "--ktlint", "--stats", "--format", "json", *flags]
    start = time.monotonic()
    result = subprocess.run(["/usr/bin/time", "-l", *args], capture_output=True)
    elapsed = time.monotonic() - start
    stats = result.stderr.decode(errors="replace")
    rss = re.search(r"(\d+)\s+maximum resident set size", stats)
    if result.returncode not in (0, 1) or not rss:
        sys.exit(stats)
    try:
        findings = json.loads(result.stdout)
    except json.JSONDecodeError as error:
        sys.exit(f"Invalid Greenlight output ({error})\n{stats}")
    canonical = sorted(json.dumps(f, sort_keys=True) for f in findings)
    digest = hashlib.sha256("\n".join(canonical).encode()).hexdigest()
    return elapsed, int(rss[1]) / 2**20, len(findings), digest


if __name__ == "__main__":
    if sys.platform != "darwin" or len(sys.argv) not in (2, 3):
        sys.exit(__doc__)
    binary = os.environ.get("GREENLIGHT", "greenlight")
    runs = int(sys.argv[2]) if len(sys.argv) == 3 else 3
    if runs < 1:
        sys.exit("Expected positive repetition count")
    os.chdir(sys.argv[1])
    print(platform.platform(), os.cpu_count(), "logical CPUs", "warm cache,", runs, "runs per mode")
    revision = subprocess.run(["git", "rev-parse", "HEAD"], text=True, capture_output=True)
    print(revision.stdout.strip() or "No git revision", flush=True)
    for args in ([binary, "--version"], ["sysctl", "hw.memsize"]):
        subprocess.run(args, check=True)
    with tempfile.TemporaryDirectory() as tmp:
        baseline = str(Path(tmp) / "baseline.txt")
        subprocess.run([binary, "baseline", ".", "--ktlint", "--baseline", baseline], check=True)
        standard = ["--only-set", "standard", "--no-baseline"]
        modes = {
            "default": [],
            "combined": ["--no-baseline"],
            "combined-1": ["--no-baseline", "--threads", "1"],
            "standard": standard,
            "standard-1": [*standard, "--threads", "1"],
            "baseline": ["--baseline", baseline],
        }
        reference = {name: scan(flags)[2:] for name, flags in modes.items()}
        samples = {name: [] for name in modes}
        for _ in range(runs):
            for name, flags in modes.items():
                sample = scan(flags)
                if sample[2:] != reference[name.removesuffix("-1")]:
                    sys.exit(f"{name}: diagnostics changed between runs or worker counts")
                samples[name].append(sample)
        for name, rows in samples.items():
            wall, rss = (statistics.median(row[i] for row in rows) for i in range(2))
            elapsed = [row[0] for row in rows]
            print(f"{name:12} {wall:.3f} s ({min(elapsed):.3f}–{max(elapsed):.3f})  {rss:.1f} MiB  "
                  f"{rows[0][2]} findings  sha256={rows[0][3]}")
