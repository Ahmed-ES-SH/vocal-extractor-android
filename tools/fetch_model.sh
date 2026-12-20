#!/usr/bin/env bash
# Downloads the Kim Vocal 2 model and the quick model, UVR-MDX-NET 3 (for the desktop tests;
# the app downloads them by itself) and checks their SHA-256.  Usage: tools/fetch_model.sh [target-dir]
set -euo pipefail
dir="${1:-models}"
mkdir -p "$dir"
base="https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models"
fetch() {
  curl -L --fail -o "$dir/$1" "$base/$1"
  echo "$2  $dir/$1" | sha256sum -c -
}
fetch Kim_Vocal_2.onnx ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b
fetch UVR_MDXNET_3_9662.onnx e02220e80d8253f4c2209f8924298b2b686bbdf2868b788ff5500fb9bd94aadc
