class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.3.3"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.3.3/axiom-v0.3.3-aarch64-apple-darwin.tar.gz"
    sha256 "a98c8bcf18475818e9133704a04af6a4d41138e1a8ae946812fc03ded4a905b5"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.3.3/axiom-v0.3.3-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "3c9c30c596f7712fca46a0968dac9ff47e5897360e2023299e47824f07f94f4a"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.3.3", shell_output("#{bin}/axiom --version")
  end
end
