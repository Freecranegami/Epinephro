#!/usr/bin/env bash
# Run this once on YOUR OWN device (Termux on a phone, or a computer). It makes the private release key, links it to
# the old debug key, and stores it in the repository's GitHub Actions secrets. The key never goes into the repository.
#   Termux:  pkg install openjdk-17 apksigner gh && gh auth login
set -euo pipefail
repo=Freecranegami/Epinephro
dir=${1:-$HOME/epinephro-key}
for c in keytool apksigner gh curl base64; do command -v "$c" >/dev/null || { echo "Missing: $c"; exit 1; }; done
gh auth status >/dev/null || { echo "Run 'gh auth login' first."; exit 1; }
umask 077
mkdir -p "$dir"; cd "$dir"
[ ! -e epinephro.p12 ] || { echo "$dir/epinephro.p12 already exists. Not replacing a key that may be in use."; exit 1; }
curl -fsSL -o debug.keystore "https://github.com/$repo/raw/main/app/debug.keystore"

read -rsp "New key password (8 or more characters): " KP; echo
read -rsp "Same password again: " again; echo
[ "$KP" = "$again" ] && [ "${#KP}" -ge 8 ] || { echo "The passwords differ or are too short."; exit 1; }
export KP

keytool -genkeypair -keystore epinephro.p12 -storetype PKCS12 -alias epinephro -keyalg RSA -keysize 4096 \
  -validity 10000 -dname "CN=Epinephro" -storepass:env KP -keypass:env KP
apksigner rotate --out epinephro.lineage \
  --old-signer --ks debug.keystore --ks-key-alias androiddebugkey --ks-pass pass:android \
  --new-signer --ks epinephro.p12 --ks-key-alias epinephro --ks-pass env:KP

base64 epinephro.p12 | tr -d '\n' | gh secret set RELEASE_KEY_B64 -R "$repo"
base64 epinephro.lineage | tr -d '\n' | gh secret set RELEASE_LINEAGE_B64 -R "$repo"
printf '%s' "$KP" | gh secret set RELEASE_KEY_PASS -R "$repo"

echo
echo "Done. SHA-256 of the new certificate (Google asks for this when you register the app):"
keytool -list -v -keystore epinephro.p12 -storepass:env KP -alias epinephro | grep 'SHA256:'
echo
echo "NOW BACK UP, in two places that are not this device:"
echo "  $dir/epinephro.p12"
echo "  $dir/epinephro.lineage"
echo "  and the password. Without them no further update can be shipped."
