#!/usr/bin/env python3
"""Overlap APK production and full, headless APKSim runs. See docs/android-pipeline.md."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
LISTING_IDS = runpy.run_path(str(HERE.parent / "promotion-inventory.py"))["listing_ids"]
HEADLESS = ["--headless", "--no-network"]


def unique(pairs):
    obj = {}
    for key, value in pairs:
        if key in obj:
            raise ValueError(f"duplicate key {key}")
        obj[key] = value
    return obj


def load_plan(path, jobs):
    plan = json.loads(path.read_text(), object_pairs_hook=unique)
    if type(plan) is not dict or not plan or jobs < 1:
        raise ValueError("supply at least one suite and a positive job count")
    producers = {}
    for name, suite in plan.items():
        if not re.fullmatch(r"[a-z0-9][a-z0-9_-]*", name) or type(suite) is not dict:
            raise ValueError(f"invalid suite {name}")
        if "test" not in suite or suite.keys() - {"app", "test", "shards", "priority", "required_ids"}:
            raise ValueError(f"{name}: expected test, optional app, shards, priority and required_ids")
        for key, default in (("shards", 1), ("priority", 0)):
            if type(suite.setdefault(key, default)) is not int:
                raise ValueError(f"{name}: {key} must be an integer")
        if not 1 <= suite["shards"] <= jobs:
            raise ValueError(f"{name}: shards must be between 1 and --jobs")
        if "required_ids" in suite:
            if type(suite["required_ids"]) is not str:
                raise ValueError(f"{name}: required_ids must be a file path")
            ids = Path(suite["required_ids"]).read_text().splitlines()
            if not ids or len(set(ids)) != len(ids) or any(not re.fullmatch(r"[^#]+#.+", t) for t in ids):
                raise ValueError(f"{name}: invalid required inventory")
            suite["required_ids"] = set(ids)
        suite.setdefault("app", suite["test"])
        for role in ("app", "test"):
            pair = suite[role]
            if (type(pair) is not list or len(pair) != 2 or not all(isinstance(x, str) for x in pair)
                    or not re.fullmatch(r"(:[A-Za-z0-9_.-]+)+", pair[0])):
                raise ValueError(f"{name}: {role} needs [absolute task path, relative APK path]")
            task, filename = pair
            source = Path(filename)
            if source.suffix != ".apk" or source.is_absolute() or ".." in source.parts:
                raise ValueError(f"{name}: invalid APK path {filename}")
            if producers.setdefault(source, task) != task:
                raise ValueError(f"ambiguous producers for {filename}")
            suite[role] = source
    return plan, producers


def schedule(plan, history):
    """Use history only to order ready work, never to decide which tests to run."""
    previous = {}
    if history:
        previous = json.loads(history.read_text(), object_pairs_hook=unique).get("suites", {})

    def rank(name):
        prior = previous.get(name, {})
        duration = prior.get("end", 0) - prior.get("start", 0)
        return -plan[name]["priority"], "error" not in prior, -duration, name

    return sorted(plan, key=rank)


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def snapshot(source, cache):
    """Use only APK bytes supplied by the successful producer, never a previous result."""
    key = digest(source)
    target = cache / (key + ".apk")
    if target.exists() and not target.is_symlink() and digest(target) == key:
        return target
    with tempfile.NamedTemporaryFile(dir=cache, delete=False) as tmp:
        stage = Path(tmp.name)
    try:
        shutil.copyfile(source, stage)
        if digest(stage) != key:
            raise ValueError(f"{source} changed during publication")
        stage.chmod(0o400)
        stage.replace(target)
        return target
    finally:
        stage.unlink(missing_ok=True)


def check_report(path, expected, required=frozenset()):
    root = ET.parse(path).getroot()
    cases = list(root.iter("testcase"))
    if root.find("testsuite") is not None or root.find("error") is not None or root.find("failure") is not None:
        raise ValueError("unexpected APKSim report structure")
    seen, ran = set(), set()
    for case in cases:
        key = case.attrib["classname"] + "#" + case.attrib["name"]
        if key in seen:
            raise ValueError(f"duplicate result for {key}")
        seen.add(key)
        if case.find("skipped") is None:
            ran.add(key)
        if (case.find("failure") is not None or case.find("error") is not None
                or case.find("./properties/property[@name='apksim.shared_failure']") is not None):
            raise ValueError(f"failure in {key}")
    if (root.tag != "testsuite" or not ran or int(root.get("tests", -1)) != len(cases)
            or int(root.get("skipped", 0)) != len(seen - ran)
            or int(root.get("failures", -1)) or int(root.get("errors", 0))):
        raise ValueError("empty, failed or incomplete APKSim report")
    if not expected <= seen or not ran <= expected:
        raise ValueError(f"inventory drift: {len(expected - seen)} missing, {len(ran - expected)} unexpected")
    if not required <= ran:
        raise ValueError(f"{len(required - ran)} required tests did not execute")
    return {"tests": len(seen), "skipped": len(seen - ran)}


def run_suite(args, name, suite, apks):
    app, test = (apks[suite[k]] for k in ("app", "test"))
    folder = args.out / "reports" / name
    folder.mkdir()
    report = folder / "junit.xml"
    listing = folder / "listing.txt"
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_NO_TRAIN="1")
    env.setdefault("APKSIM_HOME", str(args.out.resolve() / "state"))
    Path(env["APKSIM_HOME"]).mkdir(parents=True, exist_ok=True)
    with (folder / "run.log").open("wb") as log:
        with listing.open("wb") as ids:
            discovery = subprocess.run([args.apksim / "apksim", *HEADLESS, "--instrument", test,
                                        "-e", "log", "true", "-e", "apksimListIgnored", "true", app],
                                       env=env, stdout=ids, stderr=log)
        # Always run the whole suite, even when the independent inventory is incomplete.
        driver = [sys.executable, args.apksim / "scripts/instrument.py", app, test, "--xml", report]
        if suite["shards"] > 1:
            driver += ["--shards", str(suite["shards"])]
        run = subprocess.run([*driver, "--", *HEADLESS], env=env, stdout=log, stderr=log)
    if run.returncode or discovery.returncode:
        raise ValueError(f"discovery exit {discovery.returncode}, test exit {run.returncode}")
    expected = LISTING_IDS(listing.read_text().splitlines())
    return check_report(report, expected, suite.get("required_ids", frozenset()))


def is_output(path, roots):
    if path in roots:
        return True
    # Packaging tasks often declare a directory. Bind to the current AGP metadata,
    # never a stray old APK in a directory that also contains newer outputs.
    if not any(path.is_relative_to(root) for root in roots):
        return False
    metadata = path.parent / "output-metadata.json"
    if not metadata.is_file():
        return False
    manifest = json.loads(metadata.read_text(), object_pairs_hook=unique)
    outputs = manifest.get("elements") if isinstance(manifest, dict) else None
    return (isinstance(outputs, list) and len(outputs) == 1 and isinstance(outputs[0], dict)
            and outputs[0].get("outputFile") == path.name)


def ready_apks(events, producers, apks, cache, declarations):
    for marker in sorted(events.glob("*.ready")):
        task, *outputs = marker.read_text().splitlines()
        roots = [Path(p).resolve() for p in outputs if p]
        for source, producer in producers.items():
            if producer != task:
                continue
            if source in apks:
                raise ValueError(f"duplicate publication of {source}")
            path = source.resolve(strict=True)
            if (not path.is_file() or not path.stat().st_size or not path.is_relative_to(Path.cwd())
                    or not is_output(path, roots)):
                raise ValueError(f"{source} is not a declared output of {task}")
            declarations[source] = roots
            apks[source] = snapshot(source, cache)
        marker.unlink()


def run_pipeline(args, plan, producers):
    start = time.monotonic()

    def elapsed():
        return round(time.monotonic() - start, 3)

    events = args.out / "events"
    events.mkdir()
    (args.out / "reports").mkdir()
    cache = (args.apk_cache or args.out / "apks").resolve()
    cache.mkdir(mode=0o700, parents=True, exist_ok=True)
    order = schedule(plan, args.history)
    tasks = list(dict.fromkeys(producers.values()))
    cmd = [args.gradle, *args.gradle_arg, "-I", HERE / "apk-ready.init.gradle.kts",
           "-Daxiom.apk.tasks=" + ",".join(tasks), *tasks]
    results = {name: {} for name in plan}
    summary = {"suites": results, "errors": [], "jobs": args.jobs, "after_build": args.after_build}
    apks, active, waiting, declarations = {}, {}, set(plan), {}

    def execute(name, artifacts):
        results[name]["start"] = elapsed()
        print(f"{elapsed():.3f}s {name}: started", flush=True)
        try:
            return run_suite(args, name, plan[name], artifacts)
        finally:
            results[name]["end"] = elapsed()

    with (args.out / "build.log").open("wb") as log, ThreadPoolExecutor(args.jobs) as workers:
        build = subprocess.Popen(cmd, env=dict(os.environ, AXIOM_APK_EVENTS=str(events.resolve())),
                                 stdout=log, stderr=subprocess.STDOUT)
        try:
            while True:
                code = build.poll()
                if code is not None and "build_exit" not in summary:
                    summary["build_seconds"] = elapsed()
                    summary["build_exit"] = code
                    if code:
                        summary["errors"].append(f"Gradle exit {code}")
                        waiting.clear()
                ready_apks(events, producers, apks, cache, declarations)
                for name, future in list(active.items()):
                    if not future.done():
                        continue
                    del active[name]
                    result = results[name]
                    try:
                        result.update(future.result())
                        state = f"{result['tests']} results, {result['skipped']} skipped"
                    except Exception as error:
                        state = result["error"] = str(error)
                        summary["errors"].append(f"{name}: {error}")
                    print(f"{elapsed():.3f}s {name}: {state}", flush=True)
                if code is not None or not args.after_build:
                    free = args.jobs - sum(plan[n]["shards"] for n in active)
                    for name in order:
                        if name not in waiting:
                            continue
                        suite = plan[name]
                        if suite["app"] not in apks or suite["test"] not in apks:
                            if code is not None:
                                summary["errors"].append(f"{name}: missing successful producer")
                                waiting.remove(name)
                            continue
                        results[name].setdefault("ready", elapsed())
                        if suite["shards"] > free:
                            continue
                        waiting.remove(name)
                        free -= suite["shards"]
                        active[name] = workers.submit(execute, name, dict(apks))
                if code is not None and not waiting and not active:
                    break
                time.sleep(0.05)
        finally:
            if build.poll() is None:
                build.terminate()
                build.wait()
    summary["apks"] = {str(source): target.stem for source, target in apks.items()}
    expected = {s: t.stem for s, t in apks.items()}
    expected.update({t: t.stem for t in apks.values()})
    for path, key in expected.items():
        if (not path.is_file() or digest(path) != key
                or path in declarations and not is_output(path.resolve(), declarations[path])):
            summary["errors"].append(f"{path} changed after publication")
    summary["wall_seconds"] = elapsed()
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path)
    parser.add_argument("--apksim", required=True, type=Path, help="APKSim distribution root")
    parser.add_argument("--out", required=True, type=Path, help="new directory for this run")
    parser.add_argument("--history", type=Path, help="previous summary.json to prioritize failures and long suites")
    parser.add_argument("--apk-cache", type=Path, help="optional trusted local APK store")
    parser.add_argument("--gradle", default="./gradlew")
    parser.add_argument("--gradle-arg", action="append", default=[])
    parser.add_argument("--jobs", type=int, default=1, help="maximum total shards")
    parser.add_argument("--after-build", action="store_true", help="wait for Gradle before testing")
    args = parser.parse_args()
    args.apksim = args.apksim.resolve()
    try:
        plan, producers = load_plan(args.plan, args.jobs)
        args.out.mkdir(mode=0o700, parents=True)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    try:
        summary = run_pipeline(args, plan, producers)
    except (OSError, ValueError) as error:
        summary = {"errors": [str(error)]}
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    for error in summary["errors"]:
        print(error, file=sys.stderr)
    return int(bool(summary["errors"]))


if __name__ == "__main__":
    sys.exit(main())
