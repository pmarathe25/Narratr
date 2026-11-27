#!/usr/bin/env bash
set -euo pipefail

tag=${1:?Expected a version tag and directory of signed APKs}
release_dir=${2:?Missing APK directory}
tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
expected_signer=$(cat .github/release-signer.sha256)
source_commit=$(git rev-parse HEAD)
[[ "$tag" =~ ^v[0-9]+(\.[0-9]+)+$ ]]
[[ "$expected_signer" =~ ^[a-f0-9]{64}$ ]]

cd "$release_dir"
files=()
for abi in universal arm64-v8a armeabi-v7a x86 x86_64; do
  apk="Narratr-$tag-$abi.apk"
  certs=$("$tools/apksigner" verify --print-certs "$apk")
  signers=$(sed -nE 's/^Signer #[0-9]+ certificate SHA-256 digest: //p' <<< "$certs")
  [[ "$signers" == "$expected_signer" ]] || { echo "Unexpected signing certificate in $apk" >&2; exit 1; }
  "$tools/zipalign" -c -P 16 4 "$apk"
  vcs=$(unzip -p "$apk" META-INF/version-control-info.textproto)
  grep -Fxq "  revision: \"$source_commit\"" <<< "$vcs" || { echo "Unexpected source revision in $apk" >&2; exit 1; }
  badging=$("$tools/aapt" dump badging "$apk")
  package=$(sed -n '/^package: /p' <<< "$badging")
  [[ "$package" == "package: name='dev.narratr' "* && "$package" == *" versionName='${tag#v}' "* ]] || {
    echo "Unexpected package or version in $apk" >&2; exit 1;
  }
  expected_abis="$abi"
  if [[ "$abi" == universal ]]; then expected_abis='arm64-v8a armeabi-v7a x86 x86_64'; fi
  actual_abis=$(unzip -Z1 "$apk" | sed -nE 's|^lib/([^/]+)/libnarratr_mp3\.so$|\1|p' | LC_ALL=C sort | paste -sd ' ' -)
  [[ "$actual_abis" == "$expected_abis" ]] || { echo "Unexpected native libraries in $apk" >&2; exit 1; }
  files+=("$apk")
done
sha256sum "${files[@]}" > SHA256SUMS
