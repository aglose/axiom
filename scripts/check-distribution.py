"""Keep promotion, package descriptions and measured claims tied to reviewed sources."""
import argparse
from pathlib import Path
import re
import subprocess

workflow = Path(".github/workflows/promote.yml")
action = Path("action.yml")
cargo = Path("crates/axiom-cli/Cargo.toml")
args = argparse.ArgumentParser()
args.add_argument("--pin", help="pre-bump action commit, set by release.sh")
args.add_argument("--release", action="store_true")
options = args.parse_args()


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def git(*cmd):
    return subprocess.check_output(["git", *cmd], text=True)


def one(content, pattern):
    matches = re.findall(pattern, content, re.M)
    require(len(matches) == 1, f"Expected exactly one match for {pattern}")
    return matches[0]


version = "v" + one(cargo.read_text(), r'^version = "([^"]+)"$')
data = workflow.read_text()
if options.pin:
    require(re.fullmatch("[0-9a-f]{40}", options.pin), "Expected full commit id")
    data = re.sub(r'(?<=uses: aglose/axiom@)\S+', options.pin, data)
    data = re.sub(r'(?<=version: )v\S+|(?<=EXPECTED: )v\S+', version, data)
    workflow.write_text(data)
pin = one(data, r"uses: aglose/axiom@(\S+)$")
require(re.fullmatch("[0-9a-f]{40}", pin), "Pin the nested promotion action by commit")
subprocess.run(["git", "merge-base", "--is-ancestor", pin, "HEAD"], check=True)
for actual in (one(data, r"^ +version: (\S+)$"), one(data, r"^ +EXPECTED: (\S+)$"),
               one(action.read_text(), r"^    default: '(v[0-9][^']+)'$")):
    require(actual == version, f"Expected {version} but found {actual}")
if options.release or options.pin:
    # The default changes at bump time. No other action changes may sneak past the pin.
    def remove_version(text):
        return re.sub(r"^    default: 'v[0-9][^']+'$", "", text, flags=re.M)

    for path in (action, Path("scripts/promote-action.sh"), Path("scripts/inventory.init.gradle.kts"),
                 Path("scripts/promotion-inventory.py"), Path("scripts/promotion-state.py"), Path("scripts/action-fallback.sh")):
        require(remove_version(git("show", f"{pin}:{path}")) == remove_version(path.read_text()),
                f"{path} changed after pinning promotion. Review and refresh the pin.")

description = one(cargo.read_text(), r'^description = "([^"]+)"$')
require(f"axiom {{VERSION}} — {description}" in Path("crates/axiom-cli/src/main.rs").read_text(),
        "CLI help banner differs from Cargo.toml")
for path in (Path("Formula/axiom.rb"), Path("scripts/release-bundle.sh"), action):
    require(description == one(path.read_text(), r"""^(?:  desc |description: )['"]([^'"]+)['"]$"""),
            f"Package description in {path} differs from Cargo.toml")
for path in [Path("README.md"), action, cargo, *Path("website/pages").glob("*.md")]:
    if path.name == "changelog.md":
        continue
    for number, line in enumerate(path.read_text().splitlines(), 1):
        require(not re.search(r"100\s*%\s*(?:sound|accurate)|never miss(?:es)? (?:a |any )?(?:failure|failing test)|zero false negatives guaranteed", line, re.I),
                f"{path}:{number}: qualify claims with measured scope")
        require("@VERSION@" not in line or (path.name != "benchmarks.md" and "stat-note" not in line),
                f"{path}:{number}: use the measured version")
