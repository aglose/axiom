---
title: How It Works
---

# How It Works

Axiom replaces guesswork with a **3-stage deterministic proof pipeline** spanning pre-compile module planning, exact JVM bytecode witnessing, and warm isolated execution.

[![Axiom architecture](architecture.svg)](architecture.svg)

## Stage 1: Out-of-Band Pre-Compile Planner

Before invoking Gradle, `Stage1Selector` parses `settings.gradle(.kts)` and `build.gradle(.kts)` directly from disk across both single-root and rootless multi-composite (`includeBuild`) monorepos:

- Supports multi-line `include(...)`, shared `projectDir`, `TYPESAFE_PROJECT_ACCESSORS`, dynamic `eachFile` module discovery (e.g., DuckDuckGo's 206 modules), and Groovy `project(':...')`.
- Classifies every changed file conservatively (`NO_OP_NON_CODE`, `NO_OP_COMMENT_ONLY`, `BODY_ONLY_SAFE`, `ABI_OR_INLINE_PROPAGATE`, `RESOURCE_ONLY`, `BUILD_CONFIG_GLOBAL`).
- Skips compiling downstream modules and unaffected peer composites unless an ABI signature, `inline fun`, `const val`, or build script changed.

## Stage 2: Exact Bytecode Witness Engine

Axiom injects a **5.3 KB zero-dependency bootstrap bridge** (`axiom-boot.jar`) into the JVM Bootstrap ClassLoader and attaches a **308 KB shaded ASM agent** (`axiom-agent-all.jar`, relocating `org.objectweb.asm` → `dev.axiom.shadow.asm` with `0` classpath clashes).

### Automatic Test Framework Hooks
- **JUnit 4 & Robolectric 4.x:** Automatically instruments `RunNotifier` (`fireTestStarted`, `fireTestFailure`, `fireTestFinished`) and hooks `InstrumentationConfiguration$Builder.build()` to call `doNotAcquirePackage("dev.axiom.")`. Skips synthetic `$$robo$$*` trampoline entry probes while scanning moved bodies for `R$*`, `PUTSTATIC`, and taints.
- **JUnit 5:** Registers a `TestExecutionListener` automatically via `META-INF/services`.
- **Multi-thread / Coroutine Capture:** `AxiomProbes` uses a JVM-wide `volatile boolean[] activeProbes` bitset, capturing method and resource hits from spawned `Dispatchers.IO`, `Dispatchers.Default`, and executor threads at L1-cache speed (~1 ns per hit).

### Canonical Semantic Atoms

`AxiomCanonicalHasher` strips compiler noise (`LineNumberTable`, `LocalVariableTable`, constant-pool indices, timestamps) and hashes six semantic atom classes:

| Prefix | Meaning | What It Catches |
|---|---|---|
| `M:<cls>#<name><desc>` | Normalized method bytecode, control flow, try/catch, annotations | Any behavioral change inside an executed method (including `const val` / `inline fun` caller expansion) |
| `H:<cls>` | Superclass, interfaces, modifiers, sorted vtable, `<clinit>` hash, static fields | Newly added subclass overrides, interface changes, and cached `<clinit>` static-initializer mutations across tests via `GETSTATIC` |
| `F:<cls>#<field>` | Field descriptor, modifiers, constant initial value | Field layout and compile-time constant edits |
| `R:compose:<key>` / `R:android:<type>:<key>` | Per-key XML values across all locales | Single string/plural edits without invalidating unrelated UI tests |
| `ENV:robolectric` | All `AndroidManifest.xml`, `res/raw/*`, `assets/*`, and `composeResources/files/*` digests | Manifest and binary/JSON asset changes for Robolectric tests |
| `TDECL:<fqcn>#<method>` | Concrete `@Test` declarations (JUnit 4/5, parameterized, `kotlin.test`) | Newly added or renamed tests in a PR (`NEW_TEST`) |

### Conservative Taint Sealing (`[UNSEALED]`)

Any test that invokes dynamic or external-state APIs in application/test bytecode is marked `sealed=false` and **never skipped**:

- `Class.forName` (`REFLECTION_CLASS_FOR_NAME`)
- `ServiceLoader.load` (`REFLECTION_SERVICE_LOADER`)
- `Class.getResource*` / `ClassLoader.getResource*` (`CLASSPATH_RESOURCE_LOOKUP`)
- `System.getenv` (`ENV_VAR_LOOKUP`)
- `Files.read*` / `newInputStream` / `newBufferedReader` / `FileInputStream` / `FileReader` (`FILESYSTEM_READ`)

Any previously failed test (`PREVIOUSLY_FAILED`) or zero-atom test (`EMPTY_WITNESS`) is likewise never skipped.

## Compact Binary Store (`.axb`) & Commit Deltas (`.axd`)

`AxiomBinaryStore` compresses the Golden Witness Store using a deduplicated atom dictionary and delta-varint inverted posting lists wrapped in GZIP:

- **HomeSafe (`159,255` atoms, `3,679` tests):** `144.33 MB` text → **`4.23 MB` `.axb`** (**34.2× compression**).
- **Load + Query:** **`109 ms`** load + **`0.26 ms` (`257 µs`)** `BitSet` union query.
- **Atomic Main Advances:** `.axd` commit deltas store only upserted/removed atoms and re-run witnesses per merge commit.

## Stage 3: Warm Isolated Execution (`AxiomRunner` & `AxiomDaemon`)

Gradle `Test` tasks incur seconds of daemon coordination and worker startup even for 3 tests. `AxiomRunner` executes JUnit 4 and JUnit 5 tests directly from the exported `classpaths.tsv` manifest:

- **Per-worker isolated `URLClassLoader` pools (`ThreadLocal`)** eliminate `Dispatchers.Main` and static-singleton races across parallel classes.
- **LPT (Longest Processing Time) class-batch sharding** balances workers using recorded `duration_us` witnesses.
- **Automatic module-CWD retry** keeps legacy relative-path tests passing without modification.
- **Project Leyden `-XX:AOTCache` (JDK 25)** cuts cold selected runs to **`335–381 ms`**; **`AxiomDaemon`** keeps workers hot in memory for **`87 ms`** runs.
