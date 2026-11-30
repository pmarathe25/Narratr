#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 ]]; then
  printf 'Usage: %s <Hexagon-capable clang> <qemu-hexagon>\n' "$0" >&2
  exit 2
fi
root=$(cd -- "$(dirname -- "$0")/.." && pwd)
test_dir=$(mktemp -d)
trap 'rm -rf -- "$test_dir"' EXIT
source_dir="$root/app/src/main/cpp/hexagon"

"$1" --target=hexagon-unknown-none-elf -mcpu=hexagonv68 -O3 \
  -ffreestanding -fno-stack-protector -fuse-ld=lld -static -nostdlib \
  -I"$source_dir" "$source_dir/waveform_skel.c" "$root/app/src/test/cpp/hexagon_waveform_test.c" \
  -o "$test_dir/waveform-test"

for cpu in v68 v73; do
  "$2" -cpu "$cpu" "$test_dir/waveform-test"
  printf 'Hexagon %s matched the scalar reference for 4,160 windows\n' "$cpu"
done
