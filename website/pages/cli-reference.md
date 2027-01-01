---
title: CLI & Init Scripts
---

# CLI & Init Scripts Reference

## CLI Commands

The release bundle provides both `axiomatic` and the original `axiom` command. The flags and file formats are the same. Each Homebrew formula installs only its own command.

<a id="axiom-path"></a>

### `axiomatic path <target>`
Prints the resolved path inside the installed Axiomatic bundle (symlink-safe for Homebrew and manual installs).

- `axiomatic path home` — Axiomatic installation root
- `axiomatic path shadow-init` — path to `axiom-shadow.init.gradle.kts`
- `axiomatic path export-init` — path to `axiom-export.init.gradle.kts`
- `axiomatic path graph-init` — path to `axiom-graph.init.gradle.kts`
- `axiomatic path filter-init` — path to `axiom-filter.init.gradle.kts` *(v0.3.0)*
- `axiomatic path build-status-init` — path to `axiom-build-status.init.gradle.kts`, which records whether the compile succeeded
- `axiomatic path maven-extension` — path to `axiom-maven.jar`, the [experimental Maven extension](maven.md)
- `axiomatic path agent-jar` — path to shaded `axiom-agent-all.jar`

<a id="axiom-composites"></a>

### `axiomatic composites`
Parses single-root or rootless multi-composite Gradle workspaces natively in Rust (`< 1 ms`).

```bash
axiomatic composites --repo <dir>
```

<a id="axiom-replay"></a>

### `axiomatic replay`
Replays historical git commits (`--first-parent -m`) through the Stage-1 planner (and optional `.axb`/`.axg` golden store) to measure expected zero-compile and test-skip rates.

```bash
axiomatic replay --repo <dir> [--golden <golden.axb>] [--commits 50]
```

<a id="axiom-snapshot"></a>

### `axiomatic snapshot`
Hashes all compiled `.class` files, XML resource keys, manifests, raw assets, and `@Test` declarations, and combines them with captured `.jsonl` witnesses into a `.axg` Golden Witness Store.

```bash
axiomatic snapshot --repo <dir> --witness-dir <dir> --out <golden.axg> [--manifest <classpaths.tsv>] [--target android|desktop] [--unsealed-out <file.tsv>]
```

- **One version for everything.** Use the CLI, both JARs and the init scripts of one release. A store that v0.11.0 or older wrote is refused with a message: record a new one, and change the cache key if you chose it yourself. A store of v0.12.0 is read, but selects every test until you record a new one. Witness files of v0.12.0 are refused.
- **Complete captures only.** Snapshot compares the witnesses with the results that Gradle reported and refuses a capture that lost some. The files `*.jsonl.expected`, `*.jsonl.gradle` and `*.jsonl.loads` belong to the capture. Without the last one, an edit to a class that no test uses selects its whole task.
- **Tasks the capture did not run.** If the manifest has such a test task, snapshot warns and its tests are always selected. If `-Daxiom.export.tasks` was set in the capture, that is an error, except for a task that the build's own `onlyIf` turned off.
- **Failed setup or teardown.** If a class fails in `@BeforeAll`, `@BeforeClass` or their counterparts, all its tests are selected until a capture in which they pass. `axiomatic promote` refuses such a capture.
- `--allow-empty` accepts a capture without witnesses. It is meant for APKSim baselines.

<a id="axiom-pack"></a>

### `axiomatic pack`
Compresses a `.axg` text store into a compact binary `.axb` store (dictionary + delta-varint posting lists + GZIP).

```bash
axiomatic pack --golden <golden.axg> --out <golden.axb>
```

<a id="axiom-select"></a>

### `axiomatic select`
Computes `RUN` and `SKIP` sets from recorded dependencies against a `.axb` or `.axg` Golden Witness Store. Pass `--manifest` and `--gradle-filter-out` to emit a task-scoped TSV for `axiom-filter.init.gradle.kts`, and `--gradle-tasks-out` to get the paths of the test tasks that have selected tests, one per line, so the Gradle invocation can name exactly those tasks.

With `--manifest`, every selected test must be in a test task of the manifest. A selected test whose class was deleted at HEAD is left out (with a note). One whose class still exists but whose test task is not in the manifest (not exported, or its classpath could not be resolved) fails the step with exit code **4**: nothing would run it.

A change to how a test task starts its JVM selects every test of the task. That includes the options in an argument file (`jvmArgs("@test-jvm.args")`), where comments do not count, and any edit to a `-XX:VMOptionsFile` or `-XX:Flags` file.

```bash
axiomatic select \
  --repo <dir> \
  --golden <golden.axb> \
  [--target android|desktop] \
  [--out <selected.txt>] \
  [--manifest <classpaths.tsv> --gradle-filter-out <selected-by-module.tsv> [--gradle-tasks-out <tasks.txt>]] \
  [--verbose]
```

- `--build-status <file>` refuses (exit **3**) unless the stamp of `axiom-build-status.init.gradle.kts` says that the build succeeded. Old class files can otherwise make a changed module look unchanged.
- `--heavy-out <file>` also writes the selected tests that need the heavy worker, one per line. It needs `--manifest`.
- `--durations-out <file>` writes the selected ids with their recorded time in microseconds, for [sharding](ci-and-merge-queue.md#split-a-selection-over-several-machines).
- `--reasons-out <file>` shows what the selection costs. It is a TSV with the columns `tasks`, `reason`, `lane`, `selected` (number of tests) and `historical_us` (their recorded time together), the most expensive group first. Every selected test is counted once. A new test has no recorded time. The file has task names, but no test ids or paths.

| `reason` | Why the tests run |
|---|---|
| `code-change` | Code that they ran changed, or a class that is [never recorded](soundness.md) |
| `file-or-resource-change` | A file, directory, resource or service registration that they looked up changed |
| `jar-change`, `task-change` | A library jar, or another input of the test task, changed |
| `discovery` | They are new, or new in this task |
| `previous-failure`, `empty-witness`, `unsealed` | They run for every change: they failed in the baseline, nothing was recorded, or Axiomatic cannot track all they depend on |

If several apply, the first one in this table counts. `lane` is `heavy` for tests that need the heavy worker, such as ArchUnit classes, and `fast` for the others.

<a id="axiom-verify"></a>

### `axiomatic verify`
Compares selection with recorded `.jsonl` outcomes. Exit **2** indicates a recorded failure outside the selected set. Missing expected results can produce exit **1**. Check Gradle’s reports independently for tests absent from both inputs.

```bash
axiomatic verify \
  --repo <dir> \
  --golden <golden.axb> \
  --actual-witness-dir <dir> \
  [--manifest <classpaths.tsv>] \
  [--target android|desktop] \
  [--report-out <verify.json>]
```

`--report-out` writes the result as JSON: `result` (`verified`, `missed` or `incomplete`), the number of tests, selected tests and missing results, and the names of the new failures, the missed ones and those that passed on a retry (`flaky`). The file is written for every comparison, whatever the exit code. No file means that nothing was compared.

<a id="axiom-audit"></a>

### `axiomatic audit`
Measures whether witnesses are complete. Runs a sample of tests **each alone in a fresh JVM** with the recorder attached, and compares what each ran with its recorded witness. A test that runs alone has to run everything it depends on itself; code it ran that its witness lacks is a dependency the shared-JVM recording lost, and a change to that code would not select the test. Exits with code **2** if any sampled test has one. No mutation and no failing test is needed.

```bash
axiomatic audit \
  --manifest <classpaths.tsv> \
  --golden <golden.axb> \
  [--sample 100] [--seed 1] [--tests @ids.txt] \
  [--packages com.example] \
  [--jobs 4] [--out <dir>] [--timeout-seconds 600]
```

- Only tests recorded as passed and sealed are sampled: the others run on every PR whatever their witness says.
- Only executed code (`M:`, `H:`) that the golden store hashes is compared, so classes of the JDK and of library jars outside the repository are not reported. `--witness-dir <dir>` compares with raw witnesses instead, without that filter. Their lookups are not settled, so a test that read a file, a resource or a service registration counts as unsealed and is not sampled: audit those with `--golden`, or name them with `--tests`.
- A class that was loaded but ran no code is not compared: which test loads it first depends on the order.
- `--packages` must be what the witnesses were recorded with (`-Daxiom.packages`), if anything.
- `--out` keeps `missing.tsv` (test id, missing atom), the isolated witnesses and the log of every isolated run. A test that passes in the recorded run and fails alone is listed in `failed-alone.txt`: it needs state another test leaves, and is not compared.
- Each isolated run is one `axiomatic run` of one test: about half a second per test for plain JVM tests, `--jobs` at a time. `--sample 100000` or `--tests ALL` runs every candidate.
- Exit code 2 if a test ran code its witness lacks; 1 if the audit compared no test, or a test asked for left no witness (a timeout, an unknown id); 0 otherwise.
- `--out`'s `witness/` folder holds what each test ran alone. Snapshot it together with a capture (one directory that holds both) to add those runs to the store, for instance for a test whose path depends on timing.

<a id="axiom-stage1"></a>

### `axiomatic stage1`
Runs the out-of-band Stage-1 pre-compile planner for a unified git diff or comma-separated file list. Pass `--graph` (exported via `axiom-graph.init.gradle.kts`) to include exact dependencies injected by binary Gradle convention plugins.

```bash
axiomatic stage1 --repo <dir> [--golden <golden.axb>] [--graph <module-graph.tsv>] [--diff-file <pr.diff> | --changed <csv>]
```

A changed file that belongs to no module, such as `CHANGELOG.md` or `config/rates.json`, prepares every module: any of them may copy it. So does `services/config/rates.json` if there is a module `services:rates`. See the [limits](soundness.md#4-honest-limitations--recommended-rollout).

<a id="axiom-run"></a>

### `axiomatic run`
Executes selected tests (or `ALL`) on forked worker JVMs that are started the way Gradle starts the test JVM of each `Test` task. Supports JUnit 4, Robolectric 4.x, JUnit 5, ArchUnit `@ArchTest` fields, and JUnit Platform `[engine:...]` unique IDs. Fails closed if `0` requested tests match the manifest, and exits 1 if any requested test is on no module classpath (it did not run) unless `--allow-unmatched` is passed.

```bash
axiomatic run \
  --manifest <classpaths.tsv> \
  --tests <ALL|@selected.txt|Class#method,...> \
  [--golden <golden.axb>] \
  [--lane all|fast|heavy] \
  [--build-status <file>] \
  [--stop-build-daemons] \
  [--threads 8] \
  [--max-workers 6] \
  [--worker-heap 2g] \
  [--heavy-heap 4g] \
  [--memory-reserve 4g] \
  [--memory-budget 40g] \
  [--isolated-retries 20] \
  [--worker-jvm-args "-XX:+UseSerialGC"] \
  [--in-process] \
  [--trace] \
  [--junit-xml <dir>] \
  [--metrics-out <run.metrics>] \
  [--reconcile-out <reconcile.tsv>] \
  [--strict-reconcile]
```

- **Test ids are matched exactly.** Kotlin backtick names may contain commas or end in a space, so prefer `--tests @selected.txt` (one id per line, never trimmed). In a comma-separated list, a comma only separates ids where a new `Class#` or `[engine:` id starts.
- **TestNG.** `axiomatic run` does not run TestNG tasks. Their tests fail with a message that has the Gradle command to use instead, and the other tasks run. Spock specs and Kotest specs run as whole classes.
- **A task that cannot start.** If a worker cannot be started for one task, for example because its `<manifest>.env` file is missing, only that task's tests fail, and the failure says why.
- **`--build-status <file>`** refuses to run (exit 3) unless the compile build succeeded, as for `axiomatic select`.
- **`--lane fast|heavy`** runs only the classes for normal workers, or only those that need the heavy worker. Two jobs then report the fast tests without waiting for a slow ArchUnit class. The default, `all`, runs both.
- **`--stop-build-daemons`** first stops the Gradle daemons, Kotlin daemons and Gradle workers of this job, so that test workers can use their memory. On Linux that is every such process of the same user in the same cgroup, on macOS every one of the user, including the IDE's. It never stops a build that `axiomatic run` is part of. Do not use it where two CI runners share a user and a cgroup.
- **Worker JVM settings.** Axiomatic workers require JDK 17 or newer. A task whose toolchain is older or missing runs on the JDK that runs Axiomatic, and a line on stderr says so. Each worker serves one test task of the manifest. Its process working directory is the task's working directory (the module directory), its class path is the task's test runtime classpath on the application class loader, and the task's system properties and JVM arguments (`-ea`, `--add-opens`, encoding and locale, the toolchain's `java`, `org.gradle.test.worker`) are real command-line arguments. Relative paths (`src/test/resources/…`, an ArchUnit freeze store), `ClassLoader.getSystemResource` and `java.class.path` therefore behave as under Gradle. Heap sizes are not copied (Axiomatic sizes the heap itself), nor are the build's debug and native agents and the JaCoCo agent; other Java agents, such as Mockito's, are. Options in an argument file (`jvmArgs("@test-jvm.args")`) are read and treated like the task's other arguments; `--worker-jvm-args` takes an `@file` too, and a relative path is resolved against the task's working directory. Flags that the worker's JVM does not know are ignored. Native and debug agents that you pass yourself, with `--worker-jvm-args` or `JAVA_TOOL_OPTIONS`, are used. A task with `forkEvery` gets a new JVM as often as Gradle gives it one. The environment is inherited from the shell that runs `axiomatic run`; task overrides are read from the verified `<manifest>.env` sidecar. Treat that file as sensitive.
- **Modules with several test tasks.** Every `Test` task is a row of the manifest (flavors, build types). A class that several tasks compile runs in each of them.
- **Workers.** Axiomatic starts one forked worker per CPU and sizes them from the memory that is free when the run starts (on Linux it reads the cgroup limit and what other processes, such as Gradle daemons, already hold). A reserve is left alone for what Axiomatic does not control: 15% of the free memory, at least 2 GiB, or `--memory-reserve SIZE`. If Gradle or Kotlin daemons are alive and have not yet grown to their `-Xmx`, the reserve is raised by what they can still take (at most doubled). Each worker is budgeted its heap plus 512 MB out of the rest. When memory is short the heap gives way first, from `2g` down to `1g`, and only then the worker count. `--threads N` and `--worker-heap SIZE` are used as given; `--max-workers N` (or `AXIOM_MAX_WORKERS`) only caps what Axiomatic would choose. `--memory-budget SIZE` (or `AXIOM_MEMORY_BUDGET`) plans with at most that much memory for all workers together. The first line of output shows what was chosen and why. On Linux the last lines of output include the lowest free memory seen during the run (page cache is not counted as used).
- **Memory pressure during the run.** On Linux the runner samples the free memory four times a second. When it falls below half the reserve, one worker pauses at its next chunk boundary; when it falls below a quarter, one worker is stopped at once and its tests run again later. Workers come back when memory has recovered. The log says each time this happens, and it prints the free memory every 30 seconds (`--memory-log-seconds N`, `0` turns it off). A run next to a build that suddenly needs memory gets slower instead of taking the machine down.
- **Heavy classes.** A class that needs more heap than a worker has runs alone on a worker with `--heavy-heap` (default `4g`; the module's Gradle `maxHeapSize` from the manifest if that is larger; never more than the memory budget). Classes that use ArchUnit go there from the start; any other class goes there after it has killed a normal worker on its own. No memory is set aside for this: normal workers stop at their next chunk boundary until the heavy class is done.
- **Scheduling.** Work is cut into chunks of whole classes balanced by recorded run time (pass `--golden` so durations are known), so a slow class gets a worker to itself instead of queueing behind others. A worker keeps the task it has loaded for as long as that task has work. The wall time of a full run is bounded below by the slowest single test class.
- **Crashes.** If a worker JVM dies (out of memory, `System.exit`, native crash), its chunk is retried on fresh workers, one class at a time. A class that then kills its worker alone gets one more run with the heavy heap, and only if that worker dies too is the class reported as failed, with the exit code (`3` is out of memory, `137` is usually the container's memory limit) and the last lines the JVM printed.
- **Classes that fail only after other classes.** A class that fails in a JVM that had already run other classes (a leaked static, a Mockito matcher left behind by an earlier test) is run once more, alone in a fresh JVM. The original failures still count toward the exit status and appear in the XML report. A note records when the class passes alone. `--isolated-retries N` limits how many classes get this second run (default: one per 25 classes of the run, at least 20; `0` turns it off).
- **Names that no longer exist.** A test is found by the name it was recorded under, including JUnitParams `@TestCaseName` names that do not contain the method name. If the name is gone but its method is still there (an edited parameter row, a name that contains a hash code), every test of the method runs in its place. If the method is gone too (the PR renamed or removed the test), the rest of the class runs in its place and the old name is listed under `NOTE:`; it fails only if a test that ran in its place fails, or if the class has no tests left at all. On the JUnit Platform the same holds for a method that is still there but is no test any more (its `@Test` was removed) and for a unique id that names nothing now: the class runs in its place.
- **What is counted.** `N tests executed (P passed, F failed), S skipped` counts requested tests, once per test task they run in: a parameterized test or a `@TestFactory` is one test however many invocations it has. Skipped tests (`@Ignore`, `@Disabled`, a failed assumption) are counted apart and fail nothing. A failure of the class around a requested test (`@BeforeAll`, `@AfterAll`, class initialization) fails that test.
- **Every requested id is accounted for.** After the summary, one line says what became of each line of `--tests`, for example `409 requested ids: 395 passed, 4 skipped, 10 duplicate; 0 unaccounted. 12 stand for more than one test execution (parameterized, or a class run for a name that is gone)`. The outcomes are `passed`, `failed`, `skipped`, `aborted` (a failed assumption), `covered_by_class` (the name is gone and the rest of its class ran), `duplicate` (the same id is listed earlier; it runs once), `other_lane` (`--lane` leaves it to the other lane), `filtered_out` (every test task with the class excludes it, as Gradle would), `unmatched` (its class is on no module classpath), `invalid` (not an id) and `unaccounted` (handed to a test task and no outcome came back; this should never happen). An id that several test tasks run (product flavors) fails if one of them fails.
- **`--reconcile-out <file>`** writes that account as TSV: a header line with the tab-separated columns `id`, `outcome`, `tasks`, `invocations` and `detail`, then one row per line of `--tests`, in order, so it has as many rows as the selection. `tasks` is the number of test tasks the id ran in and `invocations` the number of test executions it stood for. Tabs, newlines and backslashes in a field are written as `\t`, `\n` and `\\`. The file is deleted when the run starts.
- **`--strict-reconcile`** exits 1 if a requested id is `unmatched`, `invalid` or `unaccounted`, even with `--allow-unmatched`, and names the first five.
- **`--in-process`** runs the tests inside Axiomatic's own JVM instead, through one class loader per task. That saves the start of a JVM, but the tests see Axiomatic's working directory and JVM arguments, not the task's; use it for pure-JVM tests on a developer machine only. `axiomatic daemon` works this way for small requests.
- **Compiler.** Workers other than heavy ones run with `-XX:TieredStopAtLevel=1`: they live for seconds, too short for the optimizing compiler to pay off. On its own, level 1 would also shrink the JVM's code cache to 48 MB, so Axiomatic adds the usual `-XX:ReservedCodeCacheSize=240m` with it, unless the task, `--worker-jvm-args` or the environment (`JAVA_TOOL_OPTIONS` and the like) sets that size. Axiomatic adds neither if one of them has a compiler flag, a `CodeHeapSize` flag or a file that only the JVM reads (`-XX:VMOptionsFile`, `-XX:Flags`); pass `--worker-jvm-args "-XX:TieredStopAtLevel=4"` for a suite with minutes of computation in one class.
- **`--worker-jvm-args "…"`** appends JVM arguments (separated by spaces) to every worker, after the task's own. Write `--worker-jvm-args=--add-opens=…` when the value itself starts with `--`.
- **`--trace`** prints one line per finished chunk (when, how long, which task) and one per worker start, to show where the time goes.
- **Failures are printed when they happen.** A failure is final long before a run ends that still waits for a slow class, so the first 20 are printed as `[axiom-runner] FAIL at 12.3 s: …` the moment they are final. Every failure is still listed at the end.
- **Timeline.** After its summary the run prints when the first failure was final, when the normal workers had nothing left, when the last heavy class was done, and what the worker JVMs cost (how many were started, how long they were alive together, their CPU time):
  `Timeline: first failure at 12.3 s | normal workers done at 41.2 s | heavy classes done at 312.3 s | worker JVMs: 14 normal + 1 heavy, 412.0 s alive, 388.1 s CPU`.
  One job that runs everything ends with its slowest heavy class; this line says what a fast-lane job and a heavy-lane job would each have waited for, on the same tests.
- **`--junit-xml <dir>`** writes one JUnit XML file per test task, `TEST-axiom-*.xml`. See [JUnit XML](#junit-xml).
- **`--metrics-out <file>`** writes those numbers as `key=value` lines after the header `axiom-run-metrics 1`: `lane`, `threads`, `requested`, `passed`, `failed`, `skipped`, one `ids.<outcome>=` line per outcome above (they add up to `requested`), `invocations`, `setupMs`, `execMs`, `totalMs`, `firstFailureMs`, `normalDoneMs`, `heavyDoneMs` (times in ms since the run started, `-1` when it did not happen), `normalJvms`, `heavyJvms`, `jvmAliveMs`, `jvmCpuMs`, and on Linux `memoryStartBytes`, `memoryLowestBytes`, `cgroupLimitBytes`, `cgroupPeakBytes`, `cgroupPeakBeforeBytes`, `oomKills`; one `heavyClass=` line per heavy class. A value that cannot be measured is left out. The file is deleted when the run starts, so it never holds the numbers of an earlier run.

#### JUnit XML

Give each job or lane a directory of its own, and publish `TEST-axiom-*.xml` even when the command fails. A run first deletes the Axiomatic reports that are in the directory.

- One suite is one test task. A test that runs in two tasks has a case in each. Only the last attempt of a retried class counts. A parameterized test is one case, with the time of its invocations added up.
- The time of a suite is the sum of its classes, setup and teardown included, so it can be more than the elapsed time. Each class also has a property `<class>.wallMs`.
- Failures are `failure`, crashed workers, missing results and ids that match no task are `error`, disabled and aborted tests are `skipped`. A failed case has the messages of its own test. A failure that belongs to no single test, such as a class that cannot be loaded, is in every case that it stopped.
- Standard output and error are kept up to 64 KiB each per class. Treat the files like any other test log: they can hold private data.
- `--in-process` cannot be combined with it.

<a id="axiom-phase"></a>

### `axiomatic phase`
Runs one step of a CI job and records what it cost. The command runs unchanged (same input and output, same exit code; a command ended by a signal exits `128 + signal`), and one row is appended to a log.

```bash
axiomatic phase --name <phase> [--log .axiom/phases.tsv] [--interval-ms 1000] -- <command> [args...]
axiomatic phase report [--log .axiom/phases.tsv] [--format text|markdown]
```

```bash
axiomatic phase --name capture  -- ./gradlew -I "$(axiomatic path shadow-init)" -Daxiom.witness.dir=.axiom/witness testDebugUnitTest
axiomatic phase --name snapshot -- axiomatic snapshot --repo . --witness-dir .axiom/witness --out .axiom/golden.axg
axiomatic phase --name pack     -- axiomatic pack --golden .axiom/golden.axg --out .axiom/golden.axb
axiomatic phase --name replay   -- axiomatic run --manifest .axiom/classpaths.tsv --golden .axiom/golden.axb --tests ALL
axiomatic phase report
```

These four steps on the generated project of the [benchmarks](benchmarks.md) (1,859 tests, 4 CPUs, 6 GiB):

```
[axiom] Phases recorded in .axiom/phases.tsv
  phase       wall  share  exit  peak RSS  largest at the peak                                           held after  cgroup peak
  capture   36.4 s    49%     0   3.1 GiB  Gradle worker x4 2.6 GiB, Gradle daemon x1 388 MiB (+1 more)     385 MiB      3.0 GiB
  snapshot  300 ms     0%     0   462 MiB  Gradle daemon x1 385 MiB, axiom x1 75 MiB (+1 more)              385 MiB      446 MiB
  pack      122 ms     0%     0   462 MiB  Gradle daemon x1 385 MiB, axiom x1 75 MiB (+1 more)              385 MiB      445 MiB
  replay    37.7 s    51%     0   1.8 GiB  axiom worker x1 1.3 GiB, Gradle daemon x1 425 MiB (+2 more)      425 MiB      1.7 GiB
  total     1m 14s
  Peak RSS is the largest sum over the job's processes in one sample; pages that several JVMs share are counted in each.
  Cgroup peak is the memory cgroup's usage without page cache, sampled while the phase ran.
  Cgroup v2 limit: 6.0 GiB.
```

- **Why.** The steps of a job outlive each other: the Gradle daemon that compiled still holds its heap while the test workers start. The memory cgroup's high-water mark says how much the job used, not which step used it, and it includes what Gradle did before Axiomatic ran.
- **Which processes count.** The command and everything it starts, plus the build's long-lived JVMs of the same user with everything they started: Gradle daemons, Kotlin compile daemons and Gradle worker processes (Gradle's test JVMs are workers), which are not children of the command that uses them. On Linux only those in the job's own cgroup count. macOS has no cgroups, so every Gradle and Kotlin daemon of the user counts there, including those of other builds.
- **Kinds.** `Gradle daemon`, `Kotlin daemon`, `Gradle worker`, `Gradle client`, `axiom` (the JVM of an `axiomatic` command), `axiom worker` (a test JVM of `axiomatic run`), and `other`.
- **Peak RSS** is the largest sum of resident memory over those processes in one sample, with the kinds that held most of it. Memory that several JVMs share (the JDK's class data archive) is counted once per JVM, so the sum is an upper bound. **Held after** is what was still resident when the step had ended: what the next step starts with. That is the number `run --stop-build-daemons` gives back.
- **Cgroup peak** (Linux) is the usage of the memory cgroup that limits the job, without page cache, sampled while the step ran. The report also names the step during which the cgroup's own high-water mark (`memory.peak`, page cache included) was last raised, and warns about a step during which processes were OOM-killed.
- **Sampling.** Every 100 ms for the first two seconds of a step, then every `--interval-ms`. A process that lives shorter than that between two samples is missed. On Linux a sample reads `/proc`; on macOS it runs `ps`.
- **The log** is one line per step after the header `#axiom-phases 1`: tab-separated `key=value` fields (`phase`, `start`, `wallMs`, `exit`, `samples`, `rssStart`, `rssPeak`, `rssPeakByKind`, `rssKindMax`, `rssEnd`, `rssEndByKind`, `rssTop`, and on Linux `cgroup`, `cgroupLimit`, `cgroupStart`, `cgroupPeak`, `cgroupPeakNoCache`, `cgroupEnd`, `cgroupEndNoCache`, `highWaterBefore`, `highWaterAfter`, `oomKills`). Sizes are bytes. `rssKindMax` holds the largest sum each kind reached at any moment, which can be at another moment than the overall peak. The default path is `$AXIOM_PHASE_LOG`, or `.axiom/phases.tsv`. Rows are appended: delete the file at the start of a job.
- **Cost.** `axiomatic phase` is the native binary, with no JVM of its own; its own memory is not in the numbers.

<a id="axiom-daemon--axiom-daemon-run"></a>

### `axiomatic daemon` & `axiomatic daemon-run`
Starts a persistent localhost worker pool for sub-100 ms local edit-test loops.

```bash
axiomatic daemon --manifest <classpaths.tsv> [--golden <golden.axb>] [--port 47831] [--threads 8]
axiomatic daemon-run --port 47831 --tests <ALL|@selected.txt|csv> [--reload true|false]
```

- `daemon --junit-xml <dir>` writes [JUnit XML](#junit-xml). Every request replaces the files of the one before, so collect them first.
- `daemon --prewarm <n>` keeps up to `n` idle worker JVMs ready, at most one per selected test task and never more than the worker count. They are started after a successful request and have the test framework loaded, Robolectric included. Each serves one request and is then replaced, so no state is carried over. The daemon compares the JDK, options, environment and class path before it uses one. A failed request, a changed manifest and `daemon-run --reload true` discard them, and tasks with a Java agent never get one. It is off by default: the idle JVMs take memory, and small requests without it often run inside the daemon anyway.

`daemon-run` exits 1 when a test fails or when a requested test is on no module classpath of the daemon's manifest (it did not run).

<a id="axiom-merge-check-axiom-delta-axiom-apply-delta--axiom-attest"></a>

### `axiomatic merge-check`, `axiomatic delta`, `axiomatic apply-delta`, & `axiomatic attest`
Maintain compact `.axd` commit deltas on `main`, generate `.axp` PR records and [check merge groups](ci-and-merge-queue.md). The records are unsigned. The GitHub Action can [require a signature](ci-and-merge-queue.md#signed-pull-request-results). A protected batch descriptor binds the repository, suite, store, PR revisions, records and main-branch drift for each base.

```bash
axiomatic delta --base <m0.axb> --head <m1.axb> --base-sha <sha0> --head-sha <sha1> --out <m0_m1.axd>
axiomatic apply-delta --base <m0.axb> --deltas <d1.axd,d2.axd> --out <mN.axb>
axiomatic attest --repo <dir> --golden <base.axb> --witness-dir <pr-witness> --pr <id> --base-commit <sha> --head-commit <sha> --repo-id <owner/repo> --suite <name> --out <pr.axp>
axiomatic merge-batch --golden <main.axb> --main-commit <sha> --attestations <pr1.axp,pr2.axp> --heads <sha1,sha2> [--base-stores <base.axb,...>] --repo-id <owner/repo> --suite <name> --out <batch.tsv>
axiomatic merge-check --golden <golden.axb> --attestations <pr1.axp,pr2.axp> --trusted-batch <batch.tsv> --main-commit <sha> --repo-id <owner/repo> --suite <name> \
  [--repo <dir> [--manifest <classpaths.tsv>] [--target android|desktop] --reused-out <ids.txt>]
axiomatic test-tasks --golden <golden.axb>
```

- `merge-batch` writes the batch file that `merge-check` needs, from the baselines and the records. `--heads` are the head commits in the merge queue, in the order of `--attestations`.
- `merge-check --repo` also compares the compiled classes of the merge, and `--reused-out` writes the tests whose result on a pull request still holds. Leave those out of the selection made on the merge.
- `test-tasks` prints the names of the Gradle test tasks that a baseline was recorded from.

### Recording inside APKSim with the agent

APKSim runs an APK on a JVM, so the capture agent can record its tests as it records host tests, down to the method, string, drawable and resource file. Pass it to every app process through APKSim's `--jvm` option, with one witness file per process:

```bash
python3 "$APKSIM/scripts/instrument.py" "$APP_APK" "$TEST_APK" --xml results.xml -- --jvm \
  "-javaagent:$AXIOM_HOME/libexec/axiom-agent-all.jar=boot=$AXIOM_HOME/libexec/axiom-boot.jar,out=$PWD/witness/app-{pid}.jsonl,packages=com/example,isolation=jvm,env=android"
axiomatic snapshot --repo . --target android --witness-dir witness --out golden.axg
axiomatic pack --golden golden.axg --out golden.axb
```

On a change, build the same APKs and use the ordinary `axiomatic select --repo . --target android --golden golden.axb --out selected.txt`.

- `{pid}` in `out=` is replaced by the process id, which keeps shards and restarted processes apart.
- `env=android` makes every test depend on `ENV:android`: the manifests, Android resources, assets, `jniLibs` and `META-INF/services` files in the repository, as one value. A change to any of them selects every test. A Java resource (`src/*/resources`) is tracked when code in `packages=` looks it up.
- `packages=` lists the code to follow, separated by `;`. Code compiled from the repository that is outside these packages leaves no witness, and a change to it selects nothing, so list every package of your own. Add the package of the generated Compose resource accessors when it is not under the app's own.
- `isolation=jvm` says that test classes share a process, which is how APKSim runs them. The [limits of shared processes](soundness.md) apply: a value an earlier test left in a map held by a singleton is not followed, nor is a class that was loaded before the test and that the test neither runs nor names. Keep a job that runs everything.
- Library and plugin versions are not in these witnesses, because no Gradle classpath manifest describes an APK. Run every test when a build file, the version catalog or the APKSim version changes.
- On macOS, APKSim's sandbox lets a process write only to the temporary directory, so put the witness files there.

The `apksim-*` commands below work from APKSim's own class-level recording instead and need no agent. They know only the classes that APKSim lists for a test. If a test only reads a class by reflection and APKSim does not list it, a change to its fields or annotations does not select the test. Keep a full run for these suites, or record with the agent.

### Incremental baseline promotion

After a successful instrumented run, use `promote` for JVM tests or `apksim-promote` for Android instrumentation. Each command recomputes impact from the previous baseline and the current compiled checkout. It replaces fresh records, carries forward skipped tests, drops IDs absent from the current inventory and writes a new baseline directory. A new test needs a passing recording even if the previous selector did not know its ID.

**CI inputs**

- Start with a trusted full capture. Use the same variant, instrumentation settings and target throughout. Compile the complete target in a clean workspace with the [build status check](ci-and-merge-queue.md). Keep its outputs unchanged through promotion.
- Export the **full current runnable inventory**, one exact recorded ID per line, including parameter suffixes. The inventory is authoritative. Passing a filtered test list would retire unrelated tests.
- In the capture job, save `git rev-parse HEAD > capture/revision` alongside the results. Use fresh result directories. Only promote after the test job succeeds. The commands compare this file with the supplied target SHA and trust CI to bind the artifacts to that build. If the merge SHA differs, select and capture on the actual merge before promoting.
- Use a fresh output directory. Publish the whole directory only on success, with serialized updates or a check that the baseline has not advanced since selection. On failure keep using the old baseline. Periodically compare against a full run.

**JVM**

Run the selected tests with the same recording agent used for the original snapshot. A plain list of passing tests lacks the dependency data needed for promotion. Include any new inventory IDs in the run. Supply a fresh manifest if the original snapshot used one. Each fresh test needs tagged results for all its applicable tasks in that mode.

```bash
axiomatic promote --repo . --golden base/golden.axb --target android \
  --manifest classpaths.tsv --build-status build-status.txt \
  --inventory all-jvm-ids.txt --witness-dir capture/witness \
  --results-revision capture/revision --target-revision "$(git rev-parse HEAD)" \
  --out next-jvm
```

The next selection uses `next-jvm/golden.axb`. For an empty selection, supply an empty witness directory. Retained witnesses keep their task bindings and dynamic lookups. Task-level optimizations that need raw recorder metadata may be disabled until the next full capture.

**Pull request recordings (experimental)**

`axiomatic promote --pull-request` turns the recorded run of one push into a baseline for the next push of the same pull request. It takes the same arguments without `--inventory`. Failed tests do not stop it: a test that failed or has no result stays selected until it passes. That includes the old name of a renamed test. The output directory contains a file `pull-request`, and an ordinary `promote` refuses a `golden.axb` next to that file, so `main` never builds on results from a pull request. Keep the directory together and do not share it between pull requests. See [later pushes of a pull request](ci-and-merge-queue.md#later-pushes-of-a-pull-request-experimental).

**APKSim**

Use the same validated base bundle, current inventory, required smoke list (if any) and full Git diff as selection. Record dependencies for the filtered run with `--record-deps` and collect only that run's XML shards. Every fresh ID must have one passing XML result. Omit both `--fresh-deps` and `--xml` when no tests ran.

```bash
head=$(git rev-parse HEAD)
git diff "$base_sha" "$head" > changes.diff
axiomatic apksim-promote --repo . --target android --variant debug \
  --golden base/golden.axb --deps base/deps.json --baseline base/baseline.json \
  --base-revision "$base_sha" --diff-file changes.diff --build-status build-status.txt \
  --inventory all-android-ids.txt --fresh-deps capture/deps.json.gz --xml capture/xml \
  --results-revision capture/revision --target-revision "$head" --out next-android
```

Use `golden.axb`, `deps.json` and `baseline.json` together from `next-android` and use its `revision` as the next base SHA. The merged v1 recording contains the class dictionary and test dependencies used by Axiomatic. It omits auxiliary APKSim fields such as source maps.

### APKSim baseline, selection and verification

Use a clean build of one variant for both artifacts. At the base revision, compile the app and instrumentation APKs, run the full APKSim suite with probes, and snapshot the **same compiled classes**. Use a fresh empty witness directory for an APKSim-only snapshot. APKSim supplies the test dependencies.

```bash
set -eu
base=$(git rev-parse HEAD)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
python3 "$APKSIM/scripts/instrument.py" "$APP_APK" "$TEST_APK" --record-deps deps.json.gz
mkdir -p .axiom
witness=$(mktemp -d)
axiomatic snapshot --repo . --target android --witness-dir "$witness" --out .axiom/base.axg
axiomatic pack --golden .axiom/base.axg --out .axiom/base.axb
axiomatic apksim-baseline --golden .axiom/base.axb --deps deps.json.gz \
  --base-revision "$base" --target android --variant debug --out .axiom/baseline.json
```

Archive the two inputs and the version 1 manifest together. The manifest stores SHA-256 of the exact artifact bytes, base revision, target and variant without local paths. Keep the expected base revision in trusted CI metadata. The manifest checks pairing after restore. Its creator is responsible for building both artifacts together.

At the target revision, compile the same variant and export the full current test listing to `inventory.txt`. Use one exact `package.Class#method` per line, retaining parameter suffixes and spaces. For example, use the class and method from APKSim's `-e log true` listing. Include ignored tests if the full run will report them. Avoid using the base recording as the inventory because it cannot list new tests.

```bash
head=$(git rev-parse HEAD)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
git diff "$base" "$head" > changes.patch
axiomatic apksim-select --repo . --golden .axiom/base.axb --deps deps.json.gz \
  --baseline .axiom/baseline.json --base-revision "$base" --target android --variant debug \
  --inventory inventory.txt --strict-build-files --diff-file changes.patch \
  --report selection.json --target-revision "$head" --out classes.txt
```

Selection runs offline. `--out` writes the APKSim `-e class` filter. An empty file means there are no planned tests. Do not pass an empty filter to a runner that interprets it as the full suite. The optional version 1 JSON report includes the baseline identity, target revision, selection time in milliseconds, changed classes, full-suite fallback and reason, selected and skipped IDs, unrecorded tests and the optional execution plan. Without planning flags, `plan` is null. The current inventory replaces retired IDs and includes tests absent from the recording, even during a fallback. Tests with no recorded dependencies always run.

The selector reads plain or gzipped JSON. It checks version 1, the class and test tables, and class indexes. The legacy command without `--baseline` remains available, including for versionless recordings, and reports `UNVERIFIED`. Only a matching manifest and versioned recording produce `VALIDATED`. Treat a nonzero exit as a failed selection. Discard any previous filter and run the current full suite or rebuild the inputs. Never infer zero impact from missing output.

#### Optional execution budgets

Add any of these options to a selection with `--report` and `--target-revision`.

- `--required smoke.txt` adds mandatory IDs in inventory format. With an inventory, a missing required ID is an error.
- `--max-cases 100` sets a case cap. `--max-time-ms 90000` sets an estimated total test-time cap. Both accept zero.
- `--durations history.tsv` supplies one exact ID, a tab and nonnegative integer milliseconds per line.

`selected` and `skipped` describe impact alone. `plan.tests` and the filter contain the full deduplicated union of selected and required tests. `plan.notPlanned` lists all other IDs with `notPlannedReason` set to `NO_RECORDED_IMPACT`. Nothing is dropped for a budget. Inspect `budgetStatus` (`UNLIMITED`, `FITS`, `OVER` or `UNKNOWN`), `excessCases`, `knownTimeMs`, `minimumExcessMs` and `unknownDurations`. If known time already exceeds the cap, the status is `OVER` even with missing history. Otherwise missing estimates prevent a time budget from being certified. CI owns sharding, deferral and hard timeouts. The plan makes no claim that tests ran.

#### Shadow verification

For evaluation, leave the full-suite job unchanged and collect all its JUnit XML shards in a fresh directory. Verify the selection offline, supplying the revision from the XML job's build metadata. APKSim XML does not itself identify the Git commit.

```bash
axiomatic apksim-verify --report selection.json --target-revision "$head" \
  --xml full-suite-results/ --out verification.json --strict
```

`--xml` accepts one XML file or a directory of XML shards, recursively. Verification matches exact `classname#name` IDs against the original impact decision, before smoke additions. It reports missed and caught failures, missing, ignored, ambiguous and unexpected IDs, and inconsistent suite counts separately. Duplicate IDs and conflicting retries, including an APKSim shared failure followed by a pass, are ambiguous. A current inventory and complete evidence are required for `safe: true`. A failure caught by the selector does not make the selection unsafe. The full-suite job still owns its test verdict.

`--report-only` is the default. It returns zero for evaluated reports even with misses or incomplete evidence. `--strict` exits 2 for missed failures and 1 for incomplete evidence. Invalid inputs or a revision mismatch are errors in either mode. Omit `--out` for JSON on stdout. `--compare other.txt` adds overlap, unique IDs and failures unique to each selector. Use exact IDs, one per line, without class collapsing. `observedMs`, `summedTestMs` and `summedSelectedMs` sum available testcase times. Repeated IDs are excluded to avoid double counting duplicated shards. `missingDurations` names untimed cases. Parallel execution can make summed time exceed wall time. Supply measured elapsed time with `--wall-ms` or leave `wallMs` null.

### Exit codes

| Code | Meaning |
|---|---|
| `0` | Success |
| `1` | Test failures, requested tests that did not run, an incomplete verification, a usage error or an unusable input |
| `2` | `axiomatic verify` found a failing test that was not selected, or `axiomatic audit` an incomplete witness |
| `3` | `--build-status` refused the build |
| `4` | `axiomatic select --manifest` selected a test that no exported test task runs |

An error is one line that starts with `[axiom] ERROR:`. Set the environment variable `AXIOM_DEBUG=true` to see the stack trace.

<a id="axiom-graph--axiom-hash-class"></a>

### `axiomatic graph` & `axiomatic hash-class`
Inspects Kotlin inline/const reverse dependency graphs (`axiomatic graph --repo <dir>`) or hashes a single `.class` file natively in Rust (`axiomatic hash-class --file <Foo.class>`).

---

## Gradle Init Scripts

The shadow and export scripts use `gradle.lifecycle.beforeProject` for compatibility with the configuration cache and Isolated Projects. Validate them on your build.

### `axiom-shadow.init.gradle.kts`
Attaches `-javaagent:axiom-agent-all.jar` to Gradle `Test` tasks. Start each capture in a fresh directory. Keep the `.jsonl.expected` task markers and `.jsonl.gradle` results alongside the witness files when moving or archiving a capture. Gradle's listener records invocations independently of the worker agent. Snapshot, promotion and verification compare these records before combining repeated invocations or merging tasks.

A task with no sources or with every class excluded may have only a marker. Disabled tests can appear as skipped in the Gradle results. A test that Gradle ran and the agent did not record, or an interrupted results file, invalidates the capture. If the two disagree about the outcome, the failure counts. Use the same set of tasks for the full capture and the manifest, and check that the manifest covers the intended suite. For incremental promotion, the discovery inventory also accounts for tests deliberately omitted from that run.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.home` / `AXIOM_HOME` | *(auto-resolved by CLI)* | Path to Axiomatic installation root |
| `-Daxiom.witness.dir` / `-Daxiom.out` / `AXIOM_OUT` | `$TMPDIR/axiom-witnesses` | Output directory for per-task `.jsonl` witnesses |
| `-Daxiom.packages` / `AXIOM_PACKAGES` | *(all app packages)* | Optional comma-separated JVM internal package prefixes |
| `-Daxiom.isolation` / `AXIOM_ISOLATION` | `class` | `class`: a new test JVM every few test classes while witnesses are recorded (`-Daxiom.classesPerJvm`), and every witness holds what ran before it in that JVM, so a test depends on any value an earlier one left. `jvm`: the build's own forking; witnesses follow only static fields, class initializers and `kotlin.Lazy`. Faster, fewer tests selected; check it with `axiomatic audit`. Where one JVM runs more than one class, witnesses keep the earlier ones. |
| `-Daxiom.classesPerJvm` / `AXIOM_CLASSES_PER_JVM` | `4` | With `isolation=class`, how many test classes share a JVM during the capture, never more than the build's own `forkEvery`. `1` selects the fewest tests on a PR and makes the capture slower; the witness of a class holds the classes that ran before it in its JVM. Always 1 when JUnit runs tests in parallel. Under the JUnit Platform, Gradle counts every class file in the test classes dirs, test class or not. |
| `-Daxiom.external` | *(unset)* | With a manifest, methods of downloaded library jars get no method probes: the task's `TASK:` atom holds the content of each jar. Pass the same manifest to `axiomatic snapshot --manifest`, or every test that ran library code stays unsealed. `probe` instruments the jars like the build's own code. |
| `-Daxiom.jvm.tuning` | `true` | With `isolation=class`, capture JVMs use the serial collector and the fast compiler only (`-XX:+UseSerialGC -XX:TieredStopAtLevel=1`, with `-XX:ReservedCodeCacheSize=240m` to keep the usual code cache). A collector, compiler or code cache flag of the build is kept, and a build with a file of JVM options (`@file`, `-XX:VMOptionsFile`, `-XX:Flags`) gets none of these. `false` leaves the JVM's defaults. |
| `-Daxiom.debug` / `AXIOM_DEBUG` | `false` | Print transform diagnostics |

**Always run the tests of a task.** Set `systemProperty("axiom.alwaysRun", "true")` on the Gradle `Test` task before the capture. All its recorded tests are then selected for every change. Use it for suites that depend on something Axiomatic cannot see, such as a database or a server.

### `axiom-export.init.gradle.kts`
The exporter discovers enabled tasks of type `Test`, including custom suites such as `integrationTest`, Android variants such as `testReleaseUnitTest`, and Kotlin Multiplatform JVM tasks. By default it considers every enabled `Test` in projects whose export task runs, except Android unit tests of other build types when the same flavor has a debug variant (one line names what was left out). For a narrower suite, pass the same scope when capturing the baseline and preparing changes. For example, to build two sets of test inputs without resolving other test variants, run the following from your project.

```bash
./gradlew -I "$(axiomatic path export-init)" \
  -Daxiom.manifest="$PWD/classpaths.tsv" \
  -Daxiom.export.tasks=:app:testReleaseUnitTest,:lib:integrationTest \
  :app:axiomExportClasspath :lib:axiomExportClasspath
```

A bare task name matches across projects. Absolute paths include the build name for included builds. Invoke those builds' export tasks explicitly. Gradle options in the list are ignored. A name that matches no enabled `Test` task, such as a lifecycle task, is reported in a warning, and the export fails if nothing in the list matches. The GitHub Action looks up the test tasks behind such a name and exports those.

Axiomatic selects tests of JUnit 4, Jupiter, Vintage and ArchUnit, and whole classes of TestNG, Spock and Kotest. Engines can be mixed in one task. Selecting TestNG, Spock and Kotest classes needs `--manifest` for both `snapshot` and `select`. The filter script needs the file from `--gradle-filter-out`: with a plain list of ids it runs these tasks in full, because the list cannot say that a new spec is missing.

TestNG can run methods of one class for others. A TestNG task is left out of the manifest when it uses suite XML files, or when a class that its other test classes do not extend has suite, test or group setup methods, `@Listeners`, `dependsOnGroups`, or methods that depend on another class. The same goes for a test class that only a factory in another class can create. The warning names the class.

A task that uses another framework or engine (jqwik, Cucumber) or JUnit Platform `@Suite` classes is left out of the manifest with a warning: run it in Gradle for every change. The export fails if `-Daxiom.export.tasks` names such a task by its path. The filter script runs all tests of such a task instead of skipping it.

Each matching task contributes its classpath, system properties, heap settings and launch information. The exporter appends rows, so start with a fresh path. Keep the accompanying `<manifest>.env` private. It can contain task-specific environment overrides. The full process environment is not exported.

If a matched classpath cannot be resolved, export fails by default. With `-Daxiom.export.allowUnresolved=true` it is omitted with a warning. Use an unfiltered Gradle run for omitted tasks.

It also registers `axiomPrepareTests`, which builds every input of those `Test` tasks without running them: the runtime jars of the module and its dependencies (an Android library runs its main classes from `runtime_library_classes_jar`, which compile tasks do not rebuild), R jars, Java resources and Robolectric's config. `axiomExportClasspath` depends on it, so exporting in the same invocation as the compile step (as `mode: pr` does) leaves no stale jar on a classpath. Before v0.4.2 a PR job that ran only compile tasks tested the classes of the last full build in every Android library module. Manifests of older exports (five or six columns) still load.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.export.file` / `-Daxiom.manifest` / `AXIOM_MANIFEST` | `$TMPDIR/axiom-classpaths.tsv` | Destination TSV manifest path |
| `-Daxiom.export.tasks` / `AXIOM_EXPORT_TASKS` | *(all enabled Test tasks, Android: debug only)* | Comma- or space-separated task names or absolute build-tree task paths. Quote a space-separated value. |
| `-Daxiom.export.allowUnresolved` | `false` | `true`: a `Test` task whose classpath cannot be resolved is left out of the manifest with a warning instead of failing the export |

### `axiom-graph.init.gradle.kts`
Registers `axiomExportGraph` on every project to export exact resolved `ProjectDependency` edges (`modulePath\tprojectDir\tdep1,dep2,...`) for Stage-1 planning on repos with binary Gradle convention plugins.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.graph.file` / `AXIOM_GRAPH_FILE` | `$TMPDIR/axiom-module-graph.tsv` | Destination module dependency graph TSV |

### `axiom-filter.init.gradle.kts`
Applies Axiomatic's method-level test selection natively inside Gradle `Test` tasks. When fed a task-scoped TSV (`--gradle-filter-out`; the first column is a project path or a task path), `Test` tasks without a selected test are skipped (`onlyIf`), so Gradle starts no test JVM for them.

The selection file is read when the tasks execute, not while the build is configured. Only its *path* is a configuration input, so a new selection written to the same path reuses the configuration cache. Two things still decide whether the cache is hit:

- **The task list.** Gradle keeps one cache entry per list of requested tasks as typed, order included. A fixed list (`testDebugUnitTest`) can reuse the entry if other configuration inputs are unchanged, but Gradle then checks or builds everything every test task depends on. The tasks from `--gradle-tasks-out` (sorted) build only what the selection needs, and miss the cache whenever the set of tasks is new. Use the fixed list where compilation is warm or build-cached and the selected tasks on cold runners.
- **The init scripts.** A different set of `-I` scripts for the same task list rewrites the entry. Keep the recording (`shadow-init`), export and filter invocations on different task lists or accept the miss when alternating. A one-build run gets a task list of its own from [`:axiomSelect`](#select-and-test-in-one-build).

The build fails if a class in the task-scoped TSV is in no `Test` task that ran for its owner, because the selection is then stale or belongs to another build. A selected test that Gradle does not report only prints a warning, since the build may disable or exclude it. So does an owner whose `Test` task is not part of this build, so CI jobs can share one selection. The filter widens parameterized names to a method pattern, and a request for a whole class includes its nested classes. Use the task-scoped TSV for multiple modules. A plain ID list applies the same requests to every invoked test task.

#### Select and test in one build

With `-Daxiom.select.golden` the script also makes the selection, so Gradle configures, checks and compiles the project once instead of twice:

```bash
./gradlew -I "$(axiomatic path export-init)" -I "$(axiomatic path filter-init)" \
  -Daxiom.select.golden="$PWD/.axiom/golden.axb" -Daxiom.manifest="$PWD/.axiom/classpaths.tsv" \
  -Daxiom.export.tasks=test :axiomSelect test
```

For a PR job that already runs a fixed subset of projects, give both the export and Gradle the same absolute task paths. For example, replace the last line above with `-Daxiom.export.tasks=:app:test,:lib:test :axiomSelect :app:test :lib:test`. The one-build script then schedules classpath exports only for those projects. Gradle still builds their dependencies. A bare task name such as `test` can match any project, so the script keeps all projects in the export graph.

Name `:axiomSelect` even though the `Test` tasks already depend on it. Gradle keeps one configuration cache entry per list of tasks. Without it, this build and a plain `./gradlew test` replace each other's entry, and each configures the whole project again.

Every `Test` task waits for `:axiomSelect`, which runs `axiomatic select` when everything the exported `Test` tasks read is built. No build status is needed: if a compilation fails, no test task runs and the build fails.

- **When in doubt, all tests run.** That happens if there is no baseline, if `axiomatic select` fails or its answer does not fit the exported tasks, and if `-x` leaves out one of these tasks. The build prints why. A `Test` task that is not in the manifest always runs in full: one that `-Daxiom.export.tasks` does not name, one with an unsupported engine, or one of an included build.
- **An old selection is never used.** It is handed over in memory. The files next to the manifest are only there to read.
- **Name the same tasks twice.** `-Daxiom.export.tasks` takes the `Test` tasks to select for, and the build waits until all of them are compiled before the first test starts. If a `Test` task reads what another `Test` task writes, Gradle reports a circular dependency: use separate builds there.
- **Give each build its own manifest path.** Both paths must be absolute.
- **Name the slowest `Test` task first.** Gradle starts tasks roughly in the order you name them. With `:axiomSelect :app:test test`, a long `:app:test` does not start last while the other cores have nothing left to do. The tasks must not depend on running in another order. Always use the same order, because each one has its own configuration cache entry.

JUnit reports a `@Nested` test that a class inherits under the class that declares it, so Gradle only finds it when the inheriting test classes pass the filter too. The task-scoped TSV lists those classes on lines that start with `#helper`. They are never expected as results, also not with `-Daxiom.filter.strict=true`. Gradle may run other tests of such a class as well. A plain ID list has no such lines, so inherited `@Nested` tests need the TSV.

The TSV also marks each class of which no known test is left out, on a line that starts with `#whole`. Such a class gets one filter pattern instead of one per test, because Gradle compares every test with every pattern. The results of its tests are still expected one by one.

Gradle retains its test listeners, XML and HTML reports and configured JaCoCo agent. Reports and coverage reflect **only the selected run**. Use separate output directories or clean stale results before aggregating. A skipped task can leave old reports on disk. Use an unfiltered build to measure full-suite coverage.

The patterns are task inputs, so a changed selection invalidates the previous task result. In a composite build, the manifest and the task-scoped TSV use absolute build-tree paths. Regenerate older manifests and selections together.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.selected.file` / `AXIOM_SELECTED_FILE` | *(required without `axiom.select.golden`)* | Path to `selected-by-module.tsv` or `selected.txt` |
| `-Daxiom.select.golden` | | Path to the baseline. Selects and tests in one build, together with `export-init` and `-Daxiom.manifest` |
| `-Daxiom.select.command` | `axiomatic` | The command that makes the selection |
| `-Daxiom.select.target` | | `--target` of the baseline |
| `-Daxiom.force.rerun` | `false` | Set `true` to disable Gradle up-to-date caching on matched tasks |
| `-Daxiom.filter.strict` | `false` | `true`: fail when Gradle did not report a selected test, or when no invoked task has a class from a plain ID list |
| `-Daxiom.filter.requireAll` | `false` | `true`: fail when a project or task in the selection ran no `Test` task in this build |
