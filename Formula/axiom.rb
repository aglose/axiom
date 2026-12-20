class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.10.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.10.0/axiom-v0.10.0-aarch64-apple-darwin.tar.gz"
    sha256 "c79f03b85f6b51f3d8c81ed025f3a277ecae864df52a73a2eb0339831dd41e11"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.10.0/axiom-v0.10.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "318e6ada9002db1035acda6348a49f5233582be44566514592e60c490a6b34e7"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.10.0", shell_output("#{bin}/axiom --version")
  end
end
