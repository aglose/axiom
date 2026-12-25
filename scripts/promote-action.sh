#!/usr/bin/env bash
# Called by the composite action after restoring the first parent's immutable cache.
set -euo pipefail
set -f
fail() { echo "::error::$*" >&2; exit 1; }

cd "$IN_REPO"
head=$(git rev-parse HEAD)
[[ "$head" == "$GITHUB_SHA" ]] || fail "Checkout must match the push SHA"
work=$(mktemp -d "$RUNNER_TEMP/axiom-capture.XXXXXXXX")
base="$GITHUB_WORKSPACE/$CACHE_PATH"
mkdir "$work/witness" "$work/xml"
printf '%s\n' "$head" > "$work/revision"
export AXIOM_BUILD_STATUS="$work/build-status"
export AXIOM_MANIFEST="$work/classpaths.tsv"
export AXIOM_INVENTORY="$work/inventory"
export AXIOM_FILTER="$work/filter"
export AXIOM_FRESH_DEPS="$work/deps.json.gz"
export AXIOM_XML="$work/xml"
export AXIOM_FULL_CAPTURE=false
source "$GITHUB_ACTION_PATH/scripts/action-fallback.sh"
state="$GITHUB_ACTION_PATH/scripts/promotion-state.py"
force_capture() {
  export AXIOM_FULL_CAPTURE=true
  mkdir -p "$work/seed"
  : > "$work/changes.diff"
}

case "${IN_FULL_SUITE:-false}" in
  true) force_capture ;;
  false)
    if [[ "$CACHE_HIT" != true ]]; then
      force_capture
    elif [[ ! -s "$base/revision" || $(cat "$base/revision") != "$PARENT" ]] ||
         ! python3 "$state" bundle "$base" | cmp -s - "$base/checksums"; then
      quarantine stale-or-corrupt-parent "$base/golden.axb"
      force_capture
    else
      git diff --no-ext-diff --no-textconv "$PARENT" "$head" -- > "$work/changes.diff"
    fi ;;
  *) fail "full-suite must be true or false" ;;
esac

# As in pr mode, Gradle inputs are whitespace-separated words, never evaluated as shell.
# shellcheck disable=SC2206
gradle=("$IN_GRADLE_COMMAND" $IN_GRADLE_ARGS)
# shellcheck disable=SC2206
compile=($IN_COMPILE_TASKS)
(( ${#compile[@]} )) || fail "Set compile-tasks for the complete target"
inventory="$GITHUB_ACTION_PATH/scripts/promotion-inventory.py"

if [[ "$IN_MODE" == promote ]]; then
  [[ -n "$IN_TEST_TASKS" ]] || fail "Set test-tasks for JVM capture"
  scope=$(export_scope "$IN_TEST_TASKS")
  # shellcheck disable=SC2206
  compile+=(-I "$(axiom path export-init)" $IN_EXPORT_TASKS)
else
  [[ -n "$IN_TARGET" && -n "$IN_VARIANT" && -x "$IN_APKSIM_CAPTURE" ]] || fail "Set target, variant and apksim-capture"
fi
gradle_export "${scope:-}" "${gradle[@]}" -I "$(axiom path build-status-init)" "${compile[@]}"
[[ -s "$AXIOM_BUILD_STATUS" ]] || fail "Missing build status"
if [[ -n "$IN_INVENTORY_COMMAND" ]]; then
  "$IN_INVENTORY_COMMAND" > "$AXIOM_INVENTORY"
elif [[ "$IN_MODE" == promote ]]; then
  python3 "$state" inputs "$AXIOM_MANIFEST" > "$work/inputs"
elif python3 "$inventory" apksim "$IN_VARIANT" > "$AXIOM_INVENTORY"; then
  :
else
  rc=$?
  [[ $rc == 3 ]] || fail "APKSim discovery failed"
  echo "[axiom] No local APKSim launcher or unique APK pair. Discovering from full capture XML."
  export AXIOM_FULL_CAPTURE=true
  mkdir -p "$work/seed"
  : > "$work/changes.diff"
  rm "$AXIOM_INVENTORY"
fi
if [[ -e "$AXIOM_INVENTORY" ]]; then
  grep -q '[^[:space:]]' "$AXIOM_INVENTORY" || fail "Empty inventory"
fi
common=(--repo . --build-status "$AXIOM_BUILD_STATUS" --target-revision "$head"
  --results-revision "$work/revision" --inventory "$AXIOM_INVENTORY" --out "$work/next")
if [[ "$IN_MODE" == promote ]]; then
  jvm=(--repo . --manifest "$AXIOM_MANIFEST")
  if [[ -n "$IN_TARGET" ]]; then jvm+=(--target "$IN_TARGET"); common+=(--target "$IN_TARGET"); fi
  reuse=false
  if [[ "$AXIOM_FULL_CAPTURE" == false ]]; then
    if ! axiom select "${jvm[@]}" --golden "$base/golden.axb" --build-status "$AXIOM_BUILD_STATUS" \
      --gradle-filter-out "$AXIOM_FILTER" --out "$work/ids"; then
      quarantine rejected-selection "$base/golden.axb"
      force_capture
    elif [[ -z "$IN_INVENTORY_COMMAND" && -s "$work/inputs" && -f "$work/ids" &&
            ! -s "$work/ids" && ! -s "$AXIOM_FILTER" ]] &&
         cmp -s "$work/inputs" "$base/inputs" &&
         git diff --quiet "$PARENT" "$head" -- && git diff --quiet HEAD --; then
      echo "[axiom] Reusing verified inventory and snapshot on unchanged tree"
      cp "$base/inventory" "$AXIOM_INVENTORY"
      reuse=true
    elif [[ -z "$IN_INVENTORY_COMMAND" ]]; then
      # shellcheck disable=SC2086
      AXIOM_LIST_ONLY=true AXIOM_DISCOVERY_DIR="$work/discovery" "${gradle[@]}" \
        -I "$GITHUB_ACTION_PATH/scripts/inventory.init.gradle.kts" --no-build-cache $IN_TEST_TASKS
      python3 "$inventory" jvm "$work/discovery" > "$work/listed"
      # Dry runs can omit factories or expose display names. Accept additions
      # only when selection independently identified the same new test IDs.
      if python3 "$inventory" reconcile "$work" "$base/inventory"; then
        cp "$work/listed" "$AXIOM_INVENTORY"
      else
        [[ $? == 3 ]] || fail "Could not reconcile Gradle test discovery"
        echo "[axiom] Gradle discovery differs from recorded or selected IDs. Refreshing the full suite."
        export AXIOM_FULL_CAPTURE=true
        mkdir -p "$work/seed"
      fi
    fi
  fi
  if [[ "$AXIOM_FULL_CAPTURE" == false && -n "$IN_INVENTORY_COMMAND" ]]; then
    # Include newly inventoried invocations even when discovery selected only a bare method.
    LC_ALL=C awk 'FILENAME==ARGV[1] {known[$0]=1; next} NF && !($0 in known)' \
      "$base/inventory" "$AXIOM_INVENTORY" > "$work/new"
    if [[ -s "$work/new" ]]; then
      cat "$work/ids" "$work/new" > "$AXIOM_FILTER"
    fi
  fi
  if [[ "$AXIOM_FULL_CAPTURE" == false && -s "$work/ids" && ! -s "$AXIOM_FILTER" ]]; then
    fail "Missing Gradle filter for selected tests"
  fi
  if [[ "$AXIOM_FULL_CAPTURE" == true || -s "$AXIOM_FILTER" ]]; then
    capture=(-I "$(axiom path shadow-init)" "-Daxiom.witness.dir=$work/witness" --no-build-cache)
    if [[ ! -e "$AXIOM_INVENTORY" ]]; then
      export AXIOM_DISCOVERY_DIR="$work/executed"
      capture+=(-I "$GITHUB_ACTION_PATH/scripts/inventory.init.gradle.kts")
    fi
    if [[ "$AXIOM_FULL_CAPTURE" == false ]]; then
      capture+=(-I "$(axiom path filter-init)" "-Daxiom.selected.file=$AXIOM_FILTER" -Daxiom.filter.requireAll=true)
    fi
    # shellcheck disable=SC2086
    "${gradle[@]}" "${capture[@]}" $IN_TEST_TASKS
  fi
  if [[ "$AXIOM_FULL_CAPTURE" == true ]]; then
    if [[ ! -e "$AXIOM_INVENTORY" ]]; then
      python3 "$inventory" recorded "$work" > "$AXIOM_INVENTORY"
    fi
    axiom snapshot "${jvm[@]}" --witness-dir "$work/witness" --out "$work/seed/golden.axg"
    golden="$work/seed/golden.axg"
  else
    golden="$base/golden.axb"
  fi
  if [[ "$reuse" == true ]]; then
    mkdir "$work/next"
    cp "$base/golden.axb" "$work/revision" "$work/next/"
  else
    axiom promote "${common[@]}" --manifest "$AXIOM_MANIFEST" \
      --golden "$golden" --witness-dir "$work/witness"
  fi
  touch "$work/inputs"
  cp "$work/inputs" "$work/next/"
else
  apk=(--target "$IN_TARGET" --variant "$IN_VARIANT" --diff-file "$work/changes.diff")
  [[ -z "$IN_REQUIRED" ]] || apk+=(--required "$IN_REQUIRED")
  if [[ "$AXIOM_FULL_CAPTURE" == false ]]; then
    apk+=(--golden "$base/golden.axb" --baseline "$base/baseline.json" --deps "$base/deps.json" --base-revision "$PARENT")
    axiom apksim-select "${apk[@]}" --repo . --strict-build-files --inventory "$AXIOM_INVENTORY" \
      --target-revision "$head" --report "$work/report.json" --out "$AXIOM_FILTER"
  fi
  if [[ "$AXIOM_FULL_CAPTURE" == true || -s "$AXIOM_FILTER" ]]; then
    "$IN_APKSIM_CAPTURE"
    if [[ ! -e "$AXIOM_INVENTORY" ]]; then
      python3 "$inventory" xml "$AXIOM_XML" > "$AXIOM_INVENTORY"
    fi
    apk+=(--fresh-deps "$AXIOM_FRESH_DEPS" --xml "$AXIOM_XML")
  fi
  if [[ "$AXIOM_FULL_CAPTURE" == true ]]; then
    axiom snapshot --allow-empty --repo . --target "$IN_TARGET" --witness-dir "$work/witness" --out "$work/seed/golden.axg"
    identity=(--golden "$work/seed/golden.axg" --deps "$AXIOM_FRESH_DEPS" --base-revision "$head")
    axiom apksim-baseline "${identity[@]}" --target "$IN_TARGET" --variant "$IN_VARIANT" --out "$work/seed/baseline.json"
    apk+=("${identity[@]}" --baseline "$work/seed/baseline.json")
  fi
  axiom apksim-promote "${common[@]}" "${apk[@]}"
fi
[[ $(git rev-parse HEAD) == "$head" ]] || fail "Checkout changed during capture"
cp "$AXIOM_INVENTORY" "$work/next/inventory"
mkdir -p "$(dirname "$base")"
python3 "$state" bundle "$work/next" > "$work/next/checksums"
# A runner can lose a job between restore and save. Save only the complete
# new bundle. Remote keys include the immutable SHA, never a moving alias.
if [[ -e "$base" ]]; then mv "$base" "$work/previous"; fi
if ! mv "$work/next" "$base"; then
  if [[ -d "$work/previous" ]]; then mv "$work/previous" "$base"; fi
  fail "Could not stage promotion"
fi
echo "baseline-dir=$base" >> "$GITHUB_OUTPUT"
echo "full-capture=$AXIOM_FULL_CAPTURE" >> "$GITHUB_OUTPUT"
