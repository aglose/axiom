# Axiom Multi-Project Empirical Benchmarks

These historical measurements describe specific builds and a generated fixture. The Leyden timing used an experimental JVM configuration. The standard launcher does not set up an AOT cache. See [current benchmarks](../website/pages/benchmarks.md) and [selection limits](../website/pages/soundness.md).

## 1. Six-Project Android / KMP Monorepo Validation Matrix

The replay figures were measured before v0.12.0. Since then, documentation, scripts and configuration files count as changes, because a build can copy them into test resources. Zero-compile and skip percentages are lower now: on this repository's own last 94 commits, 4.3% of commits needed no compiling instead of 9.6%.

| Repository | Architecture & Gradle Version | Modules / Composites | Stage-1 Replay Speed & Module Skip | Shadow mode and selection observations |
|---|---|---|---|---|
| **[HomeSafe](https://github.com/aglose/HomeSafe)** | KMP + Compose + Metro DI + Room (Gradle 9.9.1, Config Cache) | 14 modules (`:shared` + 7 features + `:fake-frigate`) | **100 commits in 6.4s:** **36.0%** zero-compile, **50.9%** avg module skip, **96.7%** avg unit-test skip across 57 code commits | **3,679 / 3,679** tests captured (`100%` sealed, `98.8%` zero-`PUTSTATIC`). `:shared` edit -> **99.7%–99.9% skipped**; live injected `"404"->"403"` bug caught in **3s** (3 RUN / 3,676 SKIP). Dual-side `:app:desktopTest` captured Compose UI + ViewModel + `FakeFrigateServer` atoms (`100%` skip on pure UI when server changes). |
| **[duckduckgo/Android](https://github.com/duckduckgo/Android)** | 206-module Android monorepo, Metro DI, **Develocity PTS**, **Robolectric 4.x** (Gradle 9.8.0, AGP 9.4.1, Config Cache) | **206 modules** (dynamic `eachFile` discovery) | **25 commits in 388 ms:** **74.7%** avg module skip (35-file PR `22b8fdc9` -> **1/206** compiled; `:common-utils` ABI/inline edit -> **59/206**) | Live Robolectric 4.x `:js-messaging-impl:testDebugUnitTest` passed with Config Cache stored, **0 ASM/SandboxClassLoader clashes**, `0` `$$robo$$` pollution, **100.0%** no-op skip (664 ms), **100%** selection on `AndroidManifest.xml` edit (`ENV:robolectric`). |
| **[thunderbird/thunderbird-android](https://github.com/thunderbird/thunderbird-android)** | Multi-app monorepo (`app-thunderbird` + `app-k9mail`), KMP + Compose, `TYPESAFE_PROJECT_ACCESSORS`, **Gradle 9.7.0 Isolated Projects** | **158 modules** + `build-plugin` composite | **25 commits in 1.02s:** 80-file refactor `152f695c` narrowed to **39/158** modules | Passed **100% Gradle Isolated Projects** (`gradle.lifecycle.beforeProject`). **277 tests** captured across `:core:common` + `:core:featureflag`: **automatically caught & sealed-guarded 6 `ClassLoader.getResourceAsStream` JSON catalog tests (`[UNSEALED]`)** while skipping **271/277 (97.8%)**; single `:core:common` mutation -> **97.5% skipped** (850 ms). |
| **[bitwarden/android](https://github.com/bitwarden/android)** | Multi-app Android monorepo (Password Manager + Authenticator), multi-line `include(...)` | **11 modules** (`:app`, `:authenticator`, `:core`, `:data`, `:network`, `:ui`, ...) | **25 commits in 308 ms:** **38.9%** avg module skip (biometrics PR `1cd023c8` -> **2/11**, Crowdin pull `d00c139a` -> **1/11**) | Verified multi-line `include(...)` parsing and conservative global escalation on SDK/Kotlin bumps. |
| **[gini/gini-mobile-android](https://github.com/gini/gini-mobile-android)** | Multi-SDK monorepo (`Capture`, `Bank`, `Health`) + standalone example apps | **11 modules** | **25 commits in 639 ms:** **44.0%** zero-compile, **47.6%** avg module skip | Verified commented-out `//include(...)` filtering and multi-SDK dependency isolation. |
| **[blundell/monorepo](https://github.com/blundell/monorepo)** | Rootless multi-composite monorepo (`tut-app-1`, `tut-app-2`, `mono-build-logic`) sharing `../mono-libraries/*` | **3 peer composites**, **12 modules** | **20 ms** out-of-band planning (zero Gradle) | `tut-app-1` edit skips **2/3 composites** (`tut-app-2`, `mono-build-logic`); shared `:http` ABI edit propagates to `tut-app-2:app` while **skipping `tut-app-1:app`** (which only depends on `:logging`). |

---

## 2. Execution Speed & Binary Storage Benchmarks (HomeSafe, macOS Apple Silicon, JDK 25.0.4.1)

| Metric | Baseline (Gradle / Text) | Axiom | Improvement |
|---|---|---|---|
| **3 Selected PR Tests (`ServerUptimeViewModel#uptimeError`)** | ~3–45s (Gradle `testAndroidHostTest`) | **335–381 ms** (Project Leyden `-XX:AOTCache`) / **87 ms** (`AxiomDaemon`) | **>99% faster** |
| **Full Suite — ALL 3,679 HomeSafe Unit Tests** | ~45s (Gradle across 9 modules) | **9.58s** (`3,679 passed, 0 failed`, 8 isolated LPT workers) | **~79% faster even at 100% suite** |
| **Golden Witness Store Size (`149,910` atoms, `3,679` tests)** | 81.70 MB (`.axg` text) | **3.98 MB** (`.axb` dictionary + delta-varint GZIP) | **20.5x smaller** |
| **Golden Store Load + BitSet Selection Query** | ~1.5s text scan | **97 ms load + 221 µs (0.22 ms) query** | **~15x faster** |
| **Shaded Agent Footprint** | — | **308 KB** `axiom-agent-all.jar` (`0` unrelocated ASM) + **5.3 KB** `axiom-boot.jar` | Zero classpath clashes |

---

## 3. 50-Mutation Ground-Truth Soundness Audit (`v0.1.1`, HomeSafe)

To verify deterministic reliability beyond synthetic unit tests, Axiom `v0.1.1` was tested against **50 real business-logic bytecode mutations** distributed round-robin across **all 9 HomeSafe modules** (`atlas`, `car3d`, `charging`, `fake-frigate`, `finance`, `fitness`, `packages`, `shared`, `weather`) covering forward conditional branch inversions (`BRANCH_FLIP`), arithmetic flips (`ARITH_FLIP`), numeric/string constants (`CONST_INT`/`CONST_STR`), and `<clinit>` static initializers. For every mutation, **both** `axiom select` and the **entire 3,679-test suite** were executed (`183,950` total ground-truth test runs):

| Soundness Metric | Result |
|---|---|
| **Real production mutations audited** | **50** (all 9 modules) |
| **Total ground-truth test executions** | **183,950** (`50 × 3,679`) |
| **Killing mutations (broke ≥ 1 real test)** | **23 / 50 (46.0%)** |
| **Total actual test failures across all runs** | **499** |
| **Failures caught by Axiom selection (Recall)** | **499 / 499 (100.00%)** |
| **False Negatives (`ActualFailures ∩ AxiomSkipped`)** | **0** |
| **Avg suite skipped (all mutations / killing mutations)** | **99.0% / 98.8%** |
| **Sealed witness rate (`v0.1.1` w/ I/O + env + `<clinit>` hooks)** | **99.7%** (`3,667` sealed, `12` `[UNSEALED]`) |

Selected real-bug precision examples (out of `3,679` tests):
- `FitnessBoardBuilder#build` (`BRANCH_FLIP`): **202** failed → Axiom ran **224** (**93.9%** skipped) → **202 / 202 caught, 0 missed**
- `FitnessViewModel$1$1#emit` (`CONST_INT`): **130** failed → Axiom ran **142** (**96.1%** skipped) → **130 / 130 caught, 0 missed**
- `ActiveWorkout#getSetCount` (`BRANCH_FLIP`): **41** failed → Axiom ran **55** (**98.5%** skipped) → **41 / 41 caught, 0 missed**
- `FakeFrigateServer#start` (`BRANCH_FLIP`): **24** failed → Axiom ran **34** (**99.1%** skipped) → **24 / 24 caught, 0 missed**
- `AnthropicApi$MessageAssembler#accept` (`CONST_STR`): **5** failed → Axiom ran **18** (**99.5%** skipped) → **5 / 5 caught, 0 missed**
- `LittleEndianReader#tag` (`ARITH_FLIP`): **3** failed → Axiom ran **15** (**99.6%** skipped) → **3 / 3 caught, 0 missed**

---

## 4. Where a Job's Time and Memory Go (Generated Project, Linux Container)

Every step of an Axiom job, each one run under [`axiom phase`](../website/pages/cli-reference.md): wall time, memory by kind of process, and the timeline of every `axiom run`. The project is generated, so anyone can run the same measurement: `scripts/bench/phases.sh <work-dir>` ([source](https://github.com/aglose/axiomatic/tree/main/scripts/bench)).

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
