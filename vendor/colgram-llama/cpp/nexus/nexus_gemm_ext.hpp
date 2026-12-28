#pragma once
/*
 * Pure-NEXUS v40.0 CHRONOS Extended Quantized GEMM/GEMV, Pre-Quantized Activations,
 * Zero-RAM Gate-First Sparse SwiGLU, Non-Temporal Prefetch & Q6_K HEAD v2 Certified Top-K
 *
 * Zero llama.cpp / ggml dependency. Supports exact GGML GGUF tensor layouts:
 *   F32 (0), F16 (1), Q4_0 (2), Q4_1 (3), Q8_0 (8), Q2_K (10), Q3_K (11),
 *   Q4_K (12), Q5_K (13), Q6_K (14), IQ4_XS (23), BF16 (30)
 */

#include <atomic>
#include <cstdint>
#include <cstddef>
#include <string>
#include <vector>

namespace nexus::ops {

enum QuantType : int32_t {
    QT_F32    = 0,
    QT_F16    = 1,
    QT_Q4_0   = 2,
    QT_Q4_1   = 3,
    QT_Q8_0   = 8,
    QT_Q2_K   = 10,
    QT_Q3_K   = 11,
    QT_Q4_K   = 12,
    QT_Q5_K   = 13,
    QT_Q6_K   = 14,
    QT_IQ4_XS = 23,
    QT_BF16   = 30
};

// Reusable 32-element block activation buffer for Q4_0 / Q4_1 / Q8_0 dots.
// sum_x[row * nb + b] stores sum(x[i]) per block (exact Q4_1 min term m * sum_x).
// sum_q8[row * nb + b] stores 8 * sum(qs[i]) per block (exact Q4_0 -8 zero-point correction).
struct ActQ8_0Buf {
    uint32_t M = 0;
    uint32_t cols = 0;
    uint32_t nb = 0;
    std::vector<float> d;          // [M * nb]
    std::vector<float> sum_x;      // [M * nb]
    std::vector<int32_t> sum_q8;   // [M * nb]
    std::vector<int8_t> qs;        // [M * nb * 32]
    void release() noexcept {
        M = 0; cols = 0; nb = 0;
        std::vector<float>().swap(d);
        std::vector<float>().swap(sum_x);
        std::vector<int32_t>().swap(sum_q8);
        std::vector<int8_t>().swap(qs);
    }
};

// Exact GGML block_q8_K layout for Q4_K / Q5_K / Q6_K dots (256-element superblocks).
struct ActQ8_KBlock {
    float   d = 0.0f;
    int8_t  qs[256] = {};
    int16_t bsums[16] = {};
};

// Block-major [nb][M] packed Q8_K activation buffer cached inside ActQ8_KBuf for zero-overhead M>=4 reuse.
struct PackedActQ8_K {
    uint32_t M = 0;
    uint32_t nb = 0;
    bool valid = false;
    std::vector<int8_t> qs;     // [nb][M][256]
    std::vector<float> d;       // [nb][M]
    std::vector<int16_t> bsums; // [nb][M][16]
    void release() noexcept {
        M = 0; nb = 0; valid = false;
        std::vector<int8_t>().swap(qs);
        std::vector<float>().swap(d);
        std::vector<int16_t>().swap(bsums);
    }
};

struct ActQ8_KBuf {
    uint32_t M = 0;
    uint32_t cols = 0;
    uint32_t nb = 0;
    std::vector<ActQ8_KBlock> blocks; // [M * nb]
    mutable PackedActQ8_K packed;
    void release() noexcept {
        M = 0; cols = 0; nb = 0;
        std::vector<ActQ8_KBlock>().swap(blocks);
        packed.release();
    }
};

// Exact Q6_K NEXUS-HEAD v2 Certified Top-K index (Cauchy-Schwarz low-rank + 16-group residual norms).
// Shrinks 398 MB Q6_K LM head scan per token to ~12-20 MB Stage-1 + exact Stage-2 survivors (bit-exact Top-K!).
struct Q6KHeadIndex {
    static constexpr uint32_t kNumGroups = 16u;
    uint64_t model_hash = 0;
    uint32_t vocab_size = 0;
    uint32_t cols = 0;
    uint32_t rank = 0;
    std::vector<float>    vt_f32;          // [rank * cols] FP64-orthonormal basis
    std::vector<int8_t>   u_q8;            // [vocab_size * rank]
    std::vector<uint16_t> u_scale_f16;     // [vocab_size]
    std::vector<uint16_t> du_l2_f16;       // [vocab_size] round-up FP16 quantization error norm
    std::vector<uint16_t> res_l2_g16_f16;  // [vocab_size * 16] round-up FP16 residual group norms

    void release() noexcept {
        model_hash = 0; vocab_size = 0; cols = 0; rank = 0;
        std::vector<float>().swap(vt_f32);
        std::vector<int8_t>().swap(u_q8);
        std::vector<uint16_t>().swap(u_scale_f16);
        std::vector<uint16_t>().swap(du_l2_f16);
        std::vector<uint16_t>().swap(res_l2_g16_f16);
    }
    size_t memory_bytes() const noexcept {
        return vt_f32.size() * 4u + u_q8.size() + u_scale_f16.size() * 2u
             + du_l2_f16.size() * 2u + res_l2_g16_f16.size() * 2u;
    }
};

struct HeadTopKCandidate {
    int32_t id = -1;
    float logit = -1e38f;
};

struct HeadTopKStats {
    uint32_t total_rows = 0;
    uint32_t evaluated_rows = 0;
    bool used_fallback = false;
};

bool build_q6k_head_index(
    const void* w_q6k,
    uint32_t vocab_size,
    uint32_t cols,
    uint32_t rank,
    uint64_t model_hash,
    Q6KHeadIndex& out,
    const std::atomic<bool>* cancel_flag = nullptr
);
bool save_q6k_head_index(const Q6KHeadIndex& idx, const std::string& path);
bool load_q6k_head_index(const std::string& path, uint64_t expected_hash, uint32_t expected_v, uint32_t expected_cols, Q6KHeadIndex& out);

// Penalty-aware mathematically exact Top-K over Q6_K LM head.
// penalized_ids / penalized_deltas define exact negative logit shifts (delta >= 0 -> logit -= delta)
// OR multiplicative repeat penalties evaluated accurately on all penalized_ids before Stage-2 pruning.
// Returns top k_out sorted descending by penalized score.
bool eval_q6k_head_certified_topk(
    const Q6KHeadIndex& idx,
    const void* w_q6k,
    const float* x_f32,
    uint32_t k_out,
    const int32_t* penalized_ids,
    uint32_t n_penalized,
    float (*penalty_fn)(void* ctx, int32_t token_id, float raw_logit),
    void* penalty_ctx,
    std::vector<HeadTopKCandidate>& out_topk,
    HeadTopKStats* stats = nullptr
);

uint64_t row_bytes(int32_t qtype, uint32_t cols) noexcept;
bool is_supported_qtype(int32_t qtype) noexcept;
bool needs_q8_0(int32_t qtype) noexcept;
bool needs_q8_k(int32_t qtype) noexcept;

float fp16_to_f32_scalar(uint16_t h) noexcept;
uint16_t f32_to_fp16_scalar(float f) noexcept;

void quantize_act_q8_0(const float* x_f32, uint32_t M, uint32_t cols, ActQ8_0Buf& out);
void quantize_act_q8_k(const float* x_f32, uint32_t M, uint32_t cols, ActQ8_KBuf& out);

// Single row dequantization (token_embd lookup, norms, biases, small F32/F16 tensors).
bool dequant_row_f32(int32_t qtype, const void* w, uint64_t row, uint32_t cols, float* dst) noexcept;
bool dequant_tensor_f32(int32_t qtype, const void* w, uint64_t n_elems, float* dst) noexcept;

// Compute Y[M, rows] = X[M, cols] @ W[rows, cols]^T.
// Uses pre-quantized x_q8 / x_q8k when non-null and matching (M, cols), otherwise quantizes internally.
bool matmul_prequant(
    int32_t qtype,
    const void* w,
    uint32_t rows,
    uint32_t cols,
    const float* x_f32,
    const ActQ8_0Buf* x_q8,
    const ActQ8_KBuf* x_q8k,
    float* y_f32,
    uint32_t M,
    bool dynamic_steal = false
);

// Fused H[M, inter] = silu(X[M, hidden] @ W_gate^T) * (X[M, hidden] @ W_up^T)
// Single parallel dispatch — gate-first activation-sparse Q4_0 W_up skip for M==1 decode!
bool fused_gate_up_swiglu(
    int32_t qtype_gate,
    const void* w_gate,
    int32_t qtype_up,
    const void* w_up,
    uint32_t inter,
    uint32_t hidden,
    const float* x_f32,
    const ActQ8_0Buf* x_q8,
    const ActQ8_KBuf* x_q8k,
    float* h_out,
    uint32_t M
);

// Vectorized RMSNorm: out[i] = (x[i] / sqrt(mean(x^2) + eps)) * weight[i] (weight may be nullptr).
void rms_norm_f32(const float* x, const float* weight, float eps, uint32_t dim, float* out) noexcept;
// Vectorized LayerNorm: out[i] = ((x[i] - mean) / sqrt(var + eps)) * weight[i] + bias[i].
void layer_norm_f32(const float* x, const float* weight, const float* bias, float eps, uint32_t dim, float* out) noexcept;
// L2 norm for Gated DeltaNet q/k: out[i] = x[i] / sqrt(sum(x^2) + eps).
void l2_norm_f32(float* x, uint32_t dim, float eps) noexcept;
// Vectorized elementwise activations.
void vec_add_f32(float* dst, const float* src, uint32_t n) noexcept;
void vec_silu_inplace(float* x, uint32_t n) noexcept;
void vec_gelu_inplace(float* x, uint32_t n) noexcept;
void vec_sigmoid_mul_f32(float* out, const float* gate, uint32_t n) noexcept;
void vec_silu_mul_f32(float* out, const float* gate, uint32_t n) noexcept;

// Fused Qwen3.5 linear-attention head kernel (Conv1D + SiLU + L2Norm + In-Place DeltaNet + Gated RMSNorm).
void qwen35_gdn_step_tokens(
    uint32_t n_tokens,
    uint32_t n_k_heads,
    uint32_t n_v_heads,
    uint32_t head_dim,
    uint32_t d_conv,
    float rms_eps,
    const float* qkv_mixed,
    const float* z_gate,
    const float* beta_raw,
    const float* alpha_raw,
    const float* conv_w,
    const float* ssm_dt_bias,
    const float* ssm_a,
    const float* ssm_norm_w,
    float* conv_state,
    float* ssm_state,
    float* out
);

}  // namespace nexus::ops
