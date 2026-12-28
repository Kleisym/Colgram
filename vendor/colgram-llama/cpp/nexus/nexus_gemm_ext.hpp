#pragma once
/*
 * Pure-NEXUS v33 Extended Quantized GEMM/GEMV, Pre-Quantized Activations & Fused SwiGLU Ops
 *
 * Zero llama.cpp / ggml dependency. Supports exact GGML GGUF tensor layouts:
 *   F32 (0), F16 (1), Q4_0 (2), Q4_1 (3), Q8_0 (8), Q4_K (12), Q5_K (13), Q6_K (14), BF16 (30)
 *
 * Multi-ISA acceleration:
 *   - ARM64 NEON + DotProd (vdotq_s32) + hardware __fp16 (Cortex-A76/A55/X)
 *   - x86_64 AVX2 + FMA + F16C
 *   - Portable C++20 scalar fallback
 *
 * Key speedups (v33):
 *   - Zero-stall NEON vmlaq_n_s32 + single vpaddq_s32 Q6_K / Q5_K / Q4_K nr4/mr4 kernels
 *   - 4x4 Q4_0 prefill GEMM micro-kernel + fused Q4_0 Gate+Up+SwiGLU nr4 / 4x4
 *   - Vectorized parallel Q8_0 / Q8_K activation quantization + software prefetching
 */

#include <cstdint>
#include <cstddef>
#include <vector>

namespace nexus::ops {

enum QuantType : int32_t {
    QT_F32    = 0,
    QT_F16    = 1,
    QT_Q4_0   = 2,
    QT_Q4_1   = 3,
    QT_Q8_0   = 8,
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
};

// Exact GGML block_q8_K layout for Q4_K / Q5_K / Q6_K dots (256-element superblocks).
struct ActQ8_KBlock {
    float   d = 0.0f;
    int8_t  qs[256] = {};
    int16_t bsums[16] = {};
};

struct ActQ8_KBuf {
    uint32_t M = 0;
    uint32_t cols = 0;
    uint32_t nb = 0;
    std::vector<ActQ8_KBlock> blocks; // [M * nb]
};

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
// Single parallel dispatch — zero intermediate gate/up memory round-trips.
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
// Processes all heads in a single parallel threadpool dispatch (zero memcpy, L1D-hot 128x128 state!).
void qwen35_gdn_step_tokens(
    uint32_t n_tokens,
    uint32_t n_k_heads,
    uint32_t n_v_heads,
    uint32_t head_dim,
    uint32_t d_conv,
    float rms_eps,
    const float* qkv_mixed,     // [n_tokens, conv_channels]
    const float* z_gate,        // [n_tokens, n_v_heads * head_dim]
    const float* beta_raw,      // [n_tokens, n_v_heads]
    const float* alpha_raw,     // [n_tokens, n_v_heads]
    const float* conv_w,        // [conv_channels, d_conv]
    const float* ssm_dt_bias,   // [n_v_heads]
    const float* ssm_a,         // [n_v_heads]
    const float* ssm_norm_w,    // [head_dim]
    float* conv_state,          // [conv_channels, d_conv - 1]
    float* ssm_state,           // [n_v_heads, head_dim, head_dim] (transposed M[j][i] = S[i][j])
    float* out                  // [n_tokens, n_v_heads * head_dim]
);

}  // namespace nexus::ops
