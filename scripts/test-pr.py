#!/usr/bin/env python3
"""What pr.py shares must hold no name of the project, and its counts must be right."""
import json, sys, tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent / "audit"))
import pr

SECRET = "com.secret.RateTable"
log = [f"  -> RUN {SECRET}Test#a(int, int)  [H:com/secret/RateTable, M:com/secret/RateTable#rate(ILjava/util/List;)V (+4 more)]",
       f"  -> RUN {SECRET}Test#b  [H:com/secret/RateTable]", f"  -> RUN {SECRET}Test#c  [UNSEALED, TASK::secret:test]",
       f"  -> RUN {SECRET}Test#d  [FILE:secret, with comma.txt, UNSEALED]", f"  -> RUN {SECRET}Test#e  [{SECRET}]", "  -> RUN broken", SECRET]
result = pr.atoms(log)
assert result["atomKinds"] == {"class-shape": 2, "method": 1, "task": 1, "file": 1}, result
assert result["topAtoms"][0] == {"atom": "class-shape", "tests": 2}, result
pr.check(result)

run = lambda *ids: {"tests": {(":secret:test", SECRET, i): ["SUCCESS"] for i in ids}, "times": {(":secret:test", SECRET, i): 10 for i in ids}}
skipped = run("a", "b")
skipped["tests"][":secret:test", SECRET, "b"] = ["SKIPPED"]
agreement = pr.overlap(run("a", "b", "c", "d"), run("a", "c"), skipped)
assert agreement == {"both": 1, "onlyPts": 0, "onlyAxiom": 1, "neither": 2, "bothWorkMs": 10, "onlyPtsWorkMs": 0, "onlyAxiomWorkMs": 10}, agreement
pr.check(agreement)

with tempfile.TemporaryDirectory() as tmp:
    tasks = Path(tmp) / "tasks.tsv"
    tasks.write_text(":secret:compileJava\t1100\t1500\n:axiomSelect\t1500\t1700\n:secret:test\t1700\t2000\n:other:test\t1700\t1701\n")
    times = pr.timeline({**run("a"), "began": 1000, "spans": [(750, 760), (800, 900)]}, tasks, {":secret:test", ":other:test"})
assert times == {"firstTaskMs": 100, "lastOtherTaskMs": 500, "selectStartMs": 500, "selectEndMs": 700, "firstTestMs": 750, "lastTestMs": 900,
                 "otherTasksMs": 400, "testTasksMs": 301, "slowestTestTasks": [300], "testTasks": 1}, times
pr.check(times)

for code, text, expected in (
        (1, f"warning: 403 {SECRET}\n* What went wrong:\nSDK location not found. Define a valid SDK location with an ANDROID_HOME", ["android-sdk-not-found"]),
        (1, f"* What went wrong:\nCannot locate tasks that match ':{SECRET}:test'", ["task-not-found"]),
        (1, f"* What went wrong:\nCould not resolve {SECRET}:1\n > Received status code 401 from server", ["access-denied", "dependency-not-found"]),
        (124, SECRET, ["timeout"]), (1, SECRET, ["unknown"]), (0, "BUILD SUCCESSFUL", ["no-tests-ran"])):
    assert pr.causes_of(code, text) == expected, (text, pr.causes_of(code, text))
    pr.check({"stopped": {"step": "first-build", "exit": code, "ms": 5, "causes": pr.causes_of(code, text)}})

with tempfile.TemporaryDirectory() as tmp:
    assert pr.android_sdk(tmp) is None
    sdk = Path(tmp) / "my sdk"
    (Path(tmp) / "local.properties").write_text(f"# sdk.dir=/no\nsdk.dir={str(sdk).replace(' ', chr(92) + ' ')}\n")
    assert pr.android_sdk(tmp) is None  # a directory that is gone would only hide the real cause
    sdk.mkdir()
    assert pr.android_sdk(tmp) == str(sdk)

for leak in ({"causes": [SECRET]}, {"step": SECRET}, {"kind": SECRET}, {SECRET: 1}, {"problems": [SECRET]}, {"topAtoms": [{"atom": SECRET, "tests": 1}]}, {"gradle": "8.1 " + SECRET}, {"ms": 1.5}, {"arm": SECRET}):
    try:
        pr.check(leak)
    except ValueError as error:
        assert SECRET not in str(error)
    else:
        raise AssertionError(f"shared: {leak}")
print("pr tests passed")
