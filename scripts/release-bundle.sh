#!/usr/bin/env bash
# Publish a tag from what CI built. release.yml runs it; nothing is compiled here.
#
#   scripts/release-bundle.sh find          print the ci.yml run on main that built and passed this commit, or
#                                           nothing: then release.yml runs ci.yml for the tag first
#   scripts/release-bundle.sh publish RUN   package that run's jars and binaries into the two tarballs, put them
#                                           on the GitHub release, and commit both formulas to main
#
# Env: TAG (vX.Y.Z), GITHUB_REPOSITORY, GH_TOKEN, RUNNER_TEMP; TAP_TOKEN also updates aglose/homebrew-tap.
set -euo pipefail

# Artifacts of ci.yml, and what they are built from.
ARTIFACTS=(jars axiom-aarch64-apple-darwin axiom-x86_64-unknown-linux-musl)
SOURCES=(crates jvm gradle build.gradle.kts settings.gradle.kts .github/workflows/ci.yml .github/actions/gradle)

# Only a push to main counts: a pull request's run can carry artifacts from a fork.
# The bot's formula commits get no run, so look past commits that leave the sources alone. Stop at the first
# commit that has a run: if that one did not pass, an older one must not stand in for it.
find_run() {
  local c run names a
  for c in $(git rev-list --first-parent -n 15 HEAD); do
    git diff --quiet "$c" HEAD -- "${SOURCES[@]}" || return 0
    run="$(gh api "repos/$GITHUB_REPOSITORY/actions/workflows/ci.yml/runs?head_sha=$c&event=push&branch=main&per_page=1" \
      --jq '.workflow_runs[0] // empty | "\(.id) \(.status) \(.conclusion)"')"
    [ -n "$run" ] || continue
    [ "${run#* }" = "completed success" ] || return 0
    names="$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/${run%% *}/artifacts?per_page=100" \
      --jq '.artifacts[] | select(.expired | not) | .name')"
    for a in "${ARTIFACTS[@]}"; do grep -qx "$a" <<<"$names" || return 0; done
    echo "${run%% *}"
    return 0
  done
}

# package TARGET BINARY_ARTIFACT: the bundle that an install unpacks
package() {
  local dist="$WORK/dist-$1" what script
  mkdir -p "$dist/bin" "$dist/libexec" "$dist/gradle"
  install -m 755 "$WORK/ci/$2/axiom" "$dist/bin/axiom"
  ln "$dist/bin/axiom" "$dist/bin/axiomatic"
  # upload-artifact keeps the paths below the jars' common directory (jvm/)
  find "$WORK/ci/jars" -name '*.jar' -exec cp {} "$dist/libexec/" \;
  # Every init script, axiom-build-status.init.gradle.kts included.
  cp gradle/*.init.gradle.kts "$dist/gradle/"
  for what in axiom-boot.jar axiom-agent-all.jar axiom-maven.jar axiom-dsl-*.jar; do
    compgen -G "$dist/libexec/$what" >/dev/null || { echo "::error::CI's jars lack $what"; exit 1; }
  done
  if [[ "$1" == *-linux-* ]]; then
    # The macOS binary cannot run here: ci.yml makes the init script check on both systems.
    [ "$("$dist/bin/axiom" --version)" = "axiom $VERSION" ] \
      || { echo "::error::$TAG was built as '$("$dist/bin/axiom" --version)'"; exit 1; }
    [ "$("$dist/bin/axiomatic" --version)" = "axiomatic $VERSION" ] || { echo "::error::Wrong axiomatic version"; exit 1; }
    for what in shadow-init export-init graph-init filter-init build-status-init maven-extension; do
      script="$(env -u AXIOM_HOME "$dist/bin/axiom" path "$what")"
      test -f "$script" || { echo "::error::axiom path $what -> $script does not exist"; exit 1; }
    done
  fi
  # The same bytes every time, so publishing a tag again cannot change a sha256 that the formula already has
  tar --sort=name --mtime="@$(git log -1 --format=%ct)" --owner=0 --group=0 --numeric-owner -cf - -C "$dist" . \
    | gzip -n9 >"$WORK/axiom-$TAG-$1.tar.gz"
}

version_of() { sed -n 's/^  version "\(.*\)"$/\1/p' "$1" 2>/dev/null | head -n1; }
# older_than FILE: this release is older than the formula in FILE (v0.3.5 after v0.4.0 must not move brew users back)
older_than() {
  local current; current="$(version_of "$1")"
  [ -n "$current" ] && [ "$(printf '%s\n%s\n' "$current" "$VERSION" | sort -V | tail -n1)" != "$VERSION" ]
}
as_bot() {
  git -C "$1" config user.name "github-actions[bot]"
  git -C "$1" config user.email "41898282+github-actions[bot]@users.noreply.github.com"
}

write_formula() {
  local name="$1" class="$2"
  local base="https://github.com/$GITHUB_REPOSITORY/releases/download/$TAG" mac_sha linux_sha
  mac_sha="$(sha256sum "$MAC" | cut -d' ' -f1)"
  linux_sha="$(sha256sum "$LINUX" | cut -d' ' -f1)"
  cat >"$WORK/$name.rb" <<RUBY
class $class < Formula
  desc "Select and run JVM tests for Kotlin, Java and Android Gradle builds"
  homepage "https://github.com/aglose/axiomatic"
  license "Apache-2.0"
  version "$VERSION"

  on_macos do
    url "$base/${MAC##*/}"
    sha256 "$mac_sha"
  end

  on_linux do
    url "$base/${LINUX##*/}"
    sha256 "$linux_sha"
  end

  def install
    bin.install "bin/$name"
    libexec.install Dir["libexec/*.jar"]
    pkgshare.install Dir["gradle/*.init.gradle.kts"]
  end

  test do
    assert_equal "$name $VERSION", shell_output("#{bin}/$name --version").strip
    assert_path_exists shell_output("#{bin}/$name path shadow-init").strip
  end
end
RUBY
  ruby -c "$WORK/$name.rb"
  cat "$WORK/$name.rb"
}

# Commit the formula to main, the way it used to be done by hand ("Update Formula/axiom.rb to vX.Y.Z"). If the
# push is refused (branch protection), attach the formula to the release instead, so it is not lost.
# Sets NEWER_ON_MAIN if main already has a newer one. (Not a return status: `if f` would turn off errexit in f.)
formula_to_main() {
  local main="$WORK/main"
  NEWER_ON_MAIN=false
  git worktree add -q --detach "$main"
  as_bot "$main"
  for _ in 1 2 3; do
    # main may have moved since the last try: start again from its head. Not --depth 1: that would cut the history
    # of the job's checkout too, which the release notes are made from.
    git -C "$main" fetch -q origin main
    git -C "$main" checkout -q --detach FETCH_HEAD
    if older_than "$main/Formula/axiom.rb"; then
      echo "::notice::Formula/axiom.rb is at $(version_of "$main/Formula/axiom.rb"), newer than $VERSION: leaving it (and the tap) alone"
      NEWER_ON_MAIN=true
      return 0
    fi
    mkdir -p "$main/Formula"
    cp "$WORK/axiom.rb" "$WORK/axiomatic.rb" "$main/Formula/"
    git -C "$main" add Formula/axiom.rb Formula/axiomatic.rb
    if git -C "$main" diff --cached --quiet; then
      echo "Formula/axiom.rb is already up to date for $TAG."
      return 0
    fi
    git -C "$main" commit -q -m "Update Formula/axiom.rb to $TAG"
    if git -C "$main" push -q origin HEAD:refs/heads/main; then return 0; fi
  done
  echo "::warning::Could not push Formula/axiom.rb to main (branch protection?). Both formulas are attached to release $TAG. Commit them by hand."
  gh release upload "$TAG" "$WORK/axiom.rb" "$WORK/axiomatic.rb" --clobber -R "$GITHUB_REPOSITORY"
}

formula_to_tap() {
  if [ -z "${TAP_TOKEN:-}" ]; then
    echo "HOMEBREW_TAP_TOKEN is not set; not updating aglose/homebrew-tap."
    return 0
  fi
  local tap="$WORK/homebrew-tap"
  git clone -q --depth 1 "${TAP_URL:-https://x-access-token:${TAP_TOKEN}@github.com/aglose/homebrew-tap.git}" "$tap"
  # The tap may be ahead of main (an earlier release that could not push to main): check it too
  if older_than "$tap/Formula/axiom.rb"; then
    echo "::notice::aglose/homebrew-tap is at $(version_of "$tap/Formula/axiom.rb"), newer than $VERSION: leaving it alone"
    return 0
  fi
  mkdir -p "$tap/Formula"
  cp "$WORK/axiom.rb" "$WORK/axiomatic.rb" "$tap/Formula/"
  as_bot "$tap"
  git -C "$tap" add Formula/axiom.rb Formula/axiomatic.rb
  if git -C "$tap" diff --cached --quiet; then
    echo "aglose/homebrew-tap already has the formula for $TAG."
    return 0
  fi
  git -C "$tap" commit -q -m "Update Formula/axiom.rb to $TAG"
  git -C "$tap" push -q origin HEAD
}

publish() {
  VERSION="${TAG#v}"
  WORK="$(mktemp -d "$RUNNER_TEMP/release.XXXXXX")"
  MAC="$WORK/axiom-$TAG-aarch64-apple-darwin.tar.gz"
  LINUX="$WORK/axiom-$TAG-x86_64-unknown-linux-gnu.tar.gz"
  local names=() a
  for a in "${ARTIFACTS[@]}"; do names+=(-n "$a"); done
  gh run download "$1" -R "$GITHUB_REPOSITORY" -D "$WORK/ci" "${names[@]}"
  package aarch64-apple-darwin axiom-aarch64-apple-darwin
  package x86_64-unknown-linux-gnu axiom-x86_64-unknown-linux-musl

  # No notes: scripts/release.sh writes them.
  gh release view "$TAG" -R "$GITHUB_REPOSITORY" >/dev/null 2>&1 \
    || gh release create "$TAG" -R "$GITHUB_REPOSITORY" --verify-tag --title "$TAG" --notes ""
  # A tarball that is out stays as it is, and the formula gets its sha256: CI's jars differ from build to build.
  local there f built
  there="$(gh release view "$TAG" -R "$GITHUB_REPOSITORY" --json assets --jq '.assets[] | select(.state=="uploaded") | .name')"
  for f in "$MAC" "$LINUX"; do
    if grep -qx "${f##*/}" <<<"$there"; then
      echo "${f##*/} is already on the release: keeping it"
      gh release download "$TAG" -R "$GITHUB_REPOSITORY" -p "${f##*/}" -D "$WORK" --clobber
      # package gives every file the time of its commit
      built="$(tar --utc --full-time -tvzf "$f" | awk 'NR==1 {print $4 " " $5}')"
      if [ "$(date -u -d "$built" +%s)" != "$(git log -1 --format=%ct)" ]; then
        echo "::error::${f##*/} on the release was built from another commit than $TAG: delete the release first"; exit 1
      fi
    else
      gh release upload "$TAG" "$f" --clobber -R "$GITHUB_REPOSITORY"
    fi
  done
  echo "Released $TAG from CI run $1"

  # Prerelease tags (v1.2.3-rc1) stop here: Homebrew should only see final releases.
  case "$TAG" in *-*) return 0 ;; esac
  write_formula axiom Axiom
  write_formula axiomatic Axiomatic
  formula_to_main
  [ "$NEWER_ON_MAIN" = true ] || formula_to_tap
}

case "${1:-}" in
  find) find_run ;;
  publish) publish "${2:?usage: release-bundle.sh publish RUN_ID}" ;;
  *) sed -n '2,/^set -euo/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
