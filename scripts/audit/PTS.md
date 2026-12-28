# Compare Axiomatic and Develocity PTS on a private project

For JVM unit tests on Gradle. Everything runs on the machine that has the project and the Develocity access. **Only `share.json` may leave it.** That file is built from numbers, fixed words and tool versions: no class, file, task, module or commit names, no paths, no logs, no code. The plan and the work directory do name them.

It has been tried with a stand-in for PTS, not with a Develocity server.

## 1. Set up

- Install Axiomatic v0.14.0 or newer and check out this repository at the commit you were given. Put both outside the project. Python 3.9 or newer and Git are needed.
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
python3 $AX/scripts/audit/audit.py plan.json --work "$OUT/try" --changes --only change-000,change-001,change-002,change-003 \
  --arms full,axiom-gradle --third pts "$PTS"
python3 $AX/scripts/audit/pts.py share --work "$OUT/try" --plan plan.json --out "$OUT/try.json"
```

Use the same tasks as in the plan. If the build turns PTS on in another way, use that. The full, capture and compile runs pass `--no-scan` so that PTS cannot learn their results first. Do not remove it.

Check before going on:

- `change-000` changes nothing. Axiomatic should select no more there than the tests it always runs. If it selects more, something in the build differs between two identical runs, and every later number is wrong.
- `selected by` says why. Many tests `only by TASK` mean that a whole test task was invalidated, not that the edit reaches them. The names after it say what changed in the task.
- `share` does not say `PTS not confirmed`. If it does, read `try/logs/change-001/pts.log`. PTS may have been off, unsupported or without data. If it did select and only words it differently, `PTS_LINE` in `pts.py` has to change.
- The build scan of the PTS run shows a selection with reasons, and not "already passed for the same inputs".
- PTS selects as many classes without `-I "$AXIOM_AUDIT_INIT"` as with it. That script adds a listener to the test tasks.
- Axiomatic does not fall back every time. `try/report.json` has the reason.

## 4. Run all of them

The same commands with `--work "$OUT/all"`, without `--only`. Each change costs one compilation and three test runs, so 30 changes can take a night. Do not change settings halfway, and do not leave out changes afterwards. For another profile use a new plan or accept that PTS has seen these inputs.

## 5. Share

```bash
python3 $AX/scripts/audit/pts.py share --work "$OUT/all" --plan plan.json --out "$OUT/share.json"
```

Read `share.json`, then send only that, the weeks of history and the numbers from the simulator. Do not send the terminal output of `audit.py` or anything else in `$OUT`.

## Reading the result

| Field | Meaning |
|---|---|
| `ms` | time of the arm. For Axiomatic it includes export and selection, and the full run after a fallback. Compilation is in no arm |
| `ran`, `workMs` | tests that ran, and how long those take in the full run. Compares the selections without the noise of a laptop |
| `missed` | failures of the full run that this arm did not see. PTS has a chance of missing some by design. For Axiomatic each one is a bug |
| `why` | how many selected tests have each kind of reason, how many have only a task-wide one, and what changed in the test tasks |
| order in `arms` | the order in which they ran. The first Gradle run after a compilation can pay for work that the others reuse |
| `axiomAlways` | tests that Axiomatic runs for every change, because their inputs are not fully tracked |
| `baseline.captureMs` | what recording costs. PTS has no such cost |

Reverted commits fail more often than ordinary pull requests, so the failure counts compare the tools but say nothing about how often either would miss one in daily work.

## Android device tests later

This covers unit tests only. Develocity documents that PTS does not support most Android device tests, so an APKSim comparison probably has to be against the full suite or the present way of selecting. See [private-comparison.md](../../docs/private-comparison.md).
