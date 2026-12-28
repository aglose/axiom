#!/usr/bin/env python3
"""Compares Axiomatic with Develocity Predictive Test Selection on a private project.

  pts.py plan --repo CHECKOUT --tasks :app:test,:lib:test --compile testClasses --out plan.json
  audit.py plan.json --work DIR --changes --arms full,axiom-gradle --third pts '<Gradle with PTS>'
  pts.py share --work DIR --out share.json

plan picks past commits to take back. share turns the audit's report into numbers. Only share.json may leave
the machine: plan.json and everything in DIR name classes, files and commits. See PTS.md.
"""
import argparse, json, os, re, subprocess, sys, tempfile
from pathlib import Path
from audit import reverse_patch

TEST = re.compile(r"(^|/)src/[^/]*[tT]est[^/]*/")
BUILD = re.compile(r"\.gradle(\.kts)?$|(^|/)(gradle\.properties|[^/]*\.versions\.toml|gradle\.lockfile)$|(^|/)(buildSrc|build-logic)/")
SOURCE = re.compile(r"\.(kt|java|groovy|scala)$")
RESOURCE = re.compile(r"(^|/)src/[^/]+/(res|resources|assets)/")
KINDS = ("source", "resource", "test", "build", "mixed", "control")
RESULTS = ("missed", "failures caught", "no new failure", "does not compile", "does not apply")
ARMS = ("full", "axiom-gradle", "axiom-run", "pts")
PROFILES = ("conservative", "standard", "fast", "unknown")
# Why a test is selected: the first part of a reason of `axiomatic select --verbose`
REASONS = ("TASK", "TASK_RES", "M", "H", "S", "C", "F", "R", "RES", "FILE", "DIR", "TREE", "TYPE", "SVC", "ENV", "NEW_TEST", "NEW_TASK_MEMBER",
           "MODIFIED_UNWITNESSED_TEST", "NEVER_RECORDED", "UNTRACED_CLASS", "UNSEALED", "PREVIOUSLY_FAILED", "EMPTY_WITNESS", "OTHER")
# TaskEnvironmentAnalysis.ChangeCategory: what changed in the environment of a test task
CATEGORIES = ("NO_BASELINE_METADATA", "INVALID_BASELINE_METADATA", "LAUNCH_CONFIG", "MISSING_CLASSPATH_ENTRIES",
              "CLASSPATH_STRUCTURE", "EXTERNAL_JAR", "R_JAR_SCHEMA", "RESOURCE_DIR",
              "UNIT_TEST_CONFIG", "ANDROID_RESOURCE_APK", "FULL_CONTENT_ENTRY", "JAR_MANIFEST",
              "JAR_RESOURCES", "JAR_UNVERIFIED_BYTES", "JAR_INVENTORY", "CLASSES_DIR_RESOURCES",
              "CLASSES_DIR_UNVERIFIED_BYTES", "CLASSES_DIR_INVENTORY")
PTS_LINE = re.compile(r"Predictive Test Selection.*?(\d+) of (\d+) test classes selected", re.I)


def git(repo, *args, **more):
    return subprocess.run(["git", *args], cwd=repo, check=True, text=True, stdout=subprocess.PIPE, **more).stdout


def kind_of(files):
    """What a commit changes. None: nothing that a unit test could notice."""
    kinds = {"test" if TEST.search(f) else "build" if BUILD.search(f) else "resource" if RESOURCE.search(f)
             else "source" if SOURCE.search(f) else None for f in files} - {None}
    if len(kinds) > 1:
        kinds.discard("test")
    return kinds.pop() if len(kinds) == 1 else "mixed" if kinds else None


def applies(repo, base, commit, keep_tests):
    with tempfile.TemporaryDirectory() as tmp:
        env = {**os.environ, "GIT_INDEX_FILE": str(Path(tmp) / "index")}
        subprocess.run(["git", "read-tree", base], cwd=repo, env=env, check=True)
        return not subprocess.run(["git", "apply", "--cached", "-"], cwd=repo, env=env, stderr=subprocess.DEVNULL,
                                  input=reverse_patch(repo, commit, keep_tests)).returncode


def plan(args):
    repo = git(args.repo, "rev-parse", "--show-toplevel").strip()
    base = git(repo, "rev-parse", args.base + "^{commit}").strip()
    counts = {}
    # Nothing changed: whatever this selects, apart from tests that always run, comes from the build and not from an edit
    changes = [{"id": "change-000", "kind": "control", "edits": [], "files": 0}]
    # Not the newest commit: without it the tree is one that CI has built, and PTS may know its results
    for commit in git(repo, "rev-list", "--first-parent", f"--max-count={args.history}", base + "~1").split():
        if len(changes) > args.count:
            break
        if subprocess.run(["git", "rev-parse", "-q", "--verify", commit + "^1"], cwd=repo, stdout=subprocess.DEVNULL).returncode:
            break
        files = [f for f in git(repo, "diff", "--name-only", "--no-renames", "-z", commit + "^1", commit).split("\0") if f]
        kind = kind_of(files)
        # Most changes should be code, as most pull requests are
        if not kind or len(files) > args.max_files or kind in ("test", "build", "resource") and counts.get(kind, 0) >= max(1, args.count // 6):
            continue
        if not applies(repo, base, commit, kind != "test"):
            continue
        counts[kind] = counts.get(kind, 0) + 1
        changes.append({"id": f"change-{len(changes):03d}", "kind": kind, "revert": commit, "files": len(files)})
    config = {"name": "private", "url": repo, "sha": base, "gradle": args.gradle.split(), "compile": args.compile.split(","),
              "tasks": args.tasks.split(","), "changes": changes}
    if args.exclude:
        config["exclude"] = args.exclude.split(",")
    if args.target:
        config["target"] = args.target
    Path(args.out).write_text(json.dumps(config, indent=1))
    print(f"1 control and {len(changes) - 1} changes {counts}. {args.out} names commits: keep it on this machine.")
    return 0 if counts else 1


def version(text):
    found = re.search(r"\b\d{1,4}(\.\d{1,4}){1,3}\b", text or "")
    return found[0] if found else None


def pts_classes(work, step, arm):
    """Classes that PTS says it selected, and out of how many. None: its log does not say that it selected."""
    log = Path(work) / "logs" / step / (arm + ".log")
    found = PTS_LINE.findall(log.read_text(errors="replace")) if log.is_file() else []
    return [sum(int(row[i]) for row in found) for i in (0, 1)] if found else None


def causes(work, step):
    """How many tests each kind of reason selects, and what invalidated whole test tasks. A test can have several reasons."""
    log = Path(work) / "logs" / step / "select.log"
    out = {"reasons": {}, "tasksInvalidated": 0, "tasksNarrowed": 0, "onlyByTask": 0, "taskChanges": {}}
    for line in log.read_text(errors="replace").splitlines() if log.is_file() else []:
        if run := re.match(r"  -> RUN .*?  \[(.*)\]$", line):
            # The log has the first three reasons of a test
            kinds = {r if r in REASONS else "OTHER" for r in (re.match(r"\w*", part)[0] for part in run[1].split(", "))}
            for kind in kinds:
                out["reasons"][kind] = out["reasons"].get(kind, 0) + 1
            out["onlyByTask"] += kinds <= {"TASK", "TASK_RES"}
        elif task := re.match(r"  \* TASK:.* \[(INVALIDATED|NARROWED)\] ", line):
            out["tasksInvalidated" if task[1] == "INVALIDATED" else "tasksNarrowed"] += 1
        elif (change := re.match(r"      - ([A-Z_]+)\b", line)) and change[1] in CATEGORIES:
            out["taskChanges"][change[1]] = out["taskChanges"].get(change[1], 0) + 1
    return out


def share(report, plan_files, classes, why=lambda step: {}):
    """Numbers and fixed words only. Everything is built up from known fields, nothing is copied through."""
    base = report.get("baseline", {})
    third = report["third"][1] if report.get("third") else ""
    profile = re.search(r"pts\.profile=(\w+)", third)
    profile = profile[1].lower() if profile else "unknown"
    steps = []
    for number, step in enumerate(report["steps"], 1):
        result = next((r for r in RESULTS if step["result"].startswith(r)), None)
        row = {"change": number, "kind": step["kind"] if step["kind"] in KINDS else "mixed", "result": result,
               "testsKept": bool(step.get("testsKept")), "files": int(plan_files.get(step["id"], 0))}
        steps.append(row)
        if "arms" not in step:
            continue
        row.update(tests=int(step["tests"]), newFailures=len(step["newFailures"]), flaky=len(step["flaky"]), compileMs=int(step["compileMs"]),
                   axiomSelected=int(step["selected"]), axiomAlways=int(step["selectedAlways"]), axiomSelectMs=int(step["selectMs"]),
                   axiomFallback=bool(step["fallback"]), axiomNotSelected=len(step["missed"]), why=why(step["id"]), arms={})
        for name, arm in step["arms"].items():
            label = name if name in ARMS else "pts"
            if arm is None:  # Axiomatic could not select: its result is its own attempt and then the full run
                arm = {**step["arms"]["full"], "ms": step["arms"]["full"]["ms"] + step["selectMs"]}
            row["arms"][label] = {"ms": int(arm["ms"]), "ran": int(arm["ran"]), "workMs": int(arm["workMs"]), "missed": len(arm["missed"]), "exit": int(arm["exit"])}
            if label == "pts":
                row["ptsClasses"] = classes(step["id"], name)
    shared = {"format": 1, "axiomatic": version(report.get("axiom")), "gradle": version(report.get("gradle")), "java": version(report.get("java")),
              "ptsProfile": profile if profile in PROFILES else "unknown",
              "baseline": {"tests": int(base.get("tests", 0)), "failing": len(base.get("failing", [])), "fullMs": int(base.get("ms", 0)),
                           "captureMs": int(base.get("captureMs", 0)), "usable": not base.get("error")}, "steps": steps}
    check(shared)
    return shared


def check(value, key=None):
    """The last gate: refuses to write any text that is not one of the fixed words or a version number."""
    if isinstance(value, dict):
        for k, v in value.items():
            if not re.fullmatch(r"[a-z][A-Za-z]*", k) and k not in ARMS + REASONS + CATEGORIES:
                raise ValueError("unexpected field name")
            check(v, k)
    elif isinstance(value, list):
        for v in value:
            check(v, key)
    elif isinstance(value, str) and value not in KINDS + RESULTS + PROFILES and not (
            key in ("axiomatic", "gradle", "java") and re.fullmatch(r"[\d.]{1,20}", value)):
        raise ValueError(f"unexpected text in field {key if key in ('kind', 'result') else '(unnamed)'}")


def table(shared):
    """One line per change, then where each tool had the smaller selection."""
    print(f"{'':>4} {'kind':<9}{'fail':>5}{'full s':>9}{'axiom s':>9}{'pts s':>9}{'axiom ran':>11}{'pts ran':>9}{'missed a/p':>12}")
    kinds, inactive = {}, 0
    for row in shared["steps"]:
        arms = row.get("arms", {})
        axiom, pts = arms.get("axiom-gradle") or arms.get("axiom-run"), arms.get("pts")
        if not axiom or not pts:
            print(f"{row['change']:>4} {row['kind']:<9} {row['result']}")
            continue
        active = row["ptsClasses"] is not None
        inactive += not active
        print(f"{row['change']:>4} {row['kind']:<9}{row['newFailures']:>5}{arms['full']['ms'] / 1000:>9.1f}{axiom['ms'] / 1000:>9.1f}{pts['ms'] / 1000:>9.1f}"
              f"{axiom['ran']:>11}{pts['ran']:>9}{axiom['missed']:>10}/{pts['missed']}{'' if active else '  PTS not confirmed'}{'  fallback' if row['axiomFallback'] else ''}")
        why = row.get("why") or {}
        if why.get("reasons"):
            print("       selected by " + ", ".join(f"{k} {n}" for k, n in sorted(why["reasons"].items(), key=lambda e: -e[1]))
                  + (f"; {why['onlyByTask']} only by TASK, after " + ", ".join(why["taskChanges"]) if why["taskChanges"] else ""))
        if row["kind"] == "control" and row["axiomSelected"] > row["axiomAlways"]:
            print("       Nothing changed, yet Axiomatic selected tests. Find out why before you compare anything.")
        if active and row["kind"] != "control":
            total = kinds.setdefault(row["kind"], [0, 0, 0, 0, 0])
            for i, n in enumerate((1, axiom["ms"] < pts["ms"], axiom["workMs"] < pts["workMs"], axiom["missed"], pts["missed"])):
                total[i] += n
    for kind, (n, faster, smaller, a, p) in sorted(kinds.items()):
        print(f"{kind}: {n} changes. Axiomatic faster in {faster}, less test time selected in {smaller}. Missed failures: Axiomatic {a}, PTS {p}")
    if inactive:
        print(f"{inactive} change(s) are not in the totals: the PTS log has no line that says what it selected. Check it before you trust them.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("plan")
    p.add_argument("--repo", default=".")
    p.add_argument("--base", default="HEAD", help="a commit of the default branch that CI has built")
    p.add_argument("--tasks", required=True, help="unit test tasks, full paths, separated by commas")
    p.add_argument("--compile", required=True, help="tasks that compile them")
    p.add_argument("--exclude", help="test tasks that must not run")
    p.add_argument("--target", choices=("android", "desktop"))
    p.add_argument("--gradle", default="./gradlew")
    p.add_argument("--count", type=int, default=30)
    p.add_argument("--history", type=int, default=500, help="commits to look through")
    p.add_argument("--max-files", type=int, default=50)
    p.add_argument("--out", required=True)
    s = commands.add_parser("share")
    s.add_argument("--work", required=True)
    s.add_argument("--plan", help="adds the number of files of each change")
    s.add_argument("--out", required=True)
    args = parser.parse_args()
    if args.command == "plan":
        return plan(args)
    work = Path(args.work)
    changes = json.loads(Path(args.plan).read_text())["changes"] if args.plan else []
    shared = share(json.loads((work / "report.json").read_text()), {c["id"]: c.get("files", 0) for c in changes},
                   lambda step, arm: pts_classes(work, step, arm), lambda step: causes(work, step))
    Path(args.out).write_text(json.dumps(shared, indent=1) + "\n")
    table(shared)
    print(f"Read {args.out} before you send it. It is the only file that may leave this machine.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
