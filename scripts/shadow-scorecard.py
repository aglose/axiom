#!/usr/bin/env python3
"""shadow-scorecard.py [--prs 100] [--explained FILE] DIR...

Adds up the shadow runs of many pull requests and says per suite whether the pilot gate is met.
DIR holds one folder per run, at any depth, named <suite>-<PR number> (or axiom-shadow-<suite>-<PR number>):
  verify.json   what `mode: shadow` or `axiomatic verify --report-out` wrote
  phases.tsv    optional, from `axiomatic phase`: the phase `full` is the unfiltered Gradle run. compile, stage1,
                select, run*, and full-suite (a pull request job that fell back) are Axiomatic's
--explained has lines of <suite> TAB <test> TAB <reason> for missed failures that were looked into.
Exits 0 if every suite meets the gate, else 1.
"""
import argparse, json, math, re, statistics, sys
from pathlib import Path

AXIOM_PHASE = re.compile(r"compile|stage1|select|run(-\w+)?|full-suite")


def phases(path):
    """Milliseconds of the unfiltered run and of Axiomatic's steps (None if not measured), and whether Axiomatic fell back."""
    full, axiom = [], {}
    for line in path.read_text().splitlines() if path.is_file() else []:
        row = dict(field.split("=", 1) for field in line.split("\t") if "=" in field)
        if row.get("phase") == "full":
            full.append(int(row["wallMs"]))
        elif AXIOM_PHASE.fullmatch(row.get("phase", "")):
            axiom[row["phase"]] = axiom.get(row["phase"], 0) + int(row["wallMs"])
    # Compiling alone is no Axiomatic run
    ran = "select" in axiom or "full-suite" in axiom
    return sum(full) if full else None, sum(axiom.values()) if ran else None, "full-suite" in axiom


def read(folder):
    try:
        report = json.loads((folder / "verify.json").read_text())
        if report.get("axiomVerifyReport") != 1:
            raise ValueError("not a verify report")
    except (OSError, ValueError):
        report = {"result": "no report"}  # The job was stopped, or verify refused the results
    full, axiom, fell_back = phases(folder / "phases.tsv")
    return {**report, "full": full, "axiom": axiom, "fallback": fell_back or report["result"] in ("missing-golden", "old-baseline")}


def p95(values):
    return sorted(values)[math.ceil(0.95 * len(values)) - 1]


def seconds(ms):
    return f"{ms / 1000:.1f} s"


def score(runs, explained, wanted):
    """Lines to print, and the conditions of the gate that are not met."""
    def tests(key, r):
        return set(r.get(key, []))
    verified = {r["pr"] for r in runs if r["result"] in ("verified", "missed")}
    real = [(r["pr"], t) for r in runs for t in tests("newFailures", r) - tests("flaky", r)]
    missed = [(r["pr"], t) for r in runs for t in sorted(tests("missedFailures", r) - tests("flaky", r))]
    open_misses = [(pr, t) for pr, t in missed if t not in explained]
    flaky = sum(len(tests("flaky", r)) for r in runs)
    missing = sum(r.get("missingResults", 0) + r.get("unreadableResults", 0) for r in runs)
    incomplete = [r for r in runs if r["result"] not in ("verified", "missed") and not r["fallback"]]
    timed = [r for r in runs if r["full"] is not None and r["axiom"] is not None]
    lines = [f"PRs {len({r['pr'] for r in runs})} ({len(runs)} runs, {len(verified)} PRs with a complete comparison)",
             f"new failures {len(real)} in {len({pr for pr, _ in real})} PRs",
             f"missed failures {len(missed)} ({len(missed) - len(open_misses)} explained)",
             f"missing results {missing}, runs without a complete comparison {len(incomplete)}",
             f"fallbacks {sum(r['fallback'] for r in runs)}, tests that passed on a retry {flaky}"]
    lines += [f"  MISSED in PR {pr}: {t}" + ("" if t not in explained else f" (explained: {explained[t]})") for pr, t in missed]
    unmet = []
    if len(verified) < wanted:
        unmet.append(f"{len(verified)} of {wanted} PRs compared")
    if open_misses:
        unmet.append(f"{len(open_misses)} missed failure(s) without an explanation")
    if not real:
        unmet.append("no real failure yet, so nothing shows that Axiomatic would find one")
    if missing or incomplete:
        unmet.append("some results are missing")
    if timed:
        full, axiom = [r["full"] for r in timed], [r["axiom"] for r in timed]
        medians = statistics.median(full), statistics.median(axiom)
        lines.append(f"time of {len(timed)} runs: full median {seconds(medians[0])}, p95 {seconds(p95(full))}; "
                     f"Axiomatic median {seconds(medians[1])}, p95 {seconds(p95(axiom))}")
        if medians[1] >= medians[0]:
            unmet.append("the median time is not lower")
        if p95(axiom) > p95(full):
            unmet.append("the p95 time is worse")
    if len({r["pr"] for r in timed}) < wanted:
        unmet.append(f"both times are known for {len({r['pr'] for r in timed})} of {wanted} PRs")
    return lines, unmet


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("dirs", nargs="+", type=Path)
    parser.add_argument("--prs", type=int, default=100)
    parser.add_argument("--explained", type=Path)
    args = parser.parse_args()
    suites = {}
    for folder in sorted({f.parent for d in args.dirs for name in ("verify.json", "phases.tsv") for f in d.rglob(name)}):
        name = re.fullmatch(r"(?:axiom-shadow-)?(.+)-(\d+)", folder.name)
        if not name:
            sys.exit(f"{folder}: name the folder <suite>-<PR number>")
        suites.setdefault(name[1], []).append({**read(folder), "pr": int(name[2])})
    if not suites:
        sys.exit("No verify.json or phases.tsv found")
    explained = {}
    for line in args.explained.read_text().splitlines() if args.explained else []:
        suite, test, reason = line.split("\t")
        explained.setdefault(suite, {})[test] = reason
    met = True
    for suite, runs in sorted(suites.items()):
        lines, unmet = score(runs, explained.get(suite, {}), args.prs)
        print(f"{suite}\n  " + "\n  ".join(lines))
        print("  Pilot gate: " + ("NOT met: " + "; ".join(unmet) if unmet else "met"))
        met = met and not unmet
    print("The gate also asks for things this data cannot show: that the PRs are consecutive, that seeded failures were "
          "found, and that a full run still works when you turn Axiomatic off.")
    return 0 if met else 1


if __name__ == "__main__":
    sys.exit(main())
