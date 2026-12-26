# Start APKSim suites during the Android build

Use this experimental runner alongside the existing Android check. It starts a complete suite once Gradle reports successful completion of the tasks that own its APKs. A later build failure still fails the job. This implements the [replay decision](selection-audit.md) to run every suite while reducing the wait for results.

## Run

Use Python 3.9 or newer, the Android project's Gradle wrapper, and a compatible, built APKSim installation containing `apksim` and `scripts/instrument.py`. Use the runner version that retains failures after successful isolated retries. The pipeline was exercised with Gradle 8.14.2 on macOS. Pin and verify the versions used in CI.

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
- `--jobs` caps the sum of active suite shard counts, including during discovery. Each suite reserves one slot by default. It does not cap Gradle workers or memory. Use lower limits if concurrent execution causes swapping. Raise `shards` only after checking the full suite's behavior under sharding.
- Higher integer `priority` runs first among ready suites that fit. With `--history /path/to/previous/summary.json`, ties favor failed suites and then longer suites, then sort by name. History never removes work. Capacity is reassigned after each suite. A single slow shard can still delay its suite.
- Every launch is headless with loopback networking only and standby disabled. A separate listing is checked against the unfiltered APKSim driver report. Missing tests, duplicate results, empty or all-skipped runs, test failures, retained shared failures, nonzero process exits and missing producers fail the job. Other ready suites continue after a test failure.
- Gate on the runner's exit code. Read `summary.json` for build duration, each suite's readiness, start and completion times relative to launch, APK hashes and errors. `build.log` contains Gradle output. The `reports/<suite>/` directories contain `listing.txt`, `run.log` and `junit.xml` when produced. A failed build or interrupted invocation may leave partial results.

For a stronger guard, add `"required_ids": "ci/rates-tests.txt"` to a suite. This file is a reviewed minimum inventory with one `fully.qualified.Class#method` per line. Obtain it independently from the device or reference job. Empty and duplicate inventories are invalid. The run fails if even one required ID is absent or skipped. New test IDs remain included automatically. Review legitimate removals and renames alongside the code change.

**Coverage boundary.** The plan is the suite inventory. A suite never listed in it cannot be verified. APKSim listing and execution can share a discovery bug. Keep the original check authoritative until independent device results agree on test identities, exclusions, failures and isolation. Confirm behavior on the actual Android Gradle Plugin versions and tasks in the application. This experiment neither validates device parity nor changes the GitHub Action defaults.

## Reproduce the checks

From the Axiom source root, run the offline regression checks using an installed Gradle and a stand-in for APKSim. The scheduling check blocks its second producer until the first suite launches. It also checks configuration-cache reuse, a skipped producer, failed execution, APK integrity, priority and shard limits.

```sh
python3 scripts/android/test_pipeline.py -v
```

For the matched benchmark, use a built APKSim source tree containing the manifest and replaced-class fixture APKs. The test driver and nine tests are real. Two Gradle producers copy existing APKs, with a deliberate 3.5-second delay in the second producer. This measures overlap under controlled skew. It does not measure Android compilation or an application CI pipeline.

```sh
python3 scripts/android/benchmark.py --apksim "$APKSIM_ROOT" --out work/android-sample
```

The harness runs one warm-up and three measured pairs in alternating order. Both modes use one simulator slot, the same suite priority, a warm artifact store, and Gradle with offline mode, parallel execution, configuration caching and a single-use daemon. The baseline uses `--after-build` to defer all simulator work until the build exits. Wall time covers launch through final verification. First result means a completed suite. Peak memory sums sampled RSS for descendants of the Python orchestrator every 100 ms, excluding the orchestrator itself. Shared pages may count twice and detached processes or short peaks may be missed. Inspect `runs.json` and the per-run reports for variation.

## Local check on 25 December 2026

Apple Silicon, 12 logical cores, 24 GiB RAM, macOS, Gradle 8.14.2 and a local APKSim build with selector and retry fixes. All nine tests executed and passed in each measured run. All six measured builds reused the configuration cache. The first suite started before the build ended in every overlapping run.

| Median of three | Wait for build | Start when ready |
|---|---:|---:|
| Build completion | 6.648 s | 7.651 s |
| First complete suite | 9.679 s | 6.888 s |
| End of job | 12.099 s | 9.299 s |
| Sampled peak RSS | 502.2 MiB | 725.9 MiB |

Paired end times in seconds, baseline then overlap, were 28.842 and 9.299, 9.624 and 7.749, and 12.099 and 10.194. The machine was contended, with a one-minute load average of 38.5 at the start and 24.4 at the end. The first baseline was especially slow. The median wall time dropped by 23% while sampled peak RSS rose by 45%. Treat this as evidence that overlap works, with a memory tradeoff. Measure on a dedicated runner with the actual project's APK availability times before adoption. This fixture has no Develocity comparison.
