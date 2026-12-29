class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.16.0"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.16.0/axiom-v0.16.0-aarch64-apple-darwin.tar.gz"
    sha256 "ba5606273fa88dbf5436aa59b4da8f61f849bab7b8dcb3a591fcfe49b5151186"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.16.0/axiom-v0.16.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "785367f9e8593e55b7e3825f0360fe391d20c4d6eb1e2fbaae021023d069feef"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.16.0", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
