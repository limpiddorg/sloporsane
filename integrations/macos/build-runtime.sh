#!/bin/bash
# Prepare the Xcode Copy Files input. No TUI installation or global package changes.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
base="$root/build-ai/macos"
tools="$base/runtime/Helpers"
jobs=${SOS_BUILD_JOBS:-$(sysctl -n hw.ncpu)}
export MACOSX_DEPLOYMENT_TARGET=15.0
export SDKROOT=$(xcrun --sdk macosx --show-sdk-path)
export CC=$(xcrun --find clang) CXX=$(xcrun --find clang++)
export TMPDIR="$base/tmp" CLANG_MODULE_CACHE_PATH="$base/modules"
mkdir -p "$tools" "$TMPDIR"
bash "$root/integrations/macos/prepare-sparkle.sh"

fetch() {
    local url=$1 digest=$2 archive="$base/${1##*/}"
    if [[ ! -f "$archive" ]]; then
        curl --fail --location --retry 2 --proto '=https' -o "$archive.part" "$url"
        mv "$archive.part" "$archive"
    fi
    printf '%s  %s\n' "$digest" "$archive" | shasum -a 256 --check
    tar -xf "$archive" -C "$base"
}

# Homebrew bottles on a newer build host can require a newer OS. Link OpenSSL,
# CPR and yaml-cpp statically, and use the SDK for curl, zlib and libxml2.
ssl=openssl-3.5.10
if [[ ! -f "$base/$ssl/libssl.a" || ! -f "$base/$ssl/libcrypto.a" ]]; then
    fetch "https://github.com/openssl/openssl/releases/download/$ssl/$ssl.tar.gz" \
        809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03
    (cd "$base/$ssl" && ./Configure darwin64-arm64-cc no-shared no-tests no-module --openssldir=/etc/ssl && make -s -j"$jobs" build_libs)
fi
cmake -S "$root" -B "$base/daemon" -DSOS_BUILD_TEXTUAL=OFF -DSOS_BUILD_VOICE=ON -DBUILD_TESTING=OFF \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 -DCMAKE_BUILD_TYPE=Release -DCMAKE_OSX_ARCHITECTURES=arm64 \
    -DCMAKE_OSX_DEPLOYMENT_TARGET=15.0 -DCMAKE_OSX_SYSROOT="$SDKROOT" -DBUILD_SHARED_LIBS=OFF \
    -DCMAKE_DISABLE_FIND_PACKAGE_yaml-cpp=ON -DCMAKE_DISABLE_FIND_PACKAGE_cpr=ON \
    -DCMAKE_DISABLE_FIND_PACKAGE_PkgConfig=ON -DCMAKE_IGNORE_PREFIX_PATH='/opt/homebrew;/usr/local' \
    -DOPENSSL_INCLUDE_DIR="$base/$ssl/include" -DOPENSSL_SSL_LIBRARY="$base/$ssl/libssl.a" \
    -DOPENSSL_CRYPTO_LIBRARY="$base/$ssl/libcrypto.a" -DOPENSSL_USE_STATIC_LIBS=ON \
    -DCURL_LIBRARY="$SDKROOT/usr/lib/libcurl.tbd" -DCURL_INCLUDE_DIR="$SDKROOT/usr/include" \
    -DLIBXML2_LIBRARY="$SDKROOT/usr/lib/libxml2.tbd" -DLIBXML2_INCLUDE_DIR="$SDKROOT/usr/include/libxml2"
cmake --build "$base/daemon" --parallel "$jobs" --target sosd sos-voice
install -m 755 "$base/daemon/bin/sosd" "$base/daemon/bin/sos-voice" "$tools/"

# sosd deliberately removes GIT_* overrides when making snapshots. Git must
# locate its helpers relative to itself, even after the .app has been moved.
git=git-2.56.1
if [[ ! -f "$base/$git/Makefile" ]]; then
    fetch "https://www.kernel.org/pub/software/scm/git/$git.tar.xz" \
        f0b0bf89264b9bd2e1c640363e7529643989da76281600473c50745cd34a607f
fi
make -s -C "$base/$git" -j"$jobs" git git-remote-http RUNTIME_PREFIX=1 gitexecdir=Helpers \
    NO_GETTEXT=1 NO_PERL=1 NO_TCLTK=1 NO_RUST=1 NO_EXPAT=1 USE_HOMEBREW_LIBICONV= \
    NEEDS_GOOD_LIBICONV= CURL_LDFLAGS=-lcurl CURL_CFLAGS= CFLAGS=-O2
install -m 755 "$base/$git/git" "$base/$git/git-remote-http" "$tools/"
ln -sf git-remote-http "$tools/git-remote-https"
for command in upload-pack receive-pack upload-archive; do ln -sf git "$tools/git-$command"; done

rg=ripgrep-15.1.0-aarch64-apple-darwin
if [[ ! -f "$base/$rg/rg" ]]; then
    fetch "https://github.com/BurntSushi/ripgrep/releases/download/15.1.0/$rg.tar.gz" \
        378e973289176ca0c6054054ee7f631a065874a352bf43f0fa60ef079b6ba715
fi
install -m 755 "$base/$rg/rg" "$tools/rg"
for file in "$tools"/*; do
    [[ -L "$file" ]] && continue
    xcrun lipo "$file" -verify_arch arm64
    otool -L "$file" | awk 'NR > 1 && $1 !~ /^\/(usr\/lib|System\/Library)\// {print "Non-system dependency:", $1; bad=1} END {exit bad}'
done

# The sandboxed UI runner can open a folder, but cannot create its Git boundary.
mkdir -p "$base/UIFixture/Sources"
env -i HOME="$base" PATH=/usr/bin:/bin "$tools/git" init --template= -q "$base/UIFixture"
