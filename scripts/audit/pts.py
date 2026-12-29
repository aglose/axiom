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
KINDS = ("source", "resource", "test", "build", "mixed", "control", "rebuild")
CONTROLS = KINDS[-2:]
KEYS = ("format", "axiomatic", "gradle", "java", "ptsProfile", "baseline", "tests", "failing", "fullMs", "captureMs", "usable", "steps", "change", "kind", "result",
        "testsKept", "files", "newFailures", "flaky", "compileMs", "axiomSelected", "axiomAlways", "axiomSelectMs", "axiomExportMs", "compileReused", "exportReused", "axiomFallback", "axiomNotSelected", "why",
        "arms", "ptsClasses", "incomplete", "ms", "ran", "workMs", "missed", "exit", "cacheReused", "selectedBecause", "launchDiffers", "tasks", "invalidated", "onlyByTask", "alsoOther",
        "blocker", "changes", "unsealed", "entries", "addedClasses", "removedClasses")
RESULTS = ("inconclusive", "missed", "failures caught", "no new failure", "does not compile", "does not apply")
ARMS = ("full", "axiom-single", "axiom-gradle", "axiom-run", "pts")
PROFILES = ("conservative", "standard", "fast", "unknown")
# What selected a test, each test counted once. The first three name an input that the test was recorded to use
LABELS = ("code-change", "file-or-resource-change", "discovery", "untraced-class", "never-recorded", "task-wide",
          "previous-failure", "empty-witness", "unsealed")
ALWAYS = LABELS[-3:]  # these run without any change
# SelectionCosts.label in the selector, where the kinds of a task-wide change are two labels
SELECTOR_LABELS = {**{label: label for label in LABELS if label not in ("untraced-class", "never-recorded", "task-wide")},
                   "jar-change": "task-wide", "task-change": "task-wide"}
# Why a change in a test task selects all of its tests: how the selector's explanation starts, without the names that follow
BLOCKERS = {
    "launch-config": "launch/JVM configuration", "missing-entries": "missing classpath entries", "classpath-order": "classpath structure/order",
    "external-jar": "external jar", "r-jar": "R.jar schema", "resource-directory": "resource directory", "test-config": "unit test config",
    "other-entry": "full-content entry", "non-class-files": "non-class files", "classes-directory-inventory": "classes directory inventory",
    "jar-manifest": "JAR manifest", "jar-resources": "JAR resources", "conflicting-outputs": "conflicting loose class outputs",
    "transformed-bytecode": ("transformed or untracked bytecode", "transformed or multi-variant bytecode", "loose class verification", "unverified class bytes"), "duplicate-classes": "duplicate class", "android-resources": "packaged Android resources",
    "service-loader": "ServiceLoader lookup", "removed-class": "class removed without", "removed-class-owner": "missing or unchanged enclosing owner",
    "removed-class-untracked": "packaging-only or untracked removal", "removed-class-lookup": "ambiguous source or resource lookup",
    "platform-class": ("added class shadows platform", "added class in JDK"), "shadowing": ("shadowing", "multi-release shadowing"), "added-class-kind": "non-narrowable added class", "enclosing-class": ("enclosing ", "cyclic EnclosingMethod", "missing EnclosingMethod", "internal name mismatch"), "added-class-untracked": "packaging-only addition", "added-class-ambiguous": "added class", "resource-collision": "resource lookup collision",
    "new-task": "new task at HEAD", "baseline-metadata": "invalid baseline task metadata", "no-metadata": "golden store has no task-entry metadata",
    "old-recorder": "baseline witnesses captured by older recorder", "unexplained": "unexplained task fingerprint", "scanner": ("classpath scanner", "ArchUnit test class"),
    "unreadable-entry": ("unreadable", "unsupported classpath entry", "missing classpath entry blocks"), "manifest-class-path": "manifest Class-Path",
    "missing-task": ("task missing from current", "missing manifest row"), "unread-jar": "cannot read module JAR", "missing-inventory": "missing baseline inventory",
    "removed-class-parent": "unverified enclosing class", "no-snapshot": "no current task snapshot"}
# TaskEnvironmentAnalysis.ChangeCategory: what changed in the environment of a test task
CATEGORIES = ("NO_BASELINE_METADATA", "INVALID_BASELINE_METADATA", "LAUNCH_CONFIG", "MISSING_CLASSPATH_ENTRIES",
              "CLASSPATH_STRUCTURE", "EXTERNAL_JAR", "R_JAR_SCHEMA", "RESOURCE_DIR",
              "UNIT_TEST_CONFIG", "ANDROID_RESOURCE_APK", "FULL_CONTENT_ENTRY", "JAR_MANIFEST",
              "JAR_RESOURCES", "JAR_UNVERIFIED_BYTES", "JAR_INVENTORY", "CLASSES_DIR_RESOURCES",
              "CLASSES_DIR_UNVERIFIED_BYTES", "CLASSES_DIR_INVENTORY")
# Why a test runs for every change: the kinds that `axiomatic snapshot` counts
UNSEALED = ("ARCHIVE_ENUMERATION", "BUILD_CONFIG_GLOBAL", "CLASSPATH_RESOURCE_LOOKUP", "CONCURRENT_TESTS", "DIRECTORY_IN_BUILD_DIR", "DIRECTORY_NOT_TRACKED",
            "DYNAMIC_PROXY", "EMPTY_WITNESS", "ENV_VAR_LOOKUP", "EXTERNAL_CODE_NEEDS_MANIFEST", "EXTERNAL_STATE", "FILESYSTEM_METADATA", "FILESYSTEM_READ",
            "FILE_IN_BUILD_DIR", "FILE_OUTSIDE_REPO", "GRADLE_RESULT_NOT_MATCHED", "GROOVY_CALL", "GROOVY_STATIC_STATE", "INITIALIZER_END_NOT_SEEN",
            "LOOKUP_NOT_RESOLVED", "MALFORMED_LOOKUP", "MALFORMED_WITNESS_RECORD", "NOTHING_RECORDED", "OPAQUE_INPUT", "REFLECTION_CLASS_FOR_NAME",
            "REFLECTION_CLASS_LOAD", "REFLECTION_LOOKUP_CTOR", "REFLECTION_LOOKUP_METHOD", "REFLECTION_METHOD_HANDLE", "REFLECTION_SERVICE_LOADER",
            "RESOURCE_HAS_NO_SOURCE_FILE", "RESOURCE_UNREADABLE", "RESOURCE_URL_UNSUPPORTED", "SERVICE_FILE_GENERATED", "STATIC_STATE_OF_UNFINISHED_PHASE",
            "TASK_ENV_MISSING", "TEST_CLASS_NOT_READ", "TEST_START_NOT_SEEN", "TRANSFORM_FAILED", "UNSEALED_BY_RECORDER", "OTHER")
# What starts a test JVM: keys of the manifest that axiom-export.init.gradle.kts writes
LAUNCH = ("systemProperties", "maxHeap", "workingDir", "javaExecutable", "javaRelease", "forkEvery", "maxParallelForks", "tmpDir", "testFramework",
          "testClassesDir", "jvmArg", "include", "exclude", "otherTask", "otherExclude", "includeTag", "excludeTag", "includeEngine", "excludeEngine",
          "includeCategory", "excludeCategory", "includeGroup", "excludeGroup", "testngOption", "filterInclude", "filterExclude",
          "filterFailOnNoMatching", "envOverridesHash", "declaredInputs", "classEngine", "incomplete", "other")
PTS_LINE = re.compile(r"Predictive Test Selection.*?(?<![-0-9.,])([0-9]+) of ([0-9]+) test classes selected", re.I)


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
    # Nothing changed in either: what they select, apart from tests that always run, does not come from an edit
    changes = [{"id": "control-1", "kind": "control", "edits": [], "files": 0}]
    # Not the newest commit: without it the tree is one that CI has built, and PTS may know its results
    for commit in git(repo, "rev-list", "--first-parent", f"--max-count={args.history}", base + "~1").split():
        if len(changes) - 1 == args.count:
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
    # Last: what it builds again stays on disk, and would look like a part of every change after it
    changes.append({"id": "control-2", "kind": "rebuild", "edits": [], "files": 0})
    config = {"name": "private", "url": repo, "sha": base, "gradle": args.gradle.split(), "compile": args.compile.split(","),
              "tasks": args.tasks.split(","), "changes": changes}
    if args.exclude:
        config["exclude"] = args.exclude.split(",")
    if args.target:
        config["target"] = args.target
    Path(args.out).write_text(json.dumps(config, indent=1))
    print(f"2 controls and {len(changes) - 2} changes {counts}. {args.out} names commits: keep it on this machine.")
    return 0 if counts else 1


def version(text, banner):
    """The version in the known banner of a tool. None for any other text, which could hold an address or a build name."""
    found = re.match(banner + r"([0-9]{1,3}(?:\.[0-9]{1,3}){1,2})(?![0-9.])", text if isinstance(text, str) else "")
    return found[1] if found else None


def count(value):
    if type(value) is not int:
        raise ValueError("a number is missing or is not a number")
    return value


def pts_classes(work, step, arm):
    """Classes that PTS says it selected, and out of how many. None: its log does not say that it selected."""
    log = Path(work) / "logs" / step / (arm + ".log")
    found = PTS_LINE.findall(log.read_text(errors="replace")) if log.is_file() else []
    found = [(int(selected), int(total)) for selected, total in found]
    # A line with impossible numbers means that this is not the text we think it is
    return [sum(column) for column in zip(*found)] if found and all(a <= b for a, b in found) and sum(b for _, b in found) else None


def selected_because(logs, log):
    """Selected tests by reason. The selector counts, but calls three kinds of selection a code change that are none. The log tells them apart."""
    file = logs / "reasons.tsv"
    if not file.is_file():
        return None
    out = dict.fromkeys(LABELS, 0)
    for line in file.read_text(errors="replace").split("\n")[1:]:
        if line:
            cells = line.split("\t")
            if len(cells) != 5 or cells[1] not in SELECTOR_LABELS or not re.fullmatch("[0-9]+", cells[3]):
                return None
            out[SELECTOR_LABELS[cells[1]]] += int(cells[3])
    for line in log:
        if line.startswith("  -> RUN ") and line.endswith("]"):
            kinds = set(re.findall(r"(?:^|, )([A-Z][A-Z_]*)(?=:|, |$| \()", line.rpartition("  [")[2][:-1]))
            kinds -= {"UNSEALED", "PREVIOUSLY_FAILED", "EMPTY_WITNESS", "NEW_TEST", "NEW_TASK_MEMBER", "MODIFIED_UNWITNESSED_TEST"}
            # Reasons are in this order: recorded inputs, task, untraced class, never recorded. So these are not hidden behind the third
            if kinds & {"TASK_RES", "UNTRACED_CLASS", "NEVER_RECORDED"} and kinds <= {"TASK", "TASK_RES", "UNTRACED_CLASS", "NEVER_RECORDED"}:
                out["code-change"] -= 1
                out["task-wide" if kinds & {"TASK", "TASK_RES"} else "untraced-class" if "UNTRACED_CLASS" in kinds else "never-recorded"] += 1
    return {label: n for label, n in out.items() if n} if min(out.values()) >= 0 else None


def causes(work, step):
    """What selected the tests, and what changed in each test task. The tasks have no names: only their order in the log."""
    logs = Path(work) / "logs" / step
    log = (logs / "select.log").read_text(errors="replace").split("\n") if (logs / "select.log").is_file() else []
    because = selected_because(logs, log)
    tasks = []
    for line in log:
        # The selector counts these itself, before it shortens the reasons of a test for the log
        if found := re.match(r"  \* TASK:.* \[(INVALIDATED|NARROWED)\] \S+ solely by TASK: ([0-9]+), also matched other reasons: ([0-9]+) \((.*)\)$", line):
            text = found[4].removeprefix("conservative: ")
            tasks.append({"invalidated": found[1] == "INVALIDATED", "onlyByTask": int(found[2]), "alsoOther": int(found[3]),
                          "blocker": None if found[1] == "NARROWED" else next((k for k, start in BLOCKERS.items() if text.startswith(start)), "other"), "changes": {}})
        elif tasks and (found := re.match(r"      - ([A-Z_]+) ", line)) and found[1] in CATEGORIES:
            change = tasks[-1]["changes"].setdefault(found[1], {"entries": 0, "addedClasses": 0, "removedClasses": 0})
            change["entries"] += 1
            for sign, name in (("+", "added"), ("-", "removed")):
                if number := re.search(r"[(;] ?\%s([0-9]+) %s: " % (sign, name), line):
                    change[name + "Classes"] += int(number[1])
    return {"selectedBecause": because, "tasks": tasks}


def unsealed(work):
    """How many tests run for every change, by kind. The log goes on with call sites, which have names."""
    log, out = Path(work) / "logs/baseline/snapshot.log", {}
    text = log.read_text(errors="replace") if log.is_file() else ""
    for line in text.partition("  tests per reason")[2].partition("  call sites")[0].split("\n")[1:]:
        if found := re.match(r" +([0-9]+)  (\w+)$", line):
            kind = found[2] if found[2] in UNSEALED else "OTHER"
            out[kind] = out.get(kind, 0) + int(found[1])
    return out


def share(report, plan_files, classes, why=lambda step: {}, always=None):
    """Numbers and fixed words only. Everything is built up from known fields, nothing is copied through."""
    base = report.get("baseline", {})
    third = report["third"][1] if report.get("third") else ""
    profile = re.search(r"pts\.profile=(\w+)", third)
    profile = profile[1].lower() if profile else "unknown"
    steps = []
    for number, step in enumerate(report["steps"], 0 if report["steps"] and report["steps"][0]["kind"] == "control" else 1):
        result = next((r for r in RESULTS if step["result"].startswith(r)), None)
        row = {"change": number, "kind": step["kind"] if step["kind"] in KINDS else "mixed", "result": result,
               "testsKept": bool(step.get("testsKept")), "files": count(plan_files.get(step["id"], 0))}
        steps.append(row)
        if "arms" not in step:
            continue
        row.update(tests=count(step["tests"]), newFailures=len(step["newFailures"]), flaky=len(step["flaky"]), compileMs=count(step["compileMs"]),
                   axiomSelected=count(step["selected"]), axiomAlways=count(step["selectedAlways"]), axiomSelectMs=count(step["selectMs"]),
                   axiomFallback=bool(step["fallback"]), axiomNotSelected=len(step["missed"]),
                   why={"selectedBecause": None, "tasks": []} if step["fallback"] else why(step["id"]), arms={})
        if "exportMs" in step:
            # Of axiomSelectMs, what the Gradle export took; and which Gradle calls did not have to configure the build
            row.update(axiomExportMs=count(step["exportMs"]), compileReused=step["compileReused"] is True, exportReused=step["exportReused"] is True)
        row["why"]["launchDiffers"] = sorted({key if key in LAUNCH else "other" for key in step.get("launchDiffers", [])})
        because = row["why"].get("selectedBecause")
        if because is not None and sum(because.values()) != row["axiomSelected"]:
            because = row["why"]["selectedBecause"] = None  # rather no reasons than wrong ones
        if because is not None:
            row["axiomAlways"] = sum(because.get(label, 0) for label in ALWAYS)
        full = step["arms"]["full"]
        for name, arm in step["arms"].items():
            label = name if name in ARMS else "pts"
            if arm is None:  # Axiomatic could not select: its result is its own attempt and then the full run
                arm = {**full, "ms": full["ms"] + step["selectMs"],
                       "incomplete": full.get("incomplete") or step.get("selectionIncomplete")}
            row["arms"][label] = {"ms": count(arm["ms"]), "ran": count(arm["ran"]), "workMs": count(arm["workMs"]), "missed": len(arm["missed"]), "exit": count(arm["exit"])}
            if arm.get("incomplete") or arm["exit"] not in (0, 1):
                row["arms"][label]["incomplete"] = True
            if arm.get("cacheReused") is not None:
                row["arms"][label]["cacheReused"] = arm["cacheReused"] is True
            if label == "pts":
                row["ptsClasses"] = classes(step["id"], name)
    shared = {"format": 1, "axiomatic": version(report.get("axiom"), r"axiom(?:atic)? "), "gradle": version(report.get("gradle"), "Gradle "), "java": version(report.get("java"), r'(?:java|openjdk) version "'),
              "ptsProfile": profile if profile in PROFILES else "unknown",
              "baseline": {"tests": count(base.get("tests", 0)), "failing": len(base.get("failing", [])), "fullMs": count(base.get("ms", 0)),
                           "captureMs": count(base.get("captureMs", 0)), "usable": not base.get("error"), "unsealed": always or {}}, "steps": steps}
    check(shared)
    return shared


def check(value, key=None):
    """The last gate: refuses any field and any text that is not in the lists above, and names neither."""
    if isinstance(value, dict):
        for k, v in value.items():
            if k not in KEYS + ARMS + LABELS + CATEGORIES + UNSEALED:
                raise ValueError("unexpected field name")
            check(v, k)
    elif isinstance(value, list):
        for v in value:
            check(v, key)
    elif isinstance(value, str):
        words = {"kind": KINDS, "result": RESULTS, "ptsProfile": PROFILES, "blocker": (*BLOCKERS, "other"), "launchDiffers": LAUNCH}.get(key, ())
        if value not in words and not (key in ("axiomatic", "gradle", "java") and re.fullmatch(r"[0-9]{1,3}(\.[0-9]{1,3}){1,2}", value)):
            raise ValueError("unexpected text")
    elif value is not None and type(value) not in (int, bool):
        raise ValueError("unexpected value")


def explain(row):
    why = row.get("why") or {}
    if why.get("selectedBecause"):
        print("       selected by " + ", ".join(f"{k} {v}" for k, v in sorted(why["selectedBecause"].items(), key=lambda e: -e[1])))
    for i, task in enumerate(why.get("tasks", []), 1):
        print(f"       test task {i}: {task['onlyByTask']} tests only because it was " + ("invalidated, " + str(task["blocker"]) if task["invalidated"] else "narrowed")
              + f" ({', '.join(task['changes'])})")
    if why.get("launchDiffers"):
        print("       how the test JVMs start differs from the baseline in: " + ", ".join(why["launchDiffers"]))
    if row["kind"] in CONTROLS:
        because = why.get("selectedBecause")
        if row["result"] in ("does not compile", "does not apply") or row.get("axiomFallback") or because is None:
            print("       The control says nothing: Axiomatic did not select, or its reasons were not recorded.")
        elif set(because) - set(ALWAYS):
            print("       No source changed, yet Axiomatic selected more than the tests it always runs. " +
                  ("Something in the rebuilt outputs differs." if row["kind"] == "rebuild" else "Find out why before you compare anything."))
        else:
            print("       The control is clean: only tests that always run.")


def table(shared):
    """Compare each Axiomatic run with PTS independently."""
    print(f"{'':>4} {'kind':<9}{'arm':<14}{'fail':>5}{'full s':>9}{'axiom s':>9}{'pts s':>9}{'axiom ran':>11}{'pts ran':>9}{'missed a/p':>12}")
    kinds, inactive = {}, 0
    if shared["baseline"]["unsealed"]:
        print("     tests that always run, by reason: " + ", ".join(f"{k} {n}" for k, n in shared["baseline"]["unsealed"].items()))
    for row in shared["steps"]:
        arms = row.get("arms", {})
        pts = arms.get("pts")
        modes = [name for name in ARMS if name.startswith("axiom-") and name in arms]
        prefix = f"{row['change']:>4} {row['kind']:<9}"
        if not modes or not pts:
            print(prefix + row["result"])
            explain(row)
            continue
        active = row["ptsClasses"] is not None
        inactive += not active
        # Older reports only had a step verdict. With per-arm evidence, keep independent valid comparisons.
        unknown = row["result"] == "inconclusive" and not any(a.get("incomplete") for a in arms.values())
        for name in modes:
            axiom = arms[name]
            if unknown or any(a.get("incomplete") for a in (arms["full"], axiom, pts)):
                print(f"{prefix}{name:<14} inconclusive, check the build logs")
                continue
            fallback = row["axiomFallback"] and name != "axiom-single"
            print(f"{prefix}{name:<14}{row['newFailures']:>5}{arms['full']['ms'] / 1000:>9.1f}{axiom['ms'] / 1000:>9.1f}{pts['ms'] / 1000:>9.1f}"
                  f"{axiom['ran']:>11}{pts['ran']:>9}{axiom['missed']:>10}/{pts['missed']}{'' if active else '  PTS not confirmed'}{'  fallback' if fallback else ''}")
            if axiom.get("cacheReused") != pts.get("cacheReused"):
                print(f"       {name if pts.get('cacheReused') else 'pts'} also configured the build, the other took it from the configuration cache. The times do not compare.")
            if active and row["kind"] not in CONTROLS:
                total = kinds.setdefault((row["kind"], name), [0, 0, 0, 0, 0])
                for i, n in enumerate((1, axiom["ms"] < pts["ms"], axiom["workMs"] < pts["workMs"], axiom["missed"], pts["missed"])):
                    total[i] += n
        explain(row)
    for (kind, name), (n, faster, smaller, a, p) in sorted(kinds.items()):
        print(f"{kind}, {name}: {n} changes. Faster in {faster}, less test time selected in {smaller}. Missed failures: {name} {a}, PTS {p}")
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
    try:
        changes = json.loads(Path(args.plan).read_text())["changes"] if args.plan else []
        shared = share(json.loads((work / "report.json").read_text()), {c["id"]: c.get("files", 0) for c in changes},
                       lambda step, arm: pts_classes(work, step, arm), lambda step: causes(work, step), unsealed(work))
    except (ValueError, OSError, LookupError, TypeError, AttributeError) as error:
        # Not the message: it can quote the report
        sys.exit(f"The report does not look as expected ({type(error).__name__}). Nothing was written.")
    Path(args.out).write_text(json.dumps(shared, indent=1) + "\n")
    table(shared)
    print(f"Read the output file before you send it. It is the only file that may leave this machine.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
