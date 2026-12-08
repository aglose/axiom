class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.1.1"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.1.1/axiom-v0.1.1-aarch64-apple-darwin.tar.gz"
    sha256 "4dd22b5bb345da1e23bdadd27a918e7c6f6ac310f93165239a046a0aba2129d9"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.1.1/axiom-v0.1.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "a5ef5dec28e36f53a12d79a959aa7290e731a3f5c07248ca5d23bfb985bd3d77"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.1.1", shell_output("#{bin}/axiom --version")
  end
end
