#!/bin/bash
# Inspect the actual mounted bytes. Developer tools here are verifier inputs only.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
case ${1:-} in
    --unsigned) dmg="$root/build-ai/macos/sos-macos-arm64-unsigned.dmg" ;;
    --signed) dmg="$root/build-ai/release/sos-macos-arm64.dmg" ;;
    *) echo "Expected --unsigned or --signed" >&2; exit 2 ;;
esac
stage=$(mktemp -d "$root/build-ai/macos/verify.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
hdiutil verify -quiet "$dmg"
hdiutil attach -nobrowse -readonly -mountpoint "$stage/SOS" "$dmg"
trap 'hdiutil detach "$stage/SOS" && rm -rf "$stage"' EXIT
[[ $(readlink "$stage/SOS/Applications") == /Applications ]]
app="$stage/SOS/SOS.app"
contents="$app/Contents"
plist="$contents/Info.plist"
helpers="$contents/Helpers"
codesign --verify --deep --strict "$app"
[[ $(plutil -extract CFBundleIdentifier raw "$plist") == org.limpidd.sos.mac ]]
for key in SUVerifyUpdateBeforeExtraction SURequireSignedFeed SURequireFeedBundleIdentifier; do
    [[ $(plutil -extract "$key" raw "$plist") == true ]]
done
[[ $(plutil -extract SUSignedFeedFailureExpirationInterval raw "$plist") == 0 ]]
if [[ "$1" == --signed ]]; then
    xcrun stapler validate "$dmg"
    xcrun stapler validate "$app"
    spctl --assess --type open --context context:primary-signature --verbose=2 "$dmg"
    spctl --assess --type execute --verbose=2 "$app"
else
    if plutil -extract SUFeedURL raw "$plist" >/dev/null 2>&1 || plutil -extract SUPublicEDKey raw "$plist" >/dev/null 2>&1; then
        echo 'A development image must not contain update credentials or a feed URL.' >&2
        exit 1
    fi
fi
for file in SOS.icns sos_buoy.png dm_sans.ttf dm_sans_italic.ttf dm-sans-OFL.txt whisper.json viewer.js \
        logo-white.png logomark-{white,black}.png ascii-waves.webp session_{anchor,hand}.png job_{success,torn}.png \
        Licenses/{Git,Sparkle,SOS,whisper,ripgrep}.txt; do
    test -s "$contents/Resources/$file"
done
for tool in sosd sos-voice git git-remote-http git-remote-https git-upload-pack git-receive-pack git-upload-archive rg; do
    test -x "$helpers/$tool"
done
framework="$contents/Frameworks/Sparkle.framework/Versions/B"
for binary in "$contents/MacOS/SOS" "$helpers/"* "$framework/"{Sparkle,Autoupdate,Updater.app/Contents/MacOS/Updater} \
        "$framework"/XPCServices/*.xpc/Contents/MacOS/*; do
    [[ -L "$binary" ]] && continue
    xcrun lipo "$binary" -verify_arch arm64
    otool -arch arm64 -L "$binary" | awk '
        NR > 1 && $1 !~ /^\/(usr\/lib|System\/Library)\// && $1 != "@rpath/Sparkle.framework/Versions/B/Sparkle" {
            print "Unexpected dependency:", $1; bad=1
        }
        END {exit bad}'
done
otool -l "$contents/MacOS/SOS" | grep -F 'path @executable_path/../Frameworks ' >/dev/null
# A clean PATH prevents accidental fallback to the developer tools or Homebrew.
mkdir "$stage/clean home"
env -i HOME="$stage/clean home" PATH="$helpers" /bin/bash -ec '
    cd "$HOME"
    git init --template= -q
    echo searchable > sample
    git add sample
    git -c user.name=SOS -c user.email=test@localhost commit -qm Baseline
    git worktree add --detach copy
    rg --no-ignore -q searchable copy
'
