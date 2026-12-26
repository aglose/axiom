---
title: Maven (Experimental)
---

# Maven (Experimental)

!!! warning "Experimental"
    Axiomatic is built for Gradle. This first version for Maven is tested on a small multi-module build, not yet on large
    projects. Keep a full run on your main branch or every night, and compare it with the selection
    (`axiomatic verify`, below) before you rely on it.

Axiomatic can record, select and filter the JUnit 4 and JUnit 5 tests that Surefire and Failsafe run. It is a Maven extension that you load from the command line, so no `pom.xml` changes:

```bash
EXT="-Dmaven.ext.class.path=$(axiomatic path maven-extension)"
```

Without one of the `axiom.*` options below, the extension does nothing.

## Record a baseline

```bash
AXIOM_DIR="$(mktemp -d)"
mvn "$EXT" clean verify -Daxiom.out="$AXIOM_DIR/witness" -Daxiom.manifest="$AXIOM_DIR/base.tsv"
axiomatic snapshot --repo . --witness-dir "$AXIOM_DIR/witness" --manifest "$AXIOM_DIR/base.tsv" --out "$AXIOM_DIR/golden.axg"
```

- Each test class runs in a JVM of its own, so a capture takes longer than a normal build. `-Daxiom.isolation=jvm` keeps the forks your build has. It is faster and selects fewer tests, but a value that one test leaves for another in a shared JVM is then not always followed, and neither is a class that was loaded before the test and that the test neither runs nor names ([limits](soundness.md)).
- Your own `argLine` stays, also one like `@{argLine}` that JaCoCo sets.
- A capture has to be complete. It refuses `-Dtest` and `-Dit.test`, and `axiomatic snapshot` refuses it if a test JVM crashed or was stopped, or if the build ended early. To record a build that has failed tests, add `-Dmaven.test.failure.ignore`. Failed tests stay selected until they pass.
- After an upgrade from v0.12.0 or older, record a new baseline. `axiomatic snapshot` refuses witness files of an older version.
- Always give `axiom.manifest`. Without it no test can be skipped.

## Select and run the tests of a change

```bash
mvn "$EXT" process-test-classes -Daxiom.manifest="$AXIOM_DIR/now.tsv" &&
axiomatic select --repo . --golden "$AXIOM_DIR/golden.axg" --manifest "$AXIOM_DIR/now.tsv" --gradle-filter-out "$AXIOM_DIR/tests.tsv" &&
mvn "$EXT" verify -Daxiom.selected.file="$AXIOM_DIR/tests.tsv"
```

Use the same profiles, modules and `-D` options in all of these builds as in the baseline: they are part of what Axiomatic compares, and a difference selects every test. Do not go on to `axiomatic select` after a build that failed. The JDK has to be the same as well.

Unit tests and integration tests have separate results. The first run in the `test` phase, the others in `integration-test`, and Failsafe's `verify` goal still fails the build when a selected integration test fails. An execution with nothing selected is skipped. Goals that you bind around the integration tests, such as starting a server, still run.

| Situation | What happens |
|---|---|
| The selection file is missing, or names no modules | Every test runs |
| Axiomatic does not support an execution (see below) | All of its tests run every time |
| The selection names a class that the module does not have | The build fails: the selection belongs to another build |
| Maven does not report a selected test | A warning, because the build may disable or exclude it |
| Selected tests are in a module or phase that this build does not reach | A warning, or a failure with `-Daxiom.filter.requireAll=true` |

To check a selection, record the changed revision in full (with `-Dmaven.test.failure.ignore`) and compare:

```bash
axiomatic verify --repo . --golden "$AXIOM_DIR/golden.axg" --actual-witness-dir "$AXIOM_DIR/witness-now" --manifest "$AXIOM_DIR/now.tsv"
```

## Options

| Property | Environment variable | Meaning |
|---|---|---|
| `axiom.out` | `AXIOM_OUT` | Records into this directory, which must be empty |
| `axiom.manifest` | `AXIOM_MANIFEST` | Writes how each execution runs its tests |
| `axiom.selected.file` | `AXIOM_SELECTED_FILE` | Runs only the tests in this file |
| `axiom.isolation` | `AXIOM_ISOLATION` | `class` (default) or `jvm` |
| `axiom.filter.requireAll` | | `true`: selected tests that this build does not reach fail it |
| `axiom.home` | `AXIOM_HOME` | The Axiomatic installation, if the extension is not in it |

## Limits

- **Maven has to run the tests.** `axiomatic run`, `axiomatic stage1`, `axiomatic promote` and the GitHub Action are for Gradle builds.
- **Always run in full:** TestNG, JUnit 4 suites, JUnit Platform suites and engines other than Jupiter, Vintage and ArchUnit, test classes that inherit `@Nested` classes, `dependenciesToScan`, and include or exclude patterns with `%`, `!` or `#`. The build names each execution that this affects.
- **Versions:** tested with Maven 3.9 and with Surefire and Failsafe 3.5.4 and 3.2.5. With 2.22.2, a test class with parameterized JUnit 5 tests always runs.
- **Tests that run in parallel in one JVM** cannot be told apart, so they are always selected.
- **A change to a `pom.xml` or to a resource selects all tests of the modules that use it.** So does a class that is added or removed. This is coarser than for Gradle.
- **A capture stops at tests that come from another module or that the include patterns leave out**, for example `@Nested` classes inherited from a test JAR, and names them. Axiomatic could not select them.
- **Values that differ in every build**, such as a build number, a timestamp or a random port in a property or a filtered resource, select everything every time.
- **A module jar that is not just the classes directory** (shaded or repackaged) cannot be checked before it is built. The tests that use it always run.
- Tests that a build starts outside `mvn verify`, such as `mvn surefire:test`, are neither recorded nor filtered.
