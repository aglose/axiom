#!/usr/bin/env bash
# Sourced by action.yml and promote-action.sh. Never upload classpaths, environment
# sidecars, witness files or PR-controlled data as part of a diagnostic.
quarantine() {
  local report
  report=$(mktemp "$RUNNER_TEMP/axiom-diagnostic.XXXXXXXX")
  printf 'mode=%s\nreason=%s\nrevision=%s\n' "$IN_MODE" "$1" "$GITHUB_SHA" > "$report"
  if [[ -f "$2" ]]; then
    shasum -a 256 < "$2" | awk '{ print "sha256=" $1 }' >> "$report"
  fi
  echo "::warning::Quarantining baseline for this job ($1)."
  {
    echo "diagnostic=$report"
    echo "diagnostic-name=${report##*.}"
  } >> "$GITHUB_OUTPUT"
}

# Whether an Axiom up to 0.12 wrote this baseline. The current CLI refuses it: record it again.
old_baseline() {
  local header
  # Packed stores put the format marker inside gzip. Stop after the header. gzip
  # can exit on a closed pipe when head has enough bytes for a large baseline.
  if [[ "$(head -c 2 "$1" 2>/dev/null | LC_ALL=C tr -d '\0')" == $'\037\213' ]]; then
    header=$(gzip -dc < "$1" 2>/dev/null | head -c 18 | LC_ALL=C tr -d '\0' || true)
  else
    header=$(head -c 18 "$1" 2>/dev/null | LC_ALL=C tr -d '\0')
  fi
  case "$header" in
    AXB[12]* | '#AXIOM-GOLDEN-V'[123]*) return 0 ;;
    *) return 1 ;;
  esac
}

reason_text() {
  case "$1" in
    missing-golden) echo "There is no baseline at $IN_GOLDEN." ;;
    old-baseline) echo "The baseline at $IN_GOLDEN was written by an older Axiom. Record it again with this version." ;;
    stale-parent) echo "The baseline is not from commit $IN_BASELINE_REVISION." ;;
    corrupt-parent) echo "The baseline files are damaged." ;;
    selection-*) echo "axiom select could not use the baseline (exit ${1#selection-})." ;;
    missing-batch) echo "merge-check needs attestations, trusted-batch, main-commit and suite. They replace main-drift: write trusted-batch with 'axiom merge-batch'." ;;
    unverified-results) echo "The signed results of the pull requests could not be verified. The step before this one says why." ;;
    rejected-batch) echo "axiom merge-check refused the batch." ;;
    merge-rerun) echo "Tests must run on the merge. Set compile-tasks to run only those." ;;
    *) echo "$1" ;;
  esac
}

# list_test_tasks all|run [ARG...]: Gradle paths of every Test task, or of those the arguments would run.
# Call it in a subshell: it turns glob expansion off.
list_test_tasks() {
  local all=false list word args=()
  set -f
  # Gradle refuses both --configuration-cache and its opposite. This build must configure.
  for word in $IN_GRADLE_ARGS; do [[ "$word" == *configuration-cache* ]] || args+=("$word"); done
  args+=(--dry-run --no-configuration-cache)
  if [[ "$1" == all ]]; then all=true; args+=(help); fi
  shift
  list=$(mktemp "$RUNNER_TEMP/axiom-tasks.XXXXXXXX")
  # shellcheck disable=SC2086 # words, as everywhere in this action
  (cd "$IN_REPO" && AXIOM_TASK_LIST="$list" AXIOM_TASK_LIST_ALL="$all" $IN_GRADLE_COMMAND \
    -I "$GITHUB_ACTION_PATH/scripts/test-tasks.init.gradle.kts" "${args[@]}" "$@") >&2 || return 1
  sort -u "$list"
}

# The words of test-tasks that can name a Test task. Options such as --continue cannot.
export_scope() {
  local word out=()
  set -f
  for word in $1; do [[ "$word" == -* ]] || out+=("$word"); done
  echo "${out[*]-}"
}

# gradle_export SCOPE COMMAND...: runs a build that exports the manifest of these tasks. A name that is no Test task
# (a lifecycle task such as allTests, or one that is gone) is resolved with a dry run, which only then costs time.
gradle_export() {
  local scope=$1 log rc=0 resolved=''
  shift
  if [[ -z "$scope" || "$IN_GRADLE_ARGS" == *-Daxiom.export.tasks=* ]]; then "$@"; return; fi
  log=$(mktemp "$RUNNER_TEMP/axiom-export.XXXXXXXX")
  "$@" "-Daxiom.export.tasks=$scope" 2>&1 | tee "$log" || rc=$?
  # The export script's two messages: none of the names, or only some of them, is a Test task
  if ! grep -qE 'names no enabled Gradle Test task|did not match an enabled Gradle Test task' "$log"; then return "$rc"; fi
  if [[ -n "$IN_TEST_TASKS" ]]; then
    # shellcheck disable=SC2086
    resolved=$(set -f; list_test_tasks run $IN_TEST_TASKS | tr '\n' ' ') || resolved=''
  fi
  if [[ -n "${resolved// /}" ]]; then
    echo "[axiom] Exporting the Test tasks that '$scope' runs: $resolved"
    set -- "$@" "-Daxiom.export.tasks=${resolved% }"
  else
    echo "::warning::'$scope' does not name Gradle Test tasks. Exporting the default ones."
  fi
  # The export task appends rows
  local manifest="${MANIFEST:-${AXIOM_MANIFEST:-}}"
  if [[ -n "$manifest" ]]; then rm -f "$manifest" "$manifest.env"; fi
  "$@"
}

# Only a successful, unfiltered Gradle run can recover a missing baseline,
# failed proof or refused selection. Never retry a failing selected test.
full_suite() {
  local reason task skip=false tasks=() options=()
  reason=$(reason_text "$1")
  if [[ "$1" != forced ]]; then
    # There, nothing is wrong with the baseline
    [[ "$1" == merge-rerun || "$1" == unverified-results ]] || quarantine "$1" "$IN_GOLDEN"
    echo "::warning::Running the full suite. $reason"
  fi
  echo "full-suite=true" >> "$GITHUB_OUTPUT"
  split_words "$IN_TEST_TASKS"
  tasks=(${WORDS[@]+"${WORDS[@]}"})
  if [[ ${#tasks[@]} == 0 ]]; then
    # Workflows for v0.11.0 did not need test-tasks here. Those are the tasks that it selected from.
    local all
    all=$(list_test_tasks all) || all=''
    split_words "$(grep -E ':(test|jvmTest|testAndroidHostTest|[^:]*DebugUnitTest)$' <<<"$all" || true)"
    tasks=(${WORDS[@]+"${WORDS[@]}"})
    if [[ ${#tasks[@]} == 0 ]]; then
      echo "::error::$reason Set test-tasks to the complete unfiltered Gradle test suite, so that this job can run it."
      exit 1
    fi
    echo "::warning::test-tasks is not set. Running ${tasks[*]}. Set test-tasks if that is not your complete suite."
  fi
  for task in "${tasks[@]}"; do
    case "$task" in
      --continue) ;;
      -*) echo "::error::test-tasks must contain task names only, got $task"; exit 1 ;;
    esac
  done
  # The same configuration as any other build of this job, but nothing that leaves tests out
  split_words "$IN_GRADLE_ARGS"
  for task in ${WORDS[@]+"${WORDS[@]}"}; do
    if [[ "$skip" == true ]]; then skip=false; continue; fi
    case "$task" in
      --tests | -x | --exclude-task) skip=true ;;
      --tests=* | -x?* | --exclude-task=* | -m | --dry-run | -Daxiom.selected.file=*) ;;
      *) options+=("$task"); continue ;;
    esac
    echo "::warning::Leaving $task of gradle-args out of the full suite: it can exclude tests."
  done
  unset AXIOM_SELECTED_FILE AXIOM_FILTER
  split_words "$IN_GRADLE_COMMAND"
  (cd "$IN_REPO" && run_phase full-suite "${WORDS[@]}" ${options[@]+"${options[@]}"} --no-build-cache --rerun-tasks "${tasks[@]}")
  exit 0
}

# Both files must be from this invocation. A partially written task list must
# never turn a non-empty plan into a zero-work decision.
valid_plan() {
  python3 - "$1" "$2" "$3" "$4" <<'PY'
import json
import re
import sys
from pathlib import Path
plan, tasks, manifest = map(Path, sys.argv[1:4])
data = json.loads(plan.read_text())
names = tasks.read_text().splitlines()
ok = (data['fallbackToFull'] is False and data['mode'] == 'scoped'
      and names == data['gradleTasks'] and len(names) == data['preparedModulesCount']
      and all(re.fullmatch(r'(?::[\w.-]+)*:axiomExportClasspath', task) for task in names)
      and len(manifest.read_text().splitlines()) == data['verifiedReusedRows']
      and (names or data['verifiedReusedRows'] > 0))
if not ok:
    sys.exit(1)
# Generated code can be consumed across module boundaries without an
# explicit project dependency. Restrict reuse to ordinary sources.
for change in data['classifications']:
    path = Path(change['relPath'])
    if (path.suffix not in {".kt", ".java"} or "src" not in path.parts
            or set(path.parts) & {"generated", "ksp", "kapt", "processor", "processors"}):
        sys.exit(1)
# Don't ask refreshed projects to export a task from a reused project.
# A short task name is ambiguous when the build has multiple projects.
requested = sys.argv[4].replace(",", " ").split()
if requested:
    modules = {task.rsplit(":", 1)[0] for task in names}
    scope = [task for task in requested if task.startswith(":") and task.rsplit(":", 1)[0] in modules]
    reused = {row.split("\t")[0].rstrip(":") + ":" + row.split("\t")[1]
              for row in manifest.read_text().splitlines()}
    if set(scope) | reused != set(requested):
        sys.exit(1)
    if any(not task.startswith(":") for task in requested) or (names and not scope):
        sys.exit(1)
    print(" ".join(scope))
PY
}

# Why the baseline of main cannot be used, as a reason for reason_text. Prints nothing if it can.
baseline_problem() {
  local base
  [[ -s "$IN_GOLDEN" ]] || { echo missing-golden; return; }
  if old_baseline "$IN_GOLDEN"; then echo old-baseline; return; fi
  [[ -n "${IN_BASELINE_REVISION:-}" ]] || return 0
  base=$(dirname "$IN_GOLDEN")
  [[ "$IN_GOLDEN" == */golden.axb && -s "$base/revision" && $(cat "$base/revision") == "$IN_BASELINE_REVISION" ]] ||
    { echo stale-parent; return; }
  python3 "$GITHUB_ACTION_PATH/scripts/promotion-state.py" bundle "$base" | cmp -s - "$base/checksums" || echo corrupt-parent
}

# What an earlier push of the same pull request recorded (mode record-push). It is an extra: a store that is missing,
# damaged or from an older Axiomatic is ignored, and the baseline of main decides alone.
push_checksums() { (cd "$1" && shasum -a 256 golden.axb revision pull-request); }
push_store() {
  [[ -s "$1/golden.axb" ]] || return 0
  if [[ -f "$1/pull-request" && -s "$1/checksums" ]] && push_checksums "$1" 2>/dev/null | cmp -s - "$1/checksums" &&
     ! old_baseline "$1/golden.axb"; then
    echo "$1/golden.axb"
  else
    echo "::notice::Ignoring the recording of an earlier push: it is damaged or from another version." >&2
  fi
}
# Either selection is valid on its own, so the smaller one runs.
fewer_tests() { (( $(grep -c . "$1") < $(grep -c . "$2") )); }
