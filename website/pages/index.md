---
title: Axiom
hide:
  - navigation
  - toc
---

<div class="hero" markdown>
<div markdown>

# Select JVM tests for your Gradle build

<p class="lead">Axiom records the methods and resources your tests use, then selects tests to rerun after a change. Try it on Kotlin, Java, or Android projects with JUnit and Robolectric. Start alongside a full Gradle run to check for missed dependencies.</p>

```bash
brew install aglose/tap/axiom
axiom replay --repo . --commits 50
```

[Quick start](quickstart.md){ .md-button .md-button--primary }
[Selection model & limits](soundness.md){ .md-button }
[Benchmarks](benchmarks.md){ .md-button }

<p class="hero-release">Release <a href="https://github.com/aglose/axiom/releases/tag/v@VERSION@">v@VERSION@</a> · <a href="changelog/">Changelog</a> · <a href="https://github.com/aglose/axiom">GitHub</a></p>

</div>
</div>

<div class="stat-strip">
<div class="stat-card">
<div class="stat-value">66–86%</div>
<div class="stat-label">Less PR time</div>
<div class="stat-note">Six Element X Android PRs replayed on #47 with cold Gradle</div>
</div>
<div class="stat-card">
<div class="stat-value">76%</div>
<div class="stat-label">Less nightly capture time</div>
<div class="stat-note">Element X Android capture, snapshot, and pack: 1,603 s → 387 s (v0.11.0)</div>
</div>
<div class="stat-card">
<div class="stat-value">0 / 6,820</div>
<div class="stat-label">Missed in Element X audit</div>
<div class="stat-note">207 changes tested together in seven rounds on #47</div>
</div>
<div class="stat-card">
<div class="stat-value">34.2×</div>
<div class="stat-label">Smaller witness store</div>
<div class="stat-note">4.23 MB .axb binary store on HomeSafe (159,255 atoms, 3,679 tests)</div>
</div>
</div>

## Why Axiom

<div class="grid cards" markdown>

-   **Bytecode, resource, and task witnesses**

    Records method (`M:`), class hierarchy + `<clinit>` (`H:`), per-key XML resource (`R:`), manifest/asset (`ENV:`), task classpath/launch (`TASK:`), and test declaration (`TDECL:`/`TMEM:`) atoms per test — deterministic selection from what each test actually ran.

    [How it works →](how-it-works.md)

-   **Zero build-file changes**

    Attach stateless Gradle init scripts via `-I "$(axiom path shadow-init)"`. Works with Gradle Configuration Cache and Isolated Projects across JUnit 4, JUnit 5, Robolectric 4.x, TestNG, Spock and Kotest test tasks. [Maven](maven.md) support is experimental.

    [Quick start →](quickstart.md)

-   **Plan work across composite builds**

    Stage-1 out-of-band planning parses single-root and rootless multi-composite `includeBuild` graphs in milliseconds — skipping 74.7% of modules on `duckduckgo/Android` (206 modules) in commit replay, with `--graph` support for binary convention plugins.

    [Benchmarks →](benchmarks.md)

-   **Flexible execution (`AxiomRunner` or Gradle)**

    Run selected JUnit 4/5 and Robolectric tests directly in memory-aware forked workers (`axiom run`), a warm local daemon (`axiom daemon`), or inside Gradle via `axiom-filter.init.gradle.kts` when you need HTML reports, coverage, TestNG or Gradle's test filters.

    [CLI reference →](cli-reference.md)

-   **Conservative `[UNSEALED]` fallbacks**

    Tracks supported file reads, classpath resource lookups, `Class.forName`, `ClassLoader.loadClass`, and `ServiceLoader` calls as exact dependencies; some observed calls, including `System.getenv`, mark a test `[UNSEALED]` for rerun. Other calls may escape detection.

    [Selection model & limits →](soundness.md)

-   **Shadow Mode & independent full-suite safety net**

    Evaluate Axiom's skip decisions against your existing full-suite CI runs with `axiom verify` before enabling PR selection, and keep an independent full-suite job on `main` or nightly to catch unmodeled dependencies and refresh baselines.

    [CI & Merge Queue →](ci-and-merge-queue.md)

</div>

## Scope and trade-offs

| Area | What Axiom does | Important limits |
|---|---|---|
| **Test frameworks** | Hooks JUnit 4 (including Robolectric 4.x) and JUnit 5 / JUnit Platform; `axiom run` runs JUnit 4/5, Robolectric, and ArchUnit `@ArchTest` fields. TestNG, Spock and Kotest are selected by class | `axiom run` does not run TestNG: use the Gradle filter script. Other engines (jqwik, Cucumber) run in full |
| **Task filters & reports** | `axiom run` honors `Test.exclude` and JUnit Platform tag/engine filters; writes console logs, JUnit XML (`--junit-xml`), `--reconcile-out` TSV, and `--metrics-out` | Does not enforce Gradle `Test.include`, `TestFilter`, JUnit 4 categories, closure `Spec`s, and writes no HTML or coverage reports — use Gradle + `axiom-filter.init.gradle.kts` when needed |
| **Risk of missed changes** | Tracks bytecode, `<clinit>`, `by lazy`, static writes, per-key XML resources, task classpaths, and hooked file/reflection/service lookups; flags some unresolved lookups | Unmodeled file APIs, annotations read by reflection without a proxy, external state (DB, network, `java.io.tmpdir`, clocks), and untaken timing branches can still be missed |
| **Recommended CI rollout** | Validate with `axiom verify` in Shadow Mode alongside full CI runs before gating PRs | Keep an independent full-suite Gradle job on `main` / nightly (and merge queue if desired) even after enabling PR selection |

## Architecture

[![Axiom architecture](architecture.svg)](how-it-works.md)

Read [How it works](how-it-works.md) for the technical design, [Selection model & limits](soundness.md) for the empirical audits and known boundaries, or [CLI reference](cli-reference.md) for every command.
