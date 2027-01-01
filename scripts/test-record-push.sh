#!/usr/bin/env bash
# Pushes of one pull request on a real Gradle project, through the steps of action.yml: each `pr` run may leave out what
# an earlier push recorded as passed, and never a test that failed there.
set -euo pipefail
export GITHUB_ACTION_PATH=$PWD
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export RUNNER_TEMP="$tmp" GITHUB_WORKSPACE="$tmp/repo" GITHUB_OUTPUT="$tmp/outputs" AXIOM_HOME="$tmp/bundle"
mkdir -p "$AXIOM_HOME"/{bin,libexec,gradle} "$GITHUB_WORKSPACE"/src/{main,test}/java/demo
cp crates/axiom-cli/target/debug/axiom "$AXIOM_HOME/bin/"
cp jvm/axiom-boot/build/libs/axiom-boot.jar jvm/axiom-agent/build/libs/axiom-agent-all.jar "$AXIOM_HOME/libexec/"
cp gradle/*.init.gradle.kts "$AXIOM_HOME/gradle/"
export PATH="$AXIOM_HOME/bin:$PATH"
python3 - "$tmp/pr" <<'PY'
import sys, textwrap
from pathlib import Path
(step,) = [s for s in Path("action.yml").read_text().split("    - name: ") if "      id: run\n" in s]
Path(sys.argv[1]).write_text(textwrap.dedent(step.split("      run: |\n", 1)[1]))
PY
cd "$GITHUB_WORKSPACE"
git init -q
git config user.email ci@example.com
git config user.name CI
printf 'build/\n.gradle/\n.axiom/\n' > .gitignore
echo "rootProject.name = 'demo'" > settings.gradle
cat > build.gradle <<'GRADLE'
plugins { id 'java' }
repositories { mavenCentral() }
dependencies { testImplementation 'junit:junit:4.13.2' }
GRADLE
for name in Rate Price Stock; do
  echo "package demo; public class $name { public static int value() { int a = 1; return a; } }" > "src/main/java/demo/$name.java"
  echo "package demo; public class ${name}Test { @org.junit.Test public void value() { org.junit.Assert.assertTrue($name.value() < 10); } }" \
    > "src/test/java/demo/${name}Test.java"
done
git add .
git commit -qm base
# --no-watch-fs: these edits follow a build at once, and Gradle's file watcher can miss them
export IN_REPO=. IN_GRADLE_COMMAND=gradle IN_GRADLE_ARGS="--console=plain --no-watch-fs" IN_COMPILE_TASKS=testClasses IN_TEST_TASKS=test
export IN_EXPORT_TASKS=axiomExportClasspath IN_TARGET='' IN_FULL_SUITE=false AXIOM_PACKAGES=demo GITHUB_SHA
# A witness holds what ran before it in its JVM. One class per JVM makes the expected selections exact.
export AXIOM_CLASSES_PER_JVM=1
GITHUB_SHA=$(git rev-parse HEAD)
IN_INVENTORY_COMMAND='' IN_VARIANT='' IN_APKSIM_CAPTURE='' IN_REQUIRED='' PARENT=root CACHE_HIT=false IN_MODE=promote \
  CACHE_PATH=.axiom/promote-demo bash "$GITHUB_ACTION_PATH/scripts/promote-action.sh" > "$tmp/log" 2>&1 || { cat "$tmp/log"; exit 1; }
export IN_GOLDEN=.axiom/promote-demo/golden.axb IN_BASELINE_REVISION=$GITHUB_SHA PUSH_PATH=.axiom/push-demo
export IN_OUT=.axiom/selected.txt IN_MANIFEST='' IN_BUILD_STATUS='' IN_HEAVY_OUT='' IN_LANE=all IN_RUN_ARGS='' IN_PHASE_LOG='' HAS_PHASE=false
export IN_JOB_SUMMARY=false IN_STOP_BUILD_DAEMONS=false IN_SCOPED_PREP=false IN_EXPORT_MANIFEST=true IN_BASELINE_NAME=demo IN_VALIDATED_SUITES=''
export IN_STAGE1_GRAPH='' IN_STAGE1_BASE='' IN_STAGE1_DIFF='' IN_BASELINE_MANIFEST=''
BUILD_STATUS_INIT=$(axiom path build-status-init) EXPORT_INIT=$(axiom path export-init)
export BUILD_STATUS_INIT EXPORT_INIT

fail() { cat "$tmp/log"; echo "FAILED: $*" >&2; exit 1; }
edit() { # CLASS VALUE
  echo "package demo; public class $1 { public static int value() { int a = $2; return a; } }" > "src/main/java/demo/$1.java"
  git commit -qam "$1 $2"
  GITHUB_SHA=$(git rev-parse HEAD)
}
pr() { # EXIT_CODE REUSED TEST...    REUSED is 1 if the recording of a push selected fewer tests than main
  local want=$1 reused=$2 rc=0
  shift 2
  : > "$GITHUB_OUTPUT"
  IN_MODE="pr" bash "$tmp/pr" > "$tmp/log" 2>&1 || rc=$?
  [[ $rc == "$want" ]] || fail "pr ended with $rc instead of $want"
  diff <(for test in "$@"; do echo "$test"; done) <(sort .axiom/selected.txt) || fail "pr selected other tests"
  [[ $(grep -c '^reused-push=true' "$GITHUB_OUTPUT" || true) == "$reused" ]] || fail "reused-push is not $reused"
}
record() { # RECORDED
  : > "$GITHUB_OUTPUT"
  IN_MODE=record-push bash "$GITHUB_ACTION_PATH/scripts/record-push.sh" > "$tmp/log" 2>&1 || fail "record-push must never fail the workflow"
  grep -Fxq "recorded=$1" "$GITHUB_OUTPUT" || fail "recorded is not $1"
}

edit Rate 2                                                     # the first push has only main to compare with
pr 0 0 demo.RateTest#value
record true
edit Price 2                                                    # the pull request affects both tests, this push one
pr 0 1 demo.PriceTest#value
pr_store=$(cat .axiom/push-demo/revision)
record true
[[ $(cat .axiom/push-demo/revision) != "$pr_store" ]] || fail "the recording was not replaced"
edit Rate 99                                                    # breaks its test
pr 1 1 demo.RateTest#value
record true
edit Price 3                                                    # does not touch what failed, which has to fail again
pr 1 0 demo.PriceTest#value demo.RateTest#value
record true
edit Rate 3
pr 0 1 demo.RateTest#value
# No recording of this push. The older one still tells what changed since.
edit Price 4
pr 0 0 demo.PriceTest#value demo.RateTest#value
# Every file as on main again: the baseline of main selects nothing, the recording of an older push would
edit Rate 1
edit Price 1
pr 0 0
record false
# A broken build and a damaged recording cost tests, never the job
edit Stock 2
pr 0 0 demo.StockTest#value
echo invalid >> src/main/java/demo/Stock.java
record false
git checkout -q src/main/java/demo/Stock.java
edit Rate 5
pr 0 0 demo.RateTest#value demo.StockTest#value
record true
edit Price 5
echo damaged >> .axiom/push-demo/golden.axb
pr 0 0 demo.PriceTest#value demo.RateTest#value demo.StockTest#value
IN_BASELINE_REVISION=stale record false
# A test that the pull request deletes, adds or renames must not fail later pushes. The old name of a renamed one stays
# selected, which runs its class: a method that is gone from a class can still be inherited, so the recording keeps it
git rm -q src/test/java/demo/StockTest.java
echo 'package demo; public class PriceTest { @org.junit.Test public void renamed() { org.junit.Assert.assertTrue(Price.value() < 10); } }' \
  > src/test/java/demo/PriceTest.java
echo 'package demo; public class NewTest { @org.junit.Test public void added() { org.junit.Assert.assertTrue(Stock.value() < 10); } }' \
  > src/test/java/demo/NewTest.java
git add .
edit Price 6
IN_MODE="pr" bash "$tmp/pr" > "$tmp/log" 2>&1 || fail "a deleted test fails the push"
record true
edit Rate 6
pr 0 1 demo.PriceTest#value demo.RateTest#value
# What a pull request recorded never becomes the baseline of main
record true
IN_GOLDEN=$PUSH_PATH/golden.axb
axiom promote --repo . --golden "$IN_GOLDEN" --inventory .axiom/selected.txt --witness-dir . --build-status .axiom/build-status.txt \
  --results-revision .axiom/push-demo/revision --target-revision "$GITHUB_SHA" --out "$tmp/main" > "$tmp/log" 2>&1 && fail "promoted a pull request"
grep -q 'recorded on a pull request' "$tmp/log" || fail "another refusal than expected"
echo "Later pushes left out what had passed, and nothing else"
