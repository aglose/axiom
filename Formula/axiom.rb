class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.4.1"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.4.1/axiom-v0.4.1-aarch64-apple-darwin.tar.gz"
    sha256 "44a1583db1d6655fe947cbc5b0e45ce545e643a88a1ab71212ab0a8ffb9b9da3"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.4.1/axiom-v0.4.1-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "4ef3d0c9cabbec9270bd417b7c1c24d02d34c57869c734113a522b893d74a987"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.4.1", shell_output("#{bin}/axiom --version")
  end
end
