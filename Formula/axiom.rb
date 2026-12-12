class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.4.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.4.0/axiom-v0.4.0-aarch64-apple-darwin.tar.gz"
    sha256 "b8835c4592bb4588b998d97856b8ccb7a22c4092a7dd6dce64f284260c57a510"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.4.0/axiom-v0.4.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "b1638db7bdfcf95a67eb37ecd3cd99e9590eec9242ccbdfd1799260674276726"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.4.0", shell_output("#{bin}/axiom --version")
  end
end
