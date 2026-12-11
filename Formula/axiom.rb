class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.3.4"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.3.4/axiom-v0.3.4-aarch64-apple-darwin.tar.gz"
    sha256 "3d0d56e69a5b3bfa42de1a20bb18342961479ac96c283e82eb8ebfc0d2791ec1"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.3.4/axiom-v0.3.4-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "079568de94c7411a050abc34234a007e37420239c5bf6929a01bbeaec8c6cf34"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.3.4", shell_output("#{bin}/axiom --version")
  end
end
