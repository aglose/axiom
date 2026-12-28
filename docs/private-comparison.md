# Compare Axiom and Develocity PTS on a private build

The project and raw results can stay on the benchmark machine. The [summary tool](../scripts/bench/private_comparison.py) uses the Python standard library. It reads a local CSV and writes aggregate JSON to standard output. It does not contact Develocity, run tests or require an APK. Only the person with access to the project checks the test identities.

For unit tests, [scripts/audit/PTS.md](../scripts/audit/PTS.md) automates most of this and writes a file of numbers that names nothing in the project.

## Before collecting numbers

1. Use a project with PTS already configured and a representative history. Record the PTS plugin version, profile, history depth, test distribution and compute budget. Confirm selection was active. Mark unsupported runs and silent fallbacks invalid for a head-to-head comparison.
2. Pin Axiom, its Gradle scripts and the CLI to the same release. Capture a fresh parent baseline with the full test inventory. Record capture and maintenance cost separately. For each change use only evidence available before that change.
3. Pick the changes in advance. Include local code, shared APIs, resources, dependencies and new tests. Include known failing changes or controlled breakages. First try five pairs to catch setup problems, then aim for at least 30 representative changes and eventually 100. Separate deliberate faults from real changes. Do not tune on the final evaluation set.
4. Prepare independent copies of the same parent outputs for each arm. Match hardware, JDK, Gradle, worker budget, task scope, cache contents and network policy. Separate cold and warm runs. Prevent one arm from warming another arm's cache. Alternate execution order. Keep unrelated workloads off the runner.
5. Run unfiltered Gradle, PTS and Axiom with Gradle filtering on the same JVM tasks. Optionally run Axiom's standalone runner as a fourth arm. Keep full Gradle authoritative. Include checkout-ready preparation, compilation, selection, execution and reporting in wall time. Compare PR checks separately from completion of all remaining tests. Track total executor time, memory and baseline refreshes separately.
6. Compare against the full run by task and invocation ID on the private machine. Preserve the first failure when an isolated retry passes. Treat a missed failure as a miss even if a different failure made the job red. Investigate flakes, missing tests and infrastructure failures. Never use a missing result as evidence of a pass.

## Record and summarize

Use the source checkout of this release. Keep measurements outside version control.

```sh
python3 scripts/bench/private_comparison.py --template > /tmp/paired.csv
# Fill the file locally, then run
python3 scripts/bench/private_comparison.py /tmp/paired.csv
```

Each row represents one arm of a matched change and repetition. Assign a new positive integer to each pair. Do not put commit hashes, package names, test IDs, URLs, logs, tokens or project names in this file.

| Column | Meaning |
|---|---|
| pair | Anonymous integer shared by the arms of one comparison |
| cache | `warm` or `cold`. Document the cache and daemon policy separately |
| arm | `full`, `pts`, `axiom-gradle`, optionally `axiom-run` on every pair in this cache state |
| wall_ms | Positive whole milliseconds from job start through the result, including compilation |
| tests | Count of unique executed tests, including failures, excluding retries |
| failed | Count of unique failed tests, including first-attempt failures |
| missed | Full-run failed IDs absent from this arm's failed IDs. Compare sets locally |
| first_failure_ms | Elapsed milliseconds to first failure. Leave blank if unavailable or green |
| valid | 1 for a valid measurement, 0 for an incomplete, unsupported or otherwise invalid run. A test failure alone is valid |

The summary separates cache states and excludes entire invalid pairs from timings. Keep the invalid counts. Exit 2 signals missing or malformed data, invalid runs or discrepancies. A speed ratio above one favors Axiom. The tool takes the median of individual PTS times divided by matched Axiom times. The p95 is nearest-rank. Interpret time to first failure only for the same failing cases. The tool cannot verify that the supplied counts are truthful or that two suites match.

If only aggregate measurements can be shared, provide the sample count, valid and invalid counts, median and p95 end-to-end times, missed failures and first-failure timings per tool and cache state. A ratio of two medians is a different statistic from a median of paired ratios. Label it separately.

## Decision

The proposed target is a median paired ratio of at least 2 on warm JVM checks with no p95 regression. Report every fallback. Any confirmed missed regression, hidden initial failure or unexplained loss of coverage blocks adoption. If the project has no failing cases, report reliability as untested. Run a separate controlled failure campaign.

For Android device tests, compare waiting for all APKs with [starting APKSim suites as they become ready](android-pipeline.md). Hold the complete suite, APKs and worker budget constant. Measure the time to the first completed suite, the first real failure, the last suite, build completion and peak memory. Compare discoveries and results with an emulator. Keep these figures separate from the JVM PTS comparison.
