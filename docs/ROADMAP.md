# Reliability roadmap status

See the [interactive roadmap](https://axiom-ci.web.app/#roadmap) for upcoming Axiomatic pilots, proposed Greenlight checks and their performance criteria.

The reliability plan written after v0.11.0 had 41 items. This page says what became of them. The numbers are those of the plan. How each part works, and its limits, are in the [documentation](../website/pages/index.md); measurements are in [EVIDENCE.md](EVIDENCE.md).

## Shipped in v0.12.0

| Items | What |
|---|---|
| 01, 02 | Snapshot, promotion and `verify` compare the recording with the results that Gradle reports. A test that ran without a record stops the capture. |
| 03 | The exporter finds test tasks by type instead of by name. |
| 04, 26, 27, 28 | TestNG, Spock and Kotest are selected by class. Tasks with other engines are named and run in full. |
| 05 | New, renamed, nested, parameterized and dynamic tests are matched between Gradle and the recording, or run every time. |
| 06, 07, 08, 09 | A class without probes unseals the tests after it. Existence checks, directory listings, more ways to read a file and dynamic proxies are tracked. `axiom.alwaysRun` marks a task that depends on something outside. |
| 10 | Baselines have a version. An old one is refused with a message. |
| 11, 14 | The action, `promote.yml` and the CLI name one release. `full-suite` turns selection off, and a damaged baseline leads to a full run. |
| 12, 13, 31 | `merge-check` knows what each pull request's tests reached and what changed on main. It can require results signed on GitHub. |
| 15, 16, 17 | The Gradle filter is exact and says what did not run. `axiom run` writes JUnit XML. A task that cannot start fails alone. |
| 18, 19, 20 | `mode: restore-baseline`, `select --reasons-out`, a compatibility table and checks of versions and claims in CI. |
| 21, 22, 24 | A capture benchmark, a repeatable audit on json-path and mockito, and a scorecard for shadow runs. |
| 25 (part) | A triage guide, issue templates and a release checklist. |
| 29 | Maven, experimental: small builds with Surefire and Failsafe only. |
| 30 | A planner that splits a selection over CI machines. |
| 34, 35 | The configuration cache can be reused on another machine. Preparing only affected modules stays opt-in, per validated suite. |
| 37 | `daemon --prewarm`, off by default. |

Item 39 (incremental promotion) was there before. v0.12.0 reuses more of it when nothing changed.

This repository's CI exercises the shards and the configuration cache on separate GitHub runners, and has a job that signs a result on one runner and checks it on another. The merge queue example has not run in a live queue.

## Tried and dropped

| Item | Why |
|---|---|
| 32, JDK 25 AOT cache for workers | It needs a class path of jars only. A Gradle test class path always has the module's own class directories, so it never applied. |
| 33, choosing classes per JVM from history | It measured ordinary sharing of a JVM instead of tests selected needlessly, and switched back and forth between one class and four on every capture. `-Daxiom.classesPerJvm` stays the setting. |
| 36, compiler workers kept between jobs | It only made sense on a trusted machine kept for one project, and its gain was never measured. The script was removed before the release. |
| 38, cache of analysed classes | An entry did not say which version of the hashing wrote it. After a later fix to the hashing, old entries could have hidden a missed change. |
| 40, selection in Rust without a JVM | It gave the same results as the JVM selector. But it gave up on any checkout with a file that is not a class, which is every real one, and the attempt cost time. |
| 41, faster BitSet queries | Nothing to gain: with 100,000 atoms and 10,000 tests a query took 0.3 ms, and loading the store 293 ms. |

## Needs people or a licence

- **Comparison with Develocity Predictive Test Selection (23).** It needs a licence and a build history to learn from. The [audit](../scripts/audit/README.md#comparing-with-another-tool-such-as-develocity-predictive-test-selection) has a slot for it. Until then we can compare documented workflows, but have no head-to-head measurements.
- **A pilot over 100 pull requests (24).** The scorecard is ready and has only seen made-up reports.
- **A second maintainer (25)** who reproduces a missed test and rehearses the rollback with the guide.
- **An audit of an Android app** with isolated changes. The configuration for Element X Android exists. Only its recording and selection have been run, not the full suite after each change.

## Latency goals

**These are goals. None has been measured, and v0.12.0 does not claim to meet them.** They are for an Android build with about 5,000 tests, from the command to the last result.

| Work | Goal, median |
|---|---:|
| Local, nothing changed, warm daemon | under 100 ms |
| Local, one method changed and already compiled | under 500 ms |
| Local, one method changed, compiling included | under 3 s |
| CI, small pull request, warm caches | under 15 s |
| CI, medium pull request | under 30 s |
| CI, change to a shared API, the build or a dependency | under 60 s |
| Nightly recording with snapshot and pack | under 180 s |

A result counts if it comes from at least 20 paired runs of fixed commits, with the median, the 95th percentile, memory, CPU time, full-run fallbacks and missed failures. A faster median with a slower 95th percentile or a lost test result is no improvement.

The largest part left is Gradle's: on six [Element X Android pull requests](../website/pages/benchmarks.md#six-merged-pull-requests) 488 of 685 s were compiling, exporting and other overhead, not selecting or running tests.
