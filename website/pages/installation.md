---
title: Installation
---

# Installation

Axiom ships as a single self-contained bundle containing:

- `bin/axiom` — zero-dependency native Rust CLI
- `libexec/axiom-agent-all.jar` — 308 KB shaded ASM bytecode agent + runner + store
- `libexec/axiom-boot.jar` — 5.3 KB Bootstrap-ClassLoader probe bridge
- `libexec/axiom-dsl-*.jar` — optional `@UnitProof` / `AxiomFakes` hermetic DSL
- `gradle/*.init.gradle.kts` — zero-touch Gradle init scripts

## Requirements

- **JVM:** JDK 17+ (JDK 21+ recommended; **JDK 25** enables Project Leyden `-XX:AOTCache` for ~335 ms cold test runs)
- **OS:** macOS Apple Silicon (`aarch64-apple-darwin`) or Linux x86_64 (`x86_64-unknown-linux-gnu`)
- **Gradle:** Gradle 7.x, 8.x, or 9.x (including Configuration Cache and Isolated Projects)

## Homebrew (macOS & Linux)

```bash
brew install aglose/tap/axiom
```

Upgrade to the latest release:

```bash
brew upgrade aglose/tap/axiom
```

## Direct Release Tarball (No Homebrew / No CLT)

=== "macOS (Apple Silicon)"

    ```bash
    mkdir -p ~/.local/axiom ~/.local/bin && \
    curl -fsSL https://github.com/aglose/axiom/releases/download/v@VERSION@/axiom-v@VERSION@-aarch64-apple-darwin.tar.gz \
      | tar -xz -C ~/.local/axiom && \
    ln -sf ~/.local/axiom/bin/axiom ~/.local/bin/axiom
    ```

=== "Linux (x86_64)"

    ```bash
    mkdir -p ~/.local/axiom ~/.local/bin && \
    curl -fsSL https://github.com/aglose/axiom/releases/download/v@VERSION@/axiom-v@VERSION@-x86_64-unknown-linux-gnu.tar.gz \
      | tar -xz -C ~/.local/axiom && \
    ln -sf ~/.local/axiom/bin/axiom ~/.local/bin/axiom
    ```

Verify the install and check resolved bundle paths:

```bash
axiom --version
axiom path home
axiom path shadow-init
axiom path export-init
axiom path agent-jar
```

## Building from Source

Requires JDK 21+ and Rust 1.80+:

```bash
git clone https://github.com/aglose/axiom && cd axiom
gradle -p jvm test shadowJar :jvm:axiom-dsl:jar
cargo test --manifest-path crates/axiom-cli/Cargo.toml
cargo build --release --manifest-path crates/axiom-cli/Cargo.toml
```
