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
for name in ("install", "run"):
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
  phase) exit 1 ;;
  merge-check)
    [[ "$*" == *"--trusted-batch batch --main-commit abc --repo-id org/repo --suite unit" ]] || exit 1
    echo "${MERGE_RESULT:-[axiom-mq] MERGE_VERIFIED 1 PRs | MUST_RUN=0}"
    ;;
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
    echo selected > selected
    exit "${SELECT_RC:-0}" ;;
  run) exit "${RUN_RC:-0}" ;;
  verify) exit 2 ;;
  *) exit 1 ;;
esac
STUB
cat > gradle <<'STUB'
#!/usr/bin/env bash
echo "$*" >> "$RUNNER_TEMP/log"
if [[ "$*" == *--rerun-tasks* ]]; then
  [[ "$*" == '--no-build-cache --rerun-tasks :lib:test :other:test' ]] || exit 23
  exit "${FULL_RC:-0}"
fi
if [[ -z "${NO_STAMP:-}" ]]; then echo ok > status; fi
STUB
chmod +x .local/axiom-v9.9.8/bin/axiom gradle
if STUB_VERSION=9.9.9 bash install; then exit 1; fi
bash install
PATH="$(cat path):$PATH"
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
  bash ./run || rc=$?
  [[ "$rc" == "$1" ]] || { echo "Expected $1 got $rc"; exit 1; }
  if [[ "$2" == full ]]; then
    grep -qx 'full-suite=true' output
    grep -qx -- '--no-build-cache --rerun-tasks :lib:test :other:test' log
  elif grep -q -- '--rerun-tasks' log; then exit 1; fi
}
run 0 full
echo data > golden
mkdir bundle
for name in revision inventory inputs golden.axb; do echo data > "bundle/$name"; done
python3 "$GITHUB_ACTION_PATH/scripts/promotion-state.py" bundle bundle > bundle/checksums
IN_BASELINE_REVISION=data IN_GOLDEN=bundle/golden.axb run 0 scoped
IN_BASELINE_REVISION=stale IN_GOLDEN=bundle/golden.axb run 0 full
echo corrupted > bundle/golden.axb
IN_BASELINE_REVISION=data IN_GOLDEN=bundle/golden.axb run 0 full
IN_FULL_SUITE=true run 0 full
IN_FULL_SUITE=true FULL_RC=7 run 7 full
IN_FULL_SUITE=true IN_TEST_TASKS='' run 1 none
run 0 scoped
grep -q ':lib:axiomExportClasspath' log
grep -q -- '-Daxiom.export.tasks=:lib:test' log
PLAN=generated run 0 normal
grep -q testClasses log
PLAN=error run 0 normal
grep -q testClasses log
IN_VALIDATED_SUITES=other run 0 normal
if grep -q stage1 log; then exit 1; fi
IN_STAGE1_GRAPH=missing run 0 normal
grep -q testClasses log
echo stale > status
NO_STAMP=1 run 3 none
SELECT_RC=1 run 0 full
test -s "$(sed -n 's/^diagnostic=//p' output)"
RUN_RC=1 run 1 none
IN_MODE=shadow run 2 none
IN_MODE=merge-check
run 0 none
IN_TRUSTED_BATCH=missing run 0 full
MERGE_RESULT=old-client run 0 full
MERGE_RESULT=$'[axiom-mq] MERGE_VERIFIED 1 PRs | MUST_RUN=1\n  -> MERGE_RUN test' run 0 full
IN_FULL_SUITE=true run 0 full
echo "Action pin, rollback, scoped preparation and failure checks passed"
