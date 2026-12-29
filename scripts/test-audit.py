#!/usr/bin/env python3
"""The audit has to see a missed failure: names are matched as Axiom writes them, and no doubt becomes a pass."""
import importlib.util, tempfile, types
from pathlib import Path

spec = importlib.util.spec_from_file_location("audit", Path(__file__).parent / "audit/audit.py")
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)

chosen = audit.Selection(["a.RateTest#rounds", "[engine:junit-jupiter]/[class:a.PriceTest]/[nested-class:Sale]/[method:cut(int)]",
                          "[engine:archunit]/[class:a.RulesTest]/[field:layers]"])
assert chosen.covers("a.RateTest", "rounds()") and chosen.covers("a.RateTest", "rounds(int)[2]")
assert chosen.covers("a.PriceTest$Sale", "cut(int)") and chosen.covers("a.RulesTest", "layers")
assert chosen.covers("a.RateTest", "initializationError"), "a failure of the whole class"
assert not chosen.covers("a.RateTest", "roundsUp()") and not chosen.covers("a.PriceTest", "cut(int)")
assert not chosen.covers("a.OtherTest", "initializationError")

ROUNDS, CUT, OLD = ((":app:test", "a.RateTest", "rounds()"), (":app:test", "a.PriceTest", "cut()"), (":app:test", "a.OldTest", "old()"))


def step(full, again=None, selected=("a.RateTest#rounds",), axiom=None, fallback=None, arms=None, rerun_exit=0):
    """One step in which everything that starts a process is replaced by its result."""
    with tempfile.TemporaryDirectory() as work:
        it = audit.Audit.__new__(audit.Audit)
        it.config, it.gradle, it.work, it.steps, it.about = {"compile": []}, [], Path(work), [], {}
        arms = arms if arms is not None else {"axiom-run": axiom or {}}
        it.args = types.SimpleNamespace(arms=["full", *arms])
        it.base = {"revision": "0" * 40, "failing": {OLD}, "tests": dict.fromkeys([ROUNDS, CUT, OLD], ["SUCCESS"])}
        it.run = lambda name, cmd, **env: (0, 1)
        it.select = lambda: {"ms": 1, "fallback": fallback, "ids": list(selected), "always": [], "tasks": {":app:test"}}
        it.arm = lambda name, selection: ({"exit": int(bool(audit.failing(full))), "ms": 1, "tests": full} if name == "full" else
                                          None if fallback and name in ("axiom-run", "axiom-gradle") else
                                          {"exit": int(bool(audit.failing(arms[name]))), "ms": 1, "tests": arms[name]})
        it.full = lambda name="full", tasks=None: {"exit": rerun_exit, "tests": again if again is not None else full}
        it.step("change", "source", "")
        return it.steps[0]


failed = {ROUNDS: ["SUCCESS"], CUT: ["FAILURE"], OLD: ["FAILURE"]}
missed = step(failed)
assert missed["result"] == "missed" and missed["missed"] == [":app:test a.PriceTest#cut()"], missed
assert missed["baselineFailures"] == [":app:test a.OldTest#old()"]
flaky = step(failed, again={CUT: ["SUCCESS"]})
assert not flaky["missed"] and flaky["flakyUnselected"] == [":app:test a.PriceTest#cut()"]
assert not step(failed, fallback="old baseline")["missed"], "everything runs after a fallback"

failed = {ROUNDS: ["FAILURE"], CUT: ["SUCCESS"]}
caught = step(failed, axiom={("", "a.RateTest", "rounds"): ["FAILED"]})
assert caught["result"] == "failures caught" and not caught["passedUnderAxiom"] and not caught["arms"]["axiom-run"]["missed"], caught
assert step(failed, axiom={("", "a.RateTest", "rounds"): ["PASSED"]})["passedUnderAxiom"] == [":app:test a.RateTest#rounds()"]
other = step({ROUNDS: ["SUCCESS"]}, axiom={("", "a.RateTest", "rounds"): ["FAILED"]})
assert other["failedOnlyUnderAxiom"] == ["a.RateTest#rounds"]
# Each Gradle build must actually see the failure, even when the separate selection is correct.
other_task = (":lib:test", *ROUNDS[1:])
for actual in ({}, {ROUNDS: ["SKIPPED"]}, {ROUNDS: ["SUCCESS"]}, {other_task: ["FAILURE"]},
               {(":app:test", "a.RateTest", "rounds(int)[1]"): ["FAILURE"]}):
    result = step(failed, arms={"axiom-gradle": failed, "axiom-single": actual})
    assert result["result"] == "missed", result
    assert result["missedFailures"] == result["arms"]["axiom-single"]["missed"] == [":app:test a.RateTest#rounds()"]
    assert not result["arms"]["axiom-gradle"]["missed"] and not result["missed"]
    assert bool(result["passedUnderAxiom"]) == (actual == {ROUNDS: ["SUCCESS"]})
assert step(failed, arms={"axiom-single": {}, "axiom-gradle": {}}, again={})["missedFailures"] == [":app:test a.RateTest#rounds()"]
assert step(failed, arms={"axiom-single": {}}, again={ROUNDS: ["SUCCESS"]})["flaky"]
assert step(failed, arms={"axiom-single": {}}, again={ROUNDS: ["SUCCESS"]}, rerun_exit=124)["missedFailures"]
assert step(failed, arms={"axiom-single": {}}, fallback="export failed")["missedFailures"]
assert step(failed, arms={"axiom-single": failed, "pts": {}})["result"] == "failures caught"
assert step({}, arms={"axiom-single": {}})["result"] == "inconclusive"
assert audit.work_ms({"times": {ROUNDS: 5, other_task: 7}}, {ROUNDS: ["SUCCESS"]}) == 5
assert step({ROUNDS: ["SUCCESS"]}, selected=(), arms={"axiom-single": {}})["result"] == "no new failure"

# A failed native command must not be credited with the preceding run's failures.
with tempfile.TemporaryDirectory() as work:
    it = audit.Audit.__new__(audit.Audit)
    it.work, it.args, it.axiom, it.step_id = Path(work), types.SimpleNamespace(run_args=""), "axiomatic", "sample"
    logs = it.work / "logs" / it.step_id
    logs.mkdir(parents=True)
    (logs / "outcome.tsv").write_text("id\toutcome\na.RateTest#rounds\tfailed\n")
    it.run = lambda *args: (1, 1)
    assert not it.arm("axiom-run", {"ids": ["a.RateTest#rounds"], "fallback": None, "ms": 1})["tests"]

    def native(row):
        def run(name, command):
            path = Path(command[command.index("--reconcile-out") + 1])
            path.write_text("id\toutcome\ttasks\tinvocations\tdetail\n" + row + "\n")
            return 1, 1
        it.run = run
        return it.arm("axiom-run", {"ids": ["a.RateTest#rounds"], "fallback": None, "ms": 1})

    for suffix in ("1\t0\tits worker died: exit 137", "1\t0\t", "2\t1\tdid not run: JVM startup failed; ran in 2 test tasks"):
        crash = native("a.RateTest#rounds\tfailed\t" + suffix)
        assert not crash["tests"] and crash["incomplete"]
        result = step(failed, axiom=crash["tests"])
        assert result["result"] == "missed" and result["arms"]["axiom-run"]["ran"] == 0
    covered = native("a.RateTest#removed\tcovered_by_class\t1\t0\tthe other methods ran")
    assert not covered["incomplete"] and not covered["tests"]
    actual = native("a.RateTest#rounds\tfailed\t2\t2\tran in 2 test tasks")
    assert step(failed, axiom=actual["tests"])["result"] == "failures caught"

for outcomes in (["SUCCESS", "FAILURE"], ["FAILURE", "SUCCESS", "FAILURE"]):
    assert step({ROUNDS: outcomes}, arms={"axiom-single": {}})["result"] == "missed"
assert step({ROUNDS: ["FAILURE", "SUCCESS"]}, arms={"axiom-single": {}})["flaky"]
with tempfile.TemporaryDirectory() as work:
    it = audit.Audit.__new__(audit.Audit)
    it.work, it.step_id, it.base, it.axiom = Path(work), "sample", {"error": None}, "axiomatic"
    it.gradle = it.tasks = it.export_tasks = it.export_excludes = it.target = []
    it.init = lambda name: []
    it.log_line = lambda *_: "timed out"
    it.reused = lambda *_: False
    for command in ("export", "select"):
        it.steps = [{"kind": "source"}]
        it.run = lambda name, cmd: (124 if name == command else 0, 1)
        selection = it.select()
        assert selection["fallback"] and selection["incomplete"]
print("audit tests passed")
