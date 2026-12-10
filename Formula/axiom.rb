class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.3.2"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.3.2/axiom-v0.3.2-aarch64-apple-darwin.tar.gz"
    sha256 "35b8e32d7ce97472291c55bf71ec2efc3a5961114fb241edc935ae8b305ab22c"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.3.2/axiom-v0.3.2-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "421b2f3293fe2463e64271c7a6571745dfb7dfb632686cbbdc88cdbfaa98b36a"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.3.2", shell_output("#{bin}/axiom --version")
  end
end
