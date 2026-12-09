class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.2.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.2.0/axiom-v0.2.0-aarch64-apple-darwin.tar.gz"
    sha256 "3eb8a5e5ad6fe8c970df90ebe188fd7e8b39d2f82549c399c848eef13e746930"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.2.0/axiom-v0.2.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "bd95c742a799ab20583a60e534b2b6bc57118e33b076bb5f27bbed85eebd1604"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.2.0", shell_output("#{bin}/axiom --version")
  end
end
