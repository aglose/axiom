---
title: Selection Model & Limits
---

# Selection Model & Limits

Axiomatic makes the same selection from the same recorded inputs. A record can be incomplete. If a dependency was never observed, a change to it can leave a failing test out of the selection.

Use the CLI, agent and Gradle scripts of one release, and record a new baseline when an upgrade asks for it.

- **Untraced classes.** A fresh manifest-backed capture keeps a fingerprint of each compiled class. If an existing class changes and the task has no recorded reader, Axiomatic selects the task, unless every test JVM of the task left a complete list of the classes it loaded and none of them has it. Verified private Kotlin constant holders and compiler-generated changes have separate checks. A class with recorded readers still uses member-level selection.
- **Declared Gradle inputs.** Export the current manifest for each selection. A change to a declared extra file or a supported scalar input reruns the task. Lists, sets, maps and the nested inputs of plugins, such as Develocity's, count with their values and the content of the plugin's jar. A custom property that cannot be fingerprinted is named in a warning and forces a rerun at every export.
- **File access.** Supported JVM file reads, checks such as `File.exists()` and directory listings inside the repository are recorded and compared at selection. `Files.walkFileTree`, `Files.find` and reads that cannot be resolved cause a rerun. Existence checks and listings outside the repository, and scratch files in the temporary directory, are not dependencies. Calls to supported XML parsers, ImageIO, process launchers and native library loaders mark the test unsealed because they can read other files. The one exception is the library that Conscrypt unpacks from its own downloaded jar, which Robolectric loads for most tests: the jar is compared as a whole, and none of its native methods takes a path. Its lookups in the system certificate directory (`SSL_CERT_FILE`, `SSL_CERT_DIR`) are not recorded. Direct JUnit CSV file sources also unseal the test. Native code and APIs outside these hooks can still read untracked files.
- **Reflection and generated code.** A test depends on the declarations of every repository class that was loaded while it ran, even if no method of it did: fields, annotations, generic types, parameter names. So renaming the value of a `@JsonProperty` selects the tests that use the mapper. By default this includes classes loaded earlier in the same JVM. Classes with tests in them, and classes nested in those, count when a test runs or names them, not when JUnit loads them to look for tests. Code generated while a test runs, and classes loaded before instrumentation, can escape recording.
- **Packages that are never recorded.** Axiomatic adds no probes to test frameworks and libraries that run in every test, by package name: JUnit, TestNG, Spock, Kotest's engine, Mockito, MockK, Byte Buddy, Robolectric, `androidx.test`, Hamcrest, SLF4J, Logback, JaCoCo, Gradle, parts of Groovy, Kotlin's own packages and the JDK's (`javax` included). If your repository has a class of its own in such a package, for example `org.mockito.configuration.MockitoConfiguration`, a change to it selects every test, and no pull request result is reused for it in the merge queue. Up to v0.11.0 it selected none. Files, resources and environment variables that such a class reads itself are not recorded.
- **Test discovery.** Snapshot and verification reconcile Gradle’s independent task and invocation records. A task omitted from both the expected suite and the capture remains invisible. Compare that scope with the full Gradle job.

See [rollout guidance](#4-honest-limitations--recommended-rollout) for additional boundaries. The audits below describe the changes and suites tested.

## 1. HomeSafe mutation audit (`v0.1.1`)

The [original audit](https://github.com/aglose/axiomatic/blob/main/docs/BENCHMARKS.md) applied 50 individual bytecode mutations across nine modules.

Mutations covered forward conditional branch inversions (`BRANCH_FLIP`), arithmetic operator flips (`ARITH_FLIP`), numeric & string constant mutations (`CONST_INT`/`CONST_STR`), and `<clinit>` static initializers. For **every single mutation**, we mounted the mutated bytecode ahead of `classes.jar` and executed **both** `axiom select` and the **entire 3,679-test suite** (zero shortcuts):

| Audit Metric | Verified Result |
|---|---|
| **Real production mutations audited** | **50** (all 9 modules) |
| **Total ground-truth test executions** | **183,950** (`50 × 3,679`) |
| **Killing mutations (broke ≥ 1 real test)** | **23 / 50 (46.0%)** |
| **Total actual test failures** | **499** |
| **Failures caught by Axiom (Recall)** | **499 / 499 (`100.00%`)** |
| **False Negatives (`ActualFailures ∩ AxiomSkipped`)** | **0** |
| **Avg suite skipped (all / killing mutations)** | **99.0% / 98.8%** |
| **Sealed witness rate (`v0.1.1`)** | **99.7%** (`3,667` sealed, `12` `[UNSEALED]`) |

### Examples from the mutation audit (out of 3,679 Tests)

| Module | Mutated Method | Mutation | Actual Failed | Axiom Selected | Suite Skipped | Missed |
|---|---|---|---|---|---|---|
| `fitness` | `FitnessBoardBuilder#build` | `BRANCH_FLIP` | **202** | 224 | 93.9% | **0** |
| `fitness` | `FitnessViewModel$1$1#emit` | `CONST_INT` | **130** | 142 | 96.1% | **0** |
| `fitness` | `ActiveWorkout#getSetCount` | `BRANCH_FLIP` | **41** | 55 | 98.5% | **0** |
| `fitness` | `FitnessUiState#board` | `BRANCH_FLIP` | **38** | 59 | 98.4% | **0** |
| `fake-frigate` | `FakeFrigateServer#start` | `BRANCH_FLIP` | **24** | 34 | 99.1% | **0** |
| `fitness` | `ExerciseBoard#getLastTrainedEpochSeconds` | `BRANCH_FLIP` | **16** | 33 | 99.1% | **0** |
| `finance` | `BankSyncViewModel$load$2#invokeSuspend` | `BRANCH_FLIP` | **9** | 27 | 99.3% | **0** |
| `weather` | `WeatherUiState#getSelected` | `BRANCH_FLIP` | **6** | 33 | 99.1% | **0** |
| `shared` | `AnthropicApi$MessageAssembler#accept` | `CONST_STR` | **5** | 18 | 99.5% | **0** |
| `car3d` | `LittleEndianReader#tag` | `ARITH_FLIP` | **3** | 15 | 99.6% | **0** |

## 2. 207-Change Audit on Element X Android

A second audit on a much larger project: [Element X Android at 79b83b25](https://github.com/element-hq/element-x-android/commit/79b83b25962c3c209395c9f0e85010cdece2ff1b), 4,895 recorded tests, many of them Compose UI tests on Robolectric. The changes were made in the source and compiled by Gradle, several at once. In each round Axiom selected first, then **every** recorded test ran.

| Round | Changes | New failures | Selected (4) | Selected (1) | Missed |
|---|---:|---:|---:|---:|---:|
| Constants, default values, equality | 14 | 58 | 2,425 | 1,617 | **0** |
| New overrides, dependency injection, serialized names, shared fakes | 14 | 54 | 1,258 | 839 | **0** |
| Strings, one translation, Android manifest, shared fixture | 12 | 43 | 2,722 | 1,744 | **0** |
| `BuildConfig` fields in build scripts | 2 | 8 | 114 | 56 | **0** |
| Functions that throw | 45 | 503 | 1,003 | 646 | **0** |
| Random logic flips, first set | 60 | 3,106 | 4,027 | 3,619 | **0** |
| Random logic flips, second set | 60 | 3,048 | 4,059 | 3,514 | **0** |
| **All** | **207** | **6,820** | | | **0** |

*Selected* is the number of tests Axiom chose with 4 and with 1 test class per capture JVM (`-Daxiom.classesPerJvm`). 3,319 different tests failed at least once. Each of the 42 hand-written changes (the first four rows) broke at least one test that it was written to break. A round without changes gave the nine failures this machine always has, and no others.

What it does not show:

- **Changes were tested together.** A test that one change should have selected may have been selected because of another. The two rounds of logic flips are the weakest evidence: most tests were selected there.
- **Not covered:** library upgrades, and the project's Konsist suite, which was not recorded.
- **Version:** it ran on [#47](https://github.com/aglose/axiomatic/pull/47), before two later changes to JVM options ([#52](https://github.com/aglose/axiomatic/pull/52), [#53](https://github.com/aglose/axiomatic/pull/53)).

### Isolated changes and real commits in two libraries (v0.12.0)

This audit makes one change at a time, or replays real commits, then runs every test with plain Gradle. It covers json-path (JUnit 5) and mockito-core (JUnit 4).

| | Steps | New failures | Missed |
|---|---:|---:|---:|
| 39 isolated changes, 29 of which broke tests | 39 | 732 | **1 before a fix, 0 after it** |
| 20 consecutive real commits | 20 | 0 | 0 |

The missed test led to the rule about packages that are never recorded, at the top of this page. In the first run, 595 of the 701 json-path tests always ran. Axiom now tracks resources that a test looks for and does not find, which leaves 75. The 25 isolated json-path changes were repeated with that: the same 518 new failures, and none missed. The evidence is still limited: a source change to mockito-core itself now selects everything, and none of the real commits broke a test. No Android project was run. **The 39 isolated changes were repeated with v0.12.1: the same 732 new failures, and none missed.** The commits were not. The numbers for each project, the reports and the script to repeat it are in [docs/EVIDENCE.md](https://github.com/aglose/axiomatic/blob/main/docs/EVIDENCE.md).

---

## 3. Automated regression tests

CI runs [AxiomSoundnessSuiteTest.java](https://github.com/aglose/axiomatic/blob/main/jvm/axiom-agent/src/test/java/dev/axiom/AxiomSoundnessSuiteTest.java), covering 12 classic test-selection failure modes:

1. **Private method body mutation** → selects only callers of that exact `M:` atom.
2. **Compile-time `const val` inlining** → catches mutated caller bytecode `LDC` and `SFIELDS`.
3. **`inline fun` caller expansion** → catches mutated caller bytecode + `$i$f$` reverse graph.
4. **Newly added subclass override** → invalidates polymorphic callers via `H:<Sub>` vtable hash.
5. **Single XML string key edit** → invalidates only readers of `R:compose:<key>` / `R:android:<type>:<key>`.
6. **Comment, whitespace, and line-number-only edits** → selects **0** tests.
7. **Static field mutation (`PUTSTATIC`)** → records cross-test hermeticity leaks.
8. **Dynamic reflection** → `Class.forName(name)` records `H:<class>` for the named class; `ServiceLoader.load` records the service's registration files (`RES:`) and registered repository classes (`SVC:`), and stays `[UNSEALED]`, never skipped, when a registration file was generated.
9. **Cached `<clinit>` across tests in the same JVM** → `GETSTATIC` records `H:<owner>` (which folds `<clinit>`), so a second test in the same worker JVM still re-runs when `<clinit>` changes. What the initializer *called* is recorded against the class too, see below.
10. **Newly added or renamed `@Test` methods** → automatically discovered via `TDECL:` (`NEW_TEST`).
11. **Supported classpath resources and file reads** → recorded as `RES:<name>` / `FILE:<repo path>` and re-hashed from source at `select`; a lookup that cannot be tracked (outside the repository, build output only, not found without a manifest, by another class loader or by a JVM that could look outside the manifest's classpath) and `System.getenv` taint `[UNSEALED]`, never skipped.
12. **Binary/JSON asset edits (`assets/`, `res/raw/`)** → invalidates `ENV:robolectric` without touching pure JVM tests.

### Values computed once and read by later tests

[CachedStateWitnessTest.java](https://github.com/aglose/axiomatic/blob/main/jvm/axiom-agent/src/test/java/dev/axiom/CachedStateWitnessTest.java) covers what a JVM shared by many tests hides. It comes from an adopter's fault-injection study: doubling the return value of one formula failed eight tests, and five of them were not selected. They read a table of values that a static initializer had built through a reference to the formula before those tests ran, so their witnesses named the table class but not the formula.

- **Static initializers** → every test that uses a class gets what its `<clinit>` ran, in either order of the test classes and also when the class was initialized outside any test.
- **Code outside the test window** → test-instance constructors and field initializers, `@BeforeAll` and test discovery are recorded for the tests they prepare. They used to be dropped.
- **`by lazy`** → a later reader gets what the initializer ran, per lazy instance.
- **Memoized statics** → a reader inherits the witness of the test (or fixture) that wrote the field.
- **Not knowable** → overlapping tests, a finish without a start, and an initializer still running when a test ended leave the affected tests `[UNSEALED]`.
- **Held anywhere else** (a map a singleton holds, a library's cache, a system property, a field set through reflection) → by default (`-Daxiom.isolation=class`) a new test JVM starts every few test classes while witnesses are recorded (4, or `-Daxiom.classesPerJvm`), and every witness holds everything that ran before it in that JVM. This can also cause extra tests to run.

`axiomatic audit` measures this on your own repository: it runs a sample of tests each alone in a fresh JVM and reports code a test ran that its recorded witness lacks (see the [CLI reference](cli-reference.md)). In the first audit project, of 120 sampled tests it reports 118 for witnesses recorded by v0.3.5, 3 for witnesses recorded in a shared JVM (`-Daxiom.isolation=jvm`; generated `kotlinx.serialization` code whose result the library caches) and 0 with one JVM per test class.

## 4. Honest Limitations & Recommended Rollout

Before switching any internal repository from Shadow Mode to Enforcement Mode, keep these boundaries in mind:

- **Stage-1 custom binary Gradle convention plugins:** Static `build.gradle.kts` scanning cannot see hidden `implementation(project(...))` dependencies injected exclusively inside compiled binary convention plugins. Verify with `axiomatic composites` or export Gradle's resolved project graph for Stage-1 if your repo uses heavy binary plugins.
- **Scoped preparation (`axiomatic stage1`) follows module dependencies, not copies.** A changed file that is in no module prepares every module, unless it is Swift or Xcode project code, an `.editorconfig`, or below `.github/`, `.claude/`, `.agents/` or `.codex/`. A file outside `src` also counts as in no module if other modules are below the directory of its module (`services/config/rates.json` with a module `services:rates`), or if that directory has no build script. Any other changed file in a module prepares that module and those that depend on it. If a build copies a file out of a module it has no dependency on, use full preparation.
- **Paths a test takes only on some schedules:** a witness holds what one run executed. The lambdas and classes a method creates are added whatever ran, but what they call, and a branch taken only when a poll loop is not satisfied at once, are in it only if that run took them. Snapshot a directory that holds the witnesses of several captures (or of `axiomatic audit`'s `witness/` folder) to union them.
- **State outside the test JVM.** Scratch files in the temporary directory are not tracked. A database, a server, a device, and state written between JVMs can still affect results. Run these suites unfiltered. To run a task's tests for every change, set `systemProperty("axiom.alwaysRun", "true")` on the Gradle `Test` task and record a new baseline. That covers the tests in the baseline and new ones that Axiomatic finds, not tests it cannot see.
- **With `-Daxiom.isolation=jvm`:** state that outlives a test and is not a static field or a `kotlin.Lazy` (an entry added to a map or pool held by a singleton, a value cached inside a library Axiomatic does not instrument, state read through reflection, a class that was loaded, but not run, before the test) is not followed. Run `axiomatic audit` before relying on that mode. Kotest specs are never skipped in it, because Kotest does not report which specs overlapped.
- **Library code is tracked by jar, not by method:** when the capture has a manifest, downloaded jars get no method probes. A changed jar selects every test of the tasks that have it on their classpath, as before. `axiomatic snapshot` needs the same `--manifest`; without it these tests stay unsealed.
- **Inherited tests need a manifest:** without `--manifest`, Axiomatic does not know which test classes a task has, so an existing test class that starts to extend a base class with tests, `@Nested` ones included, does not select the inherited tests. A baseline recorded before v0.12.0 does not say which classes inherit `@Nested` tests, so the first selection against it runs all of them.
- **APKSim's class-level recordings** (`axiomatic apksim-select`) hold only the classes that APKSim lists for a test, which can leave out a class that is only read by reflection. [Recording with the agent](cli-reference.md#recording-inside-apksim-with-the-agent) does not have this gap for classes that load during the test.
- **Child processes:** what a process started by a test reads is not recorded.
- **Kotest configuration through a base class of your own:** an existing class that starts to extend `AbstractProjectConfig` or gets `@AutoScan` selects every test. One that starts to extend your own subclass of `AbstractProjectConfig` does not.
- **Custom JUnit 4 runners:** a new class is found by its `@Test` methods, JUnit 3 `testX` methods (static ones too, with or without annotations), Spock features or ArchUnit fields. If a runner of your own finds tests in another way, a new class for it is not selected.
- **Source positions are not code:** line numbers, Kotlin's `SourceDebugExtension` and `DebugMetadata`, and the Compose compiler's `FunctionKeyMeta`, source information and trace names are left out of the hashes, because every line added above them changes them. A test that asserts on a line number in a stack trace, or on Compose's own tooling data, is not selected when only those move.
- **Tests that overlap in time inside one JVM** cannot be told apart and are never skipped. If JUnit runs classes in parallel (`junit.jupiter.execution.parallel.enabled`), a capture gives each class its own JVM, so only methods that overlap are affected. With `-Daxiom.isolation=jvm` every test of such a suite always runs.
- **Flaky or order-dependent tests in the target repo:** Axiomatic's selection is deterministic, but tests with unguarded mutable global state can behave differently in isolation than in full-suite order.

!!! tip "Check selection in your own builds"
    Run the full suite in CI and compare its outcomes with Axiomatic’s selection. Use `axiomatic verify` to flag missed failures in recorded results and reconcile the inventory with Gradle’s reports. Keep independent nightly or post-merge full runs even after enabling PR selection.
