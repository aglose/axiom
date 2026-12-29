class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.17.0"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.17.0/axiom-v0.17.0-aarch64-apple-darwin.tar.gz"
    sha256 "5f50dd703989314643c2004527b475cc166500be8cde29d1e6cbac3f77f82240"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.17.0/axiom-v0.17.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "aa9b73845cac33ad459949fecd93fdcb14de45b8beac99884d9dd3956c5f859c"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.17.0", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
