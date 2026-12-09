class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.2.1"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.2.1/axiom-v0.2.1-aarch64-apple-darwin.tar.gz"
    sha256 "0a7e9077a7fa52d7276169a120c1932eb5f5970d2a19a27261d9d055f2a299cb"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.2.1/axiom-v0.2.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "413b9e20c868ee17b2d34852df876eceb8ceed49af4a7689fef7899dc9fed02c"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.2.1", shell_output("#{bin}/axiom --version")
  end
end
