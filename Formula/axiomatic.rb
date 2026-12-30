class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.18.1"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.18.1/axiom-v0.18.1-aarch64-apple-darwin.tar.gz"
    sha256 "036c6cd5c176bc5cdb5c0c9c44ea1bf959a7c95a217ee3efe744b231c78cc968"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.18.1/axiom-v0.18.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "94c5b968758e3ac0c656cd688f6bf64bc3157e7821ca33a1221972554cf88bcb"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.18.1", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
