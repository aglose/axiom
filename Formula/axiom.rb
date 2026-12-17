class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.7.1"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.7.1/axiom-v0.7.1-aarch64-apple-darwin.tar.gz"
    sha256 "87cd6f3a1e8393639425bc9ad4ad5e42e4ed5088ec9ade676f402e56c02759a3"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.7.1/axiom-v0.7.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "b03fdcb846b9eed80b383c70e755f6aa20c9eb23d1ac246746102e2a5b0aa42d"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.7.1", shell_output("#{bin}/axiom --version")
  end
end
