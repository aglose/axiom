# Forked runner reports and startup options

Run the same selection locally or through the daemon. Each example assumes a freshly exported manifest and compiled classes for the revision under test.

```sh
axiom run --manifest classpaths.tsv --tests @selected.txt --junit-xml build/axiom-reports
axiom daemon --manifest classpaths.tsv --threads 2 --prewarm 1 --junit-xml build/daemon-reports
# In another terminal
axiom daemon-run --tests @selected.txt
```

## Compatibility checks

Before dispatching a forked selection, Axiom checks each selected task's working directory, Java executable and release metadata, exported environment overrides, argument files, launcher switches, agents and test framework. An explicit toolchain must resolve to a readable JDK 17 or newer. When the manifest records the JDK release fingerprint, the worker checks that too. An older export that omits a Java executable uses the JVM running Axiom.

Re-export if the JDK, arguments, or environment changed. A missing or inconsistent environment sidecar, a native agent, an unsupported framework such as TestNG or incomplete launch metadata stops the run. Use the full Gradle task named in the diagnostic, for example `gradle :prices:test`. These checks cover exported launch data. They cannot reproduce arbitrary Gradle plugin hooks, and the JVM still validates its own flags when it starts.

## JUnit XML

Use a dedicated directory per job or lane. Publish `TEST-axiom-*.xml` even when the command exits with an error. Each request replaces the previous Axiom reports in that directory. A daemon client must collect reports before sending another request.

- One suite represents one selected task. A test present in two tasks has a case in each. Only the final attempt counts after isolated retries. A parameterized request contributes one case, with its recorded invocation times added together when available.
- Suite time sums class durations, including setup and teardown. It can exceed elapsed time with parallel workers. Each measured class also has a `.wallMs` property. Method timings are included when the engine reports events. A lone request without an individual timing can use its full class duration.
- Aborted tests and disabled tests are skipped. Assertions produce failures. Worker crashes and missing results produce errors. Unmatched requests that fail the command appear in an additional Axiom suite.
- Java standard output and error are captured separately, up to 64 KiB each per class. Truncated output is marked. Treat the resulting files as sensitive test logs.
- Reporting, prewarming and AOT use forked workers. Omit `--in-process` with these flags.

## Single-use prewarmed workers

`axiom daemon --prewarm N` starts up to N idle workers in the background after a successful request, bounded by the worker count and one idle worker per selected task. Start with one on a laptop. A worker preloads framework classes, including Robolectric when present. It creates its Android sandbox when the test runs. Each reserved JVM serves at most one request. Ordinary chunking and task `forkEvery` still apply within a request.

The daemon checks the JDK, task, working directory, environment, JVM and SDK properties, ordered classpath and compiled resources before handing out an idle process. For local archives on Unix, the key includes device, inode, change time, modification time and size. Other files use content digests. Startup agents and environment JVM flags disable prewarming for that task. A failed request, changed export or `daemon-run --reload true` clears idle workers. Use reload after adding or removing classes. Comparing this mode to plain daemon requests can be misleading because small plain requests may run in-process.

## JDK 25 Leyden experiment

```sh
axiom run --manifest classpaths.tsv --tests @selected.txt --threads 1 --aot-cache .axiom/aot --trace
```

The supported configuration uses JDK 25, normal forked workers, a runtime classpath made entirely of JARs, and exported `testClassesDirs` for discovery. Ordinary Gradle outputs often include directories. Those launches continue without AOT, as do heavy forks, agent-instrumented JVMs, tasks with environment overrides and JVMs with conflicting archive options.

On a cache miss, a separate process trains by loading the runner and available framework classes. It never executes the selected tests. Axiom keys the archive by the JDK, task, arguments, worker code and ordered classpath contents. Keep the cache private and local, since it contains executable code. A new key requires new training. A training failure uses normal launch. The JVM's automatic AOT mode falls back when an archive is incompatible. Remove stale archives manually when reclaiming space.

Both startup options are off by default. Include training, classpath verification, idle memory and the first request in local comparisons. The integration test exercises training, archive loading and a damaged archive with a real JDK 25 installation.

```sh
AXIOM_TEST_JDK25=/path/to/jdk-25 gradle :jvm:axiom-agent:test --tests dev.axiom.runner.WorkerAotTest
gradle :jvm:axiom-agent:test --tests dev.axiom.runner.WorkerFeaturesTest
```

## Local smoke measurements

These are single-machine development checks on macOS arm64 with other builds running. They do not establish a production speedup. Peak RSS is the value from `/usr/bin/time -l` for each command, in decimal MB. It does not sum simultaneous processes.

For the daemon comparison, both sides used one forked worker. Requests alternated which daemon went first. Each pair was followed by a 400 ms pause. The medians below exclude the first request so that a worker could be prepared. RSS includes startup.

| Workload | Fresh median | Prewarmed median | Fresh peak RSS | Prewarmed peak RSS |
| --- | ---: | ---: | ---: | ---: |
| JDK 25, JUnit 4, seven paired requests after startup | 130 ms | 70 ms | 90.4 MB | 94.4 MB |
| JDK 21, Robolectric 4.18.1, SDK 34, six paired requests after startup | 1,993 ms | 1,836 ms | 216.4 MB | 216.0 MB |

The Robolectric fixture shuffled requests that changed preferences and system properties and left a daemon thread running with requests that checked clean preferences, properties, threads, SDK and Android resources. The final request checked clean state. Both modes passed. A separate JVM fixture checks static state isolation.

For a single JDK 25 JUnit 4 method on a JAR-only classpath, the original command took 0.35 s and 81.6 MB. In the updated runner the default launch took 0.40 s and 82.5 MB, training plus the first run took 0.90 s and 106.1 MB, and a trained launch took 0.33 s and 86.5 MB. Training alone accounted for 565 ms. This small sample does not establish when training pays for itself.
