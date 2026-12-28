#!/usr/bin/env bash
# Real test engines against the init scripts and the shadow JAR (build it first):
#  - TestNG, Spock and Kotest: a selective run must fail in the same tests as a full one, and run no other class
#  - engines Axiomatic does not support, and TestNG classes that depend on each other: the export must leave the
#    task out and say so, and a filtered build must run all of it
set -euo pipefail
root=$PWD
tmp=$(cd "$(mktemp -d)" && pwd -P)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
mkdir repo && cd repo
echo "include 'lib', 'suiteNg', 'suiteSpock', 'suiteKotest', 'sharedNg', 'madeNg', 'suiteGroup', 'jqwik', 'arch'" > settings.gradle
cat > build.gradle <<'GRADLE'
plugins { id 'org.jetbrains.kotlin.jvm' version '2.3.20' apply false }
subprojects {
    apply plugin: 'java-library'
    repositories { mavenCentral() }
    if (name != 'lib') dependencies { testImplementation project(':lib') }
}
configure([project(':suiteNg'), project(':sharedNg'), project(':madeNg')]) {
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
    test { useJUnitPlatform(); filter { excludeTestsMatching '*SlowKo' } }
}
project(':suiteGroup') {
    dependencies {
        testImplementation 'org.junit.platform:junit-platform-suite:1.10.2'
        testImplementation 'org.junit.jupiter:junit-jupiter:5.10.2'
    }
    test { useJUnitPlatform() }
}
project(':jqwik') {
    dependencies {
        testImplementation 'net.jqwik:jqwik:1.8.4'
        testRuntimeOnly 'org.junit.platform:junit-platform-launcher:1.10.2'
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
java_dir() { mkdir -p "$1/src/$2/java/prices"; echo "$1/src/$2/java/prices"; }
lib=$(java_dir lib main) ng=$(java_dir suiteNg test) shared=$(java_dir sharedNg test) made=$(java_dir madeNg test)
group=$(java_dir suiteGroup test) jqwik=$(java_dir jqwik test) arch=$(java_dir arch test)
spock=suiteSpock/src/test/groovy/prices kotest=suiteKotest/src/test/kotlin/prices
mkdir -p "$spock" "$kotest"
for table in RateTable FeeTable PriceList; do
  echo "package prices; public class $table { public static int value(int x) { return x; } }" > "$lib/$table.java"
done
echo "package prices; public class Limits { public static int limit = Integer.parseInt(\"3\"); }" > "$lib/Limits.java"
echo 7 > price.txt

cat > "$ng/NgBase.java" <<'JAVA'
package prices;
import org.testng.annotations.*;
// Suite methods of a base class that all test classes have are always there
public abstract class NgBase {
    static int started;
    @BeforeSuite public void start() { started++; }
    @Test public void inherited() { org.testng.Assert.assertTrue(started > 0); }
}
JAVA
cat > "$ng/RateNgTest.java" <<'JAVA'
package prices;
import org.testng.annotations.*;
public class RateNgTest extends NgBase {
    @DataProvider public Object[][] rows() { return new Object[][] {{1}, {2}}; }
    @Test(dataProvider = "rows") public void rates(int x) { org.testng.Assert.assertEquals(RateTable.value(x), x); }
    @Test(dependsOnMethods = "rates") public void total() {}
}
JAVA
cat > "$ng/FeeNgTest.java" <<'JAVA'
package prices;
import org.testng.annotations.*;
public class FeeNgTest extends NgBase {
    @BeforeMethod public void fee() { org.testng.Assert.assertEquals(FeeTable.value(1), 1); }
    @Test public void charged() {}
    @Test(enabled = false) public void later() { throw new AssertionError(); }
}
JAVA
cat > "$ng/PriceNgFactory.java" <<'JAVA'
package prices;
public class PriceNgFactory extends NgBase {
    @org.testng.annotations.Factory public Object[] make() { return new Object[] {new MadeNg(3), new MadeNg(4)}; }
}
JAVA
cat > "$ng/MadeNg.java" <<'JAVA'
package prices;
public class MadeNg extends NgBase {
    private final int n;
    public MadeNg() { this(3); }
    MadeNg(int n) { this.n = n; }
    @org.testng.annotations.Test public void made() { org.testng.Assert.assertEquals(PriceList.value(n), n); }
}
JAVA

cat > "$spock/RateSpec.groovy" <<'GROOVY'
package prices
class RateSpec extends spock.lang.Specification {
    def "rate of #x"() {
        expect: RateTable.value(x) == x
        where: x << [1, 2]
    }
}
GROOVY
cat > "$spock/BaseSpec.groovy" <<'GROOVY'
package prices
abstract class BaseSpec extends spock.lang.Specification {
    def "an inherited fee"() { expect: FeeTable.value(1) == 1 }
}
GROOVY
cat > "$spock/FeeSpec.groovy" <<'GROOVY'
package prices
class FeeSpec extends BaseSpec {}
GROOVY
cat > "$spock/PriceSpec.groovy" <<'GROOVY'
package prices
class PriceSpec extends spock.lang.Specification {
    @spock.lang.Shared int price
    def setupSpec() { price = PriceList.value(7) }
    def "the shared price"() { expect: price == 7 }
}
GROOVY
cat > "$spock/FileSpec.groovy" <<'GROOVY'
package prices
import java.nio.file.*
class FileSpec extends spock.lang.Specification {
    def "the price in a file"() { expect: Files.readString(Path.of('../price.txt')).trim() == '7' }
}
GROOVY
# Groovy finds what it calls by name, at run time: nothing in these classes names the call Java would make
cat > "$spock/FoundSpec.groovy" <<'GROOVY'
package prices
class FoundSpec extends spock.lang.Specification {
    def "the file is there"() { expect: new File('../price.txt').exists() }
}
GROOVY
cat > "$spock/LimitSpec.groovy" <<'GROOVY'
package prices
class LimitSpec extends spock.lang.Specification {
    def "a static field"() { expect: Limits.limit == 3 }
}
GROOVY
# So is a method that a class adds to others: which calls it takes over is decided when its class is loaded
cat > "$spock/DoubleSpec.groovy" <<'GROOVY'
package prices
class DoubleSpec extends spock.lang.Specification {
    def "a product"() { given: def x = 2; expect: x * 3 == 6 }
}
GROOVY
cat > "$spock/PriceExtension.groovy" <<'GROOVY'
package prices
class PriceExtension { static int half(Integer x) { x >> 1 } }
GROOVY
mkdir -p suiteSpock/src/test/resources/META-INF/groovy
printf 'moduleName=prices\nmoduleVersion=1\nextensionClasses=prices.PriceExtension\n' \
  > suiteSpock/src/test/resources/META-INF/groovy/org.codehaus.groovy.runtime.ExtensionModule
cat > "$spock/EnvSpec.groovy" <<'GROOVY'
package prices
class EnvSpec extends spock.lang.Specification {
    def "the environment"() { given: def rate = System.getenv('RATE_OVERRIDE'); expect: rate == null }
}
GROOVY

cat > "$kotest/RateKo.kt" <<'KOTLIN'
package prices
import io.kotest.matchers.shouldBe
class RateKo : io.kotest.core.spec.style.FunSpec({
    context("a table") {
        context("of rates") { listOf(1, 2).forEach { x -> test("rate of $x") { RateTable.value(x) shouldBe x } } }
    }
})
KOTLIN
cat > "$kotest/FeeKo.kt" <<'KOTLIN'
package prices
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
abstract class KoBase(body: FunSpec.() -> Unit) : FunSpec(body)
class FeeKo : KoBase({
    var fee = 0
    beforeSpec { fee = FeeTable.value(1) }
    test("a fee") { fee shouldBe 1 }
})
KOTLIN
cat > "$kotest/PriceKo.kt" <<'KOTLIN'
package prices
import io.kotest.matchers.shouldBe
class PriceKo : io.kotest.core.spec.style.StringSpec({ "a price" { PriceList.value(3) shouldBe 3 } })
KOTLIN

# Two that the build and the class turn off: not selected although they have no witness
cat > "$kotest/SlowKo.kt" <<'KOTLIN'
package prices
class SlowKo : io.kotest.core.spec.style.StringSpec({ "slow" { throw AssertionError() } })
KOTLIN
cat > "$spock/OffSpec.groovy" <<'GROOVY'
package prices
@spock.lang.Ignore
class OffSpec extends spock.lang.Specification {
    def "off"() { expect: false }
}
GROOVY

cat > "$shared/SetupNgTest.java" <<'JAVA'
package prices;
public class SetupNgTest {
    static boolean ready;
    @org.testng.annotations.BeforeSuite public void prepare() { ready = true; }
    @org.testng.annotations.Test public void prepared() {}
}
JAVA
cat > "$shared/RateNgTest.java" <<'JAVA'
package prices;
public class RateNgTest {
    @org.testng.annotations.Test public void rejects() {
        if (SetupNgTest.ready) throw new AssertionError("seeded-rate-failure"); // hidden without the other class
    }
}
JAVA
cat > "$made/FeeNgFactory.java" <<'JAVA'
package prices;
public class FeeNgFactory {
    @org.testng.annotations.Factory public Object[] make() { return new Object[] {new FeeNg(3)}; }
}
JAVA
cat > "$made/FeeNg.java" <<'JAVA'
package prices;
public class FeeNg {
    FeeNg(int fee) {}
    @org.testng.annotations.Test public void rejects() { throw new AssertionError("seeded-rate-failure"); }
}
JAVA
cat > "$group/RateSuite.java" <<'JAVA'
package prices;
@org.junit.platform.suite.api.Suite
@org.junit.platform.suite.api.SelectClasses(RateCase.class)
public class RateSuite {}
class RateCase {
    @org.junit.jupiter.api.Test void rejects() { throw new AssertionError("seeded-rate-failure"); }
}
JAVA
cat > "$jqwik/RateProperties.java" <<'JAVA'
package prices;
class RateProperties {
    @net.jqwik.api.Property(tries = 2) void rejects(@net.jqwik.api.ForAll int x) { throw new AssertionError("seeded-rate-failure"); }
}
JAVA
cat > "$arch/PriceTest.java" <<'JAVA'
package prices;
class PriceTest { @org.junit.jupiter.api.Test void total() {} }
JAVA
cat > "$arch/PriceRulesTest.java" <<'JAVA'
package prices;
import com.tngtech.archunit.junit.*;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
@AnalyzeClasses(packagesOf = PriceRulesTest.class)
class PriceRulesTest {
    @ArchTest static final com.tngtech.archunit.lang.ArchRule named =
        ArchRuleDefinition.classes().should().haveSimpleName("seeded-rate-failure");
}
JAVA

export AXIOM_HOME=$root
gradle() { command gradle --max-workers=2 --console=plain "$@"; }
axiom() { java -jar "$root/jvm/axiom-agent/build/libs/axiom-agent-all.jar" "$@"; }
export_init=(-I "$root/gradle/axiom-export.init.gradle.kts" "-Daxiom.manifest=$tmp/manifest.tsv")
filter=(-I "$root/gradle/axiom-filter.init.gradle.kts" "-Daxiom.selected.file=$tmp/selected.tsv")
full=(sharedNg madeNg suiteGroup jqwik)
byClass=(suiteNg suiteSpock suiteKotest)
fail() { cat "$1"; echo "$2" >&2; exit 1; }
failed() { grep -q 'seeded-rate-failure' "$1"/build/test-results/test/TEST-*.xml; }
# What a Gradle build reported: the classes that ran, or "module class#test" for each failure
reported() {
  python3 - "$@" <<'PY'
import glob, sys, xml.etree.ElementTree as xml
for module in sys.argv[2:]:
    for path in glob.glob(module + "/build/test-results/test/TEST-*.xml"):
        for case in xml.parse(path).getroot().iter("testcase"):
            if sys.argv[1] == "classes": print(case.get("classname"))
            elif case.find("failure") is not None: print(module, case.get("classname") + "#" + case.get("name"))
PY
}

echo "== Engines and couplings Axiomatic does not support"
gradle "${export_init[@]}" axiomExportClasspath >"$tmp/export.log" 2>&1 || fail "$tmp/export.log" "Unsupported engines broke the export"
[[ $(cut -f1 "$tmp/manifest.tsv" | sort | tr '\n' ' ') == ':arch :lib :suiteKotest :suiteNg :suiteSpock ' ]] ||
  fail "$tmp/export.log" "The manifest holds the wrong tasks: $(cut -f1 "$tmp/manifest.tsv")"
grep -q "WARNING: :sharedNg:test has BeforeSuite in the TestNG class prices.SetupNgTest" "$tmp/export.log" ||
  fail "$tmp/export.log" "The export must name the shared suite method"
printf ':arch\t[engine:archunit]/[class:prices.PriceRulesTest]/[field:named]\n' > "$tmp/selected.tsv"
if gradle --continue "${filter[@]}" test >"$tmp/filter.log" 2>&1; then fail "$tmp/filter.log" "The filtered build must fail"; fi
failed arch || fail "$tmp/filter.log" "The selected ArchUnit rule did not run"
[[ ! -e arch/build/test-results/test/TEST-prices.PriceTest.xml ]] || fail "$tmp/filter.log" "The filter ran an unselected test"
[[ -z $(reported classes "${byClass[@]}") ]] || fail "$tmp/filter.log" "The filter ran TestNG, Spock or Kotest tests that nothing selected"
for suite in "${full[@]}"; do
  grep "WARNING: :$suite:test .*run this task in Gradle" "$tmp/export.log" || fail "$tmp/export.log" "No warning for $suite"
  failed "$suite" || fail "$tmp/filter.log" "The filter skipped $suite"
  if gradle "${export_init[@]}" "-Daxiom.export.tasks=:$suite:test" ":$suite:axiomExportClasspath" >"$tmp/guard.log" 2>&1 ||
      ! grep -q "Axiomatic cannot select the tests of :$suite:test" "$tmp/guard.log"; then
    fail "$tmp/guard.log" "An export that names :$suite:test must fail"
  fi
  echo "Verified the warning, the full run and the refusal for $suite"
done

echo "== TestNG, Spock and Kotest: a baseline"
tasks=$(printf ':%s:test ' "${byClass[@]}")
exports=$(printf ':%s:axiomExportClasspath ' "${byClass[@]}")
rm "$tmp/manifest.tsv"
# One class per JVM, so that a class only depends on what it ran itself
gradle -I "$root/gradle/axiom-shadow.init.gradle.kts" "-Daxiom.out=$tmp/witnesses" -Daxiom.classesPerJvm=1 \
  "${export_init[@]}" "-Daxiom.export.tasks=$tasks" $tasks $exports >"$tmp/capture.log" 2>&1 || fail "$tmp/capture.log" "The capture failed"
axiom snapshot --repo . --witness-dir "$tmp/witnesses" --manifest "$tmp/manifest.tsv" --out "$tmp/baseline.axg" >"$tmp/snapshot.log" 2>&1 ||
  fail "$tmp/snapshot.log" "The snapshot failed"
# EnvSpec reads the environment, so it runs every time
grep -q 'Unsealed tests.*: 1 of 15 ' "$tmp/snapshot.log" || fail "$tmp/snapshot.log" "The baseline must have 14 sealed classes and one unsealed"
git init -q . && printf 'build/\n.gradle/\n' > .gitignore && git add -A
git -c user.name=axiom -c user.email=axiom@example.invalid commit -qm baseline

# check NAME "CLASSES THAT RUN": select, then compare the filtered build with a full one
check() {
  local status=0 filtered=0
  rm -f "$tmp/manifest.tsv"
  gradle "${export_init[@]}" "-Daxiom.export.tasks=$tasks" $exports >"$tmp/export.log" 2>&1 || fail "$tmp/export.log" "$1: the export failed"
  axiom select --repo . --golden "$tmp/baseline.axg" --manifest "$tmp/manifest.tsv" --out "$tmp/ids" \
    --gradle-filter-out "$tmp/selected.tsv" >"$tmp/select.log" 2>&1 || fail "$tmp/select.log" "$1: the selection failed"
  rm -rf suite*/build/test-results
  gradle --continue $tasks >"$tmp/full.log" 2>&1 || status=$?
  reported failures "${byClass[@]}" | sort > "$tmp/full.failures"
  rm -rf suite*/build/test-results
  gradle --continue "${filter[@]}" $tasks >"$tmp/filter.log" 2>&1 || filtered=$?
  reported failures "${byClass[@]}" | sort > "$tmp/filter.failures"
  reported classes "${byClass[@]}" | sort -u | sed 's/^prices\.//' | tr '\n' ' ' > "$tmp/ran"
  diff "$tmp/full.failures" "$tmp/filter.failures" || fail "$tmp/select.log" "$1: the filtered build missed a failure"
  [[ $status == "$filtered" ]] || fail "$tmp/filter.log" "$1: the full build ended with $status, the filtered one with $filtered"
  [[ $(cat "$tmp/ran") == "$2" ]] || fail "$tmp/select.log" "$1: expected '$2' to run, but '$(cat "$tmp/ran")' ran"
  echo "Verified: $1, $(wc -l < "$tmp/filter.failures" | tr -d ' ') failure(s) in both builds"
}
break_table() { echo "package prices; public class $1 { public static int value(int x) { return x + 1; } }" > "$lib/$1.java"; }
restore() { git checkout -q . && git clean -qfd; }

check "no change" "EnvSpec "
cp "$tmp/ids" "$tmp/unchanged.ids"
[[ $(cat "$tmp/ids") == prices.EnvSpec ]] || fail "$tmp/select.log" "Classes that are turned off must not be selected"
if axiom select --repo . --golden "$tmp/baseline.axg" --out "$tmp/ids" >"$tmp/select.log" 2>&1 || ! grep -q 'Pass --manifest' "$tmp/select.log"; then
  fail "$tmp/select.log" "A selection without a manifest cannot find new specs and must fail"
fi

break_table RateTable
echo 8 > price.txt
check "a dependency and a file" "EnvSpec FileSpec RateKo RateNgTest RateSpec "

echo "== axiom run"
if axiom run --manifest "$tmp/manifest.tsv" --tests "@$tmp/ids" --junit-xml "$tmp/reports" >"$tmp/run.log" 2>&1; then
  fail "$tmp/run.log" "axiom run must fail"
fi
for expected in prices.RateSpec prices.FileSpec prices.RateKo filter-init 'gradle :suiteNg:test'; do
  grep -qF "$expected" "$tmp/run.log" || fail "$tmp/run.log" "axiom run does not mention $expected"
done
grep -rq 'name="prices.RateSpec"' "$tmp/reports" || fail "$tmp/run.log" "The JUnit XML has no case for the spec"
axiom run --manifest "$tmp/manifest.tsv" --tests prices.FeeSpec,prices.PriceSpec,prices.FeeKo,prices.PriceKo >"$tmp/run.log" 2>&1 ||
  fail "$tmp/run.log" "axiom run must pass the specs that nothing broke"
restore

break_table FeeTable
break_table PriceList
rm price.txt
check "setup, inherited and generated tests, and what Groovy looks up" \
  "EnvSpec FeeKo FeeNgTest FeeSpec FileSpec FoundSpec MadeNg PriceKo PriceNgFactory PriceSpec "
# A list without task names cannot say that a new spec is missing from it
rm -rf suite*/build/test-results
if gradle --continue "${filter[@]}" "-Daxiom.selected.file=$tmp/unchanged.ids" $tasks >"$tmp/filter.log" 2>&1; then
  fail "$tmp/filter.log" "A plain list must run these tasks in full"
fi
reported failures "${byClass[@]}" | sort | diff "$tmp/full.failures" - || fail "$tmp/filter.log" "A plain list skipped a failure"
restore

# Only Spock recorded a reader of Limits. It is also on the TestNG and Kotest class paths. No TestNG JVM loaded it, so
# that task does not run. Kotest comes with a class path scanner, which could read the class without loading it, so its
# task runs in full. Keep this edit separate so the fallback cannot hide a missed setup or factory dependency above.
sed 's/3/4/' "$lib/Limits.java" > "$tmp/Limits.java" && mv "$tmp/Limits.java" "$lib/"
check "a static field traced by only one task" "EnvSpec FeeKo LimitSpec PriceKo RateKo "
[[ $(wc -l < "$tmp/filter.failures" | tr -d ' ') == 1 ]] || fail "$tmp/filter.failures" "Expected one failure"
restore

sed 's/{ static/{ static int multiply(Integer x, Integer y) { 0 }; static/' "$spock/PriceExtension.groovy" > "$tmp/Extension" &&
  mv "$tmp/Extension" "$spock/PriceExtension.groovy"
check "a Groovy extension method that takes over a call" \
  "DoubleSpec EnvSpec FeeSpec FileSpec FoundSpec LimitSpec PriceSpec RateSpec "
[[ $(wc -l < "$tmp/filter.failures" | tr -d ' ') == 1 ]] || fail "$tmp/filter.failures" "Expected one failure"
restore

cat > "$ng/NewNgTest.java" <<'JAVA'
package prices;
public class NewNgTest extends NgBase { @org.testng.annotations.Test public void added() { throw new AssertionError("new"); } }
JAVA
cat > "$kotest/NewKo.kt" <<'KOTLIN'
package prices
class NewKo : KoBase({ test("added") { throw AssertionError("new") } })
KOTLIN
cat > "$spock/RateSpec.groovy" <<'GROOVY'
package prices
class RateSpec extends spock.lang.Specification {
    def "renamed rate of #x"() {
        expect: RateTable.value(x) < 3
        where: x << [1, 2, 3]
    }
}
GROOVY
# A new class can change what the rest of its task does (listeners, project configuration): all of it runs
check "new classes, and a feature with a new name and row" \
  "EnvSpec FeeKo FeeNgTest MadeNg NewKo NewNgTest PriceKo PriceNgFactory RateKo RateNgTest RateSpec "
[[ $(wc -l < "$tmp/filter.failures" | tr -d ' ') == 3 ]] || fail "$tmp/filter.failures" "Expected three failures"
echo "TestNG, Spock and Kotest: selective runs match full ones"
