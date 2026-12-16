class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.6.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.6.0/axiom-v0.6.0-aarch64-apple-darwin.tar.gz"
    sha256 "ca758fc049ac7df9e9a7767047474bc5727ca0dcb7e4b40b0d886f11a6b98e12"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.6.0/axiom-v0.6.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "78012d4dacd2904684d57f1f2c7d20eedef0a1f8570b18f9bc29318c15579ff3"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.6.0", shell_output("#{bin}/axiom --version")
  end
end
