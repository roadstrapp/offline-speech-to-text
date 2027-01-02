#include "repack.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <type_traits>
#include <vector>

// The only external ggml calls in these CPU layout functions.
int64_t ggml_nrows(const ggml_tensor * t) { return t->ne[1] * t->ne[2] * t->ne[3]; }
void ggml_abort(const char *, int, const char *, ...) { std::abort(); }

namespace ggml::cpu::repack {
template <typename B, int64_t Size, int64_t N>
int repack(ggml_tensor *, const void *, size_t);
template <> int repack<block_q4_K, 4, 8>(ggml_tensor *, const void *, size_t);
template <> int repack<block_q4_K, 8, 8>(ggml_tensor *, const void *, size_t);
template <> int repack<block_q8_0, 4, 4>(ggml_tensor *, const void *, size_t);
template <> int repack<block_q8_0, 8, 4>(ggml_tensor *, const void *, size_t);
}

template <typename B, int64_t Size, int64_t N>
void check(ggml_type type, int block, int cols, int rows, int repeats) {
    const size_t count = size_t(cols / block) * rows;
    std::vector<B> input(count);
    using Packed = std::conditional_t<std::is_same_v<B, block_q8_0>, block_q8_0x4, block_q4_Kx8>;
    static_assert(sizeof(Packed) == N * sizeof(B));
    std::vector<Packed> packed(count / N);
    const auto bytes = count * sizeof(B);
    std::mt19937 random(cols * rows + Size);
    for (size_t i = 0; i < bytes; ++i)
        reinterpret_cast<unsigned char *>(input.data())[i] = random();
    ggml_tensor t{};
    t.type = type;
    t.ne[0] = cols;
    t.ne[1] = rows;
    t.ne[2] = t.ne[3] = 1;
    t.data = packed.data();

    auto start = std::chrono::steady_clock::now();
    for (int i = 0; i < repeats; ++i) {
        if (ggml::cpu::repack::repack<B, Size, N>(&t, input.data(), bytes) != 0)
            std::abort();
    }
    const auto seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - start);
    std::fprintf(stderr, "%s width=%d cols=%d rows=%d reps=%d bytes=%zu time_ms=%.3f\n",
                 type == GGML_TYPE_Q8_0 ? "Q8_0" : "Q4_K", int(Size), cols, rows, repeats,
                 bytes, seconds.count() * 1000);
    if (std::fwrite(packed.data(), 1, bytes, stdout) != bytes) std::abort();
}

int main(int argc, char ** argv) {
    const int n = argc > 1 ? std::atoi(argv[1]) : 1;
    if (n < 1) return 2;
    // Boundaries, odd block counts, and encoder matrices in both orientations.
    check<block_q8_0, 4, 4>(GGML_TYPE_Q8_0, QK8_0, 32, 4, 1);
    check<block_q4_K, 4, 8>(GGML_TYPE_Q4_K, QK_K, 256, 8, 1);
    check<block_q8_0, 8, 4>(GGML_TYPE_Q8_0, QK8_0, 96, 12, 1);
    check<block_q4_K, 8, 8>(GGML_TYPE_Q4_K, QK_K, 768, 24, 1);
    check<block_q8_0, 4, 4>(GGML_TYPE_Q8_0, QK8_0, 1024, 4096, n);
    check<block_q8_0, 4, 4>(GGML_TYPE_Q8_0, QK8_0, 4096, 1024, n);
    check<block_q4_K, 4, 8>(GGML_TYPE_Q4_K, QK_K, 1280, 5120, n);
    check<block_q4_K, 4, 8>(GGML_TYPE_Q4_K, QK_K, 5120, 1280, n);
    check<block_q8_0, 8, 4>(GGML_TYPE_Q8_0, QK8_0, 1024, 1024, n);
    check<block_q4_K, 8, 8>(GGML_TYPE_Q4_K, QK_K, 1280, 1280, n);
}
