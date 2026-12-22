class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.11.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.11.0/axiom-v0.11.0-aarch64-apple-darwin.tar.gz"
    sha256 "fcf633e5a52ae19b58fede78488b3b5b09765df9e56c3f9ca9be974eb429e609"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.11.0/axiom-v0.11.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "e5db2352e35848cc12f425192e4daca6882cd07dcb7dd73d5800b23a5a959210"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.11.0", shell_output("#{bin}/axiom --version")
  end
end
