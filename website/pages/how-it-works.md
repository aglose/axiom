---
title: How It Works
---

# How It Works

Axiomatic uses a **3-stage witness-based pipeline** spanning pre-compile module planning, JVM bytecode and task-environment witnessing, and forked or Gradle-filtered test execution.

[![Axiomatic architecture](architecture.svg)](architecture.svg)

## Stage 1: Out-of-Band Pre-Compile Planner

Before invoking Gradle, `Stage1Selector` parses `settings.gradle(.kts)` and `build.gradle(.kts)` directly from disk across both single-root and rootless multi-composite (`includeBuild`) monorepos:

- Supports multi-line `include(...)`, shared `projectDir`, `TYPESAFE_PROJECT_ACCESSORS`, dynamic `eachFile` module discovery (e.g., DuckDuckGo's 206 modules), and Groovy `project(':...')`.
- Classifies every changed file conservatively (`NO_OP_NON_CODE`, `NO_OP_COMMENT_ONLY`, `BODY_ONLY_SAFE`, `ABI_OR_INLINE_PROPAGATE`, `RESOURCE_ONLY`, `BUILD_CONFIG_GLOBAL`).
- Counts documentation, images and files in directories such as `config/` as changes too, because a build can copy them into a test's resources under another name. If such a file belongs to no module, every module is prepared.
- Proposes which modules to prepare. The GitHub Action uses full preparation by default. Set `scoped-prep: true` to try the narrower plan with fallback checks.

## Stage 2: Bytecode & Environment Witness Engine

Axiomatic injects a zero-dependency bootstrap bridge (`axiom-boot.jar`) into the JVM Bootstrap ClassLoader and attaches a shaded ASM agent (`axiom-agent-all.jar`, relocating `org.objectweb.asm` → `dev.axiom.shadow.asm` to avoid classpath clashes).

### Automatic Test Framework Hooks
- **JUnit 4 & Robolectric 4.x:** Automatically instruments `RunNotifier` (`fireTestStarted`, `fireTestFailure`, `fireTestFinished`) and hooks `InstrumentationConfiguration$Builder.build()` to call `doNotAcquirePackage("dev.axiom.")`. Skips synthetic `$$robo$$*` trampoline entry probes while scanning moved bodies for `R$*`, `PUTSTATIC`, and taints.
- **JUnit 5 / JUnit Platform:** Registers a `TestExecutionListener` automatically via `META-INF/services`.
- **TestNG, Spock and Kotest:** One witness per test class or spec, whose id is the class name. It covers shared fields, setup, data rows, inherited features and nested contexts, and it passes only if all of them passed. A change that affects one case selects the whole class. TestNG hands all classes of a JVM to one run, so each of them gets what the others ran too. Tests that overlap (`parallel`, concurrent specs) and specs with a skipped case always run.
- **Unsupported engines:** Axiomatic does not select the tests of other engines, such as jqwik and Cucumber, leaves their tasks out of the manifest with a warning, and the filter script runs them in full.
- **Multi-thread / Coroutine Capture:** `AxiomProbes` uses a JVM-wide probe array, capturing method and resource hits from spawned `Dispatchers.IO`, `Dispatchers.Default`, and executor threads.

### Values Computed Once, Read by Later Tests

Tests share a worker JVM, so a value computed once is read by every later test without its code running again. A witness therefore holds more than what ran between a test's start and finish:

- **Before the test starts:** the constructor and field initializers of the test instance, `@BeforeAll` / `@BeforeClass`, class rules and parameter providers run before JUnit reports a start. They are recorded for every test of the class. Code that test discovery runs is recorded for every test of the JUnit Platform plan.
- **Static initializers:** what a `<clinit>` ran (an `object`, a companion, an enum, a top-level `val`) is recorded against the class. Every test that uses the class gets it, whichever test, or fixture, initialized it. A use of a class is also a use of its superclass and interfaces.
- **`by lazy`:** call sites of `kotlin.Lazy.getValue()` are bracketed. The first read records what the initializer ran, per lazy instance; a test that reads the value later gets it.
- **Memoized statics:** a static field written outside a static initializer (a hand-written cache, a lazily created singleton, a fixture stored by `@BeforeAll`) is state one test leaves for the next. A test that reads it without writing it first inherits the whole witness of the test that wrote it.
- **When it cannot be known:** tests that overlap on different threads of one JVM, a finish without a start, and readers of a class whose initializer was still running when a test ended are marked `[UNSEALED]` and never skipped.
- **Code a method creates without running it:** a lambda, a coroutine body, a local or anonymous class, a method reference. When it runs is up to whoever holds it, and that can be after the test ended. A test that ran the method depends on that code too (`axiomatic snapshot` adds it, transitively, from the class files' `EnclosingMethod` and `invokedynamic` method handles).
- **Classes that were loaded but ran no code:** a JSON mapper or a validator reads the fields and annotations of a class by reflection. A test gets `H:<class>` of every repository class that was loaded while it ran, and of those its code names as `Type.class`. Loading a test class only to look for tests in it does not count, nor does a class nested in it, except for the tests of that class.
- **Anything else a JVM can hold:** a map a singleton holds, a library's cache, a system property. By default (`-Daxiom.isolation=class`) the capture starts a new JVM every few test classes (4, or `-Daxiom.classesPerJvm`), and every witness also holds everything that ran earlier in that JVM: fixtures, earlier tests and earlier classes. That captures additional dependencies at the price of more tests selected; with one class per JVM fewer are, and the capture takes longer. `-Daxiom.isolation=jvm` keeps the build's forking and only what the points above follow.

### Canonical Semantic Atoms

`AxiomCanonicalHasher` strips compiler noise (`LineNumberTable`, `LocalVariableTable`, Kotlin `SourceDebugExtension`/`DebugMetadata`, Compose source-info metadata, constant-pool indices, timestamps) and hashes semantic atom classes:

| Prefix | Meaning | What It Catches |
|---|---|---|
| `M:<cls>#<name><desc>` | Normalized method bytecode, control flow, try/catch, annotations | Behavioral changes inside an executed method (including `const val` / `inline fun` caller expansion) |
| `H:<cls>` | Superclass, interfaces, modifiers, sorted vtable, `<clinit>` hash, and what reflection sees: every field with its annotations, generic types, parameter names, method annotations, record components, nested classes, Kotlin metadata | Newly added subclass overrides, interface changes, a renamed or annotated field that a JSON mapper reads, and cached `<clinit>` static-initializer mutations across tests via `GETSTATIC` |
| `F:<cls>#<field>` | Field descriptor, modifiers, constant initial value | Field layout and compile-time constant edits |
| `R:compose:<key>` / `R:android:<type>:<key>` / `R:compose-file:<path>` | Per-key XML/drawable/font resources and Compose file reads | Single string/resource edits without invalidating unrelated UI tests |
| `ENV:robolectric` / `ENV:android` | `AndroidManifest.xml`, `res/raw/*`, `assets/*`, and `composeResources/files/*` digests | Manifest and binary/JSON asset changes for Robolectric and APKSim agent captures |
| `TASK:<id>` / `TASK_RES:<id>` | Per-task runtime classpath, library JARs, `R.jar` schema, launch JVM args/properties, env-override digest, and task filters | Dependency upgrades, JVM option edits, and Gradle test-task configuration changes (when `--manifest` is supplied) |
| `TDECL:<fqcn>#<method>` / `TMEM:<task>\|<test>` | Concrete `@Test` declarations and per-task test membership | Newly added, renamed, inherited, or newly enabled tests (`NEW_TEST` / `NEW_TASK_MEMBER`) |
| `HEIR:<task>\|<test class>\|<test>` | That a concrete test class inherits a `@Nested` test of a base class or interface, with the supertypes and annotations on the way to it | A test class that starts or stops extending a class with `@Nested` tests, also through classes in between (`NEW_TASK_MEMBER`). JUnit reports such a test under the class that declares it, so its id does not change |

### Exact lookups, and taints for what cannot be tracked (`[UNSEALED]`)

Some code reaches things by name at run time instead of calling them. Where Axiomatic can capture the name, the test gets an exact dependency and is skipped until that thing changes:

| Call in application, test or library bytecode | Recorded as | Re-evaluated at `select` |
|---|---|---|
| `Class.forName(name)` | `H:<class>` | The class is added, removed or changes shape. Classes outside the repository are trusted like any library code. |
| `Class/ClassLoader.getResource*(name)`, `getSystemResource*` | `RES:<resource name>` | Any source file in the repository whose path ends with that name changes, appears or disappears (so a file that would shadow the resource counts too). For a resource that was not found, with a manifest: it appears anywhere on the test task's classpath (`TASK:`). |
| `Files.readString` / `readAllLines` / `readAllBytes` / `newInputStream` / `newBufferedReader` / `lines` / `copy` / `size`, `FileInputStream`, `FileReader`, `Scanner`, `RandomAccessFile`, `FileChannel.open`, `File.length` / `lastModified`, `openStream()` on a `file:` URL, Kotlin `File.readText` / `readBytes` / `readLines` / `copyTo` | `FILE:<repo path>` | The file's content changes, or it appears or disappears. A new modification time alone changes nothing. |
| `File.exists` / `isFile` / `isDirectory`, `Files.exists` and similar | `TYPE:<repo path>` | A file or directory appears there, disappears, or one replaces the other. |
| `File.list` / `listFiles`, `Files.list` / `newDirectoryStream`, Kotlin's `File.walk` for each directory it visits | `DIR:<repo path>` | An entry of the directory is added, removed or renamed. |
| `Files.walk` | `TREE:<repo path>` | An entry in the directory or in any directory below it is added, removed or renamed. |
| Any of these listings, if it reaches build outputs | also `DIR:build` | The list of classes changes in a jar that the test's task uses. |
| `ServiceLoader.load(service)` / `load(service, loader)` | `RES:META-INF/services/<service>` and `SVC:<service>` | A hand-written registration file for the service changes, appears or disappears, or the set of repository classes registered for it changes in any `META-INF/services/<service>` file, source or build output (so a registration generated by an annotation processor counts). Providers from libraries are trusted like any library code; a provider's own code is covered by its `M:`/`H:` atoms once it is instantiated. |

`axiomatic snapshot` settles each lookup against the repository. An observed lookup that Axiomatic flags as untrackable keeps its test `sealed=false`, and such a test is **never skipped**:

- a file outside the repository, other than `/etc/*`, `/proc/version` and `/proc/cmdline`, whose content is compared between the capture, the snapshot and the PR; or under a build output directory: `build`, or `target` beside a `pom.xml` (`FILE_OUTSIDE_REPO`, `FILE_IN_BUILD_DIR`);
- a listing by your own code of a build output directory (`DIRECTORY_IN_BUILD_DIR`), or of a directory that Axiomatic does not compare, such as one with more than 10,000 entries (`DIRECTORY_NOT_TRACKED`);
- `Files.find`, `Files.walkFileTree`, or opening a jar, zip or class file as a file (`ARCHIVE_ENUMERATION`), and asking whether a file in the repository is executable (`FILESYSTEM_METADATA`);
- a class that Axiomatic could not add its probes to, for example because a method is too large (`TRANSFORM_FAILED`, with the name of the class). Every test that runs later in the same JVM is then unsealed;
- a classpath resource that exists only as build output, with no byte-identical source file: generated, or rewritten by resource filtering (`RESOURCE_HAS_NO_SOURCE_FILE`);
- a service registration file that was generated when the test ran, for example by `@AutoService` (`SERVICE_FILE_GENERATED`);
- a resource that was not found (`CLASSPATH_RESOURCE_LOOKUP`), unless the snapshot has a manifest, the lookup went through the JVM's own class loader, the test JVM had exactly the classpath that the manifest lists, and the name is a file name with a dot in it, no directory and no class. These also keep the test unsealed: a JVM option that adds places to look or that Axiomatic does not know (`-Xbootclasspath/a`, `--patch-module`, `--module-path`), also from an `@file` or `JAVA_TOOL_OPTIONS`; a Java agent other than Axiomatic's, JaCoCo's or a downloaded one without options that the task names, such as Mockito's; a `Class-Path` in a jar that leads off the classpath; and a link to a directory inside a classpath directory. Other class loaders can look anywhere, among them Robolectric's sandbox (the optional locale data that Android's own ICU looks for is tracked there);
- a call shape whose argument cannot be captured (`CLASSPATH_RESOURCE_LOOKUP`, `REFLECTION_CLASS_FOR_NAME`, `FILESYSTEM_READ`);
- `ServiceLoader.load(ModuleLayer, ...)` (`REFLECTION_SERVICE_LOADER`) and `System.getenv` (`ENV_VAR_LOOKUP`), always.

A dynamic proxy records its interfaces and their annotations. Scratch files under the JVM's temporary directory are not dependencies, unless the checkout itself is there. Keep external services and cross-process state on full runs. `axiomatic snapshot` prints how many tests are unsealed, the reasons, and the call sites that unseal the most tests; `--unsealed-out <file.tsv>` writes the full list.

Any previously failed test (`PREVIOUSLY_FAILED`) or zero-atom test (`EMPTY_WITNESS`) is likewise never skipped.

Because instrumentation only hooks a finite set of JDK/Kotlin APIs and tracks in-JVM state, reads through unmodeled file APIs, files read by a child process, and external state can still be missed. See [Selection Model & Limits](soundness.md#4-honest-limitations--recommended-rollout).

## Compact Binary Store (`.axb`) & Commit Deltas (`.axd`)

`AxiomBinaryStore` compresses the Golden Witness Store using a deduplicated atom dictionary and delta-varint inverted posting lists wrapped in GZIP:

- **HomeSafe (`159,255` atoms, `3,679` tests):** `144.33 MB` text → **`4.23 MB` `.axb`** (**34.2× compression**).
- **Load + Query:** **`109 ms`** load + **`0.26 ms` (`257 µs`)** `BitSet` union query.
- **Atomic Main Advances:** `.axd` commit deltas store only upserted/removed atoms and re-run witnesses per merge commit.

## Stage 3: Forked Worker Runner, Local Daemon, or Gradle Filter

Gradle `Test` tasks add daemon coordination and task-startup overhead even when only a few tests are selected. Axiomatic offers three ways to run selected tests:

- **`axiomatic run` (`AxiomRunner`):** Executes JUnit 4 (including Robolectric 4.x and JUnit 3) and JUnit 5 / JUnit Platform tests (including ArchUnit `@ArchTest` fields and `[engine:...]` unique IDs) directly from `classpaths.tsv`:
  - **Worker JVMs launched like Gradle's:** one worker per `Test` task, started in the task's working directory with its classpath as the application class path, its system properties and JVM arguments, and hash-verified environment overrides from the owner-only `0600` `<manifest>.env` sidecar.
  - **LPT (Longest Processing Time) class-batch sharding** balances workers using recorded `duration_us` witnesses.
  - **Memory-aware:** workers are sized from available memory (and cgroup limits on Linux), and paused or preempted under memory pressure. Heavy classes (such as ArchUnit) run on a dedicated heavy heap.
  - **Order-dependent retries:** classes that fail after other classes in the same JVM are retried alone before counting as failed.
  - **Reports:** console logs, JUnit XML (`--junit-xml`), and TSV and metrics files (`--reconcile-out`, `--metrics-out`). There is no HTML report and no coverage.
  - **Inherited `@Nested` tests:** a selected `Contract$Shared#one` runs once in every concrete test class of the task that inherits it, as in Gradle. All of these runs have the same id, so the result fails if one of them fails.
  - **Limits:** `axiomatic run` does not run TestNG, and does not enforce Gradle `Test.include`, `TestFilter` include/exclude patterns, JUnit 4 categories, or closure `Spec`s (only `Test.exclude` and JUnit Platform tag/engine filters).
- **`axiomatic daemon` / `axiomatic daemon-run` (`AxiomDaemon`):** Keeps per-task class loaders warm for local runs of pure JVM tests. The daemon uses its own working directory and JVM arguments, so prefer `axiomatic run` in CI.
- **Gradle-native filtering (`axiom-filter.init.gradle.kts`):** Runs selected tests inside Gradle's own `Test` tasks (`--gradle-filter-out` / `--gradle-tasks-out`) when you need HTML reports, coverage, TestNG, or Gradle's own test filters and listeners.
