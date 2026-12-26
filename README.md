# Axiomatic

[![ci](https://github.com/aglose/axiomatic/actions/workflows/ci.yml/badge.svg)](https://github.com/aglose/axiomatic/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/aglose/axiomatic)](https://github.com/aglose/axiomatic/releases)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

**Which tests should you rerun after a change?**

Axiomatic (formerly Axiom) selects JVM tests for Kotlin, Java, and Android Gradle projects. It records the methods, files and resources each test uses during a baseline run. After an edit, it compares the new build with those records to decide which tests to rerun. You can run the selection in Gradle, in Axiomatic's forked JVMs, or in a warm local daemon.

**Start in shadow mode.** Axiomatic can miss dependencies. Compare its decisions with a full Gradle run before using selection in CI.

[Documentation](https://axiom-ci.web.app) · [Selection limits](https://axiom-ci.web.app/soundness/) · [Benchmarks](#measurements) · [Changelog](https://axiom-ci.web.app/changelog/)

## What it supports

| | |
|---|---|
| **Selected test by test** | JUnit 4 (Robolectric included), JUnit 5, Vintage, ArchUnit |
| **Selected by class** | TestNG, Spock, Kotest. `axiomatic run` does not run TestNG: use the Gradle filter |
| **Run in full by the Gradle filter** | Tasks with other engines (jqwik, Cucumber), JUnit `@Suite` classes, or TestNG classes that depend on each other |
| **Always selected** | Test methods that overlap in time in one JVM, and tests that use something Axiomatic cannot track |
| **Build** | Gradle: CI uses 8.14.2 with JDK 21. The command line tools need JDK 17 or newer. [Maven](website/pages/maven.md) is experimental |
| **Android device tests** | [APKSim recordings](website/pages/cli-reference.md#apksim-baseline-selection-and-verification) |
| **Systems** | macOS on Apple silicon, Linux on x86-64 |

## Quick start

**Upgrading from Axiom?** Existing scripts can keep using `axiom`. Keep `-Daxiom.*`, `AXIOM_*`, and `.axiom/` unchanged. **Update GitHub Actions** to `aglose/axiomatic` in both direct calls and reusable workflow paths. GitHub does not redirect Action calls. [See the migration steps](website/pages/ci-and-merge-queue.md#repository-rename). The rename alone does not require a new baseline.

Releases through v0.13.0 use `brew install aglose/tap/axiom` and the `axiom` command. For the renamed release, install via Homebrew on macOS Apple Silicon or Linux x86_64.

```bash
brew install aglose/tap/axiomatic
```

Or install the release tarball directly:

```bash
mkdir -p ~/.local/axiomatic ~/.local/bin && \
curl -fsSL https://github.com/aglose/axiomatic/releases/download/v0.13.0/axiom-v0.13.0-aarch64-apple-darwin.tar.gz | tar -xz -C ~/.local/axiomatic && \
ln -sf ~/.local/axiomatic/bin/axiom ~/.local/bin/axiomatic
```

Estimate the impact of recent commits without starting Gradle.

```bash
axiomatic composites --repo /path/to/repo
axiomatic replay --repo /path/to/repo --commits 50
```

Capture witnesses with Gradle init scripts. Use a fresh directory for each capture. Name the same tasks for the capture and the export.

```bash
./gradlew \
  -Daxiom.home="$(axiomatic path home)" \
  -I "$(axiomatic path shadow-init)" \
  -I "$(axiomatic path export-init)" \
  -Daxiom.witness.dir=/tmp/axiom/witness \
  -Daxiom.export.tasks=:shared:testAndroidHostTest -Daxiom.export.file=/tmp/axiom/classpaths.tsv \
  :shared:testAndroidHostTest axiomExportClasspath

axiomatic snapshot --repo . --witness-dir /tmp/axiom/witness --manifest /tmp/axiom/classpaths.tsv --out /tmp/axiom/golden.axg --target android
axiomatic pack --golden /tmp/axiom/golden.axg --out /tmp/axiom/golden.axb
```

After editing code or build logic, recompile and export a fresh manifest before selecting tests.

```bash
rm -f /tmp/axiom/pr-classpaths.tsv
./gradlew -I "$(axiomatic path export-init)" -Daxiom.manifest=/tmp/axiom/pr-classpaths.tsv \
  -Daxiom.export.tasks=:shared:testAndroidHostTest :shared:compileAndroidHostTestKotlin axiomExportClasspath
axiomatic select --repo . --golden /tmp/axiom/golden.axb --manifest /tmp/axiom/pr-classpaths.tsv --target android --out /tmp/axiom/selected.txt
axiomatic run --manifest /tmp/axiom/pr-classpaths.tsv --tests @/tmp/axiom/selected.txt
```

`axiomatic run` can write JUnit XML (`--junit-xml`). For HTML reports, coverage or TestNG, run the selection in Gradle with [`axiom-filter.init.gradle.kts`](website/pages/cli-reference.md#axiom-filterinitgradlekts). The [Quick start](https://axiom-ci.web.app/quickstart/) explains each step.

Use the CLI, the agent and the init scripts of one release. Upgrades can need a new baseline: the [changelog](https://axiom-ci.web.app/changelog/) says so.

## Limits and recommended rollout

- **Missed dependencies.** Axiomatic sees what instrumented code does. Native code, external services, state shared between processes, and paths that a test takes only sometimes can escape it.
- **Rollout.** Run `axiomatic verify` next to your full CI job first. `scripts/shadow-scorecard.py` adds up those runs over many pull requests. Then turn selection on one suite at a time.
- **Safety net.** Keep an independent full run on the main branch or every night, and go back to it if results disagree. The action has a `full-suite` switch for that.
- **When it does not pay.** A suite of a few seconds, or one where most tests always run, gains nothing. A change to a shared class can select most tests.

[Selection model and limits](https://axiom-ci.web.app/soundness/) has the details and the audits.

## In CI

### Refresh the baseline after merges

Use the same release tag for the reusable workflow and every `aglose/axiomatic` step: they share the format of the cached baseline.

This workflow refreshes the baseline on each push to the default branch. **Test inventory discovery is automatic.** Leave `inventory-command` unset unless you have a custom runner or a filtered suite.

Create `.github/workflows/axiom-main.yml`. Replace `main` with the default branch and the example tasks with the project's Gradle tasks. Keep only the suites the project runs.

```yaml
name: Refresh Axiomatic baselines
on:
  push:
    branches: [main]
permissions:
  contents: read
jobs:
  promote:
    uses: aglose/axiomatic/.github/workflows/promote.yml@v0.13.0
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

- **JVM and Compose host tests** use `promote`. Supply compile and test tasks covering the whole suite. Omit `target` for a plain JVM project. Axiomatic checks Gradle's dry-run listing against recorded and selected IDs. If they disagree, it records the full suite.
- **APKSim UI and E2E tests** use `apksim-promote` with class-level recordings. Supply an executable capture script. It runs all tests when `AXIOM_FULL_CAPTURE=true`, otherwise passes the contents of `$AXIOM_FILTER` as one `-e class` argument. Write dependencies to `$AXIOM_FRESH_DEPS` and JUnit XML under `$AXIOM_XML`. For incremental runs, make APKSim available before discovery and build one matching app/test APK pair. If either is unavailable, Axiomatic requests a full capture and reads its XML.
- **PR jobs** should restore the baseline of the PR's base SHA with `mode: restore-baseline` and the same suite name. Follow the [example](website/pages/ci-and-merge-queue.md#automatic-promotion-after-merges). Run the full suite on a cache miss.

The first push or a missing parent cache triggers a full capture. Later pushes reuse dependencies for skipped tests and publish a new cache entry under the merged SHA. Failed validation leaves the previous baseline intact. For custom CI, see the [CLI commands and required artifacts](website/pages/cli-reference.md#incremental-baseline-promotion).

### Pull requests

`mode: pr` compiles, selects and runs the affected tests. Without a baseline it runs `test-tasks` in full.

```yaml
jobs:
  axiom-pr:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '21' }
      - uses: aglose/axiomatic@v0.13.0
        with:
          mode: restore-baseline
          baseline-name: host
          baseline-revision: ${{ github.event.pull_request.base.sha }}
      - uses: aglose/axiomatic@v0.13.0
        with:
          mode: pr
          target: android
          golden: .axiom/promote-host/golden.axb
          baseline-revision: ${{ github.event.pull_request.base.sha }}
          full-suite: ${{ vars.AXIOM_FULL_SUITE == 'true' }}
          test-tasks: :app:testDebugUnitTest
          compile-tasks: :app:compileDebugUnitTestKotlin
```

The [CI guide](https://axiom-ci.web.app/ci-and-merge-queue/) also covers:

- shadow verification, rollback and recovery;
- the same steps without the action, and splitting a selection over several machines;
- merge queues: `merge-check` reuses a pull request's results only where neither another pull request nor main changed what the test ran. It can require that GitHub signed those results. The example has not run in a live merge queue yet;
- measuring where a job's time and memory go, with `axiomatic phase`.

[`action.yml`](action.yml) lists every input, the [CLI reference](https://axiom-ci.web.app/cli-reference/) every command, flag and exit code.

## Measurements

They are from specific projects and versions. Yours depend on how much of a job is compiling, the suite and the machine.

| What | Where | Result |
|---|---|---|
| Six merged pull requests, whole jobs with cold Gradle | [Element X Android](https://github.com/element-hq/element-x-android/commit/79b83b25962c3c209395c9f0e85010cdece2ff1b), 4,895 tests, 4-CPU Linux container, `#47` | 332 to 544 s → 72 to 157 s |
| Nightly recording, snapshot and pack | the same, `v0.11.0` | 1,603 s (`v0.10.0`) → 387 s |
| Eight commits that select about 660 of 2,350 tests, run in Gradle | mockito-core, shared Mac, `v0.12.0` | 37.6 s → 13.1 s, compiling not included. Four other commits selected every test |
| Suite of 1.5 s | json-path, the same | no gain |
| 207 breaking changes in seven rounds | Element X Android, `#47` | 6,820 new failures, none missed |
| 39 isolated changes and 20 real commits | json-path and mockito-core, `v0.12.0` | 732 new failures. One was missed at first, none after the fix. The isolated changes were repeated with `v0.12.1`: none missed |
| 50 bytecode mutations | HomeSafe, 3,679 tests, `v0.1.1` | 499 failures, none missed |

An audit only speaks for the changes it made: read [what these do not show](docs/EVIDENCE.md) with them. There is no comparison with Develocity Predictive Test Selection. [Benchmarks](https://axiom-ci.web.app/benchmarks/) has the methods and more results.

## How it works

[![Axiomatic architecture](docs/architecture.svg)](https://axiom-ci.web.app/how-it-works/)

1. **Record.** A JVM agent observes the methods, class initializers, files, resources and services that each test uses. By default up to four test classes share a JVM, and a test inherits what ran before it there, so it may rerun after an unrelated change. `-Daxiom.classesPerJvm=1` is more precise and slower.
2. **Select.** Axiomatic compares the compiled classes, resources and test tasks of the new build with the baseline. Tests with a changed dependency, new tests, earlier failures and tests marked `[UNSEALED]` run.
3. **Run.** Use forked workers in CI, the warm daemon for small local runs, or Gradle for its reports and filters.
4. **Plan the build (optional).** Before compiling, `axiomatic stage1` can estimate which modules a change affects. The action uses this only for suites that you list as validated.

## Repository layout

- **`jvm/axiom-boot`** — Zero-dependency Bootstrap-ClassLoader probe bridge (`AxiomProbes`), safe across Robolectric `SandboxClassLoader` boundaries.
- **`jvm/axiom-agent`** — Shaded ASM bytecode agent, canonical semantic hasher, Stage-1 planner, `.axb`/`.axd` binary store, `AxiomRunner`, `AxiomDaemon`, `CommitReplayOracle`, and `MergeQueueVerifier`.
- **`jvm/axiom-maven`** — Experimental Maven extension for Surefire and Failsafe.
- **`jvm/axiom-dsl`** — Opt-in hermetic testing primitives (`@UnitProof` JUnit 5 annotation, `AxiomClock`, `AxiomFakes` zero-ByteBuddy interface fakes).
- **`crates/axiom-cli`** — Zero-dependency native Rust CLI (`axiomatic`, also available as `axiom`) with built-in JVM `.class` parser, multi-composite discovery, `axiomatic phase` profiler, and JVM delegation.
- **`gradle/`** — Stateless `gradle.lifecycle.beforeProject` init scripts (compatible with Gradle 9.x Isolated Projects & Configuration Cache), and `axiom-build-status.init.gradle.kts`, which records whether the compile succeeded (Gradle 8.1+, Configuration Cache compatible).
- **`scripts/bench/`** — `gen-fixture.py` generates a multi-module JUnit 4 project with an ArchUnit class; `phases.sh` measures every step of an Axiomatic job on it; `medians.py` prints the medians of several runs. [Matched Gradle and Greenlight benchmarks](website/pages/benchmarks.md#4-matched-gradle-and-greenlight-measurements) include reproduction commands for a public checkout.
- **`scripts/audit/`** — Checks the selection on pinned public projects against full Gradle runs.
- **`website/`** — Documentation site source published at [axiom-ci.web.app](https://axiom-ci.web.app).
- **`Formula/`** — The release workflow generates the `axiomatic` and legacy `axiom` formulas for stable tags and syncs them to `aglose/homebrew-tap`.

See also the [roadmap status](docs/ROADMAP.md) and [how to contribute](CONTRIBUTING.md), which has the steps for a failing test that was skipped.

## Building from source

Requires JDK 21+ and Rust 1.80+ (for the native CLI):

```bash
git clone https://github.com/aglose/axiomatic && cd axiomatic
gradle :jvm:axiom-boot:jar :jvm:axiom-agent:shadowJar :jvm:axiom-dsl:jar :jvm:axiom-maven:jar
cargo test --manifest-path crates/axiom-cli/Cargo.toml
cargo build --release --manifest-path crates/axiom-cli/Cargo.toml
```

## License

Apache License 2.0 — see [LICENSE](LICENSE). Provided as is, with no warranty.
