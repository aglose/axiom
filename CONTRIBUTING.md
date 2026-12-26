# Contributing to Axiomatic

Skipping a test that would have failed is the worst bug Axiomatic can have. Running a test too many only costs time. When
the code cannot prove that a test is unaffected, it must select the test.

## Build and test

You need JDK 17 or newer, Gradle 8.14.2 (there is no wrapper) and stable Rust. Run everything from the repository root:

```bash
gradle :jvm:axiom-agent:test --tests 'dev.axiom.hash.TaskEnvironmentsTest'   # one class
gradle :jvm:axiom-agent:testLanes :jvm:axiom-dsl:test --configuration-cache  # all JVM tests
cargo test --manifest-path crates/axiom-cli/Cargo.toml
bash scripts/test-action.sh                                                  # action.yml, offline
```

[`ci.yml`](.github/workflows/ci.yml) shows what else runs, and [`AGENTS.md`](AGENTS.md) when each script is worth it.

- A change to what is recorded, hashed or selected needs a test that fails without it.
- A change that is meant to help speed or memory needs both measured before and after.
- This repository is public. Use neutral names such as `RateTable` and `PriceList` in code, tests and pull requests.

## A failing test was skipped

Work through these steps in the project where it happened. They take the commit the baseline was recorded on (`BASE`)
and the commit with the failure (`BAD`). Replace `testDebugUnitTest` with your test task, and add `--target` and any
`-Daxiom.*` options if your job sets them.

**0. Stop skipping first.** Set the repository variable `AXIOM_FULL_SUITE` to `true` and run the affected jobs again.
Your workflows must pass it to the action, as in [the example](website/pages/ci-and-merge-queue.md#rollback-and-recovery):
`full-suite: ${{ vars.AXIOM_FULL_SUITE == 'true' }}`. The job must now say `full-suite=true` and fail on the test. Leave it on
until the cause is known. Keep a copy of the baseline, the classpath manifest and the job log.

**1. Confirm it with `axiomatic verify`.** Run the whole suite on `BAD` with the recorder on, and compare:

```bash
git checkout BAD
mkdir -p .axiom/actual
./gradlew --continue -Daxiom.home="$(axiomatic path home)" \
  -I "$(axiomatic path shadow-init)" -I "$(axiomatic path export-init)" \
  -Daxiom.witness.dir="$PWD/.axiom/actual/witness" -Daxiom.manifest="$PWD/.axiom/actual/classpaths.tsv" \
  testDebugUnitTest axiomExportClasspath
axiomatic verify --repo . --golden golden.axb \
  --manifest .axiom/actual/classpaths.tsv --actual-witness-dir .axiom/actual/witness
```

- Exit 2 and `Skipped test FAILED -> demo.TotalTest#total`: a real miss. Go on.
- Exit 0: the test did not fail here, or Axiomatic would have selected it. Run the test alone and several times: it may be
  flaky, or depend on a clock, a network service or test order. Also check that the job used this baseline.
- Exit 1: results are missing. Check that the test task is in the manifest and that its engine is
  [supported](website/pages/ci-and-merge-queue.md#compatibility-and-rollout).

**2. See what was selected, and why.** The classes of `BAD` are still built:

```bash
axiomatic select --repo . --golden golden.axb --manifest .axiom/actual/classpaths.tsv \
  --out selected.txt --reasons-out reasons.tsv --verbose
```

`--verbose` prints the changed code next to each selected test. `reasons.tsv` counts them by reason.

- No test is selected for the code that you changed, although some run it: Axiomatic did not notice the change.
- It is listed, but not for the skipped test: the recording of that test lacks it. Go on to step 3.

**3. Ask `axiomatic audit` what the test needs.** It runs the test alone on `BASE` and compares that with the baseline:

```bash
git checkout BASE
# build and export again, as in step 1, into .axiom/base
echo 'demo.TotalTest#total' > ids.txt
axiomatic audit --manifest .axiom/base/classpaths.tsv --golden golden.axb --tests @ids.txt --out .axiom/audit
```

- Exit 2: `.axiom/audit/missing.tsv` names the code that the recording lost. This often means that an earlier test in
  the same JVM had already done the work, which `-Daxiom.isolation=jvm` allows. Record without that option and repeat
  step 1. If the test is selected now, you have found the cause.
- Exit 0: the code is recorded. The test depends on something else, such as a file, a resource, a system property,
  another process, or a class that it loads but does not run: `axiomatic audit` does not compare those. If `BAD` changed
  only fields, annotations or signatures, check that the baseline was recorded with v0.12.1 or newer, and without
  `-Daxiom.isolation=jvm`. Compare with the [known limits](website/pages/soundness.md#4-honest-limitations--recommended-rollout).
- Exit 1: nothing was compared. The log says why.

**4. Make it small.** Start from an empty Gradle project with one class, the test that is missed, and one test that has
nothing to do with it. Commit it as the base, record a baseline, make one change, then run steps 1 and 2. The missed
test must fail under plain Gradle, and the unrelated one must pass and stay unselected. Use neutral names.

**5. Report or fix it.** Open a [missed failure](https://github.com/aglose/axiomatic/issues/new?template=missed-failure.yml) issue with that project. A fix
starts with the project as a test in `jvm/axiom-agent/src/test` that fails. If the cause cannot be recorded, the test
has to count as unsealed, so that it runs every time.

**6. Go back to selecting.** Upgrade or change the options, record a new baseline under a new `baseline-name`, run step
1 on `BAD` again, and only then remove `AXIOM_FULL_SUITE`.

## Releases

Maintainers follow the [release checklist](.claude/skills/release/SKILL.md). Merging a version bump is the release, so do
not merge one for any other reason. A fix for a missed failure is released on its own, and the changelog says which
projects are affected and whether they must record a new baseline.
