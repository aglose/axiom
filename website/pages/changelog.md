---
title: Changelog
---

# Changelog

## v0.18.2

### Fewer Robolectric reruns and more memory for promotion

- **Robolectric tests can stay sealed when Conscrypt loads its native library from its own JAR.** This used to make most Robolectric tests run on every change. Axiomatic already compares the entire JAR, so changes to the bundled library still trigger a rerun.
- **`promote` and `apksim-promote` now get the same JVM heap as `snapshot`.** The JVM default could leave too little memory to promote a large capture.

---

## v0.18.1

### A pull request comparison that breaks says why

- **`scripts/audit/pr.py` names the step that broke.** When a build failed before the comparison started, `share.json` said only `setup-failed`. It now has the step, the exit code and the likely causes, in fixed words. Gradle's own message is shown in the terminal and stays on the machine.
- **Android projects need less setup.** The builds run in a clone, which has no `local.properties`. The script now copies that file from your checkout if Git ignores it, and takes the Android SDK from it if `ANDROID_HOME` is not set.
- **Recording and selection are the same as in v0.18.0.** Only the comparison script changed.

---

## v0.18.0

### Tests that list class files are no longer skipped

- **Fixed: a test that lists classes could be skipped when a dependency gained or lost a class.** When the only change to the list of classes in a project's jar is a Kotlin lambda, coroutine or private file class, Axiomatic does not run every test of the tasks that use the jar. It also left out tests that had seen the class without naming it: `Files.walk` from above `build/`, Kotlin's `File.walk`, and calls that were not recorded at all, namely Java's `ModuleFinder`, `ModuleReader`, `JavaFileManager.list` and `java.beans.Expression`, Kotlin's `URL.readBytes` on a jar, and JUnit's `ReflectionSupport` when it lists classes or calls such a method. Tests that walk past build outputs now run when the list of classes changes. Tests that list or read classes through one of the other calls run for every change, as they already did for `JarFile`. Record a new baseline to get the fix. On json-path and three modules of resilience4j, the number of tests that always run and the recording time stayed the same.

### Start large test tasks sooner

- **One filter pattern per class.** When no known test of a class is left out, Gradle gets one pattern for the class instead of one per test. Gradle compares every test with every pattern, so this matters in large modules. In a generated project of eight modules, one with 3,000 tests, a one-build run that selected all 4,750 tests took 1.93 s instead of 2.53 s (median of seven alternating pairs). With 1,000 selected tests in a module, about 0.1 s is saved.
- **Tip: name the slowest `Test` task first.** In the same project with slower tests, `:axiomSelect :m7:test test` took 5.3 s instead of 6.1 s. [Select and test in one build](cli-reference.md#select-and-test-in-one-build).

### Compare whole pull request builds with one command

- **`scripts/audit/pr.py`** times complete builds with every test, with Develocity PTS and with Axiomatic, each from the same sources, build outputs and configuration cache. It also says why Axiomatic selected each test, when each part of the build ran and how far the tools agree. The file it writes holds only numbers and fixed words. [How to use it](https://github.com/aglose/axiomatic/blob/main/scripts/audit/PTS.md#whole-pull-request-builds).

### Remove the experimental early start

- **`-Daxiom.select.early` is gone.** On a real build of 17 modules it was slower than the default for every change measured, 24% in total. A command that still sets the property selects once, when everything is compiled, like without it.

---

## v0.17.0

### Keep Gradle's configuration cache, and start tests while the build compiles

- **One-build runs keep their configuration cache.** Name `:axiomSelect` in the command. Gradle keeps one entry per list of tasks, so a one-build run and a plain `./gradlew test` replaced each other's entry and each configured the whole project again. This also works with v0.16.0. [How to use it](cli-reference.md#select-and-test-in-one-build).
- **Experimental: start tests before the other projects are compiled.** With `-Daxiom.select.early=true`, the tests of a project are selected and started once everything they read is built. In a generated project of ten modules with slow compilation, a change that affects every module took 15.5 to 16.0 s instead of 21.1 s, and all tests took 15.3 s. A change in the last module gained nothing. It has not been measured on a real project and is off by default.
- **The whole build has the last word.** The selection of the whole build is still made at the end. The build fails if an early selection left out a test that it asks for.
- **Fairer PTS comparisons.** The arms of the audit no longer replace each other's configuration cache. The report has `cacheReused` for each arm, and the table says when only one side had to configure the build.

---

## v0.16.0

### Faster Gradle selection and reusable Android builds for local agents

- **Export only the projects a PR needs.** When you name absolute test task paths in a one-build run, Axiomatic limits export to those projects. On a local 80-project fixture, median compile-to-test time fell from 742 to 696 ms with configuration-cache reuse and from 863 to 716 ms with it off. Each comparison used ten alternating pairs against v0.15.0. A broad `test` invocation showed no clear improvement.
- **Read shared test selections more efficiently.** Gradle tasks reuse an index when selection files have identical bytes. The exporter also checks JUnit Platform engines in one classpath pass. Strict verification reruns a previously non-strict result without changing the fingerprint of the test environment.
- **Write reports from the baseline already in memory.** `axiomatic select` reuses the selected tests' history for `--reasons-out` and `--durations-out`. The PR Action avoids starting a JVM for task discovery or scoped planning when the supplied Gradle arguments already determine the outcome.
- **Share Android build outputs across trusted checkouts.** The local APKSim pipeline accepts `--shared-build-cache` for cacheable Gradle tasks. Add `--fresh-inputs` for edits that preserve file sizes and timestamps. It uses a fresh Gradle project cache while keeping shared task outputs available.
- **Retest pinned APKs without Gradle.** In the [local Android loop](https://github.com/aglose/axiomatic/blob/main/docs/android-pipeline.md#share-main-branch-outputs-across-local-agents), `--replay-apks` verifies the APK hashes from a successful build and runs discovery and tests again. Replay checks those binaries only. Use a Gradle run to check source edits.
- **Verify each comparison run independently.** The PTS audit checks that each run reproduced new failures. Worker crashes and timeouts no longer count as successful reproductions, and an incomplete run no longer discards valid comparisons for other modes.

---

## v0.15.0

### Select and run the affected tests in one Gradle build

- **One Gradle build compiles, selects and tests.** Add `-Daxiom.select.golden` to a build with the export and filter scripts, and `Test` tasks wait for the selection that this build makes. Before, a build exported the class paths and a second one ran the tests, so Gradle configured and checked the project twice. [How to use it](cli-reference.md#select-and-test-in-one-build).
- **What it saves.** On three modules of resilience4j, an unchanged build took 13.1 s instead of 15.9 s, and one with a seeded bug 25.9 s instead of 28.0 s. All tests took 26.7 s and 36.5 s. On json-path, where all tests take about 1.9 s, five changes took 1.9 s on average instead of 2.6 s. These are single runs on one laptop.
- **When in doubt, all tests run.** No baseline, a failed selection, an answer that does not fit the build or a task left out with `-x` runs everything. The selection is handed over in memory, so one of an earlier build cannot be used.
- **The PTS comparison can time it.** The new arm `axiom-single` in `scripts/audit/` selects and tests in one build.

---

## v0.14.2

### Skip tests for an edited class that no test JVM loaded

- **An edit to a class that no test uses no longer reruns its whole task.** Each test JVM now lists every class of the repository that it loaded, in or outside a test. If the lists are complete and none has the edited class, no test of the task can depend on it. On json-path, an edit to such a class selected 712 tests before and 123 now.
- **Without that proof nothing changes.** A JVM that was killed, a list that is lost, a class loaded outside a test and a class path scanner such as ArchUnit still select the whole task.
- **Record a new baseline to get it.** Baselines of v0.14.1 still work and select as before.
- **How it was checked.** Every class that counted as never loaded was broken at once, 784 across the eight test tasks of json-path and six modules of resilience4j, and all 1,852 tests ran: none failed. Recording took no longer on json-path.
- **The PTS comparison shows where the time goes.** `share.json` now has the export time apart from the selection, and whether Gradle reused its configuration.

---

## v0.14.1

### Select tests again on builds with Develocity

- **Builds with Develocity select tests again.** Since v0.13.0 every export gave a test task a new fingerprint if the build or a plugin added an input that is not plain text, a number or an enum. The Develocity Gradle plugin adds such inputs, so every test ran for every change. Lists, sets, maps and nested plugin inputs now have a fingerprint of their values and of the plugin's jar. On json-path with the plugin applied, a build without a change selected 714 tests before and 75 now, all of them tests that always run.
- **Record a new baseline once.** Tasks with such inputs run in full until then.
- **The export names inputs it cannot read.** The tests of those tasks still run for every change, and a warning now says which property causes it.
- **Compare with Develocity Predictive Test Selection on a private project.** The source scripts in `scripts/audit/` pick past changes, run both tools and write a file of numbers without names, including why Axiomatic selected its tests. [How to run it](https://github.com/aglose/axiomatic/blob/main/scripts/audit/PTS.md). No PTS measurement is included in this release.

---

## v0.14.0

### Axiom is now Axiomatic

- **Update GitHub Actions to the new repository.** Use `aglose/axiomatic@v0.14.0` and `aglose/axiomatic/.github/workflows/promote.yml@v0.14.0` together. This release also fixes the nested Action reference that still pointed to the old repository in v0.13.0.
- **Install the new command with `brew install aglose/tap/axiomatic`.** The release bundles include both `axiomatic` and `axiom`. Each Homebrew formula links only its own command, so existing scripts can keep using the `axiom` formula. Gradle properties, environment variables and v0.13.0 baselines still work.
- **Explore the updated documentation.** The homepage compares full and selected test runs across six Android pull requests and links to the interactive roadmap.

---

## v0.13.0

### Rerun tests for untraced inputs and keep failures visible

- **Record a new baseline before enabling selection.** This release rejects older captures, baselines and deltas. Use the same release for the CLI, action, promotion and Gradle scripts. The action uses the new `axiom-v3` cache prefix. The first promotion runs the full suite.
- **Rerun a task when a changed class has no recorded reader.** Manifest-backed capture now fingerprints class bytes. Classes with recorded readers retain method-level selection.
- **Check extra Gradle inputs.** A changed declared file or scalar reruns the affected task. A custom property Axiom cannot fingerprint triggers a rerun on each export.
- **Cover more indirect reads.** Tests using supported XML, image, native library and subprocess calls or direct JUnit CSV file sources run again because those calls can hide file reads.
- **Discover more tests.** Selection recognizes Jupiter templates and composed annotations and requests whole suites or custom JUnit 4 runner classes when individual methods cannot be identified.
- **Keep the original failure.** A passing isolated retry can no longer erase a shared-run failure in the result or JUnit XML.
- **Hash long class constants completely.** An extended length preserves modified UTF-8 payloads at the class-file limit.
- **Read only the needed parts of the module JAR cache.** For a populated-cache miss on a generated 32-module fixture, median task environment processing fell from 249.5 to 111 ms across 14 local pairs. Small-cache command timing was inconclusive.
- **Start full APKSim suites as APKs become ready.** The experimental source script in `scripts/android/` overlaps Gradle production and headless testing. It verifies the inventory and reuses APK bytes. It does not skip suites or change the action defaults.
- **Compare private builds locally.** The optional source tool in `scripts/bench/private_comparison.py` summarizes paired Gradle, PTS and Axiom measurements using anonymous numbers. No PTS measurement is included in this release.

---

## v0.12.1

### Changes that only reflection sees now select their tests

**Before you upgrade**

- **Record every baseline again.** An older baseline still loads, but every class looks changed, so everything runs until a new one exists. `axiom snapshot` refuses a capture made by an older version.

**Fixed**

- **A test that should have failed could be skipped when a class was only read by reflection.** Renaming the value of `@JsonProperty` on a field, for example, selected nothing, although the tests that use the mapper failed. All versions up to v0.12.0 are affected. Now `H:<class>` also covers what reflection sees: every field with its annotations and its order, generic types, parameter names, method annotations, record components, the order of interfaces, nested classes and Kotlin's metadata.
- **A class counts for a test when it is loaded, not only when its code runs.** By default this includes what was loaded earlier in the same JVM. So does naming it as `Type.class`. Test classes that JUnit loads only to look for tests are left out. With `-Daxiom.isolation=jvm`, a class that was loaded before the test and that the test neither runs nor names is not followed: see the [limits](soundness.md#4-honest-limitations--recommended-rollout).
- **An annotation value close to 64 KB or longer** was left out of the hash without a message.

**Cost**

- **Some changes select more tests:** those to the fields, annotations or signatures of classes that a test loads. A change inside a method selects the same tests as before.
- **In json-path, 23 of 25 changes selected as many tests as with v0.12.0.** A new superclass selected 711 instead of 443, a changed test base class 662 instead of 596. An audit of these changes found no missed failure.
- **In Element X, six of seven changes selected as many of its 4,923 recorded tests as with v0.12.0.** The seventh, a constant of an enum, selected 123 instead of 116. The capture took 141 s instead of 138 s, one run each on a warm build, with 3% larger witness files.
- **`axiom snapshot` takes about 6% longer to hash:** 1.24 s instead of 1.17 s for 26,626 classes (medians of 12 runs).

---

## v0.12.0

### Missed tests fixed, selection of TestNG, Spock and Kotest classes, and signed merge queue results

**Before you upgrade**

- **Record every baseline again.** The stores have a new format, and baselines of v0.11.0 or older are refused with a message. Until a new one exists, pull request jobs run the full suite.
- **The action's cache keys start with `axiom-v2` instead of `axiom-v1`.** Replace a hand-written restore step by [`mode: restore-baseline`](ci-and-merge-queue.md#automatic-promotion-after-merges). Change the keys of caches that you manage yourself.
- **Pin `promote.yml` and every `aglose/axiom` step to the same tag, and drop the `version` input.** Each release now installs its own CLI. A workflow that still calls `promote.yml` of v0.11.0 or older keeps running v0.11.0, with a warning, and its baselines do not work with newer pull request jobs.
- **Set `test-tasks` in `pr` and `merge-check` jobs.** It names the suite that runs when no baseline is usable.
- **`merge-check` has new inputs, runs tests and can fail the job.** It needs `trusted-batch` (from `axiom merge-batch`) or `signer-workflow` with `heads`, and `main-commit` and `suite`. `main-drift` is ignored: such a job runs the full suite. `axiom attest` needs `--base-commit`, `--head-commit`, `--repo-id` and `--suite`. See [merge queue checks](ci-and-merge-queue.md#phase-3-merge-queue-checks-axiom-merge-check).
- **The export covers every enabled `Test` task**, custom suites such as `integrationTest` included. On Android it takes only debug unit tests where a debug variant exists. Before, it took tasks with well-known names. Set `-Daxiom.export.tasks` to the same list for the capture and the selection to choose the suite.
- **`axiom run` refuses TestNG tasks.** Only the tests of that task fail, and the message has the Gradle command to use instead.
- **The Gradle filter is stricter.** The build fails if a class in a task's selection is in no `Test` task that ran for it. Tasks with an engine that Axiom does not support now run in full. v0.11.0 skipped them.
- **`axiom snapshot` refuses a capture that lost results**, and names the tests. A class whose setup fails does not block the baseline: its tests are selected until they pass in a capture.

**Fixed**

- **A test that should have failed could be skipped.** Axiom does not record classes in the packages of test frameworks, logging libraries and Kotlin itself. If your repository has a class of its own there, for example `org.mockito.configuration.MockitoConfiguration`, a change to it did not select the tests that use it. It now selects every test and says why. All versions up to v0.11.0 are affected.
- **Inherited `@Nested` tests could be skipped.** If a test class inherits a `@Nested` class, a filtered Gradle build ran nothing for a selected test of it and could pass. And a test class that started to extend such a base class did not select its tests. Both are fixed, and `axiom run` now runs these tests in every class that inherits them. All versions up to v0.11.0 are affected.
- **New JUnit 3 `TestCase` tests, static or annotated ones too, and new Spock 1 features are selected.** Before, they were missed until the next baseline.
- **A checkout below a directory called `build`,** such as `/build/shop`, had its Android and Compose resources ignored, so a change to them selected no test.
- **`axiom stage1` (scoped preparation) no longer ignores documentation, images and files in `config/`, `docs/` or `server/`.** A build can copy them into test resources under another name, and such a change was missed. A changed file that belongs to no module now prepares every module. The default full preparation was not affected.
- **The native `axiom select --golden --current`** now has the rule for classes that Axiom never records, too.
- **More of what a test uses is recorded.** Up to v0.11.0 a change to the following could go unnoticed. Now it does not: see [what is compared](how-it-works.md#exact-lookups-and-taints-for-what-cannot-be-tracked-unsealed). So some changes select more tests than before.
    - Whether a file exists, and which files a directory in the repository holds.
    - A repository file read through a `file:` URL, such as `file.toURI().toURL().openStream()`.
    - The interfaces behind a dynamic proxy, annotations on method parameters, and annotation defaults. A new value in Retrofit's `@Query` now selects the tests that use it.
    - A class that Axiom cannot add its probes to, for example because a method is too large. It was skipped silently. Now the tests that run after it in the same JVM always run, and a message names the class.
- **`axiom run` failed good JUnit 5 tests** in builds that do not declare `junit-platform-launcher`, which Gradle 8 supplies itself: 47 of 632 in json-path, now none. The first selection after the upgrade can include more tests in these builds.
- **`axiom run` hung** if a test task sets the system property `line.separator`.
- **One task that cannot start no longer stops the whole run.** Its tests fail, and the others run.
- **The action's shadow verification without a readable baseline no longer looks verified.** It warns, exits with 0 and sets `verified=false`.
- **Errors are one message.** `AXIOM_DEBUG=true` adds the stack trace.

**New**

- **TestNG, Spock and Kotest are selected by class.** This needs `--manifest`, and the Gradle filter for TestNG. Tasks with other engines, `@Suite` classes, or TestNG classes that depend on each other are named and run in full. See [Compatibility](ci-and-merge-queue.md#compatibility-and-rollout).
- **Java 25 class files** can be recorded and compared.
- **`axiom.alwaysRun`** is a system property on a `Test` task. It makes the task's tests run for every change, for suites that need a database or a server.
- **Signed merge queue results.** With `signer-workflow` and `heads`, the action reuses a pull request's result only if GitHub confirms that this workflow signed it for that commit. Anything missing, altered or unsigned runs the full suite. Results from forks cannot be signed and are not reused. The [example workflows](ci-and-merge-queue.md#signed-pull-request-results) have not run in a live merge queue yet.
- **`axiom merge-check` compares with what changed on main**, and with `compile-tasks` runs only the tests that are not proven.
- **JUnit XML from `axiom run` and the daemon** with [`--junit-xml`](cli-reference.md#junit-xml).
- **See what a selection costs.** `axiom select --reasons-out` lists why tests were selected and how long they took in the baseline. `--durations-out` writes the times that `scripts/shard-tests.py` uses to [split a selection over several machines](ci-and-merge-queue.md#split-a-selection-over-several-machines).
- **Decide with a scorecard.** `axiom verify --report-out` and the action output `verify-report` write a shadow run as JSON. `scripts/shadow-scorecard.py` [adds them up](ci-and-merge-queue.md#decide-with-a-scorecard) for many pull requests.
- **`-Daxiom.filter.strict` and `-Daxiom.filter.requireAll`** make the Gradle filter fail where it otherwise warns. Both are off by default. See [the filter script](cli-reference.md#axiom-filterinitgradlekts).
- **A repeatable audit** in `scripts/audit` compares the selection with full Gradle runs on pinned projects. Over 39 deliberate changes and 20 real commits in json-path and mockito-core it found the missed test above. With the fix, none of the 732 new failures was missed. No Android app was tested this way. See [what this does not show](soundness.md#isolated-changes-and-real-commits-in-two-libraries-v0120).
- **A [contributing guide](https://github.com/aglose/axiomatic/blob/main/CONTRIBUTING.md)** with the steps for a failing test that was skipped, and issue templates.

**Speed**

- **Fewer tests run for every change.** With a manifest, a test that looks for a classpath resource that does not exist is skipped until that resource appears. Before, it always ran. In json-path the tests that always run fell from 595 to 75 of 701. Lookups through other class loaders, such as Robolectric's, still make a test always run, and so do JVM options or Java agents that Axiom does not know.
- **Small runs start faster.** Medians against v0.11.0's code on a generated project with 24 modules, JDK 17, 4 threads, on one busy Apple silicon Mac: `axiom run` took 262 ms instead of 359 ms for 9 tests, 761 ms instead of 1,158 ms for 305, and 3,912 ms instead of 4,331 ms for 1,829. CPU time for the 9 tests fell from 653 to 367 ms. See [Benchmarks](benchmarks.md#starting-a-small-run).
- **`axiom daemon-run` took 60 ms instead of 608 ms** for 9 tests on the same Mac. `axiom daemon --prewarm <n>` keeps worker JVMs ready, and is off by default.
- **`axiom snapshot` took 6.5 to 7.8 s instead of 7.7 to 11.1 s** on Element X Android (4,924 tests, three alternating runs each on a shared Mac). Recording was not slower: 112 and 127 s against 129 and 135 s. 34 tests always run instead of 114.
- **Gradle's configuration cache can be reused on another CI machine.** The export script no longer makes it depend on every environment variable, except for test tasks that drop inherited variables.
- **One cost:** during a capture, an existence check inside the repository takes 1.1 to 1.7 µs longer.

**Experimental**

- **Maven.** `axiom path maven-extension` prints a Maven extension that records, selects and filters JUnit 4 and JUnit 5 tests of Surefire and Failsafe, without a change to any `pom.xml`. It was tested with Maven 3.9 and Surefire and Failsafe 3.5.4 and 3.2.5 on small projects only. Test executions with JUnit 4 suites or inherited `@Nested` classes always run in full. `axiom run`, promotion and the GitHub action remain for Gradle. See [Maven](maven.md).

---

## v0.11.0

### Nightly captures and pull requests take about a quarter of the time on a large app
- **Record the baseline again after upgrading.** Pass the same manifest to the capture (`-Daxiom.manifest`) and to `axiom snapshot --manifest`.
- **Measured on Element X Android (4,895 tests, 4 CPUs).** Capture, snapshot and pack went from 1,603 s to between 362 and 388 s (76 to 77% less). Six merged pull requests took 66 to 86% less as whole jobs, and 81 to 96% less for selecting and running. Compiling the project is most of what is left. See [Benchmarks](benchmarks.md#5-nightly-capture-and-pull-requests-on-a-large-app-element-x-android).
- **Library code gets no method probes ([#47](https://github.com/aglose/axiomatic/pull/47)).** With a manifest, each library jar is already hashed whole into the test task, so the capture no longer instruments it. Lookups of resources, files and classes in libraries are still recorded. If the snapshot gets no manifest, or a listed cached jar holds this repository's classes, those tests stay unsealed and always run. `-Daxiom.external=probe` brings the probes back.
- **Up to four test classes share a capture JVM ([#47](https://github.com/aglose/axiomatic/pull/47)).** Before, each class got its own. `-Daxiom.classesPerJvm=1` goes back to that: fewer tests selected on a pull request, and a slower nightly.
- **Capture JVMs and normal `axiom run` workers use only the JVM's fast compiler ([#47](https://github.com/aglose/axiomatic/pull/47), [#52](https://github.com/aglose/axiomatic/pull/52)).** Capture JVMs also use the serial collector. A compiler, collector or code cache flag from the build or the environment is kept. `-Daxiom.jvm.tuning=false` turns this off for captures.
- **Fewer tests rerun on every pull request ([#47](https://github.com/aglose/axiomatic/pull/47)).** Reads of `/etc/*`, `/proc/version` and `/proc/cmdline` are compared by content instead of leaving the test unsealed. With a manifest, optional data that Android's ICU looks for and does not find is tracked too.
- **Annotations no longer select unrelated tests at random ([#47](https://github.com/aglose/axiomatic/pull/47)).** Their digests depended on hash order.
- **Fixed: a changed JVM options file could be missed ([#53](https://github.com/aglose/axiomatic/pull/53)).** For a test task with `jvmArgs("@file")`, `axiom select` did not notice an edit to the file and could skip a test that the edit made fail, and `axiom run` could not start its workers. The options in the file now count, and are passed on, like the task's other JVM arguments. Files named by `-XX:VMOptionsFile=` and `-XX:Flags=` are hashed with their whole content.
- **New guide:** [keeping Gradle's configuration cache between CI jobs](ci-and-merge-queue.md#keep-gradles-configuration-cache-between-jobs), which cut the compile step of a small Element X pull request from about 58 s to 32 s.
- **Checked with 207 deliberate changes** to Element X Android, before #52 and #53: 6,820 test failures in seven rounds, and every failing test had been selected. See [Selection Model & Limits](soundness.md#2-207-change-audit-on-element-x-android), which also says what this does not cover.

---

## v0.10.0

### Refresh JVM and APKSim test baselines after a merge
- **Incremental promotion.** `axiom promote` and `axiom apksim-promote` combine passing recordings from the merged revision with dependencies for skipped tests. Missing required results, failed builds and revision mismatches block publication.
- **Automatic test discovery.** The GitHub Action uses Gradle test discovery or APKSim listings by default. It can fall back to a full capture when Gradle IDs disagree or the APKSim launcher or APK pair is unavailable. Custom runners can still supply an inventory.
- **Post-merge workflow.** The reusable workflow restores the first parent's baseline and caches successful updates by commit and suite. A missing parent cache triggers a full capture. The APKSim action uses class-level recordings and a project-provided capture script.

---

## v0.9.0

### Compose edits select only the tests they reach, and device tests on APKSim get method-level witnesses
- **A line added above a composable no longer looks like a change to it.** The Kotlin and Compose compilers write source positions into the code: the `SourceDebugExtension` and `DebugMetadata` class annotations, `FunctionKeyMeta`, the text passed to `sourceInformation` and `sourceInformationMarkerStart`, and the file and line in `traceEventStart`. Axiom hashed all of them, so one line near the top of a file changed every composable and class below it. They are now left out, as line numbers already were. Group keys and everything else the composable does still count. In a HomeSafe module with 2,507 atoms, a comment line at the top of its largest screen's file now changes none.
- **Record tests that run inside APKSim.** The capture agent takes `env=android` and replaces `{pid}` in `out=`, so it can be passed to APKSim's app processes and records which methods, strings, drawables and files every device test used. See [the CLI reference](cli-reference.md). It maps D8's companion classes of interfaces (`Foo$-CC`) back to the compiled methods and checks resources served from an APK against the source file by content.
- **Compose drawables, fonts and `files/` are tracked.** A drawable or font is part of `R:compose:<name>`, and a file read through `Res.readBytes` or `Res.getUri` is `R:compose-file:<path>`. A file's readers include every test that later runs code of the class that read it, because decoded files are usually kept.
- **Record the baseline again after upgrading.** The hashes of Compose and coroutine code differ from v0.8.0's, so the first selection against an older golden store picks more tests than needed.

---

## v0.8.0

### Faster selection, verified scoped Gradle preparation, and selectivity fixes
- **Faster end-to-end selection with opt-in profiling ([#41](https://github.com/aglose/axiomatic/issues/41), [#42](https://github.com/aglose/axiomatic/pull/42)).** Added opt-in `--profile` and `--profile-out` flags (off by default, emitting no local paths or system property values) covering every selection phase. Eliminated repeated work via shared manifest path resolution (`ManifestContext`), direct `.axb` indexed selection (`SortedArrayAtomMap` + inverted index), skipping enclosure indexing during `select`, single-pass combined test class indexing with concurrent `TMEM:` discovery, content-addressed `MOD_JAR_CACHE` (verified against loose `.class` hashes in memory), and parallel single-open JAR pre-warming in `TaskEnvironmentAnalysis`. On a generated 61-module, 4,801-test, 250-external-JAR fixture across 5 alternating pairs against v0.7.3, selection median fell from `1,208.2 ms` to `510.4 ms` cold (**2.37x**, RSS `268.6 MB` → `205.2 MB`) and `1,210.5 ms` to `520.4 ms` warm (**2.33x**, RSS `247.8 MB` → `188.3 MB`) with identical digests, selected IDs, heavy IDs, and conservative missing-input fallback.
- **Stop unnecessary over-selection on AGP Kotlin/Kapt dirs, dormant ArchUnit JUnit 5 JARs, and parameterized tests ([#42](https://github.com/aglose/axiomatic/pull/42)).** `build/tmp/kotlin-classes/` and `build/tmp/kapt3/classes/` are now classified as `REPO_CLASSES_DIR` instead of `REPO_FULL_CONTENT` so Kotlin body edits select only affected tests (while runtime non-class files and unverified bytes stay conservative); dormant `archunit-junit5*` JARs now allow narrowing when `archunit_absent` is attested; and parameterized JUnit 4/5 tests with witnessed invocations (`Class#m[...]`, `Class#m(...)`) are no longer spuriously re-selected as `NEW_TASK_MEMBER` under narrowed `TASK:` changes while unwitnessed tests remain conservatively selected.
- **Connect `stage1` plans to verified scoped Gradle preparation and manifest reuse ([#40](https://github.com/aglose/axiomatic/issues/40), [#43](https://github.com/aglose/axiomatic/pull/43)).** `axiom stage1` now outputs machine-readable JSON plans (`--plan-out`) with per-module inclusion reasons and explicit `fallbackToFull` fallback, qualified single-invocation Gradle tasks (`--gradle-tasks-out`), and verified reuse of unaffected local manifest rows and `0600` `.env` sidecars (`--baseline-manifest`, `--reused-manifest-out`, `--base`, `--expected-java-home`), while keeping raw launch metadata strictly local and failing closed on missing/stale outputs, unverified graphs, hidden classpath edges, changed toolchains (`javaRelease`), clean checkouts, or global build logic changes. `axiom-export.init.gradle.kts` refreshes outgoing runtime JAR/classes artifacts during `axiomPrepareTests` and `action.yml` adds opt-in `scoped-prep: 'true'` in `pr` mode. On a generated 202-module Gradle build across 5 alternating cold-configuration-cache pairs, scoped preparation cut Gradle tasks from `1,820` to `9` and total validation + preparation median wall time from `974.6 ms` to `777.4 ms` (**1.25x** total; **1.95x** Gradle); with warm configuration-cache hits, Gradle dropped from `588.3 ms` to `340.4 ms` (**1.73x**) and total p95 from `984.3 ms` to `637.3 ms` (**1.54x**), with identical normalized manifests, `.env` sidecars, selected/heavy IDs, and seeded failure detection across leaf, shared-API, new/deleted-test, build-logic, and clean-checkout scenarios.

---

## v0.7.3

### Reduce unnecessary test runs after Kotlin changes in shared JARs
- **Skip unrelated tests after verified removals ([#39](https://github.com/aglose/axiomatic/pull/39)).** A fresh snapshot records bytecode evidence for private constant file facades, nested lambdas and coroutines. Removing the last private constant in a two-module fixture selected 0 of 6 tests. Stale outputs, shadowed classes and missing evidence still trigger a full task run.
- **Keep lookup observers selected.** In a class-isolated fixture, a shared JAR edit selected the 2 tests with relevant service or resource lookups out of 9. Unattributed lookups retain the conservative fallback.
- **Recognize unused ArchUnit dependencies.** Isolated captures can establish that ArchUnit never loaded. Active scanners and incomplete evidence still block narrowing.

---

## v0.7.2

### Keep JaCoCo runtime coverage sealed and matched in either agent order
- **Stop JaCoCo runtime agent loading from unsealing unchanged tests ([#37](https://github.com/aglose/axiomatic/issues/37)).** When Axiom's `-javaagent` loaded before JaCoCo's runtime agent (as happens with `axiom-shadow.init.gradle.kts` via `jvmArgs` when Gradle appends JaCoCo through `jvmArgumentProviders`), `AxiomClassTransformer` instrumented JaCoCo's own `org/jacoco/agent/rt/.../AgentModule$1#loadClass`, logging `REFLECTION_CLASS_LOAD` during startup and unsealing every test (`UNSEALED`). `AxiomClassTransformer` now excludes `org/jacoco/` and `com/vladium/emma/rt/` infrastructure classes as well as synthetic `$jacocoInit` methods and `$jacocoData` static reads, producing identical sealed witness atom sets with or without JaCoCo while keeping real application reflection, custom `ClassLoader` calls, and classpath resource lookups conservatively tracked.
- **Preserve JaCoCo CRC64 class-id coverage matching regardless of `-javaagent` order.** `axiom-agent-all.jar` now enables `Can-Retransform-Classes: true` and `AxiomAgent` registers `AxiomClassTransformer` with `canRetransform = inst.isRetransformClassesSupported()`. Because JVM transformer chaining runs non-retransform-capable transformers (`JaCoCo`'s `CoverageTransformer`) before retransform-capable transformers on initial class load, JaCoCo always sees the original uninstrumented `.class` bytes even when `-javaagent:axiom` precedes `-javaagent:jacoco`, avoiding class-id mismatches (`noMatch`) during coverage report analysis.
- **Regression tests:** Added `JacocoAgentOrderTest` (4 tests) exercising `Axiom only`, `JaCoCo then Axiom`, and `Axiom then JaCoCo` on Java 17 (Condy) and Java 8 (`$jacocoData`/`$jacocoInit()`) bytecode, verifying `0/2` unsealed and `0/2` selected on unchanged packed `.axb` snapshots, matched JaCoCo `.exec` coverage via `org.jacoco.core.analysis.Analyzer`, surgical selection on live method edits, conservative unsealing/tracking for real application `ClassLoader.loadClass(String, boolean)`, `Class.forName`, and `getResourceAsStream`, and nested Gradle TestKit runs with `axiom-shadow.init.gradle.kts` plus a `CommandLineArgumentProvider` JaCoCo agent with and without `--configuration-cache`.

---

## v0.7.1

### Ignore off-classpath JaCoCo copies and name conflicting loose class paths
- **Stop off-classpath JaCoCo and Android `.transforms` copies from invalidating unchanged test tasks ([#34](https://github.com/aglose/axiomatic/issues/34), [#35](https://github.com/aglose/axiomatic/pull/35)).** In v0.7.0, the repository walker excluded `/transforms/` and `/intermediates/asm_instrumented` but still visited `/.transforms/` and `/intermediates/jacoco_instrumented_classes/`. Adding or removing an off-classpath offline JaCoCo copy duplicated classes with distinct bytecode hashes, flipping `CBYTES` verification on unchanged runtime JARs and selecting whole test tasks. `AxiomCanonicalHasher`, `BytecodeSymbolGraph`, and `TaskEnvironments.isCoveredCompiledClassesDir` now exclude `/.transforms/`, `/intermediates/jacoco_instrumented`, `/intermediates/jacoco/`, and `/intermediates/runtime_app_classes`.
- **Manifest-aware off-classpath coverage filtering.** When `--manifest` is supplied to `snapshot` or `select`, `AxiomCanonicalHasher` detects synthetic JaCoCo markers (`$jacocoData` / `$jacocoInit`) during ASM hashing and drops off-classpath JaCoCo-instrumented duplicates of uninstrumented classes while retaining all manifest-covered compiled-class directories. Runtimes that actually load instrumented directories (`REPO_FULL_CONTENT` or on-classpath `REPO_CLASSES_DIR`) or package instrumented bytes inside a module JAR (`CBYTES`) stay conservatively tracked, and stale off-classpath copies never mask real edits.
- **Actionable `JAR_UNVERIFIED_BYTES` and `CLASSES_DIR_UNVERIFIED_BYTES` diagnostics.** `HashStats` now tracks per-class loose `.class` paths (`looseClassPaths`), and `TaskEnvironmentAnalysis` names the exact matched and conflicting/mismatched loose output paths (or reports when baseline conflicts cleared at HEAD) instead of printing a generic JAR-changed message.
- **Regression tests:** Added `JacocoCoverageCopiesTest` (7 tests) using `javac --release 17 -g:none`, JaCoCo 0.8.14 offline instrumentation (`OfflineInstrumentationAccessGenerator`), Axiom agent witness recording, and packed `.axb` stores covering both directions of off-classpath coverage changes, the Android `.transforms/` anonymous-class layout, the stale-copy real-change guard with a direct execution oracle, runtimes that genuinely execute instrumented directories or JARs, and multi-variant/classes-dir path diagnostics.

---

## v0.7.0

### Narrow Kotlin shared-JAR task invalidation, explain `TASK:` changes, and validate APKSim baselines
- **Narrow task-wide selection for generated Kotlin classes in shared module JARs ([#29](https://github.com/aglose/axiomatic/issues/29), [#31](https://github.com/aglose/axiomatic/pull/31)).** In v0.6.0, adding a Kotlin compiler-generated class (such as a `*Kt` file facade from the first `private const val` or an enclosed `SuspendLambda`/`Lambda` class) changed the consuming task's `TASK:` class-inventory fingerprint and selected every test in every consuming task. The full `TASK:` hash stays authoritative (keeping native Rust `select`, older v0.6.0 goldens, `TMEM:` unwitnessed members, and `MergeQueueVerifier` fail-closed), while `select` now narrows `REPO_MOD_JAR` inventory-only additions when every added class is verified as a private-const-only Kotlin file facade (`@Metadata(k=2)`) or an enclosed Kotlin lambda/coroutine (`@Metadata(k=3)`) that uniquely matches loose bytecode and passes shadowing, manifest (`Class-Path`/`Multi-Release`), scanner, `SVC:`, and `RES:` guards.
- **Compressed task-environment diagnostics (`TENV_TASK|`, `TENV_ENTRY|`).** `snapshot` stores prefix-compressed, DEFLATE+Base64URL chunked task and entry metadata (< 7.5 bytes per generated class across 5,632 classes) with bounded decode/expansion budgets. Default and `--verbose` `select` output now explains why each `TASK:` or `TASK_RES:` fingerprint changed — naming the changed JAR/directory, change category, added/removed class counts and samples, narrowing status, and how many tests were selected solely by `TASK:`.
- **Unfiltered v2 recorder capability (`rec_v: 2`) and hardened lookup/archive probes.** Narrowing requires every witness of the task to be recorded by an unfiltered v2 agent (`rec_v: 2`). Bytecode instrumentation now also covers `ClassLoader` subclass/interface `loadClass`/`findClass`/`resources`/`findResource*`, `MethodHandles.Lookup`, `MethodType.fromMethodDescriptorString`, `ConstantDesc.resolveConstantDesc`, `Module.getResourceAsStream`, `ZipFile`/`JarFile`/`ZipInputStream`/`FileSystems`/`URL`/`URLConnection` archive and metadata reads, NIO `Files`/`File`/`FileChannel`/`AsynchronousFileChannel`/`RandomAccessFile`/`FileSystemProvider` archive paths, reflective `Method.invoke` (declaring and runtime receiver) and `Constructor.newInstance`, and bounded deduplicated `LDC`/`invokedynamic` `Handle`/`ConstantDynamic` graphs without double-invoking custom overrides.
- **Faster, leaner clean selection and attribution.** Clean `select` hashes task class inventories without retaining per-class `TreeMap`s (`retainInventories=false`), reuses loose `.class` byte hashes computed by `AxiomCanonicalHasher`, and uses `TaskEnvironments.computeAttribution` in `attest` and `verify` to avoid redundant JAR hashing.
- **APKSim baseline validation, offline JUnit audit, and budgeted run planning ([#14](https://github.com/aglose/axiomatic/issues/14), [#26](https://github.com/aglose/axiomatic/issues/26), [#27](https://github.com/aglose/axiomatic/issues/27), [#28](https://github.com/aglose/axiomatic/issues/28), [#30](https://github.com/aglose/axiomatic/pull/30)).** Binds golden stores and APKSim recordings (plain and gzip) to base revision, target, and variant via SHA-256 while including new or unrecorded tests; verifies impact decisions offline against sharded JUnit XML reports with separate outcomes for misses, missing evidence, and ambiguous retries; adds required smoke tests and advisory case/time budgets while retaining the complete plan; and adds reproducible matched Gradle and Greenlight benchmarks on Element X Android. On a generated 10,000-test recording, optimization reduced median RSS from 255 to 100 MiB and wall time from 360 to 270 ms across three local runs with byte-identical output.
- **Proactive Kotlin selectivity and soundness-oracle test suite ([#32](https://github.com/aglose/axiomatic/pull/32)).** Runs hermetic Kotlin 2.2.0 compilation via an isolated compiler classpath in CI (no external `kotlinc` required), checks 13 real Kotlin edit scenarios across `:app` and `:featureB`, validates 240 before-and-after runtime oracle observations across 24 seeded scenarios, and enforces metadata size and clean-select inventory budgets across 5,632 classes.
- **Tested:** 383 `axiom-agent` JVM tests (0 skipped), 3 `axiom-dsl` tests, and 22 Rust CLI tests.

---

## v0.6.0

### Per-task runtime environments, task-membership discovery, and build-logic soundness
Found by the round-3 blind mutation study on Element X Android (v0.4.3): removing `|| project.file("src/test").exists()` from `androidResources.enable` in a convention plugin (`plugins/.../CommonExtension.kt`) dropped `generateDebugUnitTestStubRFile/R.jar` from 42 modules' test classpaths, failing 5 tests (`LoggedInEventProcessorTest` × 4, `ViewFilePresenterTest` × 1) while Axiom skipped all 5.
- **Per-task runtime environment atoms (`TASK:`, `TASK_RES:`) and `--manifest` on `snapshot`, `verify`, and `attest`.** `axiom snapshot --manifest <classpaths.tsv>` fingerprints each Gradle test task's ordered runtime classpath (canonical ZIP SHA-256 with a persistent content-addressed disk cache for external/transformed jars, ASM structural schema for repo `R.jar`, packaged class inventory plus unique-loose-match verification and full canonical `META-INF/MANIFEST.MF` for repo module jars/class dirs, and `unit_test_config_directory` manifest, sibling configs, and Robolectric `android_resource_apk`/`android_merged_assets`) alongside launch settings (heap, `forkEvery`, JDK `release`, system properties, JVM args and resolved `-javaagent:` jar, `includes`/`excludes`, `TestFilter`, JUnit/TestNG filters, and task environment overrides). `select` and `verify` fail closed when `--manifest` is omitted on a task-aware golden store.
- **Exact per-task witness attribution and strict JSON parsing.** The recording agent writes `task_dir` and `task_name` into every witness record, serializes multi-JVM witness appends with `FileChannel.lock()`, and hashes the module directory into witness filenames to avoid `:a:b` / `:a_b` and composite collisions. Witness loading uses a strict RFC-8259 JSON object parser that rejects malformed lines and duplicate keys, and preserves empty executions before merging records across flavors.
- **Per-method task membership (`TMEM:`) with native Rust parity.** Both `snapshot` and `select` (JVM and native Rust `select --current`) track runnable `(task, testId)` pairs with discovery hashes covering direct tests, inherited `@Test` methods from abstract bases/interfaces, `@Nested` classes (including under `exclude '**/*$*.class'` and diamond superclass chains), composed JUnit meta-annotations (`@Testable`, custom `@Tag`), and fail-closed `COND:` handling for `@EnabledIfEnvironmentVariable`/`@EnabledIf` tests. Removing includes/excludes/tags/engines/filters, adding a second task, or editing discovery annotations on an unwitnessed test schedules it.
- **Task-filtered runner execution and verified `<manifest>.env` overrides.** `axiomExportClasspath` exports `TestFilter`, JUnit 4/TestNG options, and task-configured environment overrides (writing only an opaque SHA-256 `envOverridesHash` to `classpaths.tsv` and the diff vs host env to an owner-only `0600` `<manifest>.env` sidecar so CI secrets are never written to manifests or golden stores). `axiom run` applies JUnit Platform `TagFilter` and `EngineFilter` (including `excludeEngines("junit-vintage")` on pure and mixed `@RunWith` classes), applies hash-verified `.env` overrides in forked workers, and fails closed if the sidecar is missing, stale, or conflicting.
- **Strict per-task `verify` and `merge-check` proofs.** `axiom verify` requires explicit tagged passing evidence for every task attributed to each skipped test and flags any failing unselected test (exit 2). `axiom attest` requires per-task passing evidence for every affected task, and `MergeQueueVerifier` forces merge-group reruns for newly established task memberships or changed `TASK:`/`TASK_RES:` environments in multi-PR batches and under main drift.
- **Canonical hashing and Stage 1 fixes.** Deterministic primitive-array annotation hashing eliminates the 66 spurious changed atoms seen on every unmodified Element X run; class-level annotations are hashed into `H:`; duplicate class variants aggregate deterministically; Android/Compose XML resources are parsed with a hardened DOM parser (preserving mixed-content whitespace, XML escaping, and attributes such as `<style parent>`) and include generated `resValues` XMLs; Stage 1 recognizes `pluginManagement { includeBuild(...) }` convention-plugin composites as global build config.
- **Measured on Element X Android (4,895 tests, 109 test tasks):** unchanged golden drops from 66 to **0 changed atoms** (1,734 RUN / 3,161 SKIP, 64.6% skipped); the `CommonExtension.kt` mutant (`a1f73b0f61a1`) produces 42 changed atoms and selects **all 5/5** previously missed tests (2,581 RUN / 2,367 SKIP); the Compose test-manifest drop (`4ea94ef50daa`) selects all 4,969 runnable tests (0 SKIP); transform-timestamp churn (`7cd0bf2e3f24`, `3325c10f11d2`) causes **0** spurious test runs.
- **Tested:** 320 `axiom-agent` JVM tests (including 35 new tests in `TaskEnvironmentsTest` and live Gradle TestKit tests with and without `--configuration-cache`), 3 `axiom-dsl` tests, and 21 Rust CLI tests.

---

## v0.5.0

### Every requested test id is accounted for, and the counts are per requested test
Reported in #23: a run's `tests executed` did not match the number of selected ids, and nothing said which ids made up the gap.
- **Counts changed (breaking for anything that parses them):** `N tests executed (P passed, F failed), S skipped` now counts requested tests, once per test task they run in. A parameterized test or a `@TestFactory` is one test however many invocations it has; before, each invocation counted. On a generated project of 3000 ids (4 Jupiter modules and 1 JUnit 4 module), v0.4.3 printed `3480 tests executed (3480 passed, 0 failed)`. v0.5.0 prints `2700 tests executed (2700 passed, 0 failed), 300 skipped` and `3000 requested ids: 2700 passed, 300 skipped; 0 unaccounted. 240 stand for more than one test execution`.
- **Skipped is not passed.** `@Disabled`, JUnit 4 `@Ignore` (on a method or a class) and tests stopped by a failed assumption are counted as skipped and fail nothing. Before, an ignored JUnit 4 test counted as passed.
- **One account line after the summary.** It says what became of each line of `--tests`: `passed`, `failed`, `skipped`, `aborted`, `covered_by_class` (the name is gone and the rest of its class ran in its place), `duplicate`, `other_lane`, `filtered_out`, `unmatched`, `invalid` or `unaccounted`. The outcomes add up to the number of requested ids.
- **`--reconcile-out <file>`** writes that account as TSV: one row per line of `--tests` with `id`, `outcome`, `tasks`, `invocations` and `detail`. It is also written when nothing matched. **`--strict-reconcile`** exits 1 if an id is `unmatched`, `invalid` or `unaccounted`, even with `--allow-unmatched`. `--metrics-out` gains `skipped=`, one `ids.<outcome>=` line per outcome and `invocations=`. The action's job summary shows them.
- **A requested test that cannot be shown to have run fails.** On the JUnit Platform the request is discovered before it runs. A method that is still there but is no test any more (its `@Test` was removed) used to vanish from the counts; now the rest of its class runs in its place, as for a renamed test. A stale unique id (its method is gone) used to make Jupiter fail the whole class with `failed to discover tests`; now it is treated as a gone name. A failure in `@BeforeAll`, `@AfterAll` or class initialization fails each requested test of the class. A gone name counts as covered only if a test that ran in its place passed. A worker that sends no outcome for a requested test fails it.
- **A Jupiter test in a class that also has JUnit 4 tests runs on the JUnit Platform.** This covers a class half migrated, or one that extends a JUnit 4 base class. Before, the whole class went to JUnit 4, which does not see the Jupiter test, and the test counted as a renamed test covered by its class: a failing Jupiter test passed. The vintage engine is kept out of that run, so it adds no failure of its own. A name that both halves have (an overload), and a gone name, run on both, and fail if either fails. A JUnit 4 test that a subclass overrides without annotations of its own still counts as a JUnit 4 test, as JUnit 4 runs it.
- **A row of a JUnit 4 parameterized test (`t[1]`) run by the vintage engine is that row,** not every row of its method, when its class goes through the JUnit Platform (another id of the class is a unique id).
- **Also found:** tests that are default methods of an interface are matched by name. A Kotlin name that contains `(` is no longer taken for another method that it starts with.
- **Cost:** on that 3000-id project, with 12 interleaved runs each, `exec` went from 883 to 919 ms forked (`--threads 4`) and from 878 to 911 ms in-process (`--threads 1`): about 4%, or about 11-12 µs per requested id. The tests there have empty bodies, so on real tests the share is smaller. Sampled CPU time in the runner is the same as before.

---

## v0.4.3

### A test task behind a bytecode transform gets its manifest row, and a row that cannot be written fails the export
Found by the same blind mutation study, on v0.4.0: a one-line change to a module's main code failed one of its tests under Gradle; axiom selected that test, but the PR job passed.
- **The miss:** the module applied a plugin that registers an AGP bytecode transform for its unit tests (`transformClassesWith`, as screenshot-test plugins do), so its test classes are read from the output of `transformDebugUnitTestClassesWithAsm`. `axiomExportClasspath` resolved each `Test` task's classpath while the configuration cache was stored, before that task had run; Gradle refuses to read such a value early, and the task's row was left out. `axiom run` warned that the selected tests were on no module classpath and exited 0 (v0.4.2 already made that exit 1 and `axiom select --manifest` exit 4).
- **Fix:** the export carries each `Test` task's classpath and test classes directories as file collections and resolves them when it runs, after `axiomPrepareTests` has built them, with or without the configuration cache. On the module that showed it, the manifest now has its row, `axiom run` runs the selected test and fails it as Gradle does, and passes on the unchanged code.
- **A row that still cannot be written fails `axiomExportClasspath`**, naming each test task and its error, instead of printing a line and leaving the row out. `-Daxiom.export.allowUnresolved=true` leaves those tasks out with a warning; `axiom select --manifest` and `axiom run` then still fail if a test they need is in one. A launch setting that cannot be read (working directory, JVM arguments, ...) is now reported on stderr too, instead of being dropped without a word.
- **Tests that no test task of their project runs are left out, as Gradle leaves them out.** With the row in place, `axiom run` ran test classes that the build excludes from its plain unit-test tasks (`exclude("ui/*.class")`, `exclude("**/screenshot/**")`: screenshot tests verified by a separate task) and failed on them. The export now writes each task's `exclude` patterns, and those of every other `Test` task of the project, into the launch column. A class file is left out only when its own path (nested classes included) is excluded by this task and by every other test task of the project, matched as Gradle matches (Ant patterns against the path in a test classes directory; an excluded directory excludes its contents). `axiom select --manifest` then leaves a selected test of it out with a note instead of exiting 4, and `axiom run` does not count it as on no classpath. When another test task may run the class, nothing changes: exit 4 and 1, as before. Include patterns and include/exclude specs (closures) are not exported: ignoring them can only run more than Gradle, never less. Manifests of older exports have no patterns and behave as before.
- **`axiom daemon-run` fails when a requested test is on no module classpath** (HTTP 500, exit 1), as `axiom run` does; it answered 200 and exited 0.
- **Tested** in nested Gradle builds of a generated project (Gradle TestKit): a plugin that routes test classes through a task output gets its row with the configuration cache stored, reused and off; the task's exclude patterns and those of its project's other test task reach the manifest; an unresolvable classpath fails the export, and is left out with a warning when allowed. The pattern matcher, nested classes, a class another task may run, `run` and `select` on an excluded class, and `daemon-run` have tests of their own.

---

## v0.4.2

### A PR job tests the PR's jars, and a test that cannot run fails the job
Found by a blind mutation study on an open-source Android app: in each case the selection was right, but the job still passed.
- **The PR job built only classes, but Android library tests run jars.** An Android library's unit tests load its main classes, and those of the libraries it depends on, from `runtime_library_classes_jar` (`bundleLibRuntimeToJarDebug`; `bundleAndroidMainClassesToRuntimeJar` for KMP), which `compile*UnitTestKotlin` does not rebuild. `axiom run` tested the last full build's classes, so a PR that broke a library's code could pass. The export init script now registers `axiomPrepareTests`, which builds every input of the exported `Test` tasks (runtime jars, R jars, Java resources, Robolectric config) without running them, and `axiomExportClasspath` depends on it. The action also runs it when `export-manifest: false`. On the mutant that showed it, `axiom run` now fails the same test Gradle does.
- **A selected test that nothing runs fails the job.** When a module's test classpath could not be resolved, `axiomExportClasspath` left out its row without a word, and `axiom run` warned that the tests on no classpath were not run, then exited 0. Now the export prints the task and the error. `axiom select --manifest` exits **4** if a selected test's class still exists at HEAD but is in no test task of the manifest; tests of classes deleted at HEAD are left out with a note. `axiom run` exits 1 when a requested test is on no module classpath (`--allow-unmatched` accepts it).
- **`snapshot`, `pack`, `verify`, `audit`, `delta` and `apply-delta` start the JVM with `-XX:MaxRAMPercentage=75`** instead of the default 25%. A 6.3 GB capture recorded with JVM isolation ran out of memory in `snapshot` and `pack` at the default heap.

---

## v0.4.1

### Where a job's time and memory go: `axiom phase`, a run timeline, failures when they happen ([#14](https://github.com/aglose/axiomatic/issues/14))
- **`axiom phase --name <step> -- <command>`** runs one step of a CI job unchanged and records its wall time, the resident memory of the job's processes by kind (Gradle daemon, Kotlin daemon, Gradle workers, axiom, axiom workers), what is still held when the step ends, and on Linux the memory cgroup's usage, high-water mark and OOM kills. `axiom phase report` prints the table (`--format markdown` for a job summary). It is the native binary: no JVM of its own.
- **`axiom run` prints a timeline** after its summary: when the first failure was final, when the normal workers were done, when the last heavy (ArchUnit) class was done, and what the worker JVMs cost. `--metrics-out <file>` writes the same numbers as `key=value` lines, with the lowest available memory and the cgroup peak. One `--lane all` run says what a fast-lane job and a heavy-lane job would each wait for.
- **Failures are printed when they are final** (`[axiom-runner] FAIL at 3.6 s: …`, the first 20), not only in the list at the end of the run.
- **A heavy class that nothing can run next to runs last.** With one worker, or when the heavy class's memory leaves no room for a normal worker, it used to start first and every other test waited for it. The run takes as long as before; on the generated project the other tests were done after 14.3 s instead of 37.7 s (one worker) and 7.3 s instead of 30.9 s (two).
- **GitHub Action:** every step is recorded (`compile`, `select`, `run`, `snapshot`, `pack`, `verify`) and the phase table and run timeline go to the job summary. New inputs `phase-log` and `job-summary`, new outputs `phase-log` and `run-metrics`. Its default version is v0.4.1; with an older `version` input, which has no `axiom phase`, the action runs as before.
- **Capture without `--rerun-tasks`:** the docs no longer pass it. The shadow init script already makes every `Test` task run again (checked on Gradle 8.14.2: every test task executed, none up to date or from the build cache, nothing recompiled); `--rerun-tasks` added a recompile of every module. The README capture command also lacked `axiomExportClasspath`.
- **Measured** on a generated project (`scripts/bench/`: 1,859 tests, 4 CPUs, 6 GiB, medians of 3 runs; see [Benchmarks](benchmarks.md)): the capture takes 37.0 s against 26.1 s for the plain Gradle test job (29.0 s with `-Daxiom.isolation=jvm`), snapshot and pack 0.4 s; a pull request against a store 11 changes behind runs 1.0 s longer than against a fresh one; two lanes have all results after 23.5 s instead of 37.8 s for the same runner time. Worker sizing and `--stop-build-daemons` defaults are unchanged: the numbers for each setting are in the benchmarks.

---

## v0.4.0

### Witnesses cover values computed earlier in the JVM, each test class recorded in a JVM of its own, `axiom audit`, and `verify` fails on missing results
- **Re-snapshot needed:** witnesses recorded by an older agent lack the dependencies below. Snapshot again from a full run captured with this version.
- **The miss:** an adopter's fault-injection study on v0.3.5 doubled the return value of one formula; eight tests failed and five of them were not selected. They read a table of values that a static initializer had built through a reference to the formula before those tests ran. `H:<class>` hashes a class's own `<clinit>`, not what the `<clinit>` calls, and that code had only been recorded for whichever test (or no test) initialized the class. Reproduced with Kotlin and JUnit 5 in both orders of the test classes: 6 of 12 failing tests were not selected before, 0 after.
- **The smallest form of it ([#11](https://github.com/aglose/axiomatic/issues/11)):** one JUnit 4 test initializes a class whose `static final` is set from a helper call, a later test only reads the field, and only the helper's return value changes. v0.3.5 selected the first test and skipped the reader, the only test that fails (`verify` exited 2). A test now runs this end to end: JUnit 4 tests in a forked JVM under the built agent, in both class orders, with readers in another class, a value two initializers away from the helper, and a control that stays skipped.
- **Static initializers:** what a `<clinit>` ran is recorded against the class, and every test that uses the class gets it, transitively. A use of a class is a use of its superclass and interfaces.
- **Code outside the test window:** the test instance's constructor and field initializers, `@BeforeAll` / `@BeforeClass`, class rules and parameter providers run before JUnit reports a start, and what they ran was dropped. It is now recorded for every test of the class (for every test of the JUnit Platform plan when test discovery ran it). Taints and lookups made there count too.
- **`by lazy`:** call sites of `kotlin.Lazy.getValue()` are bracketed; a test that reads an already computed value gets what the initializer ran, per lazy instance.
- **Memoized statics:** a test that reads a static field written outside a static initializer by an earlier test or fixture (a hand-written cache, a lazily created singleton) inherits that writer's witness.
- **Fail closed:** tests that overlap on different threads of one JVM (`CONCURRENT_TESTS`), a finish without a start (`TEST_START_NOT_SEEN`) and readers of a class whose initializer was still running when a test ended (`INITIALIZER_END_NOT_SEEN`) are `[UNSEALED]`. They used to get whatever the shared probes held.
- **Compose resources stay key-level:** the generated code that builds a resource object on first read records `R:compose:<key>` like the accessor does, so an initializer that reads a string does not make its readers depend on offsets that move with every string edit.
- **Measured on HomeSafe (3,679 tests):** 180 sampled tests were each run alone in a fresh JVM and compared with their witness from the shared Gradle run. Before, 177 of them ran code their witness did not have (21,638 atoms, 7,481 of them repository code). After, 22 atoms of repository code in 6 tests remain, all generated `kotlinx.serialization` methods whose result the library caches. Capture time is unchanged (24–28 s either way); witness files grow from 129 MB to 171 MB (320 to 468 atoms per test), and, still in one shared JVM (before the change below), a change to one method selects 0.57% of the suite on average instead of 0.38%.
- **`axiom audit`:** runs a sample of tests each alone in a fresh JVM with the recorder attached and compares with their recorded witness (`--manifest`, `--golden`, `--sample`, `--packages`, `--out`). Code a test ran alone that its witness lacks is a lost dependency; exit code 2 if there is any. On HomeSafe, 120 sampled tests in 16 s: 118 reported for a store recorded by v0.3.5, 3 for one recorded now in a shared JVM, 0 with one JVM per class (below).
- **One test JVM per test class while witnesses are recorded (`-Daxiom.isolation=class`, the default).** What the recorder above cannot follow: an entry an earlier test put in a map or pool that a singleton holds, a value cached inside a library Axiom does not instrument (the 3 remaining `kotlinx.serialization` findings on HomeSafe), a system property, state read through reflection.
- **How:** the capture init script runs each test class in a JVM of its own (`forkEvery = 1`, set while the tests run, so it wins over the build's own setting) and every witness also holds everything that ran earlier in that JVM: the class's fixtures and its earlier tests. A value a test reads was computed in that JVM, so its code is in the witness, however the value is held. If a JVM still runs a second class, the agent warns and keeps the earlier classes in later witnesses.
- **Cost, measured on HomeSafe (3,679 tests):** capture 25 s → 80 s; a change to one method selects 1.25% of the suite on average instead of 0.62% (46.0 tests instead of 22.9; median 23 instead of 7); 3 tests unsealed instead of 1 (a taint now reaches the later tests of its class); the packed store stays 4.9 MB. `axiom audit` of 120 sampled tests: 0 findings (3 with a shared JVM).
- **`-Daxiom.isolation=jvm`** keeps the build's forking and the previous witnesses: faster capture and fewer tests selected, with the gaps above. `axiom audit` measures them.
- **`axiomExportClasspath`** exports the build's own `forkEvery`, not the capture's, so `axiom run` forks as the build does.
- **Every HomeSafe test audited:** `axiom audit` of all 3,676 sealed tests (516 s, 6 at a time) against the class-isolated store found 8 tests and 14 atoms, none of them cached state. The two fixes below come from them.
- **Code a method creates without running it:** a test that ran a method now also depends on the lambdas, coroutine bodies, local and anonymous classes the method defines (`EnclosingMethod`) and the methods it makes references to (`invokedynamic` method handles), transitively. Whether that code runs inside the test's window is up to scheduling: in 5 of the 8 tests, a coroutine body ran after the test had ended or, in that capture, not at all. What such code calls is not added. On HomeSafe a one-method change then selects 1.27% of the suite instead of 1.25%.
- **Atoms with a comma:** a store wrote a test's atoms comma-separated, and a Kotlin test named with a comma (`` `a, b` ``) has a comma in its own `M:` and `TDECL:` atoms. They were split in two, so a change to that test's body did not select it (the other 3 of the 8). `%` and `,` in an atom are now percent-encoded in `.axg` stores, which say `#AXIOM-GOLDEN-V2`; stores without either character read as before.
- **A second audit of every test, after both fixes:** the 8 tests are complete; 2 others ran code their witness lacks (15 atoms). Each took a retry or fallback branch alone that its capture had not taken, and neither did in the first audit: which branch a test takes can depend on timing. A witness holds what its capture ran. To union several runs, snapshot a directory that holds the witnesses of several captures, or `axiom audit`'s `witness/` folder.
- **Found by review:**
  - a hit a thread set just after its test ended, or just after the next test began, was lost; it now goes to the gap or to the test it ran in;
  - an initializer that wrote another class's static field was not reported as that field's writer;
  - a static field read through a subclass (`Sub.FIELD` declared in `Base`) was recorded against the subclass;
  - a `by lazy` whose initializer had not finished when its test ended was not followed;
  - a capture that another thread was running exempted this thread's static writes;
  - the generated Compose code that builds a drawable or font resource was recorded as a key (`R:compose:`), like a string's; only strings are now;
  - with `-Daxiom.isolation=jvm`, a JUnit Platform plan with `junit.jupiter.execution.parallel.enabled` now marks every witness `CONCURRENT_TESTS`;
  - the build's `forkEvery` is kept per project directory, so two builds of a composite that both have `:app:test` no longer share it;
  - `-Daxiom.packages` with more than one comma-separated prefix recorded only the first;
  - `axiom audit` exits 1, not 0, when it compared no test or not every test asked for.
- **`axiom verify` needs a result for every skipped test ([#12](https://github.com/aglose/axiomatic/pull/12)):** a missing witness file or a partial run used to pass, and the summary counted every skipped test as checked. Missing results now exit 1 and up to ten of their ids are listed; a skipped test that failed still exits 2, even when a retry passed. Verification reads only outcomes: on a synthetic check of 10,000 skipped tests, 0.70 s → 0.23 s and peak RSS 417 → 108 MiB.
- **README:** the witness-capture command passes `-Daxiom.home` ([#10](https://github.com/aglose/axiomatic/pull/10)).

---

## v0.3.5

### Workers sized after the daemons' memory is back, and Mockito misuse reports that name the test that made them
- **`--stop-build-daemons` waits for the memory:** a stopped daemon counted as gone as soon as its main thread was a zombie, while its other threads, and with them its heap, were still exiting. Workers were then sized on memory that was not back yet (an adopter saw "17.3 GiB -> 17.4 GiB" on some runs and "26.7 GiB -> 43.1 GiB" on others). A zombie now counts as gone only when it has one thread left. In a Linux container with a 4 GiB JVM under a 7 GiB limit, available memory after the stop went from 3.0–3.2 GiB to 6.98 GiB, for about 90 ms more wait.
- **`[test misuses Mockito]`:** Mockito reports an unfinished `verify(mock)`, a matcher used outside stubbing or verification, or an unfinished stubbing at the next Mockito call on the thread, so the test that fails is usually the one after the misuse. Such a failure is now labelled with where the misuse is: in this test, in another test of the run ("is in test FooTest#b at FooTest.kt:14, which ran before this one in the same JVM (or this test called it)"), or only the location when that cannot be proven (setup, a helper, an inherited test, any JUnit Platform failure, whose id is a display name). A test is named only for JUnit 4 failures, whose text confirms the test's own name. Kotlin and Java lambdas and nested classes count as the test they are written in. A note lists the lines to fix. The failure still counts: a Gradle run fails the same way unless it retries the failed test alone.

---

## v0.3.4

### ArchUnit off the critical path, fail-closed build status, PR pilot job, and memory diagnostics
- **Faster heavy (ArchUnit) worker:** heavy workers run the JVM's default collector with no small `-Xms`, as a Gradle test JVM does, instead of SerialGC with `-Xms64m`. Importing 81k classes on a 4g heap took 71 s before and 25–36 s after, with GC time down from 46 s to 3–4 s (measured on macOS; not yet confirmed on Linux runners). ArchUnit classes always run on the heavy worker, whose heap grows up to 8g into the memory the normal workers leave. Each heavy class reports wall time, GC time and peak heap.
- **Lanes:** `run --lane all|fast|heavy` runs normal and ArchUnit tests as separate jobs; `select --manifest` names the heavy classes and `--heavy-out` writes their tests to a file.
- **Fail closed on a broken build:** the new `axiom-build-status.init.gradle.kts` (configuration-cache safe, checked on Gradle 8.14.2 and 9.9.3) writes a build stamp. `select` and `run` take `--build-status` and refuse with exit 3 when the stamp is missing or any task failed. `run --tests ALL` with no usable golden store now fails instead of running nothing and exiting 0. `axiom path build-status-init` prints the script's path.
- **PR pilot job:** `action.yml` has a `pr` mode (compile with the stamp, select, run, failing closed); its default version is v0.3.4.
- **Memory:** `run --stop-build-daemons` stops only the same user's build daemons in the same cgroup, never a build axiom runs inside. A memory line every 30 s (`--memory-log-seconds`), cgroup OOM kills and peak memory at the end, and a hard cap with `--memory-budget`. The coordinator now reads only the test table of the golden store: on a 3,679-test suite its RSS drops from 477 MB to 110 MB with `.axg` and from 170 MB to 114 MB with `.axb`, and setup is about 130 ms faster.
- **Daemon loader leak fixed:** a class loader evicted from a daemon thread's cache stayed referenced, so the daemon kept every module it had run.
- **Clearer failures:** every FAIL line says how it failed (alone, in a shared JVM and again alone, not retried, worker died), the isolated-retry budget scales with the run, and a worker JVM that cannot start is reported as "did not run", not as a crash.
- **Release plumbing:** `release.yml` regenerates `Formula/axiom.rb` on each tag and never moves it to an older version.

---

## v0.3.3

### Gradle-faithful per-module workers, faster `select`/`snapshot`, and Gradle filter CC reuse
- **Gradle-faithful per-module workers:** every worker JVM now serves one manifest row (one Gradle `Test` task) with the task's working directory as the process CWD, the task's test runtime classpath on the application `-cp` (Axiom's worker classes extracted and placed last), and the task's JVM arguments and system properties passed on the command line (keeping Mockito-style agents while dropping JaCoCo/debug agents). Fixes ArchUnit freeze stores, `ClassLoader.getSystemResource`, `java.class.path` scans, and relative-path fixtures without mutating `user.dir`.
- **Lower worker memory & live memory governor:** workers start with `-Xms` capped at `64m`, `-XX:-UsePerfData`, and `-XX:+UseSerialGC` (unless the Gradle task or `--worker-jvm-args` selects another GC), cutting peak RSS by 38–41% across multi-module suites. A live memory governor on Linux pauses/preempts normal workers under memory pressure and budgets headroom for running Gradle/Kotlin daemons.
- **Test discovery & composite-build fixes:** JUnit 4 classes with `@RunWith` and no `@Test` methods (such as ArchUnit classes) and JUnit 3 `TestCase` subclasses are now dispatched properly; stale JUnit Platform unique IDs fall back to running their class with a note instead of being dropped silently; classes execute in Gradle's scan order; duplicate class names across modules and flavor/included-build rows no longer overwrite each other in the manifest.
- **2.4–3.7× faster `axiom select` and faster `snapshot`:** repository hashing runs in parallel across cores concurrently with golden store loading, `AxiomBinaryStore` uses a compact streaming/array-based representation, `AtomDiff` diffs sorted atom tables in parallel, selection scans only changed atoms instead of building a full inverted index, and witness files are parsed in parallel while reusing the repository walk for dynamic atoms. Outputs remain byte-for-byte identical.
- **Configuration-cache reuse in `axiom-filter.init.gradle.kts`:** the selection file is read via a `ValueSource` at execution time so updating the selection file at the same path reuses Gradle's configuration cache (verified on Gradle 8.14.2 and 9.7.0–9.9.3). An existing empty selection file now skips all test tasks instead of running unfiltered.
- **Manifest:** `axiom-export.init.gradle.kts` writes a seventh column with per-task launch metadata (working directory, toolchain `javaExecutable`, JVM args, `forkEvery`, `tmpDir`). Older manifests still load.

---

## v0.3.2

### Heavy classes, JUnit 4 display names, memory reserve, and exact `ServiceLoader` lookups
- **Classes that need a large heap no longer kill their worker:** a class that uses ArchUnit runs alone on a worker with the heavy heap (`--heavy-heap`, default `4g`, or the module's Gradle `maxHeapSize` if that is larger) instead of dying twice in a 1 GB worker. Any other class that kills a normal worker on its own is retried there too. The memory is not set aside: normal workers stop at their next chunk boundary while the heavy class runs. A worker's exit code is now part of the log and of the failure (`exit code 3: out of memory with -Xmx1g`).
- **JUnit 4 tests whose display name is not their method name:** JUnitParams `@TestCaseName` (and the 1.0.x `[0] 1, 2 (method)` format) reported `No tests found matching`. The runner now finds such tests through the runner's own description tree. A name that no longer exists (an edited parameter row, a name with a hash code in it) is checked by running every test of its method. In the Gradle filter file such tests select their whole class, because Gradle would silently drop a pattern built from the display name.
- **Memory reserve:** workers are sized from the available memory minus a reserve (15%, at least 2 GiB; `--memory-reserve`) for Gradle and Kotlin daemons that are still alive. `axiom run` prints the lowest available memory it saw during the run.
- **`ServiceLoader.load` is an exact lookup:** it records which `META-INF/services` files the loader saw. Providers from libraries are trusted like library code, hand-written registrations are tracked through their source file, and a new registration anywhere in the repository (including one generated by an annotation processor) reselects the test. Only a registration file that was itself generated when the test ran keeps the test unsealed (`SERVICE_FILE_GENERATED`). Re-record goldens to benefit.
- **Manifest:** `axiom-export.init.gradle.kts` writes a sixth column, the test task's max heap. Older five-column manifests still load.

---

## v0.3.1

### Runner false failures, memory-aware workers, and exact lookups for the unsealed floor
- **Fixed `IllegalAccessException` on JUnit Platform:** the runner calls `Launcher` and `TestExecutionSummary` through their public interfaces instead of `SessionPerRequestLauncher`. Methods are selected by reflection, so parameterized tests work. Container failures now count, and a run that discovers no tests fails closed.
- **Exact test names everywhere:** test ids are no longer trimmed or split on commas inside names. This applies to `axiom run`, the forked workers, the daemon's `/run`, and `axiom-filter.init.gradle.kts`, which in v0.3.0 could drop a failing test whose name ends in a space. Parameterized names are wildcarded in the Gradle filter.
- **No more JUnit 4 `No tests found matching`:** each class runs in a single filter pass, and JUnitParams rows and stale ids get their own result instead of `initializationError`.
- **Workers sized by memory:** worker count and `-Xmx` come from the cgroup v1/v2 limit or `/proc/meminfo`. The heap drops from 2g to 1g before the worker count is reduced. New flags: `--worker-heap` and `--trace`. Workers run with `-XX:+ExitOnOutOfMemoryError`.
- **Faster, crash-tolerant scheduling:** chunks are balanced by time and stay on one module. A chunk whose worker died is retried once per class, and a class that kills its worker twice is reported by name. HomeSafe (3,679 tests) drops from 22 s to 9.8 s.
- **Exact lookups replace blanket taints:** `Class.forName`, `getResource*`/`getSystemResource*` and file reads are recorded per test and resolved at snapshot time into class-shape, `FILE:` or `RES:` atoms, so the test reruns only when what it looked up changes. This includes Kotlin `File.readText`, which v0.3.0 did not track at all. `ServiceLoader` and `System.getenv` still unseal. Re-record goldens to benefit.
- **Unsealed-floor report:** `axiom snapshot` prints the unsealed tests, their reasons and the top call sites; `--unsealed-out` writes them to a TSV. `axiom select --gradle-filter-out` reports how many test tasks run only for always-run tests.

---

## v0.3.0

### Scalable Forked Worker Runner, JUnit Platform / ArchUnit Support, & CC-Compliant Gradle Filtering
- **Fixed `axiom-export.init.gradle.kts` empty classpaths on AGP 9:** Evaluates `t.classpath.files` and `t.systemProperties` inside an `@Input ListProperty<String>` provider resolved after AGP finishes configuring `Test` tasks — 100% Configuration Cache & Isolated Projects compliant (verified `494–523` real AGP classpath entries per module, `656 ms` CC reuse).
- **Re-architected `AxiomRunner` with Parallel Forked Worker JVMs (`AxiomWorkerMain`):** Multi-module, Robolectric, and large suites now run across persistent forked worker JVMs with independent `System.getProperties()` (eliminating global `SYSPROP_LOCK` serialization), at most **1 active `URLClassLoader`** per worker (closed immediately on module switch), and automatic worker recycling every 12 chunks to eliminate HotSpot JIT Code Cache exhaustion on 300+ module / 30,000+ test monorepos.
- **Full JUnit Platform Launcher & ArchUnit Support:** Dispatches JUnit 5, ArchUnit `@ArchTest` fields (`FieldSource`), and `[engine:...]` JUnit Platform unique IDs via `org.junit.platform.launcher.core.LauncherFactory` instead of dropping unique IDs or throwing `NoSuchMethodException`.
- **Fail-Closed `axiom run` Guard:** Exits non-zero when tests are requested but `0` match any classpath in the manifest (preventing empty manifests from passing CI silently).
- **Official Gradle-Native Filter Init Script (`axiom-filter.init.gradle.kts` / `axiom path filter-init`):** Method-level `includeTestsMatching` + configuration-time `enabled = false` skipping of unaffected modules, 100% Configuration Cache & Isolated Projects compliant, fed directly by `axiom select --manifest ... --gradle-filter-out ...`.
- **Automatic Composite Prefix Stripping in Stage-1 & `replay`:** Automatically strips leading composite directory prefixes (`git rev-parse --show-prefix`) when `--repo` points at a sub-composite while diffs come from the monorepo root.
- **Tightened `--target android` Filter:** Excludes only Gradle KMP non-Android output prefixes (`/build/classes/kotlin/js/`, `/build/classes/kotlin/native/`, etc.) so Java/Kotlin packages containing `/js/` or `/native/` are never excluded.

---

## v0.2.1

### Large-Monorepo Trial Fixes (`home` 672-module / 31,571-test evaluation)
- **Fixed `--target android` silent `.class` filtering:** Inverted `--target android` to accept all flavored Android variants (`homeDebug`, `prodDebug`), AGP 9 `built_in_kotlinc`, and pure Java/JVM class directories while excluding non-Android KMP targets (`desktop`/`ios`/`js`/`wasm`/`native`). Added `.class` file counts and `--repo` mismatch warnings on `snapshot` & `select`.
- **Fixed `.axd` (`194 MB → <50 KB`) & `.axp` (`145 MB → <50 KB`) bloat:** Ignored `durationUs` timing jitter in `AxiomBinaryStore.computeDelta`, added dictionary + delta-varint encoding (`AXD2`) to `.axd`, and GZIP-compressed `.axp` attestations (backward-compatible reader).
- **Fixed `axiom run` child-JVM hang:** Disabled unbounded child-JVM CWD retries by default (opt-in via `--retry-cwd`, capped with a 15 s timeout and single-module manifest) and parallelized `indexClassesToModules`.
- **Fixed Stage-1 leaf `build.gradle.kts` over-invalidation:** Scoped module-owned `build.gradle(.kts)` edits to that module + reverse dependents (only root/composite build config is global), and merged sub-composite `axiomExportGraph` paths by normalized module directory.
- **Fixed Gradle 9.7+ Configuration Cache & Isolated Projects in `axiom-export` & `axiom-graph`:** Replaced execution-time `provider { project... }` lambdas with typed `DefaultTask` subclasses using `ListProperty`/`SetProperty` inputs (zero `Project` captures) and added `*DebugUnitTest` flavor matching.
- **Static `musl` Linux CLI binary:** Eliminates `GLIBC_2.39 not found` on Ubuntu 22.04 and older Linux CI runners.
- **Honest `replay` unsealed floor & `apksim-select --strict-build-files`:** Included `[UNSEALED]` tests in `axiom replay` candidate counts and added explicit `--strict-build-files` policy on `axiom apksim-select`.

---

## v0.2.0

### Stage-1 Graph Export, Robolectric Runner, CI Action, & `apksim` Bridge
- **Exact Gradle Dependency Graph Export (`axiom-graph.init.gradle.kts`):** Added a stateless, Gradle 9.x Isolated Projects & Configuration Cache compliant `axiomExportGraph` init script (`axiom path graph-init`) and `--graph <tsv>` support on `axiom stage1` / `axiom replay` to capture hidden `ProjectDependency` edges from compiled binary convention plugins.
- **First-Class Robolectric Execution in `AxiomRunner`:** Extended `axiom-export.init.gradle.kts` with a backward-compatible 5th TSV column exporting base64-encoded `testTask.systemProperties`, and updated `AxiomRunner` to apply/restore per-module `systemProperties` safely around `@RunWith(RobolectricTestRunner/AndroidJUnit4)` and Android unit tests.
- **Atomic `.axd` Delta CLI, `.axp` Attestations, & Turnkey GitHub Action:** Added `axiom delta`, `axiom apply-delta`, and `axiom attest` commands plus a composite GitHub Action (`action.yml`) supporting `mode: install | shadow | select | update-golden | merge-check`.
- **`apksim` UI Test Selection Bridge (`axiom apksim-select`):** Intersects `apksim`'s gzipped `deps.json.gz` with Axiom's canonical bytecode & resource diff to emit collapsed `-e class` arguments while skipping comment-only edits and unrelated classes in shared files.

---

## v0.1.1

### Soundness Hardening
- **Cached `<clinit>` & `GETSTATIC` tracking:** Folded `<clinit>` bytecode hash and static field declarations into `H:<Class>` and emitted `H:<owner>` probes on `GETSTATIC` and every non-trampoline method entry — preventing false skips when `<clinit>` ran in an earlier test in the same worker JVM.
- **Automatic `NEW_TEST` discovery:** Added `TDECL:<fqcn>#<method>` atoms for JUnit 4, JUnit 5, parameterized, and `kotlin.test` annotations so newly added or renamed tests in a PR are automatically scheduled.
- **External I/O, env, & raw asset hooks:** Added `[UNSEALED]` taint hooks for `Class.getResource*`, `System.getenv`, `Files.read*`/`newInputStream`/`newBufferedReader`, and `FileInputStream`/`FileReader`, plus `res/raw/*`, `assets/*`, and `composeResources/files/*` hashing into `ENV:robolectric`.
- **50-Mutation Ground-Truth Audit:** Verified **499 / 499** actual test failures caught (`100.00%` recall, **`0` false negatives**) across **183,950** real test executions across all 9 HomeSafe modules (`98.8%` avg suite skipped).

### Bug Fixes & CLI Polish
- Fixed `AxiomBinaryStore.toGoldenStore()` so witness-only third-party JAR atoms (`hash == ""`) no longer pollute canonical atom diffs when selecting from `.axb`.
- Routed `axiom select --repo ... --golden <store.axb> [--out <file>]` cleanly from the native Rust CLI to `AxiomMain`, and added `--out` file output support.
- Added `-Daxiom.witness.dir` and `-Daxiom.export.file` aliases to the Gradle init scripts.

---

## v0.1.0

Initial public release of Axiom:

- **Stage-1 Out-of-Band Pre-Compile Planner** supporting single-root and rootless multi-composite Gradle builds, `TYPESAFE_PROJECT_ACCESSORS`, multi-line `include(...)`, and dynamic `eachFile` module discovery.
- **Bytecode Witness Engine** (`axiom-boot` + shaded `axiom-agent-all.jar`) with JUnit 4, JUnit 5, and Robolectric 4.x `SandboxClassLoader` auto-hooks and per-key Compose/Android XML resource tracking.
- **Gradle 9.x Isolated Projects & Configuration Cache compliant init scripts** (`axiom-shadow.init.gradle.kts`, `axiom-export.init.gradle.kts`).
- **Compact `.axb` binary store & `.axd` commit deltas**, **`AxiomRunner`** (isolated per-worker `URLClassLoader` pools + LPT sharding), **`AxiomDaemon`**, **`CommitReplayOracle`**, **`MergeQueueVerifier`**, **`axiom-dsl`**, and **native Rust CLI** distributed via `aglose/homebrew-tap`.
