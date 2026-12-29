#!/usr/bin/env python3
"""What pts.py shares must hold no name of the project, and a reverted commit must keep today's tests."""
import contextlib, io, json, subprocess, sys, tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent / "audit"))
import audit, pts

SECRET = "com.secret.RateTable"
arm = {"ms": 10, "exit": 1, "executed": 3, "ran": 2, "workMs": 5, "missed": [f":app:test {SECRET}#a"]}
step = {"launchDiffers": ["declaredInputs", SECRET], "id": SECRET, "kind": "source", "note": SECRET, "base": SECRET, "result": "missed", "tests": 3, "selected": 1, "selectedAlways": 0,
        "selectMs": 4, "exportMs": 3, "compileReused": True, "exportReused": SECRET, "compileMs": 1, "fallback": f"select exit 1: {SECRET}", "newFailures": [SECRET], "flaky": [], "missed": [SECRET],
        "failedOnlyUnderAxiom": [SECRET], "arms": {"full": arm, "axiom-gradle": None, SECRET: arm}}
report = {"config": {"url": SECRET}, "third": [SECRET, f"./gradlew -Dpts.profile=FAST {SECRET}"], "axiom": f"axiomatic 0.14.0 {SECRET}",
          "java": f'java version "17.0.11" {SECRET}', "gradle": "Gradle 8.14.2", "machine": SECRET, "baseline": {"tests": 3, "failing": [SECRET], "ms": 1, "captureMs": 2, "error": SECRET},
          "steps": [step, {"id": "b", "kind": SECRET, "result": f"does not compile: {SECRET}"}]}
shared = pts.share(report, {}, lambda *_: [1, 2])
assert "ecret" not in json.dumps(shared) and "RateTable" not in json.dumps(shared), shared
assert shared["ptsProfile"] == "fast" and shared["axiomatic"] == "0.14.0"
assert shared["steps"][0]["arms"]["axiom-gradle"]["ms"] == 14, "a fallback costs the attempt and the full run"
assert shared["steps"][0]["why"]["launchDiffers"] == ["declaredInputs", "other"]
assert shared["steps"][0]["arms"]["pts"]["missed"] == 1 and shared["steps"][1]["result"] == "does not compile"
assert [shared["steps"][0][k] for k in ("axiomExportMs", "compileReused", "exportReused")] == [3, True, False]
pts.table(shared)
invalid = pts.share({**report, "steps": [{**step, "result": "inconclusive"}]}, {}, lambda *_: [1, 2])
assert invalid["steps"][0]["result"] == "inconclusive"
pts.table(invalid)
def comparison(pts_arm, **overrides):
    arms = {"full": arm, "axiom-single": {**arm, "missed": []}, "axiom-gradle": arm, SECRET: pts_arm}
    sample = {**step, "fallback": None, "arms": arms, **overrides}
    data = pts.share({**report, "steps": [sample]}, {}, lambda *_: [1, 2])
    output = io.StringIO()
    with contextlib.redirect_stdout(output):
        pts.table(data)
    assert SECRET not in output.getvalue() + json.dumps(data)
    return output.getvalue()


summary = comparison(arm)
assert "axiom-single 0, PTS 1" in summary and "axiom-gradle 1, PTS 1" in summary, summary
for invalid_arm in ({**arm, "exit": 124}, {**arm, "exit": -9}, {**arm, "incomplete": True}):
    summary = comparison(invalid_arm)
    assert "inconclusive" in summary and "Faster" not in summary, summary

# A run that configures the build is slower for a reason that has nothing to do with its selection
uneven = {"full": arm, "axiom-single": {**arm, "cacheReused": False}, SECRET: {**arm, "cacheReused": True}}
assert "axiom-single also configured the build" in comparison(arm, arms=uneven)
uneven["axiom-single"]["cacheReused"] = True
assert "configured" not in comparison(arm, arms=uneven)

modes = {"full": arm, "axiom-single": {**arm, "exit": 124}, "axiom-gradle": arm, SECRET: arm}
summary = comparison(arm, arms=modes, result="inconclusive")
assert "axiom-single inconclusive" in " ".join(summary.split()) and "axiom-gradle 1, PTS 1" in summary, summary
modes.update({"axiom-gradle": None, "axiom-single": arm})
summary = comparison(arm, arms=modes, fallback="timeout", selectionIncomplete=True, result="inconclusive")
assert "axiom-gradle inconclusive" in " ".join(summary.split()) and "axiom-single 1, PTS 1" in summary, summary

for field, text in (("axiom", "https://10.23.45.67/x 0.14.0"), ("gradle", "Secret 8.14.2"), ("gradle", "Gradle \uff12.\uff11"), ("gradle", "Gradle 10.23.45.67")):
    assert pts.version(text, {"axiom": "axiom(?:atic)? ", "gradle": "Gradle "}[field]) is None, text

with tempfile.TemporaryDirectory() as tmp:
    logs = Path(tmp) / "logs/s"
    logs.mkdir(parents=True)
    head = "tasks\treason\tlane\tselected\thistorical_us\n"
    (logs / "reasons.tsv").write_text(head + f":{SECRET}\tcode-change\tfast\t6\t5000\n:x\tjar-change\theavy\t2\t1000\n:x\tunsealed\tfast\t1\t1\n")
    reasons = [line.join(("  -> RUN t#a  [b]  [", "]")) for line in (
        f"UNTRACED_CLASS:{SECRET}", "UNSEALED, UNTRACED_CLASS:x", "TASK:x, TASK_RES:x", "NEVER_RECORDED:x", "H:a, UNTRACED_CLASS:x", "H:a, H:b, H:c (+2 more)", "TASK:x", "TASK:x", "UNSEALED")]
    assert pts.selected_because(logs, reasons) == {"code-change": 2, "untraced-class": 2, "never-recorded": 1, "task-wide": 3, "unsealed": 1}
    (logs / "reasons.tsv").write_text(head + f":x\t{SECRET}\tfast\t1\t1\n")
    assert pts.selected_because(logs, []) is None, "an unknown label is no reason to guess"
    (logs / "reasons.tsv").write_text(head + ":x\tcode-change\tfast\t5\t1\n")
    (logs / "select.log").write_text(f"""      - EXTERNAL_JAR {SECRET}
  -> RUN {SECRET}#a\u2028  * TASK:x [INVALIDATED]  [TASK:app:test, M:{SECRET}#b (+4 more)]
  * TASK:{SECRET} [INVALIDATED] \u2014 solely by TASK: 455, also matched other reasons: 161 (conservative: classes directory inventory changed ({SECRET}))
      - CLASSES_DIR_INVENTORY app/build (+1 added: {SECRET}; -2 removed: {SECRET}, {SECRET})
      - RATETABLE x
  * TASK:b [INVALIDATED] \u2014 solely by TASK: 1, also matched other reasons: 0 (conservative: {SECRET})
""")
    why = pts.causes(tmp, "s")
    assert why["selectedBecause"] == {"code-change": 5}, why
    assert why["tasks"] == [{"invalidated": True, "onlyByTask": 455, "alsoOther": 161, "blocker": "classes-directory-inventory",
                             "changes": {"CLASSES_DIR_INVENTORY": {"entries": 1, "addedClasses": 1, "removedClasses": 2}}},
                            {"invalidated": True, "onlyByTask": 1, "alsoOther": 0, "blocker": "other", "changes": {}}], why
    pts.check(why)
    row = pts.share({**report, "steps": [{**step, "id": "s", "kind": "control", "fallback": None}]}, {}, lambda *_: None, lambda s: pts.causes(tmp, s))["steps"][0]
    assert row["why"]["selectedBecause"] is None, "the reasons do not add up to the selection"
    (logs.parent / "baseline").mkdir()
    (logs.parent / "baseline/snapshot.log").write_text(f"""  tests per reason (a test can have several):
        48  FILE_IN_BUILD_DIR
         2  {SECRET.replace(".", "_")}
  call sites that unseal the most tests:
        50  DYNAMIC_PROXY
        50  FILE_IN_BUILD_DIR @ {SECRET}
""")
    assert pts.unsealed(tmp) == {"FILE_IN_BUILD_DIR": 48, "OTHER": 2}
    (logs / "pts.log").write_text("Predictive Test Selection: 9 of 1 test classes selected")
    assert pts.pts_classes(tmp, "s", "pts") is None
    for text in ("-1 of 2", "1.5 of 10", "0 of 0"):
        (logs / "pts.log").write_text(f"Predictive Test Selection: {text} test classes selected")
        assert pts.pts_classes(tmp, "s", "pts") is None, text

    report["steps"][0]["tests"] = SECRET
    (Path(tmp) / "report.json").write_text(json.dumps(report))
    run = subprocess.run([sys.executable, pts.__file__, "share", "--work", tmp, "--out", Path(tmp) / "share.json"], text=True, capture_output=True)
    assert run.returncode == 1 and "ecret" not in run.stdout + run.stderr and not (Path(tmp) / "share.json").exists(), run
main_java = Path(__file__).parent.parent / "jvm/axiom-agent/src/main/java/dev/axiom"
analysis = (main_java / "hash/TaskEnvironmentAnalysis.java").read_text()
assert set(pts.re.findall(r"ChangeCategory\.([A-Z_]+)", analysis)) <= set(pts.CATEGORIES), "a category that pts.py does not know"
def starts(texts):
    return texts if isinstance(texts, tuple) else (texts,)


assert all(text in analysis for texts in pts.BLOCKERS.values() for text in starts(texts)), "an explanation that the selector no longer gives"
for phrase in pts.re.findall(r'(?:(?:blockReason|gateFailure) = |ClassQualification\.fail\()"([^"]+)"|"conservative: ([^"]{3,})"|return "([a-zA-Z][^"]*(?:shadow|scanner|ArchUnit|JDK|Class-Path)[^"]*)"', analysis):
    phrase = next(filter(None, phrase))
    assert any(phrase.startswith(texts) for texts in pts.BLOCKERS.values()), f"pts.py does not know: {phrase}"
script = (Path(__file__).parent.parent / "gradle/axiom-export.init.gradle.kts").read_text()
keys = set(pts.re.findall(r'put\("(\w+)", ', script)) | set(pts.re.findall(r'append\("(?:\\n)?(\w+)="\)', script))
assert "declaredInputs" in keys and keys <= set(pts.LAUNCH), keys - set(pts.LAUNCH)
labels = set(pts.re.findall(r'[?:] "([a-z-]+)"', (main_java / "cli/SelectionCosts.java").read_text()))
assert labels - {"fast", "heavy"} == set(pts.SELECTOR_LABELS), labels
for bad in ({"kind": SECRET}, {SECRET: 1}, {"why": {"RateTable": 1}}, {"secretCompany": 1}, {"kind": "jar-manifest"}, {"tests": 1.5}, {"axiomatic": SECRET}, {"steps": [{"x": [SECRET]}]}):
    try:
        pts.check(bad)
    except ValueError as error:
        assert SECRET not in str(error)
    else:
        raise AssertionError(bad)

assert pts.kind_of(["app/src/main/java/A.kt", "app/src/test/java/ATest.kt"]) == "source"
assert pts.kind_of(["app/src/testDebug/java/ATest.kt"]) == "test" and pts.kind_of(["README.md"]) is None
assert pts.kind_of(["gradle/libs.versions.toml"]) == "build" and pts.kind_of(["a/src/main/res/x.xml", "a/src/main/A.kt"]) == "mixed"

with tempfile.TemporaryDirectory() as tmp:
    repo = Path(tmp) / "repo"
    repo.mkdir()
    main, test = repo / "src/main/A.kt", repo / "src/test/ATest.kt"

    def commit(name, a, b):
        for file, text in ((main, a), (test, b)):
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(text)
        subprocess.run(["git", "add", "."], cwd=repo, check=True)
        subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", name], cwd=repo, check=True)
        return pts.git(repo, "rev-parse", "HEAD").strip()

    subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
    commit("one", "old", "old test")
    fix = commit("two", "fixed", "new test")
    (repo / "README").write_text("x")
    base = commit("three", "fixed", "new test")
    assert pts.applies(repo, base, fix, True)
    subprocess.run([sys.executable, pts.__file__, "plan", "--repo", repo, "--tasks", "test", "--compile", "testClasses", "--out", Path(tmp) / "plan.json"], check=True)
    assert [c.get("revert", c["kind"]) for c in json.loads((Path(tmp) / "plan.json").read_text())["changes"]] == ["control", fix, "rebuild"]

    it = audit.Audit.__new__(audit.Audit)
    it.repo, it.config, it.steps, seen = repo, {"sha": base}, [], []

    def fake_step(step_id, kind, note):
        seen.append((main.read_text(), test.read_text()))
        it.steps.append({"id": step_id, "result": "does not compile: x" if len(seen) == 1 else "no new failure"})
    it.step = fake_step
    it.revert({"id": "c", "kind": "source", "revert": fix})
    assert seen == [("old", "new test"), ("old", "old test")], seen
    assert len(it.steps) == 1 and it.steps[0]["testsKept"] is False
print("pts tests passed")
