class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.14.1"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.14.1/axiom-v0.14.1-aarch64-apple-darwin.tar.gz"
    sha256 "b6aeb1bd367e899f6f1b4496e16fffcc27c20c951fdd6d30883c9fb28898384b"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.14.1/axiom-v0.14.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "817627759d52eb3adbc07820dda77c117620f89b432d2e7b0a82cd870c694c68"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.14.1", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
