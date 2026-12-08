---
title: Changelog
---

# Changelog

## v0.1.1

### Soundness Hardening
- **Cached `<clinit>` & `GETSTATIC` tracking:** Folded `<clinit>` bytecode hash and static field declarations into `H:<Class>` and emitted `H:<owner>` probes on `GETSTATIC` and every non-trampoline method entry — preventing false skips when `<clinit>` ran in an earlier test in the same worker JVM.
- **Automatic `NEW_TEST` discovery:** Added `TDECL:<fqcn>#<method>` atoms for JUnit 4, JUnit 5, parameterized, and `kotlin.test` annotations so newly added or renamed tests in a PR are automatically scheduled.
- **External I/O, env, & raw asset hooks:** Added `[UNSEALED]` taint hooks for `Class.getResource*`, `System.getenv`, `Files.read*`/`newInputStream`/`newBufferedReader`, and `FileInputStream`/`FileReader`, plus `res/raw/*`, `assets/*`, and `composeResources/files/*` hashing into `ENV:robolectric`.
- **50-Mutation Ground-Truth Audit:** Verified **499 / 499** actual test failures caught (`100.00%` recall, **`0` false negatives**) across **183,950** real test executions across all 9 HomeSafe modules (`98.8%` avg suite skipped).

### Bug Fixes & CLI Polish
- Fixed `AxiomBinaryStore.toGoldenStore()` so witness-only third-party JAR atoms (`hash == ""`) no longer pollute canonical atom diffs when selecting from `.axb`.
- Routed `axiom select --repo ... --golden <store.axb> [--out <file>]` cleanly from the native Rust CLI to `AxiomMain`, and added `--out` file output support.
- Added `-Daxiom.witness.dir` and `-Daxiom.export.file` aliases to the Gradle init scripts.

---

## v0.1.0

Initial public release of Axiom:

- **Stage-1 Out-of-Band Pre-Compile Planner** supporting single-root and rootless multi-composite Gradle builds, `TYPESAFE_PROJECT_ACCESSORS`, multi-line `include(...)`, and dynamic `eachFile` module discovery.
- **Bytecode Witness Engine** (`axiom-boot` + shaded `axiom-agent-all.jar`) with JUnit 4, JUnit 5, and Robolectric 4.x `SandboxClassLoader` auto-hooks and per-key Compose/Android XML resource tracking.
- **Gradle 9.x Isolated Projects & Configuration Cache compliant init scripts** (`axiom-shadow.init.gradle.kts`, `axiom-export.init.gradle.kts`).
- **Compact `.axb` binary store & `.axd` commit deltas**, **`AxiomRunner`** (isolated per-worker `URLClassLoader` pools + LPT sharding + JDK 25 Project Leyden AOT), **`AxiomDaemon`**, **`CommitReplayOracle`**, **`MergeQueueVerifier`**, **`axiom-dsl`**, and **native Rust CLI** distributed via `aglose/homebrew-tap`.
