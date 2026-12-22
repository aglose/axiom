---
name: release
description: Cut an Axiom release end to end - version bump, changelog, local CI-equivalent build and tarball check, PR merge, annotated tag, release.yml tarballs, Formula/axiom.rb, the aglose/homebrew-tap formula, release notes and the docs site. Use when the owner says "release", "cut a release", "ship X.Y.Z", "publish the release" or "update the tap".
---

# Axiom release

All git, gh, brew and build plumbing is in `scripts/release.sh`. Run its commands rather than composing your own,
and read only their output. It is short by design: long logs go to `$TMPDIR/axiom-release/*.log`, and only a
failing command prints its tail. `scripts/release.sh help` lists the commands. Every step re-checks what is
already done, so re-running one is safe. **Exit 75 means still running: run the same command again** in the
foreground (10-minute timeout). Never end the turn while a release run is in progress.

Rules:
- Only the noreply email `7216340+aglose@users.noreply.github.com` goes into anything pushed. The script tags,
  merges and writes to the tap with it. GitHub refuses pushes whose commits carry the private email. Worktrees
  inherit it from this clone's config; a fresh clone needs `git config user.email <noreply>`.
- Change `main` only through a squash-merged PR, with `merge N`: it waits for CI and scans the diff for personal
  emails, which `gh pr merge` does not. Branch protection blocks force pushes and deletion, not direct pushes.
- Other sessions share `/Users/aglose/axiom`. Work in a worktree (`git worktree add .claude/worktrees/release-X.Y.Z
  -b release-X.Y.Z origin/main`). Never switch branches or reset the shared checkout.
- Do not name a branch `vX.Y.Z`: it collides with the tag. The script always uses full `refs/tags/` names.

## 1. Survey
```bash
scripts/release.sh survey
```
It shows:
- the last tag and the versions on main;
- the tap version, and whether the last release has notes and a changelog entry;
- whether `HOMEBREW_TAP_TOKEN` is set;
- the CI state of main;
- the commits since the tag and the open PRs.

If nothing is on main since the last tag and no PR is ready, say so and stop.

## 2. Version
Pick X.Y.Z with semver from the commits: new features or flags → minor; fixes only → patch. Below 1.0 a
breaking change is a minor bump, and the report says so. If the work sits in an open PR, bump on that PR's branch
(in its worktree). Otherwise bump in a fresh `release-X.Y.Z` worktree off `origin/main`:
```bash
scripts/release.sh bump patch|minor|X.Y.Z
```
The script sets these in the worktree:
- `Cargo.toml`, `main.rs` `VERSION` and `docs-site.py` `VERSION`;
- the "latest release" references in `README.md`, `website/pages/*.md` and the `action.yml` default (the
  changelog's old entries are left alone);
- a `## vX.Y.Z` stub with TODO lines at the top of `website/pages/changelog.md`.

It then lists the other mentions of the old version. Change only those that mean "the latest release". Leave
"vA.B.C or newer" and feature-introduced notes alone.

## 3. Changelog
Replace the stub's TODO lines in `website/pages/changelog.md`:
- a `### headline` line;
- one bullet per change, with a **bold lead**, saying what changed, what it fixes and any measured numbers.

Match the existing entries. Do not invent numbers. Base it on the
commits or PR description (`git log --first-parent vLAST..HEAD`, `gh pr view N`), reading code only where a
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
It runs these steps, each of which can also be run alone:
1. `tag`: checks that `origin/main` carries X.Y.Z and its changelog, and that its whole CI run passed, the macOS
   and Linux binaries included. A head with
   only formula or docs commits on top of a passing commit also counts; GitHub runs no CI on the bot's formula
   commits. It then pushes the annotated tag `vX.Y.Z` ("Release vX.Y.Z").
2. `wait`: watches `release.yml`, which takes under a minute. It compiles nothing: it packages the jars and the
   macOS arm64 and Linux musl binaries that the commit's CI run on main built, tested and kept, publishes both
   tarballs and commits `Formula/axiom.rb` to main (`scripts/release-bundle.sh`). If there is no such run (a tag
   off main, artifacts past their 90 days, CI not finished) it runs all of `ci.yml` for the tag first.
3. `verify`: checks both tarballs' contents and sha256, runs the macOS binary's `--version` here, and checks
   that the formula's URLs and hashes match.
4. `tap`: writes the formula to `aglose/homebrew-tap` via the contents API (message "axiom X.Y.Z", noreply
   author), then runs `brew fetch` from the tap. Only `HOMEBREW_TAP_TOKEN` would let `release.yml` do this
   itself, and that secret is not set.
5. `notes`: if the release has none, publishes the changelog section, the PR list and the install line.
6. `docs`: deploys the docs site from the tag (`scripts/docs-site.py --deploy`, Firebase `axiom-ci`) and
   checks that the live changelog shows vX.Y.Z. A docs failure only warns.

On exit 75, run `ship X.Y.Z` again: it resumes. **Stop** if `release.yml` fails. The script prints the failing log
tail. Fix it through a PR. Move the tag only after the fix is on main, and tell the owner you are moving an
unpublished tag: `gh release delete vX.Y.Z`, `git push origin :refs/tags/vX.Y.Z`, `git tag -d vX.Y.Z`, then
`ship` again.

A prerelease (`X.Y.Z-rc1`) gets tarballs only: no formula, tap or docs. A maintenance release of an older line
(0.3.6 after 0.4.0) leaves the formula and tap at the newer version, on purpose.

If `verify` warns that main refused the formula push, open a PR with the release's `axiom.rb` as
`Formula/axiom.rb`. `tap` already used that file.

## 6. Report
Report:
- the version and the release URL;
- the PR merged;
- the tarball hashes, as `verify` printed them;
- the tap and brew result;
- whether the docs site updated;
- anything not verified: the Linux tarball is only checked for contents, not run.

Remove the worktrees you made: `git worktree remove`.
