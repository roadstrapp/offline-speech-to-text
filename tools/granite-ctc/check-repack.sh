#!/usr/bin/env bash
# Linux host regression check for the two packed CPU encoder formats.
# Set TRANSCRIBE_HOST_LIB to the static lib directory from a CPU-only host
# build of the pinned transcribe.cpp to compare full attention outputs too.
# Set REPEATS=20 for a counterbalanced timing comparison of the pack step alone.
set -euo pipefail

here=$(cd -- "$(dirname -- "$0")" && pwd)
name=transcribe-cpp-sys-0.5.2
cache=${CARGO_HOME:-$HOME/.cargo}/registry/cache
archive=( "$cache"/*/"$name.crate" )
expected=$(sed -n 's/^expected_checksum=//p' "$here/native-archive.sh")
printf '%s  %s\n' "$expected" "${archive[0]}" | sha256sum --check
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
tar -xf "${archive[0]}" -C "$work"
source="$work/$name"
ggml="$source/ggml"
for version in original patched; do
    if [[ $version == patched ]]; then
        patch --batch --fuzz=0 -p1 -d "$source" < "$here/observer.patch"
        patch --batch --fuzz=0 -p1 -d "$source" < "$here/encoder.patch"
    fi
    # Link just the tested packers so host CPU dispatch can't skip the ARM layouts.
    "${CXX:-clang++}" -std=c++17 -O3 -DNDEBUG -ffunction-sections -fdata-sections \
        -fvisibility=hidden -Wl,--gc-sections -DGGML_USE_CPU_REPACK \
        -I"$ggml"/{src,src/ggml-cpu,include} "$ggml/src/ggml-cpu/repack.cpp" \
        "$here/check-repack.cpp" -o "$work/$version"
    if [[ -n ${TRANSCRIBE_HOST_LIB:-} ]]; then
        "${CXX:-clang++}" -std=c++17 -O2 -UNDEBUG -I"$source"/{include,src,ggml/include} \
            "$here/check-attention.cpp" "$source/src/granite_conformer/shaw_attn.cpp" \
            -L"$TRANSCRIBE_HOST_LIB" -Wl,--start-group -ltranscribe -lggml -lggml-cpu -lggml-base \
            -Wl,--end-group -pthread -ldl -o "$work/attention-$version"
        "$work/attention-$version" > "$work/attention-$version.bin"
    fi
done
if [[ -n ${TRANSCRIBE_HOST_LIB:-} ]]; then
    cmp "$work/attention-original.bin" "$work/attention-patched.bin"
    echo 'Granite 5 attention output bytes match across padding boundaries and batches.'
fi
compare() {
    for version in "$@"; do
        echo "$version" >&2
        "$work/$version" "${REPEATS:-1}" > "$work/$version.bin"
    done
    cmp "$work/original.bin" "$work/patched.bin"
}
compare original patched
if [[ ${REPEATS:-1} -gt 1 ]]; then compare patched original; fi
echo 'Packed encoder bytes match for Q8_0 and Q4_K at both interleave widths.'
