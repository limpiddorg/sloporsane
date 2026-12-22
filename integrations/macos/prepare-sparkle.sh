#!/bin/bash
# The framework and the feed-signing tools must come from the same Sparkle release.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
base="$root/build-ai/macos"
version=2.11.0
archive="$base/Sparkle-$version.tar.xz"
mkdir -p "$base/sparkle"
if [[ ! -f "$archive" ]]; then
    curl --fail --location --retry 2 --proto '=https' -o "$archive.part" \
        "https://github.com/sparkle-project/Sparkle/releases/download/$version/Sparkle-$version.tar.xz"
    mv "$archive.part" "$archive"
fi
printf '%s  %s\n' 34940e60a4f8a0b1c3bcbb8a6ecc15a0708b55d0b667e9a3bfc732df354bb89e "$archive" | shasum -a 256 --check
tar -xf "$archive" -C "$base/sparkle"
