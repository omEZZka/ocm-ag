#!/usr/bin/env bash
# Registers the single ocm-ag signing key as repository secrets.
# Usage: bash scripts/setup-signing.sh <owner>/<repo> [path/to/ocmag-release.jks]
set -euo pipefail

REPO="${1:?usage: setup-signing.sh <owner>/<repo> [keystore.jks]}"
KS="${2:-ocmag-release.jks}"

[ -f "$KS" ] || { echo "keystore not found: $KS" >&2; exit 1; }
command -v gh >/dev/null || { echo "gh CLI is required" >&2; exit 1; }

read -r -s -p "Keystore password: " PASS; echo
ALIAS="$(keytool -list -keystore "$KS" -storepass "$PASS" | sed -n 's/^\([^,]*\),.*/\1/p' | head -n1)"
ALIAS="${ALIAS:-ocmag}"

base64 -w0 "$KS" | gh secret set KEYSTORE_BASE64 --repo "$REPO"
gh secret set KEYSTORE_PASSWORD --repo "$REPO" --body "$PASS"
gh secret set KEYSTORE_ALIAS --repo "$REPO" --body "$ALIAS"
echo "OK: $REPO will sign every build with $ALIAS"
keytool -list -v -keystore "$KS" -storepass "$PASS" | grep -E "SHA1:" || true
