# Axiom

[![ci](https://github.com/aglose/axiom/actions/workflows/ci.yml/badge.svg)](https://github.com/aglose/axiom/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/aglose/axiom)](https://github.com/aglose/axiom/releases)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

**100% sound, deterministic test selection and sub-second execution for Kotlin, Java, and Android Gradle monorepos — zero build-file edits.**

Unlike probabilistic test selectors (such as Develocity Predictive Test Selection), Axiom records exact bytecode witnesses per test (`M:` methods, `H:` vtables + `<clinit>`, `R:` per-key XML resources, `ENV:` manifests & assets, `TDECL:` newly added tests), conservatively taint-seals external I/O and reflection, and executes only impacted tests in an isolated Leyden AOT JVM runner or warm local daemon.

**Full documentation, benchmarks, soundness proof, and CLI reference: [axiom-ci.web.app](https://axiom-ci.web.app)**

[Set up automatic baseline promotion after merges](#automatic-baseline-promotion-after-merges) for JVM and APKSim tests with built-in inventory discovery.

## Quick start

Install via Homebrew (macOS Apple Silicon & Linux x86_64):

```bash
brew install aglose/tap/axiom
```

Or install the release tarball directly:

```bash
mkdir -p ~/.local/axiom ~/.local/bin && \
curl -fsSL https://github.com/aglose/axiom/releases/download/v0.10.0/axiom-v0.10.0-aarch64-apple-darwin.tar.gz | tar -xz -C ~/.local/axiom && \
ln -sf ~/.local/axiom/bin/axiom ~/.local/bin/axiom
```

Run an instant zero-build commit-impact audit on any Gradle monorepo (including multi-composite `includeBuild` repos):

```bash
axiom composites --repo /path/to/repo
axiom replay --repo /path/to/repo --commits 50
```

Capture baseline witnesses with **zero changes to `build.gradle.kts`** (100% Gradle Configuration Cache & Isolated Projects compliant):

```bash
./gradlew \
  -Daxiom.home="$(axiom path home)" \
  -I "$(axiom path shadow-init)" \
  -I "$(axiom path export-init)" \
  -Daxiom.witness.dir=/tmp/axiom/witness \
  -Daxiom.export.file=/tmp/axiom/classpaths.tsv \
  :shared:testAndroidHostTest axiomExportClasspath

axiom snapshot --repo . --witness-dir /tmp/axiom/witness --manifest /tmp/axiom/classpaths.tsv --out /tmp/axiom/golden.axg --target android
axiom pack --golden /tmp/axiom/golden.axg --out /tmp/axiom/golden.axb
```

After any code or build-logic edit, recompile and re-export a fresh manifest before selecting and running only proven-impacted tests:

```bash
rm -f /tmp/axiom/pr-classpaths.tsv
./gradlew -I "$(axiom path export-init)" -Daxiom.manifest=/tmp/axiom/pr-classpaths.tsv \
  :shared:compileAndroidHostTestKotlin axiomExportClasspath
axiom select --repo . --golden /tmp/axiom/golden.axb --manifest /tmp/axiom/pr-classpaths.tsv --target android --out /tmp/axiom/selected.txt
axiom run --manifest /tmp/axiom/pr-classpaths.tsv --tests @/tmp/axiom/selected.txt
```

See the [Quick start](https://axiom-ci.web.app/quickstart/) and [CI & Merge Queue guide](https://axiom-ci.web.app/ci-and-merge-queue/) for Shadow Mode (`axiom verify`), warm daemon mode (`axiom daemon`), and merge-queue proof reuse (`axiom merge-check`).

## Automatic baseline promotion after merges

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
    uses: aglose/axiom/.github/workflows/promote.yml@v0.10.0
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

## PR pilot job (v0.3.4)

A PR job that gates on Axiom has four steps, and it must **fail closed**: if the compile fails (a real error, or a flaky KSP/kapt task), the class directories still hold the previous build's classes, `axiom select` sees no change in the edited module, and the tests that should run are skipped. The build-status init script records the outcome of the compile, and `select` / `run` refuse to work without a successful one.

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
  --build-status .axiom/build-status.txt --lane fast --stop-build-daemons
```

1. **Compile** the main and test classes with `axiom-build-status.init.gradle.kts`, in the same invocation that exports the manifest. `axiomExportClasspath` also builds what the tests read besides classes (`axiomPrepareTests`: runtime jars, R jars, resources), so `axiom run` never tests an older build's jars. The script writes a small stamp (`axiom-build-status 1`, `outcome=success|failure`, one `failedTask=` line per failed task) when the build finishes, also when Gradle reuses its configuration cache. Delete the stamp before Gradle runs: a crashed or killed Gradle writes none.
2. **Optionally stop the build daemons** (`axiom run --stop-build-daemons`): on a CI runner the Gradle daemon that just compiled keeps several GiB that the test workers can use instead.
3. **Select** with `--build-status`: exit code 3 if the stamp is missing, malformed, or says the build failed. Any failed task refuses, a test task included: without `--continue` Gradle compiles nothing after the first failure. So write the stamp from a compile-only invocation.
4. **Run** by lane. Classes that need the heavy worker (more heap than a normal worker, such as ArchUnit suites) are often the critical path of a PR, so run `--lane fast` in the PR job and `--lane heavy` as a parallel job; `--lane all` (the default) runs both in one job.

Keep a **nightly job** on `main` that runs the full suite under Gradle with the shadow init script, checks it with `axiom verify` against the previous golden store (exit code 1 for missing skipped-test results, 2 if any skipped test failed), and snapshots and packs the new golden store the PR jobs restore.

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
        with:
          path: .axiom/golden.axb
          key: axiom-golden-${{ github.sha }}
          restore-keys: axiom-golden-
      - uses: aglose/axiom@v0.10.0
        with:
          mode: pr
          compile-tasks: :app:compileDebugUnitTestKotlin :core:compileTestKotlin
          lane: fast
          run-args: --memory-budget 40g
  axiom-pr-heavy:      # heavy lane (ArchUnit): same steps, in parallel
    runs-on: ubuntu-24.04
    steps:
      # ... checkout, setup-java and cache restore as above ...
      - uses: aglose/axiom@v0.10.0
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

Exit codes: `0` success, `1` test failures, requested tests that did not run, incomplete verification or a usage error, `2` `axiom verify` found soundness violations or `axiom audit` an incomplete witness, `3` the build status was refused, `4` `axiom select --manifest` selected a test that no exported test task runs.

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

## At a glance

Measured on HomeSafe (3,679 unit tests across 9 KMP/Android modules, JDK 25 Apple Silicon) and 5 additional real-world Android monorepos:

| Metric | Gradle Baseline | Axiom `v0.3.0` | Gain |
|---|---|---|---|
| **Typical PR (3 selected tests)** | ~3–45 s | **335 ms** (Leyden AOT) / **87 ms** (daemon) | **>98% faster** |
| **Full Pure-JVM Suite (3,679 tests, 0 skipped)** | ~45 s | **9.58 s** (`--in-process`) / **22.7 s** (forked workers) | **2–4.7× faster** |
| **Selection Query (`.axb` store)** | ~1.5 s text scan | **109 ms** load + **0.26 ms** BitSet query | **34.2× smaller** (`4.23 MB`) |
| **50-Mutation Soundness Audit** | Probabilistic (~1–5% miss) | **499 / 499 failures caught (`0` missed)** | **100.00% recall** (`98.8%` skipped) |
| **Large Monorepo Compile Skip** | 206 / 206 modules | **74.7% avg modules skipped** (`duckduckgo/Android`) | **`388 ms`** Stage-1 plan |

See [Benchmarks](https://axiom-ci.web.app/benchmarks/) and [Soundness Proof](https://axiom-ci.web.app/soundness/) for the complete 6-repo validation matrix and 183,950-test mutation audit.

## How it works

[![Axiom architecture](docs/architecture.svg)](https://axiom-ci.web.app/how-it-works/)

1. **Stage 1 — Out-of-band pre-compile planner:** Parses single-root and rootless multi-composite `settings.gradle(.kts)` and `build.gradle(.kts)` graphs in milliseconds (no Gradle invocation) to skip unaffected modules before compiling.
2. **Stage 2 — Exact bytecode witness agent (`axiom-boot` + `axiom-agent`):** A 308 KB shaded ASM agent hooks JUnit 4 `RunNotifier`, JUnit 5 `TestExecutionListener`, and Robolectric 4.x `SandboxClassLoader` automatically. Every test records canonical SHA-256 atoms for executed methods (`M:`), class hierarchy + vtable + `<clinit>` (`H:`), per-key XML resources (`R:`), manifests & binary assets (`ENV:`), and new `@Test` declarations (`TDECL:`). A witness also covers code that ran before the test started (test-instance field initializers, `@BeforeAll`) and the code that computed values the test only reads: static initializers, `by lazy` initializers and memoized statics filled by an earlier test in the same JVM. By default each test class is recorded in a JVM of its own, and a witness also holds everything that ran before it there, so a value an earlier test left in a map, a library cache or a system property is covered too (`-Daxiom.isolation=jvm` turns this off for a faster capture). Reflection by name, `ServiceLoader`, classpath resources and file reads are recorded as exact lookups; tests whose lookups cannot be tracked (`System.getenv`, generated resources, files outside the repository) are marked `[UNSEALED]` and never skipped.
3. **Stage 3 — Warm isolated execution (`AxiomRunner` & `AxiomDaemon`):** Bypasses Gradle `Test` task overhead using per-worker isolated `URLClassLoader` pools, LPT test-class sharding, JDK 25 Project Leyden `-XX:AOTCache`, and an optional resident HTTP daemon (`87 ms` warm runs).
4. **CI Shadow Mode & Merge-Queue Verifier:** Deploy in zero-risk Shadow Mode with `axiom verify` (exits non-zero if any skipped test ever fails in CI), then reuse disjoint PR proofs across merge-queue batches with `axiom merge-check`.

## Repository layout

- **`jvm/axiom-boot`** — 5.3 KB zero-dependency Bootstrap-ClassLoader probe bridge (`AxiomProbes`), safe across Robolectric `SandboxClassLoader` boundaries.
- **`jvm/axiom-agent`** — 308 KB shaded ASM bytecode agent, canonical semantic hasher, Stage-1 planner, `.axb`/`.axd` binary store, `AxiomRunner`, `AxiomDaemon`, `CommitReplayOracle`, and `MergeQueueVerifier`.
- **`jvm/axiom-dsl`** — Opt-in hermetic testing primitives (`@UnitProof`, `AxiomClock`, `AxiomFakes` zero-ByteBuddy interface fakes).
- **`crates/axiom-cli`** — Zero-dependency native Rust CLI (`axiom`) with built-in JVM `.class` parser, multi-composite discovery, and seamless JVM delegation.
- **`gradle/`** — Stateless `gradle.lifecycle.beforeProject` init scripts (100% Gradle 9.x Isolated Projects & Configuration Cache compliant), and `axiom-build-status.init.gradle.kts`, which records whether the compile succeeded (Gradle 8.1+, Configuration Cache compliant).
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
