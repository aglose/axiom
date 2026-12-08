# Axiom Multi-Project Empirical Benchmarks

All measurements below were collected live against real repositories with **zero modifications** to target build files (using `gradle/axiom-shadow.init.gradle.kts` and `gradle/axiom-export.init.gradle.kts`).

## 1. Six-Project Android / KMP Monorepo Validation Matrix

| Repository | Architecture & Gradle Version | Modules / Composites | Stage-1 Replay Speed & Module Skip | Live Shadow Mode & Selection Proof |
|---|---|---|---|---|
| **[HomeSafe](https://github.com/aglose/HomeSafe)** | KMP + Compose + Metro DI + Room (Gradle 9.9.1, Config Cache) | 14 modules (`:shared` + 7 features + `:fake-frigate`) | **100 commits in 6.4s:** **36.0%** zero-compile, **50.9%** avg module skip, **96.7%** avg unit-test skip across 57 code commits | **3,679 / 3,679** tests captured (`100%` sealed, `98.8%` zero-`PUTSTATIC`). `:shared` edit -> **99.7%–99.9% skipped**; live injected `"404"->"403"` bug caught in **3s** (3 RUN / 3,676 SKIP). Dual-side `:app:desktopTest` captured Compose UI + ViewModel + `FakeFrigateServer` atoms (`100%` skip on pure UI when server changes). |
| **[duckduckgo/Android](https://github.com/duckduckgo/Android)** | 206-module Android monorepo, Metro DI, **Develocity PTS**, **Robolectric 4.x** (Gradle 9.8.0, AGP 9.4.1, Config Cache) | **206 modules** (dynamic `eachFile` discovery) | **25 commits in 388 ms:** **74.7%** avg module skip (35-file PR `22b8fdc9` -> **1/206** compiled; `:common-utils` ABI/inline edit -> **59/206**) | Live Robolectric 4.x `:js-messaging-impl:testDebugUnitTest` passed with Config Cache stored, **0 ASM/SandboxClassLoader clashes**, `0` `$$robo$$` pollution, **100.0%** no-op skip (664 ms), **100%** selection on `AndroidManifest.xml` edit (`ENV:robolectric`). |
| **[thunderbird/thunderbird-android](https://github.com/thunderbird/thunderbird-android)** | Multi-app monorepo (`app-thunderbird` + `app-k9mail`), KMP + Compose, `TYPESAFE_PROJECT_ACCESSORS`, **Gradle 9.7.0 Isolated Projects** | **158 modules** + `build-plugin` composite | **25 commits in 1.02s:** 80-file refactor `152f695c` narrowed to **39/158** modules | Passed **100% Gradle Isolated Projects** (`gradle.lifecycle.beforeProject`). **277 tests** captured across `:core:common` + `:core:featureflag`: **automatically caught & sealed-guarded 6 `ClassLoader.getResourceAsStream` JSON catalog tests (`[UNSEALED]`)** while proving **271/277 (97.8%)** safe to skip; single `:core:common` mutation -> **97.5% skipped** (850 ms). |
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
