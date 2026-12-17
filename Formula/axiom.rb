class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.7.3"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.7.3/axiom-v0.7.3-aarch64-apple-darwin.tar.gz"
    sha256 "c5a30d66dd3615d7145499b6facb475ebe71fda8c532c9e05c19f675a43f1057"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.7.3/axiom-v0.7.3-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "a14165726c238178a08685f0df9403dc5c83d24b7f932fde02dbf33cbed2e1fe"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.7.3", shell_output("#{bin}/axiom --version")
  end
end
