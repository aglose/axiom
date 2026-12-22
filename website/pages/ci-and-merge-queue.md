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

Supported modes include `install`, `pr`, `shadow`, `select`, `update-golden`, `promote`, `apksim-promote` and `merge-check`.

## Automatic promotion after merges

Add this workflow to the application repository as `.github/workflows/axiom-main.yml`. Replace the task names and APKSim capture path with your project's, and remove any suite you don't run. The trigger covers every push to the default branch, including squash merges and direct pushes. Change `main` if your default branch has another name.

```yaml
name: Refresh test baselines
on:
  push:
    branches: [main]
permissions:
  contents: read
jobs:
  refresh:
    uses: aglose/axiom/.github/workflows/promote.yml@main
    with:
      suites: |
        [
          {"name":"host","mode":"promote","target":"android",
           "compile":":app:compileDebugUnitTestKotlin","tests":":app:testDebugUnitTest"},
          {"name":"device","mode":"apksim-promote","target":"android","variant":"debug",
           "compile":":app:assembleDebug :app:assembleDebugAndroidTest",
           "capture":"./ci/capture-apksim"}
        ]
```

Each suite runs in a separate job on Ubuntu with Java 21. If you need custom runner setup, call `aglose/axiom@main` directly with the corresponding mode after checkout with `fetch-depth: 2` or deeper. Promotion requires Axiom v0.10.0 or newer and Python 3. The push trigger in Axiom's own workflow uses the same JSON from the optional `AXIOM_PROMOTION_SUITES` repository variable.

The action discovers the inventory automatically. No inventory script is required.

- **JVM discovery** uses the first full capture's recorded IDs and checks the execution count against fresh Gradle XML. On later pushes, a Gradle test dry run lists tests without executing test bodies. Newly selected tests can be added incrementally. If the listing disagrees with the combined recorded and selected IDs, the action runs a full capture. Removed tests, JUnit display names, disabled tests and dynamic tests can cause this fallback. Use `test-tasks` covering the entire suite, including all applicable flavors.
- **APKSim discovery** looks for `apksim` on PATH or at `$APKSIM/apksim` and a single matching app and test APK pair in Gradle output metadata under `build/outputs/apk`. It lists the variant with `-e log true`. A failed or incomplete listing stops publication. When the launcher or a unique APK pair is unavailable, the action requests a full capture and gets the inventory from its XML. If your capture script installs APKSim privately, this happens on every push. To keep promotion incremental, make the launcher available before discovery.
- **Optional override** for custom runners or filtered suites: set `inventory` in the suite JSON or `inventory-command` on the action. The executable runs in the Gradle root after compilation. Print the entire current runnable suite to stdout, one exact recorded ID per line. Send logs to stderr. A partial list can retire tests.
- **APKSim** calls `apksim-capture` only when tests need to run. Use the APKs from the compile step. When `AXIOM_FULL_CAPTURE=true`, run the full inventory. Otherwise pass the contents of `$AXIOM_FILTER` as a single `-e class` argument. Write a version 1 recording with `--record-deps "$AXIOM_FRESH_DEPS"` and JUnit XML shards under `$AXIOM_XML`. Exit nonzero on failure. The script owns APKSim setup and execution. An optional `required` file lists mandatory smoke tests.
- **Cache** uses separate immutable keys per runner OS, mode, suite name and commit SHA. Change the name when changing instrumentation, variant or suite scope. A missing first-parent cache (including eviction or overlapping jobs) starts a full capture. When discovery allows reuse, the action runs impacted tests against the merged checkout, validates the results, then saves the new bundle. A failed run leaves the parent cache intact. Outputs are `baseline-dir`, `baseline-key` and `full-capture`.

Restore the exact base commit for a PR before running `mode: pr`. For example, for the host suite above, use these steps after checkout and toolchain setup.

```yaml
- uses: actions/cache/restore@v4
  id: host
  with:
    path: .axiom/promote-host
    key: axiom-v1-${{ runner.os }}-promote-host-${{ github.event.pull_request.base.sha }}
- if: steps.host.outputs.cache-hit == 'true'
  uses: aglose/axiom@main
  with:
    mode: pr
    target: android
    golden: .axiom/promote-host/golden.axb
    compile-tasks: :app:compileDebugUnitTestKotlin
- if: steps.host.outputs.cache-hit != 'true'
  run: ./gradlew :app:testDebugUnitTest
```

For APKSim use `.axiom/apksim-promote-device` and the corresponding `axiom-v1-${{ runner.os }}-apksim-promote-device-${{ github.event.pull_request.base.sha }}` key. Pass the restored `golden.axb`, `deps.json`, `baseline.json` and `revision` to [APKSim selection](cli-reference.md#apksim-baseline-selection-and-verification). Run the full suite if the bundle is unavailable.

## Keep Gradle's configuration cache between jobs

On a large project most of a pull request job can be Gradle's: configuring the build and compiling. A job that starts with a stored [configuration cache](https://docs.gradle.org/current/userguide/configuration_cache.html) skips the configuring. On [Element X Android](benchmarks.md#5-nightly-capture-and-pull-requests-on-a-large-app-element-x-android) the compile and export step of a small pull request took 31 to 32 s with it and 57 to 59 s without (three runs each, a fresh clone every time, with Gradle's user home and build cache in place).

Gradle uses the stored entry only if all of this holds. Otherwise it configures the build as usual and says why in the first lines of its output:

- **The build output of included builds is restored too.** This is easy to miss. A fresh checkout has no compiled build logic, and without it Gradle rejects the entry (`an input to task ':plugins:compilePluginsBlocks' has changed` in our test). Cache `build` and `.gradle` of `buildSrc` or of your included build, `build-logic` below.
- **The encryption key is the same.** Gradle encrypts the entry because it can hold secrets. Create a key once with `openssl rand -base64 16`, store it as a repository secret and pass it as `GRADLE_ENCRYPTION_KEY`. Pull requests from forks do not get secrets, so they configure as usual.
- **The invocation is the same:** the same tasks, init scripts and `-Daxiom.*` paths, in a checkout at the same path. The action's defaults are fixed paths.
- **The Gradle user home is restored,** for example by `gradle/actions/setup-gradle`.
- **The build scripts and the other inputs of the configuration did not change.**

On a pull request, restore the entry before `mode: pr`:

```yaml
- uses: actions/cache/restore@v4
  with:
    path: |
      .gradle/configuration-cache
      build-logic/build
      build-logic/.gradle
    key: gradle-cc-${{ runner.os }}-${{ github.sha }}
    restore-keys: gradle-cc-${{ runner.os }}-
- uses: aglose/axiom@main
  env:
    GRADLE_ENCRYPTION_KEY: ${{ secrets.GRADLE_ENCRYPTION_KEY }}
  with:
    mode: pr
    target: android
    golden: .axiom/promote-host/golden.axb
    compile-tasks: :app:compileDebugUnitTestKotlin
    gradle-args: --configuration-cache
```

Save it on `main`, whose caches every pull request can read. There, run the Gradle command that the pull request job prints after `[axiom-action]`, with the same `GRADLE_ENCRYPTION_KEY`, then use `actions/cache/save@v4` with the same `path` and `key`. An entry stored by another command, such as the capture, does not help. We measured the Gradle part between two clones on one machine; these workflow steps themselves have not been run.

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

After a merge, [promote the instrumented results](cli-reference.md#incremental-baseline-promotion) for the exact merged revision with `axiom promote` or `axiom apksim-promote`. Publish the resulting bundle to your CI cache. If you only have a pass list, keep the previous baseline until you can collect fresh dependencies.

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
    axiom phase --name snapshot -- axiom snapshot --repo . --witness-dir .axiom/witness --manifest .axiom/classpaths.tsv --out .axiom/golden.axg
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
