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
- **Multi-thread / Coroutine Capture:** `AxiomProbes` uses a JVM-wide probe array, capturing method and resource hits from spawned `Dispatchers.IO`, `Dispatchers.Default`, and executor threads at L1-cache speed (~1 ns per hit).

### Values Computed Once, Read by Later Tests

Tests share a worker JVM, so a value computed once is read by every later test without its code running again. A witness therefore holds more than what ran between a test's start and finish:

- **Before the test starts:** the constructor and field initializers of the test instance, `@BeforeAll` / `@BeforeClass`, class rules and parameter providers run before JUnit reports a start. They are recorded for every test of the class. Code that test discovery runs is recorded for every test of the JUnit Platform plan.
- **Static initializers:** what a `<clinit>` ran (an `object`, a companion, an enum, a top-level `val`) is recorded against the class. Every test that uses the class gets it, whichever test, or fixture, initialized it. A use of a class is also a use of its superclass and interfaces.
- **`by lazy`:** call sites of `kotlin.Lazy.getValue()` are bracketed. The first read records what the initializer ran, per lazy instance; a test that reads the value later gets it.
- **Memoized statics:** a static field written outside a static initializer (a hand-written cache, a lazily created singleton, a fixture stored by `@BeforeAll`) is state one test leaves for the next. A test that reads it without writing it first inherits the whole witness of the test that wrote it.
- **When it cannot be known:** tests that overlap on different threads of one JVM, a finish without a start, and readers of a class whose initializer was still running when a test ended are marked `[UNSEALED]` and never skipped.
- **Code a method creates without running it:** a lambda, a coroutine body, a local or anonymous class, a method reference. When it runs is up to whoever holds it, and that can be after the test ended. A test that ran the method depends on that code too (`axiom snapshot` adds it, transitively, from the class files' `EnclosingMethod` and `invokedynamic` method handles).
- **Anything else a JVM can hold:** a map a singleton holds, a library's cache, a system property. By default (`-Daxiom.isolation=class`) the capture runs every test class in a JVM of its own, and every witness also holds everything that ran earlier in that JVM: the class's fixtures and its earlier tests. That covers any value, however it is held, for about twice as many tests selected and three times the capture time on HomeSafe. `-Daxiom.isolation=jvm` keeps the build's forking and only what the points above follow. Under the JUnit Platform, Gradle starts a JVM for every class file in the test classes dirs, test class or not, which is part of that capture cost. Where one JVM still runs more than one class, witnesses keep the earlier ones: sound, and more tests are selected.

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

### Exact lookups, and taints for what cannot be tracked (`[UNSEALED]`)

Some code reaches things by name at run time instead of calling them. Where Axiom can capture the name, the test gets an exact dependency and is skipped until that thing changes:

| Call in application, test or library bytecode | Recorded as | Re-evaluated at `select` |
|---|---|---|
| `Class.forName(name)` | `H:<class>` | The class is added, removed or changes shape. Classes outside the repository are trusted like any library code. |
| `Class/ClassLoader.getResource*(name)`, `getSystemResource*` | `RES:<resource name>` | Any source file in the repository whose path ends with that name changes, appears or disappears (so a file that would shadow the resource counts too). |
| `Files.read*` / `newInputStream` / `newBufferedReader` / `lines`, `FileInputStream`, `FileReader`, Kotlin `File.readText` / `readBytes` / `readLines` | `FILE:<repo path>` | The file's content changes, or it appears or disappears. |
| `ServiceLoader.load(service)` / `load(service, loader)` | `RES:META-INF/services/<service>` and `SVC:<service>` | A hand-written registration file for the service changes, appears or disappears, or the set of repository classes registered for it changes in any `META-INF/services/<service>` file, source or build output (so a registration generated by an annotation processor counts). Providers from libraries are trusted like any library code; a provider's own code is covered by its `M:`/`H:` atoms once it is instantiated. |

`axiom snapshot` settles each lookup against the repository. A lookup that cannot be watched keeps its test `sealed=false`, and such a test is **never skipped**:

- a file outside the repository, or under a `build` directory (`FILE_OUTSIDE_REPO`, `FILE_IN_BUILD_DIR`);
- a classpath resource that exists only as build output, with no byte-identical source file: generated, or rewritten by resource filtering (`RESOURCE_HAS_NO_SOURCE_FILE`);
- a service registration file that was generated when the test ran, for example by `@AutoService` (`SERVICE_FILE_GENERATED`);
- a resource that was not found, or a call shape whose argument cannot be captured (`CLASSPATH_RESOURCE_LOOKUP`, `REFLECTION_CLASS_FOR_NAME`, `FILESYSTEM_READ`);
- `ServiceLoader.load(ModuleLayer, ...)` (`REFLECTION_SERVICE_LOADER`) and `System.getenv` (`ENV_VAR_LOOKUP`), always.

Files under `java.io.tmpdir` are scratch files the test wrote itself and are not recorded. `axiom snapshot` prints how many tests are unsealed, the reasons, and the call sites that unseal the most tests; `--unsealed-out <file.tsv>` writes the full list.

Any previously failed test (`PREVIOUSLY_FAILED`) or zero-atom test (`EMPTY_WITNESS`) is likewise never skipped.

## Compact Binary Store (`.axb`) & Commit Deltas (`.axd`)

`AxiomBinaryStore` compresses the Golden Witness Store using a deduplicated atom dictionary and delta-varint inverted posting lists wrapped in GZIP:

- **HomeSafe (`159,255` atoms, `3,679` tests):** `144.33 MB` text → **`4.23 MB` `.axb`** (**34.2× compression**).
- **Load + Query:** **`109 ms`** load + **`0.26 ms` (`257 µs`)** `BitSet` union query.
- **Atomic Main Advances:** `.axd` commit deltas store only upserted/removed atoms and re-run witnesses per merge commit.

## Stage 3: Warm Isolated Execution (`AxiomRunner` & `AxiomDaemon`)

Gradle `Test` tasks incur seconds of daemon coordination and worker startup even for 3 tests. `AxiomRunner` executes JUnit 4 and JUnit 5 tests directly from the exported `classpaths.tsv` manifest:

- **Worker JVMs launched like Gradle's:** one worker per `Test` task, started in the task's working directory with its classpath as the application class path and its system properties and JVM arguments, so relative paths, `getSystemResource`, ArchUnit freeze stores and `-ea` behave as under Gradle.
- **LPT (Longest Processing Time) class-batch sharding** balances workers using recorded `duration_us` witnesses.
- **Memory-aware:** workers are sized from the memory that is free, and paused or stopped while the run is short of it.
- **Order-dependent classes** that fail after other classes in the same JVM are run again alone before they count as failed.
- **Project Leyden `-XX:AOTCache` (JDK 25)** cuts cold selected runs to **`335–381 ms`**; **`AxiomDaemon`** keeps workers hot in memory for **`87 ms`** runs.
