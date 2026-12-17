class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.8.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.8.0/axiom-v0.8.0-aarch64-apple-darwin.tar.gz"
    sha256 "5428d5da0c1266d66c184f5b5fbcd1375059b4db8f843aadae4d867771a4491f"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.8.0/axiom-v0.8.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "71a79b1581511ed6da0d1c45a0011103c9b7573bd95002ba14405bff7698da57"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.8.0", shell_output("#{bin}/axiom --version")
  end
end
