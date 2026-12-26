#!/usr/bin/env python3
"""Schedule a completed Axiomatic selection across a trusted CI matrix."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import tempfile
import time


def require(condition, message):
    if not condition:
        raise ValueError(message)


def publish(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, mode='w', delete=False) as f:
        json.dump(value, f, sort_keys=True)
    os.replace(f.name, path)


def schedule(history, machines, startup, transfer, retry, straggler):
    """Keep classes together. Compare predicted critical paths, including remote costs."""
    require(machines > 0 and all(math.isfinite(v) and v >= 0 for v in
            [startup, transfer, retry, straggler]), "invalid machine count or overhead")
    groups = {}
    for test, duration in history.items():
        require(duration > 0 and test and not any(c in test for c in '\r\n\t'), "bad history row")
        match = re.search(r'\[class:([^]]+)\]', test)
        group = match[1] if match else test.partition('#')[0]
        groups.setdefault(group, []).append(test)
    ranked = sorted(((sum(history[t] for t in tests) / 1e6, tests)
                     for tests in groups.values()), reverse=True)
    best = [list(history)]
    cost = startup + sum(d for d, _ in ranked) * (1 + retry)
    for n in range(2, min(machines, len(groups)) + 1):
        loads = [0.0] * n
        shards = [[] for _ in loads]
        for duration, tests in ranked:
            i = min(range(n), key=loads.__getitem__)
            loads[i] += duration
            shards[i].extend(tests)
        predicted = startup + transfer + max(loads) * (1 + retry + straggler)
        if predicted < cost:
            cost, best = predicted, shards
    return best, cost


def selection(args):
    selected = args.selected.read_text().splitlines()
    require(len(set(selected)) == len(selected) and all(selected), "invalid selected ids")
    return set(selected)


def plan(args):
    history = {}
    for line in args.history.read_text().splitlines():
        key, value = line.split('\t')
        require(key not in history, "duplicate test")
        history[key] = int(value)
    require(set(history) == selection(args), "history does not cover the selection")
    known = [value for value in history.values() if value > 0]
    estimate = int(statistics.median(known)) if known else 1000
    shards, seconds = schedule({k: v if v > 0 else estimate for k, v in history.items()},
                               args.machines, args.startup, args.transfer, args.retry, args.straggler)
    publish(args.plan, dict(version=1, run=args.run_id, revision=args.revision, shards=shards))
    print(json.dumps(dict(matrix=list(range(len(shards))), seconds=round(seconds, 3))))


def checked(args):
    raw = args.plan.read_bytes()
    data = json.loads(raw)
    require(data['version'] == 1 and data['run'] == args.run_id and data['revision'] == args.revision,
            "stale plan")
    shards = data['shards']
    ids = [test for shard in shards for test in shard]
    require(shards and len(set(ids)) == len(ids), "invalid partition")
    return shards, hashlib.sha256(raw).hexdigest()


def run(args):
    shards, digest = checked(args)
    require(0 <= args.index < len(shards), "unknown shard")
    tests = shards[args.index]
    path = args.results / f'{args.index}.json'
    path.unlink(missing_ok=True)
    start = time.monotonic()
    with tempfile.TemporaryDirectory() as folder:
        request, report = Path(folder) / 'ids', Path(folder) / 'results.tsv'
        request.write_text(''.join(t + '\n' for t in tests))
        if tests:
            subprocess.run([args.axiom, 'run', '--manifest', args.manifest, '--tests', '@' + str(request),
                            '--build-status', args.build_status, '--strict-reconcile', '--reconcile-out',
                            report, '--isolated-retries', '0'], check=True)
            header, *rows = report.read_text().splitlines()
            require(header == 'id\toutcome\ttasks\tinvocations\tdetail' and len(rows) == len(tests),
                    "incomplete reconciliation")
            for test, row in zip(tests, rows):
                name, outcome, tasks, invocations, _ = row.split('\t')
                require(name == test.replace('\\', '\\\\') and outcome == 'passed'
                        and int(tasks) > 0 and int(invocations) > 0, "unproven result for " + test)
    publish(path, dict(plan=digest, index=args.index, tests=tests, elapsed=time.monotonic() - start))


def join(args):
    args.success.unlink(missing_ok=True)
    shards, digest = checked(args)
    require({t for shard in shards for t in shard} == selection(args), "plan differs from selection")
    require(set(args.results.glob("*.json")) == {args.results / f"{i}.json" for i in range(len(shards))},
            "missing or unexpected shards")
    elapsed = []
    for i, tests in enumerate(shards):
        row = json.loads((args.results / f'{i}.json').read_text())
        require(row['plan'] == digest and row['index'] == i and row['tests'] == tests,
                "wrong plan, incomplete or swapped shard")
        elapsed.append(row['elapsed'])
    publish(args.success, dict(plan=digest, run=args.run_id, tests=sum(map(len, shards)), elapsed=elapsed))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    for function in (plan, run, join):
        sub = commands.add_parser(function.__name__)
        sub.set_defaults(action=function)
        sub.add_argument('--plan', type=Path, required=True)
        sub.add_argument('--run-id', required=True)
        sub.add_argument('--revision', required=True)
        if function is not run:
            sub.add_argument('--selected', type=Path, required=True)
        if function is plan:
            sub.add_argument('--history', type=Path, required=True)
            sub.add_argument('--machines', type=int, required=True)
            for key, default in [('startup', 3), ('transfer', 10), ('retry', .05), ('straggler', .2)]:
                sub.add_argument('--' + key, type=float, default=default)
        else:
            sub.add_argument('--results', type=Path, required=True)
            if function is run:
                sub.add_argument('--index', type=int, required=True)
                sub.add_argument('--manifest', type=Path, required=True)
                sub.add_argument('--build-status', type=Path, required=True)
                sub.add_argument('--axiom', default=shutil.which('axiomatic') or 'axiom')
            else:
                sub.add_argument('--success', type=Path, required=True)
    args = parser.parse_args()
    try:
        args.action(args)
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as error:
        parser.error(str(error))
