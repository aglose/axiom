"""Keep the versions, package descriptions and measured claims of one release together."""
from pathlib import Path
import re

workflow = Path(".github/workflows/promote.yml")
action = Path("action.yml")
cargo = Path("crates/axiom-cli/Cargo.toml")


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def one(path, pattern):
    matches = re.findall(pattern, path.read_text(), re.M)
    require(len(matches) == 1, f"{path}: expected exactly one match for {pattern}")
    return matches[0]


# The reusable workflow, the nested action and the CLI must read each other's baselines, so a tag names one
# release in all of them. A tag, not a commit: a commit cannot contain its own id, and squash merges drop others.
version = "v" + one(cargo, r'^version = "([^"]+)"$')
for path, pattern in ((workflow, r"uses: aglose/axiomatic@(\S+)$"), (workflow, r"^ +version: (\S+)$"),
                      (workflow, r"^ +EXPECTED: (\S+)$"), (action, r"^ +ACTION_RELEASE: (\S+)$")):
    actual = one(path, pattern)
    require(actual == version,
            f"{path} names {actual}, but Cargo.toml has {version}. Run scripts/release.sh bump to set every version.")

# GitHub redirects web links after a rename, but not uses: calls.
for path in (action, workflow, Path("README.md"), Path("website/pages/ci-and-merge-queue.md")):
    if path.is_file():
        require(not re.search(r"uses:\s+aglose/axiom[@/]", path.read_text()),
                f"{path}: use aglose/axiomatic for Actions and reusable workflows")

for pin in re.findall(r"uses: aglose/axiomatic(?:/\S+)?@(\S+)", Path("README.md").read_text()):
    require(pin == version, f"README.md pins {pin}, but Cargo.toml has {version}. The examples must use one release.")

description = one(cargo, r'^description = "([^"]+)"$')
require('env!("CARGO_PKG_DESCRIPTION")' in Path("crates/axiom-cli/src/main.rs").read_text(),
        "CLI help banner differs from Cargo.toml")
# The release workflow adds the second formula on the first stable Axiomatic release.
formulas = [Path("Formula/axiom.rb")]
if Path("Formula/axiomatic.rb").exists():
    formulas.append(Path("Formula/axiomatic.rb"))
for path in (*formulas, Path("scripts/release-bundle.sh"), action):
    require(description == one(path, r"""^(?:  desc |description: )['"]([^'"]+)['"]$"""),
            f"Package description in {path} differs from Cargo.toml")
for path in [Path("README.md"), action, cargo, *Path("website/pages").glob("*.md")]:
    if path.name == "changelog.md":
        continue
    for number, line in enumerate(path.read_text().splitlines(), 1):
        require(not re.search(r"100\s*%\s*(?:sound|accurate)|never miss(?:es)? (?:a |any )?(?:failure|failing test)|zero false negatives guaranteed", line, re.I),
                f"{path}:{number}: qualify claims with measured scope")
        require("@VERSION@" not in line or (path.name != "benchmarks.md" and "stat-note" not in line),
                f"{path}:{number}: use the measured version")
