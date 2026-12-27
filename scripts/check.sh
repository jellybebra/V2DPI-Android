#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
(
    cd engine
    go mod verify
    go vet -tags with_utls,with_gvisor ./...
    go test -mod=readonly -race -tags with_utls,with_gvisor ./...
)
./gradlew :app:testDebugUnitTest :app:lintRelease
if [ "$#" -eq 0 ]; then exit 0; fi
case "$1" in
    emulator-[0-9]*) export ANDROID_SERIAL="$1" ;;
    *) echo "Pass a specific ARM64 emulator serial from adb devices" >&2; exit 1 ;;
esac
test "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" = arm64-v8a
if [ ! -s app/build/engine-fixtures/19.json ]; then
    ./gradlew :app:testDebugUnitTest --rerun
fi
temp="$(adb shell mktemp -d /data/local/tmp/v2dpi-check.XXXXXXXX | tr -d '\r')"
case "$temp" in /data/local/tmp/v2dpi-check.????????) ;; *) exit 1 ;; esac
trap 'adb shell rm -f "$temp/engine" "$temp/tests"; adb shell rmdir "$temp"' EXIT
adb push app/build/generated/engine/arm64-v8a/libv2dpi.so "$temp/engine"
adb shell chmod 700 "$temp/engine"
for i in 0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19; do
    file="app/build/engine-fixtures/$i.json"
    printf 'Config %s ' "$i"
    adb shell -T "$temp/engine check" < "$file"
done

# Run the transport tests on Android too. The local TLS peers are started
# inside the test process and never depend on an external subscription.
(
    cd engine
    CGO_ENABLED=0 GOOS=android GOARCH=arm64 go test -mod=readonly -c -buildvcs=false -trimpath \
        -tags with_gvisor,with_utls -ldflags="-s -w -buildid=" -o ../app/build/engine-tests .
)
adb push app/build/engine-tests "$temp/tests"
adb shell chmod 700 "$temp/tests"
adb shell -T "cd $temp && TMPDIR=$temp ./tests -test.timeout=90s"
