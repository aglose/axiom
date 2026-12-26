#!/usr/bin/env bash
# matched.sh <Gradle root> <:module:path> <new output directory> [repetitions]
# One conventional JVM test task. Use a dedicated checkout. Warm each command once,
# then repeat with the same Gradle options, compiled outputs and test inventory.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
[[ ${4:-3} =~ ^[1-9][0-9]*$ ]] || { echo 'Expected positive repetition count' >&2; exit 1; }
repo=$(cd "$1" && pwd)
module=${2%:}
mkdir "$3"
out=$(cd "$3" && pwd)
cd "$repo"
AXIOM="${AXIOM:-$(command -v axiomatic || echo axiom)}"
AXIOM_HOME=${AXIOM_HOME:-$("$AXIOM" path home)}
export AXIOM_HOME
gradle=(./gradlew --offline --no-build-cache --max-workers "${WORKERS:-4}" --console=plain)
path=${module#:}
xml="${path//://}${path:+/}build/test-results/test"
log="$out/warmup.tsv"
phase() {
  local name=$1
  shift
  "$AXIOM" phase --name "$name" --log "$log" -- "$@" >"$logs/$name.log" 2>&1 || {
    tail -40 "$logs/$name.log" >&2
    exit 1
  }
}
inventory() {
  python3 - "$xml" "$1" <<'PY'
import pathlib, sys, xml.etree.ElementTree as ET
ids = [c.attrib['classname'] + '#' + c.attrib['name']
       for path in pathlib.Path(sys.argv[1]).glob('TEST-*.xml')
       for c in ET.parse(path).iter('testcase')]
if not ids or len(set(ids)) != len(ids):
    sys.exit("Expected unique, nonempty Gradle test IDs")
pathlib.Path(sys.argv[2]).write_text(''.join(i + '\n' for i in sorted(ids)))
PY
}
export LC_ALL=C
{
  uname -sm
  if [[ $(uname -s) == Darwin ]]; then sysctl hw.logicalcpu hw.memsize
  else getconf _NPROCESSORS_ONLN; grep MemTotal /proc/meminfo; fi
  git rev-parse HEAD 2>/dev/null || echo "No git revision"
  "$AXIOM" --version
  "${gradle[@]}" --version
  echo "workers=${WORKERS:-4}, offline, warm daemon, build cache off, tests rerun"
} >"$out/environment.txt"
for ((i=0; i<=${4:-3}; i++)); do
  logs="$out/logs-$i"
  mkdir "$logs"
  if ((i)); then log="$out/phases-$i.tsv"; fi
  phase plain "${gradle[@]}" "$module:test" --rerun
  inventory "$logs/plain.txt"
  diff "$out/logs-0/plain.txt" "$logs/plain.txt"
  phase capture "${gradle[@]}" -I "$("$AXIOM" path shadow-init)" \
    "-Daxiom.home=$AXIOM_HOME" "-Daxiom.witness.dir=$out/witness" "$module:test" --rerun
  inventory "$logs/capture.txt"
  diff "$logs/plain.txt" "$logs/capture.txt"
  : > "$out/classpaths.tsv"
  phase export "${gradle[@]}" -I "$("$AXIOM" path export-init)" \
    "-Daxiom.manifest=$out/classpaths.tsv" "$module:axiomExportClasspath" --rerun
  phase snapshot "$AXIOM" snapshot --repo . --manifest "$out/classpaths.tsv" \
    --witness-dir "$out/witness" --out "$out/golden.axg"
  awk -F '\t' '$1 == "T" {print $2}' "$out/golden.axg" | sort > "$logs/recorded.txt"
  diff "$logs/plain.txt" "$logs/recorded.txt"
  phase pack "$AXIOM" pack --golden "$out/golden.axg" --out "$out/golden.axb"
  phase replay "$AXIOM" run --manifest "$out/classpaths.tsv" --golden "$out/golden.axb" \
    --tests ALL --max-workers "${WORKERS:-4}" --metrics-out "$logs/run-replay.metrics"
  count=$(wc -l < "$logs/recorded.txt" | tr -d ' ')
  grep -qx "requested=$count" "$logs/run-replay.metrics"
  grep -qx "ids.passed=$count" "$logs/run-replay.metrics"
  phase select-noop "$AXIOM" select --repo . --manifest "$out/classpaths.tsv" --golden "$out/golden.axb" \
    --out "$logs/selected.txt"
  if [[ -s "$logs/selected.txt" ]]; then echo "Unchanged build selected tests, see $logs/selected.txt" >&2; exit 1; fi
  "$AXIOM" phase report --log "$log"
done
python3 "$here/medians.py" "$out"/phases-*.tsv
