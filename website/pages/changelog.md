---
title: Changelog
---

# Changelog

## v0.3.1

### Runner false failures, memory-aware workers, and exact lookups for the unsealed floor
- **Fixed `IllegalAccessException` on JUnit Platform:** the runner calls `Launcher` and `TestExecutionSummary` through their public interfaces instead of `SessionPerRequestLauncher`. Methods are selected by reflection, so parameterized tests work. Container failures now count, and a run that discovers no tests fails closed.
- **Exact test names everywhere:** test ids are no longer trimmed or split on commas inside names. This applies to `axiom run`, the forked workers, the daemon's `/run`, and `axiom-filter.init.gradle.kts`, which in v0.3.0 could drop a failing test whose name ends in a space. Parameterized names are wildcarded in the Gradle filter.
- **No more JUnit 4 `No tests found matching`:** each class runs in a single filter pass, and JUnitParams rows and stale ids get their own result instead of `initializationError`.
- **Workers sized by memory:** worker count and `-Xmx` come from the cgroup v1/v2 limit or `/proc/meminfo`. The heap drops from 2g to 1g before the worker count is reduced. New flags: `--worker-heap` and `--trace`. Workers run with `-XX:+ExitOnOutOfMemoryError`.
- **Faster, crash-tolerant scheduling:** chunks are balanced by time and stay on one module. A chunk whose worker died is retried once per class, and a class that kills its worker twice is reported by name. HomeSafe (3,679 tests) drops from 22 s to 9.8 s.
- **Exact lookups replace blanket taints:** `Class.forName`, `getResource*`/`getSystemResource*` and file reads are recorded per test and resolved at snapshot time into class-shape, `FILE:` or `RES:` atoms, so the test reruns only when what it looked up changes. This includes Kotlin `File.readText`, which v0.3.0 did not track at all. `ServiceLoader` and `System.getenv` still unseal. Re-record goldens to benefit.
- **Unsealed-floor report:** `axiom snapshot` prints the unsealed tests, their reasons and the top call sites; `--unsealed-out` writes them to a TSV. `axiom select --gradle-filter-out` reports how many test tasks run only for always-run tests.

---

## v0.3.0

### Scalable Forked Worker Runner, JUnit Platform / ArchUnit Support, & CC-Compliant Gradle Filtering
- **Fixed `axiom-export.init.gradle.kts` empty classpaths on AGP 9:** Evaluates `t.classpath.files` and `t.systemProperties` inside an `@Input ListProperty<String>` provider resolved after AGP finishes configuring `Test` tasks — 100% Configuration Cache & Isolated Projects compliant (verified `494–523` real AGP classpath entries per module, `656 ms` CC reuse).
- **Re-architected `AxiomRunner` with Parallel Forked Worker JVMs (`AxiomWorkerMain`):** Multi-module, Robolectric, and large suites now run across persistent forked worker JVMs with independent `System.getProperties()` (eliminating global `SYSPROP_LOCK` serialization), at most **1 active `URLClassLoader`** per worker (closed immediately on module switch), and automatic worker recycling every 12 chunks to eliminate HotSpot JIT Code Cache exhaustion on 300+ module / 30,000+ test monorepos.
- **Full JUnit Platform Launcher & ArchUnit Support:** Dispatches JUnit 5, ArchUnit `@ArchTest` fields (`FieldSource`), and `[engine:...]` JUnit Platform unique IDs via `org.junit.platform.launcher.core.LauncherFactory` instead of dropping unique IDs or throwing `NoSuchMethodException`.
- **Fail-Closed `axiom run` Guard:** Exits non-zero when tests are requested but `0` match any classpath in the manifest (preventing empty manifests from passing CI silently).
- **Official Gradle-Native Filter Init Script (`axiom-filter.init.gradle.kts` / `axiom path filter-init`):** Method-level `includeTestsMatching` + configuration-time `enabled = false` skipping of unaffected modules, 100% Configuration Cache & Isolated Projects compliant, fed directly by `axiom select --manifest ... --gradle-filter-out ...`.
- **Automatic Composite Prefix Stripping in Stage-1 & `replay`:** Automatically strips leading composite directory prefixes (`git rev-parse --show-prefix`) when `--repo` points at a sub-composite while diffs come from the monorepo root.
- **Tightened `--target android` Filter:** Excludes only Gradle KMP non-Android output prefixes (`/build/classes/kotlin/js/`, `/build/classes/kotlin/native/`, etc.) so Java/Kotlin packages containing `/js/` or `/native/` are never excluded.

---

## v0.2.1

### Large-Monorepo Trial Fixes (`home` 672-module / 31,571-test evaluation)
- **Fixed `--target android` silent `.class` filtering:** Inverted `--target android` to accept all flavored Android variants (`homeDebug`, `prodDebug`), AGP 9 `built_in_kotlinc`, and pure Java/JVM class directories while excluding non-Android KMP targets (`desktop`/`ios`/`js`/`wasm`/`native`). Added `.class` file counts and `--repo` mismatch warnings on `snapshot` & `select`.
- **Fixed `.axd` (`194 MB → <50 KB`) & `.axp` (`145 MB → <50 KB`) bloat:** Ignored `durationUs` timing jitter in `AxiomBinaryStore.computeDelta`, added dictionary + delta-varint encoding (`AXD2`) to `.axd`, and GZIP-compressed `.axp` attestations (backward-compatible reader).
- **Fixed `axiom run` child-JVM hang:** Disabled unbounded child-JVM CWD retries by default (opt-in via `--retry-cwd`, capped with a 15 s timeout and single-module manifest) and parallelized `indexClassesToModules`.
- **Fixed Stage-1 leaf `build.gradle.kts` over-invalidation:** Scoped module-owned `build.gradle(.kts)` edits to that module + reverse dependents (only root/composite build config is global), and merged sub-composite `axiomExportGraph` paths by normalized module directory.
- **Fixed Gradle 9.7+ Configuration Cache & Isolated Projects in `axiom-export` & `axiom-graph`:** Replaced execution-time `provider { project... }` lambdas with typed `DefaultTask` subclasses using `ListProperty`/`SetProperty` inputs (zero `Project` captures) and added `*DebugUnitTest` flavor matching.
- **Static `musl` Linux CLI binary:** Eliminates `GLIBC_2.39 not found` on Ubuntu 22.04 and older Linux CI runners.
- **Honest `replay` unsealed floor & `apksim-select --strict-build-files`:** Included `[UNSEALED]` tests in `axiom replay` candidate counts and added explicit `--strict-build-files` policy on `axiom apksim-select`.

---

## v0.2.0

### Stage-1 Graph Export, Robolectric Runner, CI Action, & `apksim` Bridge
- **Exact Gradle Dependency Graph Export (`axiom-graph.init.gradle.kts`):** Added a stateless, Gradle 9.x Isolated Projects & Configuration Cache compliant `axiomExportGraph` init script (`axiom path graph-init`) and `--graph <tsv>` support on `axiom stage1` / `axiom replay` to capture hidden `ProjectDependency` edges from compiled binary convention plugins.
- **First-Class Robolectric Execution in `AxiomRunner`:** Extended `axiom-export.init.gradle.kts` with a backward-compatible 5th TSV column exporting base64-encoded `testTask.systemProperties`, and updated `AxiomRunner` to apply/restore per-module `systemProperties` safely around `@RunWith(RobolectricTestRunner/AndroidJUnit4)` and Android unit tests.
- **Atomic `.axd` Delta CLI, `.axp` Attestations, & Turnkey GitHub Action:** Added `axiom delta`, `axiom apply-delta`, and `axiom attest` commands plus a composite GitHub Action (`action.yml`) supporting `mode: install | shadow | select | update-golden | merge-check`.
- **`apksim` UI Test Selection Bridge (`axiom apksim-select`):** Intersects `apksim`'s gzipped `deps.json.gz` with Axiom's canonical bytecode & resource diff to emit collapsed `-e class` arguments while skipping comment-only edits and unrelated classes in shared files.

---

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
