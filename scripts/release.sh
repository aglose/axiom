#!/usr/bin/env bash
# Release plumbing for Axiom. Each command prints a short summary and keeps long tool output in a log
# (the path is printed on failure with its last lines), so the caller reads little. Re-runnable: every
# step checks what is already done and skips it.
#
#   scripts/release.sh survey                  last tag, versions, what is on main since, PRs, CI, tap, secrets
#   scripts/release.sh bump X.Y.Z|patch|minor  set the version in this checkout: Cargo.toml, main.rs,
#                                              docs-site.py, README/action.yml "latest" refs, and a
#                                              changelog stub (## vX.Y.Z with TODO lines to fill in)
#   scripts/release.sh check [--no-test]       what CI does and what release.yml ships, here: versions agree,
#                                              changelog filled in, Gradle tests + shadow JAR + relocation,
#                                              cargo test + release build, the promotion test, and a host
#                                              tarball packaged and checked
#   scripts/release.sh merge N                 wait for PR N's checks, squash-merge it with the noreply email
#   scripts/release.sh tag X.Y.Z               check origin/main carries X.Y.Z and passed CI, push the annotated
#                                              tag vX.Y.Z ("Release vX.Y.Z"), then wait for release.yml
#   scripts/release.sh wait X.Y.Z              watch release.yml for the tag (exits 75 after ~9 min if running)
#   scripts/release.sh verify X.Y.Z            both tarballs on the release, their contents, sha256, the
#                                              host binary's --version, and Formula/axiom.rb on main
#   scripts/release.sh tap X.Y.Z [--install]   put the formula in aglose/homebrew-tap (noreply author, "axiom
#                                              X.Y.Z"), then brew fetch it (--install: upgrade + brew test)
#   scripts/release.sh notes X.Y.Z             release notes: the changelog section + merged PRs + install
#   scripts/release.sh publish X.Y.Z FILE      set the GitHub release notes from FILE (privacy-scanned)
#   scripts/release.sh docs X.Y.Z              deploy the docs site from the tag, check the live changelog
#   scripts/release.sh ship X.Y.Z [--install]  tag, wait, verify, tap, notes (if empty), docs: the whole
#                                              post-merge release; re-run it after an exit 75 to resume
#
# Exit status: 0 done, 1 failed (the reason is printed), 75 still running: run the same command again.
# Env: RELEASE_WAIT_SECS (default 540) bounds every wait so a 10-minute tool timeout is never hit.
set -euo pipefail

REPO="aglose/axiom"
TAP_REPO="aglose/homebrew-tap"
TAP_FORMULA="Formula/axiom.rb"
NOREPLY="7216340+aglose@users.noreply.github.com"
DOCS_URL="https://axiom-ci.web.app"
WAIT_SECS="${RELEASE_WAIT_SECS:-540}"
# One deadline for the whole invocation, so ship (several waits in a row) still returns before a 10-min timeout.
DEADLINE=$((SECONDS + WAIT_SECS))
# Seconds between two looks at GitHub while waiting for a run that takes about a minute.
POLL_SECS=5
# Paths that may change on main after a CI-passing commit without needing a new CI run before tagging.
DOCS_ONLY_RE='^(Formula/|website/|docs/|\.claude/|README\.md$|LICENSE$|[^/]*\.md$)'

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"
CACHE="${TMPDIR:-/tmp}/axiom-release"
mkdir -p "$CACHE"

say()  { printf '%s\n' "$*"; }
ok()   { printf '  ok    %s\n' "$*"; }
warn() { printf '  WARN  %s\n' "$*"; }
die()  { printf 'release: %s\n' "$*" >&2; exit 1; }
still_running() { printf 'release: %s\nrelease: still running: run the same command again\n' "$*"; exit 75; }

# run LABEL CMD...: run quietly into a log; on failure print the log tail and stop.
run() {
  local label="$1"; shift
  local log="$CACHE/$(printf '%s' "$label" | tr -c 'A-Za-z0-9' '-').log"
  local t0=$SECONDS
  if "$@" >"$log" 2>&1; then
    ok "$label ($((SECONDS - t0))s)"
  else
    printf '  FAIL  %s (%ss), log %s:\n' "$label" "$((SECONDS - t0))" "$log"
    tail -n 40 "$log" | sed 's/^/        /'
    exit 1
  fi
}

semver_re='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'
need_version() {
  [ -n "${1:-}" ] || die "missing version (X.Y.Z)"
  local v="${1#v}"
  [[ "$v" =~ $semver_re ]] || die "not a version: $1"
  printf '%s' "$v"
}
# newest X.Y.Z of the two
vmax() {
  local a="${1%%-*}" b="${2%%-*}"
  if [ "$a" != "$b" ]; then
    if [ "$(printf '%s\n%s\n' "$a" "$b" | sort -V | tail -n1)" = "$a" ]; then printf '%s' "$1"; else printf '%s' "$2"; fi
  elif [ "$1" = "$a" ]; then printf '%s' "$1"      # X.Y.Z beats X.Y.Z-rc
  elif [ "$2" = "$b" ]; then printf '%s' "$2"
  else printf '%s\n%s\n' "$1" "$2" | sort -V | tail -n1; fi
}
sha256() { shasum -a 256 "$1" | cut -d' ' -f1; }

# Never --prune: that would delete a local tag not pushed yet.
fetch() { git fetch -q origin '+refs/heads/main:refs/remotes/origin/main' --tags; }
last_tag() { git tag --list 'v*' | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -n1; }
# previous final tag strictly before vX
prev_tag() {
  git tag --list 'v*' | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | grep -vx "v$1" |
    while read -r t; do if [ "$(vmax "${t#v}" "$1")" = "$1" ]; then echo "$t"; fi; done | sort -V | tail -n1
}

# Version fields from a tree: REV is a commit ("" for the working tree).
file_at() { if [ -z "$1" ]; then cat "$2" 2>/dev/null || true; else git show "$1:$2" 2>/dev/null || true; fi; }
cargo_version()   { file_at "$1" crates/axiom-cli/Cargo.toml | sed -n 's/^version = "\(.*\)"$/\1/p' | head -n1; }
main_version()    { file_at "$1" crates/axiom-cli/src/main.rs | sed -n 's/^const VERSION: &str = "\(.*\)";$/\1/p' | head -n1; }
docs_version()    { file_at "$1" scripts/docs-site.py | sed -n 's/^VERSION = "\(.*\)"$/\1/p' | head -n1; }
formula_version() { sed -n 's/^  version "\(.*\)"$/\1/p' | head -n1; }
# changelog section for vX (without its heading and the trailing ---)
changelog_section() {
  file_at "$1" website/pages/changelog.md | awk -v h="## v$2" '
    $0==h {f=1; next}
    f && /^## v/ {exit}
    f {print}' | sed -e '/^---$/d' | awk 'NF{p=1} p' | awk '{a[NR]=$0} END{n=NR; while(n>0 && a[n]=="") n--; for(i=1;i<=n;i++) print a[i]}'
}

# The ci.yml run of a commit on main: prints "success", "pending", "failure" or "none". It covers every job, so
# also the macOS and Linux binaries that release.yml publishes.
ci_state() {
  local run lost
  run="$(gh api "repos/$REPO/actions/workflows/ci.yml/runs?head_sha=$1&event=push&branch=main&per_page=1" \
    --jq '.workflow_runs[0] // empty | "\(.id) \(.status) \(.conclusion)"' 2>/dev/null || true)"
  case "$run" in
    "") printf none ;;
    [0-9]*" completed success") printf success ;;
    [0-9]*" completed "*) printf failure ;;
    [0-9]*)
      # A run goes on until its slowest job ends, which can be a queued macOS one. A failed job already decides it.
      lost="$(gh api "repos/$REPO/actions/runs/${run%% *}/jobs?per_page=100" \
        --jq '[.jobs[] | select(.status == "completed" and .conclusion != "success" and .conclusion != "skipped")] | length' \
        2>/dev/null || true)"
      case "$lost" in [1-9]*) printf failure ;; *) printf pending ;; esac ;;
    *) printf pending ;; # an API error, which gh prints as JSON
  esac
}

# Emails in a text that are not GitHub noreply addresses, plus the committer's own email if present.
privacy_scan() {
  local file="$1" own hits
  own="$(git config --global user.email 2>/dev/null || true)"
  hits="$(grep -Eio '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' "$file" | grep -viE 'noreply|@example\.' | sort -u || true)"
  if [ -n "$own" ] && grep -qiF "$own" "$file"; then hits="$hits $own"; fi
  [ -z "${hits// /}" ] || die "personal email in $file: $(echo $hits)"
}

# ---------------------------------------------------------------------------------------------------

cmd_survey() {
  fetch
  local tag head; tag="$(last_tag)"; head="$(git rev-parse origin/main)"
  say "last tag      $tag -> $(git rev-list -n1 "refs/tags/$tag" | cut -c1-7)"
  say "origin/main   $(git log -1 --format='%h %s' origin/main)"
  say "versions on main: Cargo.toml $(cargo_version origin/main), main.rs $(main_version origin/main), docs-site.py $(docs_version origin/main), formula $(git show origin/main:Formula/axiom.rb | formula_version)"
  local tapv; tapv="$(gh api "repos/$TAP_REPO/contents/$TAP_FORMULA" --jq .content 2>/dev/null | base64 -d 2>/dev/null | formula_version || true)"
  say "tap           ${tapv:-unreadable}"
  local rel; rel="$(gh release view "$tag" -R "$REPO" --json assets,body --jq '"\(.assets|length) assets, notes \(if (.body|length)>0 then "set" else "EMPTY" end)"' 2>/dev/null || echo "no release")"
  say "release $tag  $rel"
  if changelog_section origin/main "${tag#v}" | grep -q .; then say "changelog     has ## $tag"; else say "changelog     MISSING ## $tag"; fi
  if gh secret list -R "$REPO" --json name --jq '.[].name' 2>/dev/null | grep -qx HOMEBREW_TAP_TOKEN; then
    say "tap secret    HOMEBREW_TAP_TOKEN set (release.yml updates the tap itself)"
  else
    say "tap secret    HOMEBREW_TAP_TOKEN not set ('tap' does it)"
  fi
  local ci; ci="$( (ci_ok_for "$head") 2>&1 || true)"
  say "CI on main    $(printf '%s' "${ci:-running}" | sed 's/^ *ok *//' | tr '\n' ' ')"
  say ""
  say "on main since $tag (first parent):"
  git log --first-parent --format='  %h %s' "refs/tags/$tag..origin/main" | grep -v 'Update Formula/axiom.rb' || say "  (nothing)"
  git diff --shortstat "refs/tags/$tag" origin/main | sed 's/^/ /'
  say ""
  say "open PRs:"
  gh pr list -R "$REPO" --state open --json number,title,headRefName,isDraft,mergeable,statusCheckRollup \
    --jq '.[] | "  #\(.number) \(.title) [\(.headRefName)]\(if .isDraft then " DRAFT" else "" end) \(.mergeable) checks: \([.statusCheckRollup[]? | (.conclusion // .status)] | group_by(.) | map("\(.[0])×\(length)") | join(","))"' \
    | grep . || say "  (none)"
}

cmd_bump() {
  local cur new arg="${1:-}" tag
  cur="$(cargo_version "")"
  [ -n "$cur" ] || die "no version in crates/axiom-cli/Cargo.toml"
  local ma mi pa; IFS=. read -r ma mi pa <<<"${cur%%-*}"
  case "$arg" in
    patch|minor|major) if [ "$cur" != "${cur%%-*}" ]; then new="${cur%%-*}"; arg=final; fi ;;
  esac
  case "$arg" in
    final) ;;
    patch) new="$ma.$mi.$((pa + 1))" ;;
    minor) new="$ma.$((mi + 1)).0" ;;
    major) new="$((ma + 1)).0.0" ;;
    *) new="$(need_version "$arg")" ;;
  esac
  [ "$(git rev-parse --abbrev-ref HEAD)" != main ] || die "on main: bump on a release branch (git worktree add ... -b release-$new origin/main)"
  tag="$(last_tag)"
  if [ "$new" != "$cur" ]; then
    [ "$(vmax "$cur" "$new")" = "$new" ] || die "$new is older than the current $cur"
  fi
  git rev-parse -q --verify "refs/tags/v$new" >/dev/null && die "tag v$new already exists"

  export OLD="$cur" NEW="$new"
  perl -pi -e 'if (!$d && s/^version = "\Q$ENV{OLD}\E"$/version = "$ENV{NEW}"/) { $d = 1 }' crates/axiom-cli/Cargo.toml
  perl -pi -e 's/^const VERSION: &str = "[^"]*";/const VERSION: &str = "$ENV{NEW}";/' crates/axiom-cli/src/main.rs
  perl -pi -e 's/^VERSION = "[^"]*"$/VERSION = "$ENV{NEW}"/' scripts/docs-site.py
  # References that mean "the latest release" (install URL, action pin, action default).
  # Not the changelog: its old entries keep their versions.
  local f latest=()
  for f in README.md website/pages/*.md; do
    [ "$f" != website/pages/changelog.md ] && [ -f "$f" ] && latest+=("$f")
  done
  perl -pi -e 's{releases/download/v[0-9][0-9A-Za-z.-]*/axiom-v[0-9][0-9A-Za-z.-]*?-(aarch64|x86_64)}{releases/download/v$ENV{NEW}/axiom-v$ENV{NEW}-$1}g; s{aglose/axiom\@v[0-9][0-9A-Za-z.-]*}{aglose/axiom\@v$ENV{NEW}}g' "${latest[@]}"
  perl -pi -e "s{^(    default: )'v[0-9][0-9A-Za-z.-]*'\$}{\$1'v\$ENV{NEW}'}" action.yml

  local cl=website/pages/changelog.md
  if ! grep -qx "## v$new" "$cl"; then
    perl -0pi -e 's/(\n# Changelog\n\n)/$1## v$ENV{NEW}\n\n### TODO headline\n- TODO: one bullet per change, bold lead, what it fixes or measures.\n\n---\n\n/' "$cl"
    grep -qx "## v$new" "$cl" || die "could not insert the changelog stub into $cl"
  fi

  for f in "Cargo.toml:$(cargo_version "")" "main.rs:$(main_version "")" "docs-site.py:$(docs_version "")"; do
    [ "${f#*:}" = "$new" ] || die "bump left ${f%%:*} at ${f#*:}"
  done
  say "version $cur -> $new (last tag $tag)"
  git diff --stat | sed 's/^/ /'
  local left
  left="$(git grep -nF "$cur" -- . ':!website/pages/changelog.md' ':!Formula/' ':!*.lock' || true)"
  if [ -n "$left" ]; then say "other mentions of $cur (change only those that mean 'latest release'):"; printf '%s\n' "$left" | cut -c1-160 | sed 's/^/  /'; fi
  say "next: write the changelog section (## v$new in $cl, no TODO left), then: scripts/release.sh check"
}

cmd_check() {
  local test=1; [ "${1:-}" = "--no-test" ] && test=0
  local v; v="$(cargo_version "")"
  [ "$(main_version "")" = "$v" ] || die "main.rs VERSION is $(main_version ""), Cargo.toml $v"
  [ "$(docs_version "")" = "$v" ] || die "scripts/docs-site.py VERSION is $(docs_version ""), Cargo.toml $v"
  local sec; sec="$(changelog_section "" "$v")"
  [ -n "$sec" ] || die "website/pages/changelog.md has no ## v$v section"
  ! printf '%s\n' "$sec" | grep -q TODO || die "the ## v$v changelog section still has TODO lines"
  ok "version $v in Cargo.toml, main.rs, docs-site.py; changelog section present"

  # Gradle and cargo in parallel: different tools, separate output dirs. The configuration cache lets the
  # agent's test lanes (all of its tests) run side by side.
  local gtasks=(:jvm:axiom-boot:jar :jvm:axiom-agent:shadowJar :jvm:axiom-dsl:jar)
  [ $test = 1 ] && gtasks+=(:jvm:axiom-agent:testLanes :jvm:axiom-dsl:test --configuration-cache)
  local clog="$CACHE/cargo.log"
  ( { [ $test = 0 ] || cargo test -q --manifest-path crates/axiom-cli/Cargo.toml; } &&
      cargo build -q --release --manifest-path crates/axiom-cli/Cargo.toml ) >"$clog" 2>&1 &
  local cpid=$! t0=$SECONDS
  run "gradle ${gtasks[*]}" gradle "${gtasks[@]}" --console=plain -q
  if wait $cpid; then ok "cargo $([ $test = 1 ] && echo 'test + ')build --release ($((SECONDS - t0))s)"
  else printf '  FAIL  cargo, log %s:\n' "$clog"; tail -n 40 "$clog" | sed 's/^/        /'; exit 1; fi

  local unrelocated; unrelocated="$(unzip -Z1 jvm/axiom-agent/build/libs/axiom-agent-all.jar | grep -cE '^(org/objectweb/asm|com/google/(gson|errorprone))/' || true)"
  [ "$unrelocated" = 0 ] || die "axiom-agent-all.jar has $unrelocated unrelocated dependency classes"
  ok "shadow JAR: no unrelocated dependency classes"
  # Uses the debug binary; cargo test does not promise to leave an up-to-date one.
  if [ $test = 1 ]; then
    run "cargo build (debug)" cargo build -q --manifest-path crates/axiom-cli/Cargo.toml
    # Side by side as in CI. Each has its own log, so that a failure shows the end of its own output.
    local jvm apksim=0
    run "test-promote-action.sh promote" bash scripts/test-promote-action.sh promote & jvm=$!
    ( run "test-promote-action.sh apksim-promote" bash scripts/test-promote-action.sh apksim-promote ) || apksim=1
    wait $jvm && [ $apksim = 0 ] || exit 1
  fi

  # Package exactly as release.yml does (scripts/release-bundle.sh), for this host.
  local bin=crates/axiom-cli/target/release/axiom dist="$CACHE/dist"
  [ "$("$bin" --version)" = "axiom $v" ] || die "$bin --version says '$("$bin" --version)', want 'axiom $v'"
  rm -rf "$dist"; mkdir -p "$dist/bin" "$dist/libexec" "$dist/gradle"
  cp "$bin" "$dist/bin/"
  cp jvm/axiom-boot/build/libs/axiom-boot.jar jvm/axiom-agent/build/libs/axiom-agent-all.jar "$dist/libexec/"
  cp jvm/axiom-dsl/build/libs/axiom-dsl-*.jar "$dist/libexec/"
  cp gradle/*.init.gradle.kts "$dist/gradle/"
  local what script
  for what in shadow-init export-init graph-init filter-init build-status-init; do
    script="$(env -u AXIOM_HOME "$dist/bin/axiom" path "$what")"
    [ -f "$script" ] || die "bundle: axiom path $what -> $script does not exist"
  done
  local tgz="$CACHE/axiom-v$v-host.tar.gz"
  tar -czf "$tgz" -C "$dist" .
  ok "host tarball $(du -h "$tgz" | cut -f1 | tr -d ' ') ($(tar -tzf "$tgz" | grep -c '[^/]$') files), axiom --version = axiom $v, init scripts resolve"
  say "check passed for $v"
}

cmd_merge() {
  local n="${1:-}"; [[ "$n" =~ ^[0-9]+$ ]] || die "usage: merge PR_NUMBER"
  local info; info="$(gh pr view "$n" -R "$REPO" --json state,isDraft,headRefOid,title,mergeable,baseRefName)"
  local state draft head title base
  state="$(jq -r .state <<<"$info")"; draft="$(jq -r .isDraft <<<"$info")"; head="$(jq -r .headRefOid <<<"$info")"
  title="$(jq -r .title <<<"$info")"; base="$(jq -r .baseRefName <<<"$info")"
  if [ "$state" = MERGED ]; then ok "#$n is already merged"; return 0; fi
  [ "$state" = OPEN ] || die "#$n is $state"
  [ "$draft" = false ] || die "#$n is a draft"
  [ "$base" = main ] || die "#$n targets $base, not main"

  local diff="$CACHE/pr-$n.diff"
  gh pr diff "$n" -R "$REPO" >"$CACHE/pr-$n.full" || die "could not read the diff of #$n: scan it by hand before merging"
  # Drop the diff's own "+": in front of an added CLAUDE.md import line it looks like an email address.
  sed -n 's/^+//p' "$CACHE/pr-$n.full" >"$diff"
  privacy_scan "$diff"
  ok "#$n diff: no personal email"

  local deadline=$DEADLINE start=$SECONDS checks pend fail
  while :; do
    checks="$(gh pr checks "$n" -R "$REPO" --json name,bucket --jq '.[] | "\(.bucket)\t\(.name)"' 2>/dev/null || true)"
    if [ -z "$checks" ]; then
      [ $((SECONDS - start)) -lt 90 ] || die "#$n has no checks (CI runs on every PR: is it queued?)"
      sleep $POLL_SECS; continue
    fi
    fail="$(printf '%s\n' "$checks" | awk -F'\t' '$1=="fail"||$1=="cancel"{print $2}')"
    [ -z "$fail" ] || die "#$n checks failed: $(echo $fail) (gh pr checks $n)"
    pend="$(printf '%s\n' "$checks" | awk -F'\t' '$1=="pending"{print $2}')"
    [ -n "$pend" ] || break
    [ $SECONDS -lt $deadline ] || still_running "#$n checks pending: $(echo $pend)"
    sleep $POLL_SECS
  done
  ok "#$n checks passed: $(printf '%s\n' "$checks" | cut -f2 | paste -sd, -)"
  [ "$(gh pr view "$n" -R "$REPO" --json headRefOid --jq .headRefOid)" = "$head" ] || die "#$n got new commits while waiting: run merge again"
  gh pr merge "$n" -R "$REPO" --squash --author-email "$NOREPLY" --match-head-commit "$head" >/dev/null
  fetch
  ok "merged #$n \"$title\" -> main $(git log -1 --format='%h' origin/main)"
}

# CI evidence for a commit on main: the commit passed, or it is docs/formula-only on top of one that did.
ci_ok_for() {
  local sha="$1" c st
  for c in $(git rev-list --first-parent -n 15 "$sha"); do
    st="$(ci_state "$c")"
    case "$st" in
      success)
        local bad; bad="$(git diff --name-only "$c" "$sha" | grep -vE "$DOCS_ONLY_RE" || true)"
        if [ -z "$bad" ]; then
          if [ "$c" = "$sha" ]; then ok "CI passed on $(git log -1 --format=%h "$sha")"
          else ok "CI passed on $(git log -1 --format=%h "$c"); only docs/formula changed since"; fi
          return 0
        fi
        die "CI passed on $(git log -1 --format=%h "$c") but code changed since without a run: $(echo $bad | cut -c1-200)" ;;
      failure) die "CI failed on $(git log -1 --format='%h %s' "$c"): fix main first" ;;
      pending) return 2 ;;
      none)
        # GitHub creates check runs a few seconds after a push; only bot formula/docs commits never get any.
        local code; code="$(git diff --name-only "$c^" "$c" | grep -vE "$DOCS_ONLY_RE" || true)"
        [ -z "$code" ] || return 2
        continue ;;
    esac
  done
  die "no CI run found on the last 15 commits of main"
}

cmd_tag() {
  local v; v="$(need_version "${1:-}")"
  fetch
  local main remote; main="$(git rev-parse origin/main)"
  # The peeled (^{}) line names the commit of an annotated tag.
  remote="$(git ls-remote origin "refs/tags/v$v" "refs/tags/v$v^{}" | sort -k2 | tail -n1 | cut -f1)"
  if [ -n "$remote" ]; then
    ok "tag v$v already on origin -> $(git log -1 --format='%h %s' "$remote" 2>/dev/null || echo "$remote")"
  else
    local f
    for f in "Cargo.toml:$(cargo_version origin/main)" "main.rs:$(main_version origin/main)" "docs-site.py:$(docs_version origin/main)"; do
      [ "${f#*:}" = "$v" ] || die "origin/main ${f%%:*} is at ${f#*:}, not $v: merge the bump first"
    done
    local sec; sec="$(changelog_section origin/main "$v")"
    [ -n "$sec" ] && ! printf '%s\n' "$sec" | grep -q TODO || die "origin/main changelog has no finished ## v$v section"
    ok "origin/main $(git log -1 --format='%h' "$main") carries $v and its changelog"
    local rc
    while :; do
      rc=0; ci_ok_for "$main" || rc=$?
      [ $rc = 0 ] && break
      [ $SECONDS -lt $DEADLINE ] || still_running "CI still running on origin/main $(git log -1 --format=%h "$main")"
      sleep $POLL_SECS
    done
    if git rev-parse -q --verify "refs/tags/v$v" >/dev/null; then
      [ "$(git rev-list -n1 "refs/tags/v$v")" = "$main" ] || die "a local tag v$v points elsewhere: git tag -d v$v"
    else
      GIT_COMMITTER_NAME="$(git config user.name)" GIT_COMMITTER_EMAIL="$NOREPLY" \
        git tag -a "v$v" -m "Release v$v" "$main"
    fi
    git push -q origin "refs/tags/v$v:refs/tags/v$v"
    rm -rf "$CACHE/v$v"; date -u +%Y-%m-%dT%H:%M:%SZ >"$CACHE/v$v.pushed"
    ok "pushed annotated tag v$v -> $(git log -1 --format='%h %s' "$main")"
  fi
  cmd_wait "$v"
}

cmd_wait() {
  local v; v="$(need_version "${1:-}")"
  # The run for this tag's commit, created after our push if we pushed it (a moved tag keeps its old runs).
  local sha since="" id="" i
  sha="$(git ls-remote origin "refs/tags/v$v" "refs/tags/v$v^{}" | sort -k2 | tail -n1 | cut -f1)"
  [ -n "$sha" ] || die "tag v$v is not on origin"
  [ -f "$CACHE/v$v.pushed" ] && since="$(cat "$CACHE/v$v.pushed")"
  for i in $(seq 30); do
    id="$(gh run list -R "$REPO" --workflow release.yml --limit 30 --json databaseId,headBranch,headSha,event,createdAt \
      --jq "[.[] | select(.headBranch==\"v$v\" and .event==\"push\" and .headSha==\"$sha\" and .createdAt>=\"$since\")][0].databaseId // empty")"
    [ -n "$id" ] && break
    sleep 2
  done
  [ -n "$id" ] || die "no release.yml run for v$v (was the tag pushed? gh run list --workflow release.yml)"
  local last="" now status concl
  while :; do
    now="$(gh run view "$id" -R "$REPO" --json status,conclusion,jobs \
      --jq '"\(.status)|\(.conclusion)|" + ([.jobs[] | "\(.name): \(if .status=="completed" then .conclusion else .status end)"] | join(", "))')"
    status="${now%%|*}"; concl="$(cut -d'|' -f2 <<<"$now")"
    [ "$now" != "$last" ] && say "  run $id: ${now##*|}"
    last="$now"
    [ "$status" = completed ] && break
    [ $SECONDS -lt $DEADLINE ] || still_running "release.yml run $id for v$v (https://github.com/$REPO/actions/runs/$id)"
    sleep $POLL_SECS
  done
  if [ "$concl" != success ]; then
    say "release.yml run $id: $concl. Failed steps:"
    gh run view "$id" -R "$REPO" --log-failed 2>/dev/null | tail -n 60 | cut -c1-220 | sed 's/^/  /'
    die "release.yml failed for v$v"
  fi
  ok "release.yml run $id succeeded"
  local notes; notes="$(gh run view "$id" -R "$REPO" --log 2>/dev/null | grep -E 'Could not push Formula|HOMEBREW_TAP_TOKEN is not set|leaving it' | grep -v 'echo ' | sed -e 's/^.*Z //' -e 's/::[a-z]*:://' | sort -u || true)"
  [ -z "$notes" ] || printf '%s\n' "$notes" | sed 's/^/  note  /'
}

# Download the release tarballs afresh (each is under 1 MB; a moved tag replaces them), print their directory.
tarballs() {
  local d="$CACHE/v$1"
  rm -rf "$d"; mkdir -p "$d"
  gh release download "v$1" -R "$REPO" -D "$d" -p 'axiom-*.tar.gz' >/dev/null
  printf '%s' "$d"
}

cmd_verify() {
  local v; v="$(need_version "${1:-}")"
  fetch
  local rel; rel="$(gh release view "v$v" -R "$REPO" --json isDraft,isPrerelease,url,assets 2>/dev/null)" || die "no GitHub release v$v"
  [ "$(jq -r .isDraft <<<"$rel")" = false ] || warn "release v$v is a draft"
  local d mac linux; d="$(tarballs "$v")"
  mac="axiom-v$v-aarch64-apple-darwin.tar.gz"; linux="axiom-v$v-x86_64-unknown-linux-gnu.tar.gz"
  local want_init; want_init="$(git ls-tree --name-only "refs/tags/v$v" gradle/ | grep -c '\.init\.gradle\.kts$')"
  local t list
  for t in "$mac" "$linux"; do
    [ -f "$d/$t" ] || die "release v$v lacks $t"
    list="$(tar -tzf "$d/$t")"
    for f in ./bin/axiom ./libexec/axiom-boot.jar ./libexec/axiom-agent-all.jar; do
      grep -qx "$f" <<<"$list" || die "$t lacks $f"
    done
    grep -qE '^\./libexec/axiom-dsl-.*\.jar$' <<<"$list" || die "$t lacks libexec/axiom-dsl-*.jar"
    [ "$(grep -c '^\./gradle/.*\.init\.gradle\.kts$' <<<"$list")" = "$want_init" ] || die "$t has $(grep -c '^\./gradle/.*\.init\.gradle\.kts$' <<<"$list") init scripts, the tag has $want_init"
    ok "$t $(du -h "$d/$t" | cut -f1 | tr -d ' ') sha256 $(sha256 "$d/$t" | cut -c1-12)… contents complete"
  done
  if [ "$(uname -s)-$(uname -m)" = Darwin-arm64 ]; then
    local x="$CACHE/v$v/extract"; rm -rf "$x"; mkdir -p "$x"; tar -xzf "$d/$mac" -C "$x"
    [ "$(env -u AXIOM_HOME "$x/bin/axiom" --version)" = "axiom $v" ] || die "$mac: axiom --version says '$("$x/bin/axiom" --version)'"
    [ -f "$(env -u AXIOM_HOME "$x/bin/axiom" path build-status-init)" ] || die "$mac: init scripts do not resolve"
    ok "$mac runs here: axiom $v, init scripts resolve"
  fi
  case "$v" in *-*) ok "prerelease: release.yml makes no formula"; say "verified v$v: $(jq -r .url <<<"$rel")"; return 0 ;; esac
  local form="$CACHE/v$v/axiom.rb" mv
  git show origin/main:Formula/axiom.rb >"$form"
  mv="$(formula_version <"$form")"
  if [ "$mv" != "$v" ] && [ "$(vmax "$mv" "$v")" = "$mv" ]; then
    warn "maintenance release: Formula/axiom.rb stays at the newer $mv (release.yml leaves it, tap skips it)"
    say "verified v$v: $(jq -r .url <<<"$rel")"; return 0
  fi
  if [ "$(formula_version <"$form")" != "$v" ]; then
    if gh release download "v$v" -R "$REPO" -p axiom.rb -D "$CACHE/v$v" --clobber 2>/dev/null; then
      warn "Formula/axiom.rb on main is at $(git show origin/main:Formula/axiom.rb | formula_version); release.yml attached axiom.rb instead (main refused the push): open a PR with it"
    else
      die "Formula/axiom.rb on main is at $(formula_version <"$form"), not $v, and the release has no axiom.rb"
    fi
  fi
  grep -qF "$(sha256 "$d/$mac")" "$form" && grep -qF "$(sha256 "$d/$linux")" "$form" || die "formula sha256 does not match the release tarballs"
  grep -qF "releases/download/v$v/$mac" "$form" && grep -qF "releases/download/v$v/$linux" "$form" || die "formula urls do not point at v$v"
  ok "formula $v: urls and sha256 match the release tarballs"
  say "verified v$v: $(jq -r .url <<<"$rel")"
}

cmd_tap() {
  local v; v="$(need_version "${1:-}")" install=0
  [ "${2:-}" = "--install" ] && install=1
  case "$v" in *-*) die "prereleases do not go to the tap" ;; esac
  # the formula verify checked (main's, or the release's fallback axiom.rb)
  # Always re-verify: the formula pushed must match the release's current tarballs.
  local form="$CACHE/v$v/axiom.rb" fv
  ( cmd_verify "$v" >/dev/null ) || die "verify $v failed: run scripts/release.sh verify $v"
  fv="$(formula_version <"$form")"
  if [ "$fv" != "$v" ] && [ "$(vmax "$fv" "$v")" = "$fv" ]; then ok "maintenance release: tap stays at $fv"; return 0; fi
  [ "$fv" = "$v" ] || die "no formula for $v (run verify)"
  local cur sha tapv
  cur="$(gh api "repos/$TAP_REPO/contents/$TAP_FORMULA" 2>/dev/null || true)"
  sha="$(jq -r '.sha // empty' <<<"$cur")"
  tapv="$(jq -r '.content // empty' <<<"$cur" | base64 -d 2>/dev/null | formula_version || true)"
  if [ -n "$tapv" ] && [ "$(vmax "$tapv" "$v")" != "$v" ]; then die "tap is at $tapv, newer than $v: leaving it"; fi
  if [ "$(jq -r '.content // empty' <<<"$cur" | base64 -d 2>/dev/null)" = "$(cat "$form")" ]; then
    ok "tap already has the $v formula"
  else
    local args=(-X PUT "repos/$TAP_REPO/contents/$TAP_FORMULA" -f "message=axiom $v"
      -f "content=$(base64 <"$form" | tr -d '\n')"
      -f "author[name]=$(git config user.name)" -f "author[email]=$NOREPLY"
      -f "committer[name]=$(git config user.name)" -f "committer[email]=$NOREPLY")
    [ -n "$sha" ] && args+=(-f "sha=$sha")
    local c; c="$(gh api "${args[@]}" --jq '.commit.sha')" || die "could not update $TAP_REPO"
    ok "tap $TAP_REPO: ${tapv:-none} -> $v (commit ${c:0:7})"
  fi
  command -v brew >/dev/null || { warn "no brew here: skipped the brew check"; return 0; }
  local tapdir; tapdir="$(brew --repo aglose/tap 2>/dev/null || true)"
  if [ -d "$tapdir/.git" ]; then git -C "$tapdir" pull -q --ff-only || warn "could not fast-forward the local tap $tapdir"
  else run "brew tap aglose/tap" brew tap aglose/tap; fi
  local bv; bv="$(brew info --json=v2 aglose/tap/axiom | jq -r '.formulae[0].versions.stable')"
  [ "$bv" = "$v" ] || die "brew sees aglose/tap/axiom $bv, not $v"
  run "brew fetch aglose/tap/axiom (download + sha256)" brew fetch --force --formula aglose/tap/axiom
  if [ $install = 1 ]; then
    if brew list --formula aglose/tap/axiom >/dev/null 2>&1; then run "brew upgrade" brew upgrade --formula aglose/tap/axiom
    else run "brew install" brew install --formula aglose/tap/axiom; fi
    run "brew test" brew test aglose/tap/axiom
    ok "installed: $("$(brew --prefix)/bin/axiom" --version)"
  fi
  ok "brew: aglose/tap/axiom $v"
}

cmd_notes() {
  local v; v="$(need_version "${1:-}")"
  fetch
  local to="origin/main" prev
  git rev-parse -q --verify "refs/tags/v$v" >/dev/null && to="refs/tags/v$v"
  prev="$(prev_tag "$v")"
  local sec; sec="$(changelog_section "$to" "$v")"
  if [ -n "$sec" ]; then printf '%s\n' "$sec"; else say "TODO: no ## v$v section in website/pages/changelog.md"; fi
  say ""
  say "### Pull requests"
  git log --first-parent --format='%s' "${prev:+refs/tags/$prev..}$to" | grep -v '^Update Formula/axiom.rb' |
    R="$REPO" perl -pe 's{^(.*) \(#(\d+)\)$}{- $1 ([#$2](https://github.com/$ENV{R}/pull/$2))} or s/^/- /'
  say ""
  say "### Install"
  say '```sh'
  say "brew install aglose/tap/axiom    # or: brew upgrade aglose/tap/axiom"
  say '```'
  if [ -n "$prev" ]; then say ""; say "Full diff: https://github.com/$REPO/compare/$prev...v$v"; fi
}

cmd_publish() {
  local v; v="$(need_version "${1:-}")" file="${2:-}"
  [ -f "$file" ] || die "usage: publish X.Y.Z NOTES_FILE"
  ! grep -q TODO "$file" || die "$file still has TODO"
  privacy_scan "$file"
  gh release edit "v$v" -R "$REPO" --notes-file "$file" --draft=false >/dev/null
  ok "release notes set: $(gh release view "v$v" -R "$REPO" --json url --jq .url)"
}

cmd_docs() {
  local v; v="$(need_version "${1:-}")"
  git rev-parse -q --verify "refs/tags/v$v" >/dev/null || fetch
  [ "$(docs_version "refs/tags/v$v")" = "$v" ] || die "scripts/docs-site.py at v$v says $(docs_version "refs/tags/v$v")"
  command -v firebase >/dev/null || die "firebase CLI not found (npm install -g firebase-tools)"
  local wt="$CACHE/docs-v$v"
  git worktree remove --force "$wt" 2>/dev/null || rm -rf "$wt"
  git worktree add -q --detach "$wt" "refs/tags/v$v"
  local rc=0
  ( cd "$wt" && run "docs-site.py --deploy (v$v)" python3 scripts/docs-site.py --deploy ) || rc=$?
  git worktree remove --force "$wt" 2>/dev/null || true
  [ $rc = 0 ] || exit $rc
  local i page
  for i in 1 2 3 4 5 6; do
    page="$(curl -fsSL "$DOCS_URL/changelog/" 2>/dev/null || true)"
    grep -qE "v${v//./\\.}([^0-9.]|$)" <<<"$page" && { ok "$DOCS_URL/changelog/ shows v$v"; return 0; }
    sleep 5
  done
  die "$DOCS_URL/changelog/ does not show v$v after the deploy"
}

# Stop with 75 (resume) rather than start a step that may not finish inside this invocation's deadline.
time_left() { [ $((DEADLINE - SECONDS)) -ge "$1" ] || still_running "pausing before $2"; }

cmd_ship() {
  local v; v="$(need_version "${1:-}")" opt="${2:-}"
  say "== tag + release.yml"; cmd_tag "$v"
  time_left 60 verify;    say "== verify"; cmd_verify "$v"
  case "$v" in *-*) say "prerelease: skipping tap and docs"; return 0 ;; esac
  time_left 90 tap;       say "== tap";    cmd_tap "$v" $opt
  say "== notes"
  if [ -z "$(gh release view "v$v" -R "$REPO" --json body --jq .body)" ]; then
    cmd_notes "$v" >"$CACHE/notes-v$v.md"
    cmd_publish "$v" "$CACHE/notes-v$v.md"
  else ok "release v$v already has notes"; fi
  time_left 150 docs;     say "== docs";   ( cmd_docs "$v" ) || warn "docs deploy failed (the release itself is done): scripts/release.sh docs $v"
  say "shipped v$v: https://github.com/$REPO/releases/tag/v$v"
}

cmd="${1:-}"; shift || true
case "$cmd" in
  survey|bump|check|merge|tag|wait|verify|tap|notes|publish|docs|ship) "cmd_$cmd" "$@" ;;
  ""|-h|--help|help) sed -n '2,/^set -euo/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//' ;;
  *) die "unknown command: $cmd (scripts/release.sh help)" ;;
esac
