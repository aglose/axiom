class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.18.2"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.18.2/axiom-v0.18.2-aarch64-apple-darwin.tar.gz"
    sha256 "82e72cf8de9315158d085b93782ecfb27831dcf07a9747d734443bfde0dea441"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.18.2/axiom-v0.18.2-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "59dc24497b636d68a3224c79afc26376602b07ba8c222d370bb1202dce6e3fe9"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.18.2", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
