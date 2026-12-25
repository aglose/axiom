#!/usr/bin/env bash
# Runs action.yml's pr and merge-check modes with the built CLI and Gradle on a small project: two pull requests that
# pass alone and break one test together. Then with signed results, where a stand-in for gh knows who signed what.
set -euo pipefail
root=$PWD
tmp=$(cd "$(mktemp -d)" && pwd -P)
trap 'rm -rf "$tmp"' EXIT
export GITHUB_ACTION_PATH=$root RUNNER_TEMP=$tmp GITHUB_OUTPUT=$tmp/output GITHUB_SHA=none AXIOM_HOME=$tmp/bundle
mkdir -p "$AXIOM_HOME"/{bin,libexec,gradle} "$tmp"/repo/src/{main,test,integrationTest}/java/demo
cp crates/axiom-cli/target/debug/axiom "$AXIOM_HOME/bin/"
cp jvm/axiom-boot/build/libs/axiom-boot.jar jvm/axiom-agent/build/libs/axiom-agent-all.jar "$AXIOM_HOME/libexec/"
cp gradle/*.init.gradle.kts "$AXIOM_HOME/gradle/"
export PATH=$AXIOM_HOME/bin:$PATH
python3 - "$tmp" <<'PY'
import sys, textwrap
from pathlib import Path
for name in ("signed", "run"):
    (step,) = [s for s in Path("action.yml").read_text().split("    - name: ") if f"      id: {name}\n" in s]
    (Path(sys.argv[1]) / name).write_text(textwrap.dedent(step.split("      run: |\n", 1)[1]))
PY
cd "$tmp/repo"
git init -q
git config user.email ci@example.com
git config user.name CI
printf 'build/\n.gradle/\n.axiom/\n' > .gitignore
echo "rootProject.name = 'demo'" > settings.gradle
cat > build.gradle <<'GRADLE'
plugins { id 'java' }
repositories { mavenCentral() }
sourceSets { integrationTest { compileClasspath += sourceSets.test.compileClasspath; runtimeClasspath += sourceSets.test.runtimeClasspath } }
dependencies { testImplementation 'junit:junit:4.13.2' }
tasks.register('integrationTest', Test) {
  testClassesDirs = sourceSets.integrationTest.output.classesDirs
  classpath = sourceSets.integrationTest.runtimeClasspath
}
GRADLE
main=src/main/java/demo
echo 'package demo; public class RateTable { public int price() { return 10; } }' > $main/RateTable.java
echo 'package demo; public class Discounts { public static int apply() { return 5; } }' > $main/Discounts.java
echo 'package demo; public class PriceList { public int size() { return 3; } }' > $main/PriceList.java
test_class() { echo "package demo; public class $2 { @org.junit.Test public void ok() { org.junit.Assert.assertTrue($3); } }" > "src/$1/java/demo/$2.java"; }
test_class test RateTableTest 'new RateTable().price() > 0'
test_class test DiscountsTest 'Discounts.apply() != 0'
test_class test PriceListTest 'new PriceList().size() == 3'
test_class integrationTest ServerTest 'false'
git add . && git commit -qm base
base=$(git rev-parse HEAD)
record() { # DIR: every test of this commit, with the agent
  gradle -q --console=plain -I "$(axiom path shadow-init)" -I "$(axiom path export-init)" "-Daxiom.witness.dir=$1" \
    "-Daxiom.manifest=$1.tsv" -Daxiom.export.tasks=test test axiomExportClasspath
}
record "$tmp/base"
axiom snapshot --repo . --witness-dir "$tmp/base" --manifest "$tmp/base.tsv" --out "$tmp/base.axg"
axiom pack --golden "$tmp/base.axg" --out "$tmp/golden.axb"

export IN_FULL_SUITE=false IN_REPO=. IN_BASELINE_REVISION='' IN_GOLDEN=$tmp/golden.axb IN_WITNESS_DIR='' IN_TARGET=''
export IN_OUT=.axiom/selected.txt IN_BASELINE_NAME=default IN_VALIDATED_SUITES='' IN_TEST_TASKS='' IN_GRADLE_COMMAND=gradle
export IN_COMPILE_TASKS=testClasses IN_GRADLE_ARGS='-q --console=plain' IN_MANIFEST='' IN_EXPORT_MANIFEST=true
export IN_EXPORT_TASKS=axiomExportClasspath IN_SCOPED_PREP=auto IN_STAGE1_GRAPH='' IN_STAGE1_BASE='' IN_STAGE1_DIFF=''
export IN_BASELINE_MANIFEST='' IN_BUILD_STATUS='' IN_HEAVY_OUT='' IN_LANE=all IN_STOP_BUILD_DAEMONS=false IN_RUN_ARGS=''
export IN_PHASE_LOG='' IN_JOB_SUMMARY=false HAS_PHASE=false IN_REPO_ID=owner/project IN_SUITE=unit IN_MAIN_COMMIT=$base
BUILD_STATUS_INIT=$(axiom path build-status-init) EXPORT_INIT=$(axiom path export-init)
export BUILD_STATUS_INIT EXPORT_INIT IN_ATTESTATIONS='' IN_TRUSTED_BATCH=$tmp/batch.tsv
action() { # MODE EXPECTED_RC SELECTED
  : > "$GITHUB_OUTPUT"
  local rc=0
  IN_MODE=$1 bash "$tmp/run" > "$tmp/log" 2>&1 || rc=$?
  if [[ $rc != "$2" || $(sed -n 's/^selected-count=//p' "$GITHUB_OUTPUT") != "$3" ]]; then
    cat "$tmp/log" "$GITHUB_OUTPUT"; echo "FAIL: exit $rc, want $2 with $3 selected"; exit 1
  fi
}
# Without test-tasks only the suite in the baseline counts. ServerTest is not part of it.
action pr 0 0

propose() { # NAME: attests the working tree as pull request NAME
  git checkout -q -b "$1"
  git commit -qam "$1"
  record "$tmp/$1"
  axiom attest --repo . --golden "$tmp/golden.axb" --witness-dir "$tmp/$1" --manifest "$tmp/$1.tsv" --pr "$1" \
    --base-commit "$base" --head-commit "$(git rev-parse HEAD)" --repo-id owner/project --suite unit --out "$tmp/$1.axp"
}
echo 'package demo; public class RateTable { public int price() { return Discounts.apply(); } }' > $main/RateTable.java
propose one
git checkout -q "$base"
echo 'package demo; public class Discounts { public static int apply() { return -1; } }' > $main/Discounts.java
propose two
batch() { # NAME...: what the protected job of the merge queue does
  local files=() heads=() name
  for name; do files+=("$tmp/$name.axp"); heads+=("$(git rev-parse "$name")"); done
  IN_ATTESTATIONS=$(IFS=,; echo "${files[*]}")
  axiom merge-batch --golden "$tmp/golden.axb" --main-commit "$base" --attestations "$IN_ATTESTATIONS" \
    --heads "$(IFS=,; echo "${heads[*]}")" --repo-id owner/project --suite unit --out "$tmp/batch.tsv"
}
git checkout -q --detach one
batch one
action merge-check 0 0 # nothing but its own change: the pull request's result counts
git merge -q --no-edit two
batch one two
action merge-check 1 1 # only the test that both pull requests reach, and it fails
[[ $(cat .axiom/selected.txt) == demo.RateTableTest#ok ]]
echo "merge-check runs the test that two pull requests break together, and only that one"

# Signed results. A record is one line of signatures.tsv: digest, repository and commit, then the workflow with its branch.
cat > "$AXIOM_HOME/bin/gh" <<'STUB'
#!/usr/bin/env bash
[[ $# == 10 && "$1 $2 $3 $5 $7 $9" == "attestation verify --repo --cert-identity-regex --source-digest --" ]] || exit 9
while IFS=$'\t' read -r record signer; do
  [[ "$record" == "$(shasum -a 256 < "${10}" | cut -c1-64) $4 $8" ]] && grep -qE -- "$6" <<<"$signer" && exit 0
done < "$RUNNER_TEMP/signatures.tsv"
exit 1
STUB
chmod +x "$AXIOM_HOME/bin/gh"
workflow=owner/project/.github/workflows/axiom-results.yml
one=$(git rev-parse one) two=$(git rev-parse two)
sign() { # FILE COMMIT [REPO [WORKFLOW]]
  printf '%s %s %s\thttps://github.com/%s@refs/heads/one\n' "$(shasum -a 256 < "$1" | cut -c1-64)" "${3:-owner/project}" "$2" \
    "${4:-$workflow}" >> "$tmp/signatures.tsv"
}
signed_check() { # EXPECTED_RC SELECTED
  : > "$GITHUB_OUTPUT"
  bash "$tmp/signed" > "$tmp/verify.log" 2>&1 || { cat "$tmp/verify.log"; echo "FAIL: the step must not stop the job"; exit 1; }
  SIGNED_BATCH=$(sed -n 's/^batch=//p' "$GITHUB_OUTPUT")
  SIGNED_ATTESTATIONS=$(sed -n 's/^attestations=//p' "$GITHUB_OUTPUT")
  export SIGNED_BATCH SIGNED_ATTESTATIONS
  action merge-check "$1" "$2"
}
refused() { # WHY: nothing is reused, although the unsigned batch from above would do
  IN_GRADLE_COMMAND='echo full-gradle-run' IN_TEST_TASKS=test signed_check 0 ''
  if ! grep -q "$1" "$tmp/verify.log" || ! grep -q '^full-gradle-run .*--rerun-tasks test$' "$tmp/log" ||
     ! grep -qx full-suite=true "$GITHUB_OUTPUT"; then
    cat "$tmp/verify.log" "$tmp/log"; echo "FAIL: not refused with '$1'"; exit 1
  fi
}
export IN_SIGNER_WORKFLOW=$workflow IN_BASE_STORES='' IN_HEADS="$one,$two" IN_ATTESTATIONS="$tmp/one.axp,$tmp/two.axp"
# The batch of the two pull requests is still there. It must not count without signatures.
: > "$tmp/signatures.tsv"
refused 'one.axp is not a result that'
sign "$tmp/one.axp" "$one"
refused 'two.axp is not a result that'
sign "$tmp/two.axp" "$one" # replayed: signed, but by a run of another commit
sign "$tmp/two.axp" "$two" owner/other
sign "$tmp/two.axp" "$two" owner/project owner/project/.github/workflows/other.yml
sign "$tmp/two.axp" "$two" owner/project "$workflow-2.yml" # a file whose name starts the same
refused "two.axp is not a result that $workflow signed for commit $two of owner/project"
sign "$tmp/two.axp" "$two"
signed_check 1 1
[[ $(cat .axiom/selected.txt) == demo.RateTableTest#ok ]]
# Lists over several lines are read whole
IN_ATTESTATIONS="$tmp/one.axp"$'\n'"$tmp/two.axp"$'\n' IN_HEADS="$one"$'\n'"$two" signed_check 1 1
IN_HEADS=$one refused "'(no head commit)' is not a full commit SHA"
IN_ATTESTATIONS=$tmp/one.axp refused '(no attestation) does not exist'
IN_ATTESTATIONS='' IN_HEADS='' refused 'Pass one commit for every file'
IN_ATTESTATIONS="$tmp/one.axp,$tmp/gone.axp" refused 'gone.axp does not exist'
cp "$tmp/two.axp" "$tmp/altered.axp"
printf 'x' >> "$tmp/altered.axp"
IN_ATTESTATIONS="$tmp/one.axp,$tmp/altered.axp" refused 'altered.axp is not a result that'
# Properly signed, but not what this job asks for
IN_SUITE=other refused 'is for suite unit of owner/project, not other'
sign "$tmp/one.axp" "$two" # signed by a run of the new commit, recorded on another one
IN_ATTESTATIONS="$tmp/one.axp" IN_HEADS="$two" refused "is from commit $one"
echo "Signed results are reused. Missing, altered, replayed and foreign ones run the full suite."
