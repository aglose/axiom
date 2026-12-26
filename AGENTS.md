# Axiomatic

Axiomatic records what each JVM test actually ran, then runs only the tests a change can affect. `jvm/` holds the
agent, selector and runner, `jvm/axiom-maven` the experimental Maven extension, `crates/axiom-cli` the native CLI,
`gradle/` the init scripts users apply with `-I`.

Use `axiomatic` in new examples. Keep `axiom` working for existing scripts and Actions. Both commands ship
in the same archive. Use `aglose/axiomatic` for GitHub Actions and release URLs.
Keep `dev.axiom` packages, Gradle properties and `.axiom/` data compatible.

## What matters here

- Skipping a test that would have failed is the worst bug Axiomatic can have. Running an extra test only costs time.
  When the code cannot prove a test is unaffected, it selects the test.
- Fast runs are the selling point, so a change that saves memory but slows a run is a regression.
- This repository is public, and bug reports from adopters describe private code. Give fixtures, tests, comments,
  commits and PR text neutral names (`RateTable`, `PriceList`), and check the diff for names from the report
  before pushing.

## Build and test

There is no Gradle wrapper. Use an installed `gradle` (CI uses 8.14.2) from the repository root.

```bash
gradle :jvm:axiom-agent:test --tests 'dev.axiom.hash.TaskEnvironmentsTest'   # one class
gradle :jvm:axiom-agent:testLanes :jvm:axiom-dsl:test --configuration-cache  # all tests, in parallel JVMs as in CI
gradle :jvm:axiom-boot:jar :jvm:axiom-agent:test :jvm:axiom-dsl:test :jvm:axiom-agent:shadowJar  # the same in one JVM
cargo test --manifest-path crates/axiom-cli/Cargo.toml
bash scripts/test-promote-action.sh   # for action.yml or promotion changes; needs the shadow JAR and a cargo build
bash scripts/test-maven.sh            # for jvm/axiom-maven changes; needs Maven 3.9, the jars and a cargo build
bash scripts/test-release-bundle.sh   # for release.yml or release-bundle.sh changes; offline, needs GNU tar
```

Run the tests for what you changed while you work, and the full suites once at the end. Do not benchmark or rerun
passing tests unless asked, with two exceptions:

- A change to what gets hashed, recorded or selected: check it as much as it needs, and add a test that fails
  without the change.
- A change meant to affect speed or memory: measure run time and memory before and after.

## Working in this repository

- Several sessions can share one checkout. Make changes in a git worktree under `.claude/worktrees/`, because
  switching branches or resetting the shared checkout destroys someone else's work.
- Commit with a GitHub noreply address. GitHub rejects pushes that would expose the owner's private one.
- `main` takes squash-merged PRs. Branch protection blocks force pushes but not direct ones, so nothing else stops
  you. The release workflow's formula commit is the one exception.
- Releases go through the `release` skill (`.claude/skills/release/SKILL.md`) and `scripts/release.sh`, which also
  sets the version. The `0.1.0-SNAPSHOT` in `build.gradle.kts` is not the release version.
- `website/pages/` is the current documentation. `docs/PLAN.md` and `docs/PLAN_V0.2.0.md` are historical plans, so
  check the code before relying on them. `docs/ROADMAP.md` says what is still open.
