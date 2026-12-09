class Axiom < Formula
  desc "100% sound deterministic test selection & fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.3.0"

  on_macos do
    url "https://github.com/aglose/axiom/releases/download/v0.3.0/axiom-v0.3.0-aarch64-apple-darwin.tar.gz"
    sha256 "7062f06d8fa343a825a22578b636c6403a8b122bfb08cf47733889eb7b104725"
  end

  on_linux do
    url "https://github.com/aglose/axiom/releases/download/v0.3.0/axiom-v0.3.0-x86_64-unknown-linux-gnu.tar.gz"
    sha256 "91d97d94883d3f20a37135eb75223fe181ff7d9e5dd1ce05d13010354f95942e"
  end

  def install
    bin.install "bin/axiom"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_match "axiom 0.3.0", shell_output("#{bin}/axiom --version")
  end
end
