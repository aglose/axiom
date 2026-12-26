#!/usr/bin/env python3
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("shadow-scorecard.py")


class ScorecardTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def run_of(self, pr, full=100_000, axiom=20_000, suite="host", last="run", run="1", **report):
        folder = self.root / run / f"axiom-shadow-{suite}-{pr}"
        folder.mkdir(parents=True)
        (folder / "verify.json").write_text(json.dumps({"axiomVerifyReport": 1, "result": "verified", "missingResults": 0,
                                                        "newFailures": [], "missedFailures": [], "flaky": [], **report}))
        rows = [("full", full), ("compile", 1000), ("select", 1000), (last, axiom - 2000)]
        (folder / "phases.tsv").write_text("#axiom-phases 1\n" + "".join(f"phase={n}\tstart=1\twallMs={ms}\texit=0\n" for n, ms in rows))
        return folder

    def score(self, code, *said, args=()):
        proc = subprocess.run([sys.executable, SCRIPT, "--prs", "3", *args, self.root], text=True, capture_output=True)
        self.assertEqual(code, proc.returncode, proc.stdout + proc.stderr)
        for text in said:
            self.assertIn(text, proc.stdout)

    def good(self):
        self.run_of(1)
        self.run_of(2, newFailures=["RateTable#total"])
        self.run_of(3, axiom=30_000)

    def test_gate_met(self):
        self.good()
        self.run_of(2, run="2")  # A second push to the same PR
        self.score(0, "PRs 3 (4 runs, 3 PRs", "new failures 1 in 1 PRs", "missed failures 0", "Pilot gate: met",
                   "full median 100.0 s, p95 100.0 s; Axiomatic median 20.0 s, p95 30.0 s")

    def test_a_miss_needs_an_explanation(self):
        self.good()
        self.run_of(4, result="missed", newFailures=["PriceList#sum"], missedFailures=["PriceList#sum"])
        self.score(1, "MISSED in PR 4: PriceList#sum", "1 missed failure(s) without an explanation")
        notes = self.root / "explained.tsv"
        notes.write_text("host\tPriceList#sum\tthe runner had no network\n")
        self.score(0, "(1 explained)", args=["--explained", notes])

    def test_a_retry_that_passed_is_no_miss_and_no_failure(self):
        for pr in 1, 2, 3:
            self.run_of(pr, result="missed", newFailures=["RateTable#slow"], missedFailures=["RateTable#slow"], flaky=["RateTable#slow"])
        self.score(1, "passed on a retry 3", "NOT met: no real failure yet, so nothing shows that Axiomatic would find one\n")

    def test_missing_evidence(self):
        self.good()
        (self.run_of(4) / "verify.json").unlink()
        self.score(1, "runs without a complete comparison 1", "NOT met: some results are missing\n")

    def test_fallback_and_slow_tail(self):
        self.good()
        self.run_of(4, axiom=140_000, last="full-suite")
        self.score(1, "fallbacks 1", "NOT met: the p95 time is worse\n")

    def test_no_baseline_and_no_times(self):
        folder = self.run_of(1)
        (folder / "verify.json").write_text('{"axiomVerifyReport":1,"result":"missing-golden"}')
        (folder / "phases.tsv").unlink()
        self.score(1, "fallbacks 1", "0 of 3 PRs compared", "both times are known for 0 of 3 PRs")

    def test_suites_apart(self):
        self.good()
        self.run_of(1, suite="lib-unit")
        self.score(1, "host\n", "lib-unit\n  PRs 1 ")


if __name__ == "__main__":
    unittest.main()
