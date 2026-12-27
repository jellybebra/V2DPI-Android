#!/bin/sh
# Use a private, persistent signing identity outside the project. Never commit it.
set -eu
cd "$(dirname "$0")/.."
tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/36.0.0"
identity="${V2DPI_SIGNING_DIR:-$HOME/.local/share/V2DPI-Android}"
output="${1:-app/build/outputs/apk/release/V2DPI-Android-arm64.apk}"
if [ ! -r "$identity/release.p12" ] || [ ! -r "$identity/password" ]; then
    echo "Missing signing key in $identity. See README.md." >&2
    exit 1
fi
# Compose can infer different stability flags when only a subset of files
# is compiled. Keep incremental compilation for development builds only.
./gradlew -Pkotlin.incremental=false :app:assembleRelease
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
if [ "$output" = "--github" ]; then
    version=$("$tools/aapt2" dump badging "$unsigned" |
        sed -nE "s/^package: name='app[.]v2dpi[.]mobile' .*versionName='([0-9]+[.][0-9]+[.][0-9]+)'.*/\1/p")
    test -n "$version" || { echo "Unexpected release package or version" >&2; exit 1; }
    dir="app/build/outputs/github/v$version"
    mkdir -p "$dir"
    output="$dir/V2DPI-Android-$version-arm64.apk"
fi
"$tools/zipalign" -c -P 16 4 "$unsigned"
"$tools/apksigner" sign --ks "$identity/release.p12" --ks-key-alias v2dpi-android \
    --ks-pass "file:$identity/password" --v4-signing-enabled false --out "$output" "$unsigned"
"$tools/apksigner" verify --verbose "$output"
"$tools/zipalign" -c -P 16 4 "$output"
if [ "${1:-}" = "--github" ]; then
    (
        cd "$dir"
        if command -v shasum >/dev/null 2>&1; then
            shasum -a 256 "${output##*/}" > SHA256SUMS
        else
            sha256sum "${output##*/}" > SHA256SUMS
        fi
    )
    echo "$dir/SHA256SUMS"
fi
echo "$output"
