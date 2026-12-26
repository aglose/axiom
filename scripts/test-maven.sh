#!/usr/bin/env bash
# Capture, select and filter a real multi-module Maven build with the extension. Needs Maven 3.9, the jars and
# a cargo build:
#   gradle :jvm:axiom-boot:jar :jvm:axiom-agent:shadowJar :jvm:axiom-maven:jar
#   cargo build --manifest-path crates/axiom-cli/Cargo.toml
# Env: MVN (default: mvn), MAVEN_REPO (local repository, default: Maven's own), SUREFIRE (plugin version).
set -euo pipefail
cd "$(dirname "$0")/.."
export AXIOM_HOME="$PWD"
axiom="$PWD/crates/axiom-cli/target/debug/axiom"
ext=$("$axiom" path maven-extension)
[[ -f "$ext" ]] || { echo "$ext does not exist: run gradle :jvm:axiom-maven:jar"; exit 1; }
tmp=$(cd "$(mktemp -d)" && pwd -P)
trap 'rm -rf "$tmp"' EXIT
repo="$tmp/repo"
mkdir -p "$repo"/{rates,shop}/src/{main,test}/java/demo "$repo/shop/src/main/resources/demo"
cd "$repo"

cat > pom.xml <<XML
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>demo</groupId><artifactId>demo</artifactId><version>1</version><packaging>pom</packaging>
  <modules><module>rates</module><module>shop</module></modules>
  <properties>
    <maven.compiler.release>17</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <build><plugins>
    <plugin><artifactId>maven-surefire-plugin</artifactId><version>${SUREFIRE:-3.5.4}</version></plugin>
    <plugin><artifactId>maven-failsafe-plugin</artifactId><version>${SUREFIRE:-3.5.4}</version>
      <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>
    </plugin>
  </plugins></build>
</project>
XML
# JUnit 4, with an argLine that a coverage plugin sets while the build runs
cat > rates/pom.xml <<'XML'
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>demo</groupId><artifactId>demo</artifactId><version>1</version></parent>
  <artifactId>rates</artifactId>
  <dependencies>
    <dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version><scope>test</scope></dependency>
  </dependencies>
  <build><plugins>
    <plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId><version>0.8.12</version>
      <executions><execution><goals><goal>prepare-agent</goal></goals></execution></executions>
    </plugin>
    <plugin><artifactId>maven-surefire-plugin</artifactId>
      <configuration><argLine>@{argLine} -Dfixture.arg="two words"</argLine></configuration>
    </plugin>
  </plugins></build>
</project>
XML
# JUnit 5, with unit tests and integration tests
cat > shop/pom.xml <<'XML'
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>demo</groupId><artifactId>demo</artifactId><version>1</version></parent>
  <artifactId>shop</artifactId>
  <dependencies>
    <dependency><groupId>demo</groupId><artifactId>rates</artifactId><version>1</version></dependency>
    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>5.11.3</version><scope>test</scope></dependency>
  </dependencies>
</project>
XML
cat > rates/src/main/java/demo/RateTable.java <<'JAVA'
package demo;
public class RateTable {
  public int price() { return 10; }
  public int fee() { return 2; }
}
JAVA
cat > rates/src/test/java/demo/RateTableTest.java <<'JAVA'
package demo;
import org.junit.*;
public class RateTableTest {
  @Test public void price() { Assert.assertEquals(10, new RateTable().price()); }
  @Test public void fee() { Assert.assertEquals(2, new RateTable().fee()); }
  @Test public void argument() { Assert.assertEquals("two words", System.getProperty("fixture.arg")); }
  @Ignore @Test public void ignored() { }
}
JAVA
cat > rates/src/test/java/demo/RoundingTest.java <<'JAVA'
package demo;
import org.junit.*; import org.junit.runner.RunWith; import org.junit.runners.Parameterized;
@RunWith(Parameterized.class)
public class RoundingTest {
  @Parameterized.Parameters(name = "{index}: to {0}, x") public static Object[] data() { return new Object[] {1, 2}; }
  @Parameterized.Parameter public int to;
  @Test public void rounds() { Assert.assertTrue(to > 0); }
}
JAVA
cat > shop/src/main/java/demo/PriceList.java <<'JAVA'
package demo;
public class PriceList {
  public int total(int n) { return n * new RateTable().price(); }
  public int pairPrice() { return total(2); }
  public String name() { return "list"; }
  public String greeting() throws java.io.IOException {
    try (var in = PriceList.class.getResourceAsStream("greeting.txt")) { return new String(in.readAllBytes()).trim(); }
  }
}
JAVA
echo hello > shop/src/main/resources/demo/greeting.txt
cat > shop/src/test/java/demo/PriceListTest.java <<'JAVA'
package demo;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.*; import org.junit.jupiter.params.*; import org.junit.jupiter.params.provider.*;
class PriceListTest {
  @ParameterizedTest @ValueSource(ints = {1, 2}) void total(int n) { assertEquals(10 * n, new PriceList().total(n)); }
  @Test void name() { assertEquals("list", new PriceList().name()); }
  @Test void other() { }
  @Disabled @Test void disabled() { }
  @Nested class Inner { @Test void deep() { assertEquals("list", new PriceList().name()); } }
}
JAVA
cat > shop/src/test/java/demo/GreetingTest.java <<'JAVA'
package demo;
import org.junit.jupiter.api.*;
class GreetingTest { @Test void greets() throws Exception { Assertions.assertEquals("hello", new PriceList().greeting()); } }
JAVA
cat > shop/src/test/java/demo/ShopIT.java <<'JAVA'
package demo;
import org.junit.jupiter.api.*;
class ShopIT {
  @Test void sells() { Assertions.assertEquals(20, new PriceList().pairPrice()); }
  @Test void opens() { }
}
JAVA
echo target/ > .gitignore
git init -q
git add .
git -c user.name=CI -c user.email=ci@example.com commit -qm initial

mvn() {
  command "${MVN:-mvn}" -B -ntp ${MAVEN_REPO:+"-Dmaven.repo.local=$MAVEN_REPO"} "-Dmaven.ext.class.path=$ext" "$@" > "$tmp/log" 2>&1
}
die() { echo "FAIL $*"; tail -${LINES_OF_LOG:-40} "$tmp/log"; exit 1; }
is() { [[ "$2" == "$3" ]] || die "$1"$'\n'"got:  $2"$'\n'"want: $3"; echo "ok   $1"; }
fails() { local what="$1"; shift; if "$@" > "$tmp/out" 2>&1; then die "$what: it succeeded"; fi; echo "ok   $what"; }
says() { grep -qF "$2" "$tmp/log" "$tmp/out" 2>/dev/null || die "$1: nobody says '$2'"; echo "ok   $1"; }
# What the last build ran, as module/Class#method of every test that was not disabled
ran() {
  python3 - "$repo" <<'PY'
import glob, sys, xml.etree.ElementTree as xml
out = set()
for f in glob.glob(sys.argv[1] + "/*/target/*-reports/TEST-*.xml"):
    module, reports = f[len(sys.argv[1]) + 1:].split("/")[0::2][:2]
    for t in xml.parse(f).iter("testcase"):
        if t.find("skipped") is None:
            out.add(f"{reports.split('-')[0]}:{module}/{t.get('classname').removeprefix('demo.')}#{t.get('name').split('(')[0].split('[')[0].split('{')[0]}")
print(" ".join(sorted(out)))
PY
}
# build, then select against the baseline: the lines of the filter file
select_tests() {
  mvn process-test-classes "-Daxiom.manifest=$tmp/now.tsv" || die "the build for select"
  rm -f "$tmp/filter"
  "$axiom" select --repo "$repo" --golden "$tmp/golden.axg" --manifest "$tmp/now.tsv" --gradle-filter-out "$tmp/filter" > "$tmp/out" 2>&1 \
    || { cat "$tmp/out"; die "select"; }
  tr '\t' ' ' < "$tmp/filter" | grep -v '^#' | sort | tr '\n' ';' || true
}
filtered() { mvn clean verify "-Daxiom.selected.file=$tmp/filter" "$@"; }

rates="demo:rates:test@default-test" unit="demo:shop:test@default-test" it="demo:shop:integration-test@default"
all="failsafe:shop/ShopIT#opens failsafe:shop/ShopIT#sells surefire:rates/RateTableTest#argument surefire:rates/RateTableTest#fee surefire:rates/RateTableTest#price surefire:rates/RoundingTest#rounds surefire:shop/GreetingTest#greets surefire:shop/PriceListTest#name surefire:shop/PriceListTest#other surefire:shop/PriceListTest#total surefire:shop/PriceListTest\$Inner#deep"

mvn clean verify "-Daxiom.out=$tmp/capture" "-Daxiom.manifest=$tmp/baseline.tsv" || die "the capture"
is "a capture runs every test" "$(ran)" "$all"
[[ -s rates/target/jacoco.exec ]] || die "the coverage plugin's agent is gone"
"$axiom" snapshot --repo "$repo" --witness-dir "$tmp/capture" --manifest "$tmp/baseline.tsv" --out "$tmp/golden.axg" > "$tmp/out" 2>&1 \
  || { cat "$tmp/out"; die "snapshot"; }
cp "$tmp/golden.axg" "$tmp/first.axg"
is "an unchanged build selects nothing" "$(select_tests)" ""
filtered || die "a build with an empty selection"
is "an empty selection runs nothing" "$(ran)" ""

edit() { python3 - "$@" <<'PY'
import sys
path, old, new = sys.argv[1:]
text = open(path).read()
assert old in text, (path, old)
open(path, "w").write(text.replace(old, new))
PY
}
undo() { git checkout -q . && git clean -fdq; }

# A changed method: its unit test, and the tests of the other module that reach it, in the right phase. (The nested
# class runs in the JVM in which its outer class just ran, so it counts as affected too.)
price="$rates demo.RateTableTest#price;$it demo.ShopIT#sells;$unit demo.PriceListTest#total;$unit demo.PriceListTest\$Inner#deep;"
edit rates/src/main/java/demo/RateTable.java "return 10;" "return 11;"
is "a changed method selects the tests that ran it" "$(select_tests)" "$price"
fails "the selected unit test fails the build" filtered
is "only the selected test ran before that" "$(ran)" "surefire:rates/RateTableTest#price"
filtered -Dmaven.test.failure.ignore || die "a filtered build that goes on after failures"
is "every selected test runs in its phase" "$(ran)" \
  "failsafe:shop/ShopIT#sells surefire:rates/RateTableTest#price surefire:shop/PriceListTest#total surefire:shop/PriceListTest\$Inner#deep"
undo

# Surefire sees ShopIT on its classpath but recorded no reader. Editing ShopIT
# selects all shop unit tests, while Failsafe can narrow the edit to sells.
edit shop/src/test/java/demo/ShopIT.java "assertEquals(20" "assertEquals(21"
shop_units="$unit demo.GreetingTest#greets;$unit demo.PriceListTest#name;$unit demo.PriceListTest#other;$unit demo.PriceListTest#total;$unit demo.PriceListTest\$Inner#deep;"
is "an integration test edit also selects its untraced unit task" "$(select_tests)" "$it demo.ShopIT#sells;$shop_units"
undo

# Both phases read PriceList, but only the integration test calls pairPrice.
# Nothing runs in the test phase, and Failsafe's verify goal fails the build.
edit shop/src/main/java/demo/PriceList.java "return total(2);" "return total(3);"
is "an integration-only dependency selects the integration test" "$(select_tests)" "$it demo.ShopIT#sells;"
fails "a failed integration test fails the build" filtered
is "only the integration test ran" "$(ran)" "failsafe:shop/ShopIT#sells"
undo
: > "$tmp/filter"
mvn verify "-Daxiom.selected.file=$tmp/filter" || die "a build in which the result of an earlier one still lies around"
echo "ok   and does not fail the next build, which selects nothing"

# What decides how a module runs its tests selects all of them, but no test of a module that cannot see it
owners() { tr ';' '\n' <<<"$1" | cut -d' ' -f1 | sort -u | grep . | tr '\n' ' '; }
has() { [[ ";$2" == *";$3;"* ]] || die "$1: '$3' is not in $2"; echo "ok   $1"; }
echo changed > shop/src/main/resources/demo/greeting.txt
got=$(select_tests)
has "a changed resource selects the test that reads it" "$got" "$unit demo.GreetingTest#greets"
is "and none of the other module" "$(owners "$got")" "$it $unit "
undo
sed 's/class GreetingTest/class AddedTest/' shop/src/test/java/demo/GreetingTest.java > shop/src/test/java/demo/AddedTest.java
got=$(select_tests)
has "a new test class is selected" "$got" "$unit demo.AddedTest#greets"
is "in its phase and its module" "$(grep -o '[^ ;]* demo.AddedTest' <<<"$got") $(owners "$got")" "$unit demo.AddedTest $it $unit "
filtered || die "a filtered build with a new test"
[[ $(ran) == *AddedTest#greets* ]] || die "the new test did not run"
undo
edit rates/src/test/java/demo/RateTableTest.java "@Ignore" "@Test public void added() { } @Ignore"
got=$(select_tests)
has "a new test method is selected" "$got" "$rates demo.RateTableTest#added"
is "and only its module" "$(owners "$got")" "$rates "
undo
rm shop/src/test/java/demo/GreetingTest.java
mvn clean || die "clean"
got=$(select_tests)
[[ "$got" != *GreetingTest* ]] || die "a removed test is selected: $got"
filtered || die "a filtered build without the removed test"
[[ $(ran) != *GreetingTest* ]] || die "the removed test ran"
echo "ok   a removed test is not selected"
undo
edit rates/pom.xml "two words" "three words"
has "another argLine selects the tests that get it" "$(select_tests)" "$rates demo.RateTableTest#argument"
undo
mvn clean || die "clean"
is "back at the baseline nothing is selected" "$(select_tests)" ""

# When in doubt, everything runs or the build stops
mvn clean verify "-Daxiom.selected.file=$tmp/missing" || die "a build without a selection file"
is "without a selection file every test runs" "$(ran)" "$all"
echo "demo.RateTableTest#fee" > "$tmp/plain"
mvn clean verify "-Daxiom.selected.file=$tmp/plain" || die "a build with a plain selection file"
is "a file that names no modules runs every test" "$(ran)" "$all"
printf 'demo:shop\tdemo.GoneTest#gone\n' > "$tmp/filter"
fails "a selection of another build stops this one" filtered
says "and says so" "has no test classes [demo.GoneTest]"
printf 'demo:elsewhere\tdemo.OtherTest#a\n' > "$tmp/filter"
fails "requireAll refuses an owner that did not run" filtered -Daxiom.filter.requireAll=true
printf 'demo:shop\tdemo.ShopIT#opens\n%s\tdemo.GreetingTest#greets\n' "$unit" > "$tmp/filter"
filtered -T2 || die "a parallel filtered build"
is "a selection by module finds the phase, also with -T" "$(ran)" "failsafe:shop/ShopIT#opens surefire:shop/GreetingTest#greets"

# Captures with a hole in them
capture() { rm -rf "$tmp/hole"; mvn clean verify "-Daxiom.out=$tmp/hole" "-Daxiom.manifest=$tmp/hole.tsv" "$@"; }
snapshot() { "$axiom" snapshot --repo "$repo" --witness-dir "$tmp/hole" --manifest "$tmp/hole.tsv" --out "$tmp/hole.axg"; }
fails "a capture of some tests is refused" capture -Dtest=GreetingTest -Dsurefire.failIfNoSpecifiedTests=false
says "and says why" "A capture needs every test"
fails "its snapshot is refused as well" snapshot
fails "a capture into a used directory is refused" mvn verify "-Daxiom.out=$tmp/capture"
fails "a capture with a selection is refused" capture "-Daxiom.selected.file=$tmp/filter"

edit shop/src/test/java/demo/GreetingTest.java "Assertions.assertEquals" 'if (true) Runtime.getRuntime().halt(1); Assertions.assertEquals'
fails "a test JVM that dies fails the capture" capture -fae
fails "its snapshot is refused" snapshot
undo
edit shop/src/test/java/demo/ShopIT.java "void opens() {" "void opens() throws Exception { Thread.sleep(12_000);"
capture -Dfailsafe.timeout=4 -fn || true
fails "a stopped integration test makes the snapshot refuse" snapshot
edit rates/src/test/java/demo/RateTableTest.java "void fee() {" "void fee() throws Exception { Thread.sleep(12_000);"
capture -Dsurefire.timeout=4 -Dmaven.test.failure.ignore -fn || true
fails "and so does a stopped unit test, whatever the build ignores" snapshot
undo
edit rates/src/main/java/demo/RateTable.java "return 10;" "return 11;"
fails "a capture that stops at a failed test" capture
fails "has a snapshot that is refused" snapshot
capture -fn || die "a capture with -fn"
undo
capture -fn || die "a capture with -fn"
snapshot > "$tmp/out" 2>&1 || { cat "$tmp/out"; die "a whole capture"; }
rm "$(ls "$tmp"/hole/*.jsonl.gradle | head -1)"
fails "a capture that lost its test results is refused" snapshot

# A baseline with a failed test: the test is selected until it passes
edit rates/src/test/java/demo/RateTableTest.java "assertEquals(2," "assertEquals(3,"
capture -fn -Daxiom.isolation=jvm || die "a capture with a failed test"
snapshot > "$tmp/out" 2>&1 || { cat "$tmp/out"; die "the snapshot of a capture with a failed test"; }
cp "$tmp/hole.axg" "$tmp/golden.axg"
has "a test that failed in the baseline stays selected" "$(select_tests)" "$rates demo.RateTableTest#fee"
undo

# axiom verify compares a full capture of a change with the selection
edit shop/src/main/java/demo/PriceList.java 'return "list"' 'return "lists"'
rm -rf "$tmp/capture"; cp "$tmp/first.axg" "$tmp/golden.axg"
capture -Dmaven.test.failure.ignore || die "a capture for verify"
"$axiom" verify --repo "$repo" --golden "$tmp/golden.axg" --actual-witness-dir "$tmp/hole" --manifest "$tmp/hole.tsv" > "$tmp/out" 2>&1 \
  || { cat "$tmp/out"; die "verify"; }
echo "ok   axiom verify finds no failure outside the selection"
fails "axiom run refuses a Maven manifest" "$axiom" run --manifest "$tmp/now.tsv" --tests ALL
says "and says what to do" "Run them in Maven"
undo

# Display names: Surefire 3.5.4 reports them as the name of the class. Two nested classes have the same one here
cat > shop/src/test/java/demo/NamedTest.java <<'JAVA'
package demo;
import org.junit.jupiter.api.*;
@DisplayName("A price list 😀")
class NamedTest {
  @Test @DisplayName("has a name") void name() { Assertions.assertEquals("list", new PriceList().name()); }
  @Nested @DisplayName("when empty") class Empty { @Test void size() { } }
  @Nested class Full { @Nested @DisplayName("when empty") class Later { @Test void size() { new PriceList().name(); } } }
}
JAVA
capture || die "a capture with display names"
snapshot > "$tmp/out" 2>&1 || { cat "$tmp/out"; die "the snapshot of a capture with display names"; }
cp "$tmp/hole.axg" "$tmp/golden.axg"
edit shop/src/main/java/demo/PriceList.java 'return "list"' 'return "lists"'
got=$(select_tests)
has "a test in a class with a display name is selected" "$got" "$unit demo.NamedTest#name"
has "and one in a nested class" "$got" "$unit demo.NamedTest\$Full\$Later#size"
fails "and fails the build" filtered
undo

# A JUnit 4 suite runs a class that no include pattern has. A selection of that class would run nothing.
cat > rates/src/test/java/demo/AllTests.java <<'JAVA'
package demo;
import org.junit.runner.RunWith; import org.junit.runners.Suite;
@RunWith(Suite.class) @Suite.SuiteClasses(FeeChecks.class) public class AllTests { }
JAVA
cat > rates/src/test/java/demo/FeeChecks.java <<'JAVA'
package demo;
public class FeeChecks { @org.junit.Test public void fee() { org.junit.Assert.assertEquals(2, new RateTable().fee()); } }
JAVA
capture || die "a capture with a suite"
says "a suite is not supported" "$rates has JUnit 4 suites"
snapshot > "$tmp/out" 2>&1 || { cat "$tmp/out"; die "the snapshot of a capture with a suite"; }
cp "$tmp/hole.axg" "$tmp/golden.axg"
edit rates/src/main/java/demo/RateTable.java "return 2;" "return 3;"
select_tests > /dev/null
fails "its tests always run" filtered
[[ $(ran) == *FeeChecks#fee* || $(ran) == *AllTests#fee* ]] || die "the test of the suite did not run: $(ran)"
git checkout -q rates/src/main
sed -i.bak 's/AllTests/SuiteBase/' rates/src/test/java/demo/AllTests.java
mv rates/src/test/java/demo/AllTests.java rates/src/test/java/demo/SuiteBase.java
echo 'package demo; public class AllTests extends SuiteBase { }' > rates/src/test/java/demo/AllTests.java
fails "a capture with a suite that is not recognized is refused" capture
says "and says why" "runs [demo.FeeChecks] through another class"
undo

# So does a test class that inherits @Nested classes
cat > shop/src/test/java/demo/ContractBaseTest.java <<'JAVA'
package demo;
import org.junit.jupiter.api.*;
abstract class ContractBaseTest { @Nested class Shared { @Test void name() { Assertions.assertEquals("list", new PriceList().name()); } } }
JAVA
echo 'package demo; class ContractTest extends ContractBaseTest { @org.junit.jupiter.api.Test void own() { } }' > shop/src/test/java/demo/ContractTest.java
capture || die "a capture with inherited nested classes"
says "inherited nested classes are not supported" "$unit has test classes that inherit the @Nested classes of [demo/Contract"
snapshot > "$tmp/out" 2>&1 || { cat "$tmp/out"; die "the snapshot of a capture with inherited nested classes"; }
cp "$tmp/hole.axg" "$tmp/golden.axg"
edit shop/src/main/java/demo/PriceList.java 'return "list"' 'return "lists"'
select_tests > /dev/null
fails "these tests always run" filtered
[[ $(ran) == *'ContractBaseTest$Shared#name'* ]] || die "the inherited test did not run: $(ran)"
undo

# A jar that holds more than the classes directory: a build for select cannot see that, so its tests always run
edit shop/pom.xml "</dependencies>" "</dependencies><build><plugins>
  <plugin><artifactId>maven-resources-plugin</artifactId><executions><execution><id>pack</id><phase>prepare-package</phase>
    <goals><goal>copy-resources</goal></goals><configuration><outputDirectory>\${project.build.directory}/packed</outputDirectory>
    <resources><resource><directory>\${project.build.outputDirectory}</directory></resource><resource><directory>packed</directory></resource></resources>
    </configuration></execution></executions></plugin>
  <plugin><artifactId>maven-jar-plugin</artifactId><configuration><classesDirectory>\${project.build.directory}/packed</classesDirectory></configuration></plugin>
  </plugins></build>"
mkdir shop/packed && echo 1 > shop/packed/rates.txt
capture || die "a capture with another jar"
snapshot > "$tmp/out" 2>&1 || { cat "$tmp/out"; die "the snapshot of a capture with another jar"; }
cp "$tmp/hole.axg" "$tmp/golden.axg"
is "the tests of a jar that is not the classes directory always run" "$(select_tests)" "$it demo.ShopIT#opens;$it demo.ShopIT#sells;"
echo "Maven: all checks passed"
