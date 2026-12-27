#!/bin/sh
# Check the actual route seen by a separate client on a dedicated emulator.
# No change to device settings, VPN configuration or persistent app data.
set -eu
cd "$(dirname "$0")/.."
case "${1:-}" in
    emulator-[0-9]*) export ANDROID_SERIAL="$1" ;;
    *) echo "Pass an ARM64 Android emulator serial from adb devices" >&2; exit 1 ;;
esac
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
: "${ANDROID_HOME:?Set ANDROID_HOME}"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
localdir="$(mktemp -d "${TMPDIR:-/tmp}/v2dpi-route.XXXXXXXX")"
remote=""
cleanup() {
    if [ -n "$remote" ]; then
        adb shell rm -f "$remote/probe.jar"
        adb shell rmdir "$remote"
    fi
    rm -f "$localdir/RouteCheck.class" "$localdir/probe.jar"
    rmdir "$localdir"
}
trap cleanup EXIT
javac --release 11 -d "$localdir" scripts/RouteCheck.java
"$ANDROID_HOME/build-tools/36.0.0/d8" --min-api 33 --lib "$platform" \
    --output "$localdir/probe.jar" "$localdir/RouteCheck.class"
candidate="$(adb shell mktemp -d /data/local/tmp/v2dpi-route.XXXXXXXX | tr -d '\r')"
case "$candidate" in
    /data/local/tmp/v2dpi-route.????????) remote="$candidate" ;;
    *) exit 1 ;;
esac
adb push "$localdir/probe.jar" "$remote/probe.jar" >/dev/null
adb shell -T "CLASSPATH=$remote/probe.jar app_process /system/bin RouteCheck"
