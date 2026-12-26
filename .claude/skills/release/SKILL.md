---
name: release
description: Cut an Axiomatic release end to end - version bump, changelog, local CI-equivalent build and tarball check, PR merge, annotated tag, release.yml tarballs, both Homebrew formulas and the aglose/homebrew-tap updates, release notes and the docs site. Use when the owner says "release", "cut a release", "ship X.Y.Z", "publish the release" or "update the tap".
---

# Axiomatic release

All git, gh, brew and build plumbing is in `scripts/release.sh`. Run its commands rather than composing your own,
and read only their output. It is short by design: long logs go to `$TMPDIR/axiom-release/*.log`, and only a
failing command prints its tail. `scripts/release.sh help` lists the commands. Every step re-checks what is
already done, so re-running one is safe. **Exit 75 means still running: run the same command again** in the
foreground (10-minute timeout). Never end the turn while a release run is in progress.

**Merging the version bump is the release.** When CI passes on the merge commit, `release.yml` tags it, publishes the
tarballs, the formula, the tap and the notes, and deploys the docs. So merge a bump only when the owner asked for a
release, and nothing else until the tag is there: the first commit with the new version that passes CI is what gets
released. Everything here works from a cloud session: it cannot push tags or edit releases, and does not need to.

Rules:
- Only the noreply email `7216340+aglose@users.noreply.github.com` goes into anything pushed. The script tags,
  merges and writes to the tap with it. GitHub refuses pushes whose commits carry the private email. Worktrees
  inherit it from this clone's config; a fresh clone needs `git config user.email <noreply>`.
- Change `main` only through a squash-merged PR, with `merge N`: it waits for CI and scans the diff for personal
  emails, which `gh pr merge` does not. Branch protection blocks force pushes and deletion, not direct pushes.
- Other sessions can share the checkout. Work in a worktree (`git worktree add .claude/worktrees/release-X.Y.Z
  -b release-X.Y.Z origin/main`). Never switch branches or reset the shared checkout.
- Do not name a branch `vX.Y.Z`: it collides with the tag. The script always uses full `refs/tags/` names.

## 1. Survey
```bash
scripts/release.sh survey
```
It shows:
- the last tag and the versions on main;
- the tap version, and whether the last release has notes and a changelog entry;
- the CI state of main;
- the commits since the tag and the open PRs.

If nothing is on main since the last tag and no PR is ready, say so and stop.

## 2. Version
Pick X.Y.Z with semver from the commits: new features or flags → minor; fixes only → patch. Below 1.0 a
breaking change is a minor bump, and the report says so. If the work sits in an open PR, bump on that PR's branch
(in its worktree), or merge it first and release with a version-only PR: both work with squash merges. Otherwise bump in a fresh `release-X.Y.Z` worktree off `origin/main`:
```bash
scripts/release.sh bump patch|minor|X.Y.Z
```
The script sets these in the worktree:
- `Cargo.toml`, `main.rs` `VERSION` and `docs-site.py` `VERSION`;
- the "latest release" references in `README.md` and `website/pages/*.md` (the changelog's old entries are left
  alone);
- `ACTION_RELEASE` in `action.yml` and the release that `.github/workflows/promote.yml` calls, by tag. All of them are
  one release, because they share the format of the cached baseline. `scripts/check-distribution.py` fails if they
  differ, in CI and before tagging. Until the tag is out, `promote.yml` on main names a tag that does not exist yet:
  consumers use it from a tag, so only a release that stops halfway matters;
- a `## vX.Y.Z` stub with TODO lines at the top of `website/pages/changelog.md`.

It then lists the other mentions of the old version. Change only those that mean "the latest release". Leave
"vA.B.C or newer" and feature-introduced notes alone.

## 3. Changelog
Replace the stub's TODO lines in `website/pages/changelog.md`:
- a `### headline` line;
- one bullet per change, with a **bold lead**, saying what changed, what it fixes and any measured numbers.

Match the existing entries. Do not invent numbers. Base it on the
commits or PR description (`git log --first-parent vLAST..HEAD`, `gh api repos/aglose/axiomatic/pulls/N --jq .body`), reading code only where a
commit message is unclear. This section also becomes the GitHub release notes.

## 4. Check, PR, merge
```bash
scripts/release.sh check          # versions agree, changelog done, Gradle tests + shadow JAR, cargo, promotion test, host tarball
```
`check` takes about 90 s warm. On failure fix it and re-run. Then:
1. Commit with the noreply email and push the branch.
2. Open the PR. For a version-only PR the title is "Release vX.Y.Z: headline"; otherwise the PR's own title,
   prefixed "vX.Y.Z: ".
3. Run:
```bash
scripts/release.sh merge N        # waits for the CI checks, privacy-scans the diff, squash-merges as noreply
```
**Stop** and ask if a check fails for a reason you cannot fix or the diff touches secrets or `release.yml`
unexpectedly.

## 5. Ship
```bash
scripts/release.sh ship X.Y.Z     # add --install to also brew upgrade + brew test here
```
It runs these steps, each of which can also be run alone. Where `release.yml` has already done the work, they only
check it:
1. `tag`: checks that `origin/main` carries X.Y.Z and its changelog, and that its whole CI run passed, the macOS
   and Linux binaries included. Then it waits for `release.yml` to push the annotated tag `vX.Y.Z` (`autotag`). If
   the macOS job was cancelled because no runner was free, re-run the failed jobs of that CI run: the tag follows.
2. `wait`: watches `release.yml`. It compiles nothing: it packages the jars and the macOS arm64 and Linux musl
   binaries that the commit's CI run on main built, tested and kept (`scripts/release-bundle.sh`), and commits
   `Formula/axiomatic.rb` and `Formula/axiom.rb` to main and, with the `HOMEBREW_TAP_TOKEN` secret, to `aglose/homebrew-tap`.
3. `verify`: checks both tarballs' contents and sha256, runs the one for this machine (macOS arm64 or Linux
   x86_64), and checks that both formulas' URLs and hashes match.
4. `tap`: compares both formulas in the tap and updates them if `release.yml` could not. Where there is a `brew`, it runs
   `brew fetch` from the tap.
5. `notes`: publishes the changelog section, the PR list and the install line if the release has no notes.
6. `docs`: checks that the live changelog shows vX.Y.Z. If not, it deploys from here, which needs a Firebase login
   (`scripts/docs-site.py --deploy`). Without one, run the Docs workflow again on GitHub. Its first lines say how its
   access to Firebase is set up. A docs failure only warns.

On exit 75, run `ship X.Y.Z` again: it resumes. **Stop** if `release.yml` fails. The script prints the failing log
tail. If a job stopped halfway, re-running it is safe. Otherwise fix it through a PR. A published tag stays where it
is: release the fix as the next patch version. Only the owner can remove an unpublished tag, from a computer:
`gh release delete vX.Y.Z`, `git push origin :refs/tags/vX.Y.Z`.

A prerelease (`X.Y.Z-rc1`) gets tarballs and notes only: no formula, tap or docs. A maintenance release of an older
line (0.3.6 after 0.4.0) needs its tag pushed from a computer (`git push origin vX.Y.Z`), and leaves the formula, tap and docs at the newer version, on purpose.

If `verify` warns that main refused the formula push, open a PR with both attached formulas
under `Formula/`. `tap` already used those files.

## 6. Report
Report:
- the version and the release URL;
- the PR merged;
- the tarball hashes, as `verify` printed them;
- the tap and brew result;
- whether the docs site updated;
- anything not verified: the tarball for the other system is only checked for contents, not run.

Remove the worktrees you made: `git worktree remove`.
