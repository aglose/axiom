class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.7.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.7.0/axiom-v0.7.0-aarch64-apple-darwin.tar.gz"
    sha256 "d67c45045ffb544a0424edb6a76f5e3ed6b854371c9b9e988de8ed094e86ec82"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.7.0/axiom-v0.7.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "aa3cd21b104c6280d4610de1e23b533d8e8918dd8ed24c82d3d07d5922918d83"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.7.0", shell_output("#{bin}/axiom --version")
  end
end
