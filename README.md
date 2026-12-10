# Axiom

[![ci](https://github.com/aglose/axiom/actions/workflows/ci.yml/badge.svg)](https://github.com/aglose/axiom/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/aglose/axiom)](https://github.com/aglose/axiom/releases)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

**100% sound, deterministic test selection and sub-second execution for Kotlin, Java, and Android Gradle monorepos — zero build-file edits.**

Unlike probabilistic test selectors (such as Develocity Predictive Test Selection), Axiom records exact bytecode witnesses per test (`M:` methods, `H:` vtables + `<clinit>`, `R:` per-key XML resources, `ENV:` manifests & assets, `TDECL:` newly added tests), conservatively taint-seals external I/O and reflection, and executes only impacted tests in an isolated Leyden AOT JVM runner or warm local daemon.

**Full documentation, benchmarks, soundness proof, and CLI reference: [axiom-ci.web.app](https://axiom-ci.web.app)**

## Quick start

Install via Homebrew (macOS Apple Silicon & Linux x86_64):

```bash
brew install aglose/tap/axiom
```

Or install the release tarball directly:

```bash
mkdir -p ~/.local/axiom ~/.local/bin && \
curl -fsSL https://github.com/aglose/axiom/releases/download/v0.3.2/axiom-v0.3.2-aarch64-apple-darwin.tar.gz | tar -xz -C ~/.local/axiom && \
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
  -I "$(axiom path shadow-init)" \
  -I "$(axiom path export-init)" \
  -Daxiom.witness.dir=/tmp/axiom/witness \
  -Daxiom.export.file=/tmp/axiom/classpaths.tsv \
  :shared:testAndroidHostTest --rerun-tasks

axiom snapshot --repo . --witness-dir /tmp/axiom/witness --out /tmp/axiom/golden.axg --target android
axiom pack --golden /tmp/axiom/golden.axg --out /tmp/axiom/golden.axb
```

After any code edit, select and run only proven-impacted tests:

```bash
axiom select --repo . --golden /tmp/axiom/golden.axb --target android --out /tmp/axiom/selected.txt
axiom run --manifest /tmp/axiom/classpaths.tsv --tests @/tmp/axiom/selected.txt
```

See the [Quick start](https://axiom-ci.web.app/quickstart/) and [CI & Merge Queue guide](https://axiom-ci.web.app/ci-and-merge-queue/) for Shadow Mode (`axiom verify`), warm daemon mode (`axiom daemon`), and merge-queue proof reuse (`axiom merge-check`).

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
2. **Stage 2 — Exact bytecode witness agent (`axiom-boot` + `axiom-agent`):** A 308 KB shaded ASM agent hooks JUnit 4 `RunNotifier`, JUnit 5 `TestExecutionListener`, and Robolectric 4.x `SandboxClassLoader` automatically. Every test records canonical SHA-256 atoms for executed methods (`M:`), class hierarchy + vtable + `<clinit>` (`H:`), per-key XML resources (`R:`), manifests & binary assets (`ENV:`), and new `@Test` declarations (`TDECL:`). Reflection by name, `ServiceLoader`, classpath resources and file reads are recorded as exact lookups; tests whose lookups cannot be tracked (`System.getenv`, generated resources, files outside the repository) are marked `[UNSEALED]` and never skipped.
3. **Stage 3 — Warm isolated execution (`AxiomRunner` & `AxiomDaemon`):** Bypasses Gradle `Test` task overhead using per-worker isolated `URLClassLoader` pools, LPT test-class sharding, JDK 25 Project Leyden `-XX:AOTCache`, and an optional resident HTTP daemon (`87 ms` warm runs).
4. **CI Shadow Mode & Merge-Queue Verifier:** Deploy in zero-risk Shadow Mode with `axiom verify` (exits non-zero if any skipped test ever fails in CI), then reuse disjoint PR proofs across merge-queue batches with `axiom merge-check`.

## Repository layout

- **`jvm/axiom-boot`** — 5.3 KB zero-dependency Bootstrap-ClassLoader probe bridge (`AxiomProbes`), safe across Robolectric `SandboxClassLoader` boundaries.
- **`jvm/axiom-agent`** — 308 KB shaded ASM bytecode agent, canonical semantic hasher, Stage-1 planner, `.axb`/`.axd` binary store, `AxiomRunner`, `AxiomDaemon`, `CommitReplayOracle`, and `MergeQueueVerifier`.
- **`jvm/axiom-dsl`** — Opt-in hermetic testing primitives (`@UnitProof`, `AxiomClock`, `AxiomFakes` zero-ByteBuddy interface fakes).
- **`crates/axiom-cli`** — Zero-dependency native Rust CLI (`axiom`) with built-in JVM `.class` parser, multi-composite discovery, and seamless JVM delegation.
- **`gradle/`** — Stateless `gradle.lifecycle.beforeProject` init scripts (100% Gradle 9.x Isolated Projects & Configuration Cache compliant).
- **`website/`** — Documentation site source published at [axiom-ci.web.app](https://axiom-ci.web.app).
- **`Formula/axiom.rb`** — Homebrew formula synced to `aglose/homebrew-tap`.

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
