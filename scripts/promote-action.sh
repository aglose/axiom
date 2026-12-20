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
if [[ "$CACHE_HIT" == true ]]; then
  [[ $(cat "$base/revision") == "$PARENT" ]] || fail "Cached revision does not match first parent"
  git diff --no-ext-diff --no-textconv "$PARENT" "$head" -- > "$work/changes.diff"
else
  [[ ! -e "$base" ]] || fail "Unexpected files after cache miss"
  export AXIOM_FULL_CAPTURE=true
  mkdir "$work/seed"
  : > "$work/changes.diff"
fi

# As in pr mode, Gradle inputs are whitespace-separated words, never evaluated as shell.
# shellcheck disable=SC2206
gradle=("$IN_GRADLE_COMMAND" $IN_GRADLE_ARGS)
# shellcheck disable=SC2206
compile=($IN_COMPILE_TASKS)
(( ${#compile[@]} )) || fail "Set compile-tasks for the complete target"
inventory="$GITHUB_ACTION_PATH/scripts/promotion-inventory.py"

if [[ "$IN_MODE" == promote ]]; then
  [[ -n "$IN_TEST_TASKS" ]] || fail "Set test-tasks for JVM capture"
  # shellcheck disable=SC2206
  compile+=(-I "$(axiom path export-init)" $IN_EXPORT_TASKS)
else
  [[ -n "$IN_TARGET" && -n "$IN_VARIANT" && -x "$IN_APKSIM_CAPTURE" ]] || fail "Set target, variant and apksim-capture"
fi
"${gradle[@]}" -I "$(axiom path build-status-init)" "${compile[@]}"
[[ -s "$AXIOM_BUILD_STATUS" ]] || fail "Missing build status"
if [[ -n "$IN_INVENTORY_COMMAND" ]]; then
  "$IN_INVENTORY_COMMAND" > "$AXIOM_INVENTORY"
elif [[ "$IN_MODE" == promote ]]; then
  if [[ "$AXIOM_FULL_CAPTURE" == false ]]; then
    # shellcheck disable=SC2086
    AXIOM_LIST_ONLY=true AXIOM_DISCOVERY_DIR="$work/discovery" "${gradle[@]}" \
      -I "$GITHUB_ACTION_PATH/scripts/inventory.init.gradle.kts" --no-build-cache $IN_TEST_TASKS
    python3 "$inventory" jvm "$work/discovery" > "$work/listed"
    # Allow an empty listing to force a verified full capture below.
  fi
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
  if [[ "$AXIOM_FULL_CAPTURE" == false ]]; then
    axiom select "${jvm[@]}" --golden "$base/golden.axb" --build-status "$AXIOM_BUILD_STATUS" \
      --gradle-filter-out "$AXIOM_FILTER" --out "$work/ids"
    if [[ -z "$IN_INVENTORY_COMMAND" ]]; then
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
    capture=(-I "$(axiom path shadow-init)" "-Daxiom.witness.dir=$work/witness" --no-build-cache --rerun-tasks)
    if [[ ! -e "$AXIOM_INVENTORY" ]]; then
      export AXIOM_DISCOVERY_DIR="$work/executed"
      capture+=(-I "$GITHUB_ACTION_PATH/scripts/inventory.init.gradle.kts")
    fi
    if [[ "$AXIOM_FULL_CAPTURE" == false ]]; then
      capture+=(-I "$(axiom path filter-init)" "-Daxiom.selected.file=$AXIOM_FILTER")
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
  axiom promote "${common[@]}" --manifest "$AXIOM_MANIFEST" \
    --golden "$golden" --witness-dir "$work/witness"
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
    axiom snapshot --repo . --target "$IN_TARGET" --witness-dir "$work/witness" --out "$work/seed/golden.axg"
    identity=(--golden "$work/seed/golden.axg" --deps "$AXIOM_FRESH_DEPS" --base-revision "$head")
    axiom apksim-baseline "${identity[@]}" --target "$IN_TARGET" --variant "$IN_VARIANT" --out "$work/seed/baseline.json"
    apk+=("${identity[@]}" --baseline "$work/seed/baseline.json")
  fi
  axiom apksim-promote "${common[@]}" "${apk[@]}"
fi
[[ $(git rev-parse HEAD) == "$head" ]] || fail "Checkout changed during capture"
cp "$AXIOM_INVENTORY" "$work/next/inventory"
mkdir -p "$(dirname "$base")"
if [[ "$CACHE_HIT" == true ]]; then mv "$base" "$work/previous"; fi
mv "$work/next" "$base"
echo "baseline-dir=$base" >> "$GITHUB_OUTPUT"
echo "full-capture=$AXIOM_FULL_CAPTURE" >> "$GITHUB_OUTPUT"
