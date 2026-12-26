#!/usr/bin/env python3
"""Summarize locally paired JVM runs without exporting any project or test identifiers."""
import argparse
import csv
import json
import math
import statistics
import sys
from pathlib import Path

HEADER = "pair,cache,arm,wall_ms,tests,failed,missed,first_failure_ms,valid".split(",")
ARMS = ("full", "pts", "axiom-gradle", "axiom-run")


def number(value, minimum=0):
    if not value.isascii() or not value.isdecimal() or int(value) < minimum:
        raise ValueError
    return int(value)


def parse(stream):
    reader = csv.reader(stream)
    if next(reader, None) != HEADER:
        raise ValueError("Use the exact CSV header shown by --template")
    groups = {}
    for line, row in enumerate(reader, 2):
        try:
            pair, cache, arm, wall, tests, failed, missed, first, valid = row
            if arm not in ARMS or cache not in ("warm", "cold") or valid not in ("0", "1"):
                raise ValueError
            batch = groups.setdefault((cache, number(pair, 1)), {})
            if arm in batch:
                raise ValueError
            wall, tests, failed, missed = number(wall, 1), number(tests), number(failed), number(missed)
            if failed > tests or (arm == "full" and (missed or (not tests and valid == "1"))):
                raise ValueError
            first = number(first) if first else None
            if first is not None and (first > wall or not failed):
                raise ValueError
            batch[arm] = dict(ms=wall, tests=tests, failed=failed, missed=missed, first=first, valid=valid == "1")
        except ValueError:
            # Do not echo potentially identifying input into CI logs.
            raise ValueError(f"Invalid or duplicate row at line {line}") from None
    if not groups:
        raise ValueError("No paired measurements")
    return groups


def summarize(groups):
    result = {}
    for cache in sorted({key[0] for key in groups}):
        pairs = [values for (state, _), values in groups.items() if state == cache]
        names = ARMS if any("axiom-run" in pair for pair in pairs) else ARMS[:3]
        if any(set(pair) != set(names) for pair in pairs):
            raise ValueError("Missing arm. Include unsuccessful runs with valid=0.")
        valid = []
        for pair in pairs:
            if not all(r["valid"] for r in pair.values()):
                continue
            reference = pair["full"]["failed"]
            if any(r["missed"] > reference or r["failed"] < reference - r["missed"] for r in pair.values()):
                raise ValueError("Failure counts disagree with the full reference")
            valid.append(pair)
        summary = {"pairs": len(pairs), "invalid_pairs": len(pairs) - len(valid), "arms": {}}
        for name in names:
            measured = [p[name] for p in valid]
            times = sorted(r["ms"] for r in measured)
            failures = [r["first"] for r in measured if r["first"] is not None]
            data = {"invalid_runs": sum(not p[name]["valid"] for p in pairs),
                    "missed": sum(r["missed"] for r in measured),
                    "extra_failures": sum(p[name]["failed"] + p[name]["missed"] - p["full"]["failed"] for p in valid)}
            if times:
                data.update(median_ms=statistics.median(times), p95_ms=times[math.ceil(.95 * len(times)) - 1],
                            median_tests=statistics.median(r["tests"] for r in measured),
                            first_failure_samples=len(failures),
                            median_first_failure_ms=statistics.median(failures) if failures else None)
                if name.startswith("axiom"):
                    ratios = [p["pts"]["ms"] / p[name]["ms"] for p in valid]
                    data["median_paired_pts_over_axiom"] = round(statistics.median(ratios), 3)
                    data["faster_than_pts"] = sum(r > 1 for r in ratios)
            summary["arms"][name] = data
        result[cache] = summary
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path, nargs="?")
    parser.add_argument("--template", action="store_true")
    args = parser.parse_args()
    if args.template:
        print(",".join(HEADER))
        return 0
    if not args.file:
        parser.error("supply a CSV file or --template")
    try:
        with args.file.open(newline="", encoding="utf-8-sig") as f:
            report = summarize(parse(f))
    except (OSError, UnicodeError, csv.Error):
        parser.error("Could not read the input CSV")
    except ValueError as error:
        parser.error(str(error))
    print(json.dumps(report, indent=2))
    # A complete report can still be unsafe to use as evidence of a speed win.
    return 2 if any(r["missed"] or r["extra_failures"] or r["invalid_runs"]
                    for s in report.values() for r in s["arms"].values()) else 0


if __name__ == "__main__":
    sys.exit(main())
