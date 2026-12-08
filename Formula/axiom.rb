class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.1.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.1.0/axiom-v0.1.0-aarch64-apple-darwin.tar.gz"
    sha256 "a38d7f341fba541c8f1390daab93380ca2f5cdbfd5c0e2b710450044f05f3ad4"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.1.0/axiom-v0.1.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "43a7d2cdaaef32cfe7bd4f27cd6de345ff175623ae2ec6dce1ebfd0c20faceca"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.1.0", shell_output("#{bin}/axiom --version")
  end
end
