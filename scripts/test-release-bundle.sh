#!/usr/bin/env bash
# Exercise scripts/release-bundle.sh and the tagging and notes of scripts/release.sh against real git remotes and a
# stub gh. release.yml runs only after a merge, so this is where its publishing is tested. Offline, a few seconds.
set -euo pipefail
script="$PWD/scripts/release-bundle.sh"
release="$PWD/scripts/release.sh"
source_root=$PWD
tmp=$(mktemp -d)
trap '[[ $? == 0 || ! -s "$tmp/out" ]] || { echo "--- output of the last command:"; cat "$tmp/out"; }; rm -rf "$tmp"' EXIT
export RUNNER_TEMP="$tmp/runner" GITHUB_REPOSITORY=aglose/axiomatic GH_TOKEN=stub STUB="$tmp/stub" GH_LOG="$tmp/gh.log"
export TMPDIR="$tmp" GIT_CONFIG_GLOBAL="$tmp/gitconfig" GIT_CONFIG_NOSYSTEM=1
mkdir -p "$RUNNER_TEMP" "$STUB" "$tmp/bin"
git config --global user.email ci@example.com
git config --global user.name CI
git config --global init.defaultBranch main

# gh: runs/<sha> holds "id status conclusion", artifacts/<id> the names, ci/<id> the files.
cat > "$tmp/bin/gh" <<'GH'
#!/usr/bin/env bash
set -euo pipefail
echo "$*" >> "$GH_LOG"
case "$1 ${2:-}" in
  "api "*)
    [[ -z "${GH_FAILS:-}" ]] || exit 1
    case "$2" in
      */ci.yml/runs*"event=push&branch=main"*) sha=${2#*head_sha=}; cat "$STUB/runs/${sha%%&*}" 2>/dev/null || true ;;
      */check-runs*)
        if [[ -e "$STUB/checks.json" ]]; then while [[ "$1" != --jq ]]; do shift; done; jq -r "$2" "$STUB/checks.json"; exit; fi
        cat "$STUB/checks"; exit "$(cat "$STUB/checks-rc")" ;;
      */pulls/5) if [[ "$*" == *diff* ]]; then echo "+${ADDED:-text}"; else cat "$STUB/pull"; fi ;;
      -X) cat "$STUB/merged" ;;
      */releases/tags/*) cat "$STUB/notes" ;;
      */artifacts*) id=${2%/artifacts*}; cat "$STUB/artifacts/${id##*/}" ;;
      *) echo "stub gh: $*" >&2; exit 1 ;;
    esac ;;
  "run download") while [[ "$1" != -D ]]; do shift; done; mkdir -p "$2"; cp -R "$STUB/ci/." "$2/" ;;
  "release view") [[ -e "$STUB/release" ]]; [[ "$*" != *assets* ]] || ls "$STUB/assets" ;;
  "release download") while [[ "$1" != -p ]]; do shift; done; cp "$STUB/assets/$2" "$4/" ;;
  "release create") touch "$STUB/release" ;;
  "release edit") while [[ "$1" != --notes-file ]]; do shift; done; cp "$2" "$STUB/notes" ;;
  "release upload") shift 3; for f; do case "$f" in /*) cp "$f" "$STUB/assets/" ;; esac; done ;;
  *) echo "stub gh: $*" >&2; exit 1 ;;
esac
GH
chmod +x "$tmp/bin/gh"
export PATH="$tmp/bin:$PATH"
# Releases are packaged on Ubuntu, with GNU tar and sha256sum. A Mac has the first as gtar and shasum for the second.
if [[ "$(tar --version)" != *GNU* ]]; then
  command -v gtar >/dev/null || { echo "This test needs GNU tar: brew install gnu-tar"; exit 1; }
  ln -s "$(command -v gtar)" "$tmp/bin/tar"
fi
if ! command -v sha256sum >/dev/null; then
  printf '#!/bin/sh\nexec shasum -a 256 "$@"\n' > "$tmp/bin/sha256sum"; chmod +x "$tmp/bin/sha256sum"
fi

# reset FORMULA_VERSION: a repository whose main CI built as 9.9.9 (run 7), its origin and its tap
reset() {
  rm -rf "$STUB" "$tmp"/{repo,origin.git,tap.git,seed}
  mkdir -p "$STUB"/{runs,artifacts,assets,ci/jars/axiom-{boot,agent,dsl,maven}/build/libs} "$tmp/seed/Formula"
  touch "$STUB"/ci/jars/{axiom-boot/build/libs/axiom-boot,axiom-agent/build/libs/axiom-agent-all,axiom-dsl/build/libs/axiom-dsl-0.1,axiom-maven/build/libs/axiom-maven}.jar
  for a in axiom-aarch64-apple-darwin axiom-x86_64-unknown-linux-musl; do
    mkdir "$STUB/ci/$a"
    cat > "$STUB/ci/$a/axiom" <<'AXIOM'
#!/usr/bin/env bash
if [[ "$1" == --version ]]; then echo "${0##*/} 9.9.9"
elif [[ "$2" == maven-extension ]]; then echo "$(dirname "$0")/../libexec/axiom-maven.jar"
else echo "$(dirname "$0")/../gradle/axiom-${2%-init}.init.gradle.kts"; fi
AXIOM
    echo "# $a" >> "$STUB/ci/$a/axiom" # so that a swap shows
  done
  printf '  version "%s"\n' "$1" > "$tmp/seed/Formula/axiom.rb"
  git init -q --bare "$tmp/tap.git"
  (cd "$tmp/seed" && git init -q && git add . && git commit -qm tap && git push -q "$tmp/tap.git" HEAD:main)
  git init -q --bare "$tmp/origin.git"
  git clone -q "file://$tmp/origin.git" "$tmp/repo" 2>/dev/null
  cd "$tmp/repo"
  mkdir -p crates gradle Formula docs
  touch crates/main.rs docs/guide.md
  for i in shadow export graph filter build-status; do touch "gradle/axiom-$i.init.gradle.kts"; done
  cp "$tmp/seed/Formula/axiom.rb" Formula/
  git add . && git commit -qm source && git push -q origin HEAD:main
  passed 7
  : > "$GH_LOG"
}
passed() {
  echo "$1 completed success" > "$STUB/runs/$(git rev-parse HEAD)"
  printf '%s\n' jars axiom-aarch64-apple-darwin axiom-x86_64-unknown-linux-musl > "$STUB/artifacts/$1"
}
commit() { echo "$RANDOM" >> "$1"; git add "$1"; git commit -qm "$1"; }
publish() { TAG="$1" TAP_TOKEN="${TAP_TOKEN-stub}" TAP_URL="file://$tmp/tap.git" "$script" publish 7 > "$tmp/out" 2>&1; }
formula() { git -C "$tmp/$1.git" show main:Formula/axiom.rb | sed -n 's/^  version "\(.*\)"$/\1/p'; }
is() { [[ "$2" == "$3" ]] || { echo "FAIL $1: got '$2', want '$3'"; exit 1; }; echo "ok   $1"; }
fails() { local what="$1"; shift; if "$@" > "$tmp/out" 2>&1; then echo "FAIL $what: it succeeded"; exit 1; fi; echo "ok   $what"; }

reset 9.9.8
is "the run of the tagged commit" "$("$script" find)" 7
commit Formula/axiom.rb; commit docs/guide.md
is "commits without a run that leave the sources alone" "$("$script" find)" 7
commit crates/main.rs
is "sources that no run has built" "$("$script" find)" ""
passed 8
is "a newer run wins" "$("$script" find)" 8
commit docs/guide.md
echo "9 completed failure" > "$STUB/runs/$(git rev-parse HEAD)"
is "a failed run is not replaced by an older one" "$("$script" find)" ""
echo "9 in_progress null" > "$STUB/runs/$(git rev-parse HEAD)"
is "a run that is still going" "$("$script" find)" ""
passed 9
echo jars > "$STUB/artifacts/9"
is "a run whose binaries are gone" "$("$script" find)" ""
export GH_FAILS=1; fails "an API error is not 'no run'" "$script" find; unset GH_FAILS

reset 9.9.8
publish v9.9.9
is "both tarballs" "$(cd "$STUB/assets" && echo *)" "axiom-v9.9.9-aarch64-apple-darwin.tar.gz axiom-v9.9.9-x86_64-unknown-linux-gnu.tar.gz"
for t in "$STUB"/assets/*.tar.gz; do
  is "contents of ${t##*/}" "$(tar -tzf "$t" | grep -v '/$' | sort | tr '\n' ' ')" "./bin/axiom ./bin/axiomatic ./gradle/axiom-build-status.init.gradle.kts ./gradle/axiom-export.init.gradle.kts ./gradle/axiom-filter.init.gradle.kts ./gradle/axiom-graph.init.gradle.kts ./gradle/axiom-shadow.init.gradle.kts ./libexec/axiom-agent-all.jar ./libexec/axiom-boot.jar ./libexec/axiom-dsl-0.1.jar ./libexec/axiom-maven.jar "
  is "the binary is executable" "$(tar -tvzf "$t" ./bin/axiom | cut -c1-10)" "-rwxr-xr-x"
  is "its sha256 follows its url in the formula" "$(git -C "$tmp/origin.git" show main:Formula/axiom.rb | grep -A1 "download/v9.9.9/${t##*/}\"" | tail -1)" \
    "    sha256 \"$(sha256sum "$t" | cut -d' ' -f1)\""
done
is "macOS gets the macOS binary" "$(tar -xzOf "$STUB/assets/axiom-v9.9.9-aarch64-apple-darwin.tar.gz" ./bin/axiom | tail -1)" "# axiom-aarch64-apple-darwin"
is "Linux gets the Linux binary" "$(tar -xzOf "$STUB/assets/axiom-v9.9.9-x86_64-unknown-linux-gnu.tar.gz" ./bin/axiom | tail -1)" "# axiom-x86_64-unknown-linux-musl"
is "main has the formula" "$(formula origin)" 9.9.9
is "one commit on main" "$(git -C "$tmp/origin.git" log --format='%s|%an' main | head -1)" "Update Formula/axiom.rb to v9.9.9|github-actions[bot]"
is "the tap has the formula" "$(formula tap)" 9.9.9
for repo in origin tap; do
  formula_text=$(git -C "$tmp/$repo.git" show main:Formula/axiomatic.rb)
  is "$repo has Axiomatic" "$(head -1 <<<"$formula_text")" "class Axiomatic < Formula"
  is "$repo installs only axiomatic" "$(grep 'bin.install' <<<"$formula_text")" '    bin.install "bin/axiomatic"'
  is "$repo tests the new command" "$(grep -c 'axiomatic 9.9.9' <<<"$formula_text")" 1
done
sha256sum "$STUB"/assets/*.tar.gz > "$tmp/first"
sleep 1.1 # a tarball that records the time would differ now
publish v9.9.9
is "publishing again makes the same tarballs" "$(sha256sum "$STUB"/assets/*.tar.gz)" "$(cat "$tmp/first")"
echo "# another build" | tee -a "$STUB"/ci/axiom-*/axiom > /dev/null
publish v9.9.9
is "a later CI build does not replace them" "$(sha256sum "$STUB"/assets/*.tar.gz)" "$(cat "$tmp/first")"
is "publishing again adds no commit" "$(git -C "$tmp/origin.git" rev-list --count main)" 2
sleep 1.1; commit moved.txt
fails "tarballs of another commit" publish v9.9.9
is "stay as they are too" "$(sha256sum "$STUB"/assets/*.tar.gz)" "$(cat "$tmp/first")"

reset 10.0.0
publish v9.9.9
is "an older line leaves main alone" "$(formula origin)" 10.0.0
is "and the tap" "$(formula tap)" 10.0.0

reset 9.9.8
TAP_TOKEN='' publish v9.9.9
is "without a token the tap is left alone" "$(formula tap)" 9.9.8
is "and the log says so" "$(grep -c 'HOMEBREW_TAP_TOKEN is not set' "$tmp/out")" 1

reset 9.9.8
printf '#!/bin/sh\n[ -e %s/moved ] || { touch %s/moved; exit 1; }\n' "$STUB" "$STUB" > "$tmp/origin.git/hooks/pre-receive"
chmod +x "$tmp/origin.git/hooks/pre-receive"
publish v9.9.9
is "a refused push is tried again" "$(formula origin)" 9.9.9

reset 9.9.8
printf '#!/bin/sh\nexit 1\n' > "$tmp/origin.git/hooks/pre-receive"; chmod +x "$tmp/origin.git/hooks/pre-receive"
publish v9.9.9
is "a protected main gets the formula as an asset" "$(ls "$STUB/assets/axiom.rb")" "$STUB/assets/axiom.rb"
is "and the new formula" "$(ls "$STUB/assets/axiomatic.rb")" "$STUB/assets/axiomatic.rb"
is "with the warning that release.sh looks for" "$(grep -c '::warning::Could not push Formula' "$tmp/out")" 1

reset 9.9.8
rm -rf "$tmp/origin.git"
fails "an unreachable origin" publish v9.9.9

reset 9.9.8
fails "a tag that is not the version in the binary" publish v9.9.7
is "publishes nothing" "$(ls "$STUB/assets")" ""
rm "$STUB/ci/jars/axiom-boot/build/libs/axiom-boot.jar"
fails "a missing jar" publish v9.9.9
is "publishes nothing either" "$(ls "$STUB/assets")" ""

reset 9.9.8
sed -i.bak 's/9.9.9/9.9.9-rc1/' "$STUB"/ci/axiom-*/axiom
publish v9.9.9-rc1
is "a prerelease has tarballs" "$(ls "$STUB/assets" | wc -l | tr -d ' ')" 2
is "but no formula" "$(formula origin)" 9.9.8
# version X.Y.Z [TEXT]: main at that version, with that text in its changelog section
version() {
  mkdir -p crates/axiom-cli/src scripts website/pages .github/workflows
  if [[ ! -f action.yml ]]; then
    cp "$source_root"/scripts/{check-distribution.py,release-bundle.sh} scripts/
  fi
  sed -E "s/(uses: aglose\/axiomatic[^@ ]*@)v.*$/\\1v$1/" "$source_root/README.md" > README.md
  echo "version = \"$1\"" > crates/axiom-cli/Cargo.toml
  grep '^description =' "$source_root/crates/axiom-cli/Cargo.toml" >> crates/axiom-cli/Cargo.toml
  grep -q '  desc ' Formula/axiom.rb || grep '  desc ' "$source_root/Formula/axiom.rb" >> Formula/axiom.rb
  sed -E "s/^( +ACTION_RELEASE: )v.*$/\\1v$1/" "$source_root/action.yml" > action.yml
  sed -E "s/(aglose\/axiomatic@|^ +version: |^ +EXPECTED: )v[0-9].*$/\\1v$1/" "$source_root/.github/workflows/promote.yml" > .github/workflows/promote.yml
  echo "const VERSION: &str = \"$1\";" > crates/axiom-cli/src/main.rs
  grep 'CARGO_PKG_DESCRIPTION' "$source_root/crates/axiom-cli/src/main.rs" >> crates/axiom-cli/src/main.rs
  echo "VERSION = \"$1\"" > scripts/docs-site.py
  printf '\n# Changelog\n\n## v%s\n\n%s\n\n---\n\n## v1.0.0\n\nOld.\n' "$1" "${2:-See [it](guide.md#new) and [that](how-it-works.md).}" > website/pages/changelog.md
  git add . && git commit -qm "Release $1" && git push -q origin HEAD:main
}
autotag() { "$release" autotag 2> "$tmp/out"; }
tagged() { git ls-remote "file://$tmp/origin.git" "refs/tags/$1^{}" | cut -f1; }

reset 9.9.8
version 9.9.8; git tag -a v9.9.8 -m old; git push -q origin v9.9.8
commit docs/guide.md; git push -q origin HEAD:main
is "no new version, no tag" "$(autotag)" ""
python3 scripts/check-distribution.py
sed 's|uses: aglose/axiomatic@|uses: aglose/axiom@|' action.yml > old-action
mv old-action action.yml
fails "an action still calling the previous repository" python3 scripts/check-distribution.py
git show HEAD:action.yml > action.yml
for old in 'uses: aglose\/axiomatic@' ' version: ' 'EXPECTED: '; do
  sed "s/\($old\)v9.9.8$/\1v9.9.7/" .github/workflows/promote.yml > half && mv half .github/workflows/promote.yml
  fails "a promotion with another release in '$old'" python3 scripts/check-distribution.py
  git checkout -q .github/workflows/promote.yml
done
sed 's/promote.yml@v9.9.8$/promote.yml@v9.9.7/' README.md > half && mv half README.md
fails "a README example with another release" python3 scripts/check-distribution.py
git checkout -q README.md
echo 'Measured on v@VERSION@' > website/pages/benchmarks.md
fails "moving benchmark label" python3 scripts/check-distribution.py
echo '100% sound' > website/pages/benchmarks.md
fails "unsupported guarantee" python3 scripts/check-distribution.py
rm website/pages/benchmarks.md
echo '  desc "other"' >> Formula/axiom.rb
fails "mismatched package description" python3 scripts/check-distribution.py
git show HEAD:Formula/axiom.rb > Formula/axiom.rb
version 9.9.9
is "a merged bump is tagged" "$(autotag)" v9.9.9
is "on that commit, as an annotated tag" "$(tagged v9.9.9)" "$(git rev-parse HEAD)"
is "by the bot" "$(git for-each-ref --format='%(taggername)|%(contents:subject)' refs/tags/v9.9.9)" "github-actions[bot]|Release v9.9.9"
is "the same commit again goes on with its release" "$(autotag)" v9.9.9
commit docs/guide.md; git push -q origin HEAD:main
is "the next commit does not" "$(autotag)" ""

: > "$STUB/notes"
"$release" fill-notes v9.9.9 > "$tmp/out" 2>&1
is "notes link to the site" "$(head -1 "$STUB/notes")" "See [it](https://axiom-ci.web.app/guide/#new) and [that](https://axiom-ci.web.app/how-it-works/)."
echo mine > "$STUB/notes"
"$release" fill-notes v9.9.9 > "$tmp/out" 2>&1
is "notes that are there stay" "$(cat "$STUB/notes")" mine

# As in release.yml: publishing first, then the notes, in one clone
reset 9.9.8
version 9.9.8; git tag -a v9.9.8 -m old; git push -q origin v9.9.8
for n in 1 2 3; do commit docs/guide.md; done
version 9.9.9; passed 7; autotag > /dev/null
publish v9.9.9; : > "$STUB/notes"
"$release" fill-notes v9.9.9 > "$tmp/out" 2>&1
is "notes after publishing list every commit since the last release" "$(grep -c '^- ' "$STUB/notes")" 4

# merge: only checks that are known to have passed count
pull() { # what the check runs answer, and with which exit status
  printf '%s\n' "$1" > "$STUB/checks"; echo "$2" > "$STUB/checks-rc"; : > "$GH_LOG"
  RELEASE_WAIT_SECS=1 "$release" merge 5 > "$tmp/out" 2>&1
}
echo '{"merged":false,"state":"open","draft":false,"head":{"sha":"abc"},"title":"t","base":{"ref":"main"}}' > "$STUB/pull"
merges() { grep -c 'pulls/5/merge' "$GH_LOG" || true; }
git rev-parse HEAD > "$STUB/merged"
fails "an API error is not a passed check" pull '{"message":"Server Error","status":"502"}' 1
is "and merges nothing" "$(merges)" 0
fails "nor is an answer that is no check" pull '{"message":"Server Error"}' 0
fails "a failed check" pull $'pass\ta\nfail\tb' 0
fails "a pending check" pull $'pass\ta\npending\tb' 0
is "none of them merges" "$(merges)" 0
runs() { printf '{"check_runs":[{"id":1,"name":"a","status":"completed","conclusion":"%s"},{"id":2,"name":"a","status":"completed","conclusion":"%s"}]}' "$@" > "$STUB/checks.json"; }
runs success failure
fails "a check whose newest run failed" pull '' 0
runs cancelled success
pull '' 0
is "a cancelled run that was replaced does not count" "$(merges)" 1
rm "$STUB/checks.json"
pull $'pass\ta\npass\tb' 0
is "passed checks merge" "$(merges)" 1
# In two parts: this file goes through the same scan
ADDED='someone@''mail.test' fails "a personal email in the diff" pull $'pass\ta' 0
is "stops the merge" "$(merges)" 0
ADDED=docs@project.iam.gserviceaccount.com pull $'pass\ta' 0
is "a service account is not a person" "$(merges)" 1

git tag -d v9.9.9 > /dev/null; git push -q origin :refs/tags/v9.9.9
git pull -q --rebase origin main # the formula commit
version 9.9.10 "- TODO: one bullet"
fails "an unfinished changelog" autotag
version 9.9.10; echo 'VERSION = "9.9.9"' > scripts/docs-site.py; git commit -qam half; git push -q origin HEAD:main
fails "a half-done bump" autotag
version 9.9.7
fails "a version older than the last tag" autotag
git checkout -q -b side; version 9.9.11; git push -q --force origin HEAD~1:main
fails "a commit that is not on main" autotag
is "none of these left a tag" "$(git ls-remote --tags "file://$tmp/origin.git" | grep -c '\^{}')" 1
mv "$tmp/origin.git" "$tmp/gone.git"
fails "an unreachable origin is not 'no tag yet'" autotag

# Two ways to release: the bump in a pull request of its own after the feature, and the bump on the feature's
# branch. main only takes squash merges, so no commit of a branch is an ancestor of the tag.
for how in separate together; do
  reset 9.9.8
  version 9.9.8; git tag -a v9.9.8 -m old; git push -q origin v9.9.8
  squash() { git checkout -q -B main origin/main; git merge -q --squash work > /dev/null; git commit -qm "$1"; git push -q origin main; }
  git checkout -q -b work; commit crates/main.rs; echo '# new action code' >> action.yml; git commit -qam feature
  if [[ "$how" == separate ]]; then
    squash "The feature"
    is "$how: merging the feature releases nothing" "$(autotag)" ""
    is "$how: promotion on main stays with the last release" "$(grep -c 'aglose/axiomatic@v9.9.8$' .github/workflows/promote.yml)" 1
    git checkout -q -B work main
  fi
  "$release" bump minor > "$tmp/out"
  sed -e 's/TODO headline/Prices/' -e 's/^- TODO: one bullet.*/- **Faster.**/' website/pages/changelog.md > log && mv log website/pages/changelog.md
  git commit -qam "Release v9.10.0"
  squash "v9.10.0"
  is "$how: merging the bump tags it" "$(autotag)" v9.10.0
  is "$how: promotion at the tag uses that release" "$(git show v9.10.0:.github/workflows/promote.yml | grep -c 'v9\.10\.0$')" 3
  is "$how: so does its action" "$(git show v9.10.0:action.yml | grep -c 'ACTION_RELEASE: v9\.10\.0$')" 1
done
echo "release bundle: all checks passed"
