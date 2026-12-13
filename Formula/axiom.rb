class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.4.3"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.4.3/axiom-v0.4.3-aarch64-apple-darwin.tar.gz"
    sha256 "3d6779dd868d9131f90a2d032340de1ae9faf8a24a44b7e78b36c21106c1e549"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.4.3/axiom-v0.4.3-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "cc8b63b41e87f2e8b418d33ad62b9d666fb35b4f8cbdebe47ea2b87998515a5a"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.4.3", shell_output("#{bin}/axiom --version")
  end
end
