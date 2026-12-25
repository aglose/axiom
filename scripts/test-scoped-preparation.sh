#!/usr/bin/env bash
# A rollout gate on a real two-module project. Compare prepared rows, runnable
# tests and test outcomes for a leaf edit, with exactly the same source tree.
set -euo pipefail
root=$PWD
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export AXIOM_HOME=$root
cli="$root/crates/axiom-cli/target/debug/axiom"
source scripts/action-fallback.sh
cd "$tmp"
git init -q
echo "include 'left', 'right', 'services:rates'" > settings.gradle
printf 'build/\n.gradle/\n.axiom/\n' > .gitignore
cat > build.gradle <<'GRADLE'
subprojects {
    apply plugin: 'java'
    repositories { mavenCentral() }
    dependencies { testImplementation 'junit:junit:4.13.2' }
}
GRADLE
# A test resource with another name in the repository, in a directory of no module
mkdir -p config right services/config services/rates
echo 1 > config/rates.txt
cat > right/build.gradle <<'GRADLE'
processTestResources { from("$rootDir/config") { rename { 'today.txt' } } }
GRADLE
# The same below services/, which Gradle makes a project of its own without a build script
echo 1 > services/config/rates.txt
sed 's|/config|/services/config|' right/build.gradle > services/rates/build.gradle
mkdir .axiom
for project in left right; do
  mkdir -p "$project/src/test/java/$project"
  cat > "$project/src/test/java/$project/RateTest.java" <<JAVA
package $project;
public class RateTest {
  @org.junit.Test public void verify() { org.junit.Assert.assertEquals(1, 1); }
}
JAVA
done
git add .
git -c user.name=CI -c user.email=ci@example.com commit -qm base
base=$(git rev-parse HEAD)
test_scope=':left:test :right:test'
prepare() {
  local manifest=$1 scope=$2
  shift 2
  gradle -I "$root/gradle/axiom-export.init.gradle.kts" "-Daxiom.manifest=$tmp/.axiom/$manifest" \
    "-Daxiom.export.tasks=$scope" --console=plain "$@"
}
prepare base "$test_scope" -I "$root/gradle/axiom-graph.init.gradle.kts" "-Daxiom.graph.file=$tmp/.axiom/graph" \
  testClasses axiomExportClasspath axiomExportGraph
sed 's/(1, 1)/(2, 2)/' left/src/test/java/left/RateTest.java > .axiom/changed
mv .axiom/changed left/src/test/java/left/RateTest.java
git -c user.name=CI -c user.email=ci@example.com commit -qam edit
"$cli" stage1 --repo . --base "$base" --baseline-manifest .axiom/base --graph .axiom/graph \
  --plan-out .axiom/plan --gradle-tasks-out .axiom/tasks --reused-manifest-out .axiom/scoped
scope=$(valid_plan .axiom/plan .axiom/tasks .axiom/scoped "$test_scope")
[[ "$scope" == :left:test && $(cat .axiom/tasks) == :left:axiomExportClasspath ]]
prepare scoped "$scope" :left:axiomExportClasspath
printf 'left.RateTest#verify\nright.RateTest#verify\n' > .axiom/tests
run() {
  "$cli" run --manifest ".axiom/$1" --tests @.axiom/tests --metrics-out ".axiom/$1.metrics"
  grep -E '^(passed|failed|skipped)=' ".axiom/$1.metrics" > ".axiom/$1.outcomes"
  grep -Fxq passed=2 ".axiom/$1.outcomes"
}
run scoped
prepare full "$test_scope" testClasses axiomExportClasspath
diff <(sort .axiom/scoped) <(sort .axiom/full)
run full
cmp .axiom/scoped.outcomes .axiom/full.outcomes

# No recorded name matches config/rates.txt, so every module has to be prepared
base=$(git rev-parse HEAD)
echo 2 > config/rates.txt
git -c user.name=CI -c user.email=ci@example.com commit -qam rates
"$cli" stage1 --repo . --base "$base" --baseline-manifest .axiom/full --graph .axiom/graph \
  --plan-out .axiom/plan --gradle-tasks-out .axiom/tasks --reused-manifest-out .axiom/scoped
grep -Fxq axiomExportClasspath .axiom/tasks
prepare full "$test_scope" testClasses axiomExportClasspath
grep -Fxq 2 right/build/resources/test/today.txt

# Nor is services/config/rates.txt a file of the project :services alone
base=$(git rev-parse HEAD)
echo 2 > services/config/rates.txt
git -c user.name=CI -c user.email=ci@example.com commit -qam 'service rates'
"$cli" stage1 --repo . --base "$base" --baseline-manifest .axiom/full --graph .axiom/graph \
  --plan-out .axiom/plan --gradle-tasks-out .axiom/tasks --reused-manifest-out .axiom/scoped
grep -Fxq axiomExportClasspath .axiom/tasks
prepare full "$test_scope" testClasses axiomExportClasspath
grep -Fxq 2 services/rates/build/resources/test/today.txt
