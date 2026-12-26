---
title: Benchmarks
---

# Benchmarks

These results come from specific project revisions, machines and a generated fixture. Planning, warm execution and end-to-end timings measure different work. These experiments did not compare Axiom with Develocity PTS on matched builds.

## 1. Execution Speed & Binary Storage (HomeSafe, Apple Silicon, JDK 25)

| Metric | Baseline (Gradle / Text) | Historical Axiom run | Improvement |
|---|---|---|---|
| **3 Selected PR Tests (`ServerUptimeViewModel`)** | ~3–45 s (`testAndroidHostTest`) | **87 ms** (warm daemon, excluding compilation) | Different startup conditions |
| **Live 1-Line Bug Catch (`:shared` `"404"->"403"`)** | ~45 s full suite | **~3 s** end-to-end (compile `:shared` + select + 3 tests) | **~93% faster (15×)** |
| **Full Suite — ALL 3,679 Pure-JVM Unit Tests (0% skip)** | ~45 s (Gradle across 9 modules) | **9.58 s** (`--in-process`) / **22.7 s** (forked workers, `3,679/3,679` passed) | **2–4.7× faster** |
| **Golden Witness Store (`159,255` atoms, `3,679` tests)** | 144.33 MB (`.axg` text) | **4.23 MB** (`.axb` dictionary + delta-varint GZIP; `~5–37 MB` on 30K-test repos) | **34.2× smaller** |
| **Atomic Commit Deltas (`.axd`) & Attestations (`.axp`)** | 145–194 MB (v0.2.0) | **~30 KB – 1.4 MB** on 1K–31K test monorepos (`AXD2` + GZIP `.axp`) | **>100× smaller** |
| **Golden Store Load + Selection Query** | ~1.5 s text scan | **109 ms** load + **0.26 ms (`257 µs`)** BitSet query | **~15× faster** |
| **Shaded Agent Footprint** | — | **308 KB** `axiom-agent-all.jar` + **5.3 KB** `axiom-boot.jar` | `0` ASM clashes |

## 2. Six-Project Android / KMP Monorepo Validation Matrix

The replay figures were measured before v0.12.0. Since then, documentation, scripts and configuration files count as changes, because a build can copy them into test resources. Zero-compile and skip percentages are lower now: on this repository's own last 94 commits, 4.3% of commits needed no compiling instead of 9.6%.

| Repository | Architecture & Gradle Version | Modules / Composites | Stage-1 Replay & Module Skip | Shadow mode and selection observations |
|---|---|---|---|---|
| **[HomeSafe](https://github.com/aglose/HomeSafe)** | KMP + Compose + Metro DI + Room (Gradle 9.9.1, Config Cache) | 14 modules (`:shared` + 7 features + `:fake-frigate`) | **100 commits in 6.4 s:** **36.0%** zero-compile, **50.9%** avg module skip, **96.7%** avg test skip on 57 code commits | **3,679 / 3,679** tests captured (`99.7%` sealed). **v0.1.1 mutation audit:** `499/499` failures caught, **`0` missed**, `98.8%` avg skipped. Dual-side `:app:desktopTest` isolated UI vs. `FakeFrigateServer`. |
| **[duckduckgo/Android](https://github.com/duckduckgo/Android)** | 206-module Android monorepo, Metro DI, Develocity PTS, **Robolectric 4.x** (Gradle 9.8.0, AGP 9.4.1, Config Cache) | **206 modules** (dynamic `eachFile` discovery) | **25 commits in 388 ms:** **74.7%** avg module skip (35-file PR `22b8fdc9` → **1/206** compiled; `:common-utils` ABI edit → **59/206**) | Live Robolectric 4.x `:js-messaging-impl:testDebugUnitTest` passed with Config Cache stored, **0 ASM/SandboxClassLoader clashes**, **100.0%** no-op skip (`664 ms`), **100%** selection on `AndroidManifest.xml` edit. |
| **[thunderbird/thunderbird-android](https://github.com/thunderbird/thunderbird-android)** | Multi-app monorepo (`app-thunderbird` + `app-k9mail`), KMP + Compose, `TYPESAFE_PROJECT_ACCESSORS`, **Gradle 9.7.0 Isolated Projects** | **158 modules** + `build-plugin` composite | **25 commits in 1.02 s:** 80-file refactor `152f695c` narrowed to **39/158** modules | Ran with Gradle Isolated Projects. **277 tests** captured across `:core:common` + `:core:featureflag`: auto-sealed 6 `ClassLoader.getResourceAsStream` JSON catalog tests (`[UNSEALED]`) while skipping **271/277 (97.8%)**; `:core:common` mutation → **97.5% skipped** (`850 ms`). |
| **[bitwarden/android](https://github.com/bitwarden/android)** | Multi-app Android monorepo (Password Manager + Authenticator), multi-line `include(...)` | **11 modules** | **25 commits in 308 ms:** **38.9%** avg module skip (biometrics PR `1cd023c8` → **2/11**, Crowdin pull `d00c139a` → **1/11**) | Verified multi-line `include(...)` parsing and conservative global escalation on SDK/Kotlin bumps. |
| **[gini/gini-mobile-android](https://github.com/gini/gini-mobile-android)** | Multi-SDK monorepo (`Capture`, `Bank`, `Health`) + standalone example apps | **11 modules** | **25 commits in 639 ms:** **44.0%** zero-compile, **47.6%** avg module skip | Verified commented-out `//include(...)` filtering and multi-SDK dependency isolation. |
| **[blundell/monorepo](https://github.com/blundell/monorepo)** | Rootless multi-composite monorepo (`tut-app-1`, `tut-app-2`, `mono-build-logic`) sharing `../mono-libraries/*` | **3 peer composites**, **12 modules** | **20 ms** out-of-band planning (zero Gradle) | `tut-app-1` edit skips **2/3 composites**; shared `:http` ABI edit propagates to `tut-app-2:app` while **skipping `tut-app-1:app`** (which depends only on `:logging`). |

## 3. Where a Job's Time and Memory Go (Generated Project, Linux Container)

Every step of an Axiom job, each one run under [`axiom phase`](cli-reference.md): wall time, memory by kind of process, and the timeline of every `axiom run`. The project is generated, so anyone can run the same measurement: `scripts/bench/phases.sh <work-dir>` ([source](https://github.com/aglose/axiomatic/tree/main/scripts/bench)).

- **Project:** `gen-fixture.py`, 24 modules and an `arch` module, 230 JUnit 4 test classes, 1,859 tests. One ArchUnit class imports the JDK and every module and is given 20 s of extra CPU work (`HEAVY_SECONDS=20`) to stand in for the ArchUnit class of a large code base. Three classes keep 300 to 600 MB alive.
- **Machine:** Linux aarch64 container (Docker on an Apple Silicon host), 4 CPUs, 6 GiB memory limit (cgroup v2), nothing else running in it.
- **Versions:** Axiom v0.4.1 (built from main before the version bump), Temurin JDK 21.0.7, Gradle 8.14.2, JUnit 4.13.2, ArchUnit 1.3.0.
- **Cache state:** Gradle daemon alive (`-Xmx1g`), everything compiled, Gradle build cache off for test tasks, so the plain test job really runs its tests.
- **Numbers:** the median of 3 runs of the whole script. The fastest and slowest run of a step were within 4% of each other, except the up-to-date `compile` (0.4 to 2.8 s), the `isolation=jvm` capture (28.8 to 32.0 s) and `--memory-reserve 1g` (28.7 to 30.9 s, with 2 or 3 workers).

### Capture, snapshot and pack

| Step | Wall | Peak RSS | Cgroup peak (no page cache) |
|---|---|---|---|
| Plain Gradle test job (`cleanTest test`) | 26.1 s | 2.67 GiB | 2.53 GiB |
| Capture, build's own forking (`-Daxiom.isolation=jvm`) | 29.0 s | 2.93 GiB | 2.79 GiB |
| **Capture, default (one test JVM per class)** | **37.0 s** | 3.09 GiB | 2.95 GiB |
| `axiom snapshot` | 0.3 s | 0.49 GiB (0.4 GiB of it the idle Gradle daemon) | 0.48 GiB |
| `axiom pack` | 0.1 s | 0.47 GiB | 0.46 GiB |

- The recorder costs 11% over the plain test job; one JVM per test class costs another 28% (42% in all). In all three the peak is Gradle's four test workers (2.1 to 2.6 GiB); the daemon holds 0.4 to 0.7 GiB before, during and after every step.
- The capture ran every test task (0 up to date, 0 from the build cache) and compiled nothing, without `--rerun-tasks`: the shadow init script already makes test tasks run again. `--rerun-tasks` adds a full recompile.
- Witness files: 4.8 MB (3.0 MB with `isolation=jvm`); `golden.axg` 4.2 MB, `golden.axb` 140 KB.
- Snapshot and pack are 1% of the capture here. Refreshing the golden store costs the capture.

### A pull request against a fresh and a stale golden store

One method changes in each of the first *k* modules: *k* = 1 is a pull request against a fresh store, a larger *k* is the same pull request against a store that is *k* - 1 changes behind.

| Changed modules | Selected of 1,859 (default capture) | Selected (`isolation=jvm` capture) | `select` | `run` | Normal workers done at |
|---|---|---|---|---|---|
| 1 | 66 | 26 | 0.2 s | 23.6 s | 0.1 s |
| 4 | 258 | 98 | 0.2 s | 23.8 s | 0.4 s |
| 12 | 770 | 290 | 0.2 s | 24.6 s | 1.1 s |

- The run is the ArchUnit class every time: it reads every module's classes, so every change selects it, and it takes 23.4 s alone. The other selected tests were done after 0.1 to 1.1 s.
- A store 11 changes behind costs 1.0 s more than a fresh one here; refreshing it costs 37.4 s (capture, snapshot, pack). The modules of this project do not depend on each other, so each stale change adds only its own module's tests. In a code base where modules share code a stale store costs more: measure it with the same three steps.
- Witnesses recorded one JVM per class hold what ran earlier in that JVM, so the same change selects 2.5 to 2.7 times as many tests as with `isolation=jvm`.

### The whole suite: one job or two lanes, and when a failure is known

| Run (default sizing: 1 worker) | Job ends | Normal workers done | Heavy class done | First failure known | Worker JVM time |
|---|---|---|---|---|---|
| `--lane all` | 37.8 s | 14.3 s | 37.7 s | | 37.4 s |
| `--lane fast` | 14.4 s | 14.3 s | | | 14.1 s |
| `--lane heavy` | 23.5 s | | 23.4 s | | 23.3 s |
| `--lane all`, 24 tests of one module failing | 38.2 s | 14.8 s | 38.1 s | 3.6 s | 37.9 s |
| `--lane fast`, the same failures | 14.9 s | 14.8 s | | 3.6 s | 14.6 s |

- Two lanes as two jobs: the fast lane reports after 14.4 s and all results are in after 23.5 s, against 37.8 s for one job. Runner time is the same (14.4 s + 23.5 s against 37.8 s), plus the second runner's checkout and compile.
- A failure is printed when it is final (`[axiom-runner] FAIL at 3.6 s: …`), 34.6 s before the one-job run ends.
- One `--lane all` run already says what each lane would wait for: `normalDoneMs` and `heavyDoneMs` in `--metrics-out`.

### Worker count and stopping the build daemons

The whole suite (`--lane all`), Gradle daemon alive unless stopped. No setting had an OOM kill.

| Setting | Workers | Job ends | Normal workers done | Lowest available memory | Cgroup peak |
|---|---|---|---|---|---|
| default | 1 | 37.8 s | 14.3 s | 4.26 GiB | 1.74 GiB |
| `--threads 2` | 2 | 30.7 s | 7.3 s | 4.20 GiB | 1.89 GiB |
| `--threads 4` | 4 | 23.8 s | 7.7 s | 3.05 GiB | 2.43 GiB |
| `--memory-reserve 1g` | 2 or 3 | 28.8 s | 5.2 s | 3.66 GiB | 2.33 GiB |
| `--stop-build-daemons` | 2 | 30.8 s | 7.3 s | 4.13 GiB | 1.88 GiB |
| `--stop-build-daemons --threads 4` | 4 | 23.7 s | 14.4 s | 3.50 GiB | 2.16 GiB |

- The default keeps 2.8 GiB of 5.6 GiB free and runs one worker; available memory never fell below 4.2 GiB. With four workers the job ends with the ArchUnit class (23.8 s) and 3.0 GiB stayed free.
- Stopping the daemon gave back the 0.4 to 0.7 GiB it held and one more worker. On a build whose daemon holds several GiB it gives back that much. With `--threads 4` the heavy class then got `-Xmx3520m` instead of `-Xmx2304m`, and the normal tests took as long next to it as with one worker (14.4 s).
- The defaults are unchanged: tests of this project are small, and a worker that runs Robolectric or a large fixture needs the reserve. Size your own job from `memoryLowestBytes` of its `--metrics-out` and the phase table, then set `--threads` or `--memory-reserve`.

### Heavy classes run after the other tests when nothing can run next to them

When memory leaves no room for a normal worker next to a heavy class (or there is one worker), the heavy class used to start first and every other test waited for it. It now runs last. Five interleaved runs of each order, the whole suite (2 workers: with the daemon stopped):

| Workers | Order | Job ends | Normal workers done |
|---|---|---|---|
| 1 | heavy class first (as in v0.4.0) | 37.7 s | 37.7 s |
| 1 | heavy class last | 37.7 s | 14.3 s |
| 2 | heavy class first (as in v0.4.0) | 30.9 s | 30.9 s |
| 2 | heavy class last | 30.9 s | 7.3 s |

The job takes as long as before; the other tests' results and failures are known 2.6 and 4.2 times earlier.

See [Selection model & limits](soundness.md) for the complete 50-mutation / 183,950-test breakdown.

## 4. Matched Gradle and Greenlight measurements

Both experiments used [Element X Android at 79b83b25](https://github.com/element-hq/element-x-android/commit/79b83b25962c3c209395c9f0e85010cdece2ff1b), macOS 26.1 arm64, 12 logical CPUs and 24 GiB RAM. Each number is the median of three local runs after one warm-up per mode. The experiments ran separately.

### One JVM module

Axiom 0.6.0, Temurin 21.0.6, Gradle 9.9.3, a four-worker cap for both Gradle and replay. The checkout was already compiled, with a warm daemon and configuration cache. Both Gradle test runs used `--offline --no-build-cache` and reran only the test task. The script checked the exact same 28 IDs across plain Gradle, capture and the snapshot. Replay accounted for all 28 passes. There were no ArchUnit tests in this module. See the generated project above for the lane comparison.

| Step | Wall time | Peak sampled job RSS |
|---|---:|---:|
| Plain Gradle test | 2.753 s | 5.48 GiB |
| Capture with class isolation | 3.790 s | 5.35 GiB |
| Classpath export in a separate Gradle invocation | 0.576 s | 5.05 GiB |
| Snapshot with task environments | 0.593 s | 5.02 GiB |
| Pack | 0.147 s | 4.50 GiB |
| Replay all 28 tests | 0.293 s | 4.56 GiB |
| Select against the unchanged checkout | 0.551 s | 4.76 GiB |

Refreshing the store took **5.104 s** (median of each run's combined capture, export, snapshot and pack times). Reusing it for an unchanged checkout took 0.551 s for selection, with no tests selected. That excludes checkout, compilation, export and artifact transfer. On changed builds include those costs and replay the selected tests. Keep the full-suite refresh job and the build-status check. Use the generated drift experiment above to measure how selection grows with an older store.

Three Gradle daemons accounted for most of the sampled job RSS, including during replay. Axiom workers alone used about 68–71 MiB at the three replay peaks. Short steps can fall between samples. macOS has no Linux memory cgroup, and adding process RSS can count shared pages more than once. The job totals cannot be attributed to the replay JVM.

### Greenlight on the full checkout

Greenlight 0.4.2 (`0e721bf4b`, release build), 4,486 tracked Kotlin files, no library model, warm filesystem cache. Timings include JSON output. Peak RSS comes from macOS `/usr/bin/time -l` for the scan process. The temporary baseline was generated on this same revision.

| Scan with ktlint enabled | Wall time | Peak RSS | Findings |
|---|---:|---:|---:|
| Default configuration | 0.497 s | 409.7 MiB | 9,696 |
| Combined, baseline off | 0.491 s | 406.2 MiB | 9,696 |
| Combined, baseline off, one thread | 2.293 s | 378.9 MiB | 9,696 |
| Standard rules only, baseline off | 0.471 s | 25.2 MiB | 33 |
| Standard rules only, baseline off, one thread | 1.006 s | 16.2 MiB | 33 |
| Combined with the generated baseline | 0.494 s | 404.5 MiB | 0 |

The script hashes sorted JSON diagnostics, including messages and locations. They matched across repetitions and worker counts within each rule configuration. One thread saved 27.3 MiB on combined scans at a cost of 1.802 s. Filtering through the baseline removed findings from the output with little effect on peak RSS. These measurements cover one checkout and leave the defaults unchanged.

### Reproduce

Use a dedicated checkout at the revision above, with the Android SDK and JDK configured and Gradle dependencies already cached. Run these commands from the Axiom checkout with the corresponding binaries on PATH. `matched.sh` expects a conventional `:module:test` task, its standard XML results directory and a new output directory outside the checkout. `greenlight.py` requires macOS and Python 3.9 or newer.

```bash
(cd "$ELEMENT" && ./gradlew --offline --no-build-cache --max-workers 4 :libraries:core:test)
scripts/bench/matched.sh "$ELEMENT" :libraries:core "$OUTPUT" 3
python3 scripts/bench/greenlight.py "$ELEMENT" 3
```

## 5. Nightly Capture and Pull Requests on a Large App (Element X Android)

What v0.11.0 changes on a project with thousands of Compose, Robolectric and plain unit tests: [Element X Android at 79b83b25](https://github.com/element-hq/element-x-android/commit/79b83b25962c3c209395c9f0e85010cdece2ff1b), 4,895 recorded tests. Its Konsist suite was left out of every capture.

- **Machine:** a shared Linux x86_64 cloud container, 4 CPUs, 16 GB of memory. The same build varies by about 10% from run to run, and more from one day to the next.
- **Runs:** every figure is a single run, except where a range is given. Compare the ratios, not the seconds.
- **Settings:** Axiom's defaults, `--max-workers 4`, a 6 GB Gradle heap.

### Nightly: capture, snapshot and pack

All runs were on the same day.

| Version | Total | Cut | Capture | Snapshot and pack |
|---|---:|---:|---:|---:|
| v0.10.0 | **1,603 s** | | 1,539 s | 64 s |
| [#47](https://github.com/aglose/axiomatic/pull/47), three runs | **362 to 388 s** | **76 to 77%** | 335 to 364 s | 25 to 27 s |
| v0.11.0: also [#52](https://github.com/aglose/axiomatic/pull/52), [#53](https://github.com/aglose/axiomatic/pull/53) | **387 s** | **76%** | 360 s | 27 s |

The project was compiled beforehand and the Gradle build cache was off during the capture. Nine tests fail on this machine with and without Axiom.

### Six merged pull requests

Each pull request's Kotlin, XML and build files were changed back on the recorded revision, then the steps of the action's `mode: pr` ran: compile and export, `select`, and `run --stop-build-daemons`, with a cold Gradle. Measured with #47.

| Pull request | Whole job | Cut | Select and run | Cut |
|---|---:|---:|---:|---:|
| 1 | 332 → 72 s | **78%** | 274 → 13 s | **95%** |
| 2 | 375 → 93 s | **75%** | 310 → 20 s | **94%** |
| 3 | 455 → 155 s | **66%** | 357 → 68 s | **81%** |
| 4 | 495 → 157 s | **68%** | 352 → 52 s | **85%** |
| 5 | 529 → 134 s | **75%** | 386 → 28 s | **93%** |
| 6 | 544 → 74 s | **86%** | 453 → 16 s | **96%** |

What is left is mostly Gradle compiling the project, 58 to 106 s of each job, which Axiom does not change. [Keeping Gradle's configuration cache](ci-and-merge-queue.md#keep-gradles-configuration-cache-between-jobs) cut that step from about 58 s to 32 s for a small pull request.

### Test classes per capture JVM

`-Daxiom.classesPerJvm` trades nightly time for tests selected on a pull request. The default is 4.

| | 4 classes per JVM | 1 class per JVM |
|---|---|---|
| Nightly, two runs each | 440 and 534 s | 588 and 646 s |
| Tests that run on every pull request | 60 | 23 |
| Selected on the six pull requests | 60, 171, 702, 1,500, 804, 133 | 45, 123, 400, 1,131, 763, 96 |
| `axiom run` on the six pull requests | 7, 14, 63, 46, 21, 11 s | 5, 12, 59, 28, 14, 8 s |

These nightlies ran on a slower day than the table above; compare them with each other. Choose `1` if pull request time matters more to you than the nightly's.

### Deliberate changes: did any failing test go unselected?

207 breaking changes in seven rounds. After each round every recorded test ran, and each newly failing test was looked up in Axiom's selection. **None was missing**, with either number of classes per JVM. See the [selection limits](soundness.md#2-207-change-audit-on-element-x-android) for the rounds and for what this does not show.

## 6. Selection and recording on public projects (v0.12.0)

Measured on 2026-12-25 on one shared Mac (Apple M4 Pro, 12 CPUs, 24 GiB), JDK 17, Gradle 8.14.2, while other work ran on it. The code was that of v0.12.0 before its last changes. Read the times as rough. [docs/EVIDENCE.md](https://github.com/aglose/axiomatic/blob/main/docs/EVIDENCE.md) has the method, the reports and the limits.

### Real commits: full run against selection

Medians. The Axiom column includes export and selection. No column includes compiling.

| | Full Gradle run | Selection run in Gradle | Recording a baseline |
|---|---:|---:|---:|
| mockito-core, 8 commits that select about 660 of 2,350 tests | 37.6 s | 13.1 s | 108 s |
| json-path, 8 commits | 1.5 s | 2.3 s | 11 s |

- On a suite of two seconds Axiom saves nothing.
- Four more mockito-core commits selected every test, so they saved nothing either.
- Do not use `axiom run` for a project whose tests start JUnit themselves, as mockito's do. It reported 23 to 36 failures there that Gradle does not have.

### What recording costs

Two generated projects of 24 modules and 1,859 tests, each with one ArchUnit class that takes 20 s. Medians of five interleaved runs with 4 workers and a warm Gradle daemon. The last column is the number of tests selected for a change to one method that 24 tests call.

| | Wall time | CPU minutes | Selected |
|---|---:|---:|---:|
| **JUnit 4**, without Axiom | 23.6 s | 0.86 | |
| up to 4 classes per JVM (default) | 26.5 s | 0.96 | 81 |
| 1 class per JVM | 26.6 s | 1.79 | 66 |
| `-Daxiom.isolation=jvm` | 26.1 s | 1.18 | 26 |
| **Parallel JUnit 5**, without Axiom | 24.2 s | 1.05 | |
| default (1 class per JVM here) | 27.0 s | 2.30 | 66 |
| `-Daxiom.isolation=jvm` | 27.0 s | 1.36 | 1,859 (all) |

The slow class hides most of the difference in wall time, so compare the CPU minutes.

### Starting a small run

`axiom run` on a generated project with 24 modules, JDK 17, 4 threads. Medians of interleaved pairs against v0.11.0's code on the same busy Mac, before the last features were merged. The pairs and the CPU time say more than the wall times.

| Tests | Wall time | CPU time | Faster in |
|---:|---:|---:|---:|
| 9 | 359 → 262 ms | 653 → 367 ms | 20 of 20 pairs |
| 305 | 1,158 → 761 ms | 1,620 → 1,249 ms | 16 of 16 pairs |
| 1,829 | 4,331 → 3,912 ms | 21.3 → 20.4 s | 11 of 12 pairs |

The `axiom daemon-run` command took 60 ms instead of 608 ms for 9 tests (15 interleaved runs), because its client now starts faster.
