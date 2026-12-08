class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.1.0"

  # Populated automatically once the first `v0.1.0` GitHub release tarball is published by .github/workflows/release.yml:
  # on_macos do
  #   url "https://github.com/aglose/axiom/releases/download/v0.1.0/axiom-v0.1.0-aarch64-apple-darwin.tar.gz"
  #   sha256 "REPLACE_WITH_MACOS_SHA256"
  # end
  # on_linux do
  #   url "https://github.com/aglose/axiom/releases/download/v0.1.0/axiom-v0.1.0-x86_64-unknown-linux-gnu.tar.gz"
  #   sha256 "REPLACE_WITH_LINUX_SHA256"
  # end

  depends_on "openjdk@21"

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"] if File.directory?("gradle")
  end

  test do
    assert_match "axiom 0.1.0", shell_output("#{bin}/axiom --version")
  end
end
