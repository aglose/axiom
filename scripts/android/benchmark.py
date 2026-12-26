#!/usr/bin/env python3
"""Matched local check of scheduling overhead and overlap with real APKSim fixtures."""
import argparse
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys
import time

PIPELINE = Path(__file__).resolve().with_name("pipeline.py")

# Real instrumented tests. The fixed late producer models availability skew, not AGP build cost.
BUILD = """
subprojects {
    def fixture = name + "-fixture"
    def dir = new File(System.getenv("FIXTURES"), fixture)
    def appFile = new File(dir, fixture + ".apk")
    def testFile = new File(dir, fixture + "-test.apk")
    def appOutput = layout.buildDirectory.file("app.apk")
    def testOutput = layout.buildDirectory.file("test.apk")
    def waitMs = name == "manifest" ? 3500 : 0
    tasks.register("packageDebug") {
        inputs.files(appFile, testFile)
        outputs.files(appOutput, testOutput)
        outputs.upToDateWhen { false }
        doLast {
            Thread.sleep(waitMs)
            appOutput.get().asFile.bytes = appFile.bytes
            testOutput.get().asFile.bytes = testFile.bytes
        }
    }
}
"""


def rss(pid):
    # Sum RSS in the current process tree. Shared pages can count more than once.
    ps = subprocess.check_output(["ps", "-axo", "pid=,ppid=,rss="], text=True)
    children = {}
    for row in ps.splitlines():
        child, parent, kib = map(int, row.split())
        children.setdefault(parent, []).append((child, kib))
    total = 0
    queue = [pid]
    while queue:
        for child, kib in children.get(queue.pop(), ()):
            total += kib
            queue.append(child)
    return round(total / 1024, 1)


def measure(args, label, serial):
    cmd = [sys.executable, PIPELINE, "plan.json", "--gradle", args.gradle, "--apksim", args.apksim,
           "--apk-cache", "cache", "--out", label, "--jobs", "1", "--gradle-arg=--no-daemon",
           "--gradle-arg=--parallel", "--gradle-arg=--configuration-cache", "--gradle-arg=--offline"]
    if serial:
        cmd.append("--after-build")
    peak = 0
    with subprocess.Popen(cmd) as proc:
        while proc.poll() is None:
            peak = max(peak, rss(proc.pid))
            time.sleep(0.1)
    if proc.returncode:
        sys.exit(f"{label} failed, inspect {label}/summary.json")
    result = json.loads((Path(label) / "summary.json").read_text())
    suites = result["suites"]
    if sum(s["tests"] - s["skipped"] for s in suites.values()) != 9:
        sys.exit(f"expected nine non-skipped tests in {label}")
    return {"run": label, "wall_s": result["wall_seconds"], "build_s": result["build_seconds"],
            "first_suite_s": min(s["end"] for s in suites.values()), "sampled_peak_mib": peak}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apksim", type=Path, required=True, help="built APKSim source tree with testapks")
    parser.add_argument("--out", type=Path, required=True, help="fresh scratch directory")
    parser.add_argument("--gradle", default="gradle")
    parser.add_argument("--pairs", type=int, default=3)
    args = parser.parse_args()
    if args.pairs < 1:
        parser.error("at least one pair is required")
    args.apksim = args.apksim.resolve()
    args.out.mkdir(mode=0o700, parents=True)
    os.chdir(args.out)
    os.environ.update(FIXTURES=str(args.apksim / "testapks"), APKSIM_HOME=str(Path.cwd() / "state"))
    Path("settings.gradle").write_text('rootProject.name="overlap"\ninclude("replaced-class","manifest")\n')
    Path("build.gradle").write_text(BUILD)
    plan = {name: {role: [f":{name}:packageDebug", f"{name}/build/{role}.apk"] for role in ("app", "test")}
            for name in ("replaced-class", "manifest")}
    for name in plan:
        Path(name).mkdir()
    plan["replaced-class"]["priority"] = 1
    Path("plan.json").write_text(json.dumps(plan))
    measure(args, "warmup", False)
    runs = {"serial": [], "overlap": []}
    for i in range(args.pairs):
        for mode in list(runs)[::1 if i % 2 == 0 else -1]:
            runs[mode].append(measure(args, mode + str(i), mode == "serial"))
            Path("runs.json").write_text(json.dumps(runs, indent=2) + "\n")
    for mode, rows in runs.items():
        print(mode, {k: statistics.median(r[k] for r in rows) for k in rows[0] if k != "run"})


if __name__ == "__main__":
    main()
