// Emit exact output bytes from a deterministic Granite 5 attention graph.
// check-repack.sh compares this against the pinned upstream implementation.
#include "granite_conformer/shaw_attn.h"
#include "ggml-cpu.h"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

using namespace transcribe::granite_conformer;

static void check(int frames, int batch = 1) {
    constexpr int width = 128, hidden = 1024, heads = 8;
    const int blocks = (frames + width - 1) / width;
    const int pad = blocks * width - frames;
    auto * ctx = ggml_init({128 << 20, nullptr, false});
    assert(ctx);
    std::mt19937 rng(43);
    auto fill = [&](float * p, int64_t n) {
        while (n--) *p++ = (int(rng() % 4096) - 2048) / 65536.f;
    };
    auto weights = [&](int rows) {
        auto * w = ggml_new_tensor_2d(ctx, GGML_TYPE_Q8_0, hidden, rows);
        std::vector<float> f(ggml_nelements(w));
        fill(f.data(), f.size());
        const auto size = ggml_quantize_chunk(w->type, f.data(), w->data, 0, rows, hidden, nullptr);
        assert(size == ggml_nbytes(w));
        return w;
    };
    ShawAttnWeights w;
    w.norm_attn_w = ggml_set_f32(ggml_new_tensor_1d(ctx, GGML_TYPE_F32, hidden), 1.f);
    w.attn_q_w = weights(hidden);
    w.attn_kv_w = weights(2 * hidden);
    w.attn_out_w = weights(hidden);
    w.attn_rel_pos_emb = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, hidden / heads, 2 * width - 1);
    auto * x = ggml_new_tensor_3d(ctx, GGML_TYPE_F32, hidden, frames, batch);
    for (auto * t : {x, w.attn_rel_pos_emb}) fill(ggml_get_data_f32(t), ggml_nelements(t));
    auto * rows = ggml_new_tensor_1d(ctx, GGML_TYPE_I32, 2 * width - 1);
    for (int i = 0; i < rows->ne[0]; ++i) ggml_set_i32_1d(rows, i, 2 * width - 2 - i);
    auto * zeros = pad ? ggml_set_zero(ggml_new_tensor_3d(ctx, GGML_TYPE_F32, hidden, pad, batch)) : nullptr;
    auto * mask = ggml_new_tensor_3d(ctx, GGML_TYPE_F32, width, width, blocks * batch);
    for (int i = 0; i < ggml_nelements(mask); ++i) {
        const int key = (i / (width * width) % blocks) * width + i % width;
        ggml_get_data_f32(mask)[i] = key < frames ? 0.f : -1e30f;
    }
    auto * y = shaw_block_attn(ctx, x, zeros, nullptr, mask, w, heads, hidden / heads,
                              width, blocks, frames, 1e-5f, rows);
    assert(y && ggml_are_same_shape(x, y));
    auto * graph = ggml_new_graph(ctx);
    ggml_build_forward_expand(graph, y);
    const auto status = ggml_graph_compute_with_ctx(ctx, graph, 2);
    assert(status == GGML_STATUS_SUCCESS);
    auto * output = ggml_get_data_f32(y);
    bool nonzero = false;
    for (int i = 0; i < ggml_nelements(y); ++i) {
        assert(std::isfinite(output[i]));
        nonzero |= output[i] != 0.f;
    }
    assert(nonzero);
    if (std::fwrite(output, 1, ggml_nbytes(y), stdout) != ggml_nbytes(y)) std::abort();
    ggml_free(ctx);
}

int main() {
    for (int n : {1, 15, 16, 17, 33, 111, 112, 124, 125, 127, 128, 129, 132, 133, 223, 224, 225, 256}) check(n);
    check(33, 2);
}
