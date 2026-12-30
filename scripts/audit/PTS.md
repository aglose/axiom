# Compare Axiomatic and Develocity PTS on a private project

For JVM unit tests on Gradle. Everything runs on the machine that has the project and the Develocity access. **Only `share.json` may leave it.** That file is built from numbers, fixed words and tool versions: no class, file, task, module or commit names, no paths, no logs, no code. The plan and the work directory do name them.

It has been tried with a stand-in for PTS, not with a Develocity server.

## 1. Set up

- Install Axiomatic v0.15.0 or newer (only it has the one-build arm. v0.13.0 to v0.14.0 run every test on a build with the Develocity plugin, and v0.14.1 runs a whole task for an edited class that no test uses) and check out this repository at the commit you were given. Put both outside the project. Python 3.9 or newer and Git are needed.
- Set `ANDROID_HOME` for an Android project: the audit works in its own clone, which has no `local.properties`.
- PTS must be enabled on the server and have history for these tests. Write down how many weeks.
- Stop other heavy work and keep the laptop on power.

Before anything else, open the PTS simulator in Develocity and write down the predicted savings and failures for each profile. It costs nothing and is based on far more builds than this test.

## 2. Pick the changes

```bash
AX=/path/to/axiomatic; OUT=$HOME/pts-comparison; mkdir -p "$OUT"
python3 $AX/scripts/audit/pts.py plan --repo /path/to/project --base origin/main --count 30 \
  --tasks :app:testDebugUnitTest,:lib:testDebugUnitTest \
  --compile :app:compileDebugUnitTestSources,:lib:compileDebugUnitTestSources \
  --target android --out "$OUT/plan.json"
```

Omit `--target` for a plain JVM project. `--base` should be a commit that CI has built. Name test tasks that must stay out in `--exclude`.

Each change takes one past commit back and keeps the tests of today. The size of the change is real, and tests written for that commit can fail. If they no longer compile, the tests are taken back too. Replaying old commits as they were would be unfair: CI ran those inputs, and PTS can skip a test that already passed with the same inputs. A module that has not changed since the commit can still match an old build, so look for that in the first scans.

## 3. Try three changes

```bash
cd "$OUT"
PTS='./gradlew -I "$AXIOM_AUDIT_INIT" --console=plain --no-build-cache --continue -Dpts.enabled=true -Dpts.profile=STANDARD :app:testDebugUnitTest :lib:testDebugUnitTest'
python3 $AX/scripts/audit/audit.py plan.json --work "$OUT/try" --changes --only control-1,change-001,change-002,change-003,control-2 \
  --arms full,axiom-gradle,axiom-single --third pts "$PTS"
python3 $AX/scripts/audit/pts.py share --work "$OUT/try" --plan plan.json --out "$OUT/try.json"
```

Use the same tasks as in the plan. If the build turns PTS on in another way, use that. The full, capture and compile runs pass `--no-scan` so that PTS cannot learn their results first. Do not remove it.

Check before going on:

- `control-1` changes nothing, and `share` should call it clean. If it selects more than the tests that always run, find out why first.
- `control-2` changes nothing either, but builds everything again. What it selects comes from outputs that differ with every build, such as a date in the manifest of a jar. A change that builds the same outputs again selects those tests too. It runs last, because its outputs would otherwise be mistaken for a part of the changes. It takes a full build without the cache, and its times mean nothing. Leave it out with `--only` if that is too much.
- `selected by` says why, each test counted once:
  - `code-change`, `file-or-resource-change`: the test was recorded to use what changed.
  - `untraced-class`: a class changed that no recorded test uses, and nothing proves that no test JVM loaded it, so every test of its task runs.
  - `task-wide`: something changed for a whole test task, such as a jar or the list of its classes. The lines per test task say what.
  - `never-recorded`: a class changed in a package that Axiomatic does not record, so everything runs.
- `share` does not say `PTS not confirmed`. If it does, read `try/logs/change-001/pts.log`. PTS may have been off, unsupported or without data. If it did select and only words it differently, `PTS_LINE` in `pts.py` has to change.
- The build scan of the PTS run shows a selection with reasons, and not "already passed for the same inputs".
- PTS selects as many classes without `-I "$AXIOM_AUDIT_INIT"` as with it. That script adds a listener to the test tasks.
- Axiomatic does not fall back every time. `try/report.json` has the reason.

## 4. Run all of them

The same commands with `--work "$OUT/all"`, without `--only`. Each change costs one compilation and four test runs, so 30 changes can take a night. Do not change settings halfway, and do not leave out changes afterwards. For another profile use a new plan or accept that PTS has seen these inputs.

## 5. Share

```bash
python3 $AX/scripts/audit/pts.py share --work "$OUT/all" --plan plan.json --out "$OUT/share.json"
```

Read `share.json`, then send only that, the weeks of history and the numbers from the simulator. Do not send the terminal output or an error of either script, or anything else in `$OUT`.

What the numbers do tell: how many tests there are, how long they take, how often they fail or are flaky, how large the changes were, and the versions of Axiomatic, Gradle and Java. Check that your employer agrees to that.

## Whole pull request builds

`audit.py` compiles first and times only what follows. `pr.py` times what a pull request waits for: one build per tool that compiles, selects and tests. It does everything in one command.

```bash
python3 $AX/scripts/audit/pr.py plan.json --work "$OUT/pr" --only change-001,change-002 \
  --pts './gradlew -I "$AXIOM_AUDIT_INIT" --console=plain --no-build-cache --continue -Dpts.enabled=true -Dpts.profile=STANDARD :app:testDebugUnitTest :lib:testDebugUnitTest'
```

It clones the project, records a baseline and builds the unchanged project once per tool. It stops there if Axiomatic or PTS did not select, so a wrong command costs minutes and not a night. Then it builds every change once per tool, in changing order, and restores the sources, build outputs and configuration cache before each build. Without `--only` it takes all changes of the plan. `$OUT/pr/share.json` has the result and is checked like the one of `pts.py share`: only that file may leave the machine. Exit 0 means that nothing went wrong, 1 that `problems` in the file says what did, 2 that Axiomatic missed a failure.

If a build breaks before the comparison starts, `stopped` says in which `step`, with fixed words for the likely `causes`. The terminal shows Gradle's own message. That one stays on the machine. The builds run in a clone, which has only what Git has: the script adds the `local.properties` of the checkout in the plan if Git ignores that file, and takes the SDK from it if `ANDROID_HOME` is not set.

| Field | Meaning |
|---|---|
| `ms` | time of the whole build, compilation included. `compileMs` of the change is a build that only compiles: no tool can be faster |
| `selectStartMs`, `selectEndMs`, `firstTestMs`, `lastTestMs`, `lastOtherTaskMs` | when these happened, from the start of the command. `lastOtherTaskMs` is the end of the last task that neither tests nor selects |
| `otherTasksMs`, `testTasksMs` | the time of all such tasks added up, so more than `ms` if they ran in parallel |
| `slowestTestTasks` | the three longest test tasks |
| `overlap` | tests that both tools ran, only one, or none, and how long these take in the full run |
| `why.selectedBecause`, `why.tasks` | as in the table below |
| `why.atomKinds` | selected tests that name this kind of change. A test can name several, and only its first three reasons count |
| `why.topAtoms` | how many selected tests name the same single change, for the five largest. Its kind only |
| `baseline.modules` | tests and test time per test task, largest first |

## Reading the result

The audit compiles and runs a separate selection before timing the arms. The fields `axiomSelected`, `axiomSelectMs`, `axiomFallback` and `why` describe that separate selection. Use each arm’s own `ran`, `missed` and `exit` to check what happened in that build. The table excludes inconclusive steps. To measure total PR time, separately time each build starting from equivalent changed sources and build outputs, including compilation.

Outside `audit.py`, give every arm its own configuration cache entry. Gradle keeps one entry per list of tasks, and arms that run the same tasks with other init scripts replace each other's. Set `GRADLE_OPTS=-Dorg.gradle.configuration-cache.entries-per-key=8` for all of them, as the audit does, and name `:axiomSelect` before the test tasks of the one-build arm. Run each arm once on the unchanged project to store its entry before timing. Arms with the same tasks and scripts, such as the full run and PTS, still share an entry: after a change to the build itself, only the first of them pays for configuring.

| Field | Meaning |
|---|---|
| `ms` | time of the arm. For Axiomatic it includes export and selection, and the full run after a fallback. Compilation is in no arm |
| `axiom-single`, `axiom-gradle` | Each makes its own selection. `axiom-single` selects and tests in one Gradle build, as a pull request would (v0.15.0 or newer). `axiom-gradle` starts a second build for the tests. The table shows a separate row and totals for each mode |
| `ran`, `workMs` | tests that ran, and how long those take in the full run. Compares the selections without the noise of a laptop |
| `cacheReused` | whether Gradle took the build of this arm from its configuration cache. Compare times only between arms where this is the same. `false` for all arms if the project does not use that cache |
| `missed` | failures of the full run that this arm did not see. PTS has a chance of missing some by design. For Axiomatic each one is a bug |
| `incomplete` | The run timed out, ended abnormally or lacked evidence of execution. The table excludes affected comparisons from the totals |
| `baseline.unsealed` | why tests run for every change. A test can have several reasons |
| `why.selectedBecause` | selected tests by reason. Each test counts once, code first, so these add up to `axiomSelected`. `null` if they do not |
| `why.tasks` | one entry per changed test task, without its name: how many tests ran only because of it, the first thing that kept the selector from narrowing it (`blocker`), and all that changed |
| `why.launchDiffers` | which settings of the test JVMs differ from the baseline, without their values. `declaredInputs` are the inputs that the build adds to its test tasks |
| order in `arms` | the order in which they ran. The first Gradle run after a compilation can pay for work that the others reuse |
| `axiomAlways` | tests selected only because Axiomatic runs them for every change. Others of that sort may also have a reason in the change. The control shows them all: their inputs are not fully tracked |
| `baseline.captureMs` | what recording costs. PTS has no such cost |

Reverted commits fail more often than ordinary pull requests, so the failure counts compare the tools but say nothing about how often either would miss one in daily work.

## Android device tests later

This covers unit tests only. Develocity documents that PTS does not support most Android device tests, so an APKSim comparison probably has to be against the full suite or the present way of selecting. See [private-comparison.md](../../docs/private-comparison.md).
