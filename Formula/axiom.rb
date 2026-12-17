class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.7.2"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.7.2/axiom-v0.7.2-aarch64-apple-darwin.tar.gz"
    sha256 "cffe83fae0f5d771edde9926319a115bb9f200e0066b25891a2020dce3d2c95e"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.7.2/axiom-v0.7.2-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "507ed45eb9bfef4303d185ffd5bb46dcc9ab5b0777fe98bfab35978b4366d556"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.7.2", shell_output("#{bin}/axiom --version")
  end
end
