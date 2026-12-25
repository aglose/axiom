class Axiom < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.12.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.12.0/axiom-v0.12.0-aarch64-apple-darwin.tar.gz"
    sha256 "09d01a63d3200a5f9f9b84f1eb73cbad4d2b09f3d12741472a767fdc2b1091de"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.12.0/axiom-v0.12.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "03d1ea26706d25fa603aa943879a14f32988fc086812f8323446466539b207ac"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.12.0", shell_output("#{bin}/axiom --version")
  end
end
