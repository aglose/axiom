#!/usr/bin/env bash
# Requires the JVM shadow JAR and a built CLI. Exercise the same command with and without native reuse.
set -eu
export AXIOM_HOME="$PWD"
cli=${AXIOM_CLI:-crates/axiom-cli/target/debug/axiom}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
root=$tmp/tree
classes=$root/build/classes/java/main
mkdir -p "$classes" "$tmp/w"
echo 'class RateTable { int price() { return 1; } }' >"$tmp/RateTable.java"
javac -d "$classes" "$tmp/RateTable.java"
cat >"$tmp/w/records.jsonl" <<'DATA'
{"capture_v":3,"test":"RateTest#one","passed":true,"sealed":true,"atoms":["H:RateTable"]}
{"capture_v":3,"test":"RateTest#two","passed":false,"sealed":true,"atoms":["H:RateTable"]}
{"capture_v":3,"test":"RateTest#three","passed":true,"sealed":false,"taints":["EXTERNAL_STATE"],"atoms":["H:RateTable"]}
DATA
"$cli" snapshot --repo "$root" --native-index --witness-dir "$tmp/w" --out "$tmp/g.axg"
compare() {
  set +e
  "$cli" select --repo "$root" --golden "$tmp/g.axg" --out "$tmp/java.ids" --verbose "$@" >"$tmp/java.log" 2>&1
  reference=$?
  "$cli" select --repo "$root" --golden "$tmp/g.axg" --native-index --out "$tmp/native.ids" --verbose "$@" >"$tmp/native.log" 2>&1
  status=$?
  set -e
  test "$reference" = "$status"
  if test "$status" = 0; then
    diff -u "$tmp/java.ids" "$tmp/native.ids"
    diff -u <(grep ' -> RUN ' "$tmp/java.log") <(grep ' -> RUN ' "$tmp/native.log")
  fi
}
compare
grep -q 'Verified unchanged' "$tmp/native.log"
echo 'outcome=failure' >"$tmp/stamp"
compare --build-status "$tmp/stamp"
test "$status" = 3
compare --manifest "$tmp/invalid"
test "$status" = 1
if grep -q 'Verified unchanged' "$tmp/native.log"; then exit 1; fi
echo 'class RateTable { int price() { return 2; } }' >"$tmp/RateTable.java"
javac -d "$classes" "$tmp/RateTable.java"
compare
if grep -q 'Verified unchanged' "$tmp/native.log"; then exit 1; fi
rm "$classes/RateTable.class"
compare
grep -q 'RateTest#one' "$tmp/native.ids"
echo 'Native selection and JVM fallback agree'
