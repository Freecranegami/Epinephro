#!/usr/bin/env bash
# Re-signs a released APK with the private release key, keeping the proof that it follows on from the old public
# debug key, so phones update over their installed copy. Usage: sign_release.sh app.apk
# Needs RELEASE_KEY_B64 (the .p12), RELEASE_KEY_PASS and RELEASE_LINEAGE_B64. With none of them set the APK is left
# as it was built; with only some of them set this fails, so a half-configured key never ships.
set -euo pipefail
apk=$1
have=0
for v in RELEASE_KEY_B64 RELEASE_KEY_PASS RELEASE_LINEAGE_B64; do [ -n "${!v:-}" ] && have=$((have + 1)); done
if [ "$have" = 0 ]; then echo "No release key set: $apk keeps the debug signature."; exit 0; fi
[ "$have" = 3 ] || { echo "::error::Only $have of the 3 release key secrets are set."; exit 1; }

root=$(cd "$(dirname "$0")/.." && pwd)
apksigner=$(ls -d "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
printf '%s' "$RELEASE_KEY_B64" | base64 -d > "$tmp/key.p12"
printf '%s' "$RELEASE_LINEAGE_B64" | base64 -d > "$tmp/lineage"

"$apksigner" sign \
  --ks "$root/app/debug.keystore" --ks-key-alias androiddebugkey --ks-pass pass:android \
  --next-signer --ks "$tmp/key.p12" --ks-key-alias epinephro --ks-pass env:RELEASE_KEY_PASS \
  --lineage "$tmp/lineage" --rotation-min-sdk-version 28 "$apk"

# the APK must verify, and its signer on current Android must be the new key
want=$(keytool -exportcert -keystore "$tmp/key.p12" -storepass:env RELEASE_KEY_PASS -alias epinephro | sha256sum | cut -d' ' -f1)
"$apksigner" verify --print-certs "$apk" | tee "$tmp/certs"
grep -qi "$want" "$tmp/certs" || { echo "::error::$apk is not signed with the release key."; exit 1; }
echo "Signed $apk with the release key."
