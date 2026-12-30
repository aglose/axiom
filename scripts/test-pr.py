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

for leak in ({"kind": SECRET}, {SECRET: 1}, {"problems": [SECRET]}, {"topAtoms": [{"atom": SECRET, "tests": 1}]}, {"gradle": "8.1 " + SECRET}, {"ms": 1.5}, {"arm": SECRET}):
    try:
        pr.check(leak)
    except ValueError as error:
        assert SECRET not in str(error)
    else:
        raise AssertionError(f"shared: {leak}")
print("pr tests passed")
