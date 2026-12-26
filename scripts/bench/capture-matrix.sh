#!/usr/bin/env bash
# capture-matrix.sh <work-dir> [repeats=5] [modules=24]
#
# What does recording cost, and what does it buy? On two generated projects (gen-fixture.py), JUnit 4
# and parallel JUnit 5, both with a slow ArchUnit class, this runs in turn, repeats times:
#   plain      the tests without Axiomatic
#   classes4   the default: up to 4 test classes per JVM
#   classes1   -Daxiom.classesPerJvm=1
#   shared     -Daxiom.isolation=jvm: the build's own forking
# (parallel JUnit 5 gets one class per JVM in any case, so classes1 is left out there). Then it changes
# one method of one module and counts what each recording selects for it.
#
#   HEAVY_SECONDS=20 WORKERS=4 AXIOM=axiomatic AXIOM_HOME=... GRADLE=gradle
#
# All builds use one warm Gradle daemon of their own, whose CPU time includes every test JVM it started.
# Other builds on the machine disturb the times, and on macOS also the peak RSS. medians.py prints the
# table. Results in <work-dir>.
set -euo pipefail
[ $# -ge 1 ] || { sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$1"
W=$(cd "$1" && pwd)
repeats=${2:-5}
AXIOM="${AXIOM:-$(command -v axiomatic || echo axiom)}"
export AXIOM_HOME=${AXIOM_HOME:-$("$AXIOM" path home)}
# shellcheck disable=SC2206 # GRADLE may be a command with arguments
gradle=(${GRADLE:-gradle} --console=plain --max-workers "${WORKERS:-4}" "-Dorg.gradle.daemon.registry.base=$W/daemon")
stop() { "${gradle[@]}" --stop > /dev/null 2>&1 || true; }
trap stop EXIT

cpu() {
  local logs=("$W"/daemon/*/daemon-*.out.log) pid
  [ ${#logs[@]} = 1 ] || { echo "Expected one Gradle daemon, found ${#logs[@]}" >&2; return 1; }
  pid=${logs[0]##*/daemon-}
  python3 "$here/process-cpu.py" "${pid%.out.log}"
}
# phase <name> <command...>: a row of `axiomatic phase` with the CPU time that the daemon and its test JVMs used
phase() {
  local name=$1 out="$W/logs/$1-$i.log" before after
  shift
  rm -f "$W/row.tsv"
  before=$(cpu)
  "$AXIOM" phase --name "$name" --log "$W/row.tsv" -- "$@" > "$out" 2>&1 || { tail -30 "$out" >&2; exit 1; }
  after=$(cpu)
  awk -v ms=$((after - before)) '/^phase=/ { printf "%s\tcpuMs=%d\n", $0, ms }' "$W/row.tsv" >> "$log"
}

stop
rm -rf "$W/daemon" "$W/logs" "$W"/phases-*.tsv "$W/selected.tsv"
mkdir -p "$W/logs"
{
  uname -sm; getconf _NPROCESSORS_ONLN; "$AXIOM" --version; java -version 2>&1 | head -1
  "${gradle[@]}" --version | grep '^Gradle'
  echo "repeats=$repeats heavySeconds=${HEAVY_SECONDS:-20} workers=${WORKERS:-4}, one warm daemon, tests rerun"
} | tee "$W/environment.txt"

for engine in junit4 jupiter; do
  project="$W/$engine"
  log="$W/phases-$engine.tsv"
  rm -rf "$project"
  if [ $engine = junit4 ]; then variants=(plain classes4 classes1 shared); option=()
  else variants=(plain classes4 shared); option=(parallel-jupiter); fi
  python3 "$here/gen-fixture.py" "$project" "${3:-24}" "${HEAVY_SECONDS:-20}" ${option[@]+"${option[@]}"}
  # Twice: the second build finds a warm daemon
  for i in 1 2; do "${gradle[@]}" -p "$project" cleanTest test > "$W/logs/$engine-warm-up-$i.log" 2>&1; done
  for ((i = 1; i <= repeats; i++)); do
    for ((v = 0; v < ${#variants[@]}; v++)); do
      variant=${variants[$(((v + i) % ${#variants[@]}))]} # another order in every round
      out="$W/$engine-$variant-$i"
      rm -rf "$out"
      args=()
      if [ "$variant" != plain ]; then
        args=(-I "$("$AXIOM" path shadow-init)" -I "$("$AXIOM" path export-init)" "-Daxiom.home=$AXIOM_HOME"
          "-Daxiom.witness.dir=$out/witness" "-Daxiom.manifest=$out/classpaths.tsv" axiomExportClasspath)
        case $variant in
          classes1) args+=(-Daxiom.classesPerJvm=1) ;;
          shared) args+=(-Daxiom.isolation=jvm) ;;
        esac
      fi
      phase "$engine-$variant" "${gradle[@]}" -p "$project" cleanTest test ${args[@]+"${args[@]}"}
      if [ "$variant" != plain ]; then
        "$AXIOM" snapshot --repo "$project" --witness-dir "$out/witness" --manifest "$out/classpaths.tsv" --out "$out/golden.axg" > "$out/snapshot.log" 2>&1
        rm -r "$out/witness"
      fi
      echo "$engine $variant $i: $(tail -1 "$log" | tr '\t' '\n' | grep -E '^(wallMs|rssPeak|cpuMs)=' | tr '\n' ' ')"
    done
  done
  # The same change for every recording: join() returns other digits, and no test notices
  sed -i.orig 's/sb.append(part).append(k % 10);/sb.append(part).append((k + 1) % 10);/' "$project/m00/src/main/java/synth/m00/Lib.java"
  "${gradle[@]}" -p "$project" -I "$("$AXIOM" path export-init)" "-Daxiom.manifest=$W/$engine-changed.tsv" testClasses axiomExportClasspath > "$W/logs/$engine-change.log" 2>&1
  for golden in "$W/$engine"-*/golden.axg; do
    name=$(basename "$(dirname "$golden")")
    "$AXIOM" select --repo "$project" --golden "$golden" --manifest "$W/$engine-changed.tsv" --out "$W/ids.txt" > "$W/logs/$name-select.log" 2>&1
    printf '%s\t%s\t%s\n' "${name%-*}" "$(wc -l < "$W/ids.txt" | tr -d ' ')" "$(grep -c '^T' "$golden")" >> "$W/selected.tsv"
  done
  rm -rf "$W/$engine"-*/golden.axg "$W/$engine-changed.tsv"* "$project"
done

for engine in junit4 jupiter; do python3 "$here/medians.py" "$W/phases-$engine.tsv"; done
echo "tests selected for a change to one method that $(( 3 * 8 )) tests call directly (fewest - most of $repeats recordings)"
sort "$W/selected.tsv" | awk -F '\t' '
  $1 != name { if (name) print line(); name = $1; low = high = $2; all = $3 }
  { if ($2 + 0 < low + 0) low = $2; if ($2 + 0 > high + 0) high = $2 }
  function line() { return sprintf("  %-18s %d - %d of %d", name, low, high, all) }
  END { print line() }'
