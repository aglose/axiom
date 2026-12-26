---
title: Installation
---

# Installation

Axiomatic ships as a single self-contained bundle containing:

- `bin/axiomatic` and `bin/axiom` — zero-dependency native Rust CLI
- `libexec/axiom-agent-all.jar` — shaded ASM bytecode agent, selector, store, and test runner
- `libexec/axiom-boot.jar` — Bootstrap-ClassLoader probe bridge
- `libexec/axiom-dsl-*.jar` — optional `@UnitProof` / `AxiomFakes` hermetic DSL
- `gradle/*.init.gradle.kts` — zero-touch Gradle init scripts

## Moving from Axiom

Existing shell scripts can keep using `axiom`. [Update GitHub workflow references](ci-and-merge-queue.md#repository-rename) separately. Releases through v0.13.0 ship only that name. The new Homebrew formula links only `axiomatic`, so it can coexist with a different tool named `axiom`.

To switch, install the new formula and replace the executable name in your scripts. For example, use `-Daxiom.home="$(axiomatic path home)"`. Keep `-Daxiom.*`, `AXIOM_*`, Gradle task names, and `.axiom/` unchanged. If you set `AXIOM_HOME`, unset it before switching or point it at the new bundle so the CLI and JARs come from the same release.

The rename alone does not require a fresh baseline. Follow the [changelog](changelog.md) for version-specific upgrade steps.

## Requirements

- **JVM:** JDK 17+ (JDK 21+ recommended)
- **OS:** macOS Apple Silicon (`aarch64-apple-darwin`) or Linux x86_64 (`x86_64-unknown-linux-gnu`)
- **Gradle:** CI uses 8.14.2. Check the init scripts with your project’s Gradle version and plugins before enabling selection. The build-status script requires Gradle 8.1 or later.

## Homebrew (macOS & Linux)

```bash
brew install aglose/tap/axiomatic
```

Upgrade to the latest release:

```bash
brew upgrade aglose/tap/axiomatic
```

## Direct Release Tarball (No Homebrew / No CLT)

=== "macOS (Apple Silicon)"

    ```bash
    version=v@VERSION@
    mkdir -p ~/.local/axiomatic ~/.local/bin && \
    curl -fsSL "https://github.com/aglose/axiomatic/releases/download/${version}/axiom-${version}-aarch64-apple-darwin.tar.gz" \
      | tar -xz -C ~/.local/axiomatic && \
    ln -sf ~/.local/axiomatic/bin/axiomatic ~/.local/bin/axiomatic
    ```

=== "Linux (x86_64)"

    ```bash
    version=v@VERSION@
    mkdir -p ~/.local/axiomatic ~/.local/bin && \
    curl -fsSL "https://github.com/aglose/axiomatic/releases/download/${version}/axiom-${version}-x86_64-unknown-linux-gnu.tar.gz" \
      | tar -xz -C ~/.local/axiomatic && \
    ln -sf ~/.local/axiomatic/bin/axiomatic ~/.local/bin/axiomatic
    ```

Verify the install and check resolved bundle paths:

```bash
axiomatic --version
axiomatic path home
axiomatic path shadow-init
axiomatic path export-init
axiomatic path agent-jar
```

## Building from Source

Requires JDK 21+ and Rust 1.80+:

```bash
git clone https://github.com/aglose/axiomatic && cd axiomatic
gradle :jvm:axiom-boot:jar :jvm:axiom-agent:shadowJar :jvm:axiom-dsl:jar :jvm:axiom-maven:jar
cargo test --manifest-path crates/axiom-cli/Cargo.toml
cargo build --release --manifest-path crates/axiom-cli/Cargo.toml
AXIOM_HOME="$PWD" crates/axiom-cli/target/release/axiomatic path agent-jar
```
