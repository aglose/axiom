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


def step(full, again=None, selected=("a.RateTest#rounds",), axiom=None, fallback=None):
    """One step in which everything that starts a process is replaced by its result."""
    with tempfile.TemporaryDirectory() as work:
        it = audit.Audit.__new__(audit.Audit)
        it.config, it.gradle, it.work, it.steps, it.about = {"compile": []}, [], Path(work), [], {}
        it.args = types.SimpleNamespace(arms=["full", "axiom-run"])
        it.base = {"revision": "0" * 40, "failing": {OLD}, "tests": dict.fromkeys([ROUNDS, CUT, OLD], ["SUCCESS"])}
        it.run = lambda name, cmd, **env: (0, 1)
        it.select = lambda: {"ms": 1, "fallback": fallback, "ids": list(selected), "always": [], "tasks": {":app:test"}}
        it.arm = lambda name, selection: ({"exit": 1, "ms": 1, "tests": full} if name == "full" else
                                          None if fallback else {"exit": 1, "ms": 1, "tests": axiom or {}})
        it.full = lambda name="full", tasks=None: {"tests": again if again is not None else full}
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
print("audit tests passed")
