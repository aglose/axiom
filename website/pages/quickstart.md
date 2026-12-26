---
title: Quick Start
---

# Quick Start

Evaluate Axiomatic on a Kotlin, Java, or Android Gradle monorepo (JUnit 4, JUnit 5, Robolectric 4.x, TestNG, Spock or Kotest) with **zero edits to `build.gradle.kts`**.

## 1. Install Axiomatic

```bash
brew install aglose/tap/axiomatic
axiomatic --version
```

For a Maven build, see [Maven (Experimental)](maven.md) instead of the steps below.

See [Installation](installation.md) for direct macOS/Linux tarball installs without Homebrew.

## 2. Estimate change impact

Before running Gradle at all, check how Axiomatic parses your monorepo's composites/modules and how much compile work it estimates could be skipped across recent git history:

```bash
cd /path/to/your-repo
axiomatic composites --repo .
axiomatic replay --repo . --commits 50
```

`axiomatic replay` analyzes the last 50 real commits out-of-band (typically `< 1 s`) and reports zero-compile commits, single-module commits, and average module skip percentage.

## 3. Capture Baseline Bytecode Witnesses

Run one or more unit test tasks with Axiomatic's zero-touch Gradle init scripts (compatible with Gradle Configuration Cache and Gradle 9.x Isolated Projects):

```bash
AXIOM_DIR="$(mktemp -d)"
mkdir -p "$AXIOM_DIR/witness"

./gradlew \
  -Daxiom.home="$(axiomatic path home)" \
  -I "$(axiomatic path shadow-init)" \
  -I "$(axiomatic path export-init)" \
  -Daxiom.witness.dir="$AXIOM_DIR/witness" \
  -Daxiom.export.file="$AXIOM_DIR/classpaths.tsv" \
  -Daxiom.export.tasks=:shared:testAndroidHostTest :shared:testAndroidHostTest axiomExportClasspath
```

The shadow init script makes every `Test` task it attaches to run again, whatever Gradle has cached, and writes its witness file anew. Do not add `--rerun-tasks`: it also recompiles every module, which a capture does not need.

## 4. Build and Pack the Golden Witness Store

Hash compiled bytecode, XML string keys, manifests, assets, task runtime environments, and `@Test` declarations into a compact `.axb` binary store (for example, ~34× smaller than raw text on HomeSafe). Pass the manifest exported above: a capture that exports one records nothing inside library jars, and without it no test can be skipped:

```bash
axiomatic snapshot \
  --repo . \
  --witness-dir "$AXIOM_DIR/witness" \
  --manifest "$AXIOM_DIR/classpaths.tsv" \
  --out "$AXIOM_DIR/golden.axg" \
  --target android

axiomatic pack \
  --golden "$AXIOM_DIR/golden.axg" \
  --out "$AXIOM_DIR/golden.axb"
```

Review the selection on an unchanged build. Previously failing tests and tests with incomplete records may still run.

```bash
axiomatic select \
  --repo . \
  --golden "$AXIOM_DIR/golden.axb" \
  --manifest "$AXIOM_DIR/classpaths.tsv" \
  --target android
```

## 5. Edit a Production Method, Select, and Run

Make a 1-line edit to a production method, recompile and re-export a fresh manifest (so runtime jars and classpath inputs are up to date), then run the selection.

```bash
rm -f "$AXIOM_DIR/pr-classpaths.tsv"
./gradlew \
  -I "$(axiomatic path export-init)" \
  -Daxiom.manifest="$AXIOM_DIR/pr-classpaths.tsv" \
  -Daxiom.export.tasks=:shared:testAndroidHostTest :shared:compileAndroidHostTestKotlin axiomExportClasspath

axiomatic select \
  --repo . \
  --golden "$AXIOM_DIR/golden.axb" \
  --manifest "$AXIOM_DIR/pr-classpaths.tsv" \
  --target android \
  --out "$AXIOM_DIR/selected.txt"

axiomatic run \
  --manifest "$AXIOM_DIR/pr-classpaths.tsv" \
  --tests @"$AXIOM_DIR/selected.txt"
```

`axiomatic run` writes JUnit XML with `--junit-xml <dir>`. If you need HTML reports, coverage, TestNG, or Gradle's own `TestFilter` / category / `include` rules, run the selection through Gradle using `axiom-filter.init.gradle.kts` (`--gradle-filter-out`) instead of `axiomatic run`.

## 6. Warm Local Iteration with `AxiomDaemon`

Keep a warm resident JVM worker pool running locally for small pure-JVM test runs (measured at ~87 ms for 3 tests on HomeSafe; runs tests in-process):

```bash
axiomatic daemon --manifest "$AXIOM_DIR/pr-classpaths.tsv" --port 47831 &
axiomatic daemon-run --port 47831 --tests @"$AXIOM_DIR/selected.txt" --reload true
```

Next: deploy Axiomatic in [CI Shadow Mode](ci-and-merge-queue.md) alongside your existing full-suite CI runs before gating pull requests, and review [Selection model & limits](soundness.md).
