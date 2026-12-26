#!/usr/bin/env bash
# Builds the prebuilt libraries in src/main/resources/native/cipher-lanes from cipher_lanes.c.
#   ./build.sh          both Linux libraries, in Docker; the bytes depend on nothing but the source and the Dockerfile
#   ./build.sh check    builds them again and compares them with the ones in the repository
#   ./build.sh macos    the one for Macs with an arm64 CPU, with the clang of this Mac (its bytes depend on the version of Xcode)
# The Linux libraries need no other library, not even libc, so there is no lowest version of glibc and they run with musl as well.
# The builder is a container of its own, because its image can run the compiler for the other CPU, too. It is removed at the end.
set -euo pipefail
cd "$(dirname "$0")"
OUT=$(cd ../../resources && pwd)/native/cipher-lanes

both() {
  B=cipher-lanes-$$
  trap 'docker buildx rm "$B" >/dev/null; rm -rf "$T"' EXIT
  docker buildx create --name "$B" --driver docker-container --driver-opt image=moby/buildkit:v0.25.1 >/dev/null
  docker buildx build --builder "$B" --platform linux/amd64,linux/arm64 --no-cache --provenance=false --output "type=local,dest=$T/out" .
  for a in amd64:x86_64 arm64:aarch64; do
    mkdir -p "$1/linux-${a#*:}"
    install -m 644 "$T/out/linux_${a%:*}/libcipherlanes.so" "$1/linux-${a#*:}/libcipherlanes.so"
  done
}
T=$(mktemp -d)
case "${1:-linux}" in
  linux) both "$OUT" ;;
  check) both "$T/new"
    for a in linux-x86_64 linux-aarch64; do cmp "$T/new/$a/libcipherlanes.so" "$OUT/$a/libcipherlanes.so" && echo "$a: same bytes"; done ;;
  macos) mkdir -p "$OUT/macos-aarch64"
    clang -std=gnu11 -O3 -shared -arch arm64 -mmacosx-version-min=11.0 -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter -Wno-unknown-pragmas -Werror \
      -install_name libcipherlanes.dylib -Wl,-x -o "$OUT/macos-aarch64/libcipherlanes.dylib" cipher_lanes.c ;;
  *) sed -n 2,7p "$0"; exit 2 ;;
esac
