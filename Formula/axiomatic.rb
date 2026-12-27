class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.14.0"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.14.0/axiom-v0.14.0-aarch64-apple-darwin.tar.gz"
    sha256 "96ec5b5c0fe963742b067e666582403320dca31f9a6d55ebaf2a54e5403184bc"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.14.0/axiom-v0.14.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "1ac0476bcab006bcd958534ba840d7f7f02ce8973c0f2d18b30034f0c530ea7a"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.14.0", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
