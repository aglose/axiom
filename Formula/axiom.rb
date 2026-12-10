class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.3.1"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.3.1/axiom-v0.3.1-aarch64-apple-darwin.tar.gz"
    sha256 "e6105b2f10e83826c399b62121357c04b318245d01df82f1d9cf5aa435c874bc"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.3.1/axiom-v0.3.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "04fcb916e901ccc18db11fec0e05609506331a99fda449091802de3bbb132dc2"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.3.1", shell_output("#{bin}/axiom --version")
  end
end
