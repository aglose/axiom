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
  echo "diagnostic=$report" >> "$GITHUB_OUTPUT"
}

# Only a successful, unfiltered Gradle run can recover a missing baseline,
# failed proof or refused selection. Never retry a failing selected test.
full_suite() {
  [[ "$1" == forced ]] || quarantine "$1" "$IN_GOLDEN"
  echo "full-suite=true" >> "$GITHUB_OUTPUT"
  split_words "$IN_TEST_TASKS"
  if [[ ${#WORDS[@]} == 0 ]]; then
    echo "::error::Set test-tasks to the complete unfiltered Gradle test suite."
    exit 1
  fi
  local tasks=("${WORDS[@]}")
  local task
  for task in "${tasks[@]}"; do
    [[ "$task" != -* ]] || { echo "::error::test-tasks must contain task names only"; exit 1; }
  done
  unset AXIOM_SELECTED_FILE AXIOM_FILTER
  split_words "$IN_GRADLE_COMMAND"
  (cd "$IN_REPO" && run_phase full-suite "${WORDS[@]}" --no-build-cache --rerun-tasks "${tasks[@]}")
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
