---
title: CI & Merge Queue
---

# CI & Merge Queue

Adopt Axiom safely in three progressive phases: **Shadow Mode** (zero risk), **PR Enforcement**, and **Merge-Queue Proof Reuse**.

## Turnkey GitHub Action (`aglose/axiom`)

Skip boilerplate setup with Axiom's composite GitHub Action ([`action.yml`](https://github.com/aglose/axiom/blob/main/action.yml)):

```yaml
- name: Install Axiom
  id: axiom
  uses: aglose/axiom@main
  with:
    version: v@VERSION@
    mode: install

- name: Run unit tests in Shadow Mode
  run: |
    ./gradlew -I "${{ steps.axiom.outputs.shadow-init }}" \
      -Daxiom.witness.dir=.axiom/witness \
      :shared:testAndroidHostTest

- name: Verify 0 Soundness Violations
  uses: aglose/axiom@main
  with:
    version: v@VERSION@
    mode: shadow
    golden: .axiom/golden.axb
    witness-dir: .axiom/witness
    target: android
```

Supported modes: `install`, `shadow`, `select`, `update-golden`, and `merge-check`.

## Phase 1: Zero-Risk CI Shadow Mode (`axiom verify`)

Keep running your existing full CI test suite on every PR while Axiom validates its predictions in the background. `axiom verify` exits with code **2** if any test Axiom marked `SKIP` actually failed during the real CI run:

```yaml
name: Axiom Shadow Verification
on: [pull_request]

jobs:
  shadow-verify:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 21

      - name: Install Axiom v@VERSION@
        run: |
          mkdir -p ~/.local/axiom ~/.local/bin
          curl -fsSL https://github.com/aglose/axiom/releases/download/v@VERSION@/axiom-v@VERSION@-x86_64-unknown-linux-gnu.tar.gz \
            | tar -xz -C ~/.local/axiom
          echo "$HOME/.local/axiom/bin" >> "$GITHUB_PATH"

      - name: Restore main Golden Witness Store (.axb)
        uses: actions/cache/restore@v4
        with:
          path: .axiom/golden.axb
          key: axiom-golden-main-

      - name: Run full test suite with Axiom Shadow Mode
        run: |
          ./gradlew \
            -I "$(axiom path shadow-init)" \
            -Daxiom.witness.dir=/tmp/pr-witness \
            :shared:testAndroidHostTest

      - name: Assert 0 Soundness Violations
        if: hashFiles('.axiom/golden.axb') != ''
        run: |
          axiom verify \
            --repo . \
            --golden .axiom/golden.axb \
            --actual-witness-dir /tmp/pr-witness \
            --target android
```

After `main` merges, refresh `.axiom/golden.axb` (or append a compact `.axd` commit delta) and upload it to your CI cache.

## Measuring a job: time and memory by step

Before changing a default (worker count, stopping daemons, one job or two lanes), measure the job you have. Three things make a job's own numbers hard to read: its steps outlive each other (the Gradle daemon that compiled still holds its heap while test workers start), the memory cgroup's high-water mark covers everything the job did, and a run that waits for one slow class hides when everything else was done.

`axiom phase` runs a step unchanged and records its wall time, the resident memory of the job's processes by kind, what is still held when it ends, and the cgroup's usage. `axiom phase report` prints the table; `--format markdown` is made for the job summary:

```yaml
- name: Capture witnesses
  run: |
    axiom phase --name capture -- ./gradlew \
      -I "$(axiom path shadow-init)" -I "$(axiom path export-init)" \
      -Daxiom.witness.dir=.axiom/witness -Daxiom.manifest=.axiom/classpaths.tsv \
      testDebugUnitTest axiomExportClasspath
- name: Snapshot, pack and replay
  run: |
    axiom phase --name snapshot -- axiom snapshot --repo . --witness-dir .axiom/witness --out .axiom/golden.axg
    axiom phase --name pack     -- axiom pack --golden .axiom/golden.axg --out .axiom/golden.axb
    axiom phase --name replay   -- axiom run --manifest .axiom/classpaths.tsv --golden .axiom/golden.axb \
      --tests ALL --metrics-out .axiom/replay.metrics
- name: Phase table
  if: always()
  run: axiom phase report --format markdown >> "$GITHUB_STEP_SUMMARY"
```

The action records its own steps the same way (`compile`, `select`, `run`, `snapshot`, `pack`, `verify`) into `phase-log` (default `.axiom/phases.tsv`) and writes the table to the job summary; steps you wrap yourself with the same `--log` appear in the same table.

What to read from it:

- **Which step holds the memory.** *Peak RSS* with its largest kinds says whether a peak is Gradle's (daemon, Kotlin daemon, test workers of a capture) or the replay's (`axiom worker`). *Held after* is what the next step starts with: a daemon that still holds several GiB after `compile` is what `run --stop-build-daemons` gives back to the test workers. The report names the step during which the cgroup's high-water mark was last raised.
- **Whether the heavy class is the critical path.** `axiom run` prints a timeline: `no failure | normal workers done at 41.2 s | heavy classes done at 312.3 s | …`. When the heavy classes finish long after the normal workers, the job waits for them alone. Two jobs (`--lane fast` and `--lane heavy`) then report the fast lane's result when the normal workers are done; they cost a second runner and a second checkout and compile. Compare `normalDoneMs` and `heavyDoneMs` of one `--lane all` run with the wall time of the two lanes on the same selection.
- **How early a failure is known.** The first failures are printed when they are final (`FAIL at 12.3 s`), and `firstFailureMs` is in `--metrics-out`.
- **What a capture costs over the test job you already run.** Measure both with the same tasks and the same cache state. The shadow init script already makes every `Test` task run again, so `--rerun-tasks` is not needed and makes Gradle recompile everything as well.

Compare like with like: same runner size, same Gradle build cache and daemon state, same test inventory, and the median of several runs. [`scripts/bench/phases.sh`](https://github.com/aglose/axiom/blob/main/scripts/bench/phases.sh) does all of the above on a generated project.

## Phase 2: PR Enforcement

Once Shadow Mode reports **0 soundness violations across 100+ real PRs**:

1. Run `axiom stage1 --repo . --golden .axiom/golden.axb --diff-file pr.diff` to determine the minimal set of Gradle compile tasks.
2. Compile only the impacted modules.
3. Run `axiom select --repo . --golden .axiom/golden.axb --target android --out selected.txt`.
4. Execute `axiom run --manifest classpaths.tsv --tests @selected.txt` (or pass `--tests` directly to Gradle if you prefer Gradle execution).

## Phase 3: Merge-Queue Proof Reuse (`axiom merge-check`)

When two PRs (`PR1` and `PR2`) both pass CI against `main`, traditional merge queues re-run the entire test suite on the combined merge commit.

Axiom's `MergeQueueVerifier` checks each PR's signed `.axp` proof attestation (its `baseCommit`, `changedAtoms`, and `passedTests`) against `main` drift and every sibling PR in the batch:

```bash
axiom merge-check \
  --golden .axiom/golden.axb \
  --attestations pr1.axp,pr2.axp \
  --main-drift "M:com/app/Shared#foo()V"
```

- **Disjoint PRs** (non-overlapping changed atoms and zero shared test witnesses) → **`0` tests re-run in the merge group**; existing PR proofs are reused deterministically.
- **Conflicting PRs** (overlapping atoms or shared witness intersection with `main` drift) → **only the exact intersection tests** are scheduled in the merge group.
