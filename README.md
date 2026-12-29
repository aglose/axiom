# Axiomatic

[![ci](https://github.com/aglose/axiomatic/actions/workflows/ci.yml/badge.svg)](https://github.com/aglose/axiomatic/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/aglose/axiomatic)](https://github.com/aglose/axiomatic/releases)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

**Axiomatic selects and runs affected JVM tests for Kotlin, Java and Android on Gradle.** It records the methods, files and resources each test uses, then compares that recording with your next build. It’s free under [Apache 2.0](LICENSE), including for private projects.

[**Explore Axiomatic**](https://axiom-ci.web.app/) · [Quick start](https://axiom-ci.web.app/quickstart/) · [Roadmap](https://axiom-ci.web.app/#roadmap) · [Changelog](https://axiom-ci.web.app/changelog/)

## Measurements

**66–86% less CI time** across six replayed Element X Android PRs with 4,895 tests and cold Gradle. Whole jobs fell from 332–544 seconds to 72–157 seconds, including compilation. A 1.5-second json-path suite saw no gain. [Compare all six runs](https://axiom-ci.web.app/#benchmarks) or [read the methodology](https://axiom-ci.web.app/benchmarks/).

## How it works

- **Select from one recording.** Axiomatic can pick individual JUnit tests without training on build history. New tests, previous failures and tests marked `[UNSEALED]` run again. [What Axiomatic tracks](https://axiom-ci.web.app/how-it-works/)
- **Validate the merge queue.** The GitHub Action can verify signed PR results, check for changes from other PRs and main, and rerun affected tests on the compiled merge. Missing or rejected evidence triggers a full run. The example has only run against a simulated queue. [Try the example](https://axiom-ci.web.app/#queue)
- **Check decisions in shadow mode.** Start with `axiomatic verify` alongside full CI. Native calls, external state and rarely taken branches can escape tracking. Keep an independent full run on main or nightly. [Selection limits and audits](https://axiom-ci.web.app/soundness/)

[Compare Axiomatic with Develocity PTS](https://axiom-ci.web.app/#comparison) for differences in selection, result reuse and pricing. Axiomatic needs no paid license or selection server.

## Quick start

**Upgrading from Axiom?** Existing scripts can keep using `axiom`. Keep `-Daxiom.*`, `AXIOM_*`, and `.axiom/` unchanged. **Update GitHub Actions** to `aglose/axiomatic` in both direct calls and reusable workflow paths. GitHub does not redirect Action calls. [See the migration steps](website/pages/ci-and-merge-queue.md#repository-rename). The rename alone does not require a new baseline.

On Apple silicon macOS or x86-64 Linux with JDK 17+, estimate which modules recent commits affected without starting Gradle.

```bash
brew install aglose/tap/axiomatic
axiomatic replay --repo . --commits 50
```

Follow the [full setup](https://axiom-ci.web.app/quickstart/) to capture a baseline with Gradle init scripts, recompile after an edit and run the selection. No build-file changes required. See [other installation methods](https://axiom-ci.web.app/installation/) and the [CLI reference](https://axiom-ci.web.app/cli-reference/).

## What it supports

| | |
|---|---|
| **Selected test by test** | JUnit 4 (Robolectric included), JUnit 5, Vintage, ArchUnit |
| **Selected by class** | TestNG, Spock, Kotest. `axiomatic run` does not run TestNG: use the Gradle filter |
| **Run in full by the Gradle filter** | Tasks with other engines (jqwik, Cucumber), JUnit `@Suite` classes, or TestNG classes that depend on each other |
| **Always selected** | Test methods that overlap in time in one JVM, and tests Axiomatic marks as having untracked inputs |
| **Build** | Gradle: CI uses 8.14.2 with JDK 21. The command line tools need JDK 17 or newer. [Maven](website/pages/maven.md) is experimental |
| **Android device tests** | [Run full APKSim suites in a local loop](docs/android-pipeline.md#repeat-a-check-after-each-edit), [reuse main-branch outputs](docs/android-pipeline.md#share-main-branch-outputs-across-local-agents) or [select from recordings](website/pages/cli-reference.md#apksim-baseline-selection-and-verification) |
| **Systems** | macOS on Apple silicon, Linux on x86-64 |

## In CI

Use the same release for the CLI, agent, init scripts and Actions. [Refresh the baseline after merges and restore it for each PR](https://axiom-ci.web.app/ci-and-merge-queue/#automatic-promotion-after-merges). Turn on selection one verified suite at a time. Set `full-suite: true` to roll back.

For Android instrumentation tests, try the [optional headless APKSim recipes for one machine or existing CI shards](website/pages/ci-and-merge-queue.md#optional-headless-apksim-checks). Each job checks its full suites. Class sharding is opt-in and leaves the promotion workflow unchanged.

<details>
<summary>Example GitHub Actions workflows</summary>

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
    uses: aglose/axiomatic/.github/workflows/promote.yml@v0.17.0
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
      - uses: aglose/axiomatic@v0.17.0
        with:
          mode: restore-baseline
          baseline-name: host
          baseline-revision: ${{ github.event.pull_request.base.sha }}
      - uses: aglose/axiomatic@v0.17.0
        with:
          mode: pr
          target: android
          golden: .axiom/promote-host/golden.axb
          baseline-revision: ${{ github.event.pull_request.base.sha }}
          full-suite: ${{ vars.AXIOM_FULL_SUITE == 'true' }}
          test-tasks: :app:testDebugUnitTest
          compile-tasks: :app:compileDebugUnitTestKotlin
```

[Signed merge queue workflow](https://axiom-ci.web.app/ci-and-merge-queue/#signed-pull-request-results) · [All action inputs](action.yml)

</details>

<details>
<summary>Repository layout</summary>

- **`jvm/axiom-boot`** — Zero-dependency Bootstrap-ClassLoader probe bridge (`AxiomProbes`), safe across Robolectric `SandboxClassLoader` boundaries.
- **`jvm/axiom-agent`** — Shaded ASM bytecode agent, canonical semantic hasher, Stage-1 planner, `.axb`/`.axd` binary store, `AxiomRunner`, `AxiomDaemon`, `CommitReplayOracle`, and `MergeQueueVerifier`.
- **`jvm/axiom-maven`** — Experimental Maven extension for Surefire and Failsafe.
- **`jvm/axiom-dsl`** — Opt-in hermetic testing primitives (`@UnitProof` JUnit 5 annotation, `AxiomClock`, `AxiomFakes` zero-ByteBuddy interface fakes).
- **`crates/axiom-cli`** — Zero-dependency native Rust CLI (`axiomatic`, also available as `axiom`) with built-in JVM `.class` parser, multi-composite discovery, `axiomatic phase` profiler, and JVM delegation.
- **`gradle/`** — Stateless `gradle.lifecycle.beforeProject` init scripts (compatible with Gradle 9.x Isolated Projects & Configuration Cache), and `axiom-build-status.init.gradle.kts`, which records whether the compile succeeded (Gradle 8.1+, Configuration Cache compatible).
- **`scripts/bench/`** — `gen-fixture.py` generates a multi-module JUnit 4 project with an ArchUnit class; `phases.sh` measures every step of an Axiomatic job on it; `medians.py` prints the medians of several runs. [Matched Gradle and Greenlight benchmarks](website/pages/benchmarks.md#4-matched-gradle-and-greenlight-measurements) include reproduction commands for a public checkout.
- **`scripts/audit/`** — Checks the selection on pinned public projects against full Gradle runs.
- **`website/`** — Homepage, roadmap and documentation published at [axiom-ci.web.app](https://axiom-ci.web.app).
- **`Formula/axiomatic.rb` and `Formula/axiom.rb`** — Homebrew formulas, regenerated by the release workflow for every tag and synced to `aglose/homebrew-tap`.

</details>

See the [reliability roadmap](docs/ROADMAP.md), [audit evidence](docs/EVIDENCE.md) and [contributing guide](CONTRIBUTING.md) for help reporting a skipped failure.

## Building from source

Requires JDK 21+ and Rust 1.80+ (for the native CLI):

```bash
git clone https://github.com/aglose/axiomatic && cd axiomatic
gradle :jvm:axiom-agent:test :jvm:axiom-agent:shadowJar :jvm:axiom-dsl:test :jvm:axiom-dsl:jar
cargo test --manifest-path crates/axiom-cli/Cargo.toml
cargo build --release --manifest-path crates/axiom-cli/Cargo.toml
```

## License

Apache License 2.0 — see [LICENSE](LICENSE). Provided as is, with no warranty.
