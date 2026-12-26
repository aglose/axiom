#!/usr/bin/env python3
"""Compare two full APKSim plans on a warm, unchanged Android checkout."""
import argparse
from collections import defaultdict
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

from benchmark import PIPELINE, rss
from pipeline import failed, report_cases


def outcomes(run):
    """Check individual results. Equal totals can hide a test that stopped running."""
    cases = {}
    for suite in run["suites"]:
        xml = Path(run["run_dir"]) / "reports" / suite / "junit.xml"
        for case in report_cases(ET.parse(xml).getroot()):
            key = (suite, case.attrib["classname"], case.attrib["name"])
            if failed(case):
                raise ValueError(f"failed result in {xml}: {key}")
            if key in cases:
                raise ValueError(f"duplicate result in {xml}: {key}")
            cases[key] = "skipped" if case.find("skipped") is not None else "passed"
    return cases


def write_inventories(folder, cases):
    """Export the unsharded passes for review before using them as required_ids."""
    executed = defaultdict(list)
    for (suite, cls, method), status in cases.items():
        if status == "passed":
            executed[suite].append(f"{cls}#{method}")
    folder.mkdir()
    for suite, tests in executed.items():
        (folder / f"{suite}.txt").write_text("\n".join(sorted(tests)) + "\n")


def measure(args, label, plan, loop):
    folder = args.out / label
    cmd = [sys.executable, PIPELINE if loop else args.before, plan, "--apksim", args.apksim,
           "--jobs", str(args.jobs), "--gradle", args.gradle, "--apk-cache", args.out / "apks",
           *("--gradle-arg=" + v for v in args.gradle_arg)]
    cmd += ["--loop", args.out / "loop"] if loop else ["--out", folder]
    peak = 0
    log = args.out / (label + ".log")
    with log.open("w") as stdout:
        start = time.monotonic()
        with subprocess.Popen(cmd, stdout=stdout) as proc:
            while proc.poll() is None:
                peak = max(peak, rss(os.getpid()))
                try:
                    proc.wait(timeout=0.1)
                except subprocess.TimeoutExpired:
                    pass
        wall = time.monotonic() - start
    if proc.returncode:
        sys.exit(f"{label} failed, inspect {log} and the run reports")
    run = json.loads((log if loop else folder / "summary.json").read_text())
    run.setdefault("run_dir", str(folder))
    if run["errors"] or not run["suites"]:
        sys.exit(f"invalid run: {label}")
    cases = outcomes(run)
    row = {"run": label, "run_dir": run["run_dir"], "wall_s": round(wall, 3),
           "build_s": run["build_seconds"], "sampled_peak_mib": peak,
           "executed": sum(v == "passed" for v in cases.values()), "tests": len(cases)}
    print(row, flush=True)
    return row, run["apks"], cases


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path, help="current full-suite plan")
    parser.add_argument("candidate", type=Path, help="same suites and APKs with class shards")
    parser.add_argument("--before", type=Path, default=PIPELINE, help="optional older pipeline.py")
    parser.add_argument("--apksim", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="fresh scratch directory")
    parser.add_argument("--jobs", type=int, required=True)
    parser.add_argument("--gradle", default="./gradlew")
    parser.add_argument("--gradle-arg", action="append", default=[])
    parser.add_argument("--pairs", type=int, default=3)
    args = parser.parse_args()
    if args.pairs < 1 or args.jobs < 1:
        parser.error("jobs and pairs must be positive")
    args.out = args.out.resolve()
    args.out.mkdir(mode=0o700, parents=True)
    os.environ["APKSIM_HOME"] = str(args.out / "state")
    _, apks, expected = measure(args, "warmup", args.reference, False)
    write_inventories(args.out / "executed", expected)
    runs = {"reference": [], "candidate": []}
    for i in range(args.pairs):
        for mode in list(runs)[::1 if i % 2 == 0 else -1]:
            label = mode + str(i)
            row, current, cases = measure(args, label, getattr(args, mode), mode == "candidate")
            if current != apks:
                sys.exit(f"{label}: APKs changed since warmup")
            if cases != expected:
                changed = cases.items() ^ expected.items()
                sys.exit(f"{label}: different test outcomes since warmup, including {min(changed)}")
            runs[mode].append(row)
            (args.out / "runs.json").write_text(json.dumps(runs, indent=2) + "\n")
    for mode, rows in runs.items():
        print(mode, {k: statistics.median(r[k] for r in rows)
                     for k in ("wall_s", "build_s", "sampled_peak_mib")})


if __name__ == "__main__":
    main()
