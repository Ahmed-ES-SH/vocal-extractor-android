#!/usr/bin/env bash
# Downloads the Kim Vocal 2 model (for the desktop tests; the app downloads it by itself)
# and checks its SHA-256.  Usage: tools/fetch_model.sh [target-dir]
set -euo pipefail
dir="${1:-models}"
mkdir -p "$dir"
url="https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/Kim_Vocal_2.onnx"
sha="ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b"
curl -L --fail -o "$dir/Kim_Vocal_2.onnx" "$url"
echo "$sha  $dir/Kim_Vocal_2.onnx" | sha256sum -c -
