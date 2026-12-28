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
for bad in ({"kind": SECRET}, {"axiomatic": SECRET}, {"steps": [{"x": [SECRET]}]}):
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
    assert [c["revert"] for c in json.loads((Path(tmp) / "plan.json").read_text())["changes"]] == [fix]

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
