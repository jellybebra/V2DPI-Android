#!/bin/sh
set -eu
cd "$(dirname "$0")/../engine"
out="../app/build/generated/engine"
export CGO_ENABLED=0 GOOS=android
for target in "${@:-arm64-v8a}"; do
 case "$target" in
  arm64-v8a) export GOARCH=arm64 ;;
  x86_64) export GOARCH=amd64 ;;
  *) echo "Unsupported ABI $target" >&2; exit 1 ;;
 esac
 mkdir -p "$out/$target"
 go build -mod=readonly -buildvcs=false -trimpath -tags with_gvisor,with_utls -ldflags="-s -w -buildid=" -o "$out/$target/libv2dpi.so" .
done
