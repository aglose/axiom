---
title: Axiom
hide:
  - navigation
  - toc
---

<div class="hero" markdown>
<div markdown>

# 100% sound deterministic test selection for Gradle monorepos

<p class="lead">Axiom records exact bytecode witnesses per test, skips unaffected modules and tests with zero missed regressions, and executes impacted Kotlin, Java, and Android unit suites in milliseconds — with zero build-file edits.</p>

```bash
brew install aglose/tap/axiom
axiom replay --repo . --commits 50
```

[Quick start](quickstart.md){ .md-button .md-button--primary }
[Soundness proof](soundness.md){ .md-button }
[Benchmarks](benchmarks.md){ .md-button }

<p class="hero-release">Release <a href="https://github.com/aglose/axiom/releases/tag/v@VERSION@">v@VERSION@</a> · <a href="changelog/">Changelog</a> · <a href="https://github.com/aglose/axiom">GitHub</a></p>

</div>
</div>

<div class="stat-strip">
<div class="stat-card">
<div class="stat-value">0 missed</div>
<div class="stat-label">False negatives</div>
<div class="stat-note">499 / 499 real failures caught across 183,950 test runs</div>
</div>
<div class="stat-card">
<div class="stat-value">87–335 ms</div>
<div class="stat-label">Selected PR run</div>
<div class="stat-note">AxiomDaemon (87 ms) or Leyden AOT (335 ms) vs. 3–45 s Gradle</div>
</div>
<div class="stat-card">
<div class="stat-value">98.8%</div>
<div class="stat-label">Avg suite skipped</div>
<div class="stat-note">Across 23 real killing mutations on HomeSafe (3,679 tests)</div>
</div>
<div class="stat-card">
<div class="stat-value">4.7× faster</div>
<div class="stat-label">Even at 100% suite</div>
<div class="stat-note">All 3,679 tests in 9.58 s vs. ~45 s Gradle</div>
</div>
</div>

## Why Axiom

<div class="grid cards" markdown>

-   **Exact bytecode witnesses, not ML guesses**

    Records method (`M:`), vtable + `<clinit>` (`H:`), per-key XML resource (`R:`), manifest/asset (`ENV:`), and new-test (`TDECL:`) atoms per test. No historical training bias and no probabilistic misses on `main`.

    [How it works →](how-it-works.md)

-   **Zero build-file changes**

    Attach stateless Gradle init scripts via `-I "$(axiom path shadow-init)"`. 100% compliant with Gradle 9.x Isolated Projects, Configuration Cache, JUnit 4, JUnit 5, and Robolectric 4.x.

    [Quick start →](quickstart.md)

-   **Multi-composite monorepo native**

    Stage-1 out-of-band planning parses single-root and rootless multi-composite `includeBuild` graphs in milliseconds — skipping 74.7% of modules on `duckduckgo/Android` (206 modules) before invoking Gradle.

    [Benchmarks →](benchmarks.md)

-   **Sub-second warm execution**

    `AxiomRunner` and `AxiomDaemon` bypass Gradle `Test` task overhead with isolated per-worker `URLClassLoader` pools, LPT test sharding, and JDK 25 Project Leyden `-XX:AOTCache`.

    [CLI reference →](cli-reference.md)

-   **Conservative taint sealing**

    A test that reads a file, opens a classpath resource, loads a class by name or loads a service depends on exactly that file, resource, class or service registration. Lookups that cannot be tracked (`System.getenv`, files outside the repository, generated resources and service files) mark the test `[UNSEALED]`, and it is never skipped.

    [Soundness proof →](soundness.md)

-   **Zero-risk Shadow Mode & Merge Queue**

    Prove `0` missed failures on your real PRs with `axiom verify` before enabling skipping, then reuse disjoint PR proofs across merge-queue batches with `axiom merge-check`.

    [CI & Merge Queue →](ci-and-merge-queue.md)

</div>

## Against Gradle and Develocity PTS

| | Axiom `v@VERSION@` | Develocity PTS | Standard Gradle |
|---|---|---|---|
| **Selection model** | Exact bytecode + resource + taint witnesses | Probabilistic ML classifier | Module-level build cache |
| **Missed regressions** | **0 / 499** (`100.00%` recall verified) | ~1–5% configurable miss budget | 0 (runs whole module) |
| **Granularity** | Individual `@Test` method & XML key | Test class | Whole Gradle test task |
| **Multi-composite skip** | Out-of-band in `20–388 ms` | Requires Gradle configuration | Full Gradle configuration |
| **Execution overhead** | `87 ms` daemon / `335 ms` AOT (`4.7×` full suite) | Standard Gradle `Test` JVM | Standard Gradle `Test` JVM |
| **Build file edits** | **Zero** (`-I` init script) | Gradle plugin + server | None |

## Architecture

[![Axiom architecture: Stage-1 Planner, Bytecode Witness Agent, Compact Binary Store, and Warm Leyden Runner](architecture.svg)](how-it-works.md)

Read [How it works](how-it-works.md) for the full technical design, [Soundness proof](soundness.md) for the 12 adversarial traps and 50-mutation audit, or [CLI reference](cli-reference.md) for every command.
