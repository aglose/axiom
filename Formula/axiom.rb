class Axiom < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.12.1"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.12.1/axiom-v0.12.1-aarch64-apple-darwin.tar.gz"
    sha256 "68f6604da504081970fb7cbbcf1e5a4ad5a392bcbc107d051eb0a41254b35c57"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.12.1/axiom-v0.12.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "931b56f7e08a8a0d84dab9f3bd74ed36835e11f9ee857d91281127f8d5ab1d8e"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.12.1", shell_output("#{bin}/axiom --version")
  end
end
