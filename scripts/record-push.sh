#!/usr/bin/env bash
# Called by the composite action in a job of its own (mode record-push): runs what this push of a pull request affects
# once more, recorded, so that later pushes of the same pull request can leave out what passed.
# Nobody waits for this job, and nothing depends on it: without a store the next push compares with main or an older push.
# So whatever goes wrong here is a warning, and no store.
set -euo pipefail
set -f
not_recorded() {
  echo "::${2:-warning}::This push was not recorded: $1. Later pushes of this pull request only run more tests."
  echo "recorded=false" >> "$GITHUB_OUTPUT"
  exit 0
}
source "$GITHUB_ACTION_PATH/scripts/action-fallback.sh"
IN_GOLDEN=$(cd "$(dirname "$IN_GOLDEN")" 2>/dev/null && pwd)/$(basename "$IN_GOLDEN")
store="$GITHUB_WORKSPACE/$PUSH_PATH"
cd "$IN_REPO"
head=$(git rev-parse HEAD)
work=$(mktemp -d "$RUNNER_TEMP/axiom-push.XXXXXXXX")
mkdir "$work/witness"
printf '%s\n' "$head" > "$work/revision"
export MANIFEST="$work/classpaths.tsv"
status="$work/build-status"

[[ "$IN_FULL_SUITE" != true ]] || not_recorded "full-suite is on" notice
[[ -n "${IN_TEST_TASKS//[[:space:]]/}" && -n "${IN_COMPILE_TASKS//[[:space:]]/}" ]] || {
  echo "::error::mode record-push needs compile-tasks and test-tasks, as in the pr job"; exit 1;
}
problem=$(baseline_problem)
[[ -z "$problem" ]] || not_recorded "$(reason_text "$problem")" notice

# shellcheck disable=SC2206 # words, never evaluated as shell
gradle=($IN_GRADLE_COMMAND $IN_GRADLE_ARGS)
# shellcheck disable=SC2086
gradle_export "$(export_scope "$IN_TEST_TASKS")" "${gradle[@]}" -I "$(axiom path build-status-init)" "-Daxiom.buildStatus=$status" \
  -I "$(axiom path export-init)" "-Daxiom.manifest=$MANIFEST" $IN_COMPILE_TASKS $IN_EXPORT_TASKS || not_recorded "it does not compile"

common=(--repo . --manifest "$MANIFEST" --build-status "$status")
if [[ -n "$IN_TARGET" ]]; then common+=(--target "$IN_TARGET"); fi
golden="$IN_GOLDEN"
axiom select "${common[@]}" --golden "$golden" --out "$work/ids" --gradle-filter-out "$work/filter" ||
  not_recorded "the selection was refused"
if [[ -n "$(push_store "$store")" ]] &&
   axiom select "${common[@]}" --golden "$store/golden.axb" --out "$work/push-ids" --gradle-filter-out "$work/push-filter" &&
   fewer_tests "$work/push-ids" "$work/ids"; then
  golden="$store/golden.axb"
  mv "$work/push-ids" "$work/ids"
  mv "$work/push-filter" "$work/filter"
fi
[[ -s "$work/ids" ]] || not_recorded "it affects no test that has to run" notice
[[ -s "$work/filter" ]] || not_recorded "the selection has no Gradle filter"

# Tests may fail: they stay selected until they pass. promote refuses a run that did not finish.
# shellcheck disable=SC2086
"${gradle[@]}" -I "$(axiom path shadow-init)" "-Daxiom.witness.dir=$work/witness" --no-build-cache \
  -I "$(axiom path filter-init)" "-Daxiom.selected.file=$work/filter" --continue $IN_TEST_TASKS ||
  echo "[axiom] The recorded run has failures. The tests without a pass run again on the next push."
[[ $(git rev-parse HEAD) == "$head" ]] || not_recorded "the checkout changed during the run"
axiom promote --pull-request "${common[@]}" --golden "$golden" --witness-dir "$work/witness" \
  --results-revision "$work/revision" --target-revision "$head" --out "$work/next" || not_recorded "the recording is not complete"
push_checksums "$work/next" > "$work/next/checksums"
if [[ -e "$store" ]]; then mv "$store" "$work/previous"; fi
mkdir -p "$(dirname "$store")"
mv "$work/next" "$store"
echo "recorded=true" >> "$GITHUB_OUTPUT"
