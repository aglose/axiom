class Axiom < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.13.0"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.13.0/axiom-v0.13.0-aarch64-apple-darwin.tar.gz"
    sha256 "0ba9881f348290b5ec2f9e6ee70e71c54ace36ace11ccb9b32b59d0f297671a7"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.13.0/axiom-v0.13.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "fdf78c01f9c664a602c43960f73cae66f0477c2b58a5d6b6d101a52acd398d10"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.13.0", shell_output("#{bin}/axiom --version")
  end
end
