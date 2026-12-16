#!/usr/bin/env bash
# Build the optional AI cleanup download: native runtime plus pinned model files.
# The APK never contains these files; it pins the resulting archive by SHA-256.
set -euo pipefail

usage() {
    printf 'Usage: %s MODEL_DIR ANDROID_NDK_DIR OUTPUT_DIR\n' "$0" >&2
    printf '  MODEL_DIR contains the extracted cleanup-v3 files from the pinned Hex release.\n' >&2
    exit 2
}
[[ $# == 3 ]] || usage
model=$(realpath -- "$1")
ndk=$(realpath -- "$2")
output=$(realpath -m -- "$3")
script_dir=$(cd -- "$(dirname -- "$0")" && pwd)
app=$(cd -- "$script_dir/../.." && pwd)
crate="$app/cleanup-preview-native"
mkdir -p -- "$output"

export ANDROID_NDK_HOME="$ndk" ANDROID_NDK_ROOT="$ndk" ANDROID_NDK="$ndk"
export CARGO_TARGET_DIR="$output/rust"
cargo_home=${CARGO_HOME:-$HOME/.cargo}
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix=$app=/ostt --remap-path-prefix=$cargo_home=/cargo"
(cd -- "$crate" && cargo ndk -t arm64-v8a -P 26 -o "$output/jni" build --release --locked)

python3 -I "$script_dir/assemble.py" \
    "$output/jni/arm64-v8a/libostt_cleanup_preview.so" "$model" "$crate" "$app/cleanup-tagger" "$output"
