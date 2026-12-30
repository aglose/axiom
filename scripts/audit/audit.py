#!/usr/bin/env python3
"""Checks Axiomatic's selection against complete, unfiltered Gradle runs of a pinned project.

  audit.py CONFIG.json --work DIR [--changes] [--commits] [--only ID,ID] [--arms full,axiom-run]
           [--third NAME 'COMMAND']

--changes applies each isolated change of the config to the pinned revision. --commits replays the
config's range of first-parent commits, each against a baseline recorded at the commit before it.
For every step: compile, export and select, then run each arm in the same tree:
  full          Gradle, every test, no Axiomatic. It is always there: the other arms are judged by it.
  axiom-run     the selection with `axiomatic run`
  axiom-gradle  the selection with Gradle and Axiomatic's filter script
  NAME          COMMAND (a shell line, for example a Gradle call with Develocity's test selection)
See README.md for the protocol and the output.
"""
import argparse, base64, json, os, platform, re, shutil, signal, subprocess, sys, time
from pathlib import Path
from urllib.parse import unquote

HERE = Path(__file__).resolve().parent
ARGUMENTS = re.compile(r"\([^()]*\)(\[\d+\])*$")
AXIOM_ARMS = ("axiom-run", "axiom-gradle", "axiom-single")
CLASS_RESULTS = {"classMethod", "initializationError", "executionError"}
# Reasons of `axiomatic select --verbose` that hold for every change, whatever it is
ALWAYS = re.compile(r"UNSEALED|PREVIOUSLY_FAILED|EMPTY_WITNESS")
NOT_TESTS = ":(exclude,glob)**/src/*[tT]est*/**"


def output(*cmd, cwd=None):
    return subprocess.run(cmd, cwd=cwd, check=True, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT).stdout.strip()


def names(test_id):
    """An Axiomatic ID as (class, method). JUnit Platform unique IDs name both in their segments."""
    if not test_id.startswith("[engine:"):
        cls, _, method = test_id.partition("#")
        return cls, method
    cls = method = ""
    for kind, value in re.findall(r"\[([^:\]]+):([^\]]*)\]", test_id):
        value = unquote(value)
        if kind in ("class", "class-template", "runner", "spec"):
            cls = value
        elif kind.startswith("nested-class"):
            cls += "$" + value
        elif kind in ("method", "test-factory", "test-template", "field"):
            method = ARGUMENTS.sub("", value)
    return cls, method


class Selection:
    def __init__(self, ids):
        self.tests = {names(i) for i in ids}
        self.classes = {cls for cls, _ in self.tests}

    def covers(self, cls, name):
        if name in CLASS_RESULTS:
            return cls in self.classes
        return (cls, name) in self.tests or (cls, ARGUMENTS.sub("", name)) in self.tests


class Audit:
    def __init__(self, config, args):
        self.config, self.args = config, args
        self.work = Path(args.work).resolve()
        self.repo, self.results = self.work / "repo", self.work / "results"
        # --no-scan: some projects upload a build scan of every build, with the name of this machine in it
        excluded = config.get("exclude", [])
        self.gradle = [*config.get("gradle", ["./gradlew"]), *(arg for task in excluded for arg in ("-x", task)),
                       "--console=plain", "--no-build-cache", "--no-scan", *args.gradle_args.split()]
        self.tasks = config["tasks"]
        # Only builds with the export script have these tasks. A row for a test task that does not run makes `snapshot` fail.
        self.export_excludes = [arg for task in excluded for arg in ("-x", task.rpartition(":")[0] + ":axiomExportClasspath")]
        self.export_tasks = sorted({task.rpartition(":")[0] + ":axiomExportClasspath" if ":" in task else "axiomExportClasspath"
                                    for task in self.tasks})
        self.axiom = os.environ.get("AXIOM") or shutil.which("axiomatic") or "axiom"
        self.env = {**os.environ, **config.get("env", {}), "AXIOM_AUDIT_RESULTS": str(self.results),
                    "AXIOM_AUDIT_INIT": str(HERE / "results.init.gradle.kts")}
        # Gradle keeps one configuration cache entry per list of tasks, and the arms run the same tasks with other init
        # scripts. Each would replace the entry of the one before, so only some arms would pay for configuring the build.
        self.env["GRADLE_OPTS"] = (self.env.get("GRADLE_OPTS", "") + " -Dorg.gradle.configuration-cache.entries-per-key=8").strip()
        self.env.setdefault("AXIOM_HOME", output(self.axiom, "path", "home"))
        self.step_id = "setup"
        self.steps = []

    # -- commands

    def run(self, name, cmd, **env):
        """Exit code and milliseconds. The output goes to logs/<step>/<name>.log."""
        log = self.work / "logs" / self.step_id / (name + ".log")
        log.parent.mkdir(parents=True, exist_ok=True)
        with open(log, "w") as out:
            start = time.monotonic()
            process = subprocess.Popen(cmd, cwd=self.repo, env={**self.env, **env}, stdout=out, stderr=subprocess.STDOUT,
                                       shell=isinstance(cmd, str), start_new_session=True)
            try:
                rc = process.wait(self.args.timeout)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGTERM)
                process.wait()
                rc = 124
        return rc, round((time.monotonic() - start) * 1000)

    def log_line(self, name, pattern):
        text = (self.work / "logs" / self.step_id / (name + ".log")).read_text(errors="replace")
        found = [line.strip() for line in text.splitlines() if re.search(pattern, line)]
        return found[0][:300] if found else "see the log"

    def reused(self, name):
        """Whether Gradle took this build from its configuration cache, or None without a Gradle build."""
        log = self.work / "logs" / self.step_id / (name + ".log")
        if name == "axiom-run" or not log.is_file():
            return None
        return bool(re.search(r"^(Reusing configuration cache|Configuration cache entry reused)", log.read_text(errors="replace"), re.M))

    def git(self, *args):
        return output("git", *args, cwd=self.repo)

    def init(self, name):
        return ["-I", output(self.axiom, "path", name + "-init")]

    def checkout(self, revision):
        self.git("checkout", "-q", "--force", "--detach", revision)
        self.git("clean", "-fdq")  # ignored files stay: compiled classes, as on a developer's machine

    def tests(self, name, cmd, **env):
        """Runs a command that leaves test results, and reads them."""
        shutil.rmtree(self.results, ignore_errors=True)
        self.results.mkdir(parents=True)
        began = time.time() * 1000
        rc, ms = self.run(name, cmd, **env)
        tests, times, spans = {}, {}, []
        for file in self.results.glob("*.jsonl"):
            for line in file.read_text().splitlines():
                task, result, cls, test, spent, start = json.loads(line)
                spans.append((start - began, start + spent - began))
                # A repeated name is a retry or an invocation of one parameterized test. Keep every result.
                tests.setdefault((task, cls, test), []).append(result)
                times[task, cls, test] = times.get((task, cls, test), 0) + spent
        return {"exit": rc, "ms": ms, "tests": tests, "times": times, "spans": spans, "began": began}

    def full(self, name="full", tasks=None):
        return self.tests(name, [*self.gradle, "-I", str(HERE / "results.init.gradle.kts"), "--continue", *(tasks or self.tasks)])

    # -- Axiomatic

    def baseline(self, plain=None):
        """Records the baseline of the tree as it is, and what fails in it without Axiomatic."""
        base = self.work / "baseline"
        shutil.rmtree(base, ignore_errors=True)
        base.mkdir()
        plain = plain or self.full("base-full")
        rc, ms = self.run("capture", [*self.gradle, *self.init("shadow"), *self.init("export"), "--continue",
                                      f"-Daxiom.home={self.env['AXIOM_HOME']}", f"-Daxiom.witness.dir={base / 'witness'}",
                                      f"-Daxiom.manifest={base / 'classpaths.tsv'}", f"-Daxiom.export.tasks={','.join(self.tasks)}",
                                      *self.tasks, *self.export_tasks, *self.export_excludes])
        target = ["--target", self.config["target"]] if "target" in self.config else []
        self.target = target
        error = None
        for name, cmd in (("snapshot", ["snapshot", "--repo", ".", *target, "--manifest", str(base / "classpaths.tsv"),
                                        "--witness-dir", str(base / "witness"), "--out", str(base / "golden.axg")]),
                          ("pack", ["pack", "--golden", str(base / "golden.axg"), "--out", str(base / "golden.axb")])):
            code, spent = self.run(name, [self.axiom, *cmd])
            ms += spent
            if code:
                error = f"{name}: " + self.log_line(name, "ERROR|Exception|incomplete|cannot")
                break
        for big in (base / "golden.axg", base / "witness"):
            shutil.rmtree(big, ignore_errors=True) if big.is_dir() else big.unlink(missing_ok=True)
        self.base = {"revision": self.git("rev-parse", "HEAD"), "captureMs": ms, "captureExit": rc, "error": error,
                     "ms": plain["ms"], "tests": plain["tests"], "failing": failing(plain["tests"])}
        print(f"baseline {self.base['revision'][:9]}: {len(plain['tests'])} tests, {len(self.base['failing'])} failing, "
              f"full {plain['ms'] / 1000:.0f} s, capture {ms / 1000:.0f} s{'; ' + error if error else ''}", flush=True)

    def select(self):
        """What Axiomatic would run. Every refusal means: run everything."""
        manifest, status, selected = (self.work / n for n in ("classpaths.tsv", "status.txt", "selected.txt"))
        reasons_out = self.work / "logs" / self.step_id / "reasons.tsv"
        for old in (manifest, Path(f"{manifest}.env"), status, selected, self.work / "filter.tsv", reasons_out, reasons_out.with_name("select.log")):
            old.unlink(missing_ok=True)
        if self.base["error"]:
            return {"ms": 0, "fallback": "no baseline: " + self.base["error"]}
        # The same sources built again: what this selects is what the build writes differently each time
        rebuild = ["--rerun-tasks"] if self.steps[-1]["kind"] == "rebuild" else []
        rc, ms = self.run("export", [*self.gradle, *rebuild, *self.init("export"), *self.init("build-status"), f"-Daxiom.manifest={manifest}",
                                     f"-Daxiom.buildStatus={status}", f"-Daxiom.export.tasks={','.join(self.tasks)}",
                                     *self.export_tasks, *self.export_excludes])
        if rc:
            return {"ms": ms, "incomplete": rc < 0 or rc >= 124, "fallback": "export: " + self.log_line("export", "went wrong|ERROR|Axiom(?:atic)? cannot")}
        self.steps[-1]["launchDiffers"] = launch_differences(self.work / "baseline/classpaths.tsv", manifest)
        rc, spent = self.run("select", [self.axiom, "select", "--verbose", "--repo", ".", *self.target, "--golden", str(self.work / "baseline/golden.axb"),
                                        "--manifest", str(manifest), "--build-status", str(status), "--out", str(selected),
                                        "--gradle-filter-out", str(self.work / "filter.tsv"), "--reasons-out", str(reasons_out)])
        self.steps[-1].update(exportMs=ms, compileReused=self.reused("compile"), exportReused=self.reused("export"))
        ms += spent
        if rc:
            return {"ms": ms, "incomplete": rc < 0 or rc >= 124, "fallback": f"select exit {rc}: " + self.log_line("select", "ERROR|Exception")}
        rows = [line.split("\t") for line in manifest.read_text().splitlines()]
        # Tests that every change selects say nothing about how well this change was traced
        reasons = re.findall(r"^  -> RUN (.*)  \[(.*)\]$", (self.work / "logs" / self.step_id / "select.log").read_text(errors="replace"), re.M)
        always = [test for test, why in reasons if ALWAYS.match(why)]
        return {"ms": ms, "fallback": None, "always": always, "ids": [line for line in selected.read_text().split("\n") if line],
                "tasks": {row[0].rstrip(":") + ":" + row[1] for row in rows}}

    def single(self):
        """Selection and tests in one Gradle build, as a pull request would run it. It makes its own selection."""
        manifest, golden = self.work / "single/classpaths.tsv", self.work / "baseline/golden.axb"
        manifest.parent.mkdir(exist_ok=True)
        target = [f"-Daxiom.select.target={self.config['target']}"] if "target" in self.config else []
        return self.tests("axiom-single", [*self.gradle, "-I", self.env["AXIOM_AUDIT_INIT"], *self.init("export"), *self.init("filter"),
                                           f"-Daxiom.select.golden={golden}", f"-Daxiom.manifest={manifest}", *target,
                                           f"-Daxiom.select.command={shutil.which(self.axiom)}", f"-Daxiom.export.tasks={','.join(self.tasks)}",
                                           "--continue", ":axiomSelect", *self.tasks, *self.export_excludes])

    def arm(self, name, selection):
        if name == "full":
            return self.full()
        if name == "axiom-single":
            return self.single()
        if name in ("axiom-run", "axiom-gradle"):
            if selection["fallback"]:
                return None  # the full run is the result
            if not selection["ids"]:
                return {"exit": 0, "ms": selection["ms"], "tests": {}}
            if name == "axiom-gradle":
                arm = self.tests(name, [*self.gradle, "-I", str(HERE / "results.init.gradle.kts"), *self.init("filter"),
                                        f"-Daxiom.selected.file={self.work / 'filter.tsv'}", "--continue", *self.tasks])
            else:
                outcome = self.work / "logs" / self.step_id / "outcome.tsv"
                outcome.unlink(missing_ok=True)
                rc, ms = self.run(name, [self.axiom, "run", "--manifest", str(self.work / "classpaths.tsv"), "--tests",
                                         f"@{self.work / 'selected.txt'}", "--golden", str(self.work / "baseline/golden.axb"),
                                         "--reconcile-out", str(outcome), *self.args.run_args.split()])
                tests, incomplete = native_results(outcome, len(selection["ids"]))
                arm = {"exit": rc, "ms": ms, "tests": tests, "incomplete": incomplete}
            arm["ms"] += selection["ms"]
            return arm
        return self.tests(name, self.args.third[1], AXIOM_AUDIT_BASE=self.base["revision"], AXIOM_AUDIT_REVISION=self.git("rev-parse", "HEAD"))

    # -- one step

    def step(self, step_id, kind, note):
        self.step_id = step_id
        step = {"id": step_id, "kind": kind, "note": note, "base": self.base["revision"]}
        self.steps.append(step)
        rc, step["compileMs"] = self.run("compile", [*self.gradle, *self.config["compile"]])
        if rc:
            step["result"] = "does not compile: " + self.log_line("compile", "error:|^e: |went wrong")
            return self.save(step)
        selection = self.select()
        # Rotate, so that no arm always has the warm file cache
        arms = self.args.arms[len(self.steps) % len(self.args.arms):] + self.args.arms[:len(self.steps) % len(self.args.arms)]
        runs = {name: self.arm(name, selection) for name in arms}
        full = runs["full"]
        ids = selection.get("ids", [])
        chosen, always = Selection(ids), Selection(selection.get("always", []))

        def runs_it(key):
            return selection["fallback"] or key[0] not in selection["tasks"] or chosen.covers(key[1], key[2])

        failed = failing(full["tests"])
        new = failed - self.base["failing"]
        flaky = {k for k in new if full["tests"][k][-1] == "SUCCESS" and "[" not in k[2]}
        missed = {k for k in new if not runs_it(k)}
        # A selection is a prediction. Each arm must independently reproduce the failure.
        absent = {name: step_missed(new, run["tests"], name == "axiom-run")
                  for name, run in runs.items() if run is not None}
        axiom_runs = {name: runs[name] for name in AXIOM_ARMS if name in absent}
        missed_failures = missed.union(*(absent[name] for name in axiom_runs))
        passed_there = {k for name, run in axiom_runs.items() for k in absent[name] - missed
                        if axiom_passed(k, run["tests"], name == "axiom-run")}
        doubt = missed_failures - flaky
        if doubt:
            rerun = self.full("rerun", sorted({k[0] for k in doubt}))
            # Missing, skipped or interrupted on the rerun is no evidence of a flaky test.
            if not incomplete_run(rerun):
                again = rerun["tests"]
                flaky |= {k for k in doubt - failing(again) if "SUCCESS" in again.get(k, [])}
        missed_failures -= flaky
        # A successful empty selection is legal. An empty reference run proves nothing.
        incomplete = {name for name, run in runs.items() if run is not None and incomplete_run(run)}
        if selection.get("incomplete"):
            step["selectionIncomplete"] = True
            incomplete.update(name for name, run in runs.items() if run is None)
        if not any(set(results) - {"SKIPPED"} for results in full["tests"].values()):
            incomplete.add("full")
        # `axiomatic run` starts its own JVMs, so a test can fail there that Gradle passes
        only_axiom = {(c, n) for run in axiom_runs.values() for _, c, n in failing(run["tests"])} - {
            (c, name) for _, c, n in failed | self.base["failing"] for name in (n, ARGUMENTS.sub("", n))}
        only_axiom = {k for k in only_axiom if not any(c == k[0] and n in CLASS_RESULTS for _, c, n in failed)}
        known = {ARGUMENTS.sub("", f"{c}#{n}") for _, c, n in self.base["tests"]}
        verdict = "failures caught" if new - flaky else "no new failure"
        if incomplete.intersection(("full", *AXIOM_ARMS)):
            verdict = "inconclusive"
        if missed_failures:
            verdict = "missed"
        step.update({
            "result": verdict,
            "missedFailures": texts(missed_failures),
            "tests": len(full["tests"]), "selected": len(ids), "fallback": selection["fallback"], "selectMs": selection["ms"],
            "selectedAlways": len(selection.get("always", [])), "selectedPassing": sum(1 for k in full["tests"] if k not in failed and chosen.covers(k[1], k[2])),
            "newFailures": texts(new), "alwaysSelectedFailures": texts(k for k in new if always.covers(k[1], k[2])),
            "failedOnlyUnderAxiom": sorted(f"{c}#{n}" for c, n in only_axiom), "missed": texts(missed - flaky), "passedUnderAxiom": texts(passed_there - flaky),
            "flaky": texts(flaky), "flakyUnselected": texts(flaky & missed), "baselineFailures": texts(failed & self.base["failing"]),
            "newTestsNotSelected": texts(k for k in full["tests"] if not runs_it(k) and ARGUMENTS.sub("", f"{k[1]}#{k[2]}") not in known),
            "unattributedFailure": bool(full["exit"] and not failed),
            "arms": {name: None if run is None else {
                "ms": run["ms"], "exit": run["exit"], "cacheReused": self.reused(name), "executed": len(run["tests"]), "incomplete": name in incomplete,
                "ran": sum(set(results) != {"SKIPPED"} for results in run["tests"].values()),
                # What the tests of this arm take in the full run: the size of the selection without the noise of its own run
                "workMs": work_ms(full, run["tests"], name == "axiom-run"),
                # The third command is judged like Axiomatic: what the full run saw fail and it did not
                "missed": texts(absent[name] - flaky),
            } for name, run in runs.items()},
        })
        self.last_full = full
        self.save(step, {"selected": ids, "arms": {n: r and rows_of(r["tests"]) for n, r in runs.items()}})

    def save(self, step, raw=None):
        (self.work / "raw").mkdir(exist_ok=True)
        (self.work / "raw" / f"{step['id']}.json").write_text(json.dumps({**step, "raw": raw}, indent=1))
        (self.work / "report.json").write_text(json.dumps({**self.about, "steps": self.steps}, indent=1))
        arms = "  ".join(f"{n} {a['ms'] / 1000:.0f} s" if a else f"{n} fallback" for n, a in step.get("arms", {}).items())
        print(f"{step['id']:<28} {step['result']:<16} failed {len(step.get('newFailures', []))}, missed {len(step.get('missedFailures', []))}, "
              f"selected {step.get('selected', '-')} ({step.get('selectedAlways', '-')} always)/{step.get('tests', '-')}, "
              f"failed only under Axiomatic {len(step.get('failedOnlyUnderAxiom', []))}  {arms}", flush=True)

    # -- the two kinds of audit

    def start(self):
        java = next((l for l in output("java", "-version").splitlines() if ' version "' in l), "")  # not the line about JAVA_TOOL_OPTIONS
        if "java" in self.config and not re.search(rf'"{re.escape(self.config["java"])}\b', java):
            sys.exit(f"The config needs JDK {self.config['java']}, but java is {java}. Set JAVA_HOME and PATH.")
        if not (self.repo / ".git").is_dir():
            self.repo.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run(["git", "clone", "-q", "--filter=blob:none", "--no-checkout", self.config["url"], self.repo], check=True)
            # A clone of a local checkout has its branches only, not what they track
            subprocess.run(["git", "fetch", "-q", "origin", self.config["sha"]], cwd=self.repo, check=True)
        self.checkout(self.config["sha"])
        cpu = output("sysctl", "-n", "machdep.cpu.brand_string") if sys.platform == "darwin" else platform.processor()
        memory = os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") / 2**30
        self.about = {"config": {k: v for k, v in self.config.items() if k != "changes"}, "arms": self.args.arms,
                      "third": self.args.third, "axiom": output(self.axiom, "--version"),
                      "axiomRevision": output("git", "describe", "--always", "--dirty", "--abbrev=40", cwd=HERE),
                      "java": java, "gradle": next(l for l in output(*self.gradle[:len(self.config.get("gradle", [1]))], "--version", cwd=self.repo).splitlines() if l.startswith("Gradle ")),
                      "gradleArgs": self.gradle[1:], "machine": f"{platform.platform()}, {cpu}, {os.cpu_count()} CPUs, {memory:.0f} GiB"}

    def changes(self):
        self.step_id = "baseline"
        self.baseline()
        self.about["baseline"] = about_baseline(self.base)
        for change in self.config["changes"]:
            if self.args.only and change["id"] not in self.args.only:
                continue
            self.checkout(self.config["sha"])
            if "revert" in change:
                self.revert(change)
                continue
            self.edit(change)
            self.step(change["id"], change["kind"], change.get("note", ""))
        self.checkout(self.config["sha"])

    def edit(self, change):
        for edit in change.get("edits", [change]):
            path = self.repo / edit["file"]
            if edit.get("delete"):
                path.unlink()
            elif "create" in edit:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(edit["create"])
            else:
                text = path.read_text()
                if text.count(edit["find"]) != 1:
                    sys.exit(f"{change['id']}: expected {edit['find']!r} once in {edit['file']}, found {text.count(edit['find'])}")
                path.write_text(text.replace(edit["find"], edit["replace"]))

    def revert(self, change):
        """Takes a past commit back but keeps the tests of today, which can then fail. If they no longer compile, takes them back too."""
        for keep_tests in ((False,) if change["kind"] == "test" else (True, False)):
            self.checkout(self.config["sha"])
            patch = reverse_patch(self.repo, change["revert"], keep_tests)
            if subprocess.run(["git", "apply", "--index", "-"], cwd=self.repo, input=patch, stderr=subprocess.DEVNULL).returncode:
                continue
            self.step(change["id"], change["kind"], change.get("note", ""))
            self.steps[-1]["testsKept"] = keep_tests
            if not self.steps[-1]["result"].startswith("does not compile"):
                return
            if keep_tests:
                self.steps.pop()
        if not self.steps or self.steps[-1]["id"] != change["id"]:
            self.steps.append({"id": change["id"], "kind": change["kind"], "result": "does not apply"})

    def commits(self):
        spec = self.config["commits"]
        commits = self.git("rev-list", "--first-parent", "--reverse", f"{spec['from']}..{spec['to']}").split()
        self.checkout(spec["from"])
        self.about["commitBaselines"] = []
        self.last_full = None
        for i, commit in enumerate(commits):
            # The baseline is the capture that a default branch job would have made at the commit before
            self.step_id = f"baseline-{i:02d}"
            self.baseline(self.last_full)
            self.last_full = None
            self.about["commitBaselines"].append(about_baseline(self.base))
            self.checkout(commit)
            self.step(f"commit-{i + 1:02d}-{commit[:9]}", "commit", self.git("log", "-1", "--format=%s"))


def reverse_patch(repo, commit, keep_tests):
    return subprocess.run(["git", "diff", "--binary", "--no-ext-diff", "--no-color", "--no-renames", commit, commit + "^1", "--", ".", *([NOT_TESTS] if keep_tests else [])],
                          cwd=repo, check=True, stdout=subprocess.PIPE).stdout


def work_ms(full, tests, native=False):
    # Gradle reports the same task and invocation in both runs. Only the native runner aggregates by method.
    def identity(task, cls, name):
        return (cls, ARGUMENTS.sub("", name)) if native else (task, cls, name)
    ran = {identity(*key) for key, results in tests.items() if set(results) != {"SKIPPED"}}
    return sum(ms for key, ms in full.get("times", {}).items() if identity(*key) in ran)


def launch_differences(before, after):
    """What differs in how the test tasks start their JVMs: columns 5 to 7 of the manifest, without the values."""
    def rows(file):
        out = {}
        for line in file.read_text().splitlines():
            cells = line.split("\t")
            launch = {}
            for entry in base64.b64decode(cells[6]).decode().split("\n") if len(cells) > 6 else []:
                key, _, value = entry.partition("=")
                launch.setdefault(key, []).append(value)
            out[tuple(cells[:2])] = {**launch, "systemProperties": cells[4:5], "maxHeap": cells[5:6]}
        return out
    if not before.is_file():
        return []
    old, new = rows(before), rows(after)
    return sorted({key for task in old.keys() & new.keys() for key in old[task].keys() | new[task].keys() if old[task].get(key) != new[task].get(key)})


def native_results(path, expected):
    """Reconciliation also marks a worker crash as failed. Keep the original TSV in this step's logs."""
    rows = path.read_text().splitlines()[1:] if path.exists() else []
    tests, incomplete = {}, len(rows) != expected
    for line in rows:
        fields = line.split("\t")
        if len(fields) != 5 or not fields[3].isdigit():
            incomplete = True
            continue
        test_id, outcome, _, invocations, detail = fields
        # A removed method needs no extra execution if the runner already ran every remaining method by name.
        if outcome == "covered_by_class" and int(invocations) == 0:
            continue
        if outcome in ("duplicate", "filtered_out", "other_lane"):
            continue
        # An aggregate across tasks can have positive invocations from one task and a dead worker in another.
        if outcome == "failed" and detail and not detail.startswith("ran "):
            incomplete = True
            continue
        if outcome not in ("passed", "failed", "skipped", "aborted", "covered_by_class") or (
                outcome != "skipped" and int(invocations) == 0):
            incomplete = True
            continue
        tests.setdefault(("", *names(test_id)), []).append(outcome.upper())
    return tests, incomplete


def incomplete_run(run):
    return (run.get("incomplete", False) or run["exit"] not in (0, 1)
            or (run["exit"] == 1 and not failing(run["tests"])))


def failing(tests):
    return {key for key, results in tests.items() if {"FAILURE", "FAILED"} & set(results)}


def axiom_passed(key, tests, native):
    if not native:
        return "SUCCESS" in tests.get(key, [])
    _, cls, name = key
    return any("PASSED" in tests.get(("", cls, n), []) for n in (name, ARGUMENTS.sub("", name)))


def step_missed(failures, tests, native=False):
    ran = failing(tests)
    if not native:
        return failures - ran
    # The native runner has no per-task result and can report a whole class as individual methods.
    classes = {cls for _, cls, _ in ran}
    return {k for k in failures if ("", k[1], k[2]) not in ran and ("", k[1], ARGUMENTS.sub("", k[2])) not in ran
            and not (k[2] in CLASS_RESULTS and k[1] in classes)}


def texts(keys):
    return sorted(f"{task} {cls}#{name}" for task, cls, name in keys)


def rows_of(tests):
    return sorted([*key, ",".join(results)] for key, results in tests.items())


def about_baseline(base):
    return {**{k: base[k] for k in ("revision", "ms", "captureMs", "captureExit", "error")},
            "tests": len(base["tests"]), "failing": texts(base["failing"])}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("config")
    parser.add_argument("--work", required=True)
    parser.add_argument("--changes", action="store_true")
    parser.add_argument("--commits", action="store_true")
    parser.add_argument("--only", type=lambda s: s.split(","))
    parser.add_argument("--arms", type=lambda s: s.split(","), default=["full", "axiom-run"])
    parser.add_argument("--third", nargs=2, metavar=("NAME", "COMMAND"))
    parser.add_argument("--timeout", type=float, default=3600, help="seconds for one command")
    parser.add_argument("--gradle-args", default="")
    parser.add_argument("--run-args", default="")
    args = parser.parse_args()
    if not {"full"} <= set(args.arms) <= {"full", *AXIOM_ARMS} or args.changes == args.commits:
        parser.error("choose --changes or --commits, and arms from full (required), axiom-run, axiom-gradle and axiom-single")
    if args.third:
        if args.third[0] in ("full", *AXIOM_ARMS):
            parser.error("choose a different name for the third arm")
        args.arms.append(args.third[0])
    audit = Audit(json.loads(Path(args.config).read_text()), args)
    audit.start()
    audit.changes() if args.changes else audit.commits()
    (audit.work / "report.json").write_text(json.dumps({**audit.about, "steps": audit.steps}, indent=1))
    missed = sum(len(s.get("missedFailures", [])) for s in audit.steps)
    print(f"{len(audit.steps)} steps, {sum(bool(s.get('newFailures')) for s in audit.steps)} with new failures, "
          f"{missed} missed failure(s). {audit.work / 'report.json'}")
    return 2 if missed else int(any(s["result"] == "inconclusive" for s in audit.steps))


if __name__ == "__main__":
    sys.exit(main())
