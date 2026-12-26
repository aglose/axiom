#!/usr/bin/env bash
# Release plumbing for Axiomatic. Each command prints a short summary and keeps long tool output in a log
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
#   scripts/release.sh tag X.Y.Z [--push]      check origin/main carries X.Y.Z and passed CI, wait until release.yml
#                                              has tagged and published it. --push pushes the tag from here instead
#   scripts/release.sh autotag                 release.yml: tag HEAD as vX.Y.Z ("Release vX.Y.Z") if its version is
#                                              new, and print the tag to publish (nothing if there is none)
#   scripts/release.sh wait X.Y.Z              watch release.yml for the tag (exits 75 after ~9 min if running)
#   scripts/release.sh verify X.Y.Z            both tarballs on the release, their contents, sha256, the
#                                              host binary's --version, and Formula/axiom.rb on main
#   scripts/release.sh tap X.Y.Z [--install]   put the formula in aglose/homebrew-tap (noreply author, "axiom
#                                              X.Y.Z"), then brew fetch it (--install: upgrade + brew test)
#   scripts/release.sh notes X.Y.Z             release notes: the changelog section + merged PRs + install
#   scripts/release.sh fill-notes X.Y.Z        publish those notes if the release has none
#   scripts/release.sh publish X.Y.Z FILE      set the GitHub release notes from FILE (privacy-scanned)
#   scripts/release.sh docs-check X.Y.Z        check that the live changelog shows it
#   scripts/release.sh docs X.Y.Z              deploy the docs site from the tag, check the live changelog
#   scripts/release.sh ship X.Y.Z [--install]  after the merge: wait for release.yml, then verify what it did and do
#                                              what it could not (tap, notes, docs); re-run after an exit 75
#
# Exit status: 0 done, 1 failed (the reason is printed), 75 still running: run the same command again.
# Reads GitHub through its REST API only: a cloud session has no GraphQL, which gh pr and gh release need.
# Env: RELEASE_WAIT_SECS (default 540) bounds every wait so a 10-minute tool timeout is never hit.
set -euo pipefail

REPO="aglose/axiomatic"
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
  hits="$(grep -Eio '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' "$file" | grep -viE 'noreply|@example\.|\.iam\.gserviceaccount\.com$' | sort -u || true)"
  # A noreply address (a cloud session's) is not personal
  if [ -n "$own" ] && [[ "$own" != *noreply* ]] && grep -qiF "$own" "$file"; then hits="$hits $own"; fi
  [ -z "${hits// /}" ] || die "personal email in $file: $(echo $hits)"
}

# ---------------------------------------------------------------------------------------------------

# "pass|fail|pending<TAB>name" for the newest run of each check of a commit (a cancelled CI run stays listed); 1 if GitHub did not answer (gh prints the error as JSON)
pr_checks() {
  local out
  out="$(gh api "repos/$REPO/commits/$1/check-runs?per_page=100" --jq '.check_runs | group_by(.name) | map(max_by(.id)) | .[] | "\(
    if .status != "completed" then "pending"
    elif .conclusion == "success" or .conclusion == "skipped" or .conclusion == "neutral" then "pass"
    else "fail" end)\t\(.name)"' 2>/dev/null)" || return 1
  [ -z "$out" ] || printf '%s\n' "$out"
}

cmd_survey() {
  fetch
  local tag head; tag="$(last_tag)"; head="$(git rev-parse origin/main)"
  say "last tag      $tag -> $(git rev-list -n1 "refs/tags/$tag" | cut -c1-7)"
  say "origin/main   $(git log -1 --format='%h %s' origin/main)"
  say "versions on main: Cargo.toml $(cargo_version origin/main), main.rs $(main_version origin/main), docs-site.py $(docs_version origin/main), formula $(git show origin/main:Formula/axiom.rb | formula_version)"
  local tapv; tapv="$(gh api "repos/$TAP_REPO/contents/$TAP_FORMULA" --jq .content 2>/dev/null | base64 -d 2>/dev/null | formula_version || true)"
  say "tap           ${tapv:-unreadable}"
  local rel; rel="$(gh api "repos/$REPO/releases/tags/$tag" --jq '"\(.assets|length) assets, notes \(if (.body // "" | length)>0 then "set" else "EMPTY" end)"' 2>/dev/null || true)"
  case "$rel" in *assets*) ;; *) rel="no release" ;; esac
  say "release $tag  $rel"
  if changelog_section origin/main "${tag#v}" | grep -q .; then say "changelog     has ## $tag"; else say "changelog     MISSING ## $tag"; fi
  local ci; ci="$( (ci_ok_for "$head") 2>&1 || true)"
  say "CI on main    $(printf '%s' "${ci:-running}" | sed 's/^ *ok *//' | tr '\n' ' ')"
  say ""
  say "on main since $tag (first parent):"
  git log --first-parent --format='  %h %s' "refs/tags/$tag..origin/main" | grep -v 'Update Formula/axiom.rb' || say "  (nothing)"
  git diff --shortstat "refs/tags/$tag" origin/main | sed 's/^/ /'
  say ""
  say "open PRs:"
  local n sha rest any=
  while IFS=$'\t' read -r n sha rest; do
    [ -n "$n" ] || continue
    any=1
    say "  #$n $rest checks: $({ pr_checks "$sha" || echo unknown; } | cut -f1 | sort | uniq -c | awk '{printf "%s%s×%s", s, $2, $1; s=","}')"
  done < <(gh api "repos/$REPO/pulls?state=open&per_page=100" \
    --jq '.[] | "\(.number)\t\(.head.sha)\t\(.title) [\(.head.ref)]\(if .draft then " DRAFT" else "" end)"')
  [ -n "$any" ] || say "  (none)"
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
  perl -pi -e 's{releases/download/v[0-9][0-9A-Za-z.-]*/axiom-v[0-9][0-9A-Za-z.-]*?-(aarch64|x86_64)}{releases/download/v$ENV{NEW}/axiom-v$ENV{NEW}-$1}g; s{(aglose/axiomatic(?:/\.github/workflows/promote\.yml)?\@)v[0-9][0-9A-Za-z.-]*}{$1v$ENV{NEW}}g' "${latest[@]}"
  perl -pi -e 's{^( +ACTION_RELEASE: )v\S+$}{$1v$ENV{NEW}}' action.yml
  perl -pi -e 's{(uses: aglose/axiomatic\@|^ +version: |^ +EXPECTED: )v[0-9]\S*$}{$1v$ENV{NEW}}' .github/workflows/promote.yml
  python3 scripts/check-distribution.py || die "the bump left versions that differ (see above)"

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
  python3 scripts/check-distribution.py || die "distribution checks failed"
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
  local gtasks=(:jvm:axiom-boot:jar :jvm:axiom-agent:shadowJar :jvm:axiom-dsl:jar :jvm:axiom-maven:jar)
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
  ln "$dist/bin/axiom" "$dist/bin/axiomatic"
  [ "$("$dist/bin/axiomatic" --version)" = "axiomatic $v" ] || die "wrong axiomatic version"
  cp jvm/axiom-boot/build/libs/axiom-boot.jar jvm/axiom-agent/build/libs/axiom-agent-all.jar "$dist/libexec/"
  cp jvm/axiom-dsl/build/libs/axiom-dsl-*.jar jvm/axiom-maven/build/libs/axiom-maven.jar "$dist/libexec/"
  cp gradle/*.init.gradle.kts "$dist/gradle/"
  local what script
  for what in shadow-init export-init graph-init filter-init build-status-init maven-extension; do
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
  local info; info="$(gh api "repos/$REPO/pulls/$n")"
  local state draft head title base
  state="$(jq -r 'if .merged then "MERGED" else .state end' <<<"$info")"; draft="$(jq -r .draft <<<"$info")"
  head="$(jq -r .head.sha <<<"$info")"; title="$(jq -r .title <<<"$info")"; base="$(jq -r .base.ref <<<"$info")"
  if [ "$state" = MERGED ]; then ok "#$n is already merged"; return 0; fi
  [ "$state" = open ] || die "#$n is $state"
  [ "$draft" = false ] || die "#$n is a draft"
  [ "$base" = main ] || die "#$n targets $base, not main"

  local diff="$CACHE/pr-$n.diff"
  gh api "repos/$REPO/pulls/$n" -H 'Accept: application/vnd.github.diff' >"$CACHE/pr-$n.full" || die "could not read the diff of #$n: scan it by hand before merging"
  # Drop the diff's own "+": in front of an added CLAUDE.md import line it looks like an email address.
  sed -n 's/^+//p' "$CACHE/pr-$n.full" >"$diff"
  privacy_scan "$diff"
  ok "#$n diff: no personal email"

  local deadline=$DEADLINE start=$SECONDS checks pend fail
  while :; do
    if ! checks="$(pr_checks "$head")"; then
      [ $SECONDS -lt $deadline ] || still_running "GitHub does not say how #$n's checks went"
      sleep $POLL_SECS; continue
    fi
    if [ -z "$checks" ]; then
      [ $((SECONDS - start)) -lt 90 ] || die "#$n has no checks (CI runs on every PR: is it queued?)"
      sleep $POLL_SECS; continue
    fi
    fail="$(printf '%s\n' "$checks" | awk -F'\t' '$1=="fail"{print $2}')"
    [ -z "$fail" ] || die "#$n checks failed: $(echo $fail)"
    pend="$(printf '%s\n' "$checks" | awk -F'\t' '$1=="pending"{print $2}')"
    if [ -z "$pend" ]; then
      ! printf '%s\n' "$checks" | grep -qv '^pass'$'\t' || die "#$n: cannot read its checks: $checks"
      break
    fi
    [ $SECONDS -lt $deadline ] || still_running "#$n checks pending: $(echo $pend)"
    sleep $POLL_SECS
  done
  ok "#$n checks passed: $(printf '%s\n' "$checks" | cut -f2 | paste -sd, -)"
  # GitHub refuses if the head is no longer the commit that was scanned and passed
  local merged; merged="$(gh api -X PUT "repos/$REPO/pulls/$n/merge" -f merge_method=squash -f sha="$head" --jq .sha)" || die "GitHub refused to merge #$n: if it got new commits, run merge again"
  fetch
  # GitHub writes the commit with the account's address: a noreply one while the account keeps its email private
  git log -1 --format=%ae "$merged" | grep -q noreply || warn "$(git log -1 --format=%h "$merged") does not have a noreply author: turn on 'Keep my email addresses private' at https://github.com/settings/emails"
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

# The commit a tag names on origin; the peeled (^{}) line is the one of an annotated tag.
remote_tag() { git ls-remote origin "refs/tags/$1" "refs/tags/$1^{}" | sort -k2 | tail -n1 | cut -f1; }

# release.yml runs this on a commit of main that passed CI. Only the tag goes to stdout.
cmd_autotag() {
  fetch
  local v tag f at; v="$(cargo_version HEAD)"; tag="v$v"
  [[ "$v" =~ $semver_re ]] || die "no version in crates/axiom-cli/Cargo.toml"
  at="$(remote_tag "$tag")"
  if [ -n "$at" ]; then
    # The same commit again: a release that stopped halfway can go on
    [ "$at" != "$(git rev-parse HEAD)" ] || printf '%s\n' "$tag"
    return 0
  fi
  git merge-base --is-ancestor HEAD origin/main || die "$(git rev-parse --short HEAD) is not on main"
  local last; last="$(last_tag || true)"
  [ -z "$last" ] || [ "$(vmax "${last#v}" "$v")" = "$v" ] || die "main is at $v, older than $last"
  for f in "main.rs:$(main_version HEAD)" "docs-site.py:$(docs_version HEAD)"; do
    [ "${f#*:}" = "$v" ] || die "${f%%:*} is at ${f#*:}, Cargo.toml at $v: finish the bump (scripts/release.sh bump)"
  done
  local sec; sec="$(changelog_section HEAD "$v")"
  [ -n "$sec" ] && ! grep -q TODO <<<"$sec" || die "website/pages/changelog.md has no finished ## $tag section"
  python3 scripts/check-distribution.py >&2 || die "distribution checks failed"
  local bot='github-actions[bot]' mail='41898282+github-actions[bot]@users.noreply.github.com'
  GIT_COMMITTER_NAME="$bot" GIT_COMMITTER_EMAIL="$mail" git tag -a "$tag" -m "Release $tag" HEAD
  git push -q origin "refs/tags/$tag:refs/tags/$tag" >&2
  printf '%s\n' "$tag"
}

cmd_tag() {
  local v; v="$(need_version "${1:-}")"
  fetch
  local main remote; main="$(git rev-parse origin/main)"
  remote="$(remote_tag "v$v")"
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
    if [ "${2:-}" != --push ]; then
      # Tagging takes release.yml well under a minute from the end of CI
      local by=$((SECONDS + 180))
      until remote="$(remote_tag "v$v")"; [ -n "$remote" ]; do
        [ $SECONDS -lt $by ] || die "release.yml has not tagged v$v: see https://github.com/$REPO/actions/workflows/release.yml (or, where tags can be pushed: tag $v --push)"
        [ $SECONDS -lt $DEADLINE ] || still_running "waiting for release.yml to tag v$v"
        sleep $POLL_SECS
      done
      ok "release.yml tagged v$v -> $(git log -1 --format='%h %s' "$remote" 2>/dev/null || echo "$remote")"
      cmd_wait "$v"
      return 0
    fi
    if git rev-parse -q --verify "refs/tags/v$v" >/dev/null; then
      [ "$(git rev-list -n1 "refs/tags/v$v")" = "$main" ] || die "a local tag v$v points elsewhere: git tag -d v$v"
    else
      GIT_COMMITTER_NAME="$(git config user.name)" GIT_COMMITTER_EMAIL="$NOREPLY" \
        git tag -a "v$v" -m "Release v$v" "$main"
    fi
    # A tag left here would stop every later fetch once release.yml has made its own
    git push -q origin "refs/tags/v$v:refs/tags/v$v" || { git tag -d "v$v" >/dev/null; die "could not push v$v. If release.yml has tagged it by now: tag $v"; }
    rm -rf "$CACHE/v$v"; date -u +%Y-%m-%dT%H:%M:%SZ >"$CACHE/v$v.pushed"
    ok "pushed annotated tag v$v -> $(git log -1 --format='%h %s' "$main")"
  fi
  cmd_wait "$v"
}

cmd_wait() {
  local v; v="$(need_version "${1:-}")"
  # The newest run for this tag's commit, by the title release.yml gives it, created after our push if we pushed it
  # (a moved tag keeps its old runs).
  local sha since="" id="" i
  sha="$(remote_tag "v$v")"
  [ -n "$sha" ] || die "tag v$v is not on origin"
  [ -f "$CACHE/v$v.pushed" ] && since="$(cat "$CACHE/v$v.pushed")"
  for i in $(seq 30); do
    id="$(gh api "repos/$REPO/actions/workflows/release.yml/runs?per_page=100" \
      --jq "[.workflow_runs[] | select((.display_title==\"Release $sha\" or (.head_branch==\"v$v\" and .head_sha==\"$sha\")) and .created_at>=\"$since\")][0].id // empty")"
    [ -n "$id" ] && break
    sleep 2
  done
  if [ -z "$id" ]; then
    # Every CI run on main starts one, so the run of an old release is out of reach
    [ "$(gh api "repos/$REPO/releases/tags/v$v" --jq '[.assets[] | select(.name | endswith(".tar.gz"))] | length' 2>/dev/null || true)" = 2 ] || die "no release.yml run for v$v (was the tag pushed? gh run list --workflow release.yml)"
    ok "v$v was published before; its release.yml run is not among the last 100"; return 0
  fi
  local last="" now status concl
  while :; do
    now="$(gh run view "$id" -R "$REPO" --json status,conclusion,jobs \
      --jq '"\(.status)|\(.conclusion)|" + ([.jobs[] | select(.conclusion != "skipped") | "\(.name): \(if .status=="completed" then .conclusion else .status end)"] | join(", "))')"
    status="${now%%|*}"; concl="$(cut -d'|' -f2 <<<"$now")"
    [ "$now" != "$last" ] && say "  run $id: ${now##*|}"
    last="$now"
    [ "$status" = completed ] && break
    [ $SECONDS -lt $DEADLINE ] || still_running "release.yml run $id for v$v (https://github.com/$REPO/actions/runs/$id)"
    sleep $POLL_SECS
  done
  local bad=
  [ "$concl" = success ] || bad="$(gh run view "$id" -R "$REPO" --json jobs \
    --jq '.jobs[] | select(.conclusion != "success" and .conclusion != "skipped") | .name')" || die "cannot read run $id: run the same command again"
  if [ -n "$bad" ] && ! printf '%s\n' "$bad" | grep -qv '^Docs'; then
    warn "release.yml run $id published v$v but did not deploy the docs"
  elif [ "$concl" != success ]; then
    say "release.yml run $id: $concl. Failed steps:"
    gh run view "$id" -R "$REPO" --log-failed 2>/dev/null | tail -n 60 | cut -c1-220 | sed 's/^/  /'
    die "release.yml failed for v$v"
  fi
  [ "$concl" != success ] || ok "release.yml run $id succeeded"
  local notes; notes="$(gh run view "$id" -R "$REPO" --log 2>/dev/null | grep -E 'Could not push Formula|HOMEBREW_TAP_TOKEN is not set|leaving it' | grep -v 'echo ' | sed -e 's/^.*Z //' -e 's/::[a-z]*:://' | sort -u || true)"
  [ -z "$notes" ] || printf '%s\n' "$notes" | sed 's/^/  note  /'
}

# asset X.Y.Z NAME DIR: download one file of a release; 1 if it is not there
asset() {
  local id
  id="$(gh api "repos/$REPO/releases/tags/v$1" --jq ".assets[] | select(.name==\"$2\") | .id")" && [ -n "$id" ] || return 1
  gh api -H 'Accept: application/octet-stream' "repos/$REPO/releases/assets/$id" >"$3/$2"
}

# Download the release tarballs afresh (not from a cache: a deleted release can come back with others), print their directory.
tarballs() {
  local d="$CACHE/v$1"
  rm -rf "$d"; mkdir -p "$d"
  asset "$1" "axiom-v$1-aarch64-apple-darwin.tar.gz" "$d"
  asset "$1" "axiom-v$1-x86_64-unknown-linux-gnu.tar.gz" "$d"
  printf '%s' "$d"
}

# Older tags shipped only axiom. Inspect the tag, not a potentially incomplete archive.
has_axiomatic() {
  file_at "$1" crates/axiom-cli/Cargo.toml | grep -qx 'name = "axiomatic"'
}

cmd_verify() {
  local v; v="$(need_version "${1:-}")"
  fetch
  local rel; rel="$(gh api "repos/$REPO/releases/tags/v$v" 2>/dev/null)" || die "no GitHub release v$v"
  [ "$(jq -r .draft <<<"$rel")" = false ] || warn "release v$v is a draft"
  local d mac linux; d="$(tarballs "$v")"
  mac="axiom-v$v-aarch64-apple-darwin.tar.gz"; linux="axiom-v$v-x86_64-unknown-linux-gnu.tar.gz"
  local want_init; want_init="$(git ls-tree --name-only "refs/tags/v$v" gradle/ | grep -c '\.init\.gradle\.kts$')"
  local commands=(axiom) name
  if has_axiomatic "refs/tags/v$v"; then
    commands+=(axiomatic)
  fi
  local t list
  for t in "$mac" "$linux"; do
    [ -f "$d/$t" ] || die "release v$v lacks $t"
    list="$(tar -tzf "$d/$t")"
    for name in "${commands[@]}"; do
      grep -Fxq "./bin/$name" <<<"$list" || die "$t lacks $name"
    done
    for f in ./libexec/axiom-boot.jar ./libexec/axiom-agent-all.jar ./libexec/axiom-maven.jar; do
      grep -qx "$f" <<<"$list" || die "$t lacks $f"
    done
    grep -qE '^\./libexec/axiom-dsl-.*\.jar$' <<<"$list" || die "$t lacks libexec/axiom-dsl-*.jar"
    [ "$(grep -c '^\./gradle/.*\.init\.gradle\.kts$' <<<"$list")" = "$want_init" ] || die "$t has $(grep -c '^\./gradle/.*\.init\.gradle\.kts$' <<<"$list") init scripts, the tag has $want_init"
    ok "$t $(du -h "$d/$t" | cut -f1 | tr -d ' ') sha256 $(sha256 "$d/$t" | cut -c1-12)… contents complete"
  done
  local host=; case "$(uname -s)-$(uname -m)" in Darwin-arm64) host="$mac" ;; Linux-x86_64) host="$linux" ;; esac
  if [ -n "$host" ]; then
    local x="$CACHE/v$v/extract"; rm -rf "$x"; mkdir -p "$x"; tar -xzf "$d/$host" -C "$x"
    for name in "${commands[@]}"; do
      [ "$(env -u AXIOM_HOME "$x/bin/$name" --version)" = "$name $v" ] || die "$host: wrong $name version"
      [ -f "$(env -u AXIOM_HOME "$x/bin/$name" path build-status-init)" ] || die "$host: init scripts do not resolve"
      ok "$host runs here: $name $v, init scripts resolve"
    done
  fi
  case "$v" in *-*) ok "prerelease: release.yml makes no formula"; say "verified v$v: $(jq -r .html_url <<<"$rel")"; return 0 ;; esac
  for name in "${commands[@]}"; do
    verify_formula "$name"
  done
  say "verified v$v: $(jq -r .html_url <<<"$rel")"
}

# Uses the tag and both archive paths from cmd_verify.
verify_formula() {
  local name="$1"
  local form="$CACHE/v$v/$name.rb" mv
  git show "origin/main:Formula/$name.rb" >"$form" 2>/dev/null || : # first publication may need the attached formula
  mv="$(formula_version <"$form")"
  if [ -n "$mv" ] && [ "$mv" != "$v" ] && [ "$(vmax "$mv" "$v")" = "$mv" ]; then
    warn "maintenance release: Formula/$name.rb stays at the newer $mv (release.yml leaves it, tap skips it)"
    return 0
  fi
  if [ "$(formula_version <"$form")" != "$v" ]; then
    if asset "$v" "$name.rb" "$CACHE/v$v" 2>/dev/null; then
      warn "Formula/$name.rb on main is at ${mv:-missing}; release.yml attached $name.rb instead (main refused the push): open a PR with it"
    else
      die "Formula/$name.rb on main is at $(formula_version <"$form"), not $v, and the release has no $name.rb"
    fi
  fi
  [ "$(formula_version <"$form")" = "$v" ] || die "wrong $name formula version"
  grep -qF "$(sha256 "$d/$mac")" "$form" && grep -qF "$(sha256 "$d/$linux")" "$form" || die "formula sha256 does not match the release tarballs"
  grep -qF "releases/download/v$v/$mac" "$form" && grep -qF "releases/download/v$v/$linux" "$form" || die "formula urls do not point at v$v"
  ok "$name formula $v: urls and sha256 match the release tarballs"
}

cmd_tap() {
  local v; v="$(need_version "${1:-}")" install=0
  [ "${2:-}" = "--install" ] && install=1
  case "$v" in *-*) die "prereleases do not go to the tap" ;; esac
  ( cmd_verify "$v" >/dev/null ) || die "verify $v failed: run scripts/release.sh verify $v"
  # verify downloads into a fresh directory. Only new releases have both formulas.
  if [ -f "$CACHE/v$v/axiomatic.rb" ]; then
    update_formula axiomatic "$v" "$install"
    update_formula axiom "$v" 0
  else
    update_formula axiom "$v" "$install"
  fi
}

update_formula() {
  local name="$1" v="$2" install="$3" fv
  local form="$CACHE/v$v/$name.rb" tap_path="Formula/$name.rb"
  fv="$(formula_version <"$form")"
  if [ "$fv" != "$v" ] && [ "$(vmax "$fv" "$v")" = "$fv" ]; then ok "maintenance release: tap stays at $fv"; return 0; fi
  [ "$fv" = "$v" ] || die "no formula for $v (run verify)"
  local cur sha tapv
  cur="$(gh api "repos/$TAP_REPO/contents/$tap_path" 2>/dev/null || true)"
  sha="$(jq -r '.sha // empty' <<<"$cur")"
  tapv="$(jq -r '.content // empty' <<<"$cur" | base64 -d 2>/dev/null | formula_version || true)"
  if [ -n "$tapv" ] && [ "$(vmax "$tapv" "$v")" != "$v" ]; then die "tap is at $tapv, newer than $v: leaving it"; fi
  if [ "$(jq -r '.content // empty' <<<"$cur" | base64 -d 2>/dev/null)" = "$(cat "$form")" ]; then
    ok "tap already has the $v formula"
  else
    local args=(-X PUT "repos/$TAP_REPO/contents/$tap_path" -f "message=$name $v"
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
  local bv; bv="$(brew info --json=v2 aglose/tap/$name | jq -r '.formulae[0].versions.stable')"
  [ "$bv" = "$v" ] || die "brew sees aglose/tap/$name $bv, not $v"
  run "brew fetch aglose/tap/$name (download + sha256)" brew fetch --force --formula aglose/tap/$name
  if [ $install = 1 ]; then
    if brew list --formula aglose/tap/$name >/dev/null 2>&1; then run "brew upgrade" brew upgrade --formula aglose/tap/$name
    else run "brew install" brew install --formula aglose/tap/$name; fi
    run "brew test" brew test aglose/tap/$name
    ok "installed: $("$(brew --prefix)/bin/$name" --version)"
  fi
  ok "brew: aglose/tap/$name $v"
}

cmd_notes() {
  local v; v="$(need_version "${1:-}")"
  fetch
  local to="origin/main" prev
  git rev-parse -q --verify "refs/tags/v$v" >/dev/null && to="refs/tags/v$v"
  prev="$(prev_tag "$v")"
  local sec; sec="$(changelog_section "$to" "$v")"
  # Links between pages work only on the site
  if [ -n "$sec" ]; then printf '%s\n' "$sec" | sed -E "s~\]\(([a-z0-9-]+)\.md(#[^)]*)?\)~](${DOCS_URL}/\1/\2)~g"; else say "TODO: no ## v$v section in website/pages/changelog.md"; fi
  say ""
  say "### Pull requests"
  git log --first-parent --format='%s' "${prev:+refs/tags/$prev..}$to" | grep -v '^Update Formula/axiom.rb' |
    R="$REPO" perl -pe 's{^(.*) \(#(\d+)\)$}{- $1 ([#$2](https://github.com/$ENV{R}/pull/$2))} or s/^/- /'
  say ""
  say "### Install"
  say '```sh'
  local formula=axiom
  if has_axiomatic "$to"; then formula=axiomatic; fi
  say "brew install aglose/tap/$formula    # or: brew upgrade aglose/tap/$formula"
  say '```'
  if [ -n "$prev" ]; then say ""; say "Full diff: https://github.com/$REPO/compare/$prev...v$v"; fi
}

cmd_publish() {
  local v; v="$(need_version "${1:-}")" file="${2:-}"
  [ -f "$file" ] || die "usage: publish X.Y.Z NOTES_FILE"
  ! grep -q TODO "$file" || die "$file still has TODO"
  privacy_scan "$file"
  gh release edit "v$v" -R "$REPO" --notes-file "$file" --draft=false >/dev/null
  ok "release notes set: https://github.com/$REPO/releases/tag/v$v"
}

cmd_fill_notes() {
  local v body; v="$(need_version "${1:-}")"
  body="$(gh api "repos/$REPO/releases/tags/v$v" --jq '.body // ""')" || die "no GitHub release v$v"
  if [ -n "$body" ]; then ok "release v$v already has notes"; return 0; fi
  cmd_notes "$v" >"$CACHE/notes-v$v.md"
  cmd_publish "$v" "$CACHE/notes-v$v.md"
}

docs_live() {
  local page; page="$(curl -fsSL "$DOCS_URL/changelog/" 2>/dev/null || true)"
  grep -qE "v${1//./\\.}([^0-9.]|$)" <<<"$page"
}

cmd_docs_check() {
  local v i; v="$(need_version "${1:-}")"
  for i in 1 2 3 4 5 6; do
    docs_live "$v" && { ok "$DOCS_URL/changelog/ shows v$v"; return 0; }
    sleep 5
  done
  die "$DOCS_URL/changelog/ does not show v$v after the deploy"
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
  cmd_docs_check "$v"
}

# Stop with 75 (resume) rather than start a step that may not finish inside this invocation's deadline.
time_left() { [ $((DEADLINE - SECONDS)) -ge "$1" ] || still_running "pausing before $2"; }

say_shipped() { say "shipped v$1: https://github.com/$REPO/releases/tag/v$1"; }

cmd_ship() {
  local v; v="$(need_version "${1:-}")" opt="${2:-}"
  say "== tag + release.yml"; cmd_tag "$v"
  time_left 60 verify;    say "== verify"; cmd_verify "$v"
  case "$v" in *-*) say "prerelease: skipping tap and docs"; return 0 ;; esac
  time_left 90 tap;       say "== tap";    cmd_tap "$v" $opt
  say "== notes";          cmd_fill_notes "$v"
  say "== docs"
  if [ "$(last_tag)" != "v$v" ]; then ok "maintenance release: docs stay at $(last_tag)"; say_shipped "$v"; return 0; fi
  if docs_live "$v"; then ok "$DOCS_URL/changelog/ shows v$v"; say_shipped "$v"; return 0; fi
  time_left 150 docs;     ( cmd_docs "$v" ) || warn "docs deploy failed (the release itself is done): scripts/release.sh docs $v"
  say_shipped "$v"
}

cmd="${1:-}"; shift || true
case "$cmd" in
  docs-check) cmd_docs_check "$@" ;;
  fill-notes) cmd_fill_notes "$@" ;;
  survey|bump|check|merge|autotag|tag|wait|verify|tap|notes|publish|docs|ship) "cmd_$cmd" "$@" ;;
  ""|-h|--help|help) sed -n '2,/^set -euo/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//' ;;
  *) die "unknown command: $cmd (scripts/release.sh help)" ;;
esac
