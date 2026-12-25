# Forked runner reports and startup options

Run the same selection locally or through the daemon. Each example assumes a freshly exported manifest and compiled classes for the revision under test.

```sh
axiom run --manifest classpaths.tsv --tests @selected.txt --junit-xml build/axiom-reports
axiom daemon --manifest classpaths.tsv --threads 2 --prewarm 1 --junit-xml build/daemon-reports
# In another terminal
axiom daemon-run --tests @selected.txt
```

## Compatibility checks

A problem with one test task fails only that task's tests, and the failure says why. The other tasks run.

- **Java version.** A task runs on the `java` its Gradle task uses. Workers need Java 17, so a task with an older toolchain, or with a `java` that is not on this machine, runs on the JDK that runs Axiom. A line on stderr says so. A JDK whose version cannot be read is used as it is.
- **JVM arguments.** Flags that the worker's JVM does not know are ignored. Debug and native agents in the build's arguments, also those in an `@file`, are left out. Agents that you pass with `--worker-jvm-args` or `JAVA_TOOL_OPTIONS` are used. If the JVM refuses to start, the failure quotes its message.
- **Environment.** A task with its own environment variables needs the `<manifest>.env` file from the same export. If it is missing, export again.
- **TestNG.** TestNG tasks are refused. Run them with the Gradle command and filter script in the message. Other tasks still run.

These checks cover exported launch data. They cannot reproduce arbitrary Gradle plugin hooks.

## JUnit XML

Use a dedicated directory per job or lane. Publish `TEST-axiom-*.xml` even when the command exits with an error. Each request replaces the previous Axiom reports in that directory. A daemon client must collect reports before sending another request.

- One suite represents one selected task. A test present in two tasks has a case in each. Only the final attempt counts after isolated retries. A parameterized request contributes one case, with its recorded invocation times added together when available.
- Suite time sums class durations, including setup and teardown. It can exceed elapsed time with parallel workers. Each measured class also has a `.wallMs` property. Method timings are included when the engine reports events. A lone request without an individual timing can use its full class duration.
- Aborted tests and disabled tests are skipped. Assertions produce failures. Worker crashes and missing results produce errors. Unmatched requests that fail the command appear in an additional Axiom suite.
- Java standard output and error are captured separately, up to 64 KiB each per class. Truncated output is marked. Treat the resulting files as sensitive test logs.
- A failed case has the messages of its own test, one line per failing invocation. A failure that belongs to no single test, such as a class that cannot be loaded, appears in each case it stopped.
- Reporting and prewarming use forked workers. Omit `--in-process` with these flags.

## Single-use prewarmed workers

`axiom daemon --prewarm N` starts up to N idle workers in the background after a successful request, bounded by the worker count and one idle worker per selected task. Start with one on a laptop. A worker preloads framework classes, including Robolectric when present. It creates its Android sandbox when the test runs. Each reserved JVM serves at most one request. Ordinary chunking and task `forkEvery` still apply within a request.

The daemon checks the JDK, task, working directory, environment, JVM and SDK properties, ordered classpath and compiled resources before handing out an idle process. For local archives on Unix, the key includes device, inode, change time, modification time and size. Other files use content digests. Startup agents and environment JVM flags disable prewarming for that task. A failed request, changed export or `daemon-run --reload true` clears idle workers. Use reload after adding or removing classes. Comparing this mode to plain daemon requests can be misleading because small plain requests may run in-process.

Prewarming is off by default. Include idle memory and the first request in local comparisons.

## Local smoke measurements

These are single-machine development checks on macOS arm64 with other builds running. They do not establish a production speedup. Peak RSS is the value from `/usr/bin/time -l` for each command, in decimal MB. It does not sum simultaneous processes.

For the daemon comparison, both sides used one forked worker. Requests alternated which daemon went first. Each pair was followed by a 400 ms pause. The medians below exclude the first request so that a worker could be prepared. RSS includes startup.

| Workload | Fresh median | Prewarmed median | Fresh peak RSS | Prewarmed peak RSS |
| --- | ---: | ---: | ---: | ---: |
| JDK 25, JUnit 4, seven paired requests after startup | 130 ms | 70 ms | 90.4 MB | 94.4 MB |
| JDK 21, Robolectric 4.18.1, SDK 34, six paired requests after startup | 1,993 ms | 1,836 ms | 216.4 MB | 216.0 MB |

The Robolectric fixture shuffled requests that changed preferences and system properties and left a daemon thread running with requests that checked clean preferences, properties, threads, SDK and Android resources. The final request checked clean state. Both modes passed. A separate JVM fixture checks static state isolation.
