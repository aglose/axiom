class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.9.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.9.0/axiom-v0.9.0-aarch64-apple-darwin.tar.gz"
    sha256 "e405e471c7064fc83effdfcae54d771ea1a75477b6ee732c28e1e34f5dbda2df"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.9.0/axiom-v0.9.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "dfd84837c890cbf89482cee1612e45a8f7eeac7dae6aaa3f313688e6e7c42637"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.9.0", shell_output("#{bin}/axiom --version")
  end
end
