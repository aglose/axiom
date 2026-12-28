class Axiomatic < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "0.14.2"

  on_macos do
    url "https://github.com/aglose/axiomatic/releases/download/v0.14.2/axiom-v0.14.2-aarch64-apple-darwin.tar.gz"
    sha256 "632a42dee0d7d86ceb11ae244dd3e160906f976b5f43b2c23169c7b525c6119e"
  end

  on_linux do
    url "https://github.com/aglose/axiomatic/releases/download/v0.14.2/axiom-v0.14.2-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "7551d311fd6a9e988f7644cbfb3b6b345a6260e23d09b550c0556294f9d32741"
  end

  def install
    bin.install "bin/axiomatic"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "axiomatic 0.14.2", shell_output("#{bin}/axiomatic --version").strip
    assert_path_exists shell_output("#{bin}/axiomatic path shadow-init").strip
  end
end
