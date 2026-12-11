class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.3.5"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.3.5/axiom-v0.3.5-aarch64-apple-darwin.tar.gz"
    sha256 "2d425cf6b3422ee20f54a84cb66e7fb39a0d22bb4a26c80d9c88f87292e34de8"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.3.5/axiom-v0.3.5-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "33b365e6cc7e91e713adc1c887367e589d4ea8a07d1492734a722356ff427f11"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.3.5", shell_output("#{bin}/axiom --version")
  end
end
