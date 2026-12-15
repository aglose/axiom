class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.5.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.5.0/axiom-v0.5.0-aarch64-apple-darwin.tar.gz"
    sha256 "888ba8ff0f48c576004b943e86e7511739feaa20b1953af54f0ac2c322f4af84"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.5.0/axiom-v0.5.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "e3bd7bf8faa780fe370e33d84573c5ba7563367f4c885e216f60525fca3eeb16"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.5.0", shell_output("#{bin}/axiom --version")
  end
end
