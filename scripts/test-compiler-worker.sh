#!/usr/bin/env bash
# Real KSP generation and incremental vs clean Kotlin output on a disposable, isolated worker.
set -euo pipefail
root=$PWD
tmp=$(mktemp -d)
export AXIOM_COMPILER_HOME="$tmp/worker" AXIOM_GRADLE=gradle
mkdir -p "$tmp/project"
cd "$tmp/project"
trap 'if [[ -d "$AXIOM_COMPILER_HOME" ]]; then GRADLE_USER_HOME="$AXIOM_COMPILER_HOME" gradle --stop >/dev/null; fi; rm -rf "$tmp"' EXIT
git init -q
cat > settings.gradle <<'GRADLE'
pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { mavenCentral() } }
rootProject.name = 'compiler-test'
include 'processor', 'library', 'consumer'
GRADLE
cat > build.gradle <<'GRADLE'
plugins {
    id 'org.jetbrains.kotlin.jvm' version '2.3.20' apply false
    id 'com.google.devtools.ksp' version '2.3.16' apply false
}
subprojects { apply plugin: 'org.jetbrains.kotlin.jvm' }
project(':processor') {
    dependencies { implementation 'com.google.devtools.ksp:symbol-processing-api:2.3.16' }
}
project(':library') {
    apply plugin: 'com.google.devtools.ksp'
    dependencies { ksp project(':processor') }
}
project(':consumer') {
    dependencies { implementation project(':library') }
}
GRADLE
mkdir -p {processor,library,consumer}/src/main/kotlin processor/src/main/resources/META-INF/services
echo GenerateRates > processor/src/main/resources/META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider
cat > processor/src/main/kotlin/GenerateRates.kt <<'KOTLIN'
import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.KSAnnotated
class GenerateRates : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment) = object : SymbolProcessor {
        override fun process(resolver: Resolver): List<KSAnnotated> {
            val source = resolver.getNewFiles().firstOrNull { it.fileName == "Price.kt" } ?: return emptyList()
            environment.codeGenerator.createNewFile(Dependencies(false, source), "", "Rates").writer().use {
                it.write("const val rate = 7")
            }
            return emptyList()
        }
    }
}
KOTLIN
echo 'fun cost() = price() + rate' > consumer/src/main/kotlin/Cost.kt
echo 'inline fun price() = 1' > library/src/main/kotlin/Price.kt
git add .
args=(--console=plain --no-build-cache --max-workers=2)
if [[ -n "${OFFLINE:-}" ]]; then args+=(--offline); fi
build() {
  echo "=== $1 ==="
  shift
  if [[ "${BENCHMARK:-}" == stock ]]; then
    time GRADLE_USER_HOME="$AXIOM_COMPILER_HOME" gradle "${args[@]}" "$@" :consumer:classes
  else
    time "$root/scripts/compiler-worker.py" "${args[@]}" "$@" :consumer:classes
  fi
  for log in "$AXIOM_COMPILER_HOME"/daemon/*/daemon-*.out.log; do
    pid=${log##*/daemon-}
    ps -o pid=,rss= -p "${pid%.out.log}" || true
  done
}
build cold
echo 'inline fun price() = 2' > library/src/main/kotlin/Price.kt
build inline
if [[ -n "${BENCHMARK:-}" ]]; then exit; fi
snapshot() {
  for m in library consumer; do
    mkdir -p "$tmp/snapshot/$m"
    cp -R "$m/build/classes" "$tmp/snapshot/$m/"
  done
  build "clean-$1" clean
  for m in library consumer; do diff -r "$tmp/snapshot/$m/classes" "$m/build/classes"; done
}
snapshot inline
echo 'inline fun price() = 3L' > library/src/main/kotlin/Price.kt
build ABI
snapshot ABI
sed 's/rate = 7/rate = 8/' processor/src/main/kotlin/GenerateRates.kt > changed
mv changed processor/src/main/kotlin/GenerateRates.kt
build KSP
snapshot KSP
# A toolchain policy change must restart the compiler even if the launcher did not move.
echo 'org.gradle.java.installations.auto-download=false' > gradle.properties
build toolchain
snapshot toolchain
