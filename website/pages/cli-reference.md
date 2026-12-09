---
title: CLI & Init Scripts
---

# CLI & Init Scripts Reference

## CLI Commands

### `axiom path <target>`
Prints the resolved path inside the installed Axiom bundle (symlink-safe for Homebrew and manual installs).

- `axiom path home` — Axiom installation root
- `axiom path shadow-init` — path to `axiom-shadow.init.gradle.kts`
- `axiom path export-init` — path to `axiom-export.init.gradle.kts`
- `axiom path graph-init` — path to `axiom-graph.init.gradle.kts`
- `axiom path filter-init` — path to `axiom-filter.init.gradle.kts` *(v0.3.0)*
- `axiom path agent-jar` — path to shaded `axiom-agent-all.jar`

### `axiom composites`
Parses single-root or rootless multi-composite Gradle workspaces natively in Rust (`< 1 ms`).

```bash
axiom composites --repo <dir>
```

### `axiom replay`
Replays historical git commits (`--first-parent -m`) through the Stage-1 planner (and optional `.axb`/`.axg` golden store) to measure expected zero-compile and test-skip rates.

```bash
axiom replay --repo <dir> [--golden <golden.axb>] [--commits 50]
```

### `axiom snapshot`
Hashes all compiled `.class` files, XML resource keys, manifests, raw assets, and `@Test` declarations, and combines them with captured `.jsonl` witnesses into a `.axg` Golden Witness Store.

```bash
axiom snapshot --repo <dir> --witness-dir <dir> --out <golden.axg> [--target android|desktop]
```

### `axiom pack`
Compresses a `.axg` text store into a compact binary `.axb` store (dictionary + delta-varint posting lists + GZIP).

```bash
axiom pack --golden <golden.axg> --out <golden.axb>
```

### `axiom select`
Computes the exact proven `RUN` and `SKIP` test sets against a `.axb` or `.axg` Golden Witness Store. Pass `--manifest` and `--gradle-filter-out` to emit a module-scoped TSV for `axiom-filter.init.gradle.kts`.

```bash
axiom select \
  --repo <dir> \
  --golden <golden.axb> \
  [--target android|desktop] \
  [--out <selected.txt>] \
  [--manifest <classpaths.tsv> --gradle-filter-out <selected-by-module.tsv>] \
  [--verbose]
```

### `axiom verify`
Shadow-mode soundness checker. Compares Axiom's `SKIP` predictions against actual `.jsonl` test outcomes and exits with code **2** on any false negative.

```bash
axiom verify \
  --repo <dir> \
  --golden <golden.axb> \
  --actual-witness-dir <dir> \
  [--target android|desktop]
```

### `axiom stage1`
Runs the out-of-band Stage-1 pre-compile planner for a unified git diff or comma-separated file list. Pass `--graph` (exported via `axiom-graph.init.gradle.kts`) to include exact dependencies injected by binary Gradle convention plugins.

```bash
axiom stage1 --repo <dir> [--golden <golden.axb>] [--graph <module-graph.tsv>] [--diff-file <pr.diff> | --changed <csv>]
```

### `axiom run`
Executes selected tests (or `ALL`) directly using either the fast in-process pool (for small PRs) or a parallel forked worker JVM pool (for multi-module, Robolectric, and large suites; recycles workers cleanly so JIT Code Cache never fills). Supports JUnit 4, Robolectric 4.x, JUnit 5, ArchUnit `@ArchTest` fields, and JUnit Platform `[engine:...]` unique IDs. Fails closed if `0` requested tests match the manifest.

```bash
axiom run \
  --manifest <classpaths.tsv> \
  --tests <ALL|@selected.txt|Class#method,...> \
  [--golden <golden.axb>] \
  [--threads 8] \
  [--forked | --in-process]
```

### `axiom daemon` & `axiom daemon-run`
Starts a persistent localhost worker pool for sub-100 ms local edit-test loops.

```bash
axiom daemon --manifest <classpaths.tsv> [--golden <golden.axb>] [--port 47831] [--threads 8]
axiom daemon-run --port 47831 --tests <ALL|@selected.txt|csv> [--reload true|false]
```

### `axiom merge-check`, `axiom delta`, `axiom apply-delta`, & `axiom attest`
Maintain compact `.axd` commit deltas on `main`, generate `.axp` PR attestations, and verify speculative merge-queue batches:

```bash
axiom delta --base <m0.axb> --head <m1.axb> --base-sha <sha0> --head-sha <sha1> --out <m0_m1.axd>
axiom apply-delta --base <m0.axb> --deltas <d1.axd,d2.axd> --out <mN.axb>
axiom attest --repo <dir> --golden <base.axb> --witness-dir <pr-witness> --pr <id> --base-commit <sha> --out <pr.axp>
axiom merge-check --golden <golden.axb> --attestations <pr1.axp,pr2.axp> [--main-drift <atomCsv>]
```

### `axiom apksim-select`
Intersects an `apksim` `deps.json.gz` UI test recording with Axiom's canonical bytecode & resource diff to output `-e class` arguments for `apksim` `instrument.py` (skipping comment-only edits and unrelated classes in shared files):

```bash
axiom apksim-select --repo <dir> --golden <golden.axb> --deps <deps.json.gz> [--target android] [--out <classes.txt>]
```

### `axiom graph` & `axiom hash-class`
Inspects Kotlin inline/const reverse dependency graphs (`axiom graph --repo <dir>`) or hashes a single `.class` file natively in Rust (`axiom hash-class --file <Foo.class>`).

---

## Gradle Init Scripts

Both init scripts use stateless `gradle.lifecycle.beforeProject { ... }` with zero outer script captures — 100% compatible with **Gradle Configuration Cache** and **Gradle 9.x Isolated Projects**.

### `axiom-shadow.init.gradle.kts`
Attaches `-javaagent:axiom-agent-all.jar` to every Gradle `Test` task.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.home` / `AXIOM_HOME` | *(auto-resolved by CLI)* | Path to Axiom installation root |
| `-Daxiom.witness.dir` / `-Daxiom.out` / `AXIOM_OUT` | `$TMPDIR/axiom-witnesses` | Output directory for per-task `.jsonl` witnesses |
| `-Daxiom.packages` / `AXIOM_PACKAGES` | *(all app packages)* | Optional comma-separated JVM internal package prefixes |
| `-Daxiom.debug` / `AXIOM_DEBUG` | `false` | Print transform diagnostics |

### `axiom-export.init.gradle.kts`
Registers `axiomExportClasspath` on every project to export `classpaths.tsv` (`module\ttask\tmoduleDir\tclasspath\tbase64SysProps`, including Robolectric/Android `systemProperties`) for `axiom run` and `axiom daemon`.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.export.file` / `-Daxiom.manifest` / `AXIOM_MANIFEST` | `$TMPDIR/axiom-classpaths.tsv` | Destination TSV manifest path |

### `axiom-graph.init.gradle.kts`
Registers `axiomExportGraph` on every project to export exact resolved `ProjectDependency` edges (`modulePath\tprojectDir\tdep1,dep2,...`) for Stage-1 planning on repos with binary Gradle convention plugins.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.graph.file` / `AXIOM_GRAPH_FILE` | `$TMPDIR/axiom-module-graph.tsv` | Destination module dependency graph TSV |

### `axiom-filter.init.gradle.kts`
Applies Axiom's method-level test selection natively inside Gradle `Test` tasks while staying 100% Configuration Cache and Isolated Projects compliant. When fed a module-scoped TSV (`--gradle-filter-out`), unaffected modules have their `Test` tasks disabled (`enabled = false`) at configuration time so Gradle skips spinning up worker JVMs for them completely.

| System Property / Env Var | Default | Description |
|---|---|---|
| `-Daxiom.selected.file` / `AXIOM_SELECTED_FILE` | *(required)* | Path to `selected-by-module.tsv` or `selected.txt` |
| `-Daxiom.force.rerun` | `false` | Set `true` to disable Gradle up-to-date caching on matched tasks |
