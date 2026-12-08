# Axiom `v0.2.0` Roadmap & Implementation Plan

Building on the `v0.1.1` release (100% recall / `0` false negatives across `183,950` ground-truth test executions), `v0.2.0` closes the remaining enterprise Android monorepo and UI-test integration gaps:

## Pillar 1 — Exact Gradle Dependency Graph Export for Stage-1
- [x] Add stateless, Gradle 9.x Isolated Projects & Config-Cache compliant `gradle/axiom-graph.init.gradle.kts` (`axiomExportGraph` task) exporting `modulePath\tprojectDir\tdep1,dep2,...` into `module-graph.tsv`.
- [x] Extend `Stage1Selector.parseWorkspace(repoRoot, exportedGraphFile)` to merge exact resolved project dependencies (including hidden dependencies inside compiled binary convention plugins) and wire `--graph <tsv>` into `axiom stage1` & `axiom replay`.
- [x] Add `axiom path graph-init` in Rust CLI and verify with `Stage1GraphExportTest` and live Gradle 9.9.1 Config-Cache export on HomeSafe.

## Pillar 2 — First-Class Robolectric Execution in `AxiomRunner` & `AxiomDaemon`
- [x] Extend `gradle/axiom-export.init.gradle.kts` with backward-compatible 5th TSV column exporting base64-encoded `testTask.systemProperties` (capturing `robolectric.*`, `android.*`, and custom test flags).
- [x] Update `AxiomRunner` to apply/restore per-module `systemProperties` safely around Robolectric & Android unit test classes (with `ContextClassLoader` + `@RunWith` detection + module-CWD isolation).
- [x] Verify end-to-end with unit tests (`AxiomRunnerSysPropsTest`) and live HomeSafe Config-Cache export.

## Pillar 3 — Atomic `.axd` Delta CLI, `.axp` Attestations, & Turnkey GitHub Action
- [x] Add `axiom delta`, `axiom apply-delta`, and `axiom attest` subcommands in `AxiomMain` and wire delegation in `crates/axiom-cli`.
- [x] Ship turnkey composite GitHub Action [`action.yml`](../action.yml) (`uses: aglose/axiom@v0.2.0`) supporting `mode: install | shadow | select | update-golden | merge-check`.
- [x] Verify `delta` → `apply-delta` → `attest` → `merge-check` end-to-end in `DeltaAndAttestCliTest`.

## Pillar 4 — `apksim` UI Test Selection Bridge (`axiom apksim-select`)
- [x] Implement `ApksimBridge` (`dev.axiom.apksim.ApksimBridge`) combining `apksim`'s `deps.json.gz` with Axiom's canonical bytecode (`M:`/`H:`) and per-key XML (`R:`) diff to output exact `-e class` / test filter lists for `apksim` `instrument.py` without whole-suite fallbacks on comments or unrelated classes in shared files.
- [x] Wire `axiom apksim-select` in `AxiomMain` & `crates/axiom-cli`, and verify with `ApksimBridgeTest`.

## Verification & Docs
- [x] Pass full JVM test suite (`gradle -p jvm test shadowJar :jvm:axiom-dsl:jar`) and native Rust suite (`cargo test && cargo build --release`).
- [x] Update docs and live webapp (`https://axiom-ci.web.app`), ready to cut `v0.2.0` once internal repo feedback is folded in.
