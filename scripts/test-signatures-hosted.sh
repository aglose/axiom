#!/usr/bin/env bash
# Checks scripts/verify-results.sh against GitHub's real signing service, with a FILE that WORKFLOW_REF signed for
# COMMIT of REPO in another job. test-merge-check.sh covers the rest of the merge check offline.
set -euo pipefail
: "${FILE:?}" "${COMMIT:?}" "${REPO:?}" "${WORKFLOW_REF:?}"
workflow=${WORKFLOW_REF%%@*}
log=$(mktemp)
trap 'rm -f "$log" "$FILE.altered"' EXIT
accept() { bash scripts/verify-results.sh "$@" > "$log" 2>&1 || { cat "$log"; echo "FAIL: refused $*"; exit 1; }; }
refuse() { # REASON ARG...
  local reason=$1
  shift
  if bash scripts/verify-results.sh "$@" > "$log" 2>&1; then echo "FAIL: accepted $*"; exit 1; fi
  # Refused for this reason, not because the service could not be reached
  grep -qiE -- "$reason" "$log" || { cat "$log"; echo "FAIL: not refused for '$reason'"; exit 1; }
  echo "Refused: $(grep -iE -m 1 -- "$reason" "$log")"
}
accept "$REPO" "$workflow" "$FILE" "$COMMIT"
accept "$REPO" "$WORKFLOW_REF" "$FILE" "$COMMIT"
cp "$FILE" "$FILE.altered"
echo altered >> "$FILE.altered"
refuse 'no attestations found|HTTP 404' "$REPO" "$workflow" "$FILE.altered" "$COMMIT"
refuse SourceRepositoryDigest "$REPO" "$workflow" "$FILE" "${COMMIT:1}$([[ $COMMIT == 0* ]] && echo 1 || echo 0)"
refuse 'full commit SHA' "$REPO" "$workflow" "$FILE" ''
refuse 'does not exist' "$REPO" "$workflow" "$FILE.missing" "$COMMIT"
refuse 'verifying with issuer' "$REPO" "${workflow%/*}/other.yml" "$FILE" "$COMMIT"
refuse 'verifying with issuer' "$REPO" "${workflow%?}" "$FILE" "$COMMIT"
refuse 'verifying with issuer' "$REPO" "$workflow@refs/heads/other" "$FILE" "$COMMIT"
refuse 'verifying with issuer' "$REPO" "${WORKFLOW_REF%?}" "$FILE" "$COMMIT"
# One bad file spoils the group
refuse 'does not exist' "$REPO" "$workflow" "$FILE" "$COMMIT" "$FILE.missing" "$COMMIT"
echo "A signed result is accepted. Altered, replayed, missing and wrongly signed ones are refused."
