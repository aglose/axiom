#!/usr/bin/env bash
# Succeeds if the expected workflow signed every file for its commit. Called by action.yml before anything reads the
# files. The certificate, the signature and the transparency log are checked by GitHub's own client.
#   verify-results.sh OWNER/REPO SIGNER_WORKFLOW FILE COMMIT [FILE COMMIT]...
set -euo pipefail
repo=$1 signer=$2
shift 2
[[ $# -gt 0 && $(($# % 2)) == 0 ]] || { echo "Pass one commit for every file."; exit 1; }
# gh before 2.103 compares only the start of a --signer-workflow: axiom.yml@refs/heads/main also let main-2 pass, and
# axiom.yml let axiom.yml-2.yml pass
identity="${GITHUB_SERVER_URL:-https://github.com}/$signer"
if [[ "$signer" == *@* ]]; then
  policy=(--cert-identity "$identity")
else
  policy=(--cert-identity-regex "^$(LC_ALL=C sed 's/[^[:alnum:]_/-]/\\&/g' <<<"$identity")@")
fi
while [[ $# -gt 0 ]]; do
  [[ -f "$1" ]] || { echo "$1 does not exist. Its pull request has no signed result."; exit 1; }
  # gh does not check an empty digest at all
  [[ "$2" =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ ]] || { echo "'$2' is not a full commit SHA."; exit 1; }
  gh attestation verify --repo "$repo" "${policy[@]}" --source-digest "$2" -- "$1" || {
    echo "$1 is not a result that $signer signed for commit $2 of $repo."
    exit 1
  }
  shift 2
done
