#!/usr/bin/env bash
set -euo pipefail

usage() {
    printf 'Usage: %s stage|verify OUTPUT_ROOT Armv8|Dotprod ANDROID_NDK_DIR [CRATE_ARCHIVE]\n' "$0" >&2
    exit 2
}

[[ $# == 4 || $# == 5 ]] || usage
mode=$1
output=$(realpath -m -- "$2")
variant=$3
ndk=$(realpath -- "$4")
archive=${5:--}
script_dir=$(cd -- "$(dirname -- "$0")" && pwd)
app=$(cd -- "$script_dir/../.." && pwd)
patch_file="$script_dir/observer.patch"
rumble_patch="$script_dir/rumble-controls.patch"
nano_patch="$script_dir/nano-terms.patch"
version=0.6.0
name="transcribe-cpp-sys-$version"
expected_checksum=7f20aca77f01e07a7080ee850286b03518e65514b7478348287d2c7a7c69473e
patches=("$patch_file" "$rumble_patch" "$nano_patch")

case "$variant" in
    Armv8) arm_arch=armv8-a ;;
    Dotprod) arm_arch=armv8.2-a+dotprod+fp16; patches+=("$script_dir/encoder.patch") ;;
    *) usage ;;
esac
patch_checksum=$(cat -- "${patches[@]}" | sha256sum | cut -d' ' -f1)
ndk_revision=$(sed -n 's/^Pkg.Revision[[:blank:]]*=[[:blank:]]*//p' "$ndk/source.properties")
[[ -n $ndk_revision ]] || usage

locked_checksum=$(awk -v wanted="$version" '
    /^\[\[package\]\]/ { target=0; matching_version=0 }
    /^name = "transcribe-cpp-sys"$/ { target=1 }
    target && $0 == "version = \"" wanted "\"" { matching_version=1 }
    target && matching_version && /^checksum = / { gsub(/"/, "", $3); print $3 }
' "$app/Cargo.lock")
if [[ $locked_checksum != "$expected_checksum" ]]; then
    printf 'Granite observer expects the locked %s registry archive.\n' "$name" >&2
    exit 1
fi

prefix="$output/$variant"
manifest_names=(lib/libtranscribe.a lib/libggml.a lib/libggml-base.a lib/libggml-cpu.a lib/transcribe-link.json)
inputs() {
    printf 'crate=%s\ncrate_sha256=%s\npatch_sha256=%s\nndk=%s\nabi=arm64-v8a\nplatform=26\narch=%s\n' \
        "$name" "$expected_checksum" "$patch_checksum" "$ndk_revision" "$arm_arch"
}
archive_hashes() {
    (cd -- "$prefix" && sha256sum -- "${manifest_names[@]}")
}
verify() {
    inputs | cmp - "$prefix/granite-ctc-inputs.txt"
    archive_hashes | cmp - "$prefix/granite-ctc-archives.sha256"
}

case "$mode" in
    verify) verify; exit ;;
    stage) ;;
    *) usage ;;
esac

find_archive() {
    local candidate actual
    local cargo_cache="${CARGO_HOME:-$HOME/.cargo}/registry/cache"
    shopt -s nullglob
    for candidate in "$cargo_cache"/*/"$name.crate"; do
        actual=$(sha256sum -- "$candidate" | cut -d' ' -f1)
        if [[ $actual == "$expected_checksum" ]]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}
if [[ $archive == - ]]; then
    if ! archive=$(find_archive); then
        cargo fetch --locked --target aarch64-linux-android --manifest-path "$app/Cargo.toml"
        archive=$(find_archive)
    fi
fi
printf '%s  %s\n' "$expected_checksum" "$archive" | sha256sum --check

# Work stays under the Gradle build directory and is isolated by architecture.
# Retain a separate CMake cache when either the source patch or NDK changes.
work="$output/work/$variant/$patch_checksum/$ndk_revision"
source="$work/$name"
mkdir -p -- "$work"
if [[ ! -d $source ]]; then
    tar -xf "$archive" -C "$work"
fi
for patch_file in "${patches[@]}"; do
    if patch --batch --forward --dry-run --fuzz=0 -p1 -d "$source" < "$patch_file" >/dev/null 2>&1; then
        patch --batch --forward --fuzz=0 -p1 -d "$source" < "$patch_file"
    elif ! patch --batch --reverse --dry-run --fuzz=0 -p1 -d "$source" < "$patch_file" >/dev/null 2>&1; then
        printf 'Could not apply the pinned observer patch to %s.\n' "$source" >&2
        exit 1
    fi
done

cmake -S "$source" -B "$work/build" \
    "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
    "-DGGML_CPU_ARM_ARCH=$arm_arch" -DGGML_CPU_REPACK=ON -DCMAKE_BUILD_TYPE=Release \
    "-DCMAKE_INSTALL_PREFIX=$prefix" -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DTRANSCRIBE_INSTALL=ON -DTRANSCRIBE_BUILD_TESTS=OFF -DTRANSCRIBE_BUILD_EXAMPLES=OFF \
    -DTRANSCRIBE_BUILD_TOOLS=OFF -DTRANSCRIBE_BUILD_SHARED=OFF \
    -DTRANSCRIBE_USE_OPENMP=OFF -DTRANSCRIBE_USE_SYSTEM_BLAS=OFF
cmake --build "$work/build" --target install --parallel "${OSTT_CTC_BUILD_JOBS:-3}"
inputs > "$prefix/granite-ctc-inputs.txt"
archive_hashes > "$prefix/granite-ctc-archives.sha256"
verify
