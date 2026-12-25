#!/usr/bin/env bash
# The two jobs have different user homes and the same absolute checkout path.
set -euo pipefail
: "${GRADLE_ENCRYPTION_KEY:?use the same key in the producer and consumer}"
root=$PWD
mkdir -p work/configuration-test/src/test/java
cd work/configuration-test
echo "rootProject.name = 'cache-demo'" > settings.gradle
echo "plugins { id 'java' }" > build.gradle
echo "class RateTable {}" > src/test/java/RateTable.java
build() {
  rm -f classpaths.tsv build-status
  time gradle --configuration-cache --console=plain --offline \
    -I "$root/gradle/axiom-export.init.gradle.kts" -Daxiom.manifest="$PWD/classpaths.tsv" \
    -I "$root/gradle/axiom-build-status.init.gradle.kts" -Daxiom.buildStatus="$PWD/build-status" \
    -Daxiom.export.tasks=:test testClasses axiomExportClasspath | tee build.log
  [[ -s classpaths.tsv && -s build-status ]]
  grep -Fq "$1" build.log
}
case "$1" in
  seed) build "Configuration cache entry stored" ;;
  restore)
    build "Reusing configuration cache"
    echo "// build logic changed" >> build.gradle
    build "Configuration cache entry stored"
    ;;
  *) exit 2 ;;
esac
