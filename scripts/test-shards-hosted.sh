#!/usr/bin/env bash
# Runs scripts/shard-tests.py across machines (gradle-reuse.yml): each step below can be another job. They share only
# the directory EXCHANGE and the revision. Every machine generates and builds the same project itself.
#   scripts/test-shards-hosted.sh plan | run INDEX | join     (AXIOM_HOME: an installed bundle)
set -euo pipefail
root=$PWD
exchange=$(mkdir -p "${EXCHANGE:?directory that the jobs share as artifacts}" && cd "$EXCHANGE" && pwd)
export PATH="${AXIOM_HOME:?}/bin:$PATH"
project="${PROJECT:-$root/work/shard-project}"
common=(--plan "$exchange/plan.json" --revision "$GITHUB_SHA" --run-id "$GITHUB_RUN_ID")

build() { # TASK...: compiles the project at this state and exports its manifest
  gradle -q --console=plain -I "$AXIOM_HOME/gradle/axiom-build-status.init.gradle.kts" "-Daxiom.buildStatus=$project/status" \
    -I "$AXIOM_HOME/gradle/axiom-export.init.gradle.kts" "-Daxiom.manifest=$project/classpaths.tsv" \
    -Daxiom.export.tasks=test testClasses axiomExportClasspath "$@"
}
price() { # AMOUNT: main code that every test runs
  echo "package demo; public class RateTable { public static int price(int n) { return n * $1; } }" > src/main/java/demo/RateTable.java
}
prepare() {
  rm -rf "$project"
  mkdir -p "$project"/src/{main,test}/java/demo
  cd "$project"
  echo "rootProject.name = 'shards'" > settings.gradle
  printf '%s\n' "plugins { id 'java' }" 'repositories { mavenCentral() }' \
    "dependencies { testImplementation 'junit:junit:4.13.2' }" > build.gradle
  for name in Rate Price Order Stock; do
    cat > "src/test/java/demo/${name}Test.java" <<JAVA
package demo;
public class ${name}Test {
  @org.junit.Test public void one() throws Exception { Thread.sleep(20); org.junit.Assert.assertTrue(RateTable.price(1) > 0); }
  @org.junit.Test public void two() { org.junit.Assert.assertTrue(RateTable.price(2) > 0); }
}
JAVA
  done
}

case "${1:-}" in
  plan)
    prepare
    price 10
    build -I "$AXIOM_HOME/gradle/axiom-shadow.init.gradle.kts" "-Daxiom.witness.dir=$project/witness" test
    axiom snapshot --repo . --witness-dir witness --manifest classpaths.tsv --out golden.axg
    axiom pack --golden golden.axg --out golden.axb
    price 11
    rm classpaths.tsv
    build
    axiom select --repo . --manifest classpaths.tsv --build-status status --golden golden.axb \
      --out "$exchange/selected" --durations-out "$exchange/history.tsv"
    [[ $(wc -l < "$exchange/selected") -eq 8 ]]
    matrix=$(python3 "$root/scripts/shard-tests.py" plan "${common[@]}" --selected "$exchange/selected" \
      --history "$exchange/history.tsv" --machines 2 --startup 0 --transfer 0 --retry 0 --straggler 0)
    echo "$matrix"
    [[ "$matrix" == *'"matrix": [0, 1]'* ]]
    ;;
  run)
    prepare
    price 11
    build
    python3 "$root/scripts/shard-tests.py" run "${common[@]}" --index "$2" --manifest classpaths.tsv --build-status status \
      --results "$exchange/results"
    ;;
  join)
    # The machine that joins must refuse to publish while a shard is missing
    mkdir -p "$exchange/partial"
    cp "$exchange/results/0.json" "$exchange/partial/"
    if python3 "$root/scripts/shard-tests.py" join "${common[@]}" --selected "$exchange/selected" \
      --results "$exchange/partial" --success "$exchange/complete.json"; then exit 1; fi
    python3 "$root/scripts/shard-tests.py" join "${common[@]}" --selected "$exchange/selected" \
      --results "$exchange/results" --success "$exchange/complete.json"
    cat "$exchange/complete.json"
    ;;
  *) exit 2 ;;
esac
