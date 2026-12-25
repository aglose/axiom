#!/usr/bin/env bash
# Each real failing engine must either run unfiltered or fail the export before Axiom can select.
set -euo pipefail
root=$PWD
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
echo "include 'suiteNg', 'suiteSpock', 'suiteKotest'" > settings.gradle
cat > build.gradle <<'GRADLE'
plugins { id 'org.jetbrains.kotlin.jvm' version '2.3.20' apply false }
subprojects {
    apply plugin: 'java'
    repositories { mavenCentral() }
}
project(':suiteNg') {
    dependencies { testImplementation 'org.testng:testng:7.10.2' }
    test { useTestNG() }
}
project(':suiteSpock') {
    apply plugin: 'groovy'
    dependencies {
        testImplementation 'org.spockframework:spock-core:2.3-groovy-4.0'
        testRuntimeOnly 'org.junit.platform:junit-platform-launcher:1.10.2'
    }
    test { useJUnitPlatform() }
}
project(':suiteKotest') {
    apply plugin: 'org.jetbrains.kotlin.jvm'
    dependencies {
        testImplementation 'io.kotest:kotest-runner-junit5-jvm:5.9.1'
        testRuntimeOnly 'org.junit.platform:junit-platform-launcher:1.10.2'
    }
    test { useJUnitPlatform() }
}
GRADLE
mkdir -p suiteNg/src/test/java suiteSpock/src/test/groovy suiteKotest/src/test/kotlin
cat > suiteNg/src/test/java/RateTest.java <<'JAVA'
public class RateTest {
    @org.testng.annotations.Test public void rejects() { throw new AssertionError("seeded-rate-failure"); }
}
JAVA
cat > suiteSpock/src/test/groovy/RateSpec.groovy <<'GROOVY'
class RateSpec extends spock.lang.Specification {
    def "incorrect amount"() {
        expect: assert false : 'seeded-rate-failure'
    }
}
GROOVY
cat > suiteKotest/src/test/kotlin/RateTest.kt <<'KOTLIN'
class RateTest : io.kotest.core.spec.style.StringSpec({
    "incorrect amount" { throw AssertionError("seeded-rate-failure") }
})
KOTLIN
for suite in suiteNg suiteSpock suiteKotest; do
  if gradle --max-workers=2 --console=plain ":$suite:test" >full.log 2>&1 ||
     ! grep -q 'seeded-rate-failure' "$suite"/build/test-results/test/TEST-*.xml; then
    cat full.log
    exit 1
  fi
  if gradle --max-workers=2 --console=plain -I "$root/gradle/axiom-export.init.gradle.kts" \
      "-Daxiom.export.tasks=:$suite:test" "-Daxiom.manifest=$tmp/$suite.tsv" \
      ":$suite:axiomExportClasspath" >guard.log 2>&1 ||
      ! grep -F 'Run this task in Gradle without Axiom selection' guard.log | grep -F "$suite"; then
    cat guard.log
    exit 1
  fi
  echo "Verified Gradle failure and selection refusal for $suite"
done
