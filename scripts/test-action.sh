#!/usr/bin/env bash
# Run the actual composite shell steps, offline, with deterministic Gradle and CLI failures.
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export GITHUB_ACTION_PATH=$PWD GITHUB_SHA=abc RUNNER_TEMP=$tmp GITHUB_OUTPUT=$tmp/output
export HOME=$tmp GITHUB_ENV=$tmp/env GITHUB_PATH=$tmp/path
python3 - "$tmp" <<'PY'
import sys
import textwrap
from pathlib import Path
steps = Path("action.yml").read_text().split("    - name: ")
for name in ("legacy", "prepare", "install", "run"):
    (script,) = [step for step in steps if f"      id: {name}\n" in step]
    (Path(sys.argv[1]) / name).write_text(textwrap.dedent(script.split("      run: |\n", 1)[1]))
PY
cd "$tmp"
export AXIOM_VERSION=v9.9.8
mkdir -p .local/axiom-v9.9.8/bin
cat > .local/axiom-v9.9.8/bin/axiom <<'STUB'
#!/usr/bin/env bash
case "$1" in
  --version) echo "axiom ${STUB_VERSION:-9.9.8}" ;;
  path) echo "$2" ;;
  phase)
    case "${STUB_PHASE:-}" in
      report) [[ "$*" == 'phase report --log /dev/stdin' ]] && grep -qx 'phase=probe' ;;
      fallback) [[ "$*" == 'phase --name probe --log /dev/null -- true' ]] ;;
      *) exit 1 ;;
    esac ;;
  merge-check)
    [[ "$*" == *"--trusted-batch batch --main-commit abc --repo-id org/repo --suite unit"* ]] || exit 1
    echo "${MERGE_RESULT:-[axiom-mq] MERGE_VERIFIED 1 PRs | MUST_RUN=0}"
    if [[ "$*" == *"--manifest $PWD/manifest --reused-out "* ]]; then echo "${PROVEN:-selected}" > "${@: -1}"; fi
    ;;
  test-tasks)
    echo test-tasks >> "$RUNNER_TEMP/log"
    [[ -z "${NO_TASKS:-}" ]] || exit 1
    echo unitTest ;;
  stage1)
    echo stage1 >> "$RUNNER_TEMP/log"
    [[ "$PLAN" != error ]] || exit 1
    echo '{"classifications":[],"gradleTasks":[":lib:axiomExportClasspath"],"mode":"scoped","preparedModulesCount":1,"verifiedReusedRows":1,"fallbackToFull":false}' > stage1-plan.json
    echo ':lib:axiomExportClasspath' > stage1-gradle-tasks.txt
    printf ':other\ttest\trow\n' > manifest
    if [[ "$PLAN" == generated ]]; then
      sed 's/"classifications":\[\]/"classifications":[{"relPath":"a.proto"}]/' stage1-plan.json > tmp
      mv tmp stage1-plan.json
    fi ;;
  select)
    echo select >> "$RUNNER_TEMP/log"
    [[ -f status ]] || exit 3
    printf 'selected\nother\n' > selected
    exit "${SELECT_RC:-0}" ;;
  run)
    echo "run $(tr '\n' ' ' < selected)" >> "$RUNNER_TEMP/log"
    exit "${RUN_RC:-0}" ;;
  verify)
    [[ "$*" == *"--report-out $PWD/.axiom/verify.json"* && ! -e .axiom/verify.json ]] || exit 9
    exit "${VERIFY_RC:-2}" ;;
  *) exit 1 ;;
esac
STUB
cat > gradle <<'STUB'
#!/usr/bin/env bash
echo "$*" >> "$RUNNER_TEMP/log"
if [[ -n "${AXIOM_TASK_LIST:-}" ]]; then
  [[ "$*" == *--dry-run* ]] || exit 24
  if [[ "$AXIOM_TASK_LIST_ALL" == true ]]; then printf '%s\n' ${ALL_TASKS-:other:test :lib:test :lib:integrationTest}; else echo :lib:test; fi > "$AXIOM_TASK_LIST"
  exit 0
fi
if [[ -n "${BAD_SCOPE:-}" && "$*" == *"-Daxiom.export.tasks=$BAD_SCOPE" ]]; then
  echo "[axiom] -Daxiom.export.tasks names no enabled Gradle Test task: [$BAD_SCOPE]"
  exit 1
fi
if [[ "$*" == *--rerun-tasks* ]]; then
  [[ "$*" == "${FULL_ARGS:-}--no-build-cache --rerun-tasks "* ]] || exit 23
  exit "${FULL_RC:-0}"
fi
if [[ -z "${NO_STAMP:-}" ]]; then echo ok > status; fi
STUB
chmod +x .local/axiom-v9.9.8/bin/axiom gradle
export ACTION_RELEASE=v9.9.8
if STUB_VERSION=9.9.9 bash install; then exit 1; fi
bash install
grep -qx 'has-phase=false' output
for probe in report fallback; do
  : > output
  STUB_PHASE=$probe bash install
  grep -qx 'has-phase=true' output
done
rm path
# An omitted version, and one of an older minor release, give the CLI this action was released with
AXIOM_VERSION='' bash install
AXIOM_VERSION=v9.8.0 bash install | grep -q '^::warning::version is v9.8.0'
[[ "$(sort -u path)" == "$HOME/.local/axiom-v9.9.8/bin" ]]
PATH="$(head -1 path):$PATH"
[[ "$(axiom --version)" == 'axiom 9.9.8' ]]
export IN_BASELINE_REVISION='' IN_MODE=pr IN_FULL_SUITE=false IN_GOLDEN=golden IN_REPO=. IN_TEST_TASKS=":lib:test :other:test"
export IN_TARGET='' IN_GRADLE_COMMAND=./gradle IN_GRADLE_ARGS='' IN_COMPILE_TASKS=testClasses
export IN_STAGE1_BASE=main IN_STAGE1_DIFF='' IN_STAGE1_GRAPH=graph IN_SCOPED_PREP=auto IN_VALIDATED_SUITES=unit
export IN_BASELINE_NAME=unit IN_EXPORT_MANIFEST=true IN_EXPORT_TASKS=axiomExportClasspath IN_BASELINE_MANIFEST=base
export IN_MANIFEST=manifest IN_BUILD_STATUS=status IN_OUT=selected IN_LANE=all IN_HEAVY_OUT='' IN_RUN_ARGS=''
export IN_STOP_BUILD_DAEMONS=false HAS_PHASE=false IN_JOB_SUMMARY=false BUILD_STATUS_INIT=init EXPORT_INIT=export
export IN_TRUSTED_BATCH=batch IN_MAIN_COMMIT=abc IN_SUITE=unit IN_REPO_ID=org/repo IN_ATTESTATIONS=pr.axp
export IN_WITNESS_DIR=dir PLAN=valid
for f in base graph batch init; do echo data > "$f"; done
run() {
  : > log
  : > output
  local rc=0
  bash ./run > said 2>&1 || rc=$?
  cat said
  [[ "$rc" == "$1" ]] || { echo "Expected $1 got $rc"; exit 1; }
  if [[ "$2" == full ]]; then
    grep -qx 'full-suite=true' output
    grep -qx -- '--no-build-cache --rerun-tasks :lib:test :other:test' log
  elif [[ "$2" != derived ]] && grep -q -- '--rerun-tasks' log; then exit 1; fi
}
has() { grep -qxF -- "$1" output || { echo "No $1 in:"; cat output; exit 1; }; }
says() { grep -qF -- "$1" said || { echo "Not said: $1"; cat said; exit 1; }; }
scope() { [[ "$(sed -n 's/.*-Daxiom.export.tasks=//p' log | tail -1)" == "$1" ]] || { cat log; exit 1; }; }
run 0 full
says 'There is no baseline at golden'
# Workflows from before test-tasks existed still get a full run: of the tasks that v0.11.0 knew
IN_TEST_TASKS='' run 0 derived
grep -qx -- '--no-build-cache --rerun-tasks :lib:test :other:test' log
says 'test-tasks is not set'
ALL_TASKS='' IN_TEST_TASKS='' run 1 none
says 'There is no baseline at golden. Set test-tasks'
# The full suite is built like every other build of the job, without what can leave tests out
IN_GRADLE_ARGS='-Pflavor=ci -x lint --max-workers=2 --tests RateTableTest -m' FULL_ARGS='-Pflavor=ci --max-workers=2 ' run 0 derived
grep -qx -- '-Pflavor=ci --max-workers=2 --no-build-cache --rerun-tasks :lib:test :other:test' log
printf 'AXB1\0\0' > golden
run 0 full
says 'written by an older Axiom'
printf 'AXB2\0\0' > golden
run 0 full
says 'written by an older Axiom'
printf 'AXB2\0\0' | gzip -c > golden
run 0 full
says 'written by an older Axiom'
IN_MODE=shadow run 0 none
has verified=false
printf 'AXB3\0\0' | gzip -c > golden
VERIFY_RC=0 IN_MODE=shadow run 0 none
has verified=true
printf '#AXIOM-GOLDEN-V3 0 0\n' > golden
run 0 full
says 'written by an older Axiom'
printf '#AXIOM-GOLDEN-V2 atoms\n' > golden
IN_MODE=shadow run 0 none
has verified=false
grep -qx '{"axiomVerifyReport":1,"result":"old-baseline"}' .axiom/verify.json
rm golden
IN_MODE=shadow run 0 none
has verified=false
says 'There is no baseline'
echo data > golden
VERIFY_RC=0 IN_MODE=shadow run 0 none
has verified=true
BASELINE_KEY=axiom-v3-Linux-promote-host-abc BASELINE_PATH=.axiom/promote-host
export BASELINE_KEY BASELINE_PATH
IN_MODE=restore-baseline BASELINE_HIT=true run 0 none
has baseline-hit=true
has "baseline-dir=$PWD/.axiom/promote-host"
IN_MODE=restore-baseline BASELINE_HIT='' run 0 none
has baseline-hit=false
says 'No baseline is cached as axiom-v3-Linux-promote-host-abc'
sha=$(printf '%040d' 1)
: > output
SUITE=host MODE=restore-baseline REPO=. RUNNER_OS=Linux BASELINE_REVISION=$sha BASELINE_MODE=promote bash prepare
has "parent-key=axiom-v3-Linux-promote-host-$sha"
if SUITE=host MODE=restore-baseline REPO=. RUNNER_OS=Linux BASELINE_REVISION=main BASELINE_MODE=promote bash prepare; then exit 1; fi
# Only promote.yml of v0.11.0 and older calls main without a version
for caller in main: v9.9.8: main:v9.9.8; do
  : > output
  AXIOM_VERSION=${caller#*:} ACTION_REF=${caller%%:*} ACTION_REPOSITORY=aglose/axiomatic bash legacy
  if [[ "$caller" == main: ]]; then has use=true; else [[ ! -s output ]]; fi
done
mkdir bundle
for name in revision inventory inputs golden.axb; do echo data > "bundle/$name"; done
python3 "$GITHUB_ACTION_PATH/scripts/promotion-state.py" bundle bundle > bundle/checksums
IN_BASELINE_REVISION=data IN_GOLDEN=bundle/golden.axb run 0 scoped
IN_BASELINE_REVISION=stale IN_GOLDEN=bundle/golden.axb run 0 full
echo corrupted > bundle/golden.axb
IN_BASELINE_REVISION=data IN_GOLDEN=bundle/golden.axb run 0 full
IN_FULL_SUITE=true run 0 full
IN_FULL_SUITE=true FULL_RC=7 run 7 full
run 0 scoped
grep -q ':lib:axiomExportClasspath' log
grep -q -- '-Daxiom.export.tasks=:lib:test' log
# An unqualified task makes verified reuse impossible, even alongside qualified ones.
IN_TEST_TASKS=':lib:test test' run 0 normal
if grep -qx stage1 log; then exit 1; fi
grep -q testClasses log
scope ':lib:test test'
PLAN=generated run 0 normal
grep -q testClasses log
PLAN=error run 0 normal
grep -q testClasses log
IN_VALIDATED_SUITES=other run 0 normal
if grep -q stage1 log; then exit 1; fi
# What is exported: the test-tasks, those that a lifecycle task stands for, or the baseline's
export IN_VALIDATED_SUITES=other
run 0 normal
scope ':lib:test :other:test'
says "'-Daxiom.export.tasks=:lib:test :other:test')" # the printed command is what a configuration cache is seeded with
IN_TEST_TASKS='allTests --continue' BAD_SCOPE=allTests run 0 normal
scope ':lib:test'
IN_TEST_TASKS='' run 0 normal
scope unitTest
grep -qx test-tasks log
# gradle_export honors an explicit system property without consulting the baseline.
IN_TEST_TASKS='' IN_GRADLE_ARGS='--offline -Daxiom.export.tasks=:lib:test' run 0 normal
if grep -qx test-tasks log; then exit 1; fi
grep -q -- '--offline -Daxiom.export.tasks=:lib:test testClasses' log
IN_TEST_TASKS='' BAD_SCOPE=unitTest run 0 normal
says "::warning::'unitTest' does not name Gradle Test tasks"
[[ $(grep -c testClasses log) == 2 && $(grep -c axiom.export.tasks log) == 1 ]]
IN_TEST_TASKS='' NO_TASKS=1 run 0 normal
if grep -q axiom.export.tasks log; then exit 1; fi
export IN_VALIDATED_SUITES=unit
IN_STAGE1_GRAPH=missing run 0 normal
grep -q testClasses log
echo stale > status
NO_STAMP=1 run 3 none
SELECT_RC=1 run 0 full
test -s "$(sed -n 's/^diagnostic=//p' output)"
RUN_RC=1 run 1 none
IN_MODE=shadow run 2 none
IN_MODE=merge-check
export IN_COMPILE_TASKS=''
run 0 none
has selected-count=0
IN_TRUSTED_BATCH=missing run 0 full
says "They replace main-drift: write trusted-batch with 'axiom merge-batch'"
MERGE_RESULT=old-client run 0 full
must=$'[axiom-mq] MERGE_VERIFIED 1 PRs | MUST_RUN=1\n  -> MERGE_RUN test'
MERGE_RESULT=$must run 0 full
says 'Set compile-tasks to run only those'
# With compile-tasks: what is affected by the merge, except what a pull request has proven
export IN_COMPILE_TASKS=testClasses
MERGE_RESULT=$must run 0 none
grep -qx 'run other ' log
has selected-count=1
PROVEN=$'selected\nother' run 0 none
has selected-count=0
if grep -q '^run' log; then exit 1; fi
RUN_RC=1 run 1 none
SELECT_RC=1 run 0 full
IN_FULL_SUITE=true run 0 full
echo "Action pin, rollback, scoped preparation and failure checks passed"
