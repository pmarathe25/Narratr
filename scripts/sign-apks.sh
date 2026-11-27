#!/usr/bin/env bash
set -euo pipefail

# Sign one Gradle release variant, using its output metadata to check the tag and ABI set.
tag=${1:?Expected version tag, unsigned APK directory and output directory}
inputs=${2:?Missing unsigned APK directory}
output=${3:?Missing output directory}
: "${KEYSTORE_PATH:?Set KEYSTORE_PATH to the release keystore}"
: "${KEY_ALIAS:?Set KEY_ALIAS to the release key alias}"
: "${STORE_PASSWORD:?Set STORE_PASSWORD to the keystore password}"
: "${KEY_PASSWORD:?Set KEY_PASSWORD to the key password}"
build_tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
metadata="$inputs/output-metadata.json"
if [[ ! "$tag" =~ ^v[0-9]+(\.[0-9]+)+$ ]]; then
  echo "Expected a stable version tag such as v1.0." >&2
  exit 1
fi
jq -e --arg version "${tag#v}" '
  .applicationId == "dev.narratr" and .variantName == "release" and
  (.elements | length == 5 and all(.[]; .versionName == $version))
' "$metadata" >/dev/null || { echo "Release metadata does not match $tag." >&2; exit 1; }
mkdir -p "$output"
for abi in universal arm64-v8a armeabi-v7a x86 x86_64; do
  filename=$(jq -er --arg abi "$abi" '
    [.elements[] | select(
      (.type == "UNIVERSAL" and .filters == [] and $abi == "universal") or
      .filters == [{"filterType": "ABI", "value": $abi}]
    )] | select(length == 1) | .[0].outputFile
  ' "$metadata")
  [[ "$filename" == "$(basename "$filename")" ]]
  apk="$output/Narratr-$tag-$abi.apk"
  "$build_tools/zipalign" -c -P 16 4 "$inputs/$filename"
  "$build_tools/apksigner" sign --ks "$KEYSTORE_PATH" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass env:STORE_PASSWORD --key-pass env:KEY_PASSWORD --v4-signing-enabled false \
    --out "$apk" "$inputs/$filename"
  "$build_tools/apksigner" verify --verbose --print-certs "$apk"
  "$build_tools/zipalign" -c -P 16 4 "$apk"
done
(cd "$output" && sha256sum "Narratr-$tag-"{universal,arm64-v8a,armeabi-v7a,x86,x86_64}.apk > SHA256SUMS)
