#!/usr/bin/env python3
"""What pts.py shares must hold no name of the project, and a reverted commit must keep today's tests."""
import json, subprocess, sys, tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent / "audit"))
import audit, pts

SECRET = "com.secret.RateTable"
arm = {"ms": 10, "exit": 1, "executed": 3, "ran": 2, "workMs": 5, "missed": [f":app:test {SECRET}#a"]}
step = {"id": SECRET, "kind": "source", "note": SECRET, "base": SECRET, "result": "missed", "tests": 3, "selected": 1, "selectedAlways": 0,
        "selectMs": 4, "compileMs": 1, "fallback": f"select exit 1: {SECRET}", "newFailures": [SECRET], "flaky": [], "missed": [SECRET],
        "failedOnlyUnderAxiom": [SECRET], "arms": {"full": arm, "axiom-gradle": None, SECRET: arm}}
report = {"config": {"url": SECRET}, "third": [SECRET, f"./gradlew -Dpts.profile=FAST {SECRET}"], "axiom": f"axiomatic 0.14.0 {SECRET}",
          "java": f'java version "17.0.11" {SECRET}', "gradle": "Gradle 8.14.2", "machine": SECRET, "baseline": {"tests": 3, "failing": [SECRET], "ms": 1, "captureMs": 2, "error": SECRET},
          "steps": [step, {"id": "b", "kind": SECRET, "result": f"does not compile: {SECRET}"}]}
shared = pts.share(report, {}, lambda *_: [1, 2])
assert "ecret" not in json.dumps(shared) and "RateTable" not in json.dumps(shared), shared
assert shared["ptsProfile"] == "fast" and shared["axiomatic"] == "0.14.0"
assert shared["steps"][0]["arms"]["axiom-gradle"]["ms"] == 14, "a fallback costs the attempt and the full run"
assert shared["steps"][0]["arms"]["pts"]["missed"] == 1 and shared["steps"][1]["result"] == "does not compile"
pts.table(shared)
with tempfile.TemporaryDirectory() as tmp:
    log = Path(tmp) / "logs/s/select.log"
    log.parent.mkdir(parents=True)
    log.write_text(f"""  -> RUN {SECRET}#a  [TASK:app:test, M:{SECRET}#b (+4 more)]
  -> RUN {SECRET}#c(a, b)  [TASK:app:test]
  -> RUN {SECRET}#d  [{SECRET}]
  * TASK:app:test [INVALIDATED] — solely by TASK: 1, also matched other reasons: 1 (conservative: classes directory inventory changed ({SECRET}))
      - CLASSES_DIR_INVENTORY app/build (-1 removed: {SECRET})
      - RATETABLE x
""")
    why = pts.causes(tmp, "s")
    assert why == {"reasons": {"TASK": 2, "M": 1, "OTHER": 1}, "tasksInvalidated": 1, "tasksNarrowed": 0, "onlyByTask": 1,
                   "taskChanges": {"CLASSES_DIR_INVENTORY": 1}}, why
    pts.check(why)
java = (Path(__file__).parent.parent / "jvm/axiom-agent/src/main/java/dev/axiom/hash/TaskEnvironmentAnalysis.java").read_text()
assert set(pts.re.findall(r"ChangeCategory\.([A-Z_]+)", java)) <= set(pts.CATEGORIES), "a category that pts.py does not know"
for bad in ({"kind": SECRET}, {SECRET: 1}, {"why": {"RateTable": 1, "Rate_Table": 1}}, {"axiomatic": SECRET}, {"steps": [{"x": [SECRET]}]}):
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
    assert [c.get("revert", c["kind"]) for c in json.loads((Path(tmp) / "plan.json").read_text())["changes"]] == ["control", fix]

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
