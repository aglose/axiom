# Axiom

[![ci](https://github.com/aglose/axiom/actions/workflows/ci.yml/badge.svg)](https://github.com/aglose/axiom/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/aglose/axiom)](https://github.com/aglose/axiom/releases)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

**Select and run JVM tests after a change to a Kotlin, Java, or Android Gradle project.**

Axiom records the methods and resources each test uses during a baseline run. After an edit, it compares the new build with those records to decide which tests to rerun. You can run the selection in Gradle, in Axiom's forked JVMs, or in a warm local daemon.

**Start in shadow mode.** Axiom can miss dependencies. Compare its decisions with a full Gradle run before using selection in CI.

[Documentation](https://axiom-ci.web.app) · [Selection limits](#scope-limits-and-recommended-rollout) · [Benchmarks](#measurements-at-a-glance)

[Set up automatic baseline promotion after merges](#automatic-baseline-promotion-after-merges) for JVM and APKSim tests with built-in inventory discovery.

## Quick start

Install via Homebrew (macOS Apple Silicon & Linux x86_64):

```bash
brew install aglose/tap/axiom
```

Or install the release tarball directly:

```bash
mkdir -p ~/.local/axiom ~/.local/bin && \
curl -fsSL https://github.com/aglose/axiom/releases/download/v0.11.0/axiom-v0.11.0-aarch64-apple-darwin.tar.gz | tar -xz -C ~/.local/axiom && \
ln -sf ~/.local/axiom/bin/axiom ~/.local/bin/axiom
```

Estimate the impact of recent commits without starting Gradle.

```bash
axiom composites --repo /path/to/repo
axiom replay --repo /path/to/repo --commits 50
```

Capture witnesses with Gradle init scripts. Use a fresh directory for each capture. The development scripts require the exporter and capture to cover the same tasks.

```bash
./gradlew \
  -Daxiom.home="$(axiom path home)" \
  -I "$(axiom path shadow-init)" \
  -I "$(axiom path export-init)" \
  -Daxiom.witness.dir=/tmp/axiom/witness \
  -Daxiom.export.tasks=:shared:testAndroidHostTest -Daxiom.export.file=/tmp/axiom/classpaths.tsv \
  :shared:testAndroidHostTest axiomExportClasspath

axiom snapshot --repo . --witness-dir /tmp/axiom/witness --manifest /tmp/axiom/classpaths.tsv --out /tmp/axiom/golden.axg --target android
axiom pack --golden /tmp/axiom/golden.axg --out /tmp/axiom/golden.axb
```

After editing code or build logic, recompile and export a fresh manifest before selecting tests.

```bash
rm -f /tmp/axiom/pr-classpaths.tsv
./gradlew -I "$(axiom path export-init)" -Daxiom.manifest=/tmp/axiom/pr-classpaths.tsv \
  -Daxiom.export.tasks=:shared:testAndroidHostTest :shared:compileAndroidHostTestKotlin axiomExportClasspath
axiom select --repo . --golden /tmp/axiom/golden.axb --manifest /tmp/axiom/pr-classpaths.tsv --target android --out /tmp/axiom/selected.txt
axiom run --manifest /tmp/axiom/pr-classpaths.tsv --tests @/tmp/axiom/selected.txt
```

See the [Quick start](https://axiom-ci.web.app/quickstart/) and [CI & Merge Queue guide](https://axiom-ci.web.app/ci-and-merge-queue/) for Shadow Mode (`axiom verify`), Gradle-native filtering (`axiom-filter.init.gradle.kts`), warm local daemon mode (`axiom daemon`), and merge-queue checks (`axiom merge-check`).

## Scope, limits, and recommended rollout

- **Test coverage.** Axiom records JUnit 4 (including Robolectric) and JUnit Platform events. Keep TestNG and unvalidated engines such as Spock and Kotest in unfiltered Gradle jobs. A test absent from both the baseline and the verification data can go unnoticed.
- **Task discovery.** v0.11.0 uses a name filter. The development exporter discovers enabled Gradle `Test` tasks by type. Scope both exports with `-Daxiom.export.tasks` and keep the independent Gradle results next to the witnesses.
- **Execution.** Forked workers require Java 17 or newer. The development runner can write [per-task JUnit XML](docs/runner-workers.md). Use [Gradle filtering](website/pages/cli-reference.md#axiom-filterinitgradlekts) for Gradle listeners, HTML, JaCoCo or Gradle-specific filters. Coverage from a partial run covers only the tests executed.
- **Missed dependencies.** Axiom reruns tests marked `[UNSEALED]`, but some file and directory APIs, proxy annotations, shared state, external services and timing-dependent paths can escape recording. Use a Gradle-exported graph for dependencies added by binary convention plugins.
- **Rollout.** Run `axiom verify` alongside full CI and compare the recorded inventory with Gradle's own test results. Keep an independent full suite on main or nightly and revert to it if results disagree.

See [Selection model & limits](https://axiom-ci.web.app/soundness/) for the full breakdown and empirical audits.

The [development integration notes](docs/selection-integration.md) cover baseline migration, rollback, per-task rerun costs, optional performance features and local measurements. These changes require matching scripts, agent and CLI built from this branch. Recapture before enabling skips.

## Automatic baseline promotion after merges

The v0.11.0 reusable workflow invokes `aglose/axiom@main` internally. The development workflow pins its nested action. Check the revision before adopting it.

Use this workflow when setting up Axiom in a consuming repository. It refreshes the baseline on each push to the default branch. **Test inventory discovery is automatic.** Leave `inventory-command` unset unless you have a custom runner or a filtered suite.

Create `.github/workflows/axiom-main.yml`. Replace `main` with the default branch and the example tasks with the project's Gradle tasks. Keep only the suites the project runs.

```yaml
name: Refresh Axiom baselines
on:
  push:
    branches: [main]
permissions:
  contents: read
jobs:
  promote:
    uses: aglose/axiom/.github/workflows/promote.yml@v0.11.0
    with:
      suites: |
        [
          {"name":"host","mode":"promote","target":"android",
           "compile":":app:compileDebugUnitTestKotlin","tests":":app:testDebugUnitTest"},
          {"name":"device","mode":"apksim-promote","target":"android","variant":"debug",
           "compile":":app:assembleDebug :app:assembleDebugAndroidTest",
           "capture":"./ci/capture-apksim"}
        ]
```

- **JVM and Compose host tests** use `promote`. Supply compile and test tasks covering the whole suite. Omit `target` for a plain JVM project. Axiom checks Gradle's dry-run listing against recorded and selected IDs. If they disagree, it records the full suite.
- **APKSim UI and E2E tests** use `apksim-promote` with class-level recordings. Supply an executable capture script. It runs all tests when `AXIOM_FULL_CAPTURE=true`, otherwise passes the contents of `$AXIOM_FILTER` as one `-e class` argument. Write dependencies to `$AXIOM_FRESH_DEPS` and JUnit XML under `$AXIOM_XML`. For incremental runs, make APKSim available before discovery and build one matching app/test APK pair. If either is unavailable, Axiom requests a full capture and reads its XML.
- **PR jobs** should restore the cache for the PR's base SHA using the same suite name and runner OS. Follow the [cache restore example](website/pages/ci-and-merge-queue.md#automatic-promotion-after-merges). Run the full suite on a cache miss.

The first push or a missing parent cache triggers a full capture. Later pushes reuse dependencies for skipped tests and publish a new cache entry under the merged SHA. Failed validation leaves the previous baseline intact. For custom CI, see the [CLI commands and required artifacts](website/pages/cli-reference.md#incremental-baseline-promotion).

## PR pilot job

Stop the job if compilation fails. Old class files can otherwise make a changed module appear unchanged. The following example makes both `select` and `run` require a fresh successful build stamp.

```bash
rm -f .axiom/build-status.txt .axiom/classpaths.tsv      # a stale stamp must never vouch for this build
./gradlew \
  -I "$(axiom path build-status-init)" -Daxiom.buildStatus=$PWD/.axiom/build-status.txt \
  -I "$(axiom path export-init)" -Daxiom.manifest=$PWD/.axiom/classpaths.tsv \
  :app:compileDebugUnitTestKotlin :core:compileTestKotlin axiomExportClasspath \
  || exit $?    # stop here if Gradle fails: the stamp records the task graph, not every late failure

axiom select --repo . --golden .axiom/golden.axb --manifest .axiom/classpaths.tsv \
  --build-status .axiom/build-status.txt --out .axiom/selected.txt
axiom run --manifest .axiom/classpaths.tsv --tests @.axiom/selected.txt \
  --build-status .axiom/build-status.txt --lane all --stop-build-daemons
```

1. **Compile** the main and test classes with `axiom-build-status.init.gradle.kts`, in the same invocation that exports the manifest. `axiomExportClasspath` also builds what the tests read besides classes (`axiomPrepareTests`: runtime jars, R jars, resources), to refresh the inputs used by `axiom run`. The script writes a small stamp (`axiom-build-status 1`, `outcome=success|failure`, one `failedTask=` line per failed task) when the build finishes, also when Gradle reuses its configuration cache. Delete the stamp before Gradle runs: a crashed or killed Gradle writes none.
2. **Optionally stop the build daemons** (`axiom run --stop-build-daemons`): on a CI runner the Gradle daemon that just compiled keeps several GiB that the test workers can use instead.
3. **Select** with `--build-status`: exit code 3 if the stamp is missing, malformed, or says the build failed. Any failed task refuses, a test task included: without `--continue` Gradle compiles nothing after the first failure. So write the stamp from a compile-only invocation.
4. **Run** by lane. Classes that need the heavy worker (more heap than a normal worker, such as ArchUnit suites) are often the critical path of a PR, so run `--lane fast` in the PR job and `--lane heavy` as a parallel job; `--lane all` (the default) runs both in one job.

Keep an **independent nightly (or post-merge) full-suite job** on `main` that runs every test directly under Gradle with the shadow init script, checks it with `axiom verify` against the previous golden store (exit code `1` for missing skipped-test results, `2` if any skipped test failed — logged literally by the CLI as `P0 SOUNDNESS VIOLATION`), and snapshots and packs the new golden store that PR jobs restore.

With the GitHub Action, `mode: pr` does all four steps:

```yaml
jobs:
  axiom-pr:            # fast lane: gates the PR
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '21' }
      - uses: actions/cache/restore@v4          # golden store written by the nightly job
        id: baseline
        with:
          path: .axiom/golden.axb
          key: axiom-golden-${{ github.event.pull_request.base.sha }}
      - if: steps.baseline.outputs.cache-hit != 'true'
        run: ./gradlew :app:testDebugUnitTest :core:test
      - if: steps.baseline.outputs.cache-hit == 'true'
        uses: aglose/axiom@v0.11.0
        with:
          mode: pr
          compile-tasks: :app:compileDebugUnitTestKotlin :core:compileTestKotlin
          lane: fast
          run-args: --memory-budget 40g
  axiom-pr-heavy:      # heavy lane (ArchUnit): same steps, in parallel
    runs-on: ubuntu-24.04
    steps:
      # ... checkout, setup-java and cache restore as above. The fast job handles misses.
      - if: steps.baseline.outputs.cache-hit == 'true'
        uses: aglose/axiom@v0.11.0
        with:
          mode: pr
          compile-tasks: :app:compileDebugUnitTestKotlin :core:compileTestKotlin
          lane: heavy
```

`mode: pr` inputs: `gradle-command` (default `./gradlew`), `compile-tasks` (required), `gradle-args`, `manifest` (default `.axiom/classpaths.tsv`), `export-manifest` (default `true`: export in the compile invocation), `export-tasks` (default `axiomExportClasspath`), `build-status` (default `.axiom/build-status.txt`), `lane` (default `all`), `stop-build-daemons` (default `true`), `run-args`, `heavy-out`, `phase-log` (default `.axiom/phases.tsv`), `job-summary` (default `true`). It fails the step without selecting anything when Gradle fails (printing the stamp), and passes on the exit code of `axiom select` / `axiom run`.

New flags in v0.3.4:

| Flag | Command | Meaning |
|---|---|---|
| `--build-status <file>` | `select`, `run` | Refuse (exit 3) unless the stamp from `axiom-build-status.init.gradle.kts` says the build succeeded |
| `--lane all\|fast\|heavy` | `run` | Run every selected class, only those for normal workers, or only those for the heavy worker |
| `--stop-build-daemons` | `run` | Stop this job's Gradle daemons, Kotlin compile daemons and Gradle worker processes first, so their memory goes to test workers. Only processes of the same user in the same cgroup are stopped (on Linux; on macOS, all of the user's, including the IDE's), never a build that axiom runs inside, and inside a Gradle build no Kotlin daemon. Two runners that share one user and one cgroup stop each other's daemons, so don't turn it on there |
| `--memory-budget <size>` | `run` | Memory (`40g`, `6144m`) all test workers together may use, instead of the measured free memory |
| `--heavy-out <file>` | `select` (with `--manifest`) | Also write the selected tests that run on the heavy worker, one per line (empty when there are none) |
| `--memory-log-seconds <s>` | `run` | On Linux, log free memory and live workers this often during the run (default `30`, `0` turns it off) |
| `--isolated-retries <n>` | `run` | How many classes that failed after others may be rerun alone (default now scales with the run: at least 20, one per 25 classes) |

Exit codes: `0` success, `1` test failures, requested tests that did not run, incomplete verification or a usage error, `2` `axiom verify` found a skipped or unselected test that failed (printed literally by the CLI as `P0 SOUNDNESS VIOLATION`) or `axiom audit` found an incomplete witness, `3` the build status was refused, `4` `axiom select --manifest` selected a test that no exported test task runs.

## APKSim instrumentation tests

[The APKSim workflow](website/pages/cli-reference.md#apksim-baseline-selection-and-verification) pairs a dependency recording with a golden store, includes new tests from a current inventory, and produces an instrumentation filter and an optional JSON plan. Evaluate the decision against full-suite JUnit XML with `axiom apksim-verify`. Case and time budgets flag overages while preserving the entire plan, including required smoke tests.

## Where a job's time and memory go

The steps of a CI job outlive each other (the Gradle daemon that compiled still holds its heap while the test workers start), and the memory cgroup's high-water mark does not say which step set it. `axiom phase` runs a step unchanged and records its wall time, the resident memory of the job's processes by kind, and what is still held when it ends:

```bash
axiom phase --name capture  -- ./gradlew -I "$(axiom path shadow-init)" -Daxiom.witness.dir=.axiom/witness :app:testDebugUnitTest
axiom phase --name snapshot -- axiom snapshot --repo . --witness-dir .axiom/witness --out .axiom/golden.axg
axiom phase --name replay   -- axiom run --manifest .axiom/classpaths.tsv --golden .axiom/golden.axg --tests ALL --metrics-out .axiom/replay.metrics
axiom phase report          # or --format markdown >> "$GITHUB_STEP_SUMMARY"
```

`axiom run` prints each failure when it is final and, after its summary, a timeline: when the first failure was known, when the normal workers were done, when the last heavy (ArchUnit) class was done, and what the worker JVMs cost. `--metrics-out` writes the same numbers as `key=value` lines. One `--lane all` run therefore says what a fast-lane job and a heavy-lane job would each wait for. The GitHub Action records its steps this way and writes the table to the job summary. See [Measuring a job](https://axiom-ci.web.app/ci-and-merge-queue/) and `scripts/bench/phases.sh`, which measures all of it on a generated project.

Every requested id is accounted for: after its summary `axiom run` prints how many of the ids passed, failed, were skipped, were covered by their class, were duplicates or are on no classpath, so the number of selected tests can be squared with the number that ran. `--reconcile-out <file>` writes the outcome of each id as TSV, and `--strict-reconcile` fails the run if any id has none.

## Measurements at a glance

Results depend on compile share, suite size, hardware, and cache state. Selected measurements from real repositories and a reproducible fixture:

| Measurement | Scope & Version | Result |
|---|---|---|
| **Large-app nightly capture, snapshot & pack** | [Element X Android](https://github.com/element-hq/element-x-android/commit/79b83b25962c3c209395c9f0e85010cdece2ff1b) (4,895 tests, 4-CPU Linux container, `v0.11.0`) | `1,603 s` (`v0.10.0`) → **`387 s`** (**76%** cut) |
| **Six merged PRs (cold Gradle compile + select + run)** | Element X Android (4,895 tests, 4-CPU Linux container, `#47`) | Whole job cut **66–86%** (`332–544 s` → `72–157 s`); select + run cut **81–96%** (Gradle compile is most of what remains) |
| **207 deliberate breaking changes (7 batched rounds)** | Element X Android (4,895 tests, `#47`; Konsist excluded) | **6,820** new failures, **`0` missed** (see caveats in [Selection model & limits](https://axiom-ci.web.app/soundness/)) |
| **Reproducible job phases & lanes (`scripts/bench/phases.sh`)** | Generated 24-module + ArchUnit fixture (1,859 tests, 4 CPUs / 6 GiB Linux, `v0.4.1`) | Plain Gradle `26.1 s` vs default capture `37.0 s` (`29.0 s` `isolation=jvm`), snapshot+pack `0.4 s`; `--lane fast` `14.4 s` vs `--lane all` `37.8 s` |
| **50-mutation bytecode audit** | HomeSafe (3,679 tests across 9 KMP/Android modules, **`v0.1.1`**, per [docs/BENCHMARKS.md](docs/BENCHMARKS.md)) | **499 / 499** failures selected (**`0` missed** across `183,950` test runs; `98.8%` avg skipped on killing mutations) |
| **Binary store & local pure-JVM runs** | HomeSafe (3,679 pure-JVM tests, Apple Silicon, historical measurements excluding compilation) | `.axb` **`4.23 MB`** vs `144.33 MB` `.axg` (`34.2×` smaller; `109 ms` load + `0.26 ms` query); local `AxiomDaemon` `87 ms` (3 tests); full pure-JVM run `9.58 s` (`--in-process`) / `22.7 s` (forked) vs ~`45 s` Gradle |
| **Out-of-band Stage-1 commit replay** | `duckduckgo/Android` (206 modules, 25 commits) | **74.7%** avg modules skipped (`388 ms` plan) |

See [Benchmarks](https://axiom-ci.web.app/benchmarks/) and [Selection model & limits](https://axiom-ci.web.app/soundness/) for full methodology, matched Element X / Greenlight local measurements, and caveats.

## How it works

[![Axiom architecture](docs/architecture.svg)](https://axiom-ci.web.app/how-it-works/)

1. **Plan the build.** Before compiling, Axiom estimates the affected modules from the diff and Gradle project graph. Supply a resolved graph with `--graph` if convention plugins add dependencies. In the development Action, automatic scoped preparation applies only when `baseline-name` is listed in `validated-suites`. Other suites prepare the full build.
2. **Record dependencies.** During capture the JVM agent observes methods, class initialization, resource keys, task environments and test declarations. These records are called witnesses. By default up to four test classes share a capture JVM. A test inherits earlier activity in that JVM, so it may rerun after an unrelated change. Set `-Daxiom.classesPerJvm=1` to trade a slower capture for more precise selection.
3. **Select and run.** Axiom compares the current build with the baseline. Tests with changed dependencies, previous failures or an `[UNSEALED]` record run again. Use forked workers for CI, the warm daemon for small local runs, or Gradle for its reporting and filtering features.

4. **CI verification.** Compare selected tests with recorded outcomes using `axiom verify`. For merge queues, `axiom merge-check` compares unsigned PR results with the changes you supply. See [merge queue limitations](website/pages/ci-and-merge-queue.md#phase-3-merge-queue-checks-axiom-merge-check).

## Repository layout

- **`jvm/axiom-boot`** — Zero-dependency Bootstrap-ClassLoader probe bridge (`AxiomProbes`), safe across Robolectric `SandboxClassLoader` boundaries.
- **`jvm/axiom-agent`** — Shaded ASM bytecode agent, canonical semantic hasher, Stage-1 planner, `.axb`/`.axd` binary store, `AxiomRunner`, `AxiomDaemon`, `CommitReplayOracle`, and `MergeQueueVerifier`.
- **`jvm/axiom-dsl`** — Opt-in hermetic testing primitives (`@UnitProof` JUnit 5 annotation, `AxiomClock`, `AxiomFakes` zero-ByteBuddy interface fakes).
- **`crates/axiom-cli`** — Zero-dependency native Rust CLI (`axiom`) with built-in JVM `.class` parser, multi-composite discovery, `axiom phase` profiler, and JVM delegation.
- **`gradle/`** — Stateless `gradle.lifecycle.beforeProject` init scripts (compatible with Gradle 9.x Isolated Projects & Configuration Cache), and `axiom-build-status.init.gradle.kts`, which records whether the compile succeeded (Gradle 8.1+, Configuration Cache compatible).
- **`scripts/bench/`** — `gen-fixture.py` generates a multi-module JUnit 4 project with an ArchUnit class; `phases.sh` measures every step of an Axiom job on it; `medians.py` prints the medians of several runs. [Matched Gradle and Greenlight benchmarks](website/pages/benchmarks.md#4-matched-gradle-and-greenlight-measurements) include reproduction commands for a public checkout.
- **`website/`** — Documentation site source published at [axiom-ci.web.app](https://axiom-ci.web.app).
- **`Formula/axiom.rb`** — Homebrew formula, regenerated by the release workflow for every tag and synced to `aglose/homebrew-tap`.

## Building from source

Requires JDK 21+ and Rust 1.80+ (for the native CLI):

```bash
git clone https://github.com/aglose/axiom && cd axiom
gradle -p jvm test shadowJar :jvm:axiom-dsl:jar
cargo test --manifest-path crates/axiom-cli/Cargo.toml
cargo build --release --manifest-path crates/axiom-cli/Cargo.toml
```

## License

Apache License 2.0 — see [LICENSE](LICENSE). Provided as is, with no warranty.
