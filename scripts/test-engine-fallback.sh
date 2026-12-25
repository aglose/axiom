#!/usr/bin/env bash
# A failing test of an engine Axiom does not support must fail the filtered build too, and the export
# must leave its task out and say so. Real engines only: FilterInitScriptTest covers the scripts' logic.
set -euo pipefail
root=$PWD
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
echo "include 'suiteNg', 'suiteSpock', 'suiteKotest', 'suiteGroup', 'arch'" > settings.gradle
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
        testImplementation 'org.apache.groovy:groovy:4.0.24' // Spock's own Groovy cannot read JDK 21 classes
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
project(':suiteGroup') {
    dependencies {
        testImplementation 'org.junit.platform:junit-platform-suite:1.10.2'
        testImplementation 'org.junit.jupiter:junit-jupiter:5.10.2'
    }
    test { useJUnitPlatform() }
}
// Three supported engines, and a suite engine that no @Suite class uses
project(':arch') {
    dependencies {
        testImplementation 'com.tngtech.archunit:archunit-junit5:1.3.0'
        testImplementation 'org.junit.jupiter:junit-jupiter:5.10.2'
        testRuntimeOnly 'org.junit.vintage:junit-vintage-engine:5.10.2'
        testRuntimeOnly 'org.junit.platform:junit-platform-suite-engine:1.10.2'
    }
    test { useJUnitPlatform() }
}
GRADLE
mkdir -p suiteNg/src/test/java suiteSpock/src/test/groovy suiteKotest/src/test/kotlin suiteGroup/src/test/java arch/src/test/java/prices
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
cat > suiteGroup/src/test/java/RateSuite.java <<'JAVA'
@org.junit.platform.suite.api.Suite
@org.junit.platform.suite.api.SelectClasses(RateTable.class)
public class RateSuite {}
class RateTable {
    @org.junit.jupiter.api.Test void rejects() { throw new AssertionError("seeded-rate-failure"); }
}
JAVA
cat > arch/src/test/java/prices/PriceTest.java <<'JAVA'
package prices;
class PriceTest { @org.junit.jupiter.api.Test void total() {} }
JAVA
cat > arch/src/test/java/prices/PriceRulesTest.java <<'JAVA'
package prices;
import com.tngtech.archunit.junit.*;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
@AnalyzeClasses(packagesOf = PriceRulesTest.class)
class PriceRulesTest {
    @ArchTest static final com.tngtech.archunit.lang.ArchRule named =
        ArchRuleDefinition.classes().should().haveSimpleName("seeded-rate-failure");
}
JAVA
gradle() { command gradle --max-workers=2 --console=plain "$@"; }
export_tasks=(-I "$root/gradle/axiom-export.init.gradle.kts" "-Daxiom.manifest=$tmp/manifest.tsv")
filter=(-I "$root/gradle/axiom-filter.init.gradle.kts" "-Daxiom.selected.file=$tmp/selected.tsv")
suites=(suiteNg suiteSpock suiteKotest suiteGroup)
fail() { cat "$1"; echo "$2" >&2; exit 1; }
failed() { grep -q 'seeded-rate-failure' "$1"/build/test-results/test/TEST-*.xml; }

gradle "${export_tasks[@]}" axiomExportClasspath >export.log 2>&1 || fail export.log "Unsupported engines broke the export"
[[ $(cut -f1 manifest.tsv) == :arch ]] || fail manifest.tsv "The manifest must hold only :arch"
# Axiom selects nothing in the suites, because their tasks are not in the manifest
printf ':arch\t[engine:archunit]/[class:prices.PriceRulesTest]/[field:named]\n' > selected.tsv
if gradle --continue "${filter[@]}" test >filter.log 2>&1; then fail filter.log "The filtered build must fail"; fi
failed arch || fail filter.log "The selected ArchUnit rule did not run"
[[ ! -e arch/build/test-results/test/TEST-prices.PriceTest.xml ]] || fail filter.log "The filter ran an unselected test"
for suite in "${suites[@]}"; do
  grep "WARNING: :$suite:test .*run this task in Gradle" export.log || fail export.log "No warning for $suite"
  failed "$suite" || fail filter.log "The filter skipped $suite"
  if gradle "${export_tasks[@]}" "-Daxiom.export.tasks=:$suite:test" ":$suite:axiomExportClasspath" >guard.log 2>&1 ||
      ! grep -q "Axiom cannot select the tests of :$suite:test" guard.log; then
    fail guard.log "An export that names :$suite:test must fail"
  fi
  echo "Verified the warning, the full run and the refusal for $suite"
done
