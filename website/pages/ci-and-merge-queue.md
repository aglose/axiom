---
title: CI & Merge Queue
---

# CI & Merge Queue

Start with shadow verification alongside your existing tests. Enable PR selection only for suites whose inventory and outcomes you can check independently. Merge queue checks are optional.

## Repository rename

[GitHub redirects Git remotes and web links but not Action calls](https://docs.github.com/en/repositories/creating-and-managing-repositories/renaming-a-repository). Update both kinds of `uses:` entries in your workflows.

- For the composite Action, use `aglose/axiomatic@<tag>`.
- For baseline promotion, use `aglose/axiomatic/.github/workflows/promote.yml@<tag>`.

Choose the same release published under the new name for both. Older tags can still call the old repository internally, including the v0.13.0 promotion workflow. Until you can upgrade, run the full suite if your pinned workflow cannot resolve its dependencies. The local `axiom` command and `.axiom/` data directory still work.

## Compatibility and rollout

| Area | Exercised scope | Limit |
| --- | --- | --- |
| Gradle and JDK | CI uses Gradle 8.14.2, Temurin 21 on Ubuntu 24.04. The local promotion fixture also runs on JDK 17 on Apple silicon. | Verify your wrapper, JVM flags and plugin versions before filtering. |
| JVM engines | JUnit 4.13.2, JUnitParams 1.1.1, Jupiter 5.11.3 and Vintage 5.11.3 runner fixtures | Compare invocation IDs, exclusions, lifecycle hooks and outcomes for your own engines. Run custom engines unfiltered until validated. |
| TestNG, Spock, Kotest | Selective and full Gradle builds with TestNG 7.10.2, Spock 2.3 and Kotest 5.9.1 failed in the same tests | Selection is by class. It needs `--manifest`, and a filter file made with `--gradle-filter-out`. |
| Unsupported engines | Failing Gradle builds with jqwik, JUnit Platform `@Suite` classes, and TestNG classes that depend on each other | The exporter leaves these tasks out with a warning, and the filter script runs them in full. Run them in Gradle for every change. |
| Native CLI | Linux x86-64 and macOS arm64 release builds | The composite installer supports these runner architectures. |
| Android | JVM host tests and APKSim promotion protocol fixtures | The CI fixture stubs device listing and capture. It cannot verify an actual device or your APK pair. |

**Use one release everywhere.** The reusable workflow, the action and the CLI of a release share the format of the cached baseline, so move every `aglose/axiomatic` reference to the same tag. Leave the `version` input out, or set it to that tag. The action replaces a `version` of an earlier minor release by its own and warns. After an upgrade the first promotion records a new baseline. Until then pull requests run the full suite.

**Upgrading to v0.13.0.** Move all workflow and action references together. Remove a pinned older `version`. Axiomatic refuses older captures, text and packed baselines and deltas because they lack the new input evidence. Record the full suite again with the current shadow and export scripts. Repacking an older recording cannot add that evidence. Use a current manifest for every selection.

- The action uses the `axiom-v3` cache prefix. Change any custom cache key and discard old signed results. Keep the full test task list in the workflow so the first PR can run before promotion.
- Restart shadow verification after the new baseline exists. Until then, running everything cannot tell you which tests a selection would miss.

**Upgrading from v0.11.0 or older.**

- Set `test-tasks` in `pr` and `merge-check` jobs. It is the suite that runs when there is no usable baseline.
- `merge-check` needs `trusted-batch` or `signer-workflow`, with `main-commit` and `suite`, and it now runs tests. `main-drift` is ignored: such a job runs the full suite until you [change it](#phase-3-merge-queue-checks-axiomatic-merge-check). `axiomatic attest` needs `--base-commit`, `--head-commit`, `--repo-id` and `--suite`.
- A workflow that still calls `promote.yml` of v0.11.0 or older keeps running v0.11.0, with a warning. Its baselines do not work with newer pull request jobs.
- The export script now takes [every enabled test task](cli-reference.md#axiom-exportinitgradlekts), not only those with well-known names. If you run it yourself, use `-Daxiom.export.tasks` to choose the suite.

## Turnkey GitHub Action (`aglose/axiomatic`)

Skip boilerplate setup with Axiomatic's composite GitHub Action ([`action.yml`](https://github.com/aglose/axiomatic/blob/main/action.yml)):

```yaml
- name: Install Axiomatic
  id: axiom
  uses: aglose/axiomatic@v@VERSION@
  with:
    mode: install

- name: Run unit tests in Shadow Mode
  run: |
    ./gradlew -I "${{ steps.axiom.outputs.shadow-init }}" \
      -Daxiom.witness.dir=.axiom/witness \
      :shared:testAndroidHostTest

- name: Compare recorded failures with the selection
  if: success() || failure()
  uses: aglose/axiomatic@v@VERSION@
  with:
    mode: shadow
    golden: .axiom/golden.axb
    witness-dir: .axiom/witness
    target: android
```

Supported modes include `install`, `restore-baseline`, `pr`, `record-push`, `shadow`, `select`, `update-golden`, `promote`, `apksim-promote` and `merge-check`.

## Optional headless APKSim checks

Use this extra job to run full Android instrumentation suites on pull requests. Leave the existing device checks and baseline promotion in place. The job is off until you set the repository variable `AXIOM_APKSIM_CHECK` to `true`. Remove the variable to turn it off. The runner neither filters by Axiom selection nor records dependencies for `apksim-promote`.

Copy [`scripts/android/`](https://github.com/aglose/axiomatic/tree/main/scripts/android) and [`scripts/promotion-inventory.py`](https://github.com/aglose/axiomatic/blob/main/scripts/promotion-inventory.py) from the same reviewed Axiom commit into your app, preserving their paths. These scripts are separate from the release bundle. Use Python 3.9+, your Android toolchain and a pinned APKSim build containing `apksim` and `scripts/instrument.py`. In the examples, `./ci/setup-apksim` stands for your existing setup step that installs that build into the directory supplied as its argument.

### One machine

Save this plan as `ci/apksim/app.json`. Adapt the Gradle tasks and APK paths to the app. Use the tasks that actually package the files. The optional `class_shards` setting keeps methods of a class together and runs up to two groups on this machine.

```json
{
  "app": {
    "app": [":app:packageDebug", "app/build/outputs/apk/debug/app-debug.apk"],
    "test": [":app:packageDebugAndroidTest", "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"],
    "class_shards": 2
  }
}
```

Add this job under `jobs` in the app's pull request workflow. The single matrix entry uses one runner. For serial execution, omit `class_shards` and set `slots` to `1`. To keep APKSim's existing fixed shards, use `"shards": 2` in place of `"class_shards": 2`. Never set both.

```yaml
apksim:
  if: vars.AXIOM_APKSIM_CHECK == 'true'
  runs-on: macos-15
  timeout-minutes: 30
  permissions:
    contents: read
  strategy:
    fail-fast: false
    matrix:
      include:
        - { plan: app, slots: 2 }
  steps:
    - uses: actions/checkout@v4
    - uses: actions/setup-java@v4
      with: { distribution: temurin, java-version: '21' }
    - run: ./ci/setup-apksim "$RUNNER_TEMP/apksim"
    - name: Run and verify the full APKSim plan
      env:
        PLAN: ${{ matrix.plan }}
        SLOTS: ${{ matrix.slots }}
      run: |
        python3 scripts/android/pipeline.py "ci/apksim/$PLAN.json" \
          --apksim "$RUNNER_TEMP/apksim" --jobs "$SLOTS" \
          --out "$RUNNER_TEMP/results-$PLAN-$GITHUB_RUN_ATTEMPT" \
          --gradle-arg=--parallel --gradle-arg=--configuration-cache
```

### Existing CI shards

If jobs already own separate suites, give each job a plan containing just its full APK pairs. For example, keep the app plan above and add `ci/apksim/rates.json` for another module. Omit the `app` entry only for a self-instrumenting library.

```json
{
  "rates": {
    "app": [":rates:packageDebug", "rates/build/outputs/apk/debug/rates-debug.apk"],
    "test": [":rates:packageDebugAndroidTest", "rates/build/outputs/apk/androidTest/debug/rates-debug-androidTest.apk"]
  }
}
```

Replace the job's `strategy` with this matrix, or reuse the run step in your existing matrix with the same `plan` and `slots` fields.

```yaml
strategy:
  fail-fast: false
  matrix:
    include:
      - { plan: app, slots: 2 }
      - { plan: rates, slots: 1 }
```

List each suite exactly once and require every matrix job to succeed. The runner checks only the inventory of its own plan. `--jobs` limits local APKSim processes per machine. It must cover the largest shard count in that plan. Gradle workers use additional CPU and memory. If your matrix splits **one APK by test ID**, keep its existing partition and reconciliation steps. Running the same plan in each job would repeat the entire APK. To try class sharding for that APK, run the one-machine job alongside the matrix.

**Rollout.** Compare the exact passed and skipped IDs with the reference job before relying on the new check. For mandatory tests, add `"required_ids": "ci/app-tests.txt"` to the suite, with one reviewed `package.Class#method` per line. A new skip of a required test fails the job. Keep the command's exit status and collect `summary.json` and `reports/*/junit.xml` from that attempt only. For repeated edits on a trusted machine, [use a private loop directory](https://github.com/aglose/axiomatic/blob/main/docs/android-pipeline.md#repeat-a-check-after-each-edit) instead of `--out`.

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
    uses: aglose/axiomatic/.github/workflows/promote.yml@v@VERSION@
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

The reusable workflow of a release calls the action and the CLI of that same release by tag. If you need commit SHAs only, call the action directly by SHA instead of the reusable workflow.

Each suite runs in a separate job on Ubuntu with Java 21. If you need custom runner setup, call `aglose/axiomatic@v@VERSION@` directly with the corresponding mode after checkout with `fetch-depth: 2` or deeper. Promotion requires Axiom v0.10.0 or newer and Python 3. The push trigger in Axiomatic's own workflow uses the same JSON from the optional `AXIOM_PROMOTION_SUITES` repository variable.

The action discovers the inventory automatically. No inventory script is required.

- **JVM discovery** uses the first full capture's recorded IDs and checks the execution count against fresh Gradle XML. On later pushes, a Gradle test dry run lists tests without executing test bodies. An identical tree with matching test outputs, manifest, capture settings and agent, a verified parent bundle and zero selected tests can reuse its inventory and packed store. Custom inventory commands always run. Newly selected tests can be added incrementally. If the listing disagrees with the combined recorded and selected IDs, the action runs a full capture. Removed tests, JUnit display names, disabled tests and dynamic tests can cause this fallback. Use `test-tasks` covering the entire suite, including all applicable flavors.
- **APKSim discovery** looks for `apksim` on PATH or at `$APKSIM/apksim` and a single matching app and test APK pair in Gradle output metadata under `build/outputs/apk`. It lists the variant with `-e log true`. A failed or incomplete listing stops publication. When the launcher or a unique APK pair is unavailable, the action requests a full capture and gets the inventory from its XML. If your capture script installs APKSim privately, this happens on every push. To keep promotion incremental, make the launcher available before discovery.
- **Optional override** for custom runners or filtered suites: set `inventory` in the suite JSON or `inventory-command` on the action. The executable runs in the Gradle root after compilation. Print the entire current runnable suite to stdout, one exact recorded ID per line. Send logs to stderr. A partial list can retire tests.
- **APKSim** calls `apksim-capture` only when tests need to run. Use the APKs from the compile step. When `AXIOM_FULL_CAPTURE=true`, run the full inventory. Otherwise pass the contents of `$AXIOM_FILTER` as a single `-e class` argument. Write a version 1 recording with `--record-deps "$AXIOM_FRESH_DEPS"` and JUnit XML shards under `$AXIOM_XML`. Exit nonzero on failure. The script owns APKSim setup and execution. An optional `required` file lists mandatory smoke tests.
- **Cache** uses separate immutable keys per runner OS, mode, suite name and commit SHA. Change the name when changing instrumentation, variant or suite scope. A missing first-parent cache (including eviction or overlapping jobs) starts a full capture. When discovery allows reuse, the action runs impacted tests against the merged checkout, validates the results, then saves the new bundle. A failed run leaves the parent cache intact. Outputs are `baseline-dir`, `baseline-key` and `full-capture`.

Restore the baseline of the exact base commit before running `mode: pr`. `mode: restore-baseline` knows the cache key, so it stays right when the key changes in a new release. For the host suite above, use these steps after checkout and toolchain setup.

```yaml
- uses: aglose/axiomatic@v@VERSION@
  with:
    mode: restore-baseline
    baseline-name: host
    baseline-revision: ${{ github.event.pull_request.base.sha }}
- uses: aglose/axiomatic@v@VERSION@
  with:
    mode: pr
    target: android
    golden: .axiom/promote-host/golden.axb
    baseline-revision: ${{ github.event.pull_request.base.sha }}
    full-suite: ${{ vars.AXIOM_FULL_SUITE == 'true' }}
    test-tasks: :app:testDebugUnitTest
    compile-tasks: :app:compileDebugUnitTestKotlin
```

Without a baseline, `mode: pr` runs `test-tasks` in full. With a baseline it exports `test-tasks`, or the test tasks that the baseline was recorded from if the input is not set. A full run without `test-tasks` uses the tasks named `test`, `jvmTest`, `testAndroidHostTest` or `*DebugUnitTest` and says so. The outputs of `restore-baseline` are `baseline-hit`, `baseline-dir` and `baseline-key`.

For APKSim set `baseline-mode: apksim-promote` and `baseline-name: device`, which restores `.axiom/apksim-promote-device`. Pass the restored `golden.axb`, `deps.json`, `baseline.json` and `revision` to [APKSim selection](cli-reference.md#apksim-baseline-selection-and-verification). Run the full suite if the bundle is unavailable.

### Later pushes of a pull request (experimental)

Every push of a pull request runs all tests that the whole pull request affects, also those that passed on the push before and that the new push does not touch. To leave those out, set `reuse-pushes: true` in the `pr` job and add a second job with the same inputs and `mode: record-push`. It runs after the `pr` job and nobody has to wait for it.

```yaml
record:
  needs: tests                # the job with mode: pr
  if: ${{ !cancelled() }}     # also after failing tests
  runs-on: ubuntu-24.04
  steps:
    # Checkout, toolchain and mode: restore-baseline as in the tests job
    - uses: aglose/axiomatic@v@VERSION@
      with:
        mode: record-push
        baseline-name: host
        target: android
        golden: .axiom/promote-host/golden.axb
        baseline-revision: ${{ github.event.pull_request.base.sha }}
        test-tasks: :app:testDebugUnitTest
        compile-tasks: :app:compileDebugUnitTestKotlin
```

- **What it does.** It runs the selected tests once more in Gradle with the recording agent and keeps the result in the cache of the pull request. The next `pr` job selects against `main` and against that recording, and runs the smaller selection.
- **What stays selected.** A test that failed or has no result in the recorded run, until it passes there. Tests that always run keep running.
- **What it costs.** A second compile and a recorded run per push, which takes longer than the tests themselves. It pays off only if the tests of a push take minutes.
- **If it is late or fails,** the next push uses an older recording or the baseline of `main`. Do not make this job a required check.
- **Who can read it.** GitHub gives the cache of a `pull_request` run to that pull request only. `axiomatic promote` refuses such a recording as the base of a baseline for `main`.
- **Limits.** The recorded run is separate from the `pr` job. A flaky test that failed there and passed while recorded does not run again until something it uses changes. With scoped preparation the `pr` job compares with `main` only.

### Rollback and recovery

Wire the repository variable `AXIOM_FULL_SUITE` to the `full-suite` input on PRs and merge checks. The reusable promotion workflow reads it automatically. To suspend selection, set it to `true` and re-run the affected jobs. For a PR or merge group, provide the complete unfiltered `test-tasks`. The emergency path runs these tasks directly under Gradle with your `gradle-args`, but without the build cache and without arguments that leave tests out (`--tests`, `-x`). A compile failure, rejected build stamp or failing selected test still fails the job.

On a missing, stale or corrupt parent the action quarantines the restored bundle for this job and switches to the full suite or a fresh capture. It retains a seven-day diagnostic artifact with the revision, reason and store digest if available. Checksums detect damage. They do not establish trust in an artifact producer. Use protected default-branch writers and exact SHA restores only. Shadow mismatches still fail verification.

The reusable workflow puts forced captures in a separate recovery namespace. Check the full result against the independent nightly job. To retire a bad immutable key, increment the suite name in **both** producer and consumers, seed a cold capture on the next protected push and verify the inventory before re-enabling selection. Jobs finishing out of order write separate SHA keys. Never save a replacement on failure.

If a pull request merged with a failing test that Axiomatic had skipped, follow the [triage steps](https://github.com/aglose/axiomatic/blob/main/CONTRIBUTING.md#a-failing-test-was-skipped).

## Keep Gradle's configuration cache between jobs

On a large project most of a pull request job can be Gradle's: configuring the build and compiling. A job that starts with a stored [configuration cache](https://docs.gradle.org/current/userguide/configuration_cache.html) skips the configuring. On [Element X Android](benchmarks.md#5-nightly-capture-and-pull-requests-on-a-large-app-element-x-android) the compile and export step of a small pull request took 31 to 32 s with it and 57 to 59 s without (three runs each, a fresh clone every time, with Gradle's user home and build cache in place).

Gradle uses the stored entry only if all of this holds. Otherwise it configures the build as usual and says why in the first lines of its output:

- **The build output of included builds is restored too.** This is easy to miss. A fresh checkout has no compiled build logic, and without it Gradle rejects the entry (`an input to task ':plugins:compilePluginsBlocks' has changed` in our test). Cache `build` and `.gradle` of `buildSrc` or of your included build, `build-logic` below.
- **The encryption key is the same.** Gradle encrypts the entry because it can hold secrets. Create a key once with `openssl rand -base64 16`, store it as a repository secret and pass it as `GRADLE_ENCRYPTION_KEY`. Pull requests from forks do not get secrets, so they configure as usual.
- **The invocation is the same:** the same tasks, init scripts and `-Daxiom.*` paths, in a checkout at the same path. The action's defaults are fixed paths.
- **The Gradle user home is restored** at the same absolute path, including compiled init scripts in the versioned `kotlin-dsl` and `groovy-dsl` caches. A restored entry alone can fail to load the build status collector.
- **The build scripts and the other inputs of the configuration did not change.**

For a trusted change, restore the entry before `mode: pr`. Keep both the key and the cache away from untrusted build logic. Skip this optimization in untrusted jobs and on a cache miss.

```yaml
- uses: actions/cache/restore@v4
  with:
    path: |
      .gradle/configuration-cache
      ~/.gradle/caches/8.14.2/kotlin-dsl
      ~/.gradle/caches/8.14.2/groovy-dsl
      ~/.gradle/caches/jars-9
      build-logic/build
      build-logic/.gradle
    key: gradle-cc-${{ runner.os }}-${{ github.sha }}
    restore-keys: gradle-cc-${{ runner.os }}-
- uses: aglose/axiomatic@v@VERSION@
  env:
    GRADLE_ENCRYPTION_KEY: ${{ secrets.GRADLE_ENCRYPTION_KEY }}
  with:
    mode: pr
    target: android
    golden: .axiom/promote-host/golden.axb
    baseline-revision: ${{ github.event.pull_request.base.sha }}
    full-suite: ${{ vars.AXIOM_FULL_SUITE == 'true' }}
    test-tasks: :app:testDebugUnitTest
    compile-tasks: :app:compileDebugUnitTestKotlin
    gradle-args: --configuration-cache
```

Save it on `main`, whose caches every pull request can read. There, run the Gradle command that the pull request job prints after `[axiom-action]`, with the same `GRADLE_ENCRYPTION_KEY`, then use `actions/cache/save@v4` with the same `path` and `key`. An entry stored by another command, such as the capture, does not help. The [two-worker exercise](https://github.com/aglose/axiomatic/blob/main/.github/workflows/gradle-reuse.yml) stores a fresh configuration, restores it on another hosted worker at the same absolute workspace and Gradle home paths, requires a reported cache hit and changes build logic to require a miss. The job summaries include transfer times. Its key is public and only suitable for the generated fixture. Use a private encryption key for actual builds.

## Phase 1. Shadow verification (`axiomatic verify`)

Keep the unfiltered Gradle job required. Compare its task list, test IDs and outcomes with the recorded tests. Without a baseline that this version can read, the action's `mode: shadow` checks nothing: it warns, succeeds and sets the output `verified` to `false`, so that a later step can record one. Seed a fresh baseline from an independent unfiltered run before enabling the check.

With the exact base store restored, run the following after installing Axiomatic. Replace the example test task with your full suite. Save the Gradle exit status so verification can run on failing tests without masking the failure.

```bash
set -eu
test -s .axiom/golden.axb
out="$(mktemp -d)"
gradle_status=0
./gradlew --continue \
  -Daxiom.home="$(axiomatic path home)" \
  -I "$(axiomatic path shadow-init)" \
  -I "$(axiomatic path export-init)" \
  -Daxiom.manifest="$out/classpaths.tsv" \
  -Daxiom.witness.dir="$out/witness" \
  :shared:testAndroidHostTest axiomExportClasspath || gradle_status=$?

axiomatic verify --repo . --golden .axiom/golden.axb \
  --manifest "$out/classpaths.tsv" --actual-witness-dir "$out/witness" --target android
exit "$gradle_status"
```

Verification reports a recorded unselected failure with exit code 2. Missing expected results can produce exit code 1. Tests absent from both inventories may go undetected.

### Decide with a scorecard

One green comparison proves little. [`scripts/shadow-scorecard.py`](https://github.com/aglose/axiomatic/blob/main/scripts/shadow-scorecard.py) adds up the shadow runs of many pull requests and prints per suite: new failures, missed failures, missing results, fallbacks, tests that passed on a retry, and the median and p95 time. It says whether the suite is ready to skip tests: 100 pull requests compared, no missed failure without an explanation, no missing result, **at least one real failure**, and a lower median time without a worse p95.

Keep two files of every shadow run as an artifact named `axiom-shadow-<suite>-<PR number>`:

- `verify.json`, from the action's `verify-report` output or `axiomatic verify --report-out`.
- `phases.tsv`, to compare times. Wrap the required, unfiltered run in `axiomatic phase --name full --log .axiom/phases.tsv -- ./gradlew test`, and run `mode: pr` with the same `phase-log` in the same job, without letting it decide anything. Whichever runs second finds the classes compiled, so run `clean` in between. The shadow capture itself is slower than both and is not counted.

```yaml
- uses: actions/upload-artifact@v4
  if: always()
  with:
    name: axiom-shadow-unit-${{ github.event.number }}
    path: |
      .axiom/verify.json
      .axiom/phases.tsv
    include-hidden-files: true
```

`gh run download` puts each artifact into a folder with its name:

```bash
for run in $(gh run list --workflow shadow.yml --limit 200 --json databaseId --jq '.[].databaseId'); do
  gh run download "$run" --pattern 'axiom-shadow-*' --dir "shadow/$run"
done
python3 scripts/shadow-scorecard.py shadow
```

The script exits 0 only if every suite is ready. List a missed failure that you have looked into in a file with `suite<TAB>test<TAB>reason` lines and pass it as `--explained`. The scorecard cannot see whether your pull requests were consecutive, whether you tried a deliberate failure, or whether your full-run switch works. Check those yourself.

After a merge, [promote the instrumented results](cli-reference.md#incremental-baseline-promotion) for the exact merged revision with `axiomatic promote` or `axiomatic apksim-promote`. Publish the resulting bundle to your CI cache. If you only have a pass list, keep the previous baseline until you can collect fresh dependencies.

## Measuring a job: time and memory by step

Before changing a default (worker count, stopping daemons, one job or two lanes), measure the job you have. Three things make a job's own numbers hard to read: its steps outlive each other (the Gradle daemon that compiled still holds its heap while test workers start), the memory cgroup's high-water mark covers everything the job did, and a run that waits for one slow class hides when everything else was done.

`axiomatic phase` runs a step unchanged and records its wall time, the resident memory of the job's processes by kind, what is still held when it ends, and the cgroup's usage. `axiomatic phase report` prints the table; `--format markdown` is made for the job summary:

```yaml
- name: Capture witnesses
  run: |
    axiomatic phase --name capture -- ./gradlew \
      -I "$(axiomatic path shadow-init)" -I "$(axiomatic path export-init)" \
      -Daxiom.witness.dir=.axiom/witness -Daxiom.manifest=.axiom/classpaths.tsv \
      -Daxiom.export.tasks=testDebugUnitTest testDebugUnitTest axiomExportClasspath
- name: Snapshot, pack and replay
  run: |
    axiomatic phase --name snapshot -- axiomatic snapshot --repo . --witness-dir .axiom/witness --manifest .axiom/classpaths.tsv --out .axiom/golden.axg
    axiomatic phase --name pack     -- axiomatic pack --golden .axiom/golden.axg --out .axiom/golden.axb
    axiomatic phase --name replay   -- axiomatic run --manifest .axiom/classpaths.tsv --golden .axiom/golden.axb \
      --tests ALL --metrics-out .axiom/replay.metrics
- name: Phase table
  if: always()
  run: axiomatic phase report --format markdown >> "$GITHUB_STEP_SUMMARY"
```

The action records its own steps the same way (`compile`, `select`, `run`, `snapshot`, `pack`, `verify`) into `phase-log` (default `.axiom/phases.tsv`) and writes the table to the job summary; steps you wrap yourself with the same `--log` appear in the same table.

What to read from it:

- **Which step holds the memory.** *Peak RSS* with its largest kinds says whether a peak is Gradle's (daemon, Kotlin daemon, test workers of a capture) or the replay's (`axiom worker`). *Held after* is what the next step starts with: a daemon that still holds several GiB after `compile` is what `run --stop-build-daemons` gives back to the test workers. The report names the step during which the cgroup's high-water mark was last raised.
- **Whether the heavy class is the critical path.** `axiomatic run` prints a timeline: `no failure | normal workers done at 41.2 s | heavy classes done at 312.3 s | …`. When the heavy classes finish long after the normal workers, the job waits for them alone. Two jobs (`--lane fast` and `--lane heavy`) then report the fast lane's result when the normal workers are done; they cost a second runner and a second checkout and compile. Compare `normalDoneMs` and `heavyDoneMs` of one `--lane all` run with the wall time of the two lanes on the same selection.
- **How early a failure is known.** The first failures are printed when they are final (`FAIL at 12.3 s`), and `firstFailureMs` is in `--metrics-out`.
- **What a capture costs over the test job you already run.** Measure both with the same tasks and the same cache state. The shadow init script already makes every `Test` task run again, so `--rerun-tasks` is not needed and makes Gradle recompile everything as well.

Compare like with like: same runner size, same Gradle build cache and daemon state, same test inventory, and the median of several runs. [`scripts/bench/phases.sh`](https://github.com/aglose/axiomatic/blob/main/scripts/bench/phases.sh) does all of the above on a generated project. [`capture-matrix.sh`](https://github.com/aglose/axiomatic/blob/main/scripts/bench/capture-matrix.sh) compares the recording modes: time, CPU, memory and how many tests each selects for the same edit.

## Phase 2. PR selection

Confirm that shadow runs included changes that caused failures. Investigate missed failures or missing tests before enabling selection. Keep a regular full run and switch back to it when the baseline or manifest is incomplete.

Use `mode: pr` to compile, export the classpath manifest, select tests and run them. With `scoped-prep: auto`, only a `baseline-name` in the trusted whitespace-separated `validated-suites` list can attempt scoped preparation. Require equivalent exported rows, runnable IDs and outcomes on clean and incremental builds first. Supply qualified test paths, a fresh `stage1-graph`, a local `baseline-manifest` and an exact `stage1-base`. Keep the manifest and its environment sidecar local. An incomplete plan or unverified reuse runs the full compile and export tasks. Use `scoped-prep: false` to disable reuse. Use `true` to try it explicitly in a validation job.

If a slow ArchUnit class holds up the result, run two jobs with the same steps, one with `lane: fast` and one with `lane: heavy`.

Without the action, the same four steps are:

```bash
mkdir -p .axiom
rm -f .axiom/build-status.txt .axiom/classpaths.tsv   # an old stamp must not vouch for this build
./gradlew \
  -I "$(axiomatic path build-status-init)" -Daxiom.buildStatus="$PWD/.axiom/build-status.txt" \
  -I "$(axiomatic path export-init)" -Daxiom.manifest="$PWD/.axiom/classpaths.tsv" \
  -Daxiom.export.tasks=:app:testDebugUnitTest,:core:test \
  :app:compileDebugUnitTestKotlin :core:compileTestKotlin axiomExportClasspath || exit $?
axiomatic select --repo . --golden .axiom/golden.axb --manifest .axiom/classpaths.tsv \
  --build-status .axiom/build-status.txt --out .axiom/selected.txt
axiomatic run --manifest .axiom/classpaths.tsv --tests @.axiom/selected.txt \
  --build-status .axiom/build-status.txt --stop-build-daemons
```

Stop if Gradle fails: old class files can make a changed module look unchanged. The build status script writes `outcome=success` or `outcome=failure` and the failed tasks when the build finishes, also when Gradle reuses its configuration cache. `select` and `run` refuse with exit code 3 if the stamp is missing or says that anything failed, a test task included. So write it from an invocation that only compiles.

### Split a selection over several machines

A large selection can run as a CI matrix. [`scripts/shard-tests.py`](https://github.com/aglose/axiomatic/blob/main/scripts/shard-tests.py) plans it from recorded times, runs one part, and checks at the end that every part is there. It is not in the release bundle, so copy it into your repository. The results are not signed: use it only in a workflow whose artifacts you trust, with a fresh result directory for each attempt.

**Plan**, in one job, after a successful compile and export as above:

```bash
set -euo pipefail
axiomatic select --repo . --manifest classpaths.tsv --build-status status \
  --golden golden.axb --out selected --durations-out history.tsv
common=(--plan plan.json --revision "$GITHUB_SHA" --run-id "$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT")
python3 shard-tests.py plan "${common[@]}" --selected selected --history history.tsv \
  --machines 4 --startup 3 --transfer 10 --retry 0.05 --straggler 0.2
```

It prints JSON with the shard numbers in `matrix`. It keeps the tests of a class together and uses fewer machines, or only one, if that is predicted to be faster. `--startup` and `--transfer` are seconds per job, `--retry` and `--straggler` are fractions of the test time. Set them from your own jobs.

**Run**, in each job of the matrix, on the same commit, with its own compile, manifest and build stamp. Define `common` again:

```bash
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
python3 shard-tests.py run "${common[@]}" --index "$INDEX" \
  --manifest classpaths.tsv --build-status status --results results
```

**Join**, in a required job with the plan, the selection and the results of all parts in one directory:

```bash
python3 shard-tests.py join "${common[@]}" --selected selected --results results --success complete.json
```

- Every selected test must run and pass. A skipped test, a missing or swapped part, or a part of another plan fails the job. Run suites that skip tests on purpose without sharding.
- Test ids and times are private CI data. Upload results only after a success.
- The results are no recording. They cannot refresh a baseline.
- Axiomatic's CI has a [plan, run and join exercise](https://github.com/aglose/axiomatic/blob/main/.github/workflows/gradle-reuse.yml) with two jobs. The time it saves on a real suite has not been measured.

<a id="phase-3-merge-queue-checks-axiom-merge-check"></a>

## Phase 3. Merge queue checks (`axiomatic merge-check`)

Each `.axp` is an **unsigned** record. On GitHub, [signed results](#signed-pull-request-results) let the action check where a record comes from. Otherwise a protected workflow must independently obtain the actual PRs, base and head revisions in the merge group, and verify that trusted jobs produced the records for those exact revisions, suite and store. Never accept a batch descriptor from PR code or artifacts. On GitHub Actions write it under `RUNNER_TEMP` outside the checkout.

In each PR job, record the affected tests and write the attestation (`axiomatic attest`, see the [CLI reference](cli-reference.md)). Then, in the protected job of the merge group:

```bash
axiomatic merge-batch --golden .axiom/golden.axb --main-commit "$MAIN_SHA" \
  --attestations pr1.axp,pr2.axp --heads "$PR1_HEAD,$PR2_HEAD" --base-stores older-base.axb \
  --repo-id "$GITHUB_REPOSITORY" --suite host --out "$RUNNER_TEMP/group.tsv"
axiomatic merge-check --golden .axiom/golden.axb --attestations pr1.axp,pr2.axp \
  --trusted-batch "$RUNNER_TEMP/group.tsv" --main-commit "$MAIN_SHA" \
  --repo-id "$GITHUB_REPOSITORY" --suite host
```

`merge-batch` compares the baselines and writes the batch file, so you never write it by hand. List **every** PR of the merge group, with its head commit from the merge queue in the same order: a PR that is left out is not checked, and a record of an older push is refused. `--base-stores` takes the exact baselines that `attest` read for PRs whose base is not the current main. It is not needed if they all used the baseline in `--golden`.

`merge-check` prints decisions and runs no test. A PR result counts only if nothing the test ran on that PR, new code included, was changed by another PR or on main.

The action's `mode: merge-check` takes the same inputs without leading dashes. Add `compile-tasks`, and it compiles the merge, selects on it, leaves out the tests that a PR has proven and runs the rest. This also catches constants and inline functions that the compiler copied from one PR into the code of another, which the recorded data alone cannot show. Without `compile-tasks` it only passes a group in which no test must run, and otherwise runs `test-tasks` in full. It also runs the full suite if evidence is missing or refused. Keep the trusted step separate from any step executing PR code.

### Signed pull request results

With `signer-workflow` set, `mode: merge-check` accepts a pull request's result only if GitHub confirms which workflow produced it, and for which commit. It uses [artifact attestations](https://docs.github.com/en/actions/concepts/security/artifact-attestations): the pull request run signs the `.axp` file with GitHub's own action, and the action checks it with `gh attestation verify` before anything reads the file. It then writes the batch itself, so `trusted-batch` is not needed. A missing, changed or unsigned file runs the full suite, and so does one that was signed for another commit, suite or repository or by another workflow. A service that cannot be reached counts as a failed check.

You need a public repository, or GitHub Enterprise Cloud for a private one, and a baseline from [automatic promotion](#automatic-promotion-after-merges). Runs of pull requests from forks cannot sign, so their results are not reused.

**The pull request side**, `.github/workflows/axiom-results.yml`. It runs on `push`, because a `pull_request` run is signed for a temporary merge commit and not for the head of the pull request. Signing is a job of its own, so that the code of the pull request never runs where a signature can be made.

```yaml
name: Signed test results
on:
  push:
    branches-ignore: [main, 'gh-readonly-queue/**']
permissions:
  contents: read
jobs:
  record:
    runs-on: ubuntu-24.04
    outputs:
      recorded: ${{ steps.baseline.outputs.baseline-hit }}
    steps:
      - uses: actions/checkout@v4
        with: {fetch-depth: 0, persist-credentials: false}
      - uses: actions/setup-java@v4
        with: {distribution: temurin, java-version: '21'}
      - id: base
        run: echo "sha=$(git merge-base origin/main HEAD)" >> "$GITHUB_OUTPUT"
      - id: baseline
        uses: aglose/axiomatic@v@VERSION@
        with:
          mode: restore-baseline
          baseline-name: host
          baseline-revision: ${{ steps.base.outputs.sha }}
      - name: Run and record the affected tests
        if: steps.baseline.outputs.baseline-hit == 'true'
        env:
          BASE: ${{ steps.base.outputs.sha }}
        run: |
          golden=.axiom/promote-host/golden.axb
          work=$RUNNER_TEMP/axiom
          mkdir -p "$work" "$RUNNER_TEMP/results"
          ./gradlew -I "$(axiomatic path build-status-init)" -I "$(axiomatic path export-init)" \
            -Daxiom.buildStatus="$work/status" -Daxiom.manifest="$work/classpaths.tsv" \
            -Daxiom.export.tasks=:app:testDebugUnitTest :app:compileDebugUnitTestKotlin axiomExportClasspath
          axiomatic select --repo . --target android --golden "$golden" --manifest "$work/classpaths.tsv" \
            --build-status "$work/status" --out "$work/selected.txt" --gradle-filter-out "$work/filter.tsv"
          ./gradlew -I "$(axiomatic path shadow-init)" -I "$(axiomatic path filter-init)" \
            -Daxiom.witness.dir="$work/witness" -Daxiom.selected.file="$work/filter.tsv" :app:testDebugUnitTest
          axiomatic attest --repo . --target android --golden "$golden" --manifest "$work/classpaths.tsv" \
            --witness-dir "$work/witness" --pr "$GITHUB_REF_NAME" --base-commit "$BASE" --head-commit "$GITHUB_SHA" \
            --repo-id "$GITHUB_REPOSITORY" --suite host --out "$RUNNER_TEMP/results/host.axp"
          # merge-check needs the same baseline again. The signed file holds its SHA-256.
          cp "$golden" "$RUNNER_TEMP/results/"
      - if: steps.baseline.outputs.baseline-hit == 'true'
        uses: actions/upload-artifact@v4
        with:
          name: axiom-host
          path: ${{ runner.temp }}/results
          overwrite: true
  sign:
    needs: record
    if: needs.record.outputs.recorded == 'true'
    runs-on: ubuntu-24.04
    permissions:
      id-token: write
      attestations: write
    steps:
      - uses: actions/download-artifact@v4
        with: {name: axiom-host, path: results}
      - uses: actions/attest-build-provenance@v4
        with: {subject-path: results/host.axp}
```

**The merge queue side.** Use the same runner type and Java version. The first step finds the pull requests of the group in GitHub's queue and downloads their results. A commit of the group that it cannot find there, as with the queue's rebase method, ends in the full suite.

```yaml
name: Merge queue tests
on: merge_group
permissions:
  contents: read
  actions: read
  attestations: read
  pull-requests: read
jobs:
  merge:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v4
        with: {fetch-depth: 0, persist-credentials: false}
      - uses: actions/setup-java@v4
        with: {distribution: temurin, java-version: '21'}
      - name: Find the results of the pull requests
        id: group
        env:
          GH_TOKEN: ${{ github.token }}
          GH_REPO: ${{ github.repository }}
        run: |
          main=$(git merge-base origin/main HEAD)
          gh api graphql -F owner="${GH_REPO%/*}" -F name="${GH_REPO#*/}" -f query='
            query($owner: String!, $name: String!) { repository(owner: $owner, name: $name) {
              mergeQueue(branch: "main") { entries(first: 100) { nodes {
                headCommit { oid } pullRequest { headRefOid } } } } } }' \
            --jq '.data.repository.mergeQueue.entries.nodes[] | [.headCommit.oid, .pullRequest.headRefOid] | @tsv' \
            > "$RUNNER_TEMP/queue.tsv" || true # what is missing here is refused by the last step
          files='' heads='' stores=''
          for commit in $(git rev-list --first-parent "$main..HEAD"); do
            head=$(awk -v commit="$commit" '$1 == commit { print $2 }' "$RUNNER_TEMP/queue.tsv")
            dir=$RUNNER_TEMP/results/$commit
            run=$(gh run list --workflow axiom-results.yml --event push --status success \
              --commit "${head:-unknown}" --limit 1 --json databaseId --jq '.[].databaseId') || run=''
            if [ -n "$run" ]; then gh run download "$run" --name axiom-host --dir "$dir" || true; fi
            files="$files $dir/host.axp" heads="$heads ${head:-unknown}" stores="$stores $dir/golden.axb"
          done
          {
            echo "main=$main"
            echo "files=$files"
            echo "heads=$heads"
            echo "stores=$stores"
          } >> "$GITHUB_OUTPUT"
      - uses: aglose/axiomatic@v@VERSION@
        with:
          mode: restore-baseline
          baseline-name: host
          baseline-revision: ${{ steps.group.outputs.main }}
      - uses: aglose/axiomatic@v@VERSION@
        with:
          mode: merge-check
          signer-workflow: ${{ github.repository }}/.github/workflows/axiom-results.yml
          attestations: ${{ steps.group.outputs.files }}
          heads: ${{ steps.group.outputs.heads }}
          base-stores: ${{ steps.group.outputs.stores }}
          main-commit: ${{ steps.group.outputs.main }}
          suite: host
          target: android
          golden: .axiom/promote-host/golden.axb
          full-suite: ${{ vars.AXIOM_FULL_SUITE == 'true' }}
          test-tasks: :app:testDebugUnitTest
          compile-tasks: :app:compileDebugUnitTestKotlin
```

`attestations`, `heads` and `base-stores` can be separated by spaces, commas or newlines. `heads` must name every pull request of the group and come from the queue, never from a downloaded file.

**What a signature does not prove.** It names the workflow file and the commit. It does not show that the pull request's own code behaved during that run, and somebody who can push a branch can also change the workflow on it. Require a review for `.github/workflows`. If you keep both jobs in a reusable workflow on `main`, set `signer-workflow` to that file followed by `@refs/heads/main`: a version from any other branch is then refused.

Axiomatic's own CI [signs and verifies a file with GitHub's service](https://github.com/aglose/axiomatic/blob/main/.github/workflows/gradle-reuse.yml) and checks that altered files and other commits are refused. The scripts of both examples were run on a small Gradle project with a stand-in for GitHub's queue, not yet in a live merge queue. Keep an unfiltered job required until you have seen yours reuse results and refuse them.
