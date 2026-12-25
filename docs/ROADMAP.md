# Axiom reliability, performance and rollout plan

Draft against [v0.11.0 and the subsequent release workflow changes](https://github.com/aglose/axiom/tree/f01a7a8). This is proposed work. The copy changes describe what ships today.

**Start with an independent count of what Gradle ran.** A selector and its verifier can agree while both overlook the same test. The first milestone is a fixture where Gradle fails a TestNG test, Axiom captures nothing for it, and CI refuses to report a successful verification. Keep full Gradle runs authoritative during rollout.

## Budget at a glance

| Scope | Tasks | Estimated LLM spend |
|---|---:|---:|
| P0 · Prevent missed failures | 14 | $228–456 |
| P1 · Gradle and CI integration | 6 | $90–180 |
| P2 · Evidence and rollout | 5 | $78–156 |
| **Core reliability and rollout** | **25** | **$396–792** |
| [Performance](#performance) | 11 | $312–624 |
| **Core plus performance** | **36** | **$708–1,416** |
| Optional · Broader support | 5 | $168–336 |
| **Everything listed below** | **41** | **$876–1,752** |

The previous 33-task plan cost $672–1,344. Eight new tasks add $204–408. Three existing tasks now sit in the performance section. IDs stay stable to avoid counting work twice.

The first four to start are **01, 02, 11 and 14** ($48–96). They establish a reference suite, expose missing tests, pin promotion and document how to disable skipping. Work on 11 and 14 can proceed while the fixtures are being built. At the upper estimates, a 25% contingency brings the core budget to **$990**, core plus performance to **$1,770**, or the complete plan to **$2,190**.

Already addressed in this copy pass, outside the remaining estimates, are the public description and README (S, $6–12), documentation and benchmark attribution (M, $12–24), and CLI, diagram and package wording (S, $6–12). These are planning equivalents, not a bill for this session.

### How to reprice the work

Each unit budgets **200k input and 35k output tokens** across multiple short requests. That includes reading code and tool output, implementation, tests, review and fixes. At [OpenAI's standard GPT-6.3 Astra short-context API rates](https://developers.openai.com/api/docs/pricing/) on 2026-12-24 ($8/M input, $40/M output), this is **$3 per unit**. Multiply unit counts by `0.2 × input rate + 0.035 × output rate` for another model with prices per million. No cache discounts assumed. Long-context requests, repeated debugging and extra reviews can raise the cost. Recalibrate after the first four tasks using actual token logs.

| Size | Typical scope | Units | USD |
|---|---|---:|---:|
| XS | One small wording or configuration change | 1–2 | $3–6 |
| S | Local change and focused tests | 2–4 | $6–12 |
| M | One subsystem with regression tests | 4–8 | $12–24 |
| L | Several components and integration fixtures | 8–16 | $24–48 |
| XL | A new adapter or service, split before starting | 16–32 | $48–96 |

These estimates cover model usage only. Budget separately for engineer review, CI machines, storage, Develocity access, waiting for build history and recruiting maintainers. Optional services cover a first working implementation, with ongoing hosting and support excluded.

## P0 · Prevent missed failures

Treat reported misses as regression cases to reproduce on the pinned revision. Capture a green base, make **one** change, compile and select, then run unfiltered Gradle on the same revision. Save test identities and outcomes separately from Axiom's witnesses. Each regression must either run the failing test or visibly reject selective execution. Include a passing, unrelated test to catch indiscriminate reruns.

| ID | Change and acceptance test | Size | LLM |
|---|---|---|---:|
| 01 | **Reference builds.** Add small JUnit 4/5, mixed-engine and custom-task fixtures. Record independent Gradle results keyed by build, task and test. A test missing from both Axiom inputs still appears in the comparison. | L | $24–48 |
| 02 | **Capture and verify completeness.** Compare expected tasks, executed tests and witnesses during snapshot, promotion and `verify`. Reject partial results, an unexpectedly empty capture or a failing test outside the inventory. Distinguish explicit exclusions, disabled tests and genuine empty tasks. | M | $12–24 |
| 03 | **Gradle task discovery.** Replace both name filters in [the exporter](../gradle/axiom-export.init.gradle.kts) with task-type discovery scoped to the intended suite. Cover `integrationTest`, `testReleaseUnitTest`, KMP and included builds. Avoid resolving unrelated variants. Report unmatched requests. | L | $24–48 |
| 04 | **Engine fallback.** Use 01–03 to identify unsupported or mixed tasks before filtering. Run them unfiltered in Gradle or exit with the task and reason. A failing TestNG case, a new Spock spec and a Kotest case must each make CI red. | L | $24–48 |
| 05 | **New tests and identity.** Reconcile current discovery with `TDECL:` and baseline IDs. Exercise new, renamed, nested, parameterized and dynamic tests, including two tasks sharing a class. Fall back to a class or task when IDs are ambiguous. | L | $24–48 |
| 06 | **Transformer failure.** In [AxiomClassTransformer](../jvm/axiom-agent/src/main/java/dev/axiom/agent/AxiomClassTransformer.java), distinguish intentional exclusions from failed instrumentation. Inject a failure before the first test and mid-test. Invalidate the affected capture even with debug logging off. | M | $12–24 |
| 07 | **File reads and directory changes.** Exercise `Scanner(File)`, `RandomAccessFile`, `File.listFiles()`, `Files.walk` and `File.exists()` on ordinary files. Record stable inputs where possible. Mark an uncertain dependency `[UNSEALED]` so the test reruns. Test edits, additions, deletes and absent-to-present transitions. | L | $24–48 |
| 08 | **Reflection and proxies.** Change only an interface method annotation read through `Proxy`. Track the declaration and annotation values or rerun the test. Include method references, generated proxies and calls through external libraries. | L | $24–48 |
| 09 | **Temporary and shared state.** Revisit [the temporary-file exclusion](../jvm/axiom-boot/src/main/java/dev/axiom/boot/AxiomProbes.java). Exercise a checkout under the temp root and a file shared between classes. Document unobservable external state and add a way to always run affected suites. | M | $12–24 |
| 10 | **Baseline compatibility.** After 05–09, version recorder capabilities and reject stale or partial baselines in text, packed and delta paths. An old cache must trigger recapture or a full run before skipping resumes. | M | $12–24 |
| 11 | **Pin promotion.** Replace the [nested action on main](../.github/workflows/promote.yml) with a reviewed immutable revision and automate pin checks at release. Test a tagged consumer against a newer default branch, including its installed CLI version. | S | $6–12 |
| 12 | **Require merge drift.** Update CLI, [Action](../action.yml) and [verifier](../jvm/axiom-agent/src/main/java/dev/axiom/merge/MergeQueueVerifier.java) together. Require explicit drift per base or verified unchanged base. Missing, malformed or incomplete drift must prevent reuse. Test two bases in one batch. | M | $12–24 |
| 13 | **Trust PR results.** Restrict unsigned `.axp` reuse to trusted CI artifacts. Bind results to repo, base, PR head, task and baseline through trusted workflow metadata. Reject stale, swapped, incomplete or untrusted files. Disable reuse if provenance is unavailable. | M | $12–24 |
| 14 | **Rollback and release checks.** Provide a tested full-suite switch for PRs, promotion and merge queues. On a mismatch, retain diagnostic artifacts, quarantine the baseline and run unfiltered. Include a recovery exercise with a corrupted store. | S | $6–12 |

**Order and exit criteria.** Run 03 alongside 02, then 04–05. Start 06–09 once 01 exists. Finish 10 before allowing old caches back. Keep merge reuse off until 12–13 pass. The P0 gate is a red-to-green regression for each reported case, no unexplained inventory differences, and a successful recovery exercise. Remain in shadow mode for real builds.

## P1 · Gradle and CI integration

| ID | Change and acceptance test | Size | LLM |
|---|---|---|---:|
| 15 | **Gradle execution path.** Build on [the filter script](../gradle/axiom-filter.init.gradle.kts). Compare requested and executed IDs per task. Verify listeners, XML, HTML and JaCoCo with parameterized tests. A zero-match filter must be visible. Never treat partial coverage as full-suite coverage. | L | $24–48 |
| 16 | **Runner XML.** Add per-task JUnit XML to direct and daemon runs. Preserve durations, escaped output, skipped tests, failures and worker crashes. Check the XML with a CI parser and reconcile totals with exit status. | L | $24–48 |
| 17 | **Runner preflight.** Check worker JDK, arguments, environment, working directory and unsupported plugins before dispatch. Reject incompatible workers with a useful Gradle alternative. Test JDK 17 and 21 plus an older incompatible JDK. | M | $12–24 |
| 18 | **Baseline operations.** Exercise exact-base cache misses, stale build stamps, failed promotions and concurrent merges. Provide one reference workflow with separate JVM and APKSim inventories. Verify that a failed job cannot replace a good baseline. | M | $12–24 |
| 19 | **Explain over-selection.** Summarize the most costly rerun reasons by task, including parallel Jupiter, cumulative capture, jar changes, external state and ArchUnit. Check totals against the selected IDs and avoid exporting private paths by default. | M | $12–24 |
| 20 | **Compatibility and claims checks.** Publish a tested engine, Gradle, JDK and runner matrix. Add CI checks for unsupported guarantees, moving benchmark version labels and inconsistent package descriptions. Build the site on documentation changes. | S | $6–12 |

After 03–05, prioritize 15 for teams that need Gradle reporting. Implement 16–17 for direct-runner users. Require 18 before automating promotion. A supported lane must account for every requested test and show what happened when a worker or task failed.

## P2 · Evidence and rollout

| ID | Change and acceptance test | Size | LLM |
|---|---|---|---:|
| 21 | **Measure capture and execution.** Compare one and four classes per JVM (four is the v0.11.0 default), shared JVM capture and parallel Jupiter. Include a slow ArchUnit fixture. Report end-to-end median, p95, peak memory, CPU minutes, fallback rate and baseline cost per PR. | M | $12–24 |
| 22 | **Repeatable audits.** Pin two third-party builds, one JVM and one Android. Run isolated source, dependency, resource and test changes plus real commits. Archive raw per-test results, revision, toolchain and exclusions. Keep [the v0.1.1 audit](BENCHMARKS.md) separate from new results. | L | $24–48 |
| 23 | **Matched PTS comparison.** With licensed Develocity access and usable history, replay the same chronological commits with full Gradle, Axiom and PTS. Hold tasks, machines, cache policy and concurrency fixed. Compare on the same Gradle executor first, then measure the direct runner separately. Publish the profile, history, costs, misses and unsupported tasks. | L | $24–48 |
| 24 | **Pilot and rollback.** Automate a shadow scorecard with new failures, missed failures, missing results, fallbacks, flaky reruns and elapsed time by suite. Exercise the full-run switch, collect adopter feedback and document the decision for each suite. | M | $12–24 |
| 25 | **Maintainer coverage.** Write a triage guide, minimal reproduction template and release checklist. Have a second maintainer reproduce a missed test and rehearse rollback. Recruiting and onboarding time are separate. | S | $6–12 |

**Proposed pilot gate.** Sample at least 100 consecutive PRs per candidate suite plus isolated seeded failures. Require every expected task accounted for, no unexplained missed failures, a working fallback and a lower median end-to-end time without a worse p95. Count a miss when an unselected test fails in the independent run. Report flaky failures separately and retain the original observation. A sample with no failing tests cannot establish recall. Enable skipping one suite at a time, keep nightly and pre-release full runs, and revert that suite to full execution on any unexplained mismatch.

Task 23 is required for a comparative claim. Without PTS access publish only the measured Axiom and Gradle results. A high skip rate can save little time when one class dominates the job.

## Performance

**Start with Gradle preparation.** On [six Element X Android PR replays](../website/pages/benchmarks.md#six-merged-pull-requests), whole jobs took 685 s in total. Selection and execution used 197 s. The remaining 488 s (71.2%) includes compilation, manifest export and any other job overhead. It is a residual, not a direct compiler measurement. These were single runs with cold Gradle on [#47](https://github.com/aglose/axiom/pull/47), on a shared 4-CPU, 16 GB Linux machine with 4,895 recorded tests and Konsist excluded. A separate precompiled v0.11.0 nightly took 387 s, including 360 s of capture.

If selection and execution took no time, the average job would still take 81.3 s, a maximum speedup of 1.40× at unchanged preparation cost. By contrast, on one small PR [configuration cache reuse](../website/pages/ci-and-merge-queue.md#keep-gradles-configuration-cache-between-jobs) reduced compile and export from about 58 s to 32 s between clones on one machine. Measure transfer and restore costs in CI before projecting savings.

| Scenario | Mean PR time | Speedup |
|---|---:|---:|
| Observed across six jobs | 114.2 s | 1.00× |
| Halve selection and execution | 97.8 s | 1.17× |
| Halve preparation and other overhead | 73.5 s | 1.55× |
| Reduce both by 75% | 28.5 s | 4.00× |
| Reduce both by 90% | 11.4 s | 10.00× |

Only the first row is measured. For fractions of time remaining, the model is `(488 × preparation + 197 × selection_and_run) / 6`. The estimates assume no added overhead. Treat **2–4×** as a research target for matched PRs and **10×** as a stretch experiment on small warm edits against their own warm baseline. Neither figure measures a lead over PTS. Use task 23 for that comparison.

### Delivery order and acceptance tests

The 11 items cost **$312–624** together. Tasks 30, 32 and 33 move here from the original optional list with their **$108–216** already budgeted. Tasks 34–41 add **$204–408**. Tasks 18, 19, 21–23 supply baseline operations, diagnostics, measurement and audits. Count each once.

| ID | Change and acceptance test | Size | LLM |
|---|---|---|---:|
| 34 | **Reuse Gradle configuration across CI jobs.** Validate the documented example on separate workers with matching tasks, encryption and trusted cache writes. Exercise misses and changes to build logic. Include upload and restore time. | S | $6–12 |
| 35 | **Prepare affected modules by default.** Extend the opt-in [scoped preparation path](../action.yml) after 03 and 10. Compare manifests, runnable tests and outcomes with full preparation. Fall back on stale outputs, missing graphs, toolchain changes or ambiguous generated inputs. Enable per validated suite with an opt-out. | L | $24–48 |
| 38 | **Incremental classpath and bytecode hashing.** Extend [existing JAR caches](../jvm/axiom-agent/src/main/java/dev/axiom/hash/TaskEnvironments.java) to reuse unchanged class analysis across invocations. Compare with clean hashes after same-size edits with preserved timestamps, deletions, classpath reorder and cache corruption. | L | $24–48 |
| 36 | **Persistent compilation workers.** First measure existing Gradle and Kotlin daemon reuse. On trusted workers, retain compatible compiler state across edits. Check clean-build equivalence for ABI, inline, KSP and toolchain changes. Bound idle memory and restart on invalidation. | XL | $48–96 |
| 37 | **Prewarmed Robolectric workers.** Extend the local daemon with a bounded pool keyed by SDK, classpath and JVM configuration. Compare with fresh forks under randomized ordering, static state, threads, resources and sandbox resets. Retire workers on any isolation failure. | XL | $48–96 |
| 33 | **Reduce shared JVM over-selection.** Budget L for grouping unrelated classes separately using capture history and L for validating state attribution and safe fallback. Compare one and four classes per JVM with adaptive grouping. Preserve cumulative dependencies where isolation is uncertain. Check missed failures, nightly cost and PR time together. | XL | $48–96 |
| 39 | **Incremental capture and promotion.** Extend [existing partial promotion](../scripts/promote-action.sh) after 10 and 18. Avoid repeated inventory and snapshot work where unchanged inputs are verified. Compare promoted results with a fresh capture after additions, removals and interrupted merges. Keep an independent full nightly. | L | $24–48 |
| 30 | **Distributed execution.** Shard large selections by historical duration across existing CI machines. Account for transfer, startup, retries and stragglers. Require all shard results, prevent partial cache writes and retain local execution when cheaper. | XL | $48–96 |
| 40 | **Native Rust selection.** Extend the [two-store CLI path](../crates/axiom-cli/src/main.rs) to a bounded set of repository selections without JVM startup. Check test IDs, reasons, build status, manifest errors and exit codes against JVM selection. Delegate unsupported cases before emitting results. | L | $24–48 |
| 32 | **Opt-in Leyden AOT integration.** Add training and cache loading to one supported worker configuration. Key by JDK, options and classpath, and fall back to normal launch on mismatch. Compare cold, trained and daemon runs including training cost. Keep disabled by default pending a repeatable net win. | M | $12–24 |
| 41 | **BitSet queries.** Profile large stores before optimizing union operations. A historical HomeSafe query took 0.26 ms against a 109 ms load. Stop if the query contribution is negligible. Require equivalent sets and a measurable end-to-end win to ship. | S | $6–12 |

**First performance experiments** — 34, 35 and 38 cost **$54–108**. Instrument the job with 21 first ($12–24 already in P2, or $66–132 combined). If preparation still dominates, try 36. If tests dominate, choose 37, 33 or 30 using startup, rerun and longest-shard timings. Prioritize 39 for expensive baseline refreshes. Gate 40, 32 and 41 on profiles of local edits. Independent shadow comparisons must pass before enabling any faster path by default.

### Proposed latency targets

Use a pinned Android build near 5,000 tests. Measure elapsed time from command invocation through the final result, including cache transfer, compilation, export, selection and workers where applicable. For CI, start on the assigned runner and report queue time separately. Keep the nightly comparable with the published precompiled capture, snapshot and pack run.

| Workload | Proposed median | Measurement boundary |
|---|---:|---|
| Local unchanged checkout | <100 ms | Warm daemon, verified unchanged inputs, including CLI startup |
| Local single-method edit, compiled | <500 ms | Fresh compiled outputs ready through selected results |
| Local single-method edit, source | <3 s | Same edit including incremental compilation |
| Small CI PR, warm caches | <15 s | Private implementation change in one leaf module |
| Medium CI PR | <30 s | Multi-module implementation or resource change |
| Large CI PR | <60 s | Shared ABI, build logic or dependency change |
| Nightly full capture | <180 s | Full recorded suite with build cache off, including snapshot and pack |

Preselect fixed commits by change type, not by achieved time. Run paired baseline and candidate jobs with the same JDK, CPU, memory, tasks and cache state. Separate cold and warm runs and repeat each workload at least 20 times for exploratory median and p95 reporting. Include peak RSS, CPU minutes, cache size, full-run fallbacks and missed failures. Compare within each workload. Reject improvements that hide failures, lose test results or trade a faster median for a slower p95. These are targets for future validation.

## Optional · Broader support

Fund these only where an adopter needs them. The P0 fallback remains the default for unsupported work.

| ID | First deliverable and acceptance test | Size | LLM |
|---|---|---|---:|
| 26 | **TestNG.** Add capture and result mapping for data providers, factories, dependencies and retries. Compare against unfiltered Gradle before allowing selective runs. | XL | $48–96 |
| 27 | **Spock.** Discover a new spec, inherited features and data rows. Check stable IDs across edits and fall back to the whole spec when needed. | L | $24–48 |
| 28 | **Kotest.** Track nested and generated tests. Check renamed cases and rerun a spec when dynamic names cannot be resolved. | L | $24–48 |
| 29 | **Maven.** Prototype Surefire and Failsafe capture, inventory and filtering. Demonstrate a multi-module build with separate unit and integration results. | XL | $48–96 |
| 31 | **Signed PR results.** If artifacts must cross trust boundaries, use an established CI signing service and verify identity, revision and provenance before reuse. Reject altered or replayed records. | L | $24–48 |
