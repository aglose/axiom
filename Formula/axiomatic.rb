class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.18.0"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.18.0/axiom-v0.18.0-aarch64-apple-darwin.tar.gz"
    sha256 "9cf869830bfc8ece25b2e30529021c792cf7797d53cf66f7c46b883d3a5d31b6"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.18.0/axiom-v0.18.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "0f16f7cd8797826a4c43c95f56f19c86011e02906e51b37658f407749d53ac7b"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.18.0", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
