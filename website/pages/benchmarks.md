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

See [Soundness Proof](soundness.md) for the complete 50-mutation / 183,950-test breakdown.
