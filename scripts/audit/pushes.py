#!/usr/bin/env python3
"""Prototype: does a pull request save tests when later pushes reuse what passed on earlier ones?

  pushes.py CONFIG.json --work DIR --pr a,b,-a [--pr ...]     each PR starts at the baseline; -a takes edit a back
  pushes.py CONFIG.json --work DIR --pr-commits MERGE         the commits of a merged pull request, on a baseline of where it began
  pushes.py CONFIG.json --work DIR --pushes-from-commits      the config's commits as the pushes of one PR

Every push compiles and exports once, then runs in the same tree:
  today   selects against main's baseline and runs that
  reuse   also selects against the store of the push before and runs the smaller selection. The developer waits for it
  record  runs the selection of `reuse` again in Gradle, recorded, and stores it with `promote --pull-request`. In CI this
          is a job of its own that nobody waits for. Here it has always finished before the next push: the best case
  full    every test, without Axiomatic. A new failure that an arm does not reproduce is a miss.
--runner axiom runs the first two with `axiomatic run`, as the action's pr mode does, and not in Gradle.
"""
import argparse, hashlib, json, shutil, sys, zipfile
from pathlib import Path

from audit import ARGUMENTS, Audit, failing, native_results, step_missed, texts, work_ms


class Pushes(Audit):
    def classes(self):
        """What is on the classpaths of the test tasks, by file: every arm has to run what was selected on."""
        entries = {Path(e) for line in (self.work / "classpaths.tsv").read_text().splitlines()
                   for e in line.split("\t")[3].split(":") if e.startswith(f"{self.repo}/")}
        found = {}
        for entry in entries:
            for file in (f for f in (entry.rglob("*") if entry.is_dir() else [entry]) if f.is_file()):
                if file.suffix == ".jar":  # a jar built again has other timestamps, also in its manifest
                    with zipfile.ZipFile(file) as jar:
                        found[str(file)] = sorted((i.filename, i.CRC) for i in jar.infolist() if i.filename != "META-INF/MANIFEST.MF")
                else:
                    found[str(file)] = hashlib.sha256(file.read_bytes()).hexdigest()
        return found

    def choose(self, name, golden):
        """Selects against one store: the IDs and milliseconds, or None and why."""
        out, tsv = self.work / f"{name}.txt", self.work / f"{name}.tsv"
        for old in (out, tsv):
            old.unlink(missing_ok=True)
        rc, ms = self.run(f"select-{name}", [self.axiom, "select", "--repo", ".", *self.target, "--golden", str(golden),
                                             "--manifest", str(self.work / "classpaths.tsv"), "--build-status", str(self.work / "status.txt"),
                                             "--out", str(out), "--gradle-filter-out", str(tsv)])
        return ([line for line in out.read_text().split("\n") if line] if rc == 0 else None), ms

    def filtered(self, name, tsv, ids, *more):
        if not ids:
            return {"exit": 0, "ms": 0, "tests": {}, "times": {}}
        return self.tests(name, [*self.gradle, "-I", self.env["AXIOM_AUDIT_INIT"], *self.init("filter"),
                                 f"-Daxiom.selected.file={tsv}", *more, "--continue", *self.tasks])

    def selected(self, name, source, ids, golden):
        """What a pull request job does with a selection."""
        if self.args.runner == "gradle" or not ids:
            return self.filtered(name, self.work / f"{source}.tsv", ids)
        outcome = self.work / "logs" / self.step_id / f"{name}.tsv"
        outcome.unlink(missing_ok=True)
        rc, ms = self.run(name, [self.axiom, "run", "--manifest", str(self.work / "classpaths.tsv"), "--tests", f"@{self.work / (source + '.txt')}",
                                 "--golden", str(golden), "--reconcile-out", str(outcome), *self.args.run_args.split()])
        tests, incomplete = native_results(outcome, len(ids))
        return {"exit": rc, "ms": ms, "tests": tests, "incomplete": incomplete}

    def push(self, pr, number, note, store):
        self.step_id = f"{pr}-{number}"
        main = self.work / "baseline/golden.axb"
        step = {"id": self.step_id, "pr": pr, "push": number, "note": note}
        self.steps.append(step)
        rc, step["compileMs"] = self.run("compile", [*self.gradle, *self.config["compile"]])
        if rc:
            step["result"] = "does not compile"
            return store
        for name in ("classpaths.tsv", "classpaths.tsv.env", "status.txt"):
            (self.work / name).unlink(missing_ok=True)
        rc, step["exportMs"] = self.run("export", [*self.gradle, *self.init("export"), *self.init("build-status"),
                                                   f"-Daxiom.manifest={self.work / 'classpaths.tsv'}", f"-Daxiom.buildStatus={self.work / 'status.txt'}",
                                                   f"-Daxiom.export.tasks={','.join(self.tasks)}", *self.export_tasks, *self.export_excludes])
        classes = self.classes()
        ids, select_ms = self.choose("main", main)
        if rc or ids is None:
            sys.exit(f"{self.step_id}: export or selection failed, see the logs")
        reuse_ids, golden, chosen, reuse_ms = ids, main, "main", select_ms
        if store:
            other, ms = self.choose("push", store)
            reuse_ms += ms
            step["selectedAgainstPush"] = None if other is None else len(other)
            if other is not None and len(other) < len(ids):
                reuse_ids, golden, chosen = other, store, "push"

        native = self.args.runner == "axiom"

        def today():
            run = self.selected("today", "main", ids, main)
            return run, run["ms"] + select_ms, {}

        def reuse():
            run = self.selected("reuse", chosen, reuse_ids, golden)
            return run, run["ms"] + reuse_ms, {}

        def record():
            witness, out = self.work / "witness", self.work / "stores" / self.step_id
            shutil.rmtree(witness, ignore_errors=True)
            shutil.rmtree(out, ignore_errors=True)
            witness.mkdir()
            run = self.filtered("record", self.work / f"{chosen}.tsv", reuse_ids, *self.init("shadow"),
                                f"-Daxiom.home={self.env['AXIOM_HOME']}", f"-Daxiom.witness.dir={witness}", *self.args.capture_args.split())
            (self.work / "revision").write_text(self.step_id)
            code, ms = self.run("promote", [self.axiom, "promote", "--pull-request", "--repo", ".", *self.target, "--golden", str(golden),
                                            "--manifest", str(self.work / "classpaths.tsv"), "--build-status", str(self.work / "status.txt"),
                                            "--witness-dir", str(witness), "--results-revision", str(self.work / "revision"),
                                            "--target-revision", self.step_id, "--out", str(out)])
            return run, run["ms"] + ms, {"testMs": run["ms"], "promoteMs": ms, "stored": code == 0,
                                                    "storeProblem": self.log_line("promote", "ERROR|Exception") if code else None}

        arms = {"today": today, "reuse": reuse, "record": record, "full": lambda: (lambda run: (run, run["ms"], {}))(self.full())}
        order = list(arms)
        order = order[len(self.steps) % 4:] + order[:len(self.steps) % 4]
        runs = {name: arms[name]() for name in order}
        after = self.classes()
        changed = sorted(f for f in classes.keys() | after.keys() if classes.get(f) != after.get(f))
        if changed:
            sys.exit(f"{self.step_id}: {len(changed)} files changed after the selection, so this push proves nothing: {changed[:5]}")
        full = runs["full"][0]
        new = failing(full["tests"]) - self.base["failing"]
        known = {(c, ARGUMENTS.sub("", n)) for _, c, n in failing(full["tests"]) | self.base["failing"]}
        step.update(tests=len(full["tests"]), newFailures=len(new), selectedToday=len(ids), selectedReuse=len(reuse_ids), against=chosen,
                    arms={name: {"ms": ms, "exit": run["exit"], "ran": len(run["tests"]), "workMs": work_ms(full, run["tests"], native and name in ("today", "reuse")),
                                 "missed": texts(step_missed(new, run["tests"], native and name in ("today", "reuse"))),
                                 "incomplete": run.get("incomplete", False),
                                 "failsOnlyHere": texts(k for k in failing(run["tests"]) if (k[1], ARGUMENTS.sub("", k[2])) not in known), **more}
                          for name, (run, ms, more) in runs.items()})
        print(f"{self.step_id:<14} {note[:34]:<34} failed {len(new):>3}  today {len(ids):>3}  reuse {len(reuse_ids):>3} ({chosen})  missed "
              + "/".join(str(len(step["arms"][arm]["missed"])) for arm in ("today", "reuse", "record")) + "  seconds "
              + "  ".join(f"{name} {runs[name][1] / 1000:.1f}" for name in arms), flush=True)
        (self.work / "report.json").write_text(json.dumps({**self.about, "steps": self.steps}, indent=1))
        extra = runs["record"][2]
        # No store is always safe: the next push then compares with the one before, or with main
        return self.work / "stores" / self.step_id / "golden.axb" if extra["stored"] else store

    def pull_requests(self, prs):
        self.baseline()
        edits = {change["id"]: change for change in self.config["changes"]}
        for pr in prs:
            active, store = [], None
            for number, name in enumerate(pr.split(","), 1):
                if name.startswith("-"):
                    active.remove(name[1:])
                else:
                    active.append(name)
                self.checkout(self.config["sha"])
                for edit in active:
                    self.edit(edits[edit])
                store = self.push(f"pr{prs.index(pr) + 1}", number, name, store)
        self.checkout(self.config["sha"])

    def commit_pushes(self, name, start, commits):
        self.checkout(start)
        self.baseline()
        store = None
        for number, commit in enumerate(commits, 1):
            self.checkout(commit)
            store = self.push(name, number, self.git("log", "-1", "--format=%s"), store)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("config")
    parser.add_argument("--work", required=True)
    parser.add_argument("--pr", action="append", default=[])
    parser.add_argument("--pushes-from-commits", action="store_true")
    parser.add_argument("--pr-commits", metavar="MERGE")
    parser.add_argument("--runner", choices=("gradle", "axiom"), default="gradle")
    parser.add_argument("--run-args", default="", help="for axiomatic run")
    parser.add_argument("--timeout", type=float, default=900)
    parser.add_argument("--gradle-args", default="")
    parser.add_argument("--capture-args", default="", help="for the baseline and the recorded pushes, e.g. -Daxiom.classesPerJvm=1")
    args = parser.parse_args()
    if sum(map(bool, (args.pr, args.pr_commits, args.pushes_from_commits))) != 1:
        parser.error("choose --pr, --pr-commits or --pushes-from-commits")
    args.arms, args.third = ["full"], None
    audit = Pushes(json.loads(Path(args.config).read_text()), args)
    # Edits follow builds within milliseconds here. Gradle's file watcher can miss them and call the old classes up to date.
    audit.gradle.append("--no-watch-fs")
    if args.capture_args:
        audit.gradle += args.capture_args.split()
    audit.start()
    audit.step_id = "baseline"
    if args.pr:
        audit.pull_requests(args.pr)
    elif args.pr_commits:
        merge = args.pr_commits
        start = audit.git("merge-base", f"{merge}^1", f"{merge}^2")
        audit.commit_pushes(merge[:9], start, audit.git("rev-list", "--reverse", "--no-merges", f"{start}..{merge}^2").split())
    else:
        spec = audit.config["commits"]
        audit.commit_pushes("commits", spec["from"], audit.git("rev-list", "--first-parent", "--reverse", f"{spec['from']}..{spec['to']}").split())
    missed = {arm: sum(len(s["arms"][arm]["missed"]) for s in audit.steps if "arms" in s) for arm in ("today", "reuse", "record")}
    print(f"{len(audit.steps)} pushes, missed {missed}")
    return 2 if any(missed.values()) else 0


if __name__ == "__main__":
    sys.exit(main())
