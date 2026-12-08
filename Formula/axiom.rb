class Axiom < Formula
  desc "100% sound deterministic test selection and fast execution for Kotlin/Java/Android Gradle monorepos"
  homepage "https://github.com/aglose/axiom"
  license "Apache-2.0"
  version "0.1.0"

  # Update url & sha256 when publishing the first GitHub release.
  # url "https://github.com/aglose/axiom/archive/refs/tags/v0.1.0.tar.gz"
  # sha256 "REPLACE_WITH_RELEASE_SHA256"

  depends_on "rust" => :build
  depends_on "openjdk@21"

  def install
    system "cargo", "install", *std_cargo_args(path: "crates/axiom-cli")
    libexec.install Dir["build/dist/*"] if File.directory?("build/dist")
  end

  test do
    assert_match "axiom", shell_output("#{bin}/axiom --help")
  end
end
