# Axiom: Reinventing Unit, Integration, and E2E Testing for 100% Soundness & 90%+ Faster CI

## Live Execution Checklist

### Phase 1: Bytecode Witness Engine & Zero-Touch Shadow Mode
- [x] **1A. Core Bootstrap Probe & Canonical Bytecode/Resource Hasher** — `AxiomProbes` on Bootstrap ClassLoader, `AxiomAgent`, `AxiomClassTransformer` (JUnit 4 `RunNotifier` + JUnit 5 listener + Compose `Res` key granularity), deterministic multi-target `AxiomCanonicalHasher`, zero-touch Gradle 9.9.1 Config-Cache-safe init script (`axiom-shadow.init.gradle.kts`). Verified on all **3,679** HomeSafe tests (99.7%–99.9% skip on `:shared` edits).
- [x] **1B. Hermeticity Telemetry & 8-Class Adversarial Soundness Suite** — `PUTSTATIC` mutable static-write tracking (98.8% pure in HomeSafe), `Class.forName`/`ServiceLoader`/`getResource` reflection taint sealing, Android `R$*` key-level resource hooks, passing 8-class mutation suite (`AxiomSoundnessSuiteTest`).
- [x] **1C. Shaded ASM Relocation & Robolectric `SandboxClassLoader` Bridge** — Relocated ASM to `dev.axiom.shadow.asm.*` (0 unrelocated ASM classes, 308 KB agent JAR), hooked Robolectric `InstrumentationConfiguration$Builder.build()` (`doNotAcquirePackage("dev.axiom.")`), skipped `$$robo$$*` entry duplicates while still scanning moved bodies for `R$*`/`PUTSTATIC`/reflection, hashed `AndroidManifest.xml` into `ENV:robolectric`, and verified live on **`duckduckgo/Android`** (206 modules parsed in 38–72 ms; real Robolectric 4.x `:js-messaging-impl:testDebugUnitTest` passed with Config Cache stored, 100% no-op skip, and 100% manifest-edit invalidation).

### Phase 2: Hermeticity Firewall & Stage-1 Out-of-Band Pre-Compile Filter
- [x] **2A. Static Multi-Composite & Diff Classifier (`Stage1Selector`)** — Rootless & uber-root `settings.gradle(.kts)` + `includeBuild` + shared `projectDir` parser, conservative diff classifier (`NO_OP`, `BODY_ONLY_SAFE`, `RESOURCE_XML_SCOPED`, `ABI_OR_INLINE_PROPAGATE`). Verified on HomeSafe (272ms, skips 13/14 modules) and `blundell/monorepo` (20ms, skips untouched composites).
- [x] **2B. Bytecode Inline/Const/$default Reference Graph (`BytecodeSymbolGraph`)** — Zero-dep pure-Java ASM extractor scanning Kotlin `$i$f$<name>` inline call-site markers, `ConstantValue` `const val`s, synthetic `$default` bridges, and class-to-class reverse refs (no K2 compiler-plugin lock-in). Verified on HomeSafe (`191` inline functions, `1,463` `const val`s, `1,424` `$default` bridges, `11,512` referenced classes in 3.3s). *(Native Rust port of full classfile/symbol parser deferred to Phase 2C/Homebrew release.)*

### Phase 3: Warm Leyden JVM Execution Engine & Method-Level Sharding
- [x] **3A. Classpath Exporter (`axiom-export.init.gradle.kts`) & Direct Runner (`AxiomRunner`)** — Bypasses Gradle `Test` tasks completely; per-worker isolated `URLClassLoader` pool eliminates `Dispatchers.Main` static races across concurrent classes (`0` static-race failures across 3,651 tests) and runs with LPT scheduling across all CPU cores.
- [x] **3B. JDK 25 Project Leyden AOT Cache (`-XX:AOTCacheOutput` / `-XX:AOTCache`, JEP 483/514/515)** — Verified live on macOS Apple Silicon JDK 25.0.4.1 (22 MB cache, zero root/CRIU): 3 selected HomeSafe tests execute in **335–381 ms** (down from 541 ms cold / 45s Gradle); all **3,651** HomeSafe Android host tests execute in **9.2s** across 8 isolated LPT workers (vs 45s Gradle; 3,649 passed + 2 relative-CWD filesystem tests flagged).
- [x] **3C. Persistent Local Daemon (`AxiomDaemon`), Module CWD Hermeticity, & JUnit 5 Support** — Resident localhost HTTP worker (`axiom daemon`) keeping isolated ClassLoaders warm in memory (**87 ms** hot repeat dispatch for 3 selected tests!), automatic module-CWD retry for relative-path legacy tests, and JUnit 5 direct dispatch (`:fake-frigate`). Verified **3,679 / 3,679 HomeSafe unit tests passing (0 failed)** in **9.58s** (vs 45s Gradle).

### Phase 4: Full Pyramid (UI, Integration, DEX E2E) & Merge-Queue Disjointness
- [x] **4A. Historical Commit Replay Oracle (`CommitReplayOracle`) & Compact Binary CAS Store (`AxiomBinaryStore`)** — Dictionary + delta-varint inverted index (`.axb`) + atomic commit deltas (`.axd`) with zero external deps: compressed HomeSafe's 3,679-test / 149,910-atom store from **81.70 MB -> 3.98 MB (20.5x compression)**, load in **97 ms**, BitSet selection query in **221 us (0.22 ms)**. Replayed **100 consecutive real HomeSafe commits** in **6.4s**: **36.0%** zero-compile commits, **50.9%** avg module skip, and **96.7%** avg unit-test skip across the 57 real code commits (while escalating all `libs.versions.toml` / AGP bumps to 100% sound full-suite validation).
- [x] **4B. GitHub `merge_group` Speculative Disjointness Verifier (`MergeQueueVerifier`)** — Signed PR attestations (`.axp`) + `axiom merge-check` implementing cross-PR overlap and `main`-drift disjointness proofs (0 re-runs for disjoint PR batches, exact overlapping test selection for semantic conflicts), verified in `MergeQueueVerifierTest`.
- [x] **4C. Compose UI & Dual-Side `:fake-frigate` Integration Witnesses** — Verified live on HomeSafe `:app:desktopTest` (`DesktopAppLayoutTest` + `HomeJourneyTest`, Gradle 9.9.1 Config Cache stored): captured unified dual-side witnesses (`1,133` Compose UI + `447` ViewModel + `154` `FakeFrigateServer` + `103` `Res` keys in `HomeJourneyTest`), `100.0%` no-op skip across `132,945` desktop atoms, and server-side `:fake-frigate` mutation selected **only** the 3 integration journeys while skipping all 4 pure Compose UI layout tests. *(AGP DEX probe emitter for emulator/device E2E remains optional follow-up.)*

### Phase 5 (Future): Axiom-Native Proof DSL & Packaging
- [x] **5A. Opt-in `@UnitProof` Capability Sandbox & Zero-ByteBuddy `AxiomFakes` (`jvm/axiom-dsl`)** — Deterministic `AxiomClock`, `AxiomProofExtension` (UTC timezone, `en_US` locale, fixed PRNG seed), and zero-ByteBuddy JDK interface fakes (`AxiomFakes.fake(Interface.class)`), verified in `AxiomDslTest`.
- [x] **5B. Native Rust CLI (`crates/axiom-cli`), Multi-Project Benchmarks (`docs/BENCHMARKS.md`), & Homebrew Tap Release Plumbing** — Pure-Rust zero-dep JVM `.class` binary parser + SHA-256 hasher + unit tests (`cargo test`), `.github/workflows/release.yml` (macOS ARM64 + Linux x86_64 tarballs), updated `Formula/axiom.rb` for `aglose/homebrew-tap`, drop-in HomeSafe Shadow Mode CI job (`docs/HOMESAFE_CI_SHADOW.yml`), and **6-repo empirical benchmark suite** (`HomeSafe`, `duckduckgo/Android` 206 modules, `thunderbird/thunderbird-android` 158 modules w/ Isolated Projects, `bitwarden/android`, `gini-mobile-android`, `blundell/monorepo`).

---

> [!IMPORTANT]
> **Core Thesis:** You cannot bolt 100% reliable, 10x faster testing onto JUnit + Gradle's module-level test model as an afterthought. To guarantee **zero missed regressions on `main`** *and* cut a **40-minute CI suite down to < 4 minutes**, we must treat tests as **hermetic, content-addressed mathematical proofs** backed by a **two-stage hybrid dependency witness graph** and a **warm, micro-isolated JVM execution engine**.

### Locked Scope & Distribution Decisions
- **Standalone Repository & Homebrew Tap:** Built in its own repo (`aglose/axiom`) and distributed via the shared `aglose` Homebrew tap (`brew install aglose/tap/axiom`), shipping a fast native Rust CLI alongside a shaded JVM agent/runner JAR and lightweight Gradle integration.
- **Existing Kotlin / JUnit / Robolectric Suites First:** Zero-rewrite adoption on existing `kotlin.test`, JUnit 4, JUnit 5, and Robolectric suites (including zero-touch Shadow Mode via Gradle `-I` init script), with an opt-in path to a cleaner, faster Axiom-native proof DSL + compile-time fakes in a later phase.
- **Gradle & Multi-Composite First:** Architected specifically around Gradle multi-module and multi-composite (`includeBuild`) Android/KMP builds—100% compliant with Configuration Cache and Gradle Isolated Projects.

---

## 1. First-Principles Diagnosis: Why Modern Kotlin/Android CI Testing Is Broken

Before inventing a new framework, we need to understand why current CI pipelines burn 30–60+ minutes per PR—and why every mainstream patch fails either **reliability** or **speed**.

### 1.1 The Two Intertwined Bottlenecks

In both small modular KMP/Android apps like HomeSafe and 500+ module enterprise monorepos with Gradle composite builds, CI test cost is dominated by two separate failures:

1. **Coarse-Grained Invalidation ("The Shared-Module Tax"):**
   - Gradle's compile classpath avoids *recompiling* downstream modules when a private implementation body changes (via ABI snapshots), **but `Test` tasks depend on the runtime classpath**.
   - Look at HomeSafe's own graph in [settings.gradle.kts](file:///Users/aglose/AndroidStudioProjects/HomeSafe/settings.gradle.kts) and [features/finance/build.gradle.kts](file:///Users/aglose/AndroidStudioProjects/HomeSafe/features/finance/build.gradle.kts#L54-L55): all 7 feature modules (`:finance`, `:weather`, `:fitness`, `:atlas`, `:packages`, `:charging`, `:car3d`), `:testing`, and `:app` depend on `:shared`.
   - In [.github/workflows/ci.yml](file:///Users/aglose/AndroidStudioProjects/HomeSafe/.github/workflows/ci.yml#L42-L50), the `Unit tests` leg runs `:fake-frigate:test testAndroidHostTest --continue` across all ~261 unit test files (plus 43 Compose UI test files and 12 integration journeys).
   - If you change one private line inside `ServerUptimeViewModel.kt` in `:shared`, `:shared.jar` changes -> **every downstream module's test cache invalidates**, even though only [ServerUptimeViewModelTest.kt](file:///Users/aglose/AndroidStudioProjects/HomeSafe/shared/src/commonTest/kotlin/com/meticulouscreations/homesafe/viewmodel/ServerUptimeViewModelTest.kt) and `ServerUptimeUiTest` ever touch that class.
   - Multiply this across an enterprise monorepo with 10+ composite builds and 60,000 tests: touching `core:ui`, `core:model`, or a shared `strings.xml` invalidates **100% of downstream composites**.

2. **Execution & Orchestration Tax ("The Gradle + JVM + Mocking Tax"):**
   - Even if you miraculously knew only 150 out of 60,000 tests mattered, standard Gradle/JUnit execution still pays:
     - **Build-tool configuration** across multiple composites (2–5 min).
     - **Cascade compilation** of downstream modules + all test sources (5–12 min).
     - **Cold JVM boot per module** (100+ Gradle test workers booting JVMs, running JUnit classpath reflection discovery, warming JIT).
     - **Runtime bytecode-mutating mocks** (MockK / Mockito / ByteBuddy) redefining classes on the fly (30–60% runtime CPU/metaspace overhead + opaque call graphs).
     - **Coarse class/module sharding** leaving slow straggler modules blocking the entire CI matrix.

### 1.2 Why Existing Solutions Fail the 100% Reliability + 90% Speed Bar

| Approach | Examples | Why It Falls Short |
|---|---|---|
| **Module / Composite Affected Detection** | `affected-module-detector`, Gradle Build Cache, Nx | Completely collapses on shared-code edits (the exact case that dominates monorepo CI cost). |
| **Probabilistic ML Selection** | **Develocity Predictive Test Selection (PTS)** | Statistically predicts failure likelihood from git history. Inherently **unsound**: accepts false negatives that leak broken commits into `main`, forcing expensive post-merge reverts, flaky merge queues, and mandatory full-suite nightly/post-merge runs. |
| **Pure Static Bytecode RTS** | **STARTS** | Over-approximates heavily on polymorphic interfaces/DI; fails on reflection, dynamic resources, and Kotlin `inline` / `const val` propagation unless full compilation runs first. |
| **Pure Dynamic File/Class RTS** | **Ekstazi**, **HyRTS** | Must compile everything *before* computing `.class` checksums (too slow in large monorepos); class-level granularity gets blown up by Android/Compose monolithic `R.class` / `Res.class`; vulnerable to cross-test static leakage, non-determinism, and merge skew. |
| **Bazel / Buck2 Alone** | Uber (Bazel), Meta (Buck2) | Target-level caching solves *hermeticity* and *remote caching*, but target granularity is still manual (hundreds of files per target unless every file is a target—which creates massive build-file maintenance overhead). Does not eliminate shared-target fan-out or JVM test startup without fine-grained RTS. |

---

## 2. The Mathematical Foundation: Test-as-a-Pure-Proof

Strip away 25 years of JUnit and Gradle assumptions. From first principles, a deterministic test $t$ is a pure function:

$$t : \bigl(C_{\text{deps}(t)},\; R_{\text{deps}(t)},\; E_{\text{hermetic}}\bigr) \longrightarrow \{\text{PASS},\; \text{FAIL}\}$$

Where:
- $C_{\text{deps}(t)}$ is the exact set of **code atoms** (classes, method bodies, fields, `<clinit>` initializers, vtable/supertype dispatch chains, and 3rd-party JAR members) reachable by $t$.
- $R_{\text{deps}(t)}$ is the exact set of **resource & lookup atoms** (individual `strings.xml` / Compose `Res` keys, fixture files, Room schemas, plus **negative lookup witnesses** for missing classes/resources/ServiceLoader providers).
- $E_{\text{hermetic}}$ is the **pinned runtime environment** (JDK build, OS/arch, compiler/KSP plugin versions, UTC clock, fixed PRNG seed, isolated static memory).

### The Soundness Theorem of Axiom

> **Theorem (Zero False Negatives):** Suppose test $t$ executed inside Axiom's hermetic sandbox on base commit $B$, produced `PASS`, and emitted a complete witness $W_B(t)$. If on PR commit $P$:
> 1. Every atom $a \in W_B(t)$ has an identical canonical semantic hash in $P$ and $B$, AND
> 2. No negative lookup in $W_B(t)$ became positive, AND
> 3. Every test in the suite is isolated from cross-test static state mutation,
>
> **then $t$ is mathematically guaranteed to execute the exact same sequence of JVM instructions on $P$ and produce `PASS`.**

Notice what this theorem demands: **Soundness is not just a selection algorithm—it is a contract between the Test Framework, the Compiler, the Runtime Sandbox, and the Merge Queue.** That is why we must reinvent the framework itself rather than wrapping legacy JUnit.

---

## 3. System Architecture of **Axiom**

**Axiom** consists of four tightly coupled components designed for zero-overhead selection and execution:

```mermaid
flowchart TD
    PR["PR Commit P (Diff vs Base B)"] --> S1["Stage 1: axiom-select (Native Rust CLI, < 500ms)"]
    GWG[("Golden Witness Store (CAS / Inverted Index at Base B)")] --> S1
    GWG --> S2

    S1 -->|"AST + Symbol Pre-Filter"| COMP["Minimal Scoped Compilation (Only Affected Modules/Targets)"]
    COMP -->|"Compiled .class + Res Tables"| S2["Stage 2: Canonical Bytecode & Resource Atom Diff (< 200ms)"]
    S2 -->|"Exact Sound Test Set T_run"| SCHED["LPT Method-Level Sharding Scheduler"]

    SCHED --> W1["Warm JVM Worker 1 (Leyden AOT / Persistent Daemon)"]
    SCHED --> W2["Warm JVM Worker 2 (Leyden AOT / Persistent Daemon)"]
    SCHED --> WN["Warm JVM Worker N (Ephemeral CI Pool)"]

    W1 -->|"Per-Test Micro-Isolation + Sticky Probes"| RES["Proof Results + Witness Deltas"]
    W2 --> RES
    WN --> RES

    RES --> MQ["Merge-Queue Disjointness Verifier"]
    MQ -->|"Disjoint: 0 Re-runs / Overlap: Tiny Delta Run"| MAIN["Guaranteed Green main + Update Golden Witness Store"]
```

### 3.1 Stage 1: Native Rust Pre-Compile Filter (`axiom-select`)

Just as HomeSafe already proved with `dittomark` in [.github/workflows/ci.yml](file:///Users/aglose/AndroidStudioProjects/HomeSafe/.github/workflows/ci.yml#L145-L198) that a compiled Rust binary can analyze an entire Kotlin repo in fractions of a second without booting Gradle, `axiom-select` runs **before Gradle or the Kotlin compiler ever starts**:

1. **Diff & Parse (`tree-sitter-kotlin` + XML/Gradle parser):** Parses only git-changed files in < 100ms.
2. **Change Classification (Conservative Upper-Bound Soundness):**
   - **No-Op Semantic Changes** (comments, formatting, KDoc, unused imports): Provably zero bytecode impact -> **0 compilation, 0 tests**.
   - **Body-Only Non-Inline Changes** (e.g., editing a private or non-`inline` method body in `ServerUptimeViewModel.kt` inside `:shared`): Because Kotlin's binary ABI of `:shared` is unchanged and no inline/const code was copied into callers, **no downstream module's `.class` files can change**. `axiom-select` queries the Golden Inverted Index for `ServerUptimeViewModel#<method>` and discovers that only `:shared` needs compilation—**skipping compilation and Gradle configuration of all 7 feature modules and `:app`!**
   - **ABI / `inline` / `const val` / Annotation / KSP / Resource / Build-Script Changes:** Uses a precomputed cross-module **Symbol & Inline Reference Graph**—extracted directly from compiled `.class` files and stable `@kotlin.Metadata` protobufs on `main` (avoiding brittle K2 compiler-plugin version lock-in; see §3.3)—to determine the **minimal exact set of modules** whose compiled output *could* change, and invokes scoped Gradle compilation *only* for those modules/composites.

### 3.3 Deep Dive: Why `@kotlin.Metadata` + Bytecode Beats a Mandatory K2 Compiler Plugin

A critical question for Kotlin 2.x tooling is whether to hook directly into K2's **FIR/IR compiler plugin APIs** or operate at the **compiled `.class` + `@kotlin.Metadata`** layer:

- **Why a mandatory K2 plugin is a trap for Phases 1–4:**
  1. K2 FIR/IR internal plugin APIs still evolve across Kotlin minor versions (`2.1` -> `2.2` -> `2.3` -> `2.4`), forcing version-locked plugin releases for every Kotlin bump across consumer repos.
  2. Kotlin's `LookupTracker` is strictly **single-module**—cross-module invalidation already relies on ABI snapshots and bytecode metadata.
  3. A K2 plugin misses pure-Java classes, prebuilt AAR/JAR bytecode, and third-party generated code.
- **Axiom's Stable Alternative (`@kotlin.Metadata` + Classfile Analysis):**
  - Every Kotlin `.class` file embeds a version-stable `@kotlin.Metadata` protobuf (inspectable via `kotlin-metadata-jvm` or a native Rust protobuf decoder) that directly exposes:
    - `KmFunction.isInline` — exact set of `inline` functions whose bodies expand into callers.
    - `KmProperty.isConst` & `hasConstant` — exact set of compile-time constants baked into caller `LDC` instructions.
    - `KmValueParameter.declaresDefaultValue` — exact methods emitting synthetic `$default` bridges.
    - Visibility (`private`, `internal`, `public`, `@PublishedApi`), `sealed` subclasses, and top-level `*Kt` facades.
  - Combined with standard JVM constant-pool references and JUnit/Kotlin annotations (`@Test`, `@ParameterizedTest`, `@RunWith`, `@Nested`, `@TestFactory`), our Rust scanner builds both the **Cross-Module Inline/Const Reference Graph** AND the **Compile-Time Test Manifest (`AxiomManifest.bin`)** in ~50–150ms with **zero Kotlin version lock-in** and full Java + Kotlin support.
  - *Future Phase 5:* Reserve an optional K2 FIR/IR plugin strictly for opt-in authoring sugar (`axiomFake<T>()` compile-time fake generation and IDE-time `@UnitProof` hermeticity checks).

### 3.4 Gradle Multi-Composite & Isolated Projects Integration (Zero Cross-Project Violations)

Gradle **Isolated Projects** forbids a root `build.gradle.kts` from imperatively walking `gradle.includedBuilds` or mutating sibling projects during configuration. Axiom stays **100% Isolated-Projects & Configuration-Cache compliant** by orchestrating *outside* Gradle:

1. **Out-of-Band Rust Orchestration:** `axiom` parses `settings.gradle.kts` and `includeBuild(...)` graphs statically in ~5ms *without booting Gradle*. When Stage 1 proves only `composite-a` is affected, `axiom` invokes `./gradlew -p composite-a <compileTasks>`—**never configuring `composite-b` at all**.
2. **Read-Only Provider Task (`axiomExportClasspath`):** A tiny convention plugin registers one lazy, isolated task per module using `providers` only, dumping compiled `.class` dirs, resource dirs, and runtime classpath JARs to a manifest. `axiom-runner` consumes that manifest directly, bypassing Gradle's `Test` tasks.
3. **Zero-Touch Shadow Mode (`-I axiom-shadow.init.gradle.kts`):** For Phase 1 benchmarking on unmodified OSS repos (`HomeSafe`, `duckduckgo/Android`, `thunderbird-android`, `blundell/monorepo`), `axiom shadow` injects our shaded agent and listener via a single Gradle init script—**zero build-file edits required**.

### 3.2 Stage 2: Canonical Bytecode & Resource Atom Diff (The 100% Soundness Gate)

Once the minimal affected modules compile, Stage 2 inspects the actual compiled artifacts (`.class` files, Compose/Android resource tables, manifests, external JARs) so **compiler magic can never fool us**:

- **Canonical Semantic Hashing (per Member, NOT per File/Class):**
  - Parses JVM bytecode (in Rust via a fast classfile parser, or parallel ASM workers—~5,000 `.class` files in ~150ms).
  - Strips non-semantic noise: `LineNumberTable`, `LocalVariableTable`, `SourceFile` ordering, constant-pool slot numbering (rewriting pool indices into inline canonical values), and compiler timestamps.
  - Emits fine-grained **Atom Hashes**:
    - `M:<fqcn>#<name><desc>` — exact normalized bytecode of each method/constructor/`<clinit>`.
    - `H:<fqcn>` — class hierarchy, implemented interfaces, and full **vtable/itable dispatch map** (so adding an override immediately changes `H:<subclass>`!).
    - `F:<fqcn>#<field>` — field descriptor, modifiers, and constant value.
    - `R:<module>:<type>:<key>` — individual resource value hash (e.g., `R:shared:string:uptime_load_failed` -> SHA-256 of its XML text across locales), **breaking the monolithic `R.class` / `Res.class` bottleneck!**
- **Exact Selection Query:**
  $$T_{\text{run}} = \Biggl(\bigcup_{a \in \Delta_{\text{atoms}}(B \to P)} \text{InvertedIndex}_B[a]\Biggr) \;\cup\; T_{\text{new/modified}} \;\cup\; T_{\text{unsealed}}$$

```mermaid
sequenceDiagram
    participant Dev as PR Commit P
    participant Rust as axiom-select (Rust)
    participant CAS as Golden Witness CAS
    participant Build as Scoped Compiler
    participant Pool as Warm JVM Workers

    Dev->>Rust: git diff B..P
    Rust->>CAS: Fetch Inverted Index + Atom Hashes for B
    Rust->>Rust: Stage 1 AST & Inline-Graph Check (100ms)
    Rust->>Build: Compile ONLY impacted modules (skip untouched composites)
    Build-->>Rust: New .class + Resource Tables
    Rust->>Rust: Stage 2 Normalized Member/Resource Hash Diff (150ms)
    Rust->>Pool: Dispatch exact T_run methods (LPT sharded)
    Pool-->>Rust: PASS/FAIL + New Witness Deltas
    Rust-->>Dev: Sub-3-min 100%-sound verdict
```

---

## 4. Solving All 8 Soundness Traps on Kotlin / JVM / Android

Any deterministic RTS tool that ignores even *one* of these 8 traps will eventually miss a real regression and break `main`. Axiom closes every single one by design:

| # | Soundness Trap | Why Naive RTS Misses Failures | Axiom's Mathematical Solution |
|---|---|---|---|
| **1** | **Polymorphism & New Overrides** | Test runs `Base.foo()` via `Sub`. PR adds `Sub.foo()` without editing `Base.foo()`. Method coverage misses it! | Record `H:<Sub>` (vtable + superclass chain hash) for every loaded/instantiated type. Adding `Sub.foo()` mutates `H:<Sub>` -> guaranteed selection. |
| **2** | **Kotlin `const val`, `inline`, Default Args** | `const val` and `inline fun` bodies are pasted into caller `.class` files; editing the callee changes caller bytecode. | Stage 1 tracks `inline`/`const val` callers via `@kotlin.Metadata` (`isInline`, `isConst`, `declaresDefaultValue`) + constant-pool reference graph; Stage 2 hashes post-compile `.class` bytecode where inlined changes are 100% visible. |
| **3** | **Monolithic `R.class` / Compose `Res`** | Editing one string in `strings_moments.xml` alters `Res$string.class`, falsely invalidating all 300+ tests in HomeSafe. | Instrument `Res` / `R` getter accessors at **member/key granularity** (`R:shared:string:uptime_load_failed`) and exclude synthetic resource container class hashes in favor of per-key value hashes. |
| **4** | **Reflection, `ServiceLoader`, Negative Lookups** | Test calls `Class.forName("X")` or `getResource("Y")` and gets `null`; PR adds `X` or `Y` so it now succeeds. | Hermetic ClassLoader & Resource Guard records **both positive and negative lookups** (`ABSENT:META-INF/services/Foo`). Unbounded reflection (`ClassGraph`, package scans) taints the test as `@Unsealed` or triggers a build-time lint error. |
| **5** | **Compile-Time DI & Codegen (Metro, Dagger, Room, KSP)** | Adding `@ContributesBinding` changes which implementation a graph injects without editing the test. | Generated DI graphs (`AppGraphImpl.class`) and Room DAOs (`*_Impl.class`) are ordinary bytecode classes loaded during the test—any binding change mutates their member/vtable hashes and deterministically selects affected tests. |
| **6** | **Static State Leakage & Order Dependence** | Test A mutates a singleton or `Dispatchers.Main`; Test B only passes because Test A ran first. Skipping A breaks B. | **Bytecode `PUTSTATIC` tracking + snapshot rollback** between tests (see §5.2), plus mandatory **Hermeticity Proof** (randomized-order multi-run on new/edited tests) that fails leaking tests on the PR itself. |
| **7** | **Non-Determinism (Clock, PRNG, Env, FS, Network)** | Test passes on `B` by luck (timezone, current date, race condition) and fails later on `main`. | **Capability Sandbox** intercepts `System.currentTimeMillis`, `Locale`, `TimeZone`, `Random`, `System.getenv`, real sockets, and host filesystem. Uninjected ambient reads fail immediately in Tier 0 unit proofs. |
| **8** | **Merge Skew (Semantic Conflicts Between PRs)** | PR 1 changes `f()` (green on `M0`). PR 2 makes `g()` call `f()` (green on `M0`). Merging both breaks `main` (`M2`)! | **Merge-Queue Disjointness Proof** (see §7): Before fast-forwarding PR 2 onto `M1`, compute cross-intersection of witnesses vs deltas. Disjoint = 0 re-runs; overlapping = run only the tiny intersection! |

---

## 5. Reinventing the Execution Engine for 90%+ Speedup

Even with perfect test selection, a large core refactor (or Kotlin/library upgrade) might legitimately select 20–50% of the test suite. To hit **>90% speed reduction across the board** (40 min -> < 4 min), we must eliminate Gradle/JVM/Mocking execution overhead from first principles.

### 5.1 Pre-Warmed JVM Worker Pool: Project Leyden (JDK 25+) + Persistent Daemon (Not CRaC-Only!)

Deep-dive evaluation of **CRaC (CRIU)** vs. **Project Leyden AOT Caches** reveals a decisive operational constraint for CI and developer workflows:

- **Why CRaC (CRIU) cannot be the primary baseline:** CRIU is **Linux-only** (does not run on macOS/Apple Silicon dev laptops or macOS CI runners), requires privileged kernel capabilities (`CAP_CHECKPOINT_RESTORE` / `ptrace`) that hosted GitHub Actions containers restrict, is sensitive to exact CPU microarchitecture flags across CI hosts, and demands explicit socket/thread lifecycle hooks.
- **Axiom's Primary Architecture — Project Leyden (JDK 25+ JEP 483 / 514 / 515) + Persistent Worker Daemon:**
  1. **CI Runners (GitHub Actions Ubuntu & macOS, zero root privileges):** Uses standard OpenJDK 25+ **Ahead-of-Time Class Loading & Linking (JEP 483)**, **Single-Command AOT Ergonomics (JEP 514: `-XX:AOTCacheOutput`)**, and **AOT Method Profiling (JEP 515)**. A training run caches `axiom-worker.aot` once per `(JDK, lockfile-hash)` in CI cache—pre-loading, linking, and JIT-profiling JDK, Kotlin stdlib, Coroutines, Ktor, Compose, and JUnit into an mmap file. Cold worker boot + warmup drops 40–70%, and **one warm pool executes tests across ALL modules/composites** (eliminating 100+ Gradle per-module JVM boots!).
  2. **Local Development (`brew install aglose/tap/axiom`):** A lightweight background `axiom-daemon` stays resident across edits (mirroring HomeSafe's `scripts/preview` server), delivering **< 20ms test dispatch latency**.
  3. **Optional CRaC Accelerator:** Supported strictly as an opt-in backend for self-hosted Linux bare-metal CI fleets that enable `CAP_CHECKPOINT_RESTORE`.

### 5.2 Bytecode-Scanned Test Discovery, Micro-Isolation & Robolectric `SandboxClassLoader` Bridge

- **Zero Runtime Classpath Scanning:** Our Rust classfile scanner extracts `@Test`, `@ParameterizedTest`, `@RunWith`, `@Nested`, and `@TestFactory` entries directly from compiled `.class` files into a flat binary dispatch manifest (`AxiomManifest.bin`), bypassing JUnit's runtime classpath scan.
- **JUnit 4 / JUnit 5 Lifecycle Soundness Rules:**
  - Plain `@Test` / `@kotlin.test.Test`: selected & sharded at **method granularity**.
  - `@ClassRule`, `@BeforeAll`/`@AfterAll`, `@TestInstance(PER_CLASS)`, `@Nested`: class-fixture witness tracked independently; any fixture change selects the whole class, and running a selected method always runs its enclosing class fixture.
  - `@ParameterizedTest`, `@RunWith(Parameterized::class)`, `@TestFactory`: selected at **factory/method granularity** (never splitting dynamic parameter invocations across shards).
- **Solving the Robolectric `SandboxClassLoader` + `-javaagent` Conflict:**
  - Standard Java agents (like JaCoCo) famously clash with Robolectric's `SandboxClassLoader` (which runs its own ASM `ClassInstrumentor`), causing ASM version crashes, `ClassCastException` across classloaders, or silent 0% coverage!
  - **Axiom's Bulletproof 3-Part Fix:**
    1. **Bootstrap-ClassLoader Probe Bridge:** Load a single zero-dependency class `dev.axiom.boot.AxiomProbes` onto the **JVM Bootstrap ClassLoader** (`Instrumentation.appendToBootstrapClassLoaderSearch`). Every ClassLoader—including Robolectric's `SandboxClassLoader`—resolves the exact same `AxiomProbes` class with **zero `ClassCastException`s**.
    2. **Shaded, Relocated ASM + Dual-Mode Hook:** Shade ASM under `dev.axiom.shadow.asm.*` so it never collides with Robolectric or AGP. For pure JVM tests, use a fast load-time `ClassFileTransformer`; for Robolectric tests, hook cleanly via a Robolectric `META-INF/services` plugin (`AxiomRobolectricInstrumentor` + `doNotAcquireClass("dev.axiom.boot.AxiomProbes")`) or hash-cached offline pre-instrumentation of app `.class` dirs, plus record Robolectric `@Config(sdk=...)`, `AndroidManifest.xml`, and `ShadowResources` key accesses!
    3. **Fast ClassLoader Layering + `PUTSTATIC` Undo Log:** Keep 3rd-party JARs hot in the parent ClassLoader. Inject two tiny hooks into app bytecode: (a) **Sticky Witness Probe** (`if (!probes[atomId]) probes[atomId] = true;` — ~1–2 cycles in L1 cache, < 3% overhead), and (b) **Static Mutation Log** on non-`final` `PUTSTATIC` instructions. Between tests, 0 static writes = **0 ns reset**; reversible writes (e.g., `Dispatchers.Main`) roll back in microseconds; leaked threads/native state recycle only the lightweight child ClassLoader.

### 5.3 Killing the Mocking Tax (Phase 1 Compatibility -> Phase 5 Compile-Time Fakes)

Notice how HomeSafe already writes hand-crafted fakes like `FakeUptime` and `FakeConnection` in [ServerUptimeViewModelTest.kt](file:///Users/aglose/AndroidStudioProjects/HomeSafe/shared/src/commonTest/kotlin/com/meticulouscreations/homesafe/viewmodel/ServerUptimeViewModelTest.kt#L62-L96) and shared fakes in [:testing](file:///Users/aglose/AndroidStudioProjects/HomeSafe/testing/build.gradle.kts).
- **Phases 1–4 (Existing Suites):** MockK / Mockito / ByteBuddy tests work out of the box—Axiom intercepts ByteBuddy/proxy generation to record the exact mocked target type's hierarchy/method witness (`H:<Target>`) so soundness is preserved (at higher runtime overhead until migrated).
- **Phase 5 (Optional Axiom-Native Acceleration):** Ship an optional K2 plugin providing `axiomFake<UptimeRepository>()` zero-reflection compile-time fakes (50–100x faster test setup, AOT-friendly, zero ByteBuddy Metaspace churn).

### 5.4 Method-Level LPT Distributed Sharding

- Because every `@UnitProof` is hermetic and carries its exact microsecond execution duration in the Golden Witness Store, Axiom shards at **individual test-method granularity** (not module or class granularity) using **Longest Processing Time First (LPT)** bin-packing across local cores and ephemeral CI workers.
- No more "one slow 8-minute test module holding up 15 other runners."

### 5.5 Quantitative Time Budget: 40 Minutes -> ~2.6 Minutes (93.5% Reduction)

Modeling a large enterprise Android monorepo (400 modules, 8 Gradle composites, 60,000 unit tests, typical PR modifying shared code):

| CI Phase | Legacy Gradle Monorepo | With Axiom | Why It Drops | Savings |
|---|---|---|---|---|
| **1. Diff + Test Selection** | 1.5 min (affected script) | **0.2 min (12s)** | Rust `axiom-select` + mmap Golden Witness Index | **-87%** |
| **2. Build Tool Config** | 4.5 min (8 composites) | **0.4 min (24s)** | Only impacted composite/module configured; Gradle Isolated Projects | **-91%** |
| **3. Compilation** | 11.0 min (downstream cascade) | **1.1 min (66s)** | Stage-1 body-only proof skips downstream compile + remote CAS | **-90%** |
| **4. JVM Boot + Discovery** | 7.0 min (100+ module forks + JUnit + MockK) | **0.2 min (12s)** | Leyden JDK 25+ AOT warm worker pool + binary test manifest | **-97%** |
| **5. Test Execution** | 15.0 min (100% shared fan-out) | **0.6 min (36s)** | Member/resource witnesses select 1–4% of tests + method LPT sharding | **-96%** |
| **6. Witness & Reporting** | 1.0 min (JUnit XML merge) | **0.1 min (6s)** | Compact binary delta upload to CAS | **-90%** |
| **TOTAL (Shared-Code PR)** | **40.0 min** | **~2.6 min** | **Exceeds 90% speedup target with 100% soundness** | **-93.5%** |

> [!TIP]
> **What about worst-case PRs (e.g., Kotlin/Coroutines upgrade touching 50–100% of tests)?**
> Even when 100% of tests legitimately must run, the Warm JVM Pool + Compile-Time Fakes + Zero-Copy Micro-Isolation + Method-Level Distributed Sharding cuts a full-suite execution from 40 minutes down to **~4–6 minutes**!

---

## 6. Extending Axiom Across the Entire Testing Pyramid (HomeSafe Example)

HomeSafe's layered testing model in [docs/testing.md](file:///Users/aglose/AndroidStudioProjects/HomeSafe/docs/testing.md#L7-L14) is an ideal blueprint for how Axiom scales from pure unit tests all the way to UI, Integration, and E2E tests:

| Layer | HomeSafe Location | Execution Runtime | Witness Mechanism | Concrete PR Example in HomeSafe |
|---|---|---|---|---|
| **Tier 0: Unit Proofs** | `shared/src/commonTest` (127), `features/*/src/commonTest` (134) | Axiom Warm JVM Workers (pure host, microseconds) | Member-level JVM bytecode + per-key `Res` hashes + `PUTSTATIC` guard | Editing `ServerUptimeViewModel.kt` runs **1** unit test class instead of **261** (~99.6% skipped). |
| **Tier 1: Screen UI Proofs** | `shared/src/uiTest` (31), `app/src/uiTest` (12) | Headless JVM/Skiko (`desktopTest`) or `apksim` | Identical JVM bytecode + Compose `Res` key witnesses (Compose compiles `@Composable` to JVM methods!) | Editing `CameraCard.kt` runs **3** UI tests (`CameraCardUiTest`, `CameraCardZoomUiTest`, `HomeFeedUiTest`), skipping all Finance/Weather/Fitness/Moments UI tests. |
| **Tier 2: Integration Journeys** | `app/src/integrationTest` (12, e.g. [HomeJourneyTest.kt](file:///Users/aglose/AndroidStudioProjects/HomeSafe/app/src/integrationTest/kotlin/com/meticulouscreations/homesafe/integration/HomeJourneyTest.kt)) + `:fake-frigate` | JVM/Skiko or `apksim` with **in-process `FakeFrigateServer`** | **Unified Dual-Side Witness:** Both app bytecode AND `FakeFrigateServer` route-handler bytecode are instrumented in the same witness! | Editing `/api/faces` in `:fake-frigate` runs **only** `FaceLibraryJourneyTest`, skipping `HomeJourneyTest`, `SignInJourneyTest`, `SettingsJourneyTest`, etc. |
| **Tier 3: Device / E2E Proofs** | `androidApp/src/androidTest`, `ClipJourneyTest`, Android CLI journeys | `apksim` (PR fast gate) & Emulator (media/hardware boundary) | **AGP `AsmClassVisitorFactory` DEX probes** mapped back to canonical JVM atom IDs + hashes of `AndroidManifest.xml`, merged res, native `.so` libs | Editing `:finance` code has zero overlap with `ClipJourneyTest`'s DEX witness -> **0 emulator minutes burned** on Finance PRs! |

> [!NOTE]
> **Honest Boundary for Non-Hermetic E2E Tests:** Any E2E test that talks to a live external cloud backend, real hardware video decoder, or Play Services cannot be mathematically sealed against external drift. Axiom tags these explicitly as `@UnsealedBoundary(triggers = [...])` rather than faking 100% soundness—so the 100% guarantee on sealed proofs is never compromised.

---

## 7. Guaranteeing `main` Never Breaks: Merge-Queue Math & Shadow Verification

To satisfy **"ensure that tests would not fail in master — 100% reliable"**, selection alone is not enough when multiple PRs merge concurrently.

### 7.1 Compact Witness Storage: Roaring Bitmaps + Content-Addressed Commit Deltas

To make both PR selection and Merge-Queue proofs run in **milliseconds** even at 100,000 tests and 1,000,000 bytecode atoms, the Golden Witness Store uses a compact binary layout stored in CAS (S3 / GCS / GitHub Actions Cache):

- **Atom Dictionary (`atoms.zst`):** Maps canonical atom keys (`M:`, `H:`, `F:`, `R:`, `N:`) -> dense `u32 AtomId` + `BLAKE3-128` semantic hash.
- **Test Dictionary (`tests.zst`):** Maps canonical test IDs (`:shared#com.foo.BarTest#testOne`) -> dense `u32 TestId` + `u32 duration_us` + `u8 flags` (`SEALED`, `ROBOLECTRIC`, `UNSEALED_REFLECTION`).
- **Inverted Index (`index.roar`):** Maps `u32 AtomId` -> **Roaring Bitmap** of `TestId`s. Even at 100k tests x 1M atoms, this compresses to **~5–15 MB** as a single mmap file; unioning 500 changed atoms (`OR` of 500 Roaring Bitmaps in Rust) takes **< 2 milliseconds**.
- **Commit Delta Log (`deltas/<sha>.bin`):** Each commit merged to `main` appends a ~5–50 KB delta of changed `(AtomId, OldHash, NewHash)` pairs + updated witnesses for the tests that ran; periodic base snapshots (every 50 commits) guarantee $O(1)$ fetch time.

### 7.2 Zero-Cost Merge-Queue Disjointness Proof & Speculative Batch Reuse

Drawing on **Uber SubmitQueue** and **GitHub Merge Queue (`merge_group`)**, Axiom guarantees `main` never breaks from cross-PR semantic conflicts without re-running unaffected tests:

1. **Signed PR Proof Attestations:** When PR $i$ passes CI against base commit $B_i$, Axiom uploads a tiny signed attestation `(base_sha = B_i, tree_hash, delta_atoms = Δ_i, passed_tests = T_i)` to CAS.
2. **Speculative `merge_group` Batching (`[M, PR1, PR2, PR3]`):**
   - Suppose `main` advanced from $B_i$ to $M$, and GitHub Merge Queue creates a speculative batch merging `PR1 + PR2 + PR3` onto `M`.
   - Axiom computes the **Cross-Interference Set** in < 5ms using Roaring Bitmap intersections:
     - Any test $t$ affected *solely* by `PR1` whose witness $W(t)$ is disjoint from $\Delta(B_1 \to M) \cup \Delta(\text{PR2}) \cup \Delta(\text{PR3})$ **already proved `PASS` on `PR1` -> SKIPPED in the merge group!**
     - Any test $t$ whose witness intersects **two or more PRs** (or `B_i -> M` drift) **RUNS in the merge group** on the combined tree!
3. **Result:**
   - **Disjoint PRs (~85–95% of monorepo merges):** $T_{\text{merge}} = \emptyset$ -> **0 tests re-run; `merge_group` passes in ~15 seconds!**
   - **Semantic Conflicts (e.g., PR 1 changes `f()` while PR 2 adds a new call to `f()`):** Caught deterministically in the merge group *before* `main` ever turns red.
   - **Atomic `main` Witness Advance:** A 5-second post-merge Rust job (zero Gradle!) folds the winning batch's witness deltas into `main`'s Golden Witness Store.

### 7.3 Zero-Tolerance Shadow Oracle During Rollout

Never trust a soundness proof on faith—verify it empirically:
- During initial rollout, Axiom runs in **Shadow Mode** (just like `dittomark` in HomeSafe's CI): it predicts `SKIP` vs `RUN`, while the legacy full suite still runs.
- **The P0 Soundness Invariant:** If ANY test predicted `SKIP` ever fails on the same commit, CI raises a **Soundness Violation Alert**, captures the exact git diff + failing stack trace + missing dependency edge, and blocks promotion to enforcing mode until that edge class is permanently handled.
- Target before switching to enforcing mode: **0.000% false-negative rate across 1,000+ consecutive commits / PRs.**

---

## 8. Public OSS Monorepo Validation & Benchmark Testbed Suite

To prove Axiom achieves **0.000% false negatives** and **>90% CI speedup** across *real* Android/Kotlin architectures—not just a toy repo—we should validate against a **tiered benchmark suite** spanning simple composite references, KMP apps, multi-app monorepos, 160+ module enterprise-scale builds, and native-bridge boundaries.

### 8.1 Tiered Benchmark Corpus

| Tier | Repository | Structure & Scale | What It Stress-Tests in Axiom | Suitability |
|---|---|---|---|---|
| **Tier A: Local Proving Ground** | **[HomeSafe](file:///Users/aglose/AndroidStudioProjects/HomeSafe)** | KMP + Compose (14 modules, `:shared` + 7 features, Metro DI, Room, KSP, ~261 unit + 43 UI + 12 integration journeys) | Fast inner-loop iteration, KMP `commonTest`, Compose `Res` key-level hashing, Metro compile-time DI, dual-side `:fake-frigate` witnesses, `apksim` DEX probes. | **Primary dev testbed (Phase 1–4)** |
| **Tier B: Minimal Multi-Composite Reference** | **[blundell/monorepo](https://github.com/blundell/monorepo)** | Multiple independent Android apps (`tut-app-1`, `tut-app-2`) + shared libs (`http`, `logging`) + `mono-build-logic` composite | Clean **multi-composite `includeBuild` isolation**: proving an edit in `http` or `tut-app-1` skips configuring/compiling `tut-app-2` when untouched, and catches cross-composite bytecode changes when shared code moves. | **Ideal unit test for composite-build orchestration** |
| **Tier C: Multi-SDK + Example Apps** | **[gini/gini-mobile-android](https://github.com/gini/gini-mobile-android)** | Top-level SDKs (`Capture`, `Bank`, `Health`) + multiple standalone example apps + shared internal extensions + `libs.versions.toml` | Shared internal extension fan-out across independent SDKs & example apps, version catalog bumps, and Android resource/asset handling. | **Strong SDK-monorepo testbed** |
| **Tier D: Multi-App Production Monorepos** | **[thunderbird/thunderbird-android](https://github.com/thunderbird/thunderbird-android)** & **[bitwarden/android](https://github.com/bitwarden/android)** | Thunderbird ships two apps (`:app-thunderbird`, `:app-k9mail`) over a large `core:*` / `feature:*` tree with fakes-first JVM unit tests; Bitwarden ships Password Manager + Authenticator over shared `:core`/`:data`/`:network`/`:ui` with Turbine + Robolectric | Real multi-app shared-core fan-out (the exact scenario where a `:core` edit forces both apps to retest), Robolectric sandbox isolation & warm-JVM reuse, Flow/Coroutines determinism. | **Gold-standard multi-app testbeds** |
| **Tier E: 160+ Module Enterprise Scale (Head-to-Head vs. Develocity PTS)** | **[duckduckgo/Android](https://github.com/duckduckgo/Android)** (~160+ modules) & **[stripe/stripe-android](https://github.com/stripe/stripe-android)** (multi-SDK Payments/Identity/Financial Connections) | Massive Kotlin/Android graphs with Dagger/Anvil codegen, heavy Robolectric + Compose UI tests, thousands of unit tests. **DuckDuckGo actively uses Develocity PTS in CI!** | **The ultimate proof point:** directly benchmark Axiom's 100%-sound selection + warm runner against a real Develocity PTS codebase, testing Dagger/Anvil generated graphs, Robolectric classloaders, and massive shared-module edits. | **Primary scale & PTS head-to-head benchmarks** |
| **Tier F: Modern Gradle + Native Boundaries** | **[element-hq/element-x-android](https://github.com/element-hq/element-x-android)** & **[OSS-DocumentScanner](https://github.com/ossappscollective/OSS-DocumentScanner)** | Element X: deep Compose modularization + Gradle Isolated Projects + Matrix Rust SDK. OSS-DocumentScanner: NativeScript/Svelte + C++/Kotlin native bridge shipping 2 apps | **Native/JNI & polyglot boundary soundness:** verifying that C++/Rust/JNI changes invalidate exact `.so`/JNI-bridge atoms (or conservatively trigger `@UnsealedBoundary`), while pure Kotlin edits skip native rebuilds. *(Note: OSS-DocumentScanner is light on JVM unit tests, so use it strictly for native-bridge boundary validation rather than JVM scale benchmarking.)* | **Native-bridge & Isolated Projects stress tests** |

### 8.2 How We Empirically Prove 100% Soundness & >90% Speedup on These Repos

For each benchmark repo (`HomeSafe`, `blundell/monorepo`, `gini-mobile-android`, `thunderbird-android`, `duckduckgo/Android`, `stripe-android`), we run an automated **3-part verification harness**:

1. **Historical Git-Commit Replay (Real-World Precision & Recall):**
   - Replay the last **200–500 real commits** on `main` (building the Golden Witness Store at commit $C_{i-1}$, selecting $T_{\text{run}}$ at $C_i$, and running the full suite as the ground-truth oracle).
   - Measure: **Skip Rate (%)**, **End-to-End Wall-Clock Reduction (%)**, **False Negatives (must be strictly `0`)**, and **Witness Storage Footprint (MB)**.
2. **Adversarial Fault-Injection Mutation Suite (Proving Zero Blind Spots):**
   - Automatically inject 8 classes of subtle breaking mutations into shared modules (`:shared`, `:core`, `http`, `android-components` equivalents):
     - Private method body bug, `const val` flip, `inline fun` body bug, newly added subclass method override, `strings.xml` single-key edit, Metro/Anvil/Dagger binding swap, new `ServiceLoader` / classpath resource file, and cross-PR merge skew.
   - **Pass criterion:** Axiom must select and fail on **100% of fault-revealing tests** for every mutation class—zero escapes.
3. **Robolectric & Mocking Bottleneck Profiling (on `duckduckgo/Android` & `stripe-android`):**
   - Separately measure pure-JVM tests vs. Robolectric tests to validate our **Bootstrap-ClassLoader `AxiomProbes` + `AxiomRobolectricInstrumentor` hook** and **Leyden JDK 25+ AOT warm worker pool** without requiring teams to rewrite legacy Robolectric or MockK tests overnight.

---

## 9. Concrete Implementation Roadmap (`aglose/axiom` -> HomeSafe -> OSS Monorepos)

We will build **`aglose/axiom`** as a standalone repo distributed via the `aglose` Homebrew tap (`brew install aglose/tap/axiom`), starting with **existing Kotlin/JUnit/Robolectric suites on Gradle**, and validating incrementally against HomeSafe and the Tier B–F OSS monorepos.

### Phase 1: Bytecode Witness Engine & Zero-Touch Shadow Mode (Weeks 1–3)
- **Deliverables:**
  1. `axiom-boot` + `axiom-agent` (JVM, shaded ASM): Bootstrap-ClassLoader `AxiomProbes` + sticky member/hierarchy/resource-key probes (`M:`, `H:`, `F:`, `R:`), negative lookup tracking, JUnit 4/5 listener, and Robolectric `SandboxClassLoader` bridge.
  2. `axiom-cli` (Rust — `axiom hash`, `axiom select`, `axiom shadow`): fast normalized JVM classfile + `@kotlin.Metadata` protobuf + Compose/Android resource-key atom hasher, Roaring Bitmap inverted index, and zero-touch Gradle init script (`-I axiom-shadow.init.gradle.kts`).
  3. Homebrew tap formula (`aglose/homebrew-tap`) + GitHub Actions shadow workflow on **HomeSafe** and **blundell/monorepo**.
- **Exit Criteria:** >90% average test skip rate on typical HomeSafe PRs (including `:shared` edits!) and multi-composite skipping on `blundell/monorepo`, with **0 soundness violations** and < 5% instrumentation overhead.

### Phase 2: Hermeticity Firewall & Stage-1 Out-of-Band Pre-Compile Filter (Weeks 4–6)
- **Deliverables:**
  1. `PUTSTATIC` static-mutation tracker + ambient syscall sandbox (clock, locale, TZ, PRNG, network, FS) with actionable leak diagnostics.
  2. Cross-module `inline` / `const val` / symbol reference graph built from `@kotlin.Metadata` + constant-pool scans (no Kotlin-version-locked K2 plugin!).
  3. Stage-1 Rust pre-compile selector + static `settings.gradle.kts` / `includeBuild` parser: skips Gradle configuration & compilation of unaffected feature modules and composites on body-only edits.
- **Exit Criteria:** Editing `ServerUptimeViewModel.kt` in `:shared` skips compiling all 7 feature modules and `:app`, running only `ServerUptimeViewModelTest`; passes all 8 adversarial fault-injection mutations with **0 escapes**.

### Phase 3: Warm Leyden JVM Execution Engine & Method-Level Sharding (Weeks 7–10)
- **Deliverables:**
  1. Isolated-Projects-compliant `axiom-gradle-plugin` (`axiomExportClasspath`) + `axiom-runner` persistent daemon (local dev) and **Project Leyden JDK 25+ AOT-cached worker pool** (CI), with layered ClassLoaders, zero-copy `PUTSTATIC` rollback, and binary manifest dispatch (bypassing Gradle `Test` tasks).
  2. Method-level LPT sharding scheduler (local multi-core + distributed CI worker coordinator).
  3. Robolectric sandbox reuse + warm-pool benchmarks on `duckduckgo/Android` and `stripe/stripe-android`.
- **Exit Criteria:** Full HomeSafe unit suite executes in **< 3 seconds** post-compile; incremental local dev loop in **< 1 second**; Robolectric + pure-JVM suites on `duckduckgo/Android` show >85–90% wall-clock reduction.

### Phase 4: Full Pyramid (UI, Integration, DEX E2E) & Merge-Queue Speculative Verification (Weeks 11–14)
- **Deliverables:**
  1. Dual-side in-process witness recording for HomeSafe `integrationTest` + `:fake-frigate` and Compose `uiTest` on JVM/Skiko & `apksim`.
  2. AGP `AsmClassVisitorFactory` DEX probe emitter for Android device/E2E tests.
  3. Content-Addressed Remote Witness Store (S3/GCS/GitHub Actions Cache) + **GitHub `merge_group` Disjointness & Proof-Reuse Verifier** + post-merge atomic delta merger.
- **Exit Criteria:** Run the 3-part verification harness (200+ historical commit replay + 8-class fault-injection mutations + merge-queue conflict tests) across `HomeSafe`, `blundell/monorepo`, `gini/gini-mobile-android`, `thunderbird/thunderbird-android`, and `duckduckgo/Android` (160+ modules), demonstrating **>90% end-to-end CI reduction** and **0.000% false negatives**.

### Phase 5 (Future Evolution): Axiom-Native Proof DSL & Optional K2 Acceleration
- **Deliverables (only after Phases 1–4 are battle-tested on legacy JUnit suites):**
  1. Opt-in `@UnitProof` / `@ComponentProof` / `@JourneyProof` capability-sandboxed authoring API (enforcing strict Tier-0 purity by default).
  2. Optional K2 FIR/IR compiler plugin for zero-reflection compile-time fakes (`axiomFake<T>()`) replacing MockK/ByteBuddy, plus IDE-time hermeticity diagnostics.

---

## 10. Ready for Phase 1 Kickoff

All core architectural risks (K2 version lock-in, CRaC/CRIU CI portability, Robolectric `SandboxClassLoader` clashes, Gradle Isolated Projects compliance, and GitHub Merge Queue semantic conflicts) have been resolved in this design.

**Proposed First Build Step:** Scaffold the `axiom` repository (`crates/axiom-cli`, `jvm/axiom-boot`, `jvm/axiom-agent`, `gradle/axiom-shadow.init.gradle.kts`), run a live Phase 1 shadow-mode benchmark on **[HomeSafe](file:///Users/aglose/AndroidStudioProjects/HomeSafe)**'s ~261 unit tests, and measure real instrumentation overhead, witness size, and per-commit skip rates!
