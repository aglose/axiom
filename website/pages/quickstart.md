---
title: Quick Start
---

# Quick Start

Evaluate Axiom on any Kotlin, Java, or Android Gradle monorepo in **under 5 minutes** with **zero edits to `build.gradle.kts`**.

## 1. Install Axiom

```bash
brew install aglose/tap/axiom
axiom --version
```

See [Installation](installation.md) for direct macOS/Linux tarball installs without Homebrew.

## 2. Instant Zero-Build Commit Audit

Before running Gradle at all, check how Axiom parses your monorepo's composites/modules and how much compile work it skips across recent git history:

```bash
cd /path/to/your-repo
axiom composites --repo .
axiom replay --repo . --commits 50
```

`axiom replay` analyzes the last 50 real commits out-of-band (typically `< 1 s`) and reports zero-compile commits, single-module commits, and average module skip percentage.

## 3. Capture Baseline Bytecode Witnesses

Run one or more unit / Robolectric test tasks with Axiom's zero-touch Gradle init scripts (100% Configuration Cache and Gradle 9.x Isolated Projects compliant):

```bash
AXIOM_DIR=/tmp/axiom-eval
rm -rf "$AXIOM_DIR" && mkdir -p "$AXIOM_DIR/witness"

./gradlew \
  -I "$(axiom path shadow-init)" \
  -I "$(axiom path export-init)" \
  -Daxiom.witness.dir="$AXIOM_DIR/witness" \
  -Daxiom.export.file="$AXIOM_DIR/classpaths.tsv" \
  :shared:testAndroidHostTest axiomExportClasspath
```

The shadow init script makes every `Test` task it attaches to run again, whatever Gradle has cached, and writes its witness file anew. Do not add `--rerun-tasks`: it also recompiles every module, which a capture does not need.

## 4. Build and Pack the Golden Witness Store

Hash compiled bytecode, XML string keys, manifests, assets, and `@Test` declarations into a compact `.axb` binary store (~34× smaller than raw text, `0.26 ms` query). Pass the manifest exported above: a capture that exports one records nothing inside library jars, and without it no test can be skipped:

```bash
axiom snapshot \
  --repo . \
  --witness-dir "$AXIOM_DIR/witness" \
  --manifest "$AXIOM_DIR/classpaths.tsv" \
  --out "$AXIOM_DIR/golden.axg" \
  --target android

axiom pack \
  --golden "$AXIOM_DIR/golden.axg" \
  --out "$AXIOM_DIR/golden.axb"
```

Verify a clean no-op selects only `[UNSEALED]` tests (typically `< 0.5%` of the suite):

```bash
axiom select --repo . --golden "$AXIOM_DIR/golden.axb" --target android
```

## 5. Edit a Production Method, Select, and Run

Make a 1-line edit to a production method, compile only that module, and run only proven-impacted tests:

```bash
./gradlew :shared:compileAndroidMain

axiom select \
  --repo . \
  --golden "$AXIOM_DIR/golden.axb" \
  --target android \
  --out "$AXIOM_DIR/selected.txt"

axiom run \
  --manifest "$AXIOM_DIR/classpaths.tsv" \
  --tests @"$AXIOM_DIR/selected.txt"
```

## 6. Sub-100 ms Local Iteration with `AxiomDaemon`

Keep a warm resident JVM worker pool running locally for ~87 ms test runs:

```bash
axiom daemon --manifest "$AXIOM_DIR/classpaths.tsv" --port 47831 &
axiom daemon-run --port 47831 --tests @"$AXIOM_DIR/selected.txt" --reload true
```

Next: deploy Axiom in zero-risk [CI Shadow Mode](ci-and-merge-queue.md) to verify `0` missed failures on real pull requests.
