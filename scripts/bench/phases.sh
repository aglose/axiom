#!/usr/bin/env bash
# phases.sh <work-dir> [modules=24]
#
# Measures every step of an Axiomatic job on a generated project (gen-fixture.py), each one under
# `axiomatic phase`: wall time, memory by kind of process, and what is still held when the step
# ends.
#   1. compile and the plain Gradle test job
#   2. the capture (the same tests under the recorder): with the build's own forking
#      (-Daxiom.isolation=jvm) and as recorded by default (one test JVM per class); snapshot, pack
#   3. a change to one method in each of the first k modules, for every k of DRIFT: compile,
#      select, run. k=1 is a pull request against a fresh golden store; larger k is the same
#      pull request against a store that is k-1 changes behind main
#   4. the whole suite under `axiomatic run`: one job, then the fast and the heavy lane as two jobs
#   5. the whole suite with the tests of one module broken: when is the first failure known?
#   6. the whole suite once more for every entry of REPLAY_VARIANTS
# and prints when the first failure was known and when each kind of worker was done.
#
#   HEAVY_SECONDS=30                extra CPU seconds in the ArchUnit class (default 0), when the fixture is generated
#   DRIFT="1 4 12"                  the k of step 3
#   AXIOM=<CLI binary>              default: axiomatic, then axiom on PATH
#   AXIOM_HOME=<install or checkout> where the jars and init scripts are (default: `axiomatic path home`)
#   GRADLE=<gradle command>         default: gradle
#   RUN_ARGS="--max-workers 4"      extra arguments for every `axiomatic run`
#   REPLAY_VARIANTS="--threads 2;--threads 4;--stop-build-daemons"
#                                   step 6, separated by ;. --stop-build-daemons goes last: nothing
#                                   after it has a daemon alive. Leave it out on a machine where
#                                   other builds are running: on macOS it stops all of the user's
#   RERUN_TASKS=1                   also time the capture with --rerun-tasks (it recompiles everything)
#
# Results: <work-dir>/axiom/phases-<time>.tsv and logs-<time>/ with the log of every step and the
# run-*.metrics of every `axiomatic run`. medians.py prints the medians over several runs of this script.
# Publish numbers only with: the machine (CPUs, memory, OS), the JDK and Gradle versions, whether
# the Gradle build cache and daemons were warm, and the median of repeated runs.
set -uo pipefail

if [ $# -lt 1 ]; then
  sed -n '2,33p' "$0" | sed 's/^# \{0,1\}//'
  exit 1
fi
mkdir -p "$1"
W="$(cd "$1" && pwd)"
MODULES="${2:-24}"
HERE="$(cd "$(dirname "$0")" && pwd)"
AXIOM="${AXIOM:-$(command -v axiomatic || echo axiom)}"
GRADLE="${GRADLE:-gradle}"
export AXIOM_HOME="${AXIOM_HOME:-$("$AXIOM" path home)}"
FX="$W/fixture"
OUT="$W/axiom"
STAMP="$(date +%Y%m%d-%H%M%S)"
LOG="$OUT/phases-$STAMP.tsv"
LOGS="$OUT/logs-$STAMP"
mkdir -p "$OUT" "$LOGS"

if [ ! -d "$FX" ]; then
  python3 "$HERE/gen-fixture.py" "$FX" "$MODULES" "${HEAVY_SECONDS:-0}"
fi
MODULES="$(find "$FX" -maxdepth 1 -type d -name 'm[0-9]*' | wc -l | tr -d ' ')"

# shellcheck disable=SC2206 # word splitting is the point
RUN_EXTRA=(${RUN_ARGS:-})

# phase <name> <command...>: runs it under `axiomatic phase`, output to a log file; never stops the script
phase() {
  local name="$1"
  shift
  "$AXIOM" phase --name "$name" --log "$LOG" -- "$@" > "$LOGS/$name.log" 2>&1
  tail -n 1 "$LOGS/$name.log"
  return 0
}
# shellcheck disable=SC2206 # GRADLE may be a command with arguments
GRADLE_FX=($GRADLE -p "$FX" --console=plain)

echo "== machine: $(uname -sm), $(getconf _NPROCESSORS_ONLN) CPUs; $("$AXIOM" --version); $(java -version 2>&1 | head -n 1); $("$GRADLE" --version 2>/dev/null | grep '^Gradle')"
echo "== fixture: $FX ($(find "$FX" -name '*Test.java' | wc -l | tr -d ' ') test classes)"

WITNESS="$OUT/witness"
MANIFEST="$OUT/classpaths.tsv"
STATUS="$OUT/build-status.txt"
SHADOW=(-I "$("$AXIOM" path shadow-init)" "-Daxiom.home=$AXIOM_HOME" "-Daxiom.witness.dir=$WITNESS")
EXPORT=(-I "$("$AXIOM" path export-init)" "-Daxiom.manifest=$MANIFEST")
BUILD_STATUS=(-I "$("$AXIOM" path build-status-init)" "-Daxiom.buildStatus=$STATUS")

# 1. The build every job needs, and the unit test job a team already has
phase compile "${GRADLE_FX[@]}" --build-cache testClasses
# cleanTest and no build cache: the tests really run, as they do under the recorder
phase gradle-tests "${GRADLE_FX[@]}" cleanTest test

# 2. Capture: the same tests under the recording agent, and the class path export.
# First with the build's own forking, to see what one test JVM per class (the default) costs
phase capture-shared-jvm "${GRADLE_FX[@]}" -I "$("$AXIOM" path shadow-init)" "-Daxiom.home=$AXIOM_HOME" \
  "-Daxiom.witness.dir=$OUT/witness-shared-jvm" -Daxiom.isolation=jvm test
: > "$MANIFEST"
phase capture "${GRADLE_FX[@]}" "${SHADOW[@]}" "${EXPORT[@]}" test axiomExportClasspath
if [ "${RERUN_TASKS:-0}" = "1" ]; then
  : > "$MANIFEST"
  phase capture-rerun-tasks "${GRADLE_FX[@]}" "${SHADOW[@]}" "${EXPORT[@]}" test axiomExportClasspath --rerun-tasks
fi
phase snapshot "$AXIOM" snapshot --repo "$FX" --witness-dir "$WITNESS" --out "$OUT/golden.axg"
phase pack "$AXIOM" pack --golden "$OUT/golden.axg" --out "$OUT/golden.axb"

# axiom_run <name> <arguments of axiom run...>: one `axiomatic run` as a phase, metrics in the logs directory
RUNS=()
axiom_run() {
  local name="$1"
  shift
  RUNS+=("$name")
  phase "$name" "$AXIOM" run --manifest "$MANIFEST" --golden "$OUT/golden.axb" \
    --metrics-out "$LOGS/run-$name.metrics" "$@" "${RUN_EXTRA[@]+"${RUN_EXTRA[@]}"}"
}

# 3. One method changes in each of the first k modules
lib_of() {
  local m
  m="$(printf 'm%02d' "$1")"
  echo "$FX/$m/src/main/java/synth/$m/Lib.java"
}
for k in ${DRIFT:-1 4 12}; do
  if [ "$k" -gt "$MODULES" ]; then continue; fi
  for ((i = 0; i < k; i++)); do
    cp "$(lib_of "$i")" "$OUT/Lib-$i.java.orig"
    sed 's/sb.append(part).append(k % 10);/sb.append(part).append((k + 1) % 10);/' "$OUT/Lib-$i.java.orig" > "$(lib_of "$i")"
  done
  : > "$MANIFEST"
  phase "change$k-compile" "${GRADLE_FX[@]}" --build-cache "${BUILD_STATUS[@]}" "${EXPORT[@]}" testClasses axiomExportClasspath
  phase "change$k-select" "$AXIOM" select --repo "$FX" --golden "$OUT/golden.axb" --manifest "$MANIFEST" \
    --build-status "$STATUS" --out "$OUT/selected-change$k.txt"
  axiom_run "change$k-run" --tests "@$OUT/selected-change$k.txt" --build-status "$STATUS"
  for ((i = 0; i < k; i++)); do
    cp "$OUT/Lib-$i.java.orig" "$(lib_of "$i")"
  done
done
: > "$MANIFEST"
phase restore-compile "${GRADLE_FX[@]}" --build-cache "${EXPORT[@]}" testClasses axiomExportClasspath

# 4. The whole suite under `axiomatic run`: one job, then the two lanes as two jobs would run them
for lane in all fast heavy; do
  axiom_run "replay-$lane" --tests ALL --lane "$lane"
done

# 5. The tests of one module fail (its join() returns a longer string): when does the job say so?
BROKEN=$((MODULES / 2))
cp "$(lib_of "$BROKEN")" "$OUT/Lib-broken.java.orig"
sed 's/sb.append(part).append(k % 10);/sb.append(part).append(k % 10).append(k);/' "$OUT/Lib-broken.java.orig" > "$(lib_of "$BROKEN")"
phase failing-compile "${GRADLE_FX[@]}" --build-cache "${EXPORT[@]}" testClasses axiomExportClasspath
for lane in all fast; do
  axiom_run "failing-$lane" --tests ALL --lane "$lane"
done
cp "$OUT/Lib-broken.java.orig" "$(lib_of "$BROKEN")"
: > "$MANIFEST"
phase restore-compile-2 "${GRADLE_FX[@]}" --build-cache "${EXPORT[@]}" testClasses axiomExportClasspath

# 6. The whole suite under other worker settings
if [ -n "${REPLAY_VARIANTS:-}" ]; then
  IFS=';' read -r -a VARIANTS <<< "$REPLAY_VARIANTS"
  for variant in "${VARIANTS[@]}"; do
    # shellcheck disable=SC2206 # word splitting is the point
    args=($variant)
    [ "${#args[@]}" -gt 0 ] || continue
    name="replay$(printf '%s' " ${args[*]}" | sed 's/ --/-/g; s/ /-/g')"
    axiom_run "$name" --tests ALL "${args[@]}"
  done
fi

echo
"$AXIOM" phase report --log "$LOG"
echo
echo "== sizes: witness files $(du -sh "$WITNESS" | cut -f1) (shared JVM: $(du -sh "$OUT/witness-shared-jvm" | cut -f1)), golden.axg $(du -h "$OUT/golden.axg" | cut -f1), golden.axb $(du -h "$OUT/golden.axb" | cut -f1)"
echo "== runs (ms since the run started; -1: did not happen; requested: tests asked for)"
for run in "${RUNS[@]}"; do
  f="$LOGS/run-$run.metrics"
  [ -f "$f" ] || continue
  printf '  %-28s' "$run"
  for key in requested passed failed totalMs firstFailureMs normalDoneMs heavyDoneMs normalJvms heavyJvms jvmAliveMs jvmCpuMs memoryLowestBytes oomKills; do
    printf ' %s=%s' "$key" "$(sed -n "s/^$key=//p" "$f")"
  done
  printf ' workers=%s\n' "$(sed -n 's/.*Up to \([0-9]*\) workers.*/\1/p' "$LOGS/$run.log" | head -n 1)"
done
echo "== log: $LOG"
