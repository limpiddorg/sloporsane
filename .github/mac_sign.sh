#!/bin/bash
# Only run in the protected macos-release environment on a fresh hosted runner.
set -euo pipefail
: "${MAC_CERTIFICATE_BASE64:?}" "${MAC_CERTIFICATE_PASSWORD:?}" "${MAC_NOTARY_KEY_BASE64:?}"
: "${MAC_NOTARY_KEY_ID:?}" "${MAC_NOTARY_ISSUER:?}"
umask 077
tmp=$(mktemp -d "$RUNNER_TEMP/sos-sign.XXXXXXXX")
keychain="$tmp/signing.keychain-db"
password=$(openssl rand -hex 32)
cleanup() {
    security delete-keychain "$keychain" || true
    rm -rf "$tmp"
}
trap cleanup EXIT
security create-keychain -p "$password" "$keychain"
security set-keychain-settings -lut 3600 "$keychain"
security unlock-keychain -p "$password" "$keychain"
security list-keychains -d user -s "$keychain"
security default-keychain -d user -s "$keychain"
printf '%s' "$MAC_CERTIFICATE_BASE64" | base64 -D > "$tmp/certificate.p12"
security import "$tmp/certificate.p12" -k "$keychain" -P "$MAC_CERTIFICATE_PASSWORD" -T /usr/bin/codesign
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$password" "$keychain" >/dev/null
printf '%s' "$MAC_NOTARY_KEY_BASE64" | base64 -D > "$tmp/AuthKey.p8"
unset MAC_CERTIFICATE_BASE64 MAC_CERTIFICATE_PASSWORD MAC_NOTARY_KEY_BASE64
export SOS_MAC_NOTARY_PROFILE=sos-notarization
xcrun notarytool store-credentials "$SOS_MAC_NOTARY_PROFILE" --key "$tmp/AuthKey.p8" \
    --key-id "$MAC_NOTARY_KEY_ID" --issuer "$MAC_NOTARY_ISSUER" --keychain "$keychain"
rm "$tmp/certificate.p12" "$tmp/AuthKey.p8"
export SOS_MAC_SIGNING_KEYCHAIN=$keychain
bash integrations/macos/package.sh --signed
