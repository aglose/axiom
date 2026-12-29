# Start APKSim suites during the Android build

Use this experimental runner alongside the existing Android check. It starts a full headless suite as soon as Gradle finishes the tasks that own its APKs. A later build failure still fails the job.

See the [optional GitHub Actions recipes for one machine and existing CI shards](../website/pages/ci-and-merge-queue.md#optional-headless-apksim-checks). The default is one simulator slot with a fresh output directory. Class sharding and loop mode are independent choices.

## Run

Use Python 3.9 or newer, the Android project's Gradle wrapper, and a compatible, built APKSim installation containing `apksim` and `scripts/instrument.py`. Use the runner version that retains failures after successful isolated retries. The pipeline was exercised with Gradle 8.14.2 and 9.3.1 on macOS. Pin and verify the versions used in CI.

From the application build root, create a JSON plan listing every required suite. Each pair identifies the **producer task** by absolute Gradle path and its **output** by relative file path. Use the task that writes the APK. A lifecycle task such as `assembleDebug` often declares no APK outputs. Omit `app` only for a self-instrumenting library.

```json
{
  "rates": {
    "test": [":rates:packageDebugAndroidTest", "rates/build/outputs/apk/androidTest/debug/rates-debug-androidTest.apk"],
    "priority": 1
  },
  "shop": {
    "app": [":shop:packageDebug", "shop/build/outputs/apk/debug/shop-debug.apk"],
    "test": [":shop:packageDebugAndroidTest", "shop/build/outputs/apk/androidTest/debug/shop-debug-androidTest.apk"],
    "shards": 2
  }
}
```

Adapt the paths and producer names to the project's plugin version. Use unambiguous single APKs. For a task declaring an output directory, the APK must be the single output named in the adjacent AGP `output-metadata.json`. Split installation and tasks that declare neither the file nor its directory are unsupported.

```sh
python3 "$AXIOM_SOURCE/scripts/android/pipeline.py" suites.json \
  --apksim "$APKSIM_ROOT" --jobs 3 --out "$RUN_DIR/reports" \
  --apk-cache "$LOCAL_APK_STORE" \
  --gradle-arg=--parallel --gradle-arg=--build-cache --gradle-arg=--configuration-cache
```

Supply a **new** output directory outside the build outputs. Use an isolated checkout and a private cache per trust boundary. Omit `--apk-cache` to keep APKs inside that run. The default simulator state directory is under the output directory unless `APKSIM_HOME` is set. Treat logs, listings, APKs and JUnit XML as private. Set a CI job timeout appropriate for a full build and full test run.

- One Gradle invocation requests the plan's producer tasks. A task completion listener publishes its declared outputs for successful, up-to-date and cache-restored tasks. Each invocation uses an empty event directory, including when the configuration cache is reused. A skipped task cannot validate a leftover file.
- The runner snapshots each APK by SHA-256 and checks the bytes again at the end. An existing snapshot is verified before use. Gradle decides whether it can restore or reuse build outputs. A snapshot hit saves another copy. It never bypasses Gradle, test discovery or execution. Clean up old snapshots under the same retention policy as private build artifacts.
- `--jobs` caps the total APKSim slots. Each suite reserves one by default or the number of `shards` or `class_shards` it requests. With `--out`, each suite finishes discovery before testing. With `--loop`, a spare slot after scheduling ready suites can run discovery alongside an ordinary or fixed-shard suite. Class shards always need the listing first. This limit excludes Gradle workers. Reduce concurrency if the machine starts swapping.
- Higher integer `priority` runs first among ready suites that fit. With `--history /path/to/previous/summary.json`, ties favor failed suites and then longer suites, then sort by name. History never removes work. Capacity is reassigned after each suite. A single slow shard can still delay its suite.
- Every launch is headless with loopback networking only and standby disabled. A separate listing is checked against the complete APKSim results. Missing tests, duplicate results, empty or all-skipped runs, test failures, retained shared failures, nonzero process exits and missing producers fail the job. Other ready suites continue after a test failure.
- Gate on the runner's exit code. Read `summary.json` for build duration, each suite's readiness, start and completion times relative to launch, APK hashes and errors. `build.log` contains Gradle output. The `reports/<suite>/` directories contain `listing.txt`, `discovery.log`, `run.log` and `junit.xml` when produced. A failed build or interrupted invocation may leave partial results.

For a stronger guard, add `"required_ids": "ci/rates-tests.txt"` to a suite. This file is a reviewed minimum inventory with one `fully.qualified.Class#method` per line. Obtain it independently from the device or reference job. Empty and duplicate inventories are invalid. The run fails if even one required ID is absent or skipped. New test IDs remain included automatically. Review legitimate removals and renames alongside the code change.

**Coverage boundary.** The plan is the suite inventory. A suite never listed in it cannot be verified. APKSim listing and execution can share a discovery bug. Keep the original check authoritative until independent device results agree on test identities, exclusions, failures and isolation. Confirm behavior on the actual Android Gradle Plugin versions and tasks in the application. This experiment neither validates device parity nor changes the GitHub Action defaults.

## Repeat a check after each edit

For a large suite, set `class_shards` to run whole test classes in parallel. Each class keeps its setup, method order and shared state in one process. For example, save this as `suites.json` in an Android app with the standard debug outputs.

```json
{
  "app": {
    "app": [":app:packageDebug", "app/build/outputs/apk/debug/app-debug.apk"],
    "test": [":app:packageDebugAndroidTest", "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"],
    "class_shards": 6
  }
}
```

Run the same command once per edit from the app root. Here up to six processes run tests after discovery.

```sh
python3 "$AXIOM_SOURCE/scripts/android/pipeline.py" suites.json \
  --apksim "$APKSIM_ROOT" --jobs 6 --loop "$HOME/.cache/axiom/my-app" \
  --gradle-arg=--parallel --gradle-arg=--build-cache --gradle-arg=--configuration-cache
```

- Use a private loop directory per trusted workspace. It keeps verified APK snapshots, APKSim state (including translated classes and past test timings) and the last suite history for scheduling. Explicit `--apk-cache`, `APKSIM_HOME` and `--history` override these locations for the run. By default each invocation still runs Gradle, discovers the inventory and runs all tests. Only explicit APK replay skips Gradle. Delete old run directories and unused APKs between runs to reclaim space.
- `--loop` replaces `--out`. It creates a fresh `run-*` directory and writes a JSON summary to stdout, with progress on stderr. An agent should require a zero exit code and a fresh summary. Use `run_dir` to find the logs and `suites.<name>.failed_ids` for failed cases when XML is available. A build or discovery failure can leave no failed test IDs. Never reuse an earlier verdict.
- Choose either `class_shards` or APKSim’s `shards` per suite. Fixed shards can separate methods within one class. Class shards use the previous successful class durations when available and estimate new classes from their test counts. The longest predicted classes go first to the least loaded shard. A small suite with just one class runs in one process.
- Each named shard gets whole classes from the current listing. The remaining shard runs everything except those names, including nested suite children and classes missing from discovery. A second listing checks whether a custom runner ignores exclusions. Such classes stay in the remaining shard. A partial class or an oversized selector leads to a single unfiltered execution. A failed listing still fails the check.
- Find individual logs and `junit.xml.part` files under `reports/<suite>/part-*/`. The runner publishes the merged `reports/<suite>/junit.xml` only after all shards succeed and their combined results pass verification. On failure, inspect the parts and the JSON errors.
- A test that depends on another class can behave differently under parallel execution. Keep those suites in one process. Compare the exact pass and skip sets with the reference job, then use `required_ids` to guard cases that must execute. For small suites, starting more processes can cost time.

## Share main-branch outputs across local agents

For source edits, run the following command on a trusted main checkout first. Use the same command in each trusted agent checkout with a **different** `LOOP_DIR` and the same `SHARED`. Keep both directories outside the checkouts. Set `SHARED` to a private directory for this app. Each agent needs its own working directory and simulator state.

```sh
python3 "$AXIOM_SOURCE/scripts/android/pipeline.py" suites.json \
  --apksim "$APKSIM_ROOT" --loop "$LOOP_DIR" \
  --shared-build-cache "$SHARED/gradle" --apk-cache "$SHARED/apks" \
  --gradle-arg=--configuration-cache --gradle-arg=--offline
```

The offline flag assumes dependencies are already available. The shared build cache enables Gradle's local task output cache in the chosen directory for this invocation and disables the remote build cache. Gradle still checks declared inputs and runs changed or non-cacheable tasks, including packaging where necessary. Look for `FROM-CACHE` and `UP-TO-DATE` in `build.log`. Gradle's usual `--build-cache` can already reuse outputs in a shared Gradle user home. Use this option for an explicit location across workspaces. Keep untrusted builds out of both caches.

**If an editor, sync tool or agent preserves timestamps**, add `--fresh-inputs` on each source check. Gradle can otherwise reuse a stale file hash for an edit of the same length. This gives Gradle a new project cache under each run directory and disables file-system watching. It costs configuration-cache reuse and local task history, while retaining shared build-cache hits. Keep the run directory until Gradle exits. This cannot fix a producer with undeclared inputs.

### Retest an existing APK pair without Gradle

For simulator changes or a rerun of the exact main-branch binaries, set `MAIN_SUMMARY` to the trusted successful Gradle run's `summary.json`. The matching APK files must be in the same snapshot store. Use a summary created by this version of the pipeline.

```sh
python3 "$AXIOM_SOURCE/scripts/android/pipeline.py" suites.json \
  --apksim "$APKSIM_ROOT" --loop "$LOOP_DIR" \
  --apk-cache "$SHARED/apks" --replay-apks "$MAIN_SUMMARY"
```

Replay checks suite names, APK roles, producer paths and content hashes. It repeats discovery and test execution with the current required inventory. A missing or corrupt APK, changed binding or unsuccessful source run fails the check. A replay cannot seed another replay. Only use a trusted summary and store together. Matching hashes alone cannot authenticate the publisher.

**Replay ignores checkout edits.** Its summary has `build_mode: "replay"`, `build_exit: null` and `replay_of`. For a source change, require a successful process, `build_mode: "gradle"`, `build_exit: 0` and no errors. Never use replay as a PR source check.

## Reproduce the checks

From the Axiom source root, run the offline regression checks using an installed Gradle and a stand-in for APKSim. The scheduling check blocks its second producer until the first suite launches. It also checks configuration-cache reuse, a skipped producer, failed execution, APK integrity, priority and shard limits.

```sh
python3 scripts/android/test_pipeline.py -v
# Also exercise a real APK, a deliberate process-name regression, and its restoration.
AXIOM_TEST_APKSIM="$APKSIM_ROOT" python3 scripts/android/test_pipeline.py -v -k real_headless
```

For a real app, compare its current full plan and the proposed class shard plan from the app root. Keep the checkout unchanged. Use `--before /path/to/older/scripts/android/pipeline.py` to run the reference plan on a previous checkout. Both arms have the same slot ceiling, Gradle flags, APK cache and APKSim state. The harness warms up once, alternates order, and rejects failed runs, changed APK hashes or differences in which IDs passed or skipped. It samples the pipeline and its descendants every 100 ms. This excludes detached Gradle daemons and can count shared memory more than once.

```sh
python3 "$AXIOM_SOURCE/scripts/android/benchmark_loop.py" full.json suites.json \
  --apksim "$APKSIM_ROOT" --jobs 6 --out "$RUN_DIR/paired" \
  --gradle-arg=--parallel --gradle-arg=--configuration-cache --gradle-arg=--offline
```

The harness writes the IDs that passed the reference warm-up to `$RUN_DIR/paired/executed/<suite>.txt`. Review these against the authoritative test job. To catch a new skip on subsequent runs, save the reviewed file in the app repository and set `"required_ids": "ci/app-tests.txt"` in the suite. Keep this file independent of the candidate run. Regenerating it on every edit could hide a regression.

For the matched benchmark, use a built APKSim source tree containing the manifest and replaced-class fixture APKs. The test driver and nine tests are real. Two Gradle producers copy existing APKs, with a deliberate 3.5-second delay in the second producer. This measures overlap under controlled skew. It does not measure Android compilation or an application CI pipeline.

```sh
python3 scripts/android/benchmark.py --apksim "$APKSIM_ROOT" --out work/android-sample
```

The harness runs one warm-up and three measured pairs in alternating order. Both modes use one simulator slot, the same suite priority, a warm artifact store, and Gradle with offline mode, parallel execution, configuration caching and a single-use daemon. The baseline uses `--after-build` to defer all simulator work until the build exits. Wall time covers launch through final verification. First result means a completed suite. Peak memory sums sampled RSS for descendants of the Python orchestrator every 100 ms, excluding the orchestrator itself. Shared pages may count twice and detached processes or short peaks may be missed. Inspect `runs.json` and the per-run reports for variation.

## Full Compose app check on 26 December 2026

The previous pipeline took 141.1 s for a warm one-process run of APKSim’s Compose test app. With six class shards, the median of three runs was **56.0 s**, a 60% reduction. All 1,828 IDs matched the reference on every run, with the same 1,477 passes and 351 skips (including two ignored tests).

| Local run | Command to exit | Sampled peak RSS | Test process CPU |
|---|---:|---:|---:|
| Previous pipeline, one process | 141.1 s | 1,918 MiB | 85 s |
| Six class shards, no timing history | 36.9 s | 4,330 MiB | 107 s |
| Six class shards, next run | 59.0 s | 3,398 MiB | 121 s |
| Six class shards, third run | 56.0 s | 2,761 MiB | 131 s |

This was a local check on a 12-core Apple Silicon Mac with 24 GiB of memory. The app and simulator came from APKSim checkout `fc45f1d46`. Gradle 9.3.1 and Android Gradle Plugin 9.1.1 packaged the app. Each measurement includes Gradle, discovery, execution and verification on identical APKs. The Gradle daemon and configuration cache were warm and all 113 tasks were up to date. Initial compilation took 41 s separately. The reference used the pipeline from Axiom `9de1c7b`. Both plans had a seven-slot limit. The reference used one slot for the suite and the candidate used six. CPU is the sum reported by the test drivers. Process RSS is sampled and excludes the detached Gradle daemon.

The runs were sequential on a shared machine, with much higher load during the later runs. They do not establish a benefit from timing history alone, predict hosted CI time or measure a cold build. A separate run using six fixed APKSim shards took 46.2 s but seven passing tests became skips. Its successful exit would have hidden that difference. Check identities and outcomes before adopting a split.

For an edit check, a new failing assertion produced a nonzero exit and its exact ID in `failed_ids`. All 1,828 existing outcomes stayed the same. After the fix, the new test passed but a disk-space assertion failed and the loop reported it. A separate run of the same APKs passed with 1,478 passes and 351 skips. No automatic retry cleared the failure.

A separate comparison replayed the same one-line fix once per runner. From command start to verified exit, the previous runner took **152.6 s** and six class shards took **66.1 s** (57% less time). Sampled peak RSS rose from 1,658 to 3,560 MiB. Both builds repackaged the test APK, restored five tasks from cache and left 107 up to date. The APK hashes and all 1,829 outcomes matched. The parallel run also required all 1,478 reference passes via `required_ids`. Both runs had a six-slot limit. The machine was CPU saturated during the parallel run.

## Local check on 25 December 2026

Apple Silicon, 12 logical cores, 24 GiB RAM, macOS, Gradle 8.14.2 and a local APKSim build with selector and retry fixes. All nine tests executed and passed in each measured run. All six measured builds reused the configuration cache. The first suite started before the build ended in every overlapping run.

| Median of three | Wait for build | Start when ready |
|---|---:|---:|
| Build completion | 6.648 s | 7.651 s |
| First complete suite | 9.679 s | 6.888 s |
| End of job | 12.099 s | 9.299 s |
| Sampled peak RSS | 502.2 MiB | 725.9 MiB |

Paired end times in seconds, baseline then overlap, were 28.842 and 9.299, 9.624 and 7.749, and 12.099 and 10.194. The machine was contended, with a one-minute load average of 38.5 at the start and 24.4 at the end. The first baseline was especially slow. The median wall time dropped by 23% while sampled peak RSS rose by 45%. Treat this as evidence that overlap works, with a memory tradeoff. Measure on a dedicated runner with the actual project's APK availability times before adoption. This fixture has no Develocity comparison.
