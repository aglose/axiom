#!/usr/bin/env bash
# phases.sh <work-dir> [modules=24]
#
# Measures every step of an Axiom job on a generated project (gen-fixture.py), each one under
# `axiom phase`: wall time, memory by kind of process, and what is still held when the step
# ends.
#   1. compile, the plain Gradle test job, the capture (same tests under the recorder), snapshot, pack
#   2. a change to one method in each of the first k modules, for every k of DRIFT: compile,
#      select, run. k=1 is a pull request against a fresh golden store; larger k is the same
#      pull request against a store that is k-1 changes behind main
#   3. the whole suite under `axiom run`: one job, then the fast and the heavy lane as two jobs
# and prints when the first failure was known and when each kind of worker was done.
#
#   HEAVY_SECONDS=30                extra CPU seconds in the ArchUnit class (default 0), when the fixture is generated
#   DRIFT="1 4 12"                  the k of step 2
#   AXIOM=<axiom binary>            default: axiom on PATH
#   AXIOM_HOME=<install or checkout> where the jars and init scripts are (default: `axiom path home`)
#   GRADLE=<gradle command>         default: gradle
#   RUN_ARGS="--max-workers 4"      extra arguments for every `axiom run`
#   RERUN_TASKS=1                   also time the capture with --rerun-tasks (it recompiles everything)
#   STOP_DAEMONS=1                  pass --stop-build-daemons to the runs. Leave it off on a machine
#                                   where other builds are running: on macOS it stops all of the user's
#
# Results: <work-dir>/axiom/phases-<time>.tsv, run-*.metrics, and the log of every step.
# Publish numbers only with: the machine (CPUs, memory, OS), the JDK and Gradle versions, whether
# the Gradle build cache and daemons were warm, and the median of repeated runs.
set -uo pipefail

if [ $# -lt 1 ]; then
  sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'
  exit 1
fi
mkdir -p "$1"
W="$(cd "$1" && pwd)"
MODULES="${2:-24}"
HERE="$(cd "$(dirname "$0")" && pwd)"
AXIOM="${AXIOM:-axiom}"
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
if [ "${STOP_DAEMONS:-0}" = "1" ]; then RUN_EXTRA+=(--stop-build-daemons); fi

# phase <name> <command...>: runs it under `axiom phase`, output to a log file; never stops the script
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

# 2. Capture: the same tests under the recording agent, and the class path export
: > "$MANIFEST"
phase capture "${GRADLE_FX[@]}" "${SHADOW[@]}" "${EXPORT[@]}" test axiomExportClasspath
if [ "${RERUN_TASKS:-0}" = "1" ]; then
  : > "$MANIFEST"
  phase capture-rerun-tasks "${GRADLE_FX[@]}" "${SHADOW[@]}" "${EXPORT[@]}" test axiomExportClasspath --rerun-tasks
fi
phase snapshot "$AXIOM" snapshot --repo "$FX" --witness-dir "$WITNESS" --out "$OUT/golden.axg"
phase pack "$AXIOM" pack --golden "$OUT/golden.axg" --out "$OUT/golden.axb"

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
  phase "change$k-run" "$AXIOM" run --manifest "$MANIFEST" --golden "$OUT/golden.axb" --tests "@$OUT/selected-change$k.txt" \
    --build-status "$STATUS" --metrics-out "$OUT/run-change$k.metrics" "${RUN_EXTRA[@]+"${RUN_EXTRA[@]}"}"
  for ((i = 0; i < k; i++)); do
    cp "$OUT/Lib-$i.java.orig" "$(lib_of "$i")"
  done
done
: > "$MANIFEST"
phase restore-compile "${GRADLE_FX[@]}" --build-cache "${EXPORT[@]}" testClasses axiomExportClasspath

# 4. The whole suite under `axiom run`: one job, then the two lanes as two jobs would run them
for lane in all fast heavy; do
  phase "replay-$lane" "$AXIOM" run --manifest "$MANIFEST" --golden "$OUT/golden.axb" --tests ALL \
    --lane "$lane" --metrics-out "$OUT/run-$lane.metrics" "${RUN_EXTRA[@]+"${RUN_EXTRA[@]}"}"
done

echo
"$AXIOM" phase report --log "$LOG"
echo
echo "== run timelines (ms since the run started; -1: did not happen; selected: tests asked for)"
for run in ${DRIFT:-1 4 12} all fast heavy; do
  case "$run" in
    all | fast | heavy) f="$OUT/run-$run.metrics" ;;
    *) f="$OUT/run-change$run.metrics"; run="change$run" ;;
  esac
  [ -f "$f" ] || continue
  printf '  %-9s' "$run"
  for key in requested passed failed totalMs firstFailureMs normalDoneMs heavyDoneMs normalJvms heavyJvms jvmAliveMs jvmCpuMs; do
    printf ' %s=%s' "$key" "$(sed -n "s/^$key=//p" "$f")"
  done
  echo
done
echo "== log: $LOG"
