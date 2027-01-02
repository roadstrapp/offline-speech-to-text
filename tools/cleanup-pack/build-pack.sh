#!/usr/bin/env bash
# Package the pinned model data and notices. Executable code stays in the signed APK.
set -euo pipefail

if [[ $# != 2 ]]; then
    printf 'Usage: %s MODEL_DIR OUTPUT_DIR\n' "$0" >&2
    exit 2
fi
model=$(realpath -- "$1")
output=$(realpath -m -- "$2")
script_dir=$(cd -- "$(dirname -- "$0")" && pwd)
app=$(cd -- "$script_dir/../.." && pwd)
mkdir -p -- "$output"
python3 -I "$script_dir/assemble.py" "$model" "$app/cleanup-preview-native" "$app/cleanup-tagger" "$output"
