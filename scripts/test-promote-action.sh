#!/usr/bin/env bash
# Exercise the composite action against real git commits, Gradle and the built CLI.
#   scripts/test-promote-action.sh [promote|apksim-promote]    one mode, or both; each keeps its own baseline
set -euo pipefail
modes="${1:-promote apksim-promote}"
case "$modes" in promote|apksim-promote|"promote apksim-promote") ;; *) echo "unknown mode: $modes" >&2; exit 2 ;; esac
export GITHUB_ACTION_PATH="$PWD"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export RUNNER_TEMP="$tmp" GITHUB_WORKSPACE="$tmp/repo" GITHUB_OUTPUT="$tmp/outputs"
export AXIOM_HOME="$tmp/bundle"
mkdir -p "$AXIOM_HOME"/{bin,libexec,gradle} "$GITHUB_WORKSPACE/src/test/java/demo"
cp crates/axiom-cli/target/debug/axiom "$AXIOM_HOME/bin/"
cp jvm/axiom-boot/build/libs/axiom-boot.jar jvm/axiom-agent/build/libs/axiom-agent-all.jar "$AXIOM_HOME/libexec/"
cp gradle/*.init.gradle.kts "$AXIOM_HOME/gradle/"
export PATH="$AXIOM_HOME/bin:$PATH"
cd "$GITHUB_WORKSPACE"
git init -q
git config user.email ci@example.com
git config user.name CI
echo "rootProject.name = 'demo'" > settings.gradle
cat > build.gradle <<'GRADLE'
plugins { id 'java' }
repositories { mavenCentral() }
dependencies { testImplementation 'junit:junit:4.13.2' }
tasks.register('integrationTest', Test) {
  testClassesDirs = sourceSets.test.output.classesDirs
  classpath = sourceSets.test.runtimeClasspath
}
tasks.register('unitTests') { dependsOn 'test' }
GRADLE
for name in First Second; do
  echo "package demo; public class $name { @org.junit.Test public void ok() { org.junit.Assert.assertEquals(1, 1); } }" > "src/test/java/demo/$name.java"
done
# Standard Android Gradle output metadata and the APKSim listing protocol.
mkdir -p app/build/outputs/apk/{debug,androidTest/debug}
for dir in debug androidTest/debug; do
  echo '{"variantName":"debug","elements":[{"outputFile":"app.apk"}]}' > "app/build/outputs/apk/$dir/output-metadata.json"
  touch "app/build/outputs/apk/$dir/app.apk"
done
cat > "$AXIOM_HOME/bin/apksim" <<'SCRIPT'
#!/usr/bin/env bash
set -eu
[[ "$1" == --headless ]]
shift
[[ "$1" == --instrument && "$2" == */androidTest/debug/app.apk && "$3 $4 $5" == '-e log true' && "$6 $7 $8" == "-e apksimListIgnored true" && "$9" == */apk/debug/app.apk ]]
for name in First Second; do
  echo "INSTRUMENTATION_STATUS: class=demo.$name"
  echo 'INSTRUMENTATION_STATUS: numtests=2'
  echo 'INSTRUMENTATION_STATUS: test=ok'
  echo 'INSTRUMENTATION_STATUS_CODE: 0'
done
if [[ -z "${TRUNCATED:-}" ]]; then echo 'INSTRUMENTATION_CODE: -1'; fi
SCRIPT
chmod +x "$AXIOM_HOME/bin/apksim"
cat > capture <<'SCRIPT'
#!/usr/bin/env bash
set -eu
if [[ "$AXIOM_FULL_CAPTURE" == true ]]; then
  echo '{"version":1,"classes":["demo/First","demo/Second"],"tests":{"demo.First#ok":[0],"demo.Second#ok":[1]}}' | gzip > "$AXIOM_FRESH_DEPS"
  echo '<testsuite><testcase classname="demo.First" name="ok"/><testcase classname="demo.Second" name="ok"/></testsuite>' > "$AXIOM_XML/tests.xml"
else
  grep -Fqx 'demo.First#ok' "$AXIOM_FILTER"
  echo '{"version":1,"classes":["demo/First"],"tests":{"demo.First#ok":[0]}}' | gzip > "$AXIOM_FRESH_DEPS"
  echo '<testsuite><testcase classname="demo.First" name="ok"/></testsuite>' > "$AXIOM_XML/tests.xml"
fi
SCRIPT
chmod +x capture
git add settings.gradle build.gradle src capture
git commit -qm initial
export IN_REPO=. IN_GRADLE_COMMAND=gradle IN_GRADLE_ARGS="--console=plain" IN_COMPILE_TASKS=testClasses
export IN_TEST_TASKS=test IN_EXPORT_TASKS=axiomExportClasspath IN_INVENTORY_COMMAND=''
export IN_VARIANT=debug IN_APKSIM_CAPTURE=./capture IN_REQUIRED='' AXIOM_PACKAGES=demo
export PARENT=root CACHE_HIT=false GITHUB_SHA IN_MODE IN_TARGET CACHE_PATH
for step in initial change noop; do
  GITHUB_SHA=$(git rev-parse HEAD)
  for IN_MODE in $modes; do
    IN_TARGET=''
    if [[ "$IN_MODE" == apksim-promote ]]; then IN_TARGET=android; fi
    CACHE_PATH=".axiom/$IN_MODE-demo"
    bash "$GITHUB_ACTION_PATH/scripts/promote-action.sh"
    [[ $(cat "$CACHE_PATH/revision") == "$GITHUB_SHA" ]]
    [[ -s "$CACHE_PATH/golden.axb" ]]
    if [[ "$step" == initial ]]; then
      [[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=true ]]
    else
      [[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=false ]]
    fi
  done
  PARENT=$GITHUB_SHA
  CACHE_HIT=true
  if [[ "$step" == initial ]]; then
    sed 's/(1, 1)/(2, 2)/' src/test/java/demo/First.java > first.tmp
    mv first.tmp src/test/java/demo/First.java
    git commit -qam change
  elif [[ "$step" == change ]]; then
    git commit --allow-empty -qm noop
  fi
done
if [[ "$modes" == *apksim-promote ]]; then
  # A failed listing cannot retire cached tests or silently switch to full capture.
  git commit --allow-empty -qm truncated
  GITHUB_SHA=$(git rev-parse HEAD)
  if TRUNCATED=true bash "$GITHUB_ACTION_PATH/scripts/promote-action.sh"; then exit 1; fi
  [[ $(cat "$CACHE_PATH/revision") == "$PARENT" ]]
fi
# A new ordinary JVM test needs only its own capture.
[[ "$modes" == apksim-promote ]] || (
  echo 'package demo; public class Third { @org.junit.Test public void added() {} }' > src/test/java/demo/Third.java
  git add src/test/java/demo/Third.java
  git commit -qm addition
  GITHUB_SHA=$(git rev-parse HEAD)
  IN_MODE=promote IN_TARGET='' CACHE_PATH=.axiom/promote-demo bash "$GITHUB_ACTION_PATH/scripts/promote-action.sh"
  grep -Fxq 'demo.Third#added' .axiom/promote-demo/inventory
  [[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=false ]]
  # shellcheck disable=SC2030
  export IN_MODE=promote IN_TARGET='' CACHE_PATH=.axiom/promote-demo
  promote() { bash "$GITHUB_ACTION_PATH/scripts/promote-action.sh"; }
  # Simulate a second worker whose exact parent has not finished publishing.
  # Its independent seed must agree with the incremental result.
  CACHE_PATH=.axiom/concurrent CACHE_HIT=false promote
  cmp .axiom/concurrent/inventory "$CACHE_PATH/inventory"
  [[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=true ]]
  # The independently captured store and the incremental one must both find a new failure.
  sed 's/void added() {}/void added() { throw new AssertionError(); }/' src/test/java/demo/Third.java > third.tmp
  mv third.tmp src/test/java/demo/Third.java
  gradle --console=plain -I "$(axiom path export-init)" "-Daxiom.manifest=$tmp/check.tsv" \
    -Daxiom.export.tasks=test testClasses axiomExportClasspath
  for store in promote-demo concurrent; do
    axiom select --repo . --golden ".axiom/$store/golden.axb" --manifest "$tmp/check.tsv" --out "$tmp/$store.ids"
    grep -Fxq 'demo.Third#added' "$tmp/$store.ids"
  done
  cmp "$tmp/concurrent.ids" "$tmp/promote-demo.ids"
  git show HEAD:src/test/java/demo/Third.java > src/test/java/demo/Third.java
  PARENT=$GITHUB_SHA
  git rm -q src/test/java/demo/Third.java
  git commit -qm removal
  GITHUB_SHA=$(git rev-parse HEAD)
  promote
  [[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=true ]]
  [[ $(wc -l < "$CACHE_PATH/inventory") == 2 ]]
  cp "$CACHE_PATH/inventory" expected
  PARENT=$GITHUB_SHA
  git commit --allow-empty -qm recovery
  GITHUB_SHA=$(git rev-parse HEAD)
  # No output may be published when a full capture fails.
  cp "$CACHE_PATH/checksums" prior
  echo 'invalid' >> src/test/java/demo/First.java
  if IN_FULL_SUITE=true promote; then exit 1; fi
  cmp prior "$CACHE_PATH/checksums"
  [[ $(cat "$CACHE_PATH/revision") == "$PARENT" ]]
  git show HEAD:src/test/java/demo/First.java > src/test/java/demo/First.java
  echo corrupted > "$CACHE_PATH/golden.axb"
  promote
  grep -q '^diagnostic=' "$GITHUB_OUTPUT"
  [[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=true ]]
  cmp expected "$CACHE_PATH/inventory"
  PARENT=$GITHUB_SHA
  git commit --allow-empty -qm forced
  GITHUB_SHA=$(git rev-parse HEAD)
  IN_FULL_SUITE=true promote
  [[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=true ]]
  cmp expected "$CACHE_PATH/inventory"
  # test-tasks can be a lifecycle task with options. Only the Test tasks it runs are exported and captured.
  IN_TEST_TASKS='unitTests --continue' IN_GRADLE_ARGS='--console=plain --configuration-cache' CACHE_HIT=false \
    CACHE_PATH=.axiom/lifecycle promote
  cmp expected .axiom/lifecycle/inventory
  [[ $(axiom test-tasks --golden .axiom/lifecycle/golden.axb) == test ]]
)
if [[ "$modes" == promote ]]; then exit 0; fi
CACHE_PATH=.axiom/apksim-promote-demo
GITHUB_SHA=$(git rev-parse HEAD)
# A missing APK pair forces a full run. Its XML is the inventory.
rm -f app/build/outputs/apk/debug/app.apk
bash "$GITHUB_ACTION_PATH/scripts/promote-action.sh"
[[ $(tail -1 "$GITHUB_OUTPUT") == full-capture=true ]]
PARENT=$GITHUB_SHA
# Failed inventory generation must leave the restored bundle intact.
git commit --allow-empty -qm failure
GITHUB_SHA=$(git rev-parse HEAD)
IN_INVENTORY_COMMAND=$(type -P false)
if bash "$GITHUB_ACTION_PATH/scripts/promote-action.sh"; then exit 1; fi
[[ $(cat "$CACHE_PATH/revision") == "$PARENT" ]]
