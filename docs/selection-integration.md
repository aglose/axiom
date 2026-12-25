# Selection, Gradle and CI integration

This development build changes the baseline formats. Use the CLI, both JARs and all init scripts from one build. The released v0.11.0 CLI cannot read these stores. The reusable promotion workflow remains pinned to an existing release until the next release updates its action commit and CLI version together.

## Rollout

1. Start with an independent full Gradle job. Export the exact suite with `-Daxiom.export.tasks=:app:test,:shared:integrationTest` during both capture and selection. Use a new witness directory each time. Keep the task expectations, Gradle results and any external JAR lists beside the JSONL files.
2. Capture a **new complete baseline** with the development agent. The CLI checks `capture_v` on snapshot and promotion. The independent `rec_v` field describes lookup coverage. Current formats are AXG V3, AXB2, AXD3 and attestation V2. Old caches require recapture. An empty APKSim seed uses `snapshot --allow-empty`.
3. Compare selection against full results with `verify`. Check task coverage separately against the intended suite. Unlisted tasks and opaque external dependencies still need unfiltered coverage. A task can set `systemProperty("axiom.alwaysRun", "true")` on its test JVM before capture to mark all its recorded tests for rerun.
4. Enable scoped preparation one validated suite at a time. The [CI guide](../website/pages/ci-and-merge-queue.md) covers exact-base restore, quarantine, force-full recovery, compiler state and trusted batch metadata. Keep an independent full nightly run. A replacement for a damaged immutable cache needs a fresh key.
5. Use `full-suite: true` and supply the complete unfiltered `test-tasks` list to roll back. A failed selected test still fails the job. Promotion publishes only a complete successful replacement. The APKSim CI exercise uses a protocol fixture and placeholder APKs.

## Cost and startup options

- `select --reasons-out costs.tsv` counts every selected ID once. Multiple task bindings appear together. The report orders groups by summed historical microseconds. New IDs can have zero history. Parallel Jupiter and cumulative capture describe the context of a rerun. Neither proves that a dependency was unnecessary. The file includes Gradle task names, but omits test IDs, lookup paths and JAR locations.
- `JAVA_TOOL_OPTIONS=-Daxiom.classCache=/trusted/local/path` enables per-class analysis reuse. Every invocation rechecks file contents, task order and discovery. Invalid entries are recomputed. Keep the directory private and outside the checkout. It can be deleted when idle to reclaim disk space. Its checksums detect corruption and provide no producer authentication.
- For a compiled tree containing **only ordinary class files**, pass `--native-index` to both `snapshot` and `select`, keep the text AXG outside that tree and omit manifest and target options. Rust uses the JVM's raw file hashes only for unchanged input. Different content or membership, symlinks, unsupported atoms, packed stores, build stamps, manifests and other unsupported flags delegate to the JVM. Keep build-status checks on CI.
- See [worker options](runner-workers.md) for XML, JDK preflight, single-use prewarming and JDK 25 AOT training. Keep prewarming, AOT, adaptive capture and persistent compiler reuse opt-in while measuring the intended workload.

## Distributing a selection

Run these steps in a trusted workflow with immutable artifacts and a fresh result directory per attempt. The job making the selection must succeed. Do not use earlier selection files after a failed command. Test IDs and durations are private CI data.

```bash
set -euo pipefail
axiom select --repo . --manifest classpaths.tsv --build-status status \
  --golden golden.axb --out selected --durations-out history.tsv
common=(--plan plan.json --revision "$GITHUB_SHA" --run-id "$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT")
python3 scripts/shard-tests.py plan "${common[@]}" --selected selected --history history.tsv \
  --machines 4 --startup 3 --transfer 10 --retry 0.05 --straggler 0.2
```

The planner prints a JSON array in `matrix` with the zero-based shard indices. It keeps methods of a class together, places the longest classes first and minimizes predicted wall time over available worker counts. Startup and total transfer overhead are seconds. Retry and straggler allowances are fractions of execution cost. Tune these with job measurements. For a single index run locally. Otherwise distribute the plan to that many jobs on the same revision. Recreate the same `common` array in each shell.

Each job needs freshly prepared classes, its own local manifest and a successful build stamp. Verify checkout identity before dispatch. Save the result file only on success.

```bash
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
python3 scripts/shard-tests.py run "${common[@]}" --index "$INDEX" \
  --manifest classpaths.tsv --build-status status --results results
```

Download the successful results into one directory and use the original plan and selection in a required join job. Schedule any publication only after a successful join in the same run. A missing, swapped, duplicate or unproven result must fail the job. Retry infrastructure failures with clean artifacts. This strict example requires passing invocations and disables isolated test retries. Use unfiltered Gradle for suites that intentionally skip tests. Shard outcomes alone cannot replace an instrumented promotion capture.

```bash
python3 scripts/shard-tests.py join "${common[@]}" --selected selected --results results --success complete.json
```

## What was exercised locally

| Roadmap items | Evidence | Remaining boundary |
| --- | --- | --- |
| 01–05, 15 | Gradle 8.14.2 TestKit builds, independent counts, nested and parameterized tests, dynamic cases, variant and composite task scope, filters, XML, HTML, listeners and JaCoCo. Real failing TestNG, Spock and Kotest fixtures were left out of the export with a warning and ran in full under the filter. | Check the actual Android variants and task graph before enabling a suite. |
| 06–10 | Failed instrumentation before and during tests, proxy annotation changes, external library proxy, directory and file changes, shared temporary input, old and truncated stores, deleted tests and wrong delta parents. | The recorder sees instrumented operations. Unobserved native and external effects still need independent tests. |
| 11–14, 18, 20 | Package and pin checks, two PR bases, artifact swaps and stale metadata, action fallback, exact parent misses, concurrent seeds, interrupted publication, corrupt cache recovery and a static site build. | Unsigned attestations require protected workflow provenance. A local file alone cannot establish trust. |
| 16–17, 32, 37 | Direct and daemon XML, CI parser, worker failure and isolation, JDK 17 and 21, JDK 25 AOT load and damage. | Older JDK rejection used a release-file fixture. Warm worker measurements are local. |
| 19, 30 | Report totals and private-path checks, two local shards with four real IDs, missing and swapped shards, local cost fallback. | No hosted multi-machine timing yet. |
| 33–36, 39 | One, four and history-directed classes per JVM, changed module versus full manifests and execution, encrypted configuration transfer between clean homes, Kotlin inline, ABI, KSP and toolchain edits, incremental and fresh inventory comparison. | Hosted upload and restore still need the two-job Gradle reuse workflow. Validate in the consumer before rollout. |
| 38, 40–41 | Same-size edits with restored timestamps, corrupt entries, deletions, task classpath comparisons, Rust/JVM ID and reason parity, status and manifest errors, indexed query profile. | The native path is limited to unchanged compiled trees. No BitSet optimization was warranted. |

## Performance observations

These smoke checks ran on macOS arm64 under variable load. The four-module sample used 311 tests from `scripts/bench/gen-fixture.py`. Values are medians of five paired runs against commit `3e55d75`, alternating which build ran first. Each build used its own scripts, agent and debug CLI on the same compiled checkout with Gradle configuration caching enabled. RSS is command peak resident memory from `/usr/bin/time -l` in decimal MB. It excludes the separately running Gradle daemon and does not sum concurrent JVMs.

| Phase | Before (s) | Development (s) | Before RSS (MB) | Development RSS (MB) |
| --- | ---: | ---: | ---: | ---: |
| Capture and export | 3.34 | 3.40 | 122.1 | 121.7 |
| Snapshot | 0.29 | 0.32 | 109.8 | 101.7 |
| Pack | 0.11 | 0.13 | 60.2 | 64.2 |
| Unchanged selection | 0.23 | 0.22 | 103.5 | 102.0 |
| All tests | 1.56 | 1.55 | 533.7 | 533.9 |

The sample showed no overall speedup. An earlier three-run check under heavier load had capture medians of 3.16 s before and 5.69 s after, which motivated the paired comparison. Both versions selected zero tests on the unchanged fixture. With a fixed four-class edit, adaptive isolation and one class per JVM selected one test, while four classes per JVM selected all four. All caught the seeded failure.

The optional class cache on the 43-class fixture gave 0.195 s versus 0.205 s without it, with peak RSS medians of 94.4 and 105.5 MB across four runs including the first fill. On 13 unchanged class files, the native command finished below the timer’s 0.01 s resolution versus 0.13 s for JVM selection, with peak RSS of 1.9 and 64.1 MB across five runs. Neither experiment establishes a general latency improvement.

For 100,000 atoms, 10,000 tests and one million postings, querying six changed atoms returned the same 58 IDs as a linear scan. Median query time was 0.304 ms against 292.5 ms loading the store over five runs. The BitSet implementation is unchanged. No matched Develocity PTS benchmark was performed.
