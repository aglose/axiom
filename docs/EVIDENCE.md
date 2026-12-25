# Evidence: what we measured, and what it does not show

Measured on 2026-12-25 with the code that became v0.12.0, before its last changes (each report names its commit) on one shared Mac: Apple M4 Pro, 12 CPUs, 24 GiB, macOS 26.1, Oracle JDK 17.0.11, Gradle 8.14.2. Other work ran on the machine at the same time, so read the times as rough. Older results are in [BENCHMARKS.md](BENCHMARKS.md) and [Selection Model & Limits](../website/pages/soundness.md).

## 1. Does a failing test go unselected?

[scripts/audit](../scripts/audit/README.md) changes a pinned project, lets Axiom select, then runs every test with plain Gradle, without Axiom, in the same tree.

| Project | Steps | Steps with new failures | New failures | Missed | Selected | Reports |
|---|---:|---:|---:|---:|---:|---|
| [json-path](https://github.com/json-path/JsonPath/commit/62a4c9f0f65ba3f625aa0867d64c528ba72d09ec), JUnit 5 | 25 isolated changes | 16 | 518 | **0** | 643 to 715 of about 701 | [changes](evidence/json-path-changes.json) |
| | 8 consecutive commits | 0 | 0 | 0 | 573 to 714 | [commits](evidence/json-path-commits.json) |
| [mockito-core](https://github.com/mockito/mockito/commit/e7fd06dda31daf0c71ad1dedc76ffc9f8ecf6973), JUnit 4 | 14 isolated changes | 13 | 210 | **0 after a fix, 1 before** | all, or 705 of 2,386 | [changes](evidence/mockito-changes.json), [before](evidence/mockito-changes-before-fix.json) |
| | 12 consecutive commits | 0 | 0 | 0 | 658 to 661, or all (4 commits) | [commits](evidence/mockito-commits.json) |

"Selected" counts test methods. The new failures count each row of a parameterized test, and mockito's second run of a failed test.

**All four audits were run again on the finished code of v0.12.0: 732 new failures, none missed.** json-path had 518 again. mockito had 214, because a repeated test counts each time. In json-path a source change now selects 123 to 714 tests, and 27 or fewer of them only because they always run. The linked reports are the earlier ones.

**The isolated changes were run a third time with v0.12.1,** which also records what reflection sees of a class: 518 new failures in json-path and 214 in mockito, none missed. 23 of the 25 json-path changes selected as many tests as with v0.12.0. A new superclass selected 711 instead of 443, a changed test base class 662 instead of 596. The commits were not replayed, and the reports were not kept.

### The gap that these audits did not find

Up to v0.12.0 a test that only reads a class by reflection was not selected when that class changed: rename the value of `@JsonProperty` on a field, and the test of the mapper was skipped and failed. None of the 39 changes was of this kind. An analysis of the design found it, and v0.12.1 fixes it. `ReflectedDeclarationsTest` has the cases.

### The missed failure

The first mockito change made `org.mockito.internal.matchers.Contains` match every string. `StringMatchersTest#stringDoesNotContain` failed and **was not selected**.

Axiom's recorder leaves out test frameworks, logging libraries and Kotlin's own packages by package name. In a project that *is* such a framework, or that has one class in such a package, no recorded test names that class, so a change to it selected nothing. The smallest reproduction is a test that calls `org.slf4j.RateLog.level()`, a class of the same project: change what it returns, and the test is skipped. An application meets this with its own `org.mockito.configuration.MockitoConfiguration`. All released versions up to v0.11.0 have this problem.

Such a change now selects every test and says so. `ShadowInitCaptureTest` and `MergeQueueVerifierTest` fail without the fix. The price: every source change to mockito-core itself selects everything, so Axiom saves nothing there. The first change was audited again after the fix; the audit before it was stopped after two changes.

### Other bugs the audit found

- **`axiom run` failed good JUnit 5 tests.** Gradle 8 lends its own `junit-platform-launcher` to a build that does not declare one. Axiom did not, and then ran parameterized tests and `@BeforeAll` classes wrongly: 47 false failures of 632 tests in json-path. The export now adds Gradle's launcher, and there are none left.
- **`axiom run` hung** if a test task sets the system property `line.separator`. Fixed.

### What this does not show

- **json-path hardly tests skipping.** 595 of its 701 tests always run, most of them because a library looks for a resource that does not exist. Still, all 518 failures were selected *because of the change*, not only because the test always runs. Since then, resources that a test looks for and does not find are tracked when there is a manifest. That leaves 75 tests that always run. The 25 changes were run again: still 518 failures and none missed, and the 16 source changes select 123 to 714 tests, with a median of 269. Before, every change selected 643 or more.
- **In mockito, 114 of the 210 failures belong to tests that always run anyway.** The others were selected with everything else.
- **None of the 20 real commits broke a test**, as one expects on a main branch. So they say nothing about finding failures, only about time and how much is selected.
- **We chose the changes and the projects.** Two libraries do not stand for an application. No audit of an Android app is complete. With v0.12.1, Element X was recorded and seven changes were selected, but the full suite was not run after each. Six selected as many of its 4,923 tests as with v0.12.0, the seventh 123 instead of 116, and no test that v0.12.0 selected was left out. That compares two versions of Axiom and says nothing about missed failures. The config is [element-x-android.json](../scripts/audit/element-x-android.json).
- Older json-path commits need Gradle 7, which Axiom's scripts do not support. They were left out.

## 2. How long do the runs take?

Medians. The Axiom columns include export and selection. No column includes compiling or recording the baseline.

| | Full Gradle | Axiom's selection in Gradle | `axiom run` | Recording a baseline |
|---|---:|---:|---:|---:|
| mockito, 8 commits that select about 660 of 2,350 tests | 37.6 s | 13.1 s | 7.7 s | 108 s |
| json-path, 8 commits | 1.5 s | 2.3 s | 1.4 s | 11 s |

- **On a suite of two seconds Axiom saves nothing**, and filtering in Gradle is slower than running everything.
- **mockito's `axiom run` times are not usable results.** It reported 23 to 36 failures in every run that Gradle does not have. Most are small classes that mockito's tests start with JUnit themselves and that are meant to fail. Axiom records them as tests of their own. Selecting in Gradle has no such failures: that arm was green for all 12 commits. Projects that run JUnit inside their tests should use the Gradle filter.
- When every test was selected and one failed, the filtered Gradle run of mockito took about twice as long as the full run (82 s and 43 s). mockito's own `retryTest` task then ran the whole selection again.

## 3. What does recording cost?

[capture-matrix.sh](../scripts/bench/capture-matrix.sh) on two generated projects of 24 modules and 1,859 tests, each with one ArchUnit class that takes 20 s. Five interleaved runs, 4 workers, a warm Gradle daemon. The last column is the number of tests selected for a change to one method that 24 tests call.

| | Wall, median | Slowest of 5 | CPU minutes | Selected |
|---|---:|---:|---:|---:|
| **JUnit 4**, without Axiom | 23.6 s | 24.1 s | 0.86 | |
| up to 4 classes per JVM (default) | 26.5 s | 27.0 s | 0.96 | 81 |
| 1 class per JVM | 26.6 s | 26.7 s | 1.79 | 66 |
| `-Daxiom.isolation=jvm` | 26.1 s | 26.2 s | 1.18 | 26 |
| **Parallel JUnit 5**, without Axiom | 24.2 s | 24.4 s | 1.05 | |
| default (1 class per JVM here) | 27.0 s | 30.6 s | 2.30 | 66 |
| `-Daxiom.isolation=jvm` | 27.0 s | 27.9 s | 1.36 | 1,859 (all) |

- **The slow class hides the difference in wall time.** Compare the CPU minutes: one class per JVM costs almost twice the CPU of four.
- `isolation=jvm` selects least with JUnit 4, but it follows less of the state that tests share. See its [limits](../website/pages/soundness.md#4-honest-limitations--recommended-rollout). With parallel JUnit 5 it cannot tell the tests apart and selects all of them.
- The script also prints peak memory. We leave it out: on macOS it included other Gradle daemons, and "without Axiom" came out highest. Measure memory on Linux.
- With five runs, the 95th percentile is the slowest one.

## 4. Other tools

**There is no comparison with Develocity Predictive Test Selection.** We have no licence. The audit has a slot for a third command, tested only with dummies: one that ran a single test class was reported to miss 402 of the 518 json-path failures, and one that ran everything missed none. The [protocol](../scripts/audit/README.md#comparing-with-another-tool-such-as-develocity-predictive-test-selection) says what a fair comparison needs.

## 5. Pull requests over time

The [shadow scorecard](../website/pages/ci-and-merge-queue.md#decide-with-a-scorecard) adds up shadow runs and checks the pilot gate. It was only run on made-up reports. No suite has gone through the 100 pull requests yet.
