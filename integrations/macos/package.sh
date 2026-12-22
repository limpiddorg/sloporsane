#!/bin/bash
# The signed path consumes the tested image, never a rebuild from the signing job.
set -euo pipefail
mac=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$mac/../.." && pwd)
base="$root/build-ai/macos"
unsigned="$base/sos-macos-arm64-unsigned.dmg"
release="$root/build-ai/release"
case ${1:-} in
    --unsigned)
        products=${SOS_MAC_PRODUCTS:-"$base/Xcode/Build/Products"}
        test -d "$products/Release/SOS.app" || { echo "Missing $products/Release/SOS.app" >&2; exit 1; }
        output=$unsigned ;;
    --signed)
        : "${SOS_MAC_IDENTITY:?Developer ID Application identity required}"
        : "${SOS_MAC_NOTARY_PROFILE:?notarytool keychain profile required}"
        : "${SOS_MAC_TAG:?Release tag required}" "${SOS_MAC_BUILD:?Build number required}"
        [[ "$SOS_MAC_TAG" =~ ^v([0-9]+\.[0-9]+\.[0-9]+)(-[A-Za-z0-9.-]+)?$ ]]
        version=${BASH_REMATCH[1]}
        [[ "$SOS_MAC_BUILD" =~ ^[1-9][0-9]*$ ]]
        if [[ "$SOS_MAC_TAG" == "v$version" ]]; then
            : "${SOS_MAC_SPARKLE_PUBLIC_KEY:?Sparkle public key required}"
            : "${SOS_MAC_SPARKLE_PRIVATE_KEY:?Sparkle signing key required}"
            [[ "$SOS_MAC_SPARKLE_PUBLIC_KEY" =~ ^[a-zA-Z0-9+/]{43}=$ ]]
            private_key=$SOS_MAC_SPARKLE_PRIVATE_KEY
            unset SOS_MAC_SPARKLE_PRIVATE_KEY
        fi
        output="$release/sos-macos-arm64.dmg" ;;
    *) echo "Usage: bash integrations/macos/package.sh --unsigned | --signed" >&2; exit 2 ;;
esac
mkdir -p "$base" "$(dirname "$output")"
stage=$(mktemp -d "${products:-$base}/package.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
export TMPDIR="$stage"
mkdir "$stage/image" "$stage/feed"
app="$stage/image/SOS.app"
contents="$app/Contents"
plist="$contents/Info.plist"
dmg="$stage/feed/$(basename "$output")"
ln -s /Applications "$stage/image/Applications"

add_resources() {
    local resources="$contents/Resources" licenses="$contents/Resources/Licenses"
    local deps="$base/daemon/_deps" git=git-2.56.1 rg=ripgrep-15.1.0-aarch64-apple-darwin
    mkdir "$licenses"
    cp "$root/LICENSE" "$licenses/SOS.txt"
    cp "$base/sparkle/LICENSE" "$licenses/Sparkle.txt"
    cp "$base/openssl-3.5.10/LICENSE.txt" "$licenses/OpenSSL.txt"
    cp "$deps/asio-src/asio/COPYING" "$licenses/Asio.txt"
    cp "$deps/asio-src/asio/LICENSE_1_0.txt" "$licenses/"
    cp "$deps/nlohmann_json-src/LICENSE.MIT" "$licenses/nlohmann-json.txt"
    cp "$deps/ixwebsocket-src/LICENSE.txt" "$licenses/IXWebSocket.txt"
    for dep in cpr tree_sitter tree_sitter_bash whisper yaml-cpp; do
        cp "$deps/$dep-src/LICENSE" "$licenses/$dep.txt"
    done
    cp "$base/$rg/LICENSE-MIT" "$licenses/ripgrep.txt"
    cp "$base/$git/COPYING" "$licenses/Git.txt"
    cp "$base/$git/sha1dc/LICENSE.txt" "$licenses/sha1dc.txt"
    cp "$base/$git/reftable/LICENSE" "$licenses/reftable.txt"
    # Ship the exact unmodified source and build instructions alongside GPLv2 Git.
    cp "$base/$git.tar.xz" "$licenses/"
    cp "$mac/build-runtime.sh" "$licenses/Git-build-script.txt"
    local icons="$stage/SOS.iconset" size
    mkdir "$icons"
    for size in 16 32 128 256 512; do
        sips -z "$size" "$size" "$resources/sos_buoy.png" --out "$icons/icon_${size}x${size}.png" >/dev/null
        sips -z "$((size*2))" "$((size*2))" "$resources/sos_buoy.png" --out "$icons/icon_${size}x${size}@2x.png" >/dev/null
    done
    iconutil -c icns "$icons" -o "$resources/SOS.icns"
    plutil -insert CFBundleIconFile -string SOS.icns "$plist"
}

sign() { codesign --force --options runtime --timestamp --sign "$SOS_MAC_IDENTITY" "$@"; }
notarize() {
    local options=(--keychain-profile "$SOS_MAC_NOTARY_PROFILE")
    if [[ -n ${SOS_MAC_SIGNING_KEYCHAIN:-} ]]; then options+=(--keychain "$SOS_MAC_SIGNING_KEYCHAIN"); fi
    xcrun notarytool submit "$1" "${options[@]}" --wait --output-format plist > "$stage/notary.plist"
    plutil -p "$stage/notary.plist"
    [[ $(plutil -extract status raw "$stage/notary.plist") == Accepted ]]
    xcrun stapler staple "$2"
    xcrun stapler validate "$2"
}

if [[ "$1" == --unsigned ]]; then
    ditto "$products/Release/SOS.app" "$app"
    add_resources
    # Apple Silicon still needs a local ad-hoc signature after adding resources.
    codesign --force --sign - "$app"
else
    hdiutil attach -nobrowse -readonly -mountpoint "$stage/input" "$unsigned"
    trap 'hdiutil detach "$stage/input"' EXIT
    ditto "$stage/input/SOS.app" "$app"
    hdiutil detach "$stage/input"
    trap 'rm -rf "$stage"' EXIT
    codesign --verify --deep --strict "$app"
    plutil -replace CFBundleShortVersionString -string "$version" "$plist"
    plutil -replace CFBundleVersion -string "$SOS_MAC_BUILD" "$plist"
    if [[ "$SOS_MAC_TAG" == "v$version" ]]; then
        plutil -insert SUFeedURL -string https://github.com/limpiddorg/sloporsane/releases/latest/download/sos-macos-appcast.xml "$plist"
        plutil -insert SUPublicEDKey -string "$SOS_MAC_SPARKLE_PUBLIC_KEY" "$plist"
    fi
    for helper in "$contents/Helpers/"*; do
        [[ -L "$helper" ]] || sign "$helper"
    done
    framework="$contents/Frameworks/Sparkle.framework"
    nested="$framework/Versions/B"
    sign "$nested/XPCServices/Installer.xpc"
    sign --preserve-metadata=entitlements "$nested/XPCServices/Downloader.xpc"
    sign "$nested/Autoupdate"
    sign "$nested/Updater.app"
    sign "$framework"
    sign --entitlements "$mac/SOS.entitlements" "$app"
    codesign --verify --deep --strict "$app"
    ditto -c -k --keepParent "$app" "$stage/SOS.zip"
    notarize "$stage/SOS.zip" "$app"
fi
codesign --verify --deep --strict "$app"
hdiutil create -quiet -volname SOS -fs HFS+ -srcfolder "$stage/image" -format UDZO "$dmg"
if [[ "$1" == --signed ]]; then
    codesign --timestamp --sign "$SOS_MAC_IDENTITY" "$dmg"
    notarize "$dmg" "$dmg"
    if [[ "$SOS_MAC_TAG" == "v$version" ]]; then
        feed="$stage/feed/sos-macos-appcast.xml"
        prefix="https://github.com/limpiddorg/sloporsane/releases/download/$SOS_MAC_TAG/"
        printf '%s\n' "$private_key" | "$base/sparkle/bin/generate_appcast" --ed-key-file - \
            --maximum-deltas 0 --download-url-prefix "$prefix" -o "$feed" "$stage/feed"
        grep -Fq "$prefix$(basename "$dmg")" "$feed"
        grep -Fq 'sparkle:edSignature=' "$feed"
        grep -Fq '<!-- sparkle-signatures:' "$feed"
        grep -Fq '<sparkle:bundleIdentifier>org.limpidd.sos.mac</sparkle:bundleIdentifier>' "$feed"
        mv "$feed" "$release/"
    fi
fi
mv "$dmg" "$output"
printf 'Image: %s\n' "$output"
