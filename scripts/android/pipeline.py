#!/usr/bin/env python3
"""Overlap APK production and full, headless APKSim runs. See docs/android-pipeline.md."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import hashlib
import json
import math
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
        if "test" not in suite or suite.keys() - {"app", "test", "shards", "class_shards", "priority", "required_ids"}:
            raise ValueError(f"{name}: expected test, optional app, shards or class_shards, priority and required_ids")
        if "class_shards" in suite and "shards" in suite:
            raise ValueError(f"{name}: choose either class_shards or shards")
        mode = "class_shards" if "class_shards" in suite else "shards"
        for key, default in ((mode, 1), ("priority", 0)):
            if type(suite.setdefault(key, default)) is not int:
                raise ValueError(f"{name}: {key} must be an integer")
        if not 1 <= suite[mode] <= jobs:
            raise ValueError(f"{name}: {mode} must be between 1 and --jobs")
        suite["slots"] = suite[mode]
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


def schedule(plan, previous):
    """Use history only to order ready work, never to decide which tests to run."""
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


def failed(case):
    return (case.find("failure") is not None or case.find("error") is not None
            or case.find("./properties/property[@name='apksim.shared_failure']") is not None)


def failed_ids(path):
    """A nonzero driver exit can still leave useful diagnostics for an agent."""
    try:
        report = ET.parse(path)
        return [c.attrib["classname"] + "#" + c.attrib["name"] for c in report.iter("testcase") if failed(c)]
    except (OSError, ET.ParseError, LookupError, ValueError):
        return []


def report_cases(root):
    cases = list(root.iter("testcase"))
    if root.find("testsuite") is not None or root.find("error") is not None or root.find("failure") is not None:
        raise ValueError("unexpected APKSim report structure")
    skipped = sum(c.find("skipped") is not None for c in cases)
    if (root.tag != "testsuite" or int(root.get("tests", -1)) != len(cases)
            or int(root.get("skipped", 0)) != skipped
            or int(root.get("failures", -1)) or int(root.get("errors", 0))):
        raise ValueError("failed or incomplete APKSim report")
    return cases


def check_report(path, expected, required=frozenset(), ignored=frozenset(), durations=None):
    cases = report_cases(ET.parse(path).getroot())
    seen, ran = set(), set()
    for case in cases:
        key = case.attrib["classname"] + "#" + case.attrib["name"]
        if key in seen:
            raise ValueError(f"duplicate result for {key}")
        seen.add(key)
        if case.find("skipped") is None:
            ran.add(key)
        if failed(case):
            raise ValueError(f"failure in {key}")
        if durations is not None:
            try:
                seconds = float(case.get("time", "0"))
            except ValueError:
                continue
            if math.isfinite(seconds):
                durations[case.attrib["classname"]] += max(0.001, seconds)
    if not ran:
        raise ValueError("empty or all-skipped APKSim report")
    listed = expected | ignored
    if seen != listed or not ran <= expected:
        raise ValueError(f"inventory drift: {len(listed - seen)} missing, "
                         f"{len(seen - listed)} unexpected, {len(ran & ignored)} ignored tests ran")
    if not required <= ran:
        raise ValueError(f"{len(required - ran)} required tests did not execute")
    return {"tests": len(seen), "skipped": len(seen - ran)}


def named_groups(ids, slots, timings):
    """Keep class fixtures and method order intact. History only weights current names."""
    # Nested classes can be children of a suite runner. Leave them and unusual
    # display names in the default APK scan instead of naming them as entry points.
    names = (t.split("#", 1)[0] for t in ids)
    counts = Counter(c for c in names if re.fullmatch(r"[\w.]+", c))
    if slots == 1 or len(counts) < 2:
        return []
    groups = [[] for _ in range(min(slots, len(counts)))]
    loads = [0.0] * len(groups)
    known = {c: t for c, t in timings.items() if c in counts and isinstance(t, (int, float))
             and math.isfinite(t) and t > 0}
    per_test = sum(known.values()) / sum(counts[c] for c in known) if known else 1
    weights = {c: known.get(c, per_test * count) for c, count in counts.items()}
    for name in sorted(counts, key=lambda c: (-weights[c], c)):
        index = min(range(len(groups)), key=loads.__getitem__)
        groups[index].append(name)
        loads[index] += weights[name]
    # Group zero also runs any class absent from discovery, including ignored classes.
    # Leave room for the launcher prefix under the usual 128 KiB argument limit.
    if sum(len(c.encode()) + 1 for group in groups[1:] for c in group) > 96000:
        return []
    return groups[1:]


@dataclass
class SuiteRun:
    apksim: Path
    app: Path
    test: Path
    folder: Path
    env: dict

    def discover(self, options=(), prefix=""):
        cmd = [self.apksim / "apksim", *HEADLESS, "--instrument", self.test,
               "-e", "log", "true", "-e", "apksimListIgnored", "true", *options, self.app]
        path = self.folder / (prefix + "listing.txt")
        with path.open("wb") as ids, (self.folder / (prefix + "discovery.log")).open("wb") as log:
            return subprocess.run(cmd, env=self.env, stdout=ids, stderr=log).returncode

    def partition(self, expected, ignored, slots, timings):
        groups = named_groups(expected, slots, timings)
        if not groups:
            return [[]]
        # A custom JUnit runner can ignore notClass. Probe the remaining shard
        # before execution so we don't also send its classes to another process.
        named = [c for group in groups for c in group]
        if self.discover(["-e", "notClass", ",".join(named)], "remainder-"):
            raise ValueError("remainder discovery failed")
        skipped = set()
        kept = LISTING_IDS((self.folder / "remainder-listing.txt").read_text().splitlines(), skipped)
        moved = set(named) - {t.partition("#")[0] for t in kept | skipped}
        # A partial class or a different inventory is unsafe to split.
        remainder = {t for t in expected | ignored if t.partition("#")[0] not in moved}
        if not moved or (kept | skipped) != remainder:
            return [[]]
        selectors = [",".join(c for c in group if c in moved) for group in groups]
        return [["-e", "notClass", ",".join(sorted(moved))]] + [
            ["-e", "class", selector] for selector in selectors if selector
        ]

    def instrument(self, folder, options):
        folder.mkdir(exist_ok=True)
        # Keep recursive XML collectors from counting both a successful shard and its merged suite.
        report = folder / ("junit.xml" if folder == self.folder else "junit.xml.part")
        cmd = [sys.executable, self.apksim / "scripts/instrument.py", self.app, self.test,
               "--xml", report, *options, "--", *HEADLESS]
        with (folder / "run.log").open("wb") as log:
            return subprocess.run(cmd, env=self.env, stdout=log, stderr=log).returncode

    def run_classes(self, filters, report):
        parts = [self.folder / f"part-{i}" for i in range(len(filters))]
        with ThreadPoolExecutor(len(parts)) as pool:
            exits = list(pool.map(self.instrument, parts, filters))
        if any(exits):
            raise ValueError(f"class shard exits {exits}")
        root = ET.Element("testsuite", name="apksim", failures="0")
        for part, (_, mode, selector) in zip(parts, filters):
            cases = report_cases(ET.parse(part / "junit.xml.part").getroot())
            names = set(selector.split(","))
            if not cases or any((case.attrib["classname"] in names) != (mode == "class") for case in cases):
                raise ValueError(f"unexpected test assignment in {part.name}")
            root.extend(cases)
        root.set("tests", str(len(root)))
        root.set("skipped", str(sum(c.find("skipped") is not None for c in root)))
        ET.ElementTree(root).write(report, encoding="utf-8", xml_declaration=True)

    def run(self, suite, listing, timings, durations):
        ignored = set()
        path = self.folder / "listing.txt"
        report = self.folder / "junit.xml"
        if "class_shards" in suite:
            # A broken listing cannot authorize any partition. Still run everything for diagnostics.
            try:
                code = self.discover()
                if code:
                    raise ValueError(f"discovery exit {code}")
                expected = LISTING_IDS(path.read_text().splitlines(), ignored)
                filters = self.partition(expected, ignored, suite["class_shards"], timings)
            except (OSError, ValueError):
                self.instrument(self.folder, [])
                raise
            if len(filters) > 1:
                # Publish a merged XML file only after verifying the combined inventory.
                report = self.folder / "merged.xml.part"
                self.run_classes(filters, report)
            else:
                code = self.instrument(self.folder, [])
                if code:
                    raise ValueError(f"test exit {code}")
        else:
            if listing is None:
                code = self.discover()
            options = ["--shards", str(suite["shards"])] if suite["shards"] > 1 else []
            run = self.instrument(self.folder, options)
            if listing is not None:
                code = listing.result()
            if run or code:
                raise ValueError(f"discovery exit {code}, test exit {run}")
            expected = LISTING_IDS(path.read_text().splitlines(), ignored)
        result = check_report(report, expected, suite.get("required_ids", frozenset()), ignored, durations)
        if "class_shards" in suite:
            if len(filters) > 1:
                report.replace(self.folder / "junit.xml")
            result["class_shards"] = len(filters)
        return result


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


def replay_apks(path, cache, bindings, producers):
    """Pin a trusted build's exact suite, producer and APK bytes, independent of this checkout."""
    prior = json.loads(path.read_text(), object_pairs_hook=unique)
    if (not isinstance(prior, dict) or prior.get("build_mode") != "gradle"
            or type(prior.get("build_exit")) is not int or prior["build_exit"] != 0
            or prior.get("errors") != [] or prior.get("apk_inputs") != bindings):
        raise ValueError("replay requires a successful Gradle summary with the same suites and APK producers")
    hashes = prior.get("apks")
    if not isinstance(hashes, dict) or set(hashes) != {str(p) for p in producers}:
        raise ValueError("replay APK inventory does not match the plan")
    apks = {}
    for source in producers:
        key = hashes[str(source)]
        if not isinstance(key, str) or not re.fullmatch("[a-f0-9]{64}", key):
            raise ValueError(f"invalid replay digest for {source}")
        target = cache / (key + ".apk")
        if (target.is_symlink() or not target.is_file() or not target.stat().st_size
                or digest(target) != key):
            raise ValueError(f"missing or corrupt replay APK for {source}")
        apks[source] = target
    return apks


def run_pipeline(args, plan, producers):
    start = time.monotonic()

    def elapsed():
        return round(time.monotonic() - start, 3)

    events = args.out / "events"
    events.mkdir()
    (args.out / "reports").mkdir()
    cache = (args.apk_cache or args.out / "apks").resolve()
    cache.mkdir(mode=0o700, parents=True, exist_ok=True)
    home = Path(os.environ.get("APKSIM_HOME") or (args.loop or args.out) / "state").resolve()
    home.mkdir(mode=0o700, parents=True, exist_ok=True)
    env = dict(os.environ, APKSIM_STANDBY="0", APKSIM_NO_TRAIN="1", APKSIM_HOME=str(home))
    previous = {}
    if args.history:
        previous = json.loads(args.history.read_text(), object_pairs_hook=unique).get("suites", {})
    order = schedule(plan, previous)
    tasks = list(dict.fromkeys(producers.values()))
    cmd = [args.gradle, *args.gradle_arg]
    if args.shared_build_cache:
        shared = args.shared_build_cache.resolve()
        shared.mkdir(mode=0o700, parents=True, exist_ok=True)
        if "--build-cache" not in args.gradle_arg:
            cmd.append("--build-cache")
        cmd.append(f"-Daxiom.apk.buildCache={shared}")
    if args.fresh_inputs:
        # Timestamp-preserving edits can fool both the daemon VFS and persisted file hashes.
        cmd.extend(["--no-watch-fs", "--project-cache-dir", args.out.resolve() / "gradle-project"])
    cmd.extend(["-I", HERE / "apk-ready.init.gradle.kts", "-Daxiom.apk.tasks=" + ",".join(tasks), *tasks])
    results = {name: {} for name in plan}
    summary = {"suites": results, "errors": [], "jobs": args.jobs, "after_build": args.after_build}
    bindings = {name: {role: [producers[s[role]], str(s[role])] for role in ("app", "test")}
                for name, s in plan.items()}
    summary["apk_inputs"] = bindings
    apks, active, waiting, declarations = {}, {}, set(plan), {}
    if args.replay_apks:
        summary.update(replay_of=str(args.replay_apks.resolve()), build_seconds=0, build_exit=None)
        apks = replay_apks(args.replay_apks, cache, bindings, producers)

    def progress(name, text):
        print(f"{elapsed():.3f}s {name}: {text}", file=sys.stderr if args.loop else sys.stdout, flush=True)

    durations = {name: Counter() for name in plan}

    def execute(name, run, listing):
        results[name]["start"] = elapsed()
        progress(name, "started")
        try:
            timings = previous.get(name, {}).get("class_seconds", {})
            return run.run(plan[name], listing, timings, durations[name])
        finally:
            results[name]["end"] = elapsed()

    with (args.out / "build.log").open("wb") as log, ThreadPoolExecutor(args.jobs) as workers:
        build = None
        if args.replay_apks:
            progress("replay", "testing pinned APKs only, checkout changes are not built")
        else:
            build = subprocess.Popen(cmd, env=dict(os.environ, AXIOM_APK_EVENTS=str(events.resolve())),
                                     stdout=log, stderr=subprocess.STDOUT)
        try:
            while True:
                code = build.poll() if build else 0
                if code is not None and "build_exit" not in summary:
                    summary["build_seconds"] = elapsed()
                    summary["build_exit"] = code
                    if code:
                        summary["errors"].append(f"Gradle exit {code}")
                        waiting.clear()
                if build:
                    ready_apks(events, producers, apks, cache, declarations)
                for name, (future, listing) in list(active.items()):
                    if not future.done() or (listing is not None and not listing.done()):
                        continue
                    del active[name]
                    result = results[name]
                    try:
                        result.update(future.result())
                        state = f"{result['tests']} results, {result['skipped']} skipped"
                    except Exception as error:
                        state = result["error"] = str(error)
                        summary["errors"].append(f"{name}: {error}")
                        folder = args.out / "reports" / name
                        paths = sorted(folder.glob("part-*/junit.xml.part")) or [folder / "junit.xml"]
                        result["failed_ids"] = [t for p in paths for t in failed_ids(p)]
                    progress(name, state)
                if code is not None or not args.after_build:
                    free = args.jobs - sum(plan[n]["slots"] for n in active)
                    free -= sum(1 for _, listing in active.values() if listing and not listing.done())
                    batch = []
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
                        if suite["slots"] > free:
                            continue
                        waiting.remove(name)
                        free -= suite["slots"]
                        batch.append(name)
                    # Keep --out discovery sequential within each suite. In loop mode
                    # only use slots left over after scheduling ready suites.
                    for name in batch:
                        app, test = (apks[plan[name][k]] for k in ("app", "test"))
                        folder = args.out / "reports" / name
                        folder.mkdir()
                        run = SuiteRun(args.apksim, app, test, folder, env)
                        listing = None
                        if args.loop and free and "class_shards" not in plan[name]:
                            listing = workers.submit(run.discover)
                            free -= 1
                        results[name]["parallel_discovery"] = listing is not None
                        active[name] = workers.submit(execute, name, run, listing), listing
                if code is not None and not waiting and not active:
                    break
                time.sleep(0.05)
        finally:
            if build and build.poll() is None:
                build.terminate()
                build.wait()
    summary["apks"] = {str(source): target.stem for source, target in apks.items()}
    expected = {s: t.stem for s, t in apks.items()} if build else {}
    expected.update({t: t.stem for t in apks.values()})
    for path, key in expected.items():
        if (not path.is_file() or (path not in declarations and path.is_symlink()) or digest(path) != key
                or path in declarations and not is_output(path.resolve(), declarations[path])):
            summary["errors"].append(f"{path} changed after publication")
    if args.loop:
        history = {}
        for name, result in results.items():
            last = previous.get(name, {}).get("class_seconds", {})
            history[name] = dict(result, class_seconds=durations[name] if "tests" in result else last)
        pending = args.out / "history.tmp"
        pending.write_text(json.dumps({"suites": history}))
        pending.replace(args.loop / "history.json")
    summary["wall_seconds"] = elapsed()
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path)
    parser.add_argument("--apksim", required=True, type=Path, help="APKSim distribution root")
    output = parser.add_mutually_exclusive_group(required=True)
    output.add_argument("--out", type=Path, help="new directory for this run")
    output.add_argument("--loop", type=Path, help="reuse local caches, create a fresh run and print JSON on stdout")
    parser.add_argument("--history", type=Path, help="previous summary.json to prioritize failures and long suites")
    parser.add_argument("--apk-cache", type=Path, help="optional trusted local APK store")
    reuse = parser.add_mutually_exclusive_group()
    reuse.add_argument("--shared-build-cache", type=Path, metavar="DIR",
                       help="enable Gradle task output reuse across trusted checkouts using DIR")
    reuse.add_argument("--replay-apks", type=Path, metavar="SUMMARY",
                       help="--loop only: retest the pinned APKs from a successful build without building this checkout")
    parser.add_argument("--fresh-inputs", action="store_true",
                        help="use fresh Gradle file hashes for edits preserving timestamps, keeping build cache hits")
    parser.add_argument("--gradle", default="./gradlew")
    parser.add_argument("--gradle-arg", action="append", default=[])
    parser.add_argument("--jobs", type=int, default=1, help="maximum concurrent APKSim slots, including discovery")
    parser.add_argument("--after-build", action="store_true", help="wait for Gradle before testing")
    args = parser.parse_args()
    if args.replay_apks and (not args.loop or args.gradle_arg or args.gradle != "./gradlew" or args.after_build
                             or args.fresh_inputs):
        parser.error("--replay-apks requires --loop and cannot use Gradle options or --after-build")
    if args.fresh_inputs and any(a.split("=")[0] in ("--project-cache-dir", "--watch-fs") for a in args.gradle_arg):
        parser.error("--fresh-inputs conflicts with --project-cache-dir and --watch-fs")
    if args.shared_build_cache and "--no-build-cache" in args.gradle_arg:
        parser.error("--shared-build-cache conflicts with --no-build-cache")
    args.apksim = args.apksim.resolve()
    try:
        plan, producers = load_plan(args.plan, args.jobs)
        if args.loop:
            args.loop = args.loop.resolve()
            args.loop.mkdir(mode=0o700, parents=True, exist_ok=True)
            args.out = Path(tempfile.mkdtemp(prefix="run-", dir=args.loop))
            args.apk_cache = args.apk_cache or args.loop / "apks"
            history = args.loop / "history.json"
            if not args.history and history.is_file():
                args.history = history
        else:
            args.out.mkdir(mode=0o700, parents=True)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    try:
        summary = run_pipeline(args, plan, producers)
    except (OSError, ValueError) as error:
        summary = {"errors": [str(error)]}
    summary["build_mode"] = "replay" if args.replay_apks else "gradle"
    summary["fresh_inputs"] = args.fresh_inputs
    summary["run_dir"] = str(args.out.resolve())
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    if args.loop:
        print(json.dumps(summary))
    for error in summary["errors"]:
        print(error, file=sys.stderr)
    return int(bool(summary["errors"]))


if __name__ == "__main__":
    sys.exit(main())
