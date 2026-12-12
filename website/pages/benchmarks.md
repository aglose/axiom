---
title: Benchmarks
---

# Benchmarks

All measurements below were collected live against real open-source repositories with **zero modifications** to target build files (using `axiom-shadow.init.gradle.kts` and `axiom-export.init.gradle.kts`).

## 1. Execution Speed & Binary Storage (HomeSafe, Apple Silicon, JDK 25)

| Metric | Baseline (Gradle / Text) | Axiom `v@VERSION@` | Improvement |
|---|---|---|---|
| **3 Selected PR Tests (`ServerUptimeViewModel`)** | ~3–45 s (`testAndroidHostTest`) | **335–381 ms** (Leyden `-XX:AOTCache`) / **87 ms** (`AxiomDaemon`) | **>98% faster** |
| **Live 1-Line Bug Catch (`:shared` `"404"->"403"`)** | ~45 s full suite | **~3 s** end-to-end (compile `:shared` + select + 3 tests) | **~93% faster (15×)** |
| **Full Suite — ALL 3,679 Pure-JVM Unit Tests (0% skip)** | ~45 s (Gradle across 9 modules) | **9.58 s** (`--in-process`) / **22.7 s** (forked workers, `3,679/3,679` passed) | **2–4.7× faster** |
| **Golden Witness Store (`159,255` atoms, `3,679` tests)** | 144.33 MB (`.axg` text) | **4.23 MB** (`.axb` dictionary + delta-varint GZIP; `~5–37 MB` on 30K-test repos) | **34.2× smaller** |
| **Atomic Commit Deltas (`.axd`) & Attestations (`.axp`)** | 145–194 MB (v0.2.0) | **~30 KB – 1.4 MB** on 1K–31K test monorepos (`AXD2` + GZIP `.axp`) | **>100× smaller** |
| **Golden Store Load + Selection Query** | ~1.5 s text scan | **109 ms** load + **0.26 ms (`257 µs`)** BitSet query | **~15× faster** |
| **Shaded Agent Footprint** | — | **308 KB** `axiom-agent-all.jar` + **5.3 KB** `axiom-boot.jar` | `0` ASM clashes |

## 2. Six-Project Android / KMP Monorepo Validation Matrix

| Repository | Architecture & Gradle Version | Modules / Composites | Stage-1 Replay & Module Skip | Live Shadow Mode & Selection Proof |
|---|---|---|---|---|
| **[HomeSafe](https://github.com/aglose/HomeSafe)** | KMP + Compose + Metro DI + Room (Gradle 9.9.1, Config Cache) | 14 modules (`:shared` + 7 features + `:fake-frigate`) | **100 commits in 6.4 s:** **36.0%** zero-compile, **50.9%** avg module skip, **96.7%** avg test skip on 57 code commits | **3,679 / 3,679** tests captured (`99.7%` sealed). **50-mutation audit:** `499/499` failures caught, **`0` missed**, `98.8%` avg skipped. Dual-side `:app:desktopTest` isolated UI vs. `FakeFrigateServer`. |
| **[duckduckgo/Android](https://github.com/duckduckgo/Android)** | 206-module Android monorepo, Metro DI, Develocity PTS, **Robolectric 4.x** (Gradle 9.8.0, AGP 9.4.1, Config Cache) | **206 modules** (dynamic `eachFile` discovery) | **25 commits in 388 ms:** **74.7%** avg module skip (35-file PR `22b8fdc9` → **1/206** compiled; `:common-utils` ABI edit → **59/206**) | Live Robolectric 4.x `:js-messaging-impl:testDebugUnitTest` passed with Config Cache stored, **0 ASM/SandboxClassLoader clashes**, **100.0%** no-op skip (`664 ms`), **100%** selection on `AndroidManifest.xml` edit. |
| **[thunderbird/thunderbird-android](https://github.com/thunderbird/thunderbird-android)** | Multi-app monorepo (`app-thunderbird` + `app-k9mail`), KMP + Compose, `TYPESAFE_PROJECT_ACCESSORS`, **Gradle 9.7.0 Isolated Projects** | **158 modules** + `build-plugin` composite | **25 commits in 1.02 s:** 80-file refactor `152f695c` narrowed to **39/158** modules | Passed **100% Gradle Isolated Projects**. **277 tests** captured across `:core:common` + `:core:featureflag`: auto-sealed 6 `ClassLoader.getResourceAsStream` JSON catalog tests (`[UNSEALED]`) while proving **271/277 (97.8%)** safe to skip; `:core:common` mutation → **97.5% skipped** (`850 ms`). |
| **[bitwarden/android](https://github.com/bitwarden/android)** | Multi-app Android monorepo (Password Manager + Authenticator), multi-line `include(...)` | **11 modules** | **25 commits in 308 ms:** **38.9%** avg module skip (biometrics PR `1cd023c8` → **2/11**, Crowdin pull `d00c139a` → **1/11**) | Verified multi-line `include(...)` parsing and conservative global escalation on SDK/Kotlin bumps. |
| **[gini/gini-mobile-android](https://github.com/gini/gini-mobile-android)** | Multi-SDK monorepo (`Capture`, `Bank`, `Health`) + standalone example apps | **11 modules** | **25 commits in 639 ms:** **44.0%** zero-compile, **47.6%** avg module skip | Verified commented-out `//include(...)` filtering and multi-SDK dependency isolation. |
| **[blundell/monorepo](https://github.com/blundell/monorepo)** | Rootless multi-composite monorepo (`tut-app-1`, `tut-app-2`, `mono-build-logic`) sharing `../mono-libraries/*` | **3 peer composites**, **12 modules** | **20 ms** out-of-band planning (zero Gradle) | `tut-app-1` edit skips **2/3 composites**; shared `:http` ABI edit propagates to `tut-app-2:app` while **skipping `tut-app-1:app`** (which depends only on `:logging`). |

## 3. Where a Job's Time and Memory Go (Generated Project, Linux Container)

Every step of an Axiom job, each one run under [`axiom phase`](cli-reference.md): wall time, memory by kind of process, and the timeline of every `axiom run`. The project is generated, so anyone can run the same measurement: `scripts/bench/phases.sh <work-dir>` ([source](https://github.com/aglose/axiom/tree/main/scripts/bench)).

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

See [Soundness Proof](soundness.md) for the complete 50-mutation / 183,950-test breakdown.
