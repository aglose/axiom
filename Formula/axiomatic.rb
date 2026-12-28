class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.15.0"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.15.0/axiom-v0.15.0-aarch64-apple-darwin.tar.gz"
    sha256 "b9ad2f6d68445b7fbeec453d7242f4992e5f24661740c31f3624449ff350fed8"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.15.0/axiom-v0.15.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "9cddd883464f3f4f8797d6a78dd7d62b3f5eef3efb92be1526383db2fd9657e0"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.15.0", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
