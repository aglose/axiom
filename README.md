# Axiom

**100% sound deterministic test selection & ultra-fast execution for Kotlin, Java, and Android Gradle monorepos.**

## Architecture

- **`jvm/axiom-boot`** — Zero-dependency Bootstrap-ClassLoader probe bridge (`dev.axiom.boot.AxiomProbes`), safe across all ClassLoaders including Robolectric's `SandboxClassLoader`.
- **`jvm/axiom-agent`** — Pure-Java ASM bytecode agent (`AxiomAgent`), canonical semantic bytecode & XML resource-key hasher (`AxiomCore`), JUnit 4 & JUnit 5 witness listeners, and shadow-mode selector.
- **`crates/axiom-cli`** — Zero-dependency native Rust CLI (`axiom hash`, `axiom select`, `axiom shadow`) with fast JVM classfile parsing, canonical semantic hashing, and inverted-index selection.
- **`gradle/axiom-shadow.init.gradle.kts`** — Zero-touch Gradle init script to run Axiom in Shadow Mode on any existing Kotlin/Android/KMP repo without modifying build files.
- **`Formula/axiom.rb`** — Homebrew formula for `aglose/homebrew-tap`.

## Quick Start (Zero-Touch Shadow Mode on Any Gradle Repo)

```bash
# 1. Build Axiom JVM agent & CLI jar
./gradlew :jvm:axiom-boot:jar :jvm:axiom-agent:agentJar

# 2. Record baseline Golden Witness Store on a Gradle repo (e.g., HomeSafe)
./gradlew -p /path/to/repo \
  -I /path/to/axiom/gradle/axiom-shadow.init.gradle.kts \
  -Paxiom.home=/path/to/axiom \
  -Paxiom.out=/tmp/axiom-homesafe \
  :shared:testAndroidHostTest

# 3. Hash compiled bytecode + resources into the Golden Witness Store
java -cp jvm/axiom-agent/build/libs/axiom-agent-all.jar dev.axiom.cli.AxiomMain \
  snapshot --repo /path/to/repo --witness-dir /tmp/axiom-homesafe --out /tmp/axiom-homesafe/golden.axg

# 4. Select exact sound tests after an edit (or verify shadow mode)
java -cp jvm/axiom-agent/build/libs/axiom-agent-all.jar dev.axiom.cli.AxiomMain \
  select --repo /path/to/repo --golden /tmp/axiom-homesafe/golden.axg
```
