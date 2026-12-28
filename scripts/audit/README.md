# Audit: did Axiomatic skip a test that would have failed?

`audit.py` changes a pinned project, lets Axiomatic select, then runs **every** test with plain Gradle in the same tree. A test that newly fails there and was not selected is a missed failure. The results come from a Gradle listener ([results.init.gradle.kts](results.init.gradle.kts)) that knows nothing of Axiomatic.

```bash
python3 scripts/audit/audit.py scripts/audit/json-path.json --work /tmp/audit --changes   # one edit at a time
python3 scripts/audit/audit.py scripts/audit/mockito.json --work /tmp/audit-m --commits   # real commits, in order
```

It needs `axiomatic` or `axiom` on the PATH (or set `$AXIOM` to the executable), Python 3.9 and the JDK of the config. It clones into `--work` and runs that project's build scripts, so audit only projects that you trust. Every Gradle call gets `--no-scan`: some projects upload a build scan of each build.

- `--changes` records one baseline at `sha` and applies each change to it on its own.
- `--commits` replays the first-parent commits in `commits`. The baseline of each is recorded at the commit before it.
- `--only ID,ID`, `--arms full,axiom-run,axiom-gradle,axiom-single`, `--timeout SECONDS`, `--gradle-args '...'` and `--run-args '...'` do what they say. The order of the arms changes with every step.

## A config

`url`, `sha`, `java` (the version `java` must report), `gradle` (the command), `compile` and `tasks`; optional `exclude`, `target`, `env`, `changes` and `commits` (`from`, `to`). A change has an `id`, a `kind` (`source`, `resource`, `test`, `build`), a `note`, a `file` and one of `find` with `replace`, `create` or `delete`; or a list of those in `edits`. Instead of a file it can name a past commit in `revert`: that commit is taken back and today's tests are kept, unless they no longer compile.

Name test tasks that must not run in `exclude`, by their full path. That leaves out every test task of their module. Leave the module's test classes out of `compile` too, as [element-x-android.json](element-x-android.json) does with `-x`: Axiomatic refuses to select when there are test classes that no exported task runs.

## What it writes

`report.json` has the machine, the JDK, Gradle, the Axiomatic revision, the baselines and per step:

| Field | Meaning |
|---|---|
| `newFailures` | fail in the full run, passed at the baseline |
| `missed` | **new failures that were not selected.** The exit code is 2 if there are any |
| `passedUnderAxiom` | selected, but Axiomatic's run of them passed. Also exit code 2 |
| `alwaysSelectedFailures` | new failures selected only because the test runs for every change. They do not show that the change was traced |
| `flaky`, `flakyUnselected` | the full run was repeated once for each miss, and the test passed |
| `baselineFailures` | failed before the change too |
| `failedOnlyUnderAxiom` | `axiomatic run` reports a failure that Gradle does not |
| `selected`, `selectedAlways`, `selectedPassing` | tests selected, those selected only because they run for every change, and test results selected without failing |
| `fallback` | why Axiomatic selected nothing itself and everything has to run |
| `arms` | time, exit code and missed failures of each run. The Axiomatic arms include export and selection, no arm includes compiling. `axiom-single` selects and tests in one Gradle build |

`raw/<step>.json` has the selection and every test result of every arm, `logs/<step>/` the output of each command.

## Comparing with another tool, such as Develocity Predictive Test Selection

`--third NAME 'COMMAND'` runs a shell command as one more arm of every step and judges it by the same full run. The command has to load `$AXIOM_AUDIT_INIT` so that its results can be read. It also gets `$AXIOM_AUDIT_BASE` and `$AXIOM_AUDIT_REVISION`.

```bash
python3 scripts/audit/audit.py CONFIG.json --work DIR --commits --arms full,axiom-run,axiom-gradle \
  --third pts './gradlew -I "$AXIOM_AUDIT_INIT" <the options that turn PTS on> --continue :app:test'
```

For a private project, follow [PTS.md](PTS.md): it picks the changes and shares numbers without names.

**We have no PTS result yet.** Only dummy commands were run in this slot. For a fair comparison:

1. Give PTS the build history that it learns from, and write down how much that was. Without history it says little about PTS.
2. Use the same commits, tasks, machine, `--max-workers` and cache settings for every arm.
3. Compare `axiom-gradle` with PTS first: both run the tests in Gradle. `axiom-run` also replaces Gradle's test workers, so report it separately.
4. Report the PTS profile, missed failures, tasks that PTS does not support, and the cost of Axiomatic's baseline (`captureMs`) next to the times.
