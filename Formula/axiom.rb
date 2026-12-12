class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.4.2"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.4.2/axiom-v0.4.2-aarch64-apple-darwin.tar.gz"
    sha256 "1cd05d224eb50fb8c912189f466f697ec73de3988ae4ac8ab25dce8e6c74f4c6"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.4.2/axiom-v0.4.2-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "d4a799dabc0538c48e11e0907328260f5ca468c0cecb026c9496af1efadbb91e"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.4.2", shell_output("#{bin}/axiom --version")
  end
end
