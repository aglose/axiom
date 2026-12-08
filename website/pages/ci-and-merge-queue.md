---
title: CI & Merge Queue
---

# CI & Merge Queue

Adopt Axiom safely in three progressive phases: **Shadow Mode** (zero risk), **PR Enforcement**, and **Merge-Queue Proof Reuse**.

## Turnkey GitHub Action (`aglose/axiom`)

Skip boilerplate setup with Axiom's composite GitHub Action ([`action.yml`](https://github.com/aglose/axiom/blob/main/action.yml)):

```yaml
- name: Install Axiom
  id: axiom
  uses: aglose/axiom@main
  with:
    version: v@VERSION@
    mode: install

- name: Run unit tests in Shadow Mode
  run: |
    ./gradlew -I "${{ steps.axiom.outputs.shadow-init }}" \
      -Daxiom.witness.dir=.axiom/witness \
      :shared:testAndroidHostTest --rerun-tasks

- name: Verify 0 Soundness Violations
  uses: aglose/axiom@main
  with:
    version: v@VERSION@
    mode: shadow
    golden: .axiom/golden.axb
    witness-dir: .axiom/witness
    target: android
```

Supported modes: `install`, `shadow`, `select`, `update-golden`, and `merge-check`.

## Phase 1: Zero-Risk CI Shadow Mode (`axiom verify`)

Keep running your existing full CI test suite on every PR while Axiom validates its predictions in the background. `axiom verify` exits with code **2** if any test Axiom marked `SKIP` actually failed during the real CI run:

```yaml
name: Axiom Shadow Verification
on: [pull_request]

jobs:
  shadow-verify:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 21

      - name: Install Axiom v@VERSION@
        run: |
          mkdir -p ~/.local/axiom ~/.local/bin
          curl -fsSL https://github.com/aglose/axiom/releases/download/v@VERSION@/axiom-v@VERSION@-x86_64-unknown-linux-gnu.tar.gz \
            | tar -xz -C ~/.local/axiom
          echo "$HOME/.local/axiom/bin" >> "$GITHUB_PATH"

      - name: Restore main Golden Witness Store (.axb)
        uses: actions/cache/restore@v4
        with:
          path: .axiom/golden.axb
          key: axiom-golden-main-

      - name: Run full test suite with Axiom Shadow Mode
        run: |
          ./gradlew \
            -I "$(axiom path shadow-init)" \
            -Daxiom.witness.dir=/tmp/pr-witness \
            :shared:testAndroidHostTest --rerun-tasks

      - name: Assert 0 Soundness Violations
        if: hashFiles('.axiom/golden.axb') != ''
        run: |
          axiom verify \
            --repo . \
            --golden .axiom/golden.axb \
            --actual-witness-dir /tmp/pr-witness \
            --target android
```

After `main` merges, refresh `.axiom/golden.axb` (or append a compact `.axd` commit delta) and upload it to your CI cache.

## Phase 2: PR Enforcement

Once Shadow Mode reports **0 soundness violations across 100+ real PRs**:

1. Run `axiom stage1 --repo . --golden .axiom/golden.axb --diff-file pr.diff` to determine the minimal set of Gradle compile tasks.
2. Compile only the impacted modules.
3. Run `axiom select --repo . --golden .axiom/golden.axb --target android --out selected.txt`.
4. Execute `axiom run --manifest classpaths.tsv --tests @selected.txt` (or pass `--tests` directly to Gradle if you prefer Gradle execution).

## Phase 3: Merge-Queue Proof Reuse (`axiom merge-check`)

When two PRs (`PR1` and `PR2`) both pass CI against `main`, traditional merge queues re-run the entire test suite on the combined merge commit.

Axiom's `MergeQueueVerifier` checks each PR's signed `.axp` proof attestation (its `baseCommit`, `changedAtoms`, and `passedTests`) against `main` drift and every sibling PR in the batch:

```bash
axiom merge-check \
  --golden .axiom/golden.axb \
  --attestations pr1.axp,pr2.axp \
  --main-drift "M:com/app/Shared#foo()V"
```

- **Disjoint PRs** (non-overlapping changed atoms and zero shared test witnesses) → **`0` tests re-run in the merge group**; existing PR proofs are reused deterministically.
- **Conflicting PRs** (overlapping atoms or shared witness intersection with `main` drift) → **only the exact intersection tests** are scheduled in the merge group.
