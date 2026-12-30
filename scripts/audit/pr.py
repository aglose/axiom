#!/usr/bin/env python3
"""Times whole pull request builds with every test, with Develocity PTS and with Axiomatic, and says why each test was selected.

  pr.py plan.json --work NEW_DIR --pts './gradlew -Dpts.enabled=true ... :app:test :lib:test' [--only change-027,change-030]

One command does all of it: it clones the project, records a baseline, runs every tool once on unchanged sources, and
then builds each change once per tool. Every build starts from the same sources, build outputs and configuration cache,
and compiles what the change needs. The result is DIR/share.json: numbers, fixed words and tool versions, nothing that
names the project. It is the only file that may leave the machine. The plan comes from `pts.py plan`, see PTS.md.
"""
import argparse, json, os, re, shutil, statistics, subprocess, sys, traceback
from collections import Counter
from pathlib import Path
import audit, pts

HERE = Path(__file__).resolve().parent
ARMS = ("full", "pts", "axiom-single")
# What stopped the comparison, or makes it worthless. In share.json, so that nobody has to describe a log.
PROBLEMS = ("setup-failed", "baseline-failed", "axiomatic-did-not-select", "pts-not-confirmed", "cache-not-reused",
            "arm-failed", "does-not-compile", "does-not-apply", "full-run-incomplete")
# Where a build broke, and why as far as Gradle's text tells. The text stays here, because it names the project.
STEPS = ("clone", "first-build", "capture", "snapshot", "warm-up")
CAUSES = {
    "android-sdk-not-found": r"SDK location not found|ANDROID_HOME",
    "android-sdk-incomplete": r"Failed to install the following Android SDK|licen[cs]es have not been accepted|Failed to find (?:target|Build Tools|Platform)",
    "wrong-java": r"Unsupported class file major version|more recent version of the Java|requires (?:at least )?(?:JVM|Java|JDK)|toolchain|(?:needs|requires) .*Java [0-9]",
    "access-denied": r"\b40[13]\b|Unauthorized|Forbidden|(?i:credentials)",
    "network": r"UnknownHostException|(?i:connection|connect|read) (?:timed out|refused|reset)|SSLHandshake|PKIX path",
    "dependency-not-found": r"Could not (?:resolve|find|GET|HEAD|download)|Plugin \[id: .* was not found",
    "task-not-found": r"(?:Task|Project|project) '.*' not found|Cannot locate (?:tasks|project)",
    "missing-file": r"No such file|FileNotFoundException|NoSuchFileException|does(?: not|n't) exist|is missing",
    "missing-setting": r"unknown property|(?i:environment variable)|(?i:property) .* (?:not set|not found|missing)",
    "git": r"(?i:not a git repository|submodule|git command|git-lfs)|'git'",
    "init-script": r"Initialization script|initialization script",
    "configuration-cache": r"Configuration cache problems",
    "compile-error": r"(?i:compilation (?:error|failed))|Compilation finished with errors",
    "out-of-memory": r"OutOfMemoryError|daemon disappeared|GC overhead",
    "disk-full": r"No space left on device",
}
OTHER_CAUSES = ("timeout", "no-tests-ran", "unknown")
# What an atom of the selector stands for. Its name follows the colon and stays here.
ATOMS = {"M": "method", "F": "static-field", "H": "class-shape", "FILE": "file", "RES": "resource", "SVC": "service", "TYPE": "file-presence",
         "DIR": "directory", "TREE": "directory", "TASK": "task", "TASK_RES": "task", "UNTRACED_CLASS": "untraced-class", "NEVER_RECORDED": "never-recorded"}
KEYS = ("format", "axiomatic", "gradle", "java", "ptsProfile", "machine", "cpus", "memoryGb", "problems", "baseline", "tests", "failing", "captureMs",
        "unsealed", "modules", "workMs", "warmUp", "changes", "change", "kind", "files", "added", "deleted", "edited", "testsKept", "compileMs", "runs",
        "arm", "ms", "ran", "failed", "missed", "exit", "cacheReused", "ptsSelected", "ptsTotal", "testTasks", "firstTaskMs", "lastOtherTaskMs",
        "selectStartMs", "selectEndMs", "firstTestMs", "lastTestMs", "otherTasksMs", "testTasksMs", "slowestTestTasks", "flaky", "newFailures", "why", "selected", "always",
        "selectedBecause", "tasks", "launchDiffers", "atomKinds", "topAtoms", "atom", "overlap", "both", "onlyPts", "onlyAxiom", "neither",
        "onlyPtsWorkMs", "onlyAxiomWorkMs", "bothWorkMs", "stopped", "step", "causes")


class Stop(Exception):
    """Ends the comparison with one of PROBLEMS. Whatever was measured before is still shared."""


def failure_text(log):
    """What Gradle says went wrong, without the warnings before it. The whole log if Gradle did not get that far."""
    start = re.search(r"^\* (?:Where|What went wrong):", log, re.M)  # Where names a broken init script
    return log[start.start():] if start else log


def causes_of(code, log):
    """Fixed words for why a command failed. Several can apply, so this says where to look and proves nothing."""
    text = failure_text(log)
    found = ["timeout"] if code == 124 else []
    found += [cause for cause, pattern in CAUSES.items() if re.search(pattern, text)]
    return found or ["unknown" if code else "no-tests-ran"]


def android_sdk(checkout):
    """The SDK that the project's own checkout uses. Its local.properties is ignored by Git, so the clone does not have it."""
    file = Path(checkout) / "local.properties"
    found = re.search(r"^\s*sdk\.dir\s*[=:]\s*(.+?)\s*$", file.read_text(errors="replace"), re.M) if file.is_file() else None
    sdk = re.sub(r"\\(.)", r"\1", found[1]) if found else None
    return sdk if sdk and Path(sdk).is_dir() else None


def timeline(run, tasks_file, test_tasks):
    """When the parts of one build ran, in milliseconds since the command started. Without the names of the tasks."""
    rows = [line.split("\t") for line in tasks_file.read_text().splitlines()] if tasks_file.is_file() else []
    rows = [(path, int(start) - run["began"], int(end) - run["began"]) for path, start, end in rows]
    tests = [r for r in rows if r[0] in test_tasks]
    select = next((r for r in rows if r[0] == ":axiomSelect"), None)
    other = [r for r in rows if r[0] not in test_tasks and r != select]
    ran = {key[0] for key, results in run["tests"].items() if set(results) != {"SKIPPED"}}
    return {
        "firstTaskMs": min((r[1] for r in rows), default=None), "lastOtherTaskMs": max((r[2] for r in other), default=None),
        "selectStartMs": select and select[1], "selectEndMs": select and select[2],
        "firstTestMs": min((s for s, _ in run["spans"]), default=None), "lastTestMs": max((e for _, e in run["spans"]), default=None),
        "otherTasksMs": sum(r[2] - r[1] for r in other), "testTasksMs": sum(r[2] - r[1] for r in tests),
        "slowestTestTasks": sorted((r[2] - r[1] for r in tests if r[0] in ran), reverse=True)[:3], "testTasks": len(ran)}


def atoms(log):
    """How many selected tests name each kind of change, and the five changes that most of them name. Kinds only.

    The selector prints up to three reasons for a test, so these are lower bounds.
    """
    kinds, single = Counter(), Counter()
    for line in log:
        if line.startswith("  -> RUN ") and line.endswith("]"):
            # An atom can hold commas and spaces, so split only where the next one starts
            found = re.split(r", (?=[A-Z][A-Z_]*:|\(\+|[A-Z_]+(?:,|$))", re.sub(r" \(\+[0-9]+ more\)$", "", line.rpartition("  [")[2][:-1]))
            found = {atom for atom in found if atom.partition(":")[0] in ATOMS and ":" in atom}
            kinds.update({ATOMS[atom.partition(":")[0]] for atom in found})
            single.update(found)
    return {"atomKinds": dict(kinds), "topAtoms": [{"atom": ATOMS[atom.partition(":")[0]], "tests": n} for atom, n in single.most_common(5)]}


def overlap(full, axiom, other):
    """Whether two tools ran the same tests, and how long those take in the full run."""
    def ran(run):
        return {key for key, results in run["tests"].items() if set(results) != {"SKIPPED"}}
    a, p, every = ran(axiom), ran(other), ran(full)
    work = lambda keys: sum(full["times"].get(key, 0) for key in keys)
    return {"both": len(a & p), "onlyPts": len(p - a), "onlyAxiom": len(a - p), "neither": len(every - a - p),
            "bothWorkMs": work(a & p), "onlyPtsWorkMs": work(p - a), "onlyAxiomWorkMs": work(a - p)}


def check(value, key=None):
    """The last gate. Refuses every field and every text that is not in a fixed list, without naming it."""
    if isinstance(value, dict):
        for k, v in value.items():
            if k not in KEYS + pts.KEYS + pts.LABELS + pts.CATEGORIES + pts.UNSEALED + tuple(ATOMS.values()):
                raise ValueError("unexpected field name")
            check(v, k)
    elif isinstance(value, list):
        for v in value:
            check(v, key)
    elif isinstance(value, str):
        words = {"kind": pts.KINDS, "arm": ARMS, "problems": PROBLEMS, "step": STEPS, "causes": (*CAUSES, *OTHER_CAUSES), "atom": tuple(ATOMS.values()), "ptsProfile": pts.PROFILES,
                 "blocker": (*pts.BLOCKERS, "other"), "launchDiffers": pts.LAUNCH, "machine": ("mac", "linux", "other")}.get(key, ())
        if value not in words and not (key in ("axiomatic", "gradle", "java") and re.fullmatch(r"[0-9]{1,3}(\.[0-9]{1,3}){1,2}", value)):
            raise ValueError("unexpected text")
    elif value is not None and type(value) not in (int, bool):
        raise ValueError("unexpected value")


class PullRequests(audit.Audit):
    def __init__(self, config, args):
        super().__init__(config, args)
        # Both listeners in every arm: PTS gets them through $AXIOM_AUDIT_INIT
        self.listeners = self.work / "listeners.init.gradle.kts"
        self.listeners.write_text("".join(f'apply(from = "{HERE / name}")\n' for name in ("results.init.gradle.kts", "tasks.init.gradle.kts")))
        self.env["AXIOM_AUDIT_INIT"] = str(self.listeners)
        if not self.env.get("ANDROID_HOME") and not self.env.get("ANDROID_SDK_ROOT") and (sdk := android_sdk(config["url"])):
            self.env["ANDROID_HOME"] = sdk
        self.saved = self.work / "saved"
        self.shared = {"format": 2, "problems": [], "warmUp": [], "changes": []}
        self.test_tasks = {t if t.startswith(":") else ":" + t for t in self.tasks}

    # -- the same start for every build

    def copy(self, source, target):
        """The files keep their times, so that Gradle does not take them for changed. A clone where the disk can."""
        shutil.rmtree(target, ignore_errors=True)
        clone = ["cp", "-cRp"] if sys.platform == "darwin" else ["cp", "-a", "--reflink=auto"]
        if subprocess.run([*clone, source, target], stderr=subprocess.DEVNULL).returncode:
            shutil.rmtree(target, ignore_errors=True)
            subprocess.run(["cp", "-Rp" if sys.platform == "darwin" else "-a", source, target], check=True)

    def apply(self, change, keep_tests):
        """The saved tree with the change in it. False if the change does not fit."""
        self.copy(self.saved, self.repo)
        if "revert" not in change:
            self.edit(change)
            return True
        patch = audit.reverse_patch(self.repo, change["revert"], keep_tests)
        return not subprocess.run(["git", "apply", "-"], cwd=self.repo, input=patch, stderr=subprocess.DEVNULL).returncode

    # -- builds

    def single(self):
        run = super().single()
        log = (self.work / "logs" / self.step_id / "axiom-single.log").read_text(errors="replace")
        if "No selection, so all tests run" in log or "axiomSelect" not in log:
            self.problem("axiomatic-did-not-select")
        return run

    def problem(self, word):
        if word not in self.shared["problems"]:
            self.shared["problems"].append(word)

    def local_properties(self):
        """The settings of this machine, which a clone does not have. Only if Git ignores them, or they would count as a change."""
        file = Path(self.config["url"]) / "local.properties"
        if file.is_file() and not (self.repo / file.name).exists() and not subprocess.run(["git", "check-ignore", "-q", file.name], cwd=self.repo).returncode:
            shutil.copyfile(file, self.repo / file.name)

    def stop(self, problem, step, code, ms, log_name):
        """Shares where and why in fixed words, and shows the real message on this machine only."""
        log = self.work / "logs" / self.step_id / (log_name + ".log")
        text = log.read_text(errors="replace") if log.is_file() else ""
        self.shared["stopped"] = {"step": step, "exit": code, "ms": ms, "causes": causes_of(code, text)}
        print(f"\nThe {step} step failed (exit {code}): {', '.join(self.shared['stopped']['causes'])}. Do not send these lines, they can name the project:")
        print("\n".join("  | " + line for line in failure_text(text).splitlines()[:25]) + f"\n  {log}\n", flush=True)
        raise Stop(problem)

    def build(self, name):
        if name == "full":
            run = self.tests("full", [*self.gradle, "-I", str(self.listeners), "--continue", *self.tasks])
        elif name == "axiom-single":
            run = self.single()
        else:
            run = self.tests("pts", self.args.pts)
        if run["exit"] not in (0, 1) or run["exit"] == 1 and not audit.failing(run["tests"]):
            self.problem("arm-failed")
        run["row"] = {"arm": name, "ms": run["ms"], "exit": run["exit"], "cacheReused": self.reused(name),
                      "ran": sum(set(r) != {"SKIPPED"} for r in run["tests"].values()), "failed": len(audit.failing(run["tests"])),
                      **timeline(run, self.results / "tasks.tsv", self.test_tasks)}
        if name == "pts":
            classes = pts.pts_classes(self.work, self.step_id, "pts")
            run["row"].update(ptsSelected=classes and classes[0], ptsTotal=classes and classes[1])
            if not classes:
                self.problem("pts-not-confirmed")
        print(f"  {name:<13} {run['ms'] / 1000:7.1f} s  {run['row']['ran']} tests, {run['row']['failed']} failed"
              + ("" if run["row"]["cacheReused"] else "  (Gradle configured the build)"), flush=True)
        return run

    def prepare(self):
        """A baseline, and one build per tool of the unchanged project, so that each has its configuration cache entry."""
        try:
            self.start()
        except subprocess.CalledProcessError as error:
            # Git or `gradle --version`: there is no log, only what the command returned
            self.shared["stopped"] = {"step": "clone", "exit": error.returncode, "ms": None, "causes": causes_of(error.returncode, error.stdout or "")}
            raise
        self.local_properties()
        self.step_id = "baseline"
        plain = self.full("base-full")
        if not plain["tests"]:
            self.stop("setup-failed", "first-build", plain["exit"], plain["ms"], "base-full")
        self.baseline(plain)
        modules = Counter(key[0] for key in plain["tests"])
        work = Counter()
        for key, spent in plain["times"].items():
            work[key[0]] += spent
        self.shared["baseline"] = {"tests": len(plain["tests"]), "failing": len(self.base["failing"]), "ms": plain["ms"], "captureMs": self.base["captureMs"],
                                   "unsealed": pts.unsealed(self.work), "modules": [{"tests": n, "workMs": work[m]} for m, n in modules.most_common()]}
        if self.base["error"]:
            # Without a complete recording the snapshot cannot work either, so the first of the two is the cause
            step = "capture" if self.base["captureExit"] and not self.base["failing"] else "snapshot"
            log = "capture" if step == "capture" else self.base["error"].partition(":")[0]
            self.stop("baseline-failed", step, self.base["captureExit"] if step == "capture" else 1, self.base["captureMs"], log)
        self.step_id = "warm-up"
        rc, ms = self.run("compile", [*self.gradle, *self.config["compile"]])
        if rc:
            self.stop("setup-failed", "warm-up", rc, ms, "compile")
        self.shared["warmUp"] = [self.build(name)["row"] for name in ARMS]
        self.explain("warm-up")  # stores the entry of the export
        if self.shared["problems"]:
            raise Stop(self.shared["problems"][0])
        self.copy(self.repo, self.saved)

    def explain(self, kind):
        self.steps.append({"id": self.step_id, "kind": kind})
        selection = self.select()
        why = pts.causes(self.work, self.step_id)
        log = self.work / "logs" / self.step_id / "select.log"
        if selection["fallback"] or not log.is_file():
            return None
        because = why["selectedBecause"]
        if because is not None and sum(because.values()) != len(selection["ids"]):
            why["selectedBecause"] = None  # rather no reasons than wrong ones
        return {"selected": len(selection["ids"]), "always": len(selection["always"]), **why, **atoms(log.read_text(errors="replace").split("\n")),
                "launchDiffers": sorted({k if k in pts.LAUNCH else "other" for k in self.steps[-1].get("launchDiffers", [])})}

    def compare(self, number, change):
        self.step_id = change["id"]
        kind = change["kind"] if change["kind"] in pts.KINDS else "mixed"
        row = {"change": number, "kind": kind, "problems": [], "runs": []}
        self.shared["changes"].append(row)
        print(f"change {number} ({kind})", flush=True)
        # Today's tests against yesterday's code, as in audit.py. The compilation also says what no tool can save.
        for keep_tests in ((True, False) if "revert" in change and change["kind"] != "test" else (False,)):
            if not self.apply(change, keep_tests):
                row["problems"] = ["does-not-apply"]
                continue
            rc, row["compileMs"] = self.run("compile", [*self.gradle, *self.config["compile"]])
            row["problems"], row["testsKept"] = ["does-not-compile"] if rc else [], keep_tests
            if not rc:
                break
        if row["problems"]:
            print("  " + row["problems"][0], flush=True)
            return self.save_share()
        status = Counter(line[:2].strip() for line in self.git("status", "--porcelain", "--untracked-files=all").splitlines())
        row.update(files=sum(status.values()), added=status["??"] + status["A"], deleted=status["D"], edited=status["M"])
        for turn in range(self.args.repeat):
            arms = ARMS[(number + turn) % 3:] + ARMS[:(number + turn) % 3]  # no arm always goes first
            runs = {}
            for name in arms:
                self.apply(change, keep_tests)
                runs[name] = self.build(name)
                if name == "axiom-single" and not turn:
                    row["why"] = self.explain(change["kind"])
            full = runs["full"]
            new = audit.failing(full["tests"]) - self.base["failing"]
            if audit.incomplete_run(full):
                row["problems"] = ["full-run-incomplete"]
            for name, run in runs.items():
                run["row"]["missed"] = len(new - audit.failing(run["tests"]))
                row["runs"].append(run["row"])
            row["newFailures"] = len(new)
            if not turn:
                row["overlap"] = overlap(full, runs["axiom-single"], runs["pts"])
            if any(not run["row"]["cacheReused"] for run in runs.values()) and any(run["row"]["cacheReused"] for run in runs.values()):
                row["problems"] = sorted({*row["problems"], "cache-not-reused"})
            self.save_share()

    # -- the one file that may leave the machine

    def save_share(self):
        def whole(value):
            """Clocks give fractions. Everything shared is an integer."""
            if isinstance(value, dict):
                return {k: whole(v) for k, v in value.items()}
            return [whole(v) for v in value] if isinstance(value, list) else round(value) if isinstance(value, float) else value
        about = getattr(self, "about", {})
        profile = re.search(r"pts\.profile=(\w+)", self.args.pts)
        profile = profile[1].lower() if profile else "unknown"
        shared = whole({**self.shared, "axiomatic": pts.version(about.get("axiom"), r"axiom(?:atic)? "), "gradle": pts.version(about.get("gradle"), "Gradle "),
                        "java": pts.version(about.get("java"), r'(?:java|openjdk) version "'), "ptsProfile": profile if profile in pts.PROFILES else "unknown",
                        "machine": {"darwin": "mac", "linux": "linux"}.get(sys.platform, "other"), "cpus": os.cpu_count(),
                        "memoryGb": os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") // 2**30})
        check(shared)
        (self.work / "share.json").write_text(json.dumps(shared, indent=1) + "\n")
        return shared


def table(shared):
    print(f"\n{'change':>6} {'kind':<9}{'compile':>9}{'full':>9}{'pts':>9}{'axiom':>9}{'pts ran':>9}{'axiom ran':>11}{'missed p/a':>12}")
    totals = Counter()
    for row in shared["changes"]:
        runs = {arm: [r for r in row["runs"] if r["arm"] == arm] for arm in ARMS}
        if not all(runs.values()):
            print(f"{row['change']:>6} {row['kind']:<9}{', '.join(row['problems'])}")
            continue
        ms = {arm: statistics.median(r["ms"] for r in rows) for arm, rows in runs.items()}
        totals.update(ms)
        p, a = runs["pts"][0], runs["axiom-single"][0]
        print(f"{row['change']:>6} {row['kind']:<9}{row['compileMs'] / 1000:>9.1f}{ms['full'] / 1000:>9.1f}{ms['pts'] / 1000:>9.1f}{ms['axiom-single'] / 1000:>9.1f}"
              f"{p['ran']:>9}{a['ran']:>11}{p['missed']:>10}/{a['missed']}" + (f"  {', '.join(row['problems'])}" if row["problems"] else ""))
        if (row.get("why") or {}).get("selectedBecause"):
            print("       selected by " + ", ".join(f"{k} {v}" for k, v in sorted(row["why"]["selectedBecause"].items(), key=lambda e: -e[1])))
    if totals:
        print(f"{'total':>6} {'':<18}" + "".join(f"{totals[arm] / 1000:>9.1f}" for arm in ARMS))
    if shared["problems"]:
        print("Problems: " + ", ".join(shared["problems"]))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("plan")
    parser.add_argument("--work", required=True, help="a directory that does not exist yet")
    parser.add_argument("--pts", required=True, help="the shell command that runs the same tests with PTS")
    parser.add_argument("--only", type=lambda s: s.split(","), help="IDs of the plan, separated by commas")
    parser.add_argument("--repeat", type=int, default=1, help="builds per tool and change. PTS has seen the inputs from the second on")
    parser.add_argument("--timeout", type=float, default=3600, help="seconds for one command")
    parser.add_argument("--gradle-args", default="")
    args = parser.parse_args()
    if "AXIOM_AUDIT_INIT" not in args.pts:
        parser.error('the --pts command needs -I "$AXIOM_AUDIT_INIT" (in single quotes, so that the shell leaves it alone)')
    config = json.loads(Path(args.plan).read_text())
    known = [c["id"] for c in config["changes"]]
    if args.only and set(args.only) - set(known):
        parser.error("--only has an ID that is not in the plan")
    if Path(args.work).exists():
        parser.error("--work exists. Its content would be replaced, so name a new directory")
    chosen = [c for c in config["changes"] if (c["id"] in args.only if args.only else c["kind"] not in pts.CONTROLS)]
    Path(args.work).mkdir(parents=True)
    args.arms, args.third = list(ARMS), None
    runner = PullRequests(config, args)
    try:
        runner.prepare()
        for change in chosen:
            digits = re.search(r"([0-9]{1,4})$", change["id"])
            runner.compare(int(digits[1]) if digits else known.index(change["id"]), change)
    except (Stop, subprocess.CalledProcessError, OSError, LookupError, ValueError) as error:
        if not isinstance(error, Stop):
            traceback.print_exc()  # for this terminal only
        runner.problem(str(error) if isinstance(error, Stop) else "setup-failed")
        print("Stopped. The logs are in " + str(runner.work / "logs"))
    finally:
        shared = runner.save_share()
    table(shared)
    print(f"\n{runner.work / 'share.json'} is the only file that may leave this machine. Read it before you send it.")
    missed = sum(r["missed"] for c in shared["changes"] for r in c["runs"] if r["arm"] == "axiom-single")
    if missed:
        print(f"AXIOMATIC MISSED {missed} FAILURE(S). That is a bug or a flaky test: keep the work directory.")
    return 2 if missed else 1 if shared["problems"] else 0


if __name__ == "__main__":
    sys.exit(main())
