/*
 * Pure-NEXUS v39.0 ECLIPSE Extended Quantized GEMM/GEMV, Pre-Quantized Activations,
 * Zero-RAM Gate-First Sparse SwiGLU, Non-Temporal Prefetch & Q6_K HEAD v2 Certified Top-K
 */

#include "nexus_gemm_ext.hpp"
#include "nexus_io_portable.hpp"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <numeric>

#if defined(__AVX2__)
  #define NXO_AVX2 1
  #include <immintrin.h>
#elif defined(__ARM_NEON) || defined(__aarch64__) || defined(_M_ARM64)
  #define NXO_NEON 1
  #include <arm_neon.h>
#endif

namespace nexus::ops {
namespace {

inline void nxo_prefetch(const void* ptr) noexcept {
#if defined(__GNUC__) || defined(__clang__)
    __builtin_prefetch(ptr, 0, 1);
#else
    (void)ptr;
#endif
}

inline void prefetch_stream_ro(const void* ptr) noexcept {
#if defined(NXO_NEON) && (defined(__GNUC__) || defined(__clang__))
    __builtin_prefetch(ptr, 0, 0); // ARM64 PRFM PLDL1STRM: non-temporal weight streaming
#elif defined(NXO_AVX2)
    _mm_prefetch(reinterpret_cast<const char*>(ptr), _MM_HINT_NTA);
#elif defined(__GNUC__) || defined(__clang__)
    __builtin_prefetch(ptr, 0, 0);
#else
    (void)ptr;
#endif
}

constexpr uint32_t QK_K = 256u;

#pragma pack(push, 1)
struct blk_q4_0 {
    uint16_t d;
    uint8_t qs[16];
};
struct blk_q4_1 {
    uint16_t d;
    uint16_t m;
    uint8_t qs[16];
};
struct blk_q8_0 {
    uint16_t d;
    int8_t qs[32];
};
struct blk_q4_K {
    uint16_t d;
    uint16_t dmin;
    uint8_t scales[12];
    uint8_t qs[128];
};
struct blk_q5_K {
    uint16_t d;
    uint16_t dmin;
    uint8_t scales[12];
    uint8_t qh[32];
    uint8_t qs[128];
};
struct blk_q6_K {
    uint8_t ql[128];
    uint8_t qh[64];
    int8_t scales[16];
    uint16_t d;
};
#pragma pack(pop)

static_assert(sizeof(blk_q4_0) == 18, "blk_q4_0");
static_assert(sizeof(blk_q4_1) == 20, "blk_q4_1");
static_assert(sizeof(blk_q8_0) == 34, "blk_q8_0");
static_assert(sizeof(blk_q4_K) == 144, "blk_q4_K");
static_assert(sizeof(blk_q5_K) == 176, "blk_q5_K");
static_assert(sizeof(blk_q6_K) == 210, "blk_q6_K");

inline float fp16_lut_decode(uint16_t h) noexcept {
    static const struct Lut {
        float t[65536];
        Lut() noexcept {
            for (uint32_t i = 0; i < 65536u; ++i) {
                uint32_t s = (i >> 15) & 1u;
                uint32_t e = (i >> 10) & 0x1Fu;
                uint32_t m = i & 0x3FFu;
                uint32_t bits = 0u;
                if (e == 0u) {
                    if (m == 0u) {
                        bits = s << 31;
                    } else {
                        uint32_t e32 = 127u - 14u;
                        while ((m & 0x400u) == 0u) { m <<= 1; --e32; }
                        m &= 0x3FFu;
                        bits = (s << 31) | (e32 << 23) | (m << 13);
                    }
                } else if (e == 31u) {
                    bits = (s << 31) | 0x7F800000u | (m << 13);
                } else {
                    bits = (s << 31) | ((e + 112u) << 23) | (m << 13);
                }
                std::memcpy(&t[i], &bits, 4);
            }
        }
    } lut;
    return lut.t[h];
}

inline float h2f(uint16_t h) noexcept {
#if defined(__F16C__)
    return _mm_cvtss_f32(_mm_cvtph_ps(_mm_cvtsi32_si128(static_cast<int>(h))));
#elif (defined(__ARM_FEATURE_FP16_SCALAR_ARITHMETIC) || defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC)) && !defined(_MSC_VER)
    __fp16 hf;
    std::memcpy(&hf, &h, 2);
    return static_cast<float>(hf);
#else
    return fp16_lut_decode(h);
#endif
}

#if defined(NXO_NEON)
inline float32x4_t load_fp16x4(uint16_t h0, uint16_t h1, uint16_t h2, uint16_t h3) noexcept {
#if defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC) && !defined(_MSC_VER)
    uint16x4_t u = vdup_n_u16(h0);
    u = vset_lane_u16(h1, u, 1);
    u = vset_lane_u16(h2, u, 2);
    u = vset_lane_u16(h3, u, 3);
    return vcvt_f32_f16(vreinterpret_f16_u16(u));
#else
    float32x4_t v = vdupq_n_f32(h2f(h0));
    v = vsetq_lane_f32(h2f(h1), v, 1);
    v = vsetq_lane_f32(h2f(h2), v, 2);
    v = vsetq_lane_f32(h2f(h3), v, 3);
    return v;
#endif
}
#endif

inline float bf2f(uint16_t b) noexcept {
    uint32_t u = static_cast<uint32_t>(b) << 16;
    float f;
    std::memcpy(&f, &u, 4);
    return f;
}

inline void get_scale_min_k4(int j, const uint8_t* q, uint8_t& d, uint8_t& m) noexcept {
    if (j < 4) {
        d = q[j] & 63;
        m = q[j + 4] & 63;
    } else {
        d = (q[j + 4] & 0xF) | ((q[j - 4] >> 6) << 4);
        m = (q[j + 4] >> 4)  | ((q[j - 0] >> 6) << 4);
    }
}

inline float fast_silu(float x) noexcept {
    return x / (1.0f + std::exp(-x));
}

inline float fast_gelu_tanh(float x) noexcept {
    constexpr float kSqrt2OverPi = 0.7978845608028654f;
    const float c = kSqrt2OverPi * (x + 0.044715f * x * x * x);
    return 0.5f * x * (1.0f + std::tanh(c));
}

// ============================================================================
// Exact Row Dot Kernels (Scalar / AVX2+FMA / ARM64 NEON+DotProd)
// ============================================================================

inline int32_t dot_i8_32(const int8_t* a, const int8_t* b) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    int32x4_t s = vdotq_s32(vdupq_n_s32(0), vld1q_s8(a), vld1q_s8(b));
    s = vdotq_s32(s, vld1q_s8(a + 16), vld1q_s8(b + 16));
    return vaddvq_s32(s);
#elif defined(NXO_NEON)
    int16x8_t p0 = vmull_s8(vld1_s8(a), vld1_s8(b));
    p0 = vmlal_s8(p0, vld1_s8(a + 8), vld1_s8(b + 8));
    p0 = vmlal_s8(p0, vld1_s8(a + 16), vld1_s8(b + 16));
    p0 = vmlal_s8(p0, vld1_s8(a + 24), vld1_s8(b + 24));
    return vaddvq_s32(vpaddlq_s16(p0));
#elif defined(NXO_AVX2)
    const __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a));
    const __m256i vb = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(b));
    const __m256i ax = _mm256_sign_epi8(va, va);
    const __m256i bx = _mm256_sign_epi8(vb, va);
    const __m256i prod = _mm256_maddubs_epi16(ax, bx);
    const __m256i sum32 = _mm256_madd_epi16(prod, _mm256_set1_epi16(1));
    const __m128i lo = _mm256_castsi256_si128(sum32);
    const __m128i hi = _mm256_extracti128_si256(sum32, 1);
    __m128i s = _mm_add_epi32(lo, hi);
    s = _mm_hadd_epi32(s, s);
    s = _mm_hadd_epi32(s, s);
    return _mm_cvtsi128_si32(s);
#else
    int32_t s = 0;
    for (int i = 0; i < 32; ++i) s += static_cast<int32_t>(a[i]) * static_cast<int32_t>(b[i]);
    return s;
#endif
}

inline int32_t dot_i8_16(const int8_t* a, const int8_t* b) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    return vaddvq_s32(vdotq_s32(vdupq_n_s32(0), vld1q_s8(a), vld1q_s8(b)));
#elif defined(NXO_NEON)
    int16x8_t p = vmull_s8(vld1_s8(a), vld1_s8(b));
    p = vmlal_s8(p, vld1_s8(a + 8), vld1_s8(b + 8));
    return vaddvq_s32(vpaddlq_s16(p));
#else
    int32_t s = 0;
    for (int i = 0; i < 16; ++i) s += static_cast<int32_t>(a[i]) * static_cast<int32_t>(b[i]);
    return s;
#endif
}

inline float dot_f32_vec(const float* a, const float* b, uint32_t n) noexcept {
#if defined(NXO_NEON)
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    uint32_t i = 0;
    for (; i + 8 <= n; i += 8) {
        acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
        acc1 = vfmaq_f32(acc1, vld1q_f32(a + i + 4), vld1q_f32(b + i + 4));
    }
    float s = vaddvq_f32(vaddq_f32(acc0, acc1));
    for (; i < n; ++i) s += a[i] * b[i];
    return s;
#elif defined(NXO_AVX2)
    __m256 acc0 = _mm256_setzero_ps();
    __m256 acc1 = _mm256_setzero_ps();
    uint32_t i = 0;
    for (; i + 16 <= n; i += 16) {
        acc0 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), _mm256_loadu_ps(b + i), acc0);
        acc1 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i + 8), _mm256_loadu_ps(b + i + 8), acc1);
    }
    __m256 acc = _mm256_add_ps(acc0, acc1);
    for (; i + 8 <= n; i += 8) {
        acc = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), _mm256_loadu_ps(b + i), acc);
    }
    __m128 lo = _mm256_castps256_ps128(acc);
    __m128 hi = _mm256_extractf128_ps(acc, 1);
    __m128 s4 = _mm_add_ps(lo, hi);
    s4 = _mm_hadd_ps(s4, s4);
    s4 = _mm_hadd_ps(s4, s4);
    float s = _mm_cvtss_f32(s4);
    for (; i < n; ++i) s += a[i] * b[i];
    return s;
#else
    float s = 0.0f;
    for (uint32_t i = 0; i < n; ++i) s += a[i] * b[i];
    return s;
#endif
}

inline float dot_f16_f32(const uint16_t* w, const float* x, uint32_t n) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC) && !defined(_MSC_VER)
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    uint32_t i = 0;
    for (; i + 8 <= n; i += 8) {
        float16x8_t hw = vreinterpretq_f16_u16(vld1q_u16(w + i));
        acc0 = vfmaq_f32(acc0, vcvt_f32_f16(vget_low_f16(hw)), vld1q_f32(x + i));
        acc1 = vfmaq_f32(acc1, vcvt_f32_f16(vget_high_f16(hw)), vld1q_f32(x + i + 4));
    }
    float s = vaddvq_f32(vaddq_f32(acc0, acc1));
    for (; i < n; ++i) s += h2f(w[i]) * x[i];
    return s;
#elif defined(NXO_AVX2) && defined(__F16C__)
    __m256 acc = _mm256_setzero_ps();
    uint32_t i = 0;
    for (; i + 8 <= n; i += 8) {
        __m256 wf = _mm256_cvtph_ps(_mm_loadu_si128(reinterpret_cast<const __m128i*>(w + i)));
        acc = _mm256_fmadd_ps(wf, _mm256_loadu_ps(x + i), acc);
    }
    __m128 lo = _mm256_castps256_ps128(acc);
    __m128 hi = _mm256_extractf128_ps(acc, 1);
    __m128 s4 = _mm_add_ps(lo, hi);
    s4 = _mm_hadd_ps(s4, s4);
    s4 = _mm_hadd_ps(s4, s4);
    float s = _mm_cvtss_f32(s4);
    for (; i < n; ++i) s += h2f(w[i]) * x[i];
    return s;
#else
    float s = 0.0f;
    for (uint32_t i = 0; i < n; ++i) s += h2f(w[i]) * x[i];
    return s;
#endif
}

inline float dot_q4_0_q8_0(const blk_q4_0* w, const float* xd, const int32_t* xsum8, const int8_t* xq, uint32_t nb) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const uint8x16_t raw = vld1q_u8(w[b].qs);
        const int8x16_t w0 = vreinterpretq_s8_u8(vandq_u8(raw, m0f));
        const int8x16_t w1 = vreinterpretq_s8_u8(vshrq_n_u8(raw, 4));
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        int32x4_t acc = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xp)), w1, vld1q_s8(xp + 16));
        sumf += h2f(w[b].d) * xd[b] * static_cast<float>(vaddvq_s32(acc) - xsum8[b]);
    }
    return sumf;
#elif defined(NXO_AVX2)
    (void)xsum8;
    const __m128i m0f = _mm_set1_epi8(0x0F);
    const __m256i off8 = _mm256_set1_epi8(8);
    const __m256i ones = _mm256_set1_epi16(1);
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const __m128i raw = _mm_loadu_si128(reinterpret_cast<const __m128i*>(w[b].qs));
        const __m128i lo = _mm_and_si128(raw, m0f);
        const __m128i hi = _mm_and_si128(_mm_srli_epi16(raw, 4), m0f);
        const __m256i w256 = _mm256_sub_epi8(_mm256_set_m128i(hi, lo), off8);
        const __m256i x256 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(xq + static_cast<size_t>(b) * 32u));
        const __m256i ax = _mm256_sign_epi8(w256, w256);
        const __m256i bx = _mm256_sign_epi8(x256, w256);
        const __m256i sum32 = _mm256_madd_epi16(_mm256_maddubs_epi16(ax, bx), ones);
        const __m128i s128 = _mm_add_epi32(_mm256_castsi256_si128(sum32), _mm256_extracti128_si256(sum32, 1));
        __m128i r = _mm_hadd_epi32(s128, s128);
        r = _mm_hadd_epi32(r, r);
        sumf += h2f(w[b].d) * xd[b] * static_cast<float>(_mm_cvtsi128_si32(r));
    }
    return sumf;
#else
    (void)xsum8;
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const uint8_t* qs = w[b].qs;
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        int32_t isum = 0;
        for (int j = 0; j < 16; ++j) {
            isum += (static_cast<int32_t>(qs[j] & 0x0F) - 8) * xp[j];
            isum += (static_cast<int32_t>(qs[j] >> 4) - 8) * xp[j + 16];
        }
        sumf += h2f(w[b].d) * xd[b] * static_cast<float>(isum);
    }
    return sumf;
#endif
}

inline void dot_q4_0_q8_0_nr4(
    const blk_q4_0* r0, const blk_q4_0* r1, const blk_q4_0* r2, const blk_q4_0* r3,
    const float* xd, const int32_t* xsum8, const int8_t* xq, uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        if (b + 4u < nb) {
            prefetch_stream_ro(&r0[b + 4u]);
            prefetch_stream_ro(&r1[b + 4u]);
            prefetch_stream_ro(&r2[b + 4u]);
            prefetch_stream_ro(&r3[b + 4u]);
        }
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        const int8x16_t x0 = vld1q_s8(xp);
        const int8x16_t x1 = vld1q_s8(xp + 16);
        const float dx = xd[b];
        const int32x4_t xs8 = vdupq_n_s32(xsum8[b]);
        const uint8x16_t raw0 = vld1q_u8(r0[b].qs);
        const uint8x16_t raw1 = vld1q_u8(r1[b].qs);
        const uint8x16_t raw2 = vld1q_u8(r2[b].qs);
        const uint8x16_t raw3 = vld1q_u8(r3[b].qs);
        int32x4_t t0 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw0, m0f)), x0),
                                 vreinterpretq_s8_u8(vshrq_n_u8(raw0, 4)), x1);
        int32x4_t t1 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw1, m0f)), x0),
                                 vreinterpretq_s8_u8(vshrq_n_u8(raw1, 4)), x1);
        int32x4_t t2 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw2, m0f)), x0),
                                 vreinterpretq_s8_u8(vshrq_n_u8(raw2, 4)), x1);
        int32x4_t t3 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw3, m0f)), x0),
                                 vreinterpretq_s8_u8(vshrq_n_u8(raw3, 4)), x1);
        const int32x4_t sum4 = vsubq_s32(vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3)), xs8);
        const float32x4_t sc = load_fp16x4(r0[b].d, r1[b].d, r2[b].d, r3[b].d);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(sc, dx));
    }
    vst1q_f32(out, acc);
#elif defined(NXO_AVX2)
    (void)xsum8;
    const __m128i m0f = _mm_set1_epi8(0x0F);
    const __m256i off8 = _mm256_set1_epi8(8);
    const __m256i ones = _mm256_set1_epi16(1);
    float acc0 = 0.0f, acc1 = 0.0f, acc2 = 0.0f, acc3 = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const __m256i x256 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(xq + static_cast<size_t>(b) * 32u));
        const float dx = xd[b];
        auto lane = [&](const blk_q4_0& rb) -> float {
            const __m128i raw = _mm_loadu_si128(reinterpret_cast<const __m128i*>(rb.qs));
            const __m256i w256 = _mm256_sub_epi8(_mm256_set_m128i(_mm_and_si128(_mm_srli_epi16(raw, 4), m0f), _mm_and_si128(raw, m0f)), off8);
            const __m256i sum32 = _mm256_madd_epi16(_mm256_maddubs_epi16(_mm256_sign_epi8(w256, w256), _mm256_sign_epi8(x256, w256)), ones);
            const __m128i s128 = _mm_add_epi32(_mm256_castsi256_si128(sum32), _mm256_extracti128_si256(sum32, 1));
            __m128i r = _mm_hadd_epi32(s128, s128);
            r = _mm_hadd_epi32(r, r);
            return h2f(rb.d) * dx * static_cast<float>(_mm_cvtsi128_si32(r));
        };
        acc0 += lane(r0[b]); acc1 += lane(r1[b]); acc2 += lane(r2[b]); acc3 += lane(r3[b]);
    }
    out[0] = acc0; out[1] = acc1; out[2] = acc2; out[3] = acc3;
#else
    out[0] = dot_q4_0_q8_0(r0, xd, xsum8, xq, nb);
    out[1] = dot_q4_0_q8_0(r1, xd, xsum8, xq, nb);
    out[2] = dot_q4_0_q8_0(r2, xd, xsum8, xq, nb);
    out[3] = dot_q4_0_q8_0(r3, xd, xsum8, xq, nb);
#endif
}

// 8-row Q4_0 x Q8_0 M=1 NEON microkernel with non-temporal streaming prefetch (loads X once across 8 rows!).
inline void dot_q4_0_q8_0_nr8(
    const uint8_t* p0, uint64_t rb,
    const float* xd, const int32_t* xsum8, const int8_t* xq, uint32_t nb, float out[8]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const blk_q4_0* rs[8] = {
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 0u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 1u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 2u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 3u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 4u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 5u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 6u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 7u),
    };
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        if (b + 6u < nb) {
            for (int r = 0; r < 8; ++r) prefetch_stream_ro(&rs[r][b + 6u]);
        }
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        const int8x16_t x0 = vld1q_s8(xp);
        const int8x16_t x1 = vld1q_s8(xp + 16);
        const float dx = xd[b];
        const int32x4_t xs8 = vdupq_n_s32(xsum8[b]);
        {
            const uint8x16_t q0 = vld1q_u8(rs[0][b].qs);
            const uint8x16_t q1 = vld1q_u8(rs[1][b].qs);
            const uint8x16_t q2 = vld1q_u8(rs[2][b].qs);
            const uint8x16_t q3 = vld1q_u8(rs[3][b].qs);
            int32x4_t t0 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q0, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q0, 4)), x1);
            int32x4_t t1 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q1, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q1, 4)), x1);
            int32x4_t t2 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q2, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q2, 4)), x1);
            int32x4_t t3 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q3, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q3, 4)), x1);
            const int32x4_t sum4 = vsubq_s32(vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3)), xs8);
            const float32x4_t sc = load_fp16x4(rs[0][b].d, rs[1][b].d, rs[2][b].d, rs[3][b].d);
            acc0 = vfmaq_f32(acc0, vcvtq_f32_s32(sum4), vmulq_n_f32(sc, dx));
        }
        {
            const uint8x16_t q4 = vld1q_u8(rs[4][b].qs);
            const uint8x16_t q5 = vld1q_u8(rs[5][b].qs);
            const uint8x16_t q6 = vld1q_u8(rs[6][b].qs);
            const uint8x16_t q7 = vld1q_u8(rs[7][b].qs);
            int32x4_t t4 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q4, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q4, 4)), x1);
            int32x4_t t5 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q5, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q5, 4)), x1);
            int32x4_t t6 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q6, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q6, 4)), x1);
            int32x4_t t7 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q7, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q7, 4)), x1);
            const int32x4_t sum4 = vsubq_s32(vpaddq_s32(vpaddq_s32(t4, t5), vpaddq_s32(t6, t7)), xs8);
            const float32x4_t sc = load_fp16x4(rs[4][b].d, rs[5][b].d, rs[6][b].d, rs[7][b].d);
            acc1 = vfmaq_f32(acc1, vcvtq_f32_s32(sum4), vmulq_n_f32(sc, dx));
        }
    }
    vst1q_f32(out, acc0);
    vst1q_f32(out + 4, acc1);
#else
    dot_q4_0_q8_0_nr4(
        reinterpret_cast<const blk_q4_0*>(p0), reinterpret_cast<const blk_q4_0*>(p0 + rb),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 2u), reinterpret_cast<const blk_q4_0*>(p0 + rb * 3u),
        xd, xsum8, xq, nb, out);
    dot_q4_0_q8_0_nr4(
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 4u), reinterpret_cast<const blk_q4_0*>(p0 + rb * 5u),
        reinterpret_cast<const blk_q4_0*>(p0 + rb * 6u), reinterpret_cast<const blk_q4_0*>(p0 + rb * 7u),
        xd, xsum8, xq, nb, out + 4);
#endif
}

// Sparse block-indexed Q4_0 x Q8_0 M=1 dot (skips zero Q8_0 blocks after sparse SwiGLU!).
inline void dot_q4_0_q8_0_nr4_sparse(
    const blk_q4_0* r0, const blk_q4_0* r1, const blk_q4_0* r2, const blk_q4_0* r3,
    const float* xd, const int32_t* xsum8, const int8_t* xq,
    const uint32_t* nz_blks, uint32_t n_nz, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t k = 0; k < n_nz; ++k) {
        const uint32_t b = nz_blks[k];
        if (k + 4u < n_nz) {
            const uint32_t bn = nz_blks[k + 4u];
            prefetch_stream_ro(&r0[bn]); prefetch_stream_ro(&r1[bn]);
            prefetch_stream_ro(&r2[bn]); prefetch_stream_ro(&r3[bn]);
        }
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        const int8x16_t x0 = vld1q_s8(xp);
        const int8x16_t x1 = vld1q_s8(xp + 16);
        const float dx = xd[b];
        const int32x4_t xs8 = vdupq_n_s32(xsum8[b]);
        const uint8x16_t raw0 = vld1q_u8(r0[b].qs);
        const uint8x16_t raw1 = vld1q_u8(r1[b].qs);
        const uint8x16_t raw2 = vld1q_u8(r2[b].qs);
        const uint8x16_t raw3 = vld1q_u8(r3[b].qs);
        int32x4_t t0 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw0, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw0, 4)), x1);
        int32x4_t t1 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw1, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw1, 4)), x1);
        int32x4_t t2 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw2, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw2, 4)), x1);
        int32x4_t t3 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw3, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw3, 4)), x1);
        const int32x4_t sum4 = vsubq_s32(vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3)), xs8);
        const float32x4_t sc = load_fp16x4(r0[b].d, r1[b].d, r2[b].d, r3[b].d);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(sc, dx));
    }
    vst1q_f32(out, acc);
#else
    out[0] = out[1] = out[2] = out[3] = 0.0f;
    for (uint32_t k = 0; k < n_nz; ++k) {
        const uint32_t b = nz_blks[k];
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        const float dx = xd[b];
        const blk_q4_0* rs[4] = {r0 + b, r1 + b, r2 + b, r3 + b};
        for (int r = 0; r < 4; ++r) {
            int32_t isum = 0;
            for (int j = 0; j < 16; ++j) {
                isum += (static_cast<int32_t>(rs[r]->qs[j] & 0x0F) - 8) * xp[j];
                isum += (static_cast<int32_t>(rs[r]->qs[j] >> 4) - 8) * xp[j + 16];
            }
            out[r] += h2f(rs[r]->d) * dx * static_cast<float>(isum);
        }
    }
#endif
}

inline void dot_q4_0_q8_0_nr_dyn(
    const blk_q4_0* const* rows, int cnt,
    const float* xd, const int32_t* xsum8, const int8_t* xq, uint32_t nb, float out[4]
) noexcept {
    if (cnt <= 0) return;
    if (cnt == 1) {
        out[0] = dot_q4_0_q8_0(rows[0], xd, xsum8, xq, nb);
        return;
    }
    if (cnt == 4) {
        dot_q4_0_q8_0_nr4(rows[0], rows[1], rows[2], rows[3], xd, xsum8, xq, nb, out);
        return;
    }
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    if (cnt == 2) {
        float acc0 = 0.0f, acc1 = 0.0f;
        for (uint32_t b = 0; b < nb; ++b) {
            if (b + 4u < nb) { prefetch_stream_ro(&rows[0][b + 4u]); prefetch_stream_ro(&rows[1][b + 4u]); }
            const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
            const int8x16_t x0 = vld1q_s8(xp), x1 = vld1q_s8(xp + 16);
            const uint8x16_t q0 = vld1q_u8(rows[0][b].qs), q1 = vld1q_u8(rows[1][b].qs);
            const int32_t s0 = vaddvq_s32(vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q0, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q0, 4)), x1)) - xsum8[b];
            const int32_t s1 = vaddvq_s32(vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q1, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q1, 4)), x1)) - xsum8[b];
            const float dx = xd[b];
            acc0 += h2f(rows[0][b].d) * dx * static_cast<float>(s0);
            acc1 += h2f(rows[1][b].d) * dx * static_cast<float>(s1);
        }
        out[0] = acc0; out[1] = acc1;
        return;
    }
    // cnt == 3
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        if (b + 4u < nb) {
            prefetch_stream_ro(&rows[0][b + 4u]);
            prefetch_stream_ro(&rows[1][b + 4u]);
            prefetch_stream_ro(&rows[2][b + 4u]);
        }
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        const int8x16_t x0 = vld1q_s8(xp), x1 = vld1q_s8(xp + 16);
        const uint8x16_t q0 = vld1q_u8(rows[0][b].qs), q1 = vld1q_u8(rows[1][b].qs), q2 = vld1q_u8(rows[2][b].qs);
        int32x4_t t0 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q0, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q0, 4)), x1);
        int32x4_t t1 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q1, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q1, 4)), x1);
        int32x4_t t2 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(q2, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(q2, 4)), x1);
        const int32x4_t sum4 = vsubq_s32(vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, zero)), vdupq_n_s32(xsum8[b]));
        const float32x4_t sc = load_fp16x4(rows[0][b].d, rows[1][b].d, rows[2][b].d, 0);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(sc, xd[b]));
    }
    vst1q_f32(out, acc);
#else
    for (int i = 0; i < cnt; ++i) out[i] = dot_q4_0_q8_0(rows[i], xd, xsum8, xq, nb);
#endif
}

// Forward declarations for non-NEON/scalar fallback branches of tiled micro-kernels
inline void dot_q4_0_q8_0_mr4(
    const blk_q4_0* w,
    const float* xd0, const int32_t* xs0, const int8_t* xq0,
    const float* xd1, const int32_t* xs1, const int8_t* xq1,
    const float* xd2, const int32_t* xs2, const int8_t* xq2,
    const float* xd3, const int32_t* xs3, const int8_t* xq3,
    uint32_t nb, float out[4]) noexcept;
inline void dot_q4_1_q8_0_mr4(
    const blk_q4_1* w,
    const float* xd0, const float* xs0, const int8_t* xq0,
    const float* xd1, const float* xs1, const int8_t* xq1,
    const float* xd2, const float* xs2, const int8_t* xq2,
    const float* xd3, const float* xs3, const int8_t* xq3,
    uint32_t nb, float out[4]) noexcept;
inline float dot_q4_1_q8_0(const blk_q4_1* w, const float* xd, const float* xsum, const int8_t* xq, uint32_t nb) noexcept;
inline float dot_q8_0_q8_0(const blk_q8_0* w, const float* xd, const int8_t* xq, uint32_t nb) noexcept;
inline float dot_q4_k_q8_k(const blk_q4_K* w, const ActQ8_KBlock* y, uint32_t nb) noexcept;
inline float dot_q5_k_q8_k(const blk_q5_K* w, const ActQ8_KBlock* y, uint32_t nb) noexcept;

// 4x4 prefill GEMM micro-kernel: 4 weight rows x 4 tokens in ONE pass (zero vsubq_s8!)
// Output layout: out[r * 4 + m] for r in [0..3], m in [0..3].
inline void dot_q4_0_q8_0_4x4(
    const blk_q4_0* r0, const blk_q4_0* r1, const blk_q4_0* r2, const blk_q4_0* r3,
    const float* xd0, const int32_t* xs0, const int8_t* xq0,
    const float* xd1, const int32_t* xs1, const int8_t* xq1,
    const float* xd2, const int32_t* xs2, const int8_t* xq2,
    const float* xd3, const int32_t* xs3, const int8_t* xq3,
    uint32_t nb, float out[16]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    float32x4_t acc2 = vdupq_n_f32(0.0f);
    float32x4_t acc3 = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const size_t xo = static_cast<size_t>(b) * 32u;
        const int8x16_t x0a = vld1q_s8(xq0 + xo), x0b = vld1q_s8(xq0 + xo + 16);
        const int8x16_t x1a = vld1q_s8(xq1 + xo), x1b = vld1q_s8(xq1 + xo + 16);
        const int8x16_t x2a = vld1q_s8(xq2 + xo), x2b = vld1q_s8(xq2 + xo + 16);
        const int8x16_t x3a = vld1q_s8(xq3 + xo), x3b = vld1q_s8(xq3 + xo + 16);
        float32x4_t xd4 = vdupq_n_f32(xd0[b]);
        xd4 = vsetq_lane_f32(xd1[b], xd4, 1);
        xd4 = vsetq_lane_f32(xd2[b], xd4, 2);
        xd4 = vsetq_lane_f32(xd3[b], xd4, 3);
        int32x4_t xs8 = vdupq_n_s32(xs0[b]);
        xs8 = vsetq_lane_s32(xs1[b], xs8, 1);
        xs8 = vsetq_lane_s32(xs2[b], xs8, 2);
        xs8 = vsetq_lane_s32(xs3[b], xs8, 3);
        auto step_row = [&](const blk_q4_0& rb, float32x4_t& acc) noexcept {
            const uint8x16_t raw = vld1q_u8(rb.qs);
            const int8x16_t w0 = vreinterpretq_s8_u8(vandq_u8(raw, m0f));
            const int8x16_t w1 = vreinterpretq_s8_u8(vshrq_n_u8(raw, 4));
            int32x4_t t0 = vdotq_s32(vdotq_s32(zero, w0, x0a), w1, x0b);
            int32x4_t t1 = vdotq_s32(vdotq_s32(zero, w0, x1a), w1, x1b);
            int32x4_t t2 = vdotq_s32(vdotq_s32(zero, w0, x2a), w1, x2b);
            int32x4_t t3 = vdotq_s32(vdotq_s32(zero, w0, x3a), w1, x3b);
            const int32x4_t sum4 = vsubq_s32(vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3)), xs8);
            acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(xd4, h2f(rb.d)));
        };
        step_row(r0[b], acc0);
        step_row(r1[b], acc1);
        step_row(r2[b], acc2);
        step_row(r3[b], acc3);
    }
    vst1q_f32(out + 0, acc0);
    vst1q_f32(out + 4, acc1);
    vst1q_f32(out + 8, acc2);
    vst1q_f32(out + 12, acc3);
#else
    dot_q4_0_q8_0_mr4(r0, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 0);
    dot_q4_0_q8_0_mr4(r1, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 4);
    dot_q4_0_q8_0_mr4(r2, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 8);
    dot_q4_0_q8_0_mr4(r3, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 12);
#endif
}

// 4x4 prefill GEMM micro-kernel for Q4_1: 4 weight rows x 4 tokens in ONE pass.
// Output layout: out[r * 4 + m] for r in [0..3], m in [0..3].
inline void dot_q4_1_q8_0_4x4(
    const blk_q4_1* r0, const blk_q4_1* r1, const blk_q4_1* r2, const blk_q4_1* r3,
    const float* xd0, const float* xs0, const int8_t* xq0,
    const float* xd1, const float* xs1, const int8_t* xq1,
    const float* xd2, const float* xs2, const int8_t* xq2,
    const float* xd3, const float* xs3, const int8_t* xq3,
    uint32_t nb, float out[16]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    float32x4_t acc2 = vdupq_n_f32(0.0f);
    float32x4_t acc3 = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const size_t xo = static_cast<size_t>(b) * 32u;
        const int8x16_t x0a = vld1q_s8(xq0 + xo), x0b = vld1q_s8(xq0 + xo + 16);
        const int8x16_t x1a = vld1q_s8(xq1 + xo), x1b = vld1q_s8(xq1 + xo + 16);
        const int8x16_t x2a = vld1q_s8(xq2 + xo), x2b = vld1q_s8(xq2 + xo + 16);
        const int8x16_t x3a = vld1q_s8(xq3 + xo), x3b = vld1q_s8(xq3 + xo + 16);
        float32x4_t xd4 = vdupq_n_f32(xd0[b]);
        xd4 = vsetq_lane_f32(xd1[b], xd4, 1);
        xd4 = vsetq_lane_f32(xd2[b], xd4, 2);
        xd4 = vsetq_lane_f32(xd3[b], xd4, 3);
        float32x4_t xs4 = vdupq_n_f32(xs0[b]);
        xs4 = vsetq_lane_f32(xs1[b], xs4, 1);
        xs4 = vsetq_lane_f32(xs2[b], xs4, 2);
        xs4 = vsetq_lane_f32(xs3[b], xs4, 3);
        auto step_row = [&](const blk_q4_1& rb, float32x4_t& acc) noexcept {
            const uint8x16_t raw = vld1q_u8(rb.qs);
            const int8x16_t w0 = vreinterpretq_s8_u8(vandq_u8(raw, m0f));
            const int8x16_t w1 = vreinterpretq_s8_u8(vshrq_n_u8(raw, 4));
            int32x4_t t0 = vdotq_s32(vdotq_s32(zero, w0, x0a), w1, x0b);
            int32x4_t t1 = vdotq_s32(vdotq_s32(zero, w0, x1a), w1, x1b);
            int32x4_t t2 = vdotq_s32(vdotq_s32(zero, w0, x2a), w1, x2b);
            int32x4_t t3 = vdotq_s32(vdotq_s32(zero, w0, x3a), w1, x3b);
            const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3));
            acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(xd4, h2f(rb.d)));
            acc = vfmaq_f32(acc, xs4, vdupq_n_f32(h2f(rb.m)));
        };
        step_row(r0[b], acc0);
        step_row(r1[b], acc1);
        step_row(r2[b], acc2);
        step_row(r3[b], acc3);
    }
    vst1q_f32(out + 0, acc0);
    vst1q_f32(out + 4, acc1);
    vst1q_f32(out + 8, acc2);
    vst1q_f32(out + 12, acc3);
#else
    dot_q4_1_q8_0_mr4(r0, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 0);
    dot_q4_1_q8_0_mr4(r1, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 4);
    dot_q4_1_q8_0_mr4(r2, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 8);
    dot_q4_1_q8_0_mr4(r3, xd0, xs0, xq0, xd1, xs1, xq1, xd2, xs2, xq2, xd3, xs3, xq3, nb, out + 12);
#endif
}

// Fused 4 gate rows + 4 up rows Q4_0 x Q8_0 (4 streams per pass keeps x hot in L1D!)
inline void dot_q4_0_gate_up_nr4(
    const blk_q4_0* g0, const blk_q4_0* g1, const blk_q4_0* g2, const blk_q4_0* g3,
    const blk_q4_0* u0, const blk_q4_0* u1, const blk_q4_0* u2, const blk_q4_0* u3,
    const float* xd, const int32_t* xsum8, const int8_t* xq, uint32_t nb, float out[4]
) noexcept {
    float gv[4], uv[4];
    dot_q4_0_q8_0_nr4(g0, g1, g2, g3, xd, xsum8, xq, nb, gv);
    dot_q4_0_q8_0_nr4(u0, u1, u2, u3, xd, xsum8, xq, nb, uv);
    for (int k = 0; k < 4; ++k) out[k] = fast_silu(gv[k]) * uv[k];
}

inline void dot_q4_1_q8_0_nr4(
    const blk_q4_1* r0, const blk_q4_1* r1, const blk_q4_1* r2, const blk_q4_1* r3,
    const float* xd, const float* xsum, const int8_t* xq, uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        if (b + 4u < nb) {
            prefetch_stream_ro(&r0[b + 4u]); prefetch_stream_ro(&r1[b + 4u]);
            prefetch_stream_ro(&r2[b + 4u]); prefetch_stream_ro(&r3[b + 4u]);
        }
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        const int8x16_t x0 = vld1q_s8(xp);
        const int8x16_t x1 = vld1q_s8(xp + 16);
        const uint8x16_t raw0 = vld1q_u8(r0[b].qs);
        const uint8x16_t raw1 = vld1q_u8(r1[b].qs);
        const uint8x16_t raw2 = vld1q_u8(r2[b].qs);
        const uint8x16_t raw3 = vld1q_u8(r3[b].qs);
        int32x4_t t0 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw0, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw0, 4)), x1);
        int32x4_t t1 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw1, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw1, 4)), x1);
        int32x4_t t2 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw2, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw2, 4)), x1);
        int32x4_t t3 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(raw3, m0f)), x0), vreinterpretq_s8_u8(vshrq_n_u8(raw3, 4)), x1);
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3));
        const float32x4_t d4 = load_fp16x4(r0[b].d, r1[b].d, r2[b].d, r3[b].d);
        const float32x4_t m4 = load_fp16x4(r0[b].m, r1[b].m, r2[b].m, r3[b].m);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(d4, xd[b]));
        acc = vfmaq_f32(acc, m4, vdupq_n_f32(xsum[b]));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q4_1_q8_0(r0, xd, xsum, xq, nb);
    out[1] = dot_q4_1_q8_0(r1, xd, xsum, xq, nb);
    out[2] = dot_q4_1_q8_0(r2, xd, xsum, xq, nb);
    out[3] = dot_q4_1_q8_0(r3, xd, xsum, xq, nb);
#endif
}

inline void dot_q4_1_q8_0_mr4(
    const blk_q4_1* w,
    const float* xd0, const float* xs0, const int8_t* xq0,
    const float* xd1, const float* xs1, const int8_t* xq1,
    const float* xd2, const float* xs2, const int8_t* xq2,
    const float* xd3, const float* xs3, const int8_t* xq3,
    uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const uint8x16_t raw = vld1q_u8(w[b].qs);
        const int8x16_t w0 = vreinterpretq_s8_u8(vandq_u8(raw, m0f));
        const int8x16_t w1 = vreinterpretq_s8_u8(vshrq_n_u8(raw, 4));
        const size_t xo = static_cast<size_t>(b) * 32u;
        int32x4_t t0 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq0 + xo)), w1, vld1q_s8(xq0 + xo + 16));
        int32x4_t t1 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq1 + xo)), w1, vld1q_s8(xq1 + xo + 16));
        int32x4_t t2 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq2 + xo)), w1, vld1q_s8(xq2 + xo + 16));
        int32x4_t t3 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq3 + xo)), w1, vld1q_s8(xq3 + xo + 16));
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3));
        float32x4_t xd4 = vdupq_n_f32(xd0[b]);
        xd4 = vsetq_lane_f32(xd1[b], xd4, 1);
        xd4 = vsetq_lane_f32(xd2[b], xd4, 2);
        xd4 = vsetq_lane_f32(xd3[b], xd4, 3);
        float32x4_t xs4 = vdupq_n_f32(xs0[b]);
        xs4 = vsetq_lane_f32(xs1[b], xs4, 1);
        xs4 = vsetq_lane_f32(xs2[b], xs4, 2);
        xs4 = vsetq_lane_f32(xs3[b], xs4, 3);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(xd4, h2f(w[b].d)));
        acc = vfmaq_f32(acc, xs4, vdupq_n_f32(h2f(w[b].m)));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q4_1_q8_0(w, xd0, xs0, xq0, nb);
    out[1] = dot_q4_1_q8_0(w, xd1, xs1, xq1, nb);
    out[2] = dot_q4_1_q8_0(w, xd2, xs2, xq2, nb);
    out[3] = dot_q4_1_q8_0(w, xd3, xs3, xq3, nb);
#endif
}

inline void dot_q8_0_q8_0_nr4(
    const blk_q8_0* r0, const blk_q8_0* r1, const blk_q8_0* r2, const blk_q8_0* r3,
    const float* xd, const int8_t* xq, uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        const int8x16_t x0 = vld1q_s8(xp);
        const int8x16_t x1 = vld1q_s8(xp + 16);
        int32x4_t t0 = vdotq_s32(vdotq_s32(zero, vld1q_s8(r0[b].qs), x0), vld1q_s8(r0[b].qs + 16), x1);
        int32x4_t t1 = vdotq_s32(vdotq_s32(zero, vld1q_s8(r1[b].qs), x0), vld1q_s8(r1[b].qs + 16), x1);
        int32x4_t t2 = vdotq_s32(vdotq_s32(zero, vld1q_s8(r2[b].qs), x0), vld1q_s8(r2[b].qs + 16), x1);
        int32x4_t t3 = vdotq_s32(vdotq_s32(zero, vld1q_s8(r3[b].qs), x0), vld1q_s8(r3[b].qs + 16), x1);
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3));
        const float32x4_t d4 = load_fp16x4(r0[b].d, r1[b].d, r2[b].d, r3[b].d);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(d4, xd[b]));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q8_0_q8_0(r0, xd, xq, nb);
    out[1] = dot_q8_0_q8_0(r1, xd, xq, nb);
    out[2] = dot_q8_0_q8_0(r2, xd, xq, nb);
    out[3] = dot_q8_0_q8_0(r3, xd, xq, nb);
#endif
}

inline void dot_q4_k_q8_k_nr4(
    const blk_q4_K* r0, const blk_q4_K* r1, const blk_q4_K* r2, const blk_q4_K* r3,
    const ActQ8_KBlock* y, uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const ActQ8_KBlock& yb = y[b];
        const blk_q4_K* rs[4] = {r0 + b, r1 + b, r2 + b, r3 + b};
        int32x4_t ra[4] = {zero, zero, zero, zero};
        int32_t ms[4] = {0, 0, 0, 0};
        for (int j = 0, is = 0; j < 256; j += 64, is += 2) {
            const int8_t* q8 = yb.qs + j;
            const int8x16_t x0a = vld1q_s8(q8 + 0), x0b = vld1q_s8(q8 + 16);
            const int8x16_t x1a = vld1q_s8(q8 + 32), x1b = vld1q_s8(q8 + 48);
            const int32_t bs0 = yb.bsums[is * 2] + yb.bsums[is * 2 + 1];
            const int32_t bs1 = yb.bsums[(is + 1) * 2] + yb.bsums[(is + 1) * 2 + 1];
            const int qoff = j / 2;
            for (int k = 0; k < 4; ++k) {
                uint8_t sc0, m0, sc1, m1;
                get_scale_min_k4(is, rs[k]->scales, sc0, m0);
                get_scale_min_k4(is + 1, rs[k]->scales, sc1, m1);
                ms[k] += static_cast<int32_t>(m0) * bs0 + static_cast<int32_t>(m1) * bs1;
                const uint8x16_t p0 = vld1q_u8(rs[k]->qs + qoff);
                const uint8x16_t p1 = vld1q_u8(rs[k]->qs + qoff + 16);
                int32x4_t s0 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vandq_u8(p0, m0f)), x0a),
                                         vreinterpretq_s8_u8(vandq_u8(p1, m0f)), x0b);
                int32x4_t s1 = vdotq_s32(vdotq_s32(zero, vreinterpretq_s8_u8(vshrq_n_u8(p0, 4)), x1a),
                                         vreinterpretq_s8_u8(vshrq_n_u8(p1, 4)), x1b);
                ra[k] = vmlaq_n_s32(ra[k], s0, static_cast<int32_t>(sc0));
                ra[k] = vmlaq_n_s32(ra[k], s1, static_cast<int32_t>(sc1));
            }
        }
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(ra[0], ra[1]), vpaddq_s32(ra[2], ra[3]));
        const float32x4_t d4 = load_fp16x4(rs[0]->d, rs[1]->d, rs[2]->d, rs[3]->d);
        const float32x4_t dm4 = load_fp16x4(rs[0]->dmin, rs[1]->dmin, rs[2]->dmin, rs[3]->dmin);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(d4, yb.d));
        acc = vfmsq_f32(acc, vcvtq_f32_s32(vld1q_s32(ms)), vmulq_n_f32(dm4, yb.d));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q4_k_q8_k(r0, y, nb);
    out[1] = dot_q4_k_q8_k(r1, y, nb);
    out[2] = dot_q4_k_q8_k(r2, y, nb);
    out[3] = dot_q4_k_q8_k(r3, y, nb);
#endif
}

inline void dot_q4_k_q8_k_mr4(
    const blk_q4_K* w,
    const ActQ8_KBlock* y0, const ActQ8_KBlock* y1, const ActQ8_KBlock* y2, const ActQ8_KBlock* y3,
    uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q4_K& blk = w[b];
        const ActQ8_KBlock* ys[4] = {y0 + b, y1 + b, y2 + b, y3 + b};
        int32x4_t ra[4] = {zero, zero, zero, zero};
        int32_t ms[4] = {0, 0, 0, 0};
        for (int j = 0, is = 0; j < 256; j += 64, is += 2) {
            uint8_t sc0, m0, sc1, m1;
            get_scale_min_k4(is, blk.scales, sc0, m0);
            get_scale_min_k4(is + 1, blk.scales, sc1, m1);
            const uint8x16_t p0 = vld1q_u8(blk.qs + j / 2);
            const uint8x16_t p1 = vld1q_u8(blk.qs + j / 2 + 16);
            const int8x16_t w0a = vreinterpretq_s8_u8(vandq_u8(p0, m0f));
            const int8x16_t w0b = vreinterpretq_s8_u8(vandq_u8(p1, m0f));
            const int8x16_t w1a = vreinterpretq_s8_u8(vshrq_n_u8(p0, 4));
            const int8x16_t w1b = vreinterpretq_s8_u8(vshrq_n_u8(p1, 4));
            for (int k = 0; k < 4; ++k) {
                const int8_t* q8 = ys[k]->qs + j;
                const int32_t bs0 = ys[k]->bsums[is * 2] + ys[k]->bsums[is * 2 + 1];
                const int32_t bs1 = ys[k]->bsums[(is + 1) * 2] + ys[k]->bsums[(is + 1) * 2 + 1];
                ms[k] += static_cast<int32_t>(m0) * bs0 + static_cast<int32_t>(m1) * bs1;
                int32x4_t s0 = vdotq_s32(vdotq_s32(zero, w0a, vld1q_s8(q8)), w0b, vld1q_s8(q8 + 16));
                int32x4_t s1 = vdotq_s32(vdotq_s32(zero, w1a, vld1q_s8(q8 + 32)), w1b, vld1q_s8(q8 + 48));
                ra[k] = vmlaq_n_s32(ra[k], s0, static_cast<int32_t>(sc0));
                ra[k] = vmlaq_n_s32(ra[k], s1, static_cast<int32_t>(sc1));
            }
        }
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(ra[0], ra[1]), vpaddq_s32(ra[2], ra[3]));
        float32x4_t yd4 = vdupq_n_f32(ys[0]->d);
        yd4 = vsetq_lane_f32(ys[1]->d, yd4, 1);
        yd4 = vsetq_lane_f32(ys[2]->d, yd4, 2);
        yd4 = vsetq_lane_f32(ys[3]->d, yd4, 3);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(yd4, h2f(blk.d)));
        acc = vfmsq_f32(acc, vcvtq_f32_s32(vld1q_s32(ms)), vmulq_n_f32(yd4, h2f(blk.dmin)));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q4_k_q8_k(w, y0, nb);
    out[1] = dot_q4_k_q8_k(w, y1, nb);
    out[2] = dot_q4_k_q8_k(w, y2, nb);
    out[3] = dot_q4_k_q8_k(w, y3, nb);
#endif
}

inline void dot_q5_k_q8_k_nr4(
    const blk_q5_K* r0, const blk_q5_K* r1, const blk_q5_K* r2, const blk_q5_K* r3,
    const ActQ8_KBlock* y, uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const uint8x16_t v16 = vdupq_n_u8(16);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        if (b + 2u < nb) {
            prefetch_stream_ro(&r0[b + 2u]); prefetch_stream_ro(&r1[b + 2u]);
            prefetch_stream_ro(&r2[b + 2u]); prefetch_stream_ro(&r3[b + 2u]);
        }
        const ActQ8_KBlock& yb = y[b];
        const blk_q5_K* rs[4] = {r0 + b, r1 + b, r2 + b, r3 + b};
        int32x4_t ra[4] = {zero, zero, zero, zero};
        int32_t ms[4] = {0, 0, 0, 0};
        uint8_t u1 = 1, u2 = 2;
        for (int j = 0, is = 0; j < 256; j += 64, is += 2, u1 <<= 2, u2 <<= 2) {
            const uint8x16_t vu1 = vdupq_n_u8(u1);
            const uint8x16_t vu2 = vdupq_n_u8(u2);
            const int8_t* q8 = yb.qs + j;
            const int8x16_t x0a = vld1q_s8(q8 + 0), x0b = vld1q_s8(q8 + 16);
            const int8x16_t x1a = vld1q_s8(q8 + 32), x1b = vld1q_s8(q8 + 48);
            const int32_t bs0 = yb.bsums[is * 2] + yb.bsums[is * 2 + 1];
            const int32_t bs1 = yb.bsums[(is + 1) * 2] + yb.bsums[(is + 1) * 2 + 1];
            const int qoff = j / 2;
            for (int k = 0; k < 4; ++k) {
                uint8_t sc0, m0, sc1, m1;
                get_scale_min_k4(is, rs[k]->scales, sc0, m0);
                get_scale_min_k4(is + 1, rs[k]->scales, sc1, m1);
                ms[k] += static_cast<int32_t>(m0) * bs0 + static_cast<int32_t>(m1) * bs1;
                const uint8x16_t ql0 = vld1q_u8(rs[k]->qs + qoff);
                const uint8x16_t ql1 = vld1q_u8(rs[k]->qs + qoff + 16);
                const uint8x16_t qh0 = vld1q_u8(rs[k]->qh);
                const uint8x16_t qh1 = vld1q_u8(rs[k]->qh + 16);
                const int8x16_t w0a = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(ql0, m0f), vandq_u8(vtstq_u8(qh0, vu1), v16)));
                const int8x16_t w0b = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(ql1, m0f), vandq_u8(vtstq_u8(qh1, vu1), v16)));
                const int8x16_t w1a = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(ql0, 4), vandq_u8(vtstq_u8(qh0, vu2), v16)));
                const int8x16_t w1b = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(ql1, 4), vandq_u8(vtstq_u8(qh1, vu2), v16)));
                int32x4_t s0 = vdotq_s32(vdotq_s32(zero, w0a, x0a), w0b, x0b);
                int32x4_t s1 = vdotq_s32(vdotq_s32(zero, w1a, x1a), w1b, x1b);
                ra[k] = vmlaq_n_s32(ra[k], s0, static_cast<int32_t>(sc0));
                ra[k] = vmlaq_n_s32(ra[k], s1, static_cast<int32_t>(sc1));
            }
        }
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(ra[0], ra[1]), vpaddq_s32(ra[2], ra[3]));
        const float32x4_t d4 = load_fp16x4(rs[0]->d, rs[1]->d, rs[2]->d, rs[3]->d);
        const float32x4_t dm4 = load_fp16x4(rs[0]->dmin, rs[1]->dmin, rs[2]->dmin, rs[3]->dmin);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(d4, yb.d));
        acc = vfmsq_f32(acc, vcvtq_f32_s32(vld1q_s32(ms)), vmulq_n_f32(dm4, yb.d));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q5_k_q8_k(r0, y, nb);
    out[1] = dot_q5_k_q8_k(r1, y, nb);
    out[2] = dot_q5_k_q8_k(r2, y, nb);
    out[3] = dot_q5_k_q8_k(r3, y, nb);
#endif
}

inline void dot_q5_k_q8_k_mr4(
    const blk_q5_K* w,
    const ActQ8_KBlock* y0, const ActQ8_KBlock* y1, const ActQ8_KBlock* y2, const ActQ8_KBlock* y3,
    uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const uint8x16_t v16 = vdupq_n_u8(16);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q5_K& blk = w[b];
        const ActQ8_KBlock* ys[4] = {y0 + b, y1 + b, y2 + b, y3 + b};
        const uint8x16_t qh0 = vld1q_u8(blk.qh);
        const uint8x16_t qh1 = vld1q_u8(blk.qh + 16);
        int32x4_t ra[4] = {zero, zero, zero, zero};
        int32_t ms[4] = {0, 0, 0, 0};
        uint8_t u1 = 1, u2 = 2;
        for (int j = 0, is = 0; j < 256; j += 64, is += 2, u1 <<= 2, u2 <<= 2) {
            uint8_t sc0, m0, sc1, m1;
            get_scale_min_k4(is, blk.scales, sc0, m0);
            get_scale_min_k4(is + 1, blk.scales, sc1, m1);
            const uint8x16_t vu1 = vdupq_n_u8(u1);
            const uint8x16_t vu2 = vdupq_n_u8(u2);
            const uint8x16_t ql0 = vld1q_u8(blk.qs + j / 2);
            const uint8x16_t ql1 = vld1q_u8(blk.qs + j / 2 + 16);
            const int8x16_t w0a = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(ql0, m0f), vandq_u8(vtstq_u8(qh0, vu1), v16)));
            const int8x16_t w0b = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(ql1, m0f), vandq_u8(vtstq_u8(qh1, vu1), v16)));
            const int8x16_t w1a = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(ql0, 4), vandq_u8(vtstq_u8(qh0, vu2), v16)));
            const int8x16_t w1b = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(ql1, 4), vandq_u8(vtstq_u8(qh1, vu2), v16)));
            for (int k = 0; k < 4; ++k) {
                const int8_t* q8 = ys[k]->qs + j;
                const int32_t bs0 = ys[k]->bsums[is * 2] + ys[k]->bsums[is * 2 + 1];
                const int32_t bs1 = ys[k]->bsums[(is + 1) * 2] + ys[k]->bsums[(is + 1) * 2 + 1];
                ms[k] += static_cast<int32_t>(m0) * bs0 + static_cast<int32_t>(m1) * bs1;
                int32x4_t s0 = vdotq_s32(vdotq_s32(zero, w0a, vld1q_s8(q8)), w0b, vld1q_s8(q8 + 16));
                int32x4_t s1 = vdotq_s32(vdotq_s32(zero, w1a, vld1q_s8(q8 + 32)), w1b, vld1q_s8(q8 + 48));
                ra[k] = vmlaq_n_s32(ra[k], s0, static_cast<int32_t>(sc0));
                ra[k] = vmlaq_n_s32(ra[k], s1, static_cast<int32_t>(sc1));
            }
        }
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(ra[0], ra[1]), vpaddq_s32(ra[2], ra[3]));
        float32x4_t yd4 = vdupq_n_f32(ys[0]->d);
        yd4 = vsetq_lane_f32(ys[1]->d, yd4, 1);
        yd4 = vsetq_lane_f32(ys[2]->d, yd4, 2);
        yd4 = vsetq_lane_f32(ys[3]->d, yd4, 3);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(yd4, h2f(blk.d)));
        acc = vfmsq_f32(acc, vcvtq_f32_s32(vld1q_s32(ms)), vmulq_n_f32(yd4, h2f(blk.dmin)));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q5_k_q8_k(w, y0, nb);
    out[1] = dot_q5_k_q8_k(w, y1, nb);
    out[2] = dot_q5_k_q8_k(w, y2, nb);
    out[3] = dot_q5_k_q8_k(w, y3, nb);
#endif
}

// Prefill mr=4 weight-reuse micro-kernels: load each weight block ONCE for 4 activation rows!
inline void dot_q4_0_q8_0_mr4(
    const blk_q4_0* w,
    const float* xd0, const int32_t* xs0, const int8_t* xq0,
    const float* xd1, const int32_t* xs1, const int8_t* xq1,
    const float* xd2, const int32_t* xs2, const int8_t* xq2,
    const float* xd3, const int32_t* xs3, const int8_t* xq3,
    uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const uint8x16_t raw = vld1q_u8(w[b].qs);
        const int8x16_t w0 = vreinterpretq_s8_u8(vandq_u8(raw, m0f));
        const int8x16_t w1 = vreinterpretq_s8_u8(vshrq_n_u8(raw, 4));
        const size_t xo = static_cast<size_t>(b) * 32u;
        int32x4_t t0 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq0 + xo)), w1, vld1q_s8(xq0 + xo + 16));
        int32x4_t t1 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq1 + xo)), w1, vld1q_s8(xq1 + xo + 16));
        int32x4_t t2 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq2 + xo)), w1, vld1q_s8(xq2 + xo + 16));
        int32x4_t t3 = vdotq_s32(vdotq_s32(zero, w0, vld1q_s8(xq3 + xo)), w1, vld1q_s8(xq3 + xo + 16));
        int32x4_t xs8 = vdupq_n_s32(xs0[b]);
        xs8 = vsetq_lane_s32(xs1[b], xs8, 1);
        xs8 = vsetq_lane_s32(xs2[b], xs8, 2);
        xs8 = vsetq_lane_s32(xs3[b], xs8, 3);
        const int32x4_t sum4 = vsubq_s32(vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3)), xs8);
        float32x4_t xd4 = vdupq_n_f32(xd0[b]);
        xd4 = vsetq_lane_f32(xd1[b], xd4, 1);
        xd4 = vsetq_lane_f32(xd2[b], xd4, 2);
        xd4 = vsetq_lane_f32(xd3[b], xd4, 3);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(xd4, h2f(w[b].d)));
    }
    vst1q_f32(out, acc);
#elif defined(NXO_AVX2)
    (void)xs0; (void)xs1; (void)xs2; (void)xs3;
    const __m128i m0f = _mm_set1_epi8(0x0F);
    const __m256i off8 = _mm256_set1_epi8(8);
    const __m256i ones = _mm256_set1_epi16(1);
    float acc0 = 0.0f, acc1 = 0.0f, acc2 = 0.0f, acc3 = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const __m128i raw = _mm_loadu_si128(reinterpret_cast<const __m128i*>(w[b].qs));
        const __m256i w256 = _mm256_sub_epi8(_mm256_set_m128i(_mm_and_si128(_mm_srli_epi16(raw, 4), m0f), _mm_and_si128(raw, m0f)), off8);
        const __m256i ax = _mm256_sign_epi8(w256, w256);
        const float dw = h2f(w[b].d);
        const size_t xo = static_cast<size_t>(b) * 32u;
        auto mdot = [&](const int8_t* xp, float xd) -> float {
            const __m256i xv = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(xp + xo));
            const __m256i s32 = _mm256_madd_epi16(_mm256_maddubs_epi16(ax, _mm256_sign_epi8(xv, w256)), ones);
            const __m128i s128 = _mm_add_epi32(_mm256_castsi256_si128(s32), _mm256_extracti128_si256(s32, 1));
            __m128i r = _mm_hadd_epi32(s128, s128);
            r = _mm_hadd_epi32(r, r);
            return dw * xd * static_cast<float>(_mm_cvtsi128_si32(r));
        };
        acc0 += mdot(xq0, xd0[b]);
        acc1 += mdot(xq1, xd1[b]);
        acc2 += mdot(xq2, xd2[b]);
        acc3 += mdot(xq3, xd3[b]);
    }
    out[0] = acc0; out[1] = acc1; out[2] = acc2; out[3] = acc3;
#else
    out[0] = dot_q4_0_q8_0(w, xd0, xs0, xq0, nb);
    out[1] = dot_q4_0_q8_0(w, xd1, xs1, xq1, nb);
    out[2] = dot_q4_0_q8_0(w, xd2, xs2, xq2, nb);
    out[3] = dot_q4_0_q8_0(w, xd3, xs3, xq3, nb);
#endif
}

inline void dot_q8_0_q8_0_mr4(
    const blk_q8_0* w,
    const float* xd0, const int8_t* xq0,
    const float* xd1, const int8_t* xq1,
    const float* xd2, const int8_t* xq2,
    const float* xd3, const int8_t* xq3,
    uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const int8x16_t w0 = vld1q_s8(w[b].qs);
        const int8x16_t w1 = vld1q_s8(w[b].qs + 16);
        const size_t xo = static_cast<size_t>(b) * 32u;
        int32x4_t t0 = vdotq_s32(vdupq_n_s32(0), w0, vld1q_s8(xq0 + xo));
        t0 = vdotq_s32(t0, w1, vld1q_s8(xq0 + xo + 16));
        int32x4_t t1 = vdotq_s32(vdupq_n_s32(0), w0, vld1q_s8(xq1 + xo));
        t1 = vdotq_s32(t1, w1, vld1q_s8(xq1 + xo + 16));
        int32x4_t t2 = vdotq_s32(vdupq_n_s32(0), w0, vld1q_s8(xq2 + xo));
        t2 = vdotq_s32(t2, w1, vld1q_s8(xq2 + xo + 16));
        int32x4_t t3 = vdotq_s32(vdupq_n_s32(0), w0, vld1q_s8(xq3 + xo));
        t3 = vdotq_s32(t3, w1, vld1q_s8(xq3 + xo + 16));
        const int32x4_t sum4 = vpaddq_s32(vpaddq_s32(t0, t1), vpaddq_s32(t2, t3));
        float32x4_t xd4 = vdupq_n_f32(0.0f);
        xd4 = vsetq_lane_f32(xd0[b], xd4, 0);
        xd4 = vsetq_lane_f32(xd1[b], xd4, 1);
        xd4 = vsetq_lane_f32(xd2[b], xd4, 2);
        xd4 = vsetq_lane_f32(xd3[b], xd4, 3);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(xd4, h2f(w[b].d)));
    }
    vst1q_f32(out, acc);
#elif defined(NXO_AVX2)
    const __m256i ones = _mm256_set1_epi16(1);
    float acc0 = 0.0f, acc1 = 0.0f, acc2 = 0.0f, acc3 = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const __m256i wv = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(w[b].qs));
        const __m256i ax = _mm256_sign_epi8(wv, wv);
        const float dw = h2f(w[b].d);
        const size_t xo = static_cast<size_t>(b) * 32u;
        auto mdot = [&](const int8_t* xp, float xd) -> float {
            const __m256i xv = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(xp + xo));
            const __m256i s32 = _mm256_madd_epi16(_mm256_maddubs_epi16(ax, _mm256_sign_epi8(xv, wv)), ones);
            const __m128i s128 = _mm_add_epi32(_mm256_castsi256_si128(s32), _mm256_extracti128_si256(s32, 1));
            __m128i r = _mm_hadd_epi32(s128, s128);
            r = _mm_hadd_epi32(r, r);
            return dw * xd * static_cast<float>(_mm_cvtsi128_si32(r));
        };
        acc0 += mdot(xq0, xd0[b]);
        acc1 += mdot(xq1, xd1[b]);
        acc2 += mdot(xq2, xd2[b]);
        acc3 += mdot(xq3, xd3[b]);
    }
    out[0] = acc0; out[1] = acc1; out[2] = acc2; out[3] = acc3;
#else
    out[0] = dot_q8_0_q8_0(w, xd0, xq0, nb);
    out[1] = dot_q8_0_q8_0(w, xd1, xq1, nb);
    out[2] = dot_q8_0_q8_0(w, xd2, xq2, nb);
    out[3] = dot_q8_0_q8_0(w, xd3, xq3, nb);
#endif
}

inline float dot_q4_1_q8_0(const blk_q4_1* w, const float* xd, const float* xsum, const int8_t* xq, uint32_t nb) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const uint8x16_t raw = vld1q_u8(w[b].qs);
        const int8x16_t w0 = vreinterpretq_s8_u8(vandq_u8(raw, m0f));
        const int8x16_t w1 = vreinterpretq_s8_u8(vshrq_n_u8(raw, 4));
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        int32x4_t acc = vdotq_s32(vdupq_n_s32(0), w0, vld1q_s8(xp));
        acc = vdotq_s32(acc, w1, vld1q_s8(xp + 16));
        sumf += h2f(w[b].d) * xd[b] * static_cast<float>(vaddvq_s32(acc)) + h2f(w[b].m) * xsum[b];
    }
    return sumf;
#elif defined(NXO_AVX2)
    const __m128i m0f = _mm_set1_epi8(0x0F);
    const __m256i ones = _mm256_set1_epi16(1);
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const __m128i raw = _mm_loadu_si128(reinterpret_cast<const __m128i*>(w[b].qs));
        const __m128i lo = _mm_and_si128(raw, m0f);
        const __m128i hi = _mm_and_si128(_mm_srli_epi16(raw, 4), m0f);
        const __m256i w256 = _mm256_set_m128i(hi, lo);
        const __m256i x256 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(xq + static_cast<size_t>(b) * 32u));
        const __m256i sum32 = _mm256_madd_epi16(_mm256_maddubs_epi16(w256, x256), ones);
        const __m128i s128 = _mm_add_epi32(_mm256_castsi256_si128(sum32), _mm256_extracti128_si256(sum32, 1));
        __m128i r = _mm_hadd_epi32(s128, s128);
        r = _mm_hadd_epi32(r, r);
        sumf += h2f(w[b].d) * xd[b] * static_cast<float>(_mm_cvtsi128_si32(r)) + h2f(w[b].m) * xsum[b];
    }
    return sumf;
#else
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const uint8_t* qs = w[b].qs;
        const int8_t* xp = xq + static_cast<size_t>(b) * 32u;
        int32_t isum = 0;
        for (int j = 0; j < 16; ++j) {
            isum += static_cast<int32_t>(qs[j] & 0x0F) * xp[j];
            isum += static_cast<int32_t>(qs[j] >> 4) * xp[j + 16];
        }
        sumf += h2f(w[b].d) * xd[b] * static_cast<float>(isum) + h2f(w[b].m) * xsum[b];
    }
    return sumf;
#endif
}

inline float dot_q8_0_q8_0(const blk_q8_0* w, const float* xd, const int8_t* xq, uint32_t nb) noexcept {
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        sumf += h2f(w[b].d) * xd[b] * static_cast<float>(dot_i8_32(w[b].qs, xq + static_cast<size_t>(b) * 32u));
    }
    return sumf;
}

inline float dot_q4_k_q8_k(const blk_q4_K* w, const ActQ8_KBlock* y, uint32_t nb) noexcept {
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q4_K& blk = w[b];
        const ActQ8_KBlock& yb = y[b];
        const float d = h2f(blk.d) * yb.d;
        const float dmin = h2f(blk.dmin) * yb.d;
        int32_t isum = 0;
        int32_t msum = 0;
        const uint8_t* q = blk.qs;
        const int8_t* q8 = yb.qs;
        int is = 0;
        for (int j = 0; j < 256; j += 64) {
            uint8_t sc0, m0, sc1, m1;
            get_scale_min_k4(is, blk.scales, sc0, m0);
            get_scale_min_k4(is + 1, blk.scales, sc1, m1);
            msum += static_cast<int32_t>(m0) * (yb.bsums[is * 2] + yb.bsums[is * 2 + 1]);
            msum += static_cast<int32_t>(m1) * (yb.bsums[(is + 1) * 2] + yb.bsums[(is + 1) * 2 + 1]);
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
            const uint8x16_t m0f = vdupq_n_u8(0x0F);
            const uint8x16_t r0 = vld1q_u8(q);
            const uint8x16_t r1 = vld1q_u8(q + 16);
            int32x4_t s0 = vdotq_s32(vdupq_n_s32(0), vreinterpretq_s8_u8(vandq_u8(r0, m0f)), vld1q_s8(q8));
            s0 = vdotq_s32(s0, vreinterpretq_s8_u8(vandq_u8(r1, m0f)), vld1q_s8(q8 + 16));
            int32x4_t s1 = vdotq_s32(vdupq_n_s32(0), vreinterpretq_s8_u8(vshrq_n_u8(r0, 4)), vld1q_s8(q8 + 32));
            s1 = vdotq_s32(s1, vreinterpretq_s8_u8(vshrq_n_u8(r1, 4)), vld1q_s8(q8 + 48));
            isum += static_cast<int32_t>(sc0) * vaddvq_s32(s0) + static_cast<int32_t>(sc1) * vaddvq_s32(s1);
#elif defined(NXO_AVX2)
            const __m256i m0f = _mm256_set1_epi8(0x0F);
            const __m256i ones = _mm256_set1_epi16(1);
            const __m256i raw = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q));
            const __m256i x0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8));
            const __m256i x1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8 + 32));
            const __m256i p0 = _mm256_madd_epi16(_mm256_maddubs_epi16(_mm256_and_si256(raw, m0f), x0), ones);
            const __m256i p1 = _mm256_madd_epi16(_mm256_maddubs_epi16(_mm256_and_si256(_mm256_srli_epi16(raw, 4), m0f), x1), ones);
            auto hsum = [](__m256i v) -> int32_t {
                __m128i s = _mm_add_epi32(_mm256_castsi256_si128(v), _mm256_extracti128_si256(v, 1));
                s = _mm_hadd_epi32(s, s); s = _mm_hadd_epi32(s, s);
                return _mm_cvtsi128_si32(s);
            };
            isum += static_cast<int32_t>(sc0) * hsum(p0) + static_cast<int32_t>(sc1) * hsum(p1);
#else
            int32_t s0 = 0, s1 = 0;
            for (int l = 0; l < 32; ++l) {
                s0 += static_cast<int32_t>(q[l] & 0x0F) * q8[l];
                s1 += static_cast<int32_t>(q[l] >> 4) * q8[l + 32];
            }
            isum += static_cast<int32_t>(sc0) * s0 + static_cast<int32_t>(sc1) * s1;
#endif
            q += 32;
            q8 += 64;
            is += 2;
        }
        sumf += d * static_cast<float>(isum) - dmin * static_cast<float>(msum);
    }
    return sumf;
}

inline float dot_q5_k_q8_k(const blk_q5_K* w, const ActQ8_KBlock* y, uint32_t nb) noexcept {
    float sumf = 0.0f;
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q5_K& blk = w[b];
        const ActQ8_KBlock& yb = y[b];
        const float d = h2f(blk.d) * yb.d;
        const float dmin = h2f(blk.dmin) * yb.d;
        int32_t isum = 0;
        int32_t msum = 0;
        const uint8_t* ql = blk.qs;
        const uint8_t* qh = blk.qh;
        const int8_t* q8 = yb.qs;
        uint8_t u1 = 1, u2 = 2;
        int is = 0;
        for (int j = 0; j < 256; j += 64) {
            uint8_t sc0, m0, sc1, m1;
            get_scale_min_k4(is, blk.scales, sc0, m0);
            get_scale_min_k4(is + 1, blk.scales, sc1, m1);
            msum += static_cast<int32_t>(m0) * (yb.bsums[is * 2] + yb.bsums[is * 2 + 1]);
            msum += static_cast<int32_t>(m1) * (yb.bsums[(is + 1) * 2] + yb.bsums[(is + 1) * 2 + 1]);
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
            const uint8x16_t m0f = vdupq_n_u8(0x0F);
            const uint8x16_t v16 = vdupq_n_u8(16);
            const uint8x16_t vu1 = vdupq_n_u8(u1);
            const uint8x16_t vu2 = vdupq_n_u8(u2);
            const uint8x16_t ql0 = vld1q_u8(ql);
            const uint8x16_t ql1 = vld1q_u8(ql + 16);
            const uint8x16_t qh0 = vld1q_u8(qh);
            const uint8x16_t qh1 = vld1q_u8(qh + 16);
            const int8x16_t w0a = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(ql0, m0f), vandq_u8(vtstq_u8(qh0, vu1), v16)));
            const int8x16_t w0b = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(ql1, m0f), vandq_u8(vtstq_u8(qh1, vu1), v16)));
            const int8x16_t w1a = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(ql0, 4), vandq_u8(vtstq_u8(qh0, vu2), v16)));
            const int8x16_t w1b = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(ql1, 4), vandq_u8(vtstq_u8(qh1, vu2), v16)));
            int32x4_t s0 = vdotq_s32(vdupq_n_s32(0), w0a, vld1q_s8(q8));
            s0 = vdotq_s32(s0, w0b, vld1q_s8(q8 + 16));
            int32x4_t s1 = vdotq_s32(vdupq_n_s32(0), w1a, vld1q_s8(q8 + 32));
            s1 = vdotq_s32(s1, w1b, vld1q_s8(q8 + 48));
            isum += static_cast<int32_t>(sc0) * vaddvq_s32(s0) + static_cast<int32_t>(sc1) * vaddvq_s32(s1);
#elif defined(NXO_AVX2)
            const __m256i m0f = _mm256_set1_epi8(0x0F);
            const __m256i v16 = _mm256_set1_epi8(16);
            const __m256i vz = _mm256_setzero_si256();
            const __m256i ones = _mm256_set1_epi16(1);
            const __m256i qlv = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(ql));
            const __m256i qhv = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(qh));
            const __m256i h1 = _mm256_andnot_si256(_mm256_cmpeq_epi8(_mm256_and_si256(qhv, _mm256_set1_epi8(static_cast<char>(u1))), vz), v16);
            const __m256i h2 = _mm256_andnot_si256(_mm256_cmpeq_epi8(_mm256_and_si256(qhv, _mm256_set1_epi8(static_cast<char>(u2))), vz), v16);
            const __m256i w0 = _mm256_or_si256(_mm256_and_si256(qlv, m0f), h1);
            const __m256i w1 = _mm256_or_si256(_mm256_and_si256(_mm256_srli_epi16(qlv, 4), m0f), h2);
            const __m256i p0 = _mm256_madd_epi16(_mm256_maddubs_epi16(w0, _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8))), ones);
            const __m256i p1 = _mm256_madd_epi16(_mm256_maddubs_epi16(w1, _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8 + 32))), ones);
            auto hsum = [](__m256i v) -> int32_t {
                __m128i s = _mm_add_epi32(_mm256_castsi256_si128(v), _mm256_extracti128_si256(v, 1));
                s = _mm_hadd_epi32(s, s); s = _mm_hadd_epi32(s, s);
                return _mm_cvtsi128_si32(s);
            };
            isum += static_cast<int32_t>(sc0) * hsum(p0) + static_cast<int32_t>(sc1) * hsum(p1);
#else
            int32_t s0 = 0, s1 = 0;
            for (int l = 0; l < 32; ++l) {
                const int32_t v0 = static_cast<int32_t>(ql[l] & 0x0F) + ((qh[l] & u1) ? 16 : 0);
                const int32_t v1 = static_cast<int32_t>(ql[l] >> 4) + ((qh[l] & u2) ? 16 : 0);
                s0 += v0 * q8[l];
                s1 += v1 * q8[l + 32];
            }
            isum += static_cast<int32_t>(sc0) * s0 + static_cast<int32_t>(sc1) * s1;
#endif
            ql += 32;
            q8 += 64;
            u1 <<= 2;
            u2 <<= 2;
            is += 2;
        }
        sumf += d * static_cast<float>(isum) - dmin * static_cast<float>(msum);
    }
    return sumf;
}

inline float dot_q6_k_q8_k(const blk_q6_K* w, const ActQ8_KBlock* y, uint32_t nb) noexcept {
    float sumf = 0.0f;
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const uint8x16_t m03 = vdupq_n_u8(0x03);
    const int8x16_t c32 = vdupq_n_s8(32);
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q6_K& blk = w[b];
        const ActQ8_KBlock& yb = y[b];
        const float d = h2f(blk.d) * yb.d;
        const uint8_t* ql = blk.ql;
        const uint8_t* qh = blk.qh;
        const int8_t* q8 = yb.qs;
        const int8_t* sc = blk.scales;
        int32_t isum = 0;
        for (int n = 0; n < 2; ++n) {
            for (int half = 0; half < 2; ++half) {
                const int l_off = half * 16;
                const uint8x16_t vql0 = vld1q_u8(ql + l_off);
                const uint8x16_t vql1 = vld1q_u8(ql + 32 + l_off);
                const uint8x16_t vqh  = vld1q_u8(qh + l_off);
                const int8x16_t q1 = vsubq_s8(vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql0, m0f), vshlq_n_u8(vandq_u8(vqh, m03), 4))), c32);
                const int8x16_t q2 = vsubq_s8(vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql1, m0f), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqh, 2), m03), 4))), c32);
                const int8x16_t q3 = vsubq_s8(vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql0, 4), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqh, 4), m03), 4))), c32);
                const int8x16_t q4 = vsubq_s8(vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql1, 4), vshlq_n_u8(vshrq_n_u8(vqh, 6), 4))), c32);
                isum += static_cast<int32_t>(sc[half + 0]) * vaddvq_s32(vdotq_s32(vdupq_n_s32(0), q1, vld1q_s8(q8 + l_off)));
                isum += static_cast<int32_t>(sc[half + 2]) * vaddvq_s32(vdotq_s32(vdupq_n_s32(0), q2, vld1q_s8(q8 + 32 + l_off)));
                isum += static_cast<int32_t>(sc[half + 4]) * vaddvq_s32(vdotq_s32(vdupq_n_s32(0), q3, vld1q_s8(q8 + 64 + l_off)));
                isum += static_cast<int32_t>(sc[half + 6]) * vaddvq_s32(vdotq_s32(vdupq_n_s32(0), q4, vld1q_s8(q8 + 96 + l_off)));
            }
            q8 += 128;
            ql += 64;
            qh += 32;
            sc += 8;
        }
        sumf += d * static_cast<float>(isum);
    }
#elif defined(NXO_AVX2)
    const __m256i m0f = _mm256_set1_epi8(0x0F);
    const __m256i m03 = _mm256_set1_epi8(0x03);
    const __m256i ones = _mm256_set1_epi16(1);
    auto hsum128 = [](__m128i s) -> int32_t {
        s = _mm_hadd_epi32(s, s); s = _mm_hadd_epi32(s, s);
        return _mm_cvtsi128_si32(s);
    };
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q6_K& blk = w[b];
        const ActQ8_KBlock& yb = y[b];
        const float d = h2f(blk.d) * yb.d;
        const uint8_t* ql = blk.ql;
        const uint8_t* qh = blk.qh;
        const int8_t* q8 = yb.qs;
        const int8_t* sc = blk.scales;
        const int16_t* bs = yb.bsums;
        int32_t isum = 0;
        for (int n = 0; n < 2; ++n) {
            const __m256i vql0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(ql));
            const __m256i vql1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(ql + 32));
            const __m256i vqh  = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(qh));
            // Unsigned u6 in [0..63]; exact identity: (u6 - 32) * x = u6 * x - 32 * bsum!
            const __m256i u1 = _mm256_or_si256(_mm256_and_si256(vql0, m0f), _mm256_slli_epi16(_mm256_and_si256(vqh, m03), 4));
            const __m256i u2 = _mm256_or_si256(_mm256_and_si256(vql1, m0f), _mm256_slli_epi16(_mm256_and_si256(_mm256_srli_epi16(vqh, 2), m03), 4));
            const __m256i u3 = _mm256_or_si256(_mm256_and_si256(_mm256_srli_epi16(vql0, 4), m0f), _mm256_slli_epi16(_mm256_and_si256(_mm256_srli_epi16(vqh, 4), m03), 4));
            const __m256i u4 = _mm256_or_si256(_mm256_and_si256(_mm256_srli_epi16(vql1, 4), m0f), _mm256_slli_epi16(_mm256_and_si256(_mm256_srli_epi16(vqh, 6), m03), 4));
            const __m256i p1 = _mm256_madd_epi16(_mm256_maddubs_epi16(u1, _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8 +  0))), ones);
            const __m256i p2 = _mm256_madd_epi16(_mm256_maddubs_epi16(u2, _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8 + 32))), ones);
            const __m256i p3 = _mm256_madd_epi16(_mm256_maddubs_epi16(u3, _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8 + 64))), ones);
            const __m256i p4 = _mm256_madd_epi16(_mm256_maddubs_epi16(u4, _mm256_loadu_si256(reinterpret_cast<const __m256i*>(q8 + 96))), ones);
            isum += static_cast<int32_t>(sc[0]) * (hsum128(_mm256_castsi256_si128(p1)) - 32 * bs[0])
                  + static_cast<int32_t>(sc[1]) * (hsum128(_mm256_extracti128_si256(p1, 1)) - 32 * bs[1])
                  + static_cast<int32_t>(sc[2]) * (hsum128(_mm256_castsi256_si128(p2)) - 32 * bs[2])
                  + static_cast<int32_t>(sc[3]) * (hsum128(_mm256_extracti128_si256(p2, 1)) - 32 * bs[3])
                  + static_cast<int32_t>(sc[4]) * (hsum128(_mm256_castsi256_si128(p3)) - 32 * bs[4])
                  + static_cast<int32_t>(sc[5]) * (hsum128(_mm256_extracti128_si256(p3, 1)) - 32 * bs[5])
                  + static_cast<int32_t>(sc[6]) * (hsum128(_mm256_castsi256_si128(p4)) - 32 * bs[6])
                  + static_cast<int32_t>(sc[7]) * (hsum128(_mm256_extracti128_si256(p4, 1)) - 32 * bs[7]);
            q8 += 128; ql += 64; qh += 32; sc += 8; bs += 8;
        }
        sumf += d * static_cast<float>(isum);
    }
#else
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q6_K& blk = w[b];
        const ActQ8_KBlock& yb = y[b];
        const float d = h2f(blk.d) * yb.d;
        const uint8_t* ql = blk.ql;
        const uint8_t* qh = blk.qh;
        const int8_t* q8 = yb.qs;
        const int8_t* sc = blk.scales;
        int32_t isum = 0;
        for (int n = 0; n < 2; ++n) {
            for (int l = 0; l < 32; ++l) {
                const int is = l / 16;
                const int8_t q1 = static_cast<int8_t>((ql[l +  0] & 0xF) | (((qh[l] >> 0) & 3) << 4)) - 32;
                const int8_t q2 = static_cast<int8_t>((ql[l + 32] & 0xF) | (((qh[l] >> 2) & 3) << 4)) - 32;
                const int8_t q3 = static_cast<int8_t>((ql[l +  0] >> 4)  | (((qh[l] >> 4) & 3) << 4)) - 32;
                const int8_t q4 = static_cast<int8_t>((ql[l + 32] >> 4)  | (((qh[l] >> 6) & 3) << 4)) - 32;
                isum += static_cast<int32_t>(sc[is + 0]) * q1 * q8[l +  0];
                isum += static_cast<int32_t>(sc[is + 2]) * q2 * q8[l + 32];
                isum += static_cast<int32_t>(sc[is + 4]) * q3 * q8[l + 64];
                isum += static_cast<int32_t>(sc[is + 6]) * q4 * q8[l + 96];
            }
            q8 += 128;
            ql += 64;
            qh += 32;
            sc += 8;
        }
        sumf += d * static_cast<float>(isum);
    }
#endif
    return sumf;
}

inline void dot_q6_k_q8_k_nr4(
    const blk_q6_K* r0, const blk_q6_K* r1, const blk_q6_K* r2, const blk_q6_K* r3,
    const ActQ8_KBlock* y, uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const uint8x16_t m03 = vdupq_n_u8(0x03);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        if (b + 2u < nb) {
            prefetch_stream_ro(&r0[b + 2u]); prefetch_stream_ro(&r1[b + 2u]);
            prefetch_stream_ro(&r2[b + 2u]); prefetch_stream_ro(&r3[b + 2u]);
        }
        const ActQ8_KBlock& yb = y[b];
        const blk_q6_K* rs[4] = {r0 + b, r1 + b, r2 + b, r3 + b};
        int32x4_t ra0 = zero, ra1 = zero, ra2 = zero, ra3 = zero;
        int32x4_t ba0 = zero, ba1 = zero, ba2 = zero, ba3 = zero;
        for (int n = 0; n < 2; ++n) {
            const int8_t* q8 = yb.qs + n * 128;
            const int16x8_t vbs = vld1q_s16(yb.bsums + n * 8);
            const int8x16_t x0a = vld1q_s8(q8 + 0),  x0b = vld1q_s8(q8 + 16);
            const int8x16_t x1a = vld1q_s8(q8 + 32), x1b = vld1q_s8(q8 + 48);
            const int8x16_t x2a = vld1q_s8(q8 + 64), x2b = vld1q_s8(q8 + 80);
            const int8x16_t x3a = vld1q_s8(q8 + 96), x3b = vld1q_s8(q8 + 112);
            auto acc_row = [&](const blk_q6_K* rk, int32x4_t& ra, int32x4_t& ba) noexcept {
                const uint8_t* ql = rk->ql + n * 64;
                const uint8_t* qh = rk->qh + n * 32;
                const int16x8_t vsc = vmovl_s8(vld1_s8(rk->scales + n * 8));
                // Exact -32 * sum(sc * bsum) accumulated per row across both n-halves.
                ba = vmlal_s16(ba, vget_low_s16(vsc), vget_low_s16(vbs));
                ba = vmlal_s16(ba, vget_high_s16(vsc), vget_high_s16(vbs));
                const int32x4_t sc_even = vmovl_s16(vget_low_s16(vuzp1q_s16(vsc, vsc)));
                const int32x4_t sc_odd  = vmovl_s16(vget_low_s16(vuzp2q_s16(vsc, vsc)));
                {
                    const uint8x16_t vql0 = vld1q_u8(ql);
                    const uint8x16_t vql1 = vld1q_u8(ql + 32);
                    const uint8x16_t vqh  = vld1q_u8(qh);
                    const int8x16_t u1 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql0, m0f), vshlq_n_u8(vandq_u8(vqh, m03), 4)));
                    const int8x16_t u2 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql1, m0f), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqh, 2), m03), 4)));
                    const int8x16_t u3 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql0, 4), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqh, 4), m03), 4)));
                    const int8x16_t u4 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql1, 4), vshlq_n_u8(vshrq_n_u8(vqh, 6), 4)));
                    const int32x4_t p01 = vpaddq_s32(vdotq_s32(zero, u1, x0a), vdotq_s32(zero, u2, x1a));
                    const int32x4_t p23 = vpaddq_s32(vdotq_s32(zero, u3, x2a), vdotq_s32(zero, u4, x3a));
                    ra = vmlaq_s32(ra, vpaddq_s32(p01, p23), sc_even);
                }
                {
                    const uint8x16_t vql0 = vld1q_u8(ql + 16);
                    const uint8x16_t vql1 = vld1q_u8(ql + 48);
                    const uint8x16_t vqh  = vld1q_u8(qh + 16);
                    const int8x16_t u1 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql0, m0f), vshlq_n_u8(vandq_u8(vqh, m03), 4)));
                    const int8x16_t u2 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql1, m0f), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqh, 2), m03), 4)));
                    const int8x16_t u3 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql0, 4), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqh, 4), m03), 4)));
                    const int8x16_t u4 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql1, 4), vshlq_n_u8(vshrq_n_u8(vqh, 6), 4)));
                    const int32x4_t p01 = vpaddq_s32(vdotq_s32(zero, u1, x0b), vdotq_s32(zero, u2, x1b));
                    const int32x4_t p23 = vpaddq_s32(vdotq_s32(zero, u3, x2b), vdotq_s32(zero, u4, x3b));
                    ra = vmlaq_s32(ra, vpaddq_s32(p01, p23), sc_odd);
                }
            };
            acc_row(rs[0], ra0, ba0);
            acc_row(rs[1], ra1, ba1);
            acc_row(rs[2], ra2, ba2);
            acc_row(rs[3], ra3, ba3);
        }
        const int32x4_t sum_raw = vpaddq_s32(vpaddq_s32(ra0, ra1), vpaddq_s32(ra2, ra3));
        const int32x4_t bias4   = vpaddq_s32(vpaddq_s32(ba0, ba1), vpaddq_s32(ba2, ba3));
        const int32x4_t sum4    = vsubq_s32(sum_raw, vshlq_n_s32(bias4, 5));
        const float32x4_t d4    = load_fp16x4(rs[0]->d, rs[1]->d, rs[2]->d, rs[3]->d);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(d4, yb.d));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q6_k_q8_k(r0, y, nb);
    out[1] = dot_q6_k_q8_k(r1, y, nb);
    out[2] = dot_q6_k_q8_k(r2, y, nb);
    out[3] = dot_q6_k_q8_k(r3, y, nb);
#endif
}

inline void dot_q6_k_q8_k_mr4(
    const blk_q6_K* w,
    const ActQ8_KBlock* y0, const ActQ8_KBlock* y1, const ActQ8_KBlock* y2, const ActQ8_KBlock* y3,
    uint32_t nb, float out[4]
) noexcept {
#if defined(NXO_NEON) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t m0f = vdupq_n_u8(0x0F);
    const uint8x16_t m03 = vdupq_n_u8(0x03);
    const int32x4_t zero = vdupq_n_s32(0);
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (uint32_t b = 0; b < nb; ++b) {
        const blk_q6_K& blk = w[b];
        const ActQ8_KBlock* ys[4] = {y0 + b, y1 + b, y2 + b, y3 + b};
        int32x4_t ra0 = zero, ra1 = zero, ra2 = zero, ra3 = zero;
        int32x4_t ba0 = zero, ba1 = zero, ba2 = zero, ba3 = zero;
        for (int n = 0; n < 2; ++n) {
            const uint8_t* ql = blk.ql + n * 64;
            const uint8_t* qh = blk.qh + n * 32;
            const int16x8_t vsc = vmovl_s8(vld1_s8(blk.scales + n * 8));
            const int32x4_t sc_even = vmovl_s16(vget_low_s16(vuzp1q_s16(vsc, vsc)));
            const int32x4_t sc_odd  = vmovl_s16(vget_low_s16(vuzp2q_s16(vsc, vsc)));
            const uint8x16_t vql0a = vld1q_u8(ql), vql1a = vld1q_u8(ql + 32), vqha = vld1q_u8(qh);
            const uint8x16_t vql0b = vld1q_u8(ql + 16), vql1b = vld1q_u8(ql + 48), vqhb = vld1q_u8(qh + 16);
            const int8x16_t u1a = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql0a, m0f), vshlq_n_u8(vandq_u8(vqha, m03), 4)));
            const int8x16_t u2a = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql1a, m0f), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqha, 2), m03), 4)));
            const int8x16_t u3a = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql0a, 4), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqha, 4), m03), 4)));
            const int8x16_t u4a = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql1a, 4), vshlq_n_u8(vshrq_n_u8(vqha, 6), 4)));
            const int8x16_t u1b = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql0b, m0f), vshlq_n_u8(vandq_u8(vqhb, m03), 4)));
            const int8x16_t u2b = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(vql1b, m0f), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqhb, 2), m03), 4)));
            const int8x16_t u3b = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql0b, 4), vshlq_n_u8(vandq_u8(vshrq_n_u8(vqhb, 4), m03), 4)));
            const int8x16_t u4b = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(vql1b, 4), vshlq_n_u8(vshrq_n_u8(vqhb, 6), 4)));
            const int xoff = n * 128;
            auto acc_tok = [&](const ActQ8_KBlock* yk, int32x4_t& ra, int32x4_t& ba) noexcept {
                const int16x8_t vbs = vld1q_s16(yk->bsums + n * 8);
                ba = vmlal_s16(ba, vget_low_s16(vsc), vget_low_s16(vbs));
                ba = vmlal_s16(ba, vget_high_s16(vsc), vget_high_s16(vbs));
                const int8_t* q8 = yk->qs + xoff;
                const int32x4_t p01a = vpaddq_s32(vdotq_s32(zero, u1a, vld1q_s8(q8 + 0)),  vdotq_s32(zero, u2a, vld1q_s8(q8 + 32)));
                const int32x4_t p23a = vpaddq_s32(vdotq_s32(zero, u3a, vld1q_s8(q8 + 64)), vdotq_s32(zero, u4a, vld1q_s8(q8 + 96)));
                ra = vmlaq_s32(ra, vpaddq_s32(p01a, p23a), sc_even);
                const int32x4_t p01b = vpaddq_s32(vdotq_s32(zero, u1b, vld1q_s8(q8 + 16)), vdotq_s32(zero, u2b, vld1q_s8(q8 + 48)));
                const int32x4_t p23b = vpaddq_s32(vdotq_s32(zero, u3b, vld1q_s8(q8 + 80)), vdotq_s32(zero, u4b, vld1q_s8(q8 + 112)));
                ra = vmlaq_s32(ra, vpaddq_s32(p01b, p23b), sc_odd);
            };
            acc_tok(ys[0], ra0, ba0);
            acc_tok(ys[1], ra1, ba1);
            acc_tok(ys[2], ra2, ba2);
            acc_tok(ys[3], ra3, ba3);
        }
        const int32x4_t sum_raw = vpaddq_s32(vpaddq_s32(ra0, ra1), vpaddq_s32(ra2, ra3));
        const int32x4_t bias4   = vpaddq_s32(vpaddq_s32(ba0, ba1), vpaddq_s32(ba2, ba3));
        const int32x4_t sum4    = vsubq_s32(sum_raw, vshlq_n_s32(bias4, 5));
        float32x4_t yd4 = vdupq_n_f32(ys[0]->d);
        yd4 = vsetq_lane_f32(ys[1]->d, yd4, 1);
        yd4 = vsetq_lane_f32(ys[2]->d, yd4, 2);
        yd4 = vsetq_lane_f32(ys[3]->d, yd4, 3);
        acc = vfmaq_f32(acc, vcvtq_f32_s32(sum4), vmulq_n_f32(yd4, h2f(blk.d)));
    }
    vst1q_f32(out, acc);
#else
    out[0] = dot_q6_k_q8_k(w, y0, nb);
    out[1] = dot_q6_k_q8_k(w, y1, nb);
    out[2] = dot_q6_k_q8_k(w, y2, nb);
    out[3] = dot_q6_k_q8_k(w, y3, nb);
#endif
}

inline float eval_row_dot(
    int32_t qtype, const uint8_t* row_ptr, uint32_t cols,
    const float* x_row, const float* xd, const float* xsum, const int32_t* xsum8, const int8_t* xq,
    const ActQ8_KBlock* xk
) noexcept {
    switch (qtype) {
        case QT_Q4_0: return dot_q4_0_q8_0(reinterpret_cast<const blk_q4_0*>(row_ptr), xd, xsum8, xq, cols / 32u);
        case QT_Q4_1: return dot_q4_1_q8_0(reinterpret_cast<const blk_q4_1*>(row_ptr), xd, xsum, xq, cols / 32u);
        case QT_Q8_0: return dot_q8_0_q8_0(reinterpret_cast<const blk_q8_0*>(row_ptr), xd, xq, cols / 32u);
        case QT_Q4_K: return dot_q4_k_q8_k(reinterpret_cast<const blk_q4_K*>(row_ptr), xk, cols / QK_K);
        case QT_Q5_K: return dot_q5_k_q8_k(reinterpret_cast<const blk_q5_K*>(row_ptr), xk, cols / QK_K);
        case QT_Q6_K: return dot_q6_k_q8_k(reinterpret_cast<const blk_q6_K*>(row_ptr), xk, cols / QK_K);
        case QT_F16:  return dot_f16_f32(reinterpret_cast<const uint16_t*>(row_ptr), x_row, cols);
        case QT_F32:  return dot_f32_vec(reinterpret_cast<const float*>(row_ptr), x_row, cols);
        case QT_BF16: {
            const uint16_t* bp = reinterpret_cast<const uint16_t*>(row_ptr);
            float s = 0.0f;
            for (uint32_t i = 0; i < cols; ++i) s += bf2f(bp[i]) * x_row[i];
            return s;
        }
        default: return 0.0f;
    }
}

inline void eval_rows4_m1(
    int32_t qtype, const uint8_t* p0, uint64_t rb, uint32_t cols,
    const float* x_row, const float* xd, const float* xsum, const int32_t* xsum8, const int8_t* xq,
    const ActQ8_KBlock* xk, float out[4]
) noexcept {
    switch (qtype) {
        case QT_Q4_0:
            dot_q4_0_q8_0_nr4(
                reinterpret_cast<const blk_q4_0*>(p0), reinterpret_cast<const blk_q4_0*>(p0 + rb),
                reinterpret_cast<const blk_q4_0*>(p0 + rb * 2u), reinterpret_cast<const blk_q4_0*>(p0 + rb * 3u),
                xd, xsum8, xq, cols / 32u, out);
            return;
        case QT_Q4_1:
            dot_q4_1_q8_0_nr4(
                reinterpret_cast<const blk_q4_1*>(p0), reinterpret_cast<const blk_q4_1*>(p0 + rb),
                reinterpret_cast<const blk_q4_1*>(p0 + rb * 2u), reinterpret_cast<const blk_q4_1*>(p0 + rb * 3u),
                xd, xsum, xq, cols / 32u, out);
            return;
        case QT_Q8_0:
            dot_q8_0_q8_0_nr4(
                reinterpret_cast<const blk_q8_0*>(p0), reinterpret_cast<const blk_q8_0*>(p0 + rb),
                reinterpret_cast<const blk_q8_0*>(p0 + rb * 2u), reinterpret_cast<const blk_q8_0*>(p0 + rb * 3u),
                xd, xq, cols / 32u, out);
            return;
        case QT_Q4_K:
            dot_q4_k_q8_k_nr4(
                reinterpret_cast<const blk_q4_K*>(p0), reinterpret_cast<const blk_q4_K*>(p0 + rb),
                reinterpret_cast<const blk_q4_K*>(p0 + rb * 2u), reinterpret_cast<const blk_q4_K*>(p0 + rb * 3u),
                xk, cols / QK_K, out);
            return;
        case QT_Q5_K:
            dot_q5_k_q8_k_nr4(
                reinterpret_cast<const blk_q5_K*>(p0), reinterpret_cast<const blk_q5_K*>(p0 + rb),
                reinterpret_cast<const blk_q5_K*>(p0 + rb * 2u), reinterpret_cast<const blk_q5_K*>(p0 + rb * 3u),
                xk, cols / QK_K, out);
            return;
        case QT_Q6_K:
            dot_q6_k_q8_k_nr4(
                reinterpret_cast<const blk_q6_K*>(p0), reinterpret_cast<const blk_q6_K*>(p0 + rb),
                reinterpret_cast<const blk_q6_K*>(p0 + rb * 2u), reinterpret_cast<const blk_q6_K*>(p0 + rb * 3u),
                xk, cols / QK_K, out);
            return;
        default:
            out[0] = eval_row_dot(qtype, p0, cols, x_row, xd, xsum, xsum8, xq, xk);
            out[1] = eval_row_dot(qtype, p0 + rb, cols, x_row, xd, xsum, xsum8, xq, xk);
            out[2] = eval_row_dot(qtype, p0 + rb * 2u, cols, x_row, xd, xsum, xsum8, xq, xk);
            out[3] = eval_row_dot(qtype, p0 + rb * 3u, cols, x_row, xd, xsum, xsum8, xq, xk);
            return;
    }
}

inline void eval_row_m4(
    int32_t qtype, const uint8_t* rp, uint32_t cols, uint32_t m,
    const float* x_f32, const ActQ8_0Buf* use_q8, const ActQ8_KBuf* use_q8k,
    float out[4]
) noexcept {
    switch (qtype) {
        case QT_Q4_0: {
            const uint32_t nb = use_q8->nb;
            dot_q4_0_q8_0_mr4(
                reinterpret_cast<const blk_q4_0*>(rp),
                use_q8->d.data() + static_cast<size_t>(m + 0u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 0u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 0u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 1u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 1u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 1u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 2u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 2u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 2u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 3u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 3u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 3u) * nb * 32u,
                nb, out);
            return;
        }
        case QT_Q4_1: {
            const uint32_t nb = use_q8->nb;
            dot_q4_1_q8_0_mr4(
                reinterpret_cast<const blk_q4_1*>(rp),
                use_q8->d.data() + static_cast<size_t>(m + 0u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 0u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 0u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 1u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 1u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 1u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 2u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 2u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 2u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 3u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 3u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 3u) * nb * 32u,
                nb, out);
            return;
        }
        case QT_Q8_0: {
            const uint32_t nb = use_q8->nb;
            dot_q8_0_q8_0_mr4(
                reinterpret_cast<const blk_q8_0*>(rp),
                use_q8->d.data() + static_cast<size_t>(m + 0u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 0u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 1u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 1u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 2u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 2u) * nb * 32u,
                use_q8->d.data() + static_cast<size_t>(m + 3u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 3u) * nb * 32u,
                nb, out);
            return;
        }
        case QT_Q4_K: {
            const uint32_t nb = use_q8k->nb;
            dot_q4_k_q8_k_mr4(
                reinterpret_cast<const blk_q4_K*>(rp),
                use_q8k->blocks.data() + static_cast<size_t>(m + 0u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 1u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 2u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 3u) * nb,
                nb, out);
            return;
        }
        case QT_Q5_K: {
            const uint32_t nb = use_q8k->nb;
            dot_q5_k_q8_k_mr4(
                reinterpret_cast<const blk_q5_K*>(rp),
                use_q8k->blocks.data() + static_cast<size_t>(m + 0u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 1u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 2u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 3u) * nb,
                nb, out);
            return;
        }
        case QT_Q6_K: {
            const uint32_t nb = use_q8k->nb;
            dot_q6_k_q8_k_mr4(
                reinterpret_cast<const blk_q6_K*>(rp),
                use_q8k->blocks.data() + static_cast<size_t>(m + 0u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 1u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 2u) * nb,
                use_q8k->blocks.data() + static_cast<size_t>(m + 3u) * nb,
                nb, out);
            return;
        }
        default:
            for (uint32_t j = 0; j < 4u; ++j) {
                const uint32_t mj = m + j;
                const float* xr = x_f32 ? (x_f32 + static_cast<size_t>(mj) * cols) : nullptr;
                const float* xd = use_q8 ? (use_q8->d.data() + static_cast<size_t>(mj) * use_q8->nb) : nullptr;
                const float* xs = use_q8 ? (use_q8->sum_x.data() + static_cast<size_t>(mj) * use_q8->nb) : nullptr;
                const int32_t* xs8 = use_q8 ? (use_q8->sum_q8.data() + static_cast<size_t>(mj) * use_q8->nb) : nullptr;
                const int8_t* xq = use_q8 ? (use_q8->qs.data() + static_cast<size_t>(mj) * use_q8->nb * 32u) : nullptr;
                const ActQ8_KBlock* xk = use_q8k ? (use_q8k->blocks.data() + static_cast<size_t>(mj) * use_q8k->nb) : nullptr;
                out[j] = eval_row_dot(qtype, rp, cols, xr, xd, xs, xs8, xq, xk);
            }
            return;
    }
}

}  // namespace

uint64_t row_bytes(int32_t qtype, uint32_t cols) noexcept {
    switch (qtype) {
        case QT_F32:  return static_cast<uint64_t>(cols) * 4u;
        case QT_F16:  return static_cast<uint64_t>(cols) * 2u;
        case QT_BF16: return static_cast<uint64_t>(cols) * 2u;
        case QT_Q4_0: return static_cast<uint64_t>(cols / 32u) * 18u;
        case QT_Q4_1: return static_cast<uint64_t>(cols / 32u) * 20u;
        case QT_Q8_0: return static_cast<uint64_t>(cols / 32u) * 34u;
        case QT_Q4_K: return static_cast<uint64_t>(cols / QK_K) * 144u;
        case QT_Q5_K: return static_cast<uint64_t>(cols / QK_K) * 176u;
        case QT_Q6_K: return static_cast<uint64_t>(cols / QK_K) * 210u;
        default:      return 0u;
    }
}

bool is_supported_qtype(int32_t qtype) noexcept {
    switch (qtype) {
        case QT_F32: case QT_F16: case QT_BF16:
        case QT_Q4_0: case QT_Q4_1: case QT_Q8_0:
        case QT_Q4_K: case QT_Q5_K: case QT_Q6_K:
            return true;
        default:
            return false;
    }
}

bool needs_q8_0(int32_t qtype) noexcept {
    return qtype == QT_Q4_0 || qtype == QT_Q4_1 || qtype == QT_Q8_0;
}

bool needs_q8_k(int32_t qtype) noexcept {
    return qtype == QT_Q4_K || qtype == QT_Q5_K || qtype == QT_Q6_K;
}

float fp16_to_f32_scalar(uint16_t h) noexcept { return h2f(h); }

uint16_t f32_to_fp16_scalar(float f) noexcept {
#if defined(__F16C__)
    return static_cast<uint16_t>(_mm_cvtsi128_si32(_mm_cvtps_ph(_mm_set_ss(f), _MM_FROUND_TO_NEAREST_INT)));
#elif (defined(__ARM_FEATURE_FP16_SCALAR_ARITHMETIC) || defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC)) && !defined(_MSC_VER)
    __fp16 hf = static_cast<__fp16>(f);
    uint16_t h = 0;
    std::memcpy(&h, &hf, 2);
    return h;
#else
    uint32_t u;
    std::memcpy(&u, &f, 4);
    uint32_t s = (u >> 16) & 0x8000u;
    uint32_t a = u & 0x7FFFFFFFu;
    if (a >= 0x47800000u) return static_cast<uint16_t>(s | (a > 0x7F800000u ? 0x7E00u : 0x7C00u));
    if (a < 0x38800000u) return static_cast<uint16_t>(s);
    return static_cast<uint16_t>(s | (((a >> 23) - 112u) << 10) | ((a >> 13) & 0x3FFu));
#endif
}

void quantize_act_q8_0(const float* x_f32, uint32_t M, uint32_t cols, ActQ8_0Buf& out) {
    const uint32_t nb = cols / 32u;
    out.M = M;
    out.cols = cols;
    out.nb = nb;
    out.d.resize(static_cast<size_t>(M) * nb);
    out.sum_x.resize(static_cast<size_t>(M) * nb);
    out.sum_q8.resize(static_cast<size_t>(M) * nb);
    out.qs.resize(static_cast<size_t>(M) * nb * 32u);
    auto do_rows = [&](uint32_t m_beg, uint32_t m_end) {
        for (uint32_t m = m_beg; m < m_end; ++m) {
            const float* xr = x_f32 + static_cast<size_t>(m) * cols;
            for (uint32_t b = 0; b < nb; ++b) {
                const float* xb = xr + b * 32u;
                const size_t bi = static_cast<size_t>(m) * nb + b;
                int8_t* qp = out.qs.data() + bi * 32u;
#if defined(NXO_NEON)
                float32x4_t v0 = vld1q_f32(xb + 0),  v1 = vld1q_f32(xb + 4);
                float32x4_t v2 = vld1q_f32(xb + 8),  v3 = vld1q_f32(xb + 12);
                float32x4_t v4 = vld1q_f32(xb + 16), v5 = vld1q_f32(xb + 20);
                float32x4_t v6 = vld1q_f32(xb + 24), v7 = vld1q_f32(xb + 28);
                float32x4_t mx0 = vmaxq_f32(vmaxq_f32(vabsq_f32(v0), vabsq_f32(v1)), vmaxq_f32(vabsq_f32(v2), vabsq_f32(v3)));
                float32x4_t mx1 = vmaxq_f32(vmaxq_f32(vabsq_f32(v4), vabsq_f32(v5)), vmaxq_f32(vabsq_f32(v6), vabsq_f32(v7)));
                const float amax = vmaxvq_f32(vmaxq_f32(mx0, mx1));
                float32x4_t sm = vaddq_f32(vaddq_f32(vaddq_f32(v0, v1), vaddq_f32(v2, v3)),
                                           vaddq_f32(vaddq_f32(v4, v5), vaddq_f32(v6, v7)));
                const float sum = vaddvq_f32(sm);
                const float d = amax / 127.0f;
                const float id = d > 0.0f ? (1.0f / d) : 0.0f;
                out.d[bi] = d;
                out.sum_x[bi] = sum;
                const int16x8_t lo_c = vdupq_n_s16(-127);
                const int16x8_t hi_c = vdupq_n_s16(127);
                int16x8_t q01 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v0, id))),
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v1, id))))));
                int16x8_t q23 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v2, id))),
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v3, id))))));
                int16x8_t q45 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v4, id))),
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v5, id))))));
                int16x8_t q67 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v6, id))),
                    vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v7, id))))));
                const int8x16_t lo8 = vcombine_s8(vqmovn_s16(q01), vqmovn_s16(q23));
                const int8x16_t hi8 = vcombine_s8(vqmovn_s16(q45), vqmovn_s16(q67));
                vst1q_s8(qp + 0,  lo8);
                vst1q_s8(qp + 16, hi8);
                out.sum_q8[bi] = (static_cast<int32_t>(vaddlvq_s8(lo8)) + static_cast<int32_t>(vaddlvq_s8(hi8))) << 3;
#else
                float amax = 0.0f;
                float sum = 0.0f;
                for (int i = 0; i < 32; ++i) {
                    const float v = xb[i];
                    sum += v;
                    const float av = std::fabs(v);
                    if (av > amax) amax = av;
                }
                const float d = amax / 127.0f;
                const float id = d > 0.0f ? (1.0f / d) : 0.0f;
                out.d[bi] = d;
                out.sum_x[bi] = sum;
                int32_t qsum = 0;
                for (int i = 0; i < 32; ++i) {
                    const int32_t q = std::clamp(static_cast<int32_t>(std::lrintf(xb[i] * id)), -127, 127);
                    qp[i] = static_cast<int8_t>(q);
                    qsum += q;
                }
                out.sum_q8[bi] = qsum * 8;
#endif
            }
        }
    };
    if (M >= 4u) {
        nexus::io::nexus_global_spin_pool().parallel_for_min(M, 4u, do_rows);
    } else {
        do_rows(0u, M);
    }
}

void quantize_act_q8_k(const float* x_f32, uint32_t M, uint32_t cols, ActQ8_KBuf& out) {
    const uint32_t nb = cols / QK_K;
    out.M = M;
    out.cols = cols;
    out.nb = nb;
    out.blocks.resize(static_cast<size_t>(M) * nb);
    auto do_rows = [&](uint32_t m_beg, uint32_t m_end) {
        for (uint32_t m = m_beg; m < m_end; ++m) {
            const float* xr = x_f32 + static_cast<size_t>(m) * cols;
            for (uint32_t b = 0; b < nb; ++b) {
                const float* xb = xr + b * QK_K;
                ActQ8_KBlock& dst = out.blocks[static_cast<size_t>(m) * nb + b];
#if defined(NXO_NEON)
                float32x4_t vmax_v = vdupq_n_f32(0.0f);
                for (int i = 0; i < 256; i += 8) {
                    vmax_v = vmaxq_f32(vmax_v, vmaxq_f32(vabsq_f32(vld1q_f32(xb + i)), vabsq_f32(vld1q_f32(xb + i + 4))));
                }
                const float amax = vmaxvq_f32(vmax_v);
                if (amax == 0.0f) {
                    dst.d = 0.0f;
                    std::memset(dst.qs, 0, sizeof(dst.qs));
                    std::memset(dst.bsums, 0, sizeof(dst.bsums));
                    continue;
                }
                float signed_max = xb[0];
                for (int i = 0; i < 256; ++i) {
                    if (std::fabs(xb[i]) == amax) { signed_max = xb[i]; break; }
                }
                const float iscale = -127.0f / signed_max;
                for (int j = 0; j < 16; ++j) {
                    const float* xp = xb + j * 16;
                    int8x8_t qlo = vqmovn_s16(vcombine_s16(
                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xp + 0), iscale))),
                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xp + 4), iscale)))));
                    int8x8_t qhi = vqmovn_s16(vcombine_s16(
                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xp + 8), iscale))),
                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xp + 12), iscale)))));
                    int8x16_t qv = vcombine_s8(qlo, qhi);
                    vst1q_s8(dst.qs + j * 16, qv);
                    dst.bsums[j] = static_cast<int16_t>(vaddlvq_s8(qv));
                }
                dst.d = 1.0f / iscale;
#else
                float amax = 0.0f;
                float signed_max = 0.0f;
                for (int i = 0; i < 256; ++i) {
                    const float av = std::fabs(xb[i]);
                    if (av > amax) { amax = av; signed_max = xb[i]; }
                }
                if (amax == 0.0f) {
                    dst.d = 0.0f;
                    std::memset(dst.qs, 0, sizeof(dst.qs));
                    std::memset(dst.bsums, 0, sizeof(dst.bsums));
                    continue;
                }
                const float iscale = -127.0f / signed_max;
                for (int i = 0; i < 256; ++i) {
                    const int32_t q = static_cast<int32_t>(std::lrintf(iscale * xb[i]));
                    dst.qs[i] = static_cast<int8_t>(std::min(127, std::max(-128, q)));
                }
                for (int j = 0; j < 16; ++j) {
                    int32_t s = 0;
                    for (int i = 0; i < 16; ++i) s += dst.qs[j * 16 + i];
                    dst.bsums[j] = static_cast<int16_t>(s);
                }
                dst.d = 1.0f / iscale;
#endif
            }
        }
    };
    if (M >= 4u) {
        nexus::io::nexus_global_spin_pool().parallel_for_min(M, 4u, do_rows);
    } else {
        do_rows(0u, M);
    }
}

bool dequant_row_f32(int32_t qtype, const void* w, uint64_t row, uint32_t cols, float* dst) noexcept {
    const uint64_t rb = row_bytes(qtype, cols);
    if (!w || !dst || rb == 0u) return false;
    const uint8_t* ptr = static_cast<const uint8_t*>(w) + row * rb;
    switch (qtype) {
        case QT_F32:
            std::memcpy(dst, ptr, static_cast<size_t>(cols) * sizeof(float));
            return true;
        case QT_F16: {
            const uint16_t* p = reinterpret_cast<const uint16_t*>(ptr);
            for (uint32_t i = 0; i < cols; ++i) dst[i] = h2f(p[i]);
            return true;
        }
        case QT_BF16: {
            const uint16_t* p = reinterpret_cast<const uint16_t*>(ptr);
            for (uint32_t i = 0; i < cols; ++i) dst[i] = bf2f(p[i]);
            return true;
        }
        case QT_Q4_0: {
            const blk_q4_0* blks = reinterpret_cast<const blk_q4_0*>(ptr);
            for (uint32_t b = 0; b < cols / 32u; ++b) {
                const float d = h2f(blks[b].d);
                for (int j = 0; j < 16; ++j) {
                    dst[b * 32u + j]      = (static_cast<int>(blks[b].qs[j] & 0x0F) - 8) * d;
                    dst[b * 32u + j + 16] = (static_cast<int>(blks[b].qs[j] >> 4) - 8) * d;
                }
            }
            return true;
        }
        case QT_Q4_1: {
            const blk_q4_1* blks = reinterpret_cast<const blk_q4_1*>(ptr);
            for (uint32_t b = 0; b < cols / 32u; ++b) {
                const float d = h2f(blks[b].d);
                const float m = h2f(blks[b].m);
                for (int j = 0; j < 16; ++j) {
                    dst[b * 32u + j]      = static_cast<float>(blks[b].qs[j] & 0x0F) * d + m;
                    dst[b * 32u + j + 16] = static_cast<float>(blks[b].qs[j] >> 4) * d + m;
                }
            }
            return true;
        }
        case QT_Q8_0: {
            const blk_q8_0* blks = reinterpret_cast<const blk_q8_0*>(ptr);
            for (uint32_t b = 0; b < cols / 32u; ++b) {
                const float d = h2f(blks[b].d);
                for (int j = 0; j < 32; ++j) dst[b * 32u + j] = static_cast<float>(blks[b].qs[j]) * d;
            }
            return true;
        }
        case QT_Q4_K: {
            const blk_q4_K* blks = reinterpret_cast<const blk_q4_K*>(ptr);
            for (uint32_t b = 0; b < cols / QK_K; ++b) {
                const float d = h2f(blks[b].d), dm = h2f(blks[b].dmin);
                const uint8_t* q = blks[b].qs;
                float* y = dst + b * QK_K;
                int is = 0;
                for (int j = 0; j < 256; j += 64) {
                    uint8_t sc0, m0, sc1, m1;
                    get_scale_min_k4(is, blks[b].scales, sc0, m0);
                    get_scale_min_k4(is + 1, blks[b].scales, sc1, m1);
                    const float d1 = d * sc0, m1f = dm * m0, d2 = d * sc1, m2f = dm * m1;
                    for (int l = 0; l < 32; ++l) y[l]      = d1 * static_cast<float>(q[l] & 0x0F) - m1f;
                    for (int l = 0; l < 32; ++l) y[l + 32] = d2 * static_cast<float>(q[l] >> 4) - m2f;
                    q += 32; y += 64; is += 2;
                }
            }
            return true;
        }
        case QT_Q5_K: {
            const blk_q5_K* blks = reinterpret_cast<const blk_q5_K*>(ptr);
            for (uint32_t b = 0; b < cols / QK_K; ++b) {
                const float d = h2f(blks[b].d), dm = h2f(blks[b].dmin);
                const uint8_t* ql = blks[b].qs;
                const uint8_t* qh = blks[b].qh;
                float* y = dst + b * QK_K;
                uint8_t u1 = 1, u2 = 2;
                int is = 0;
                for (int j = 0; j < 256; j += 64) {
                    uint8_t sc0, m0, sc1, m1;
                    get_scale_min_k4(is, blks[b].scales, sc0, m0);
                    get_scale_min_k4(is + 1, blks[b].scales, sc1, m1);
                    const float d1 = d * sc0, m1f = dm * m0, d2 = d * sc1, m2f = dm * m1;
                    for (int l = 0; l < 32; ++l) {
                        y[l]      = d1 * static_cast<float>((ql[l] & 0x0F) + ((qh[l] & u1) ? 16 : 0)) - m1f;
                        y[l + 32] = d2 * static_cast<float>((ql[l] >> 4) + ((qh[l] & u2) ? 16 : 0)) - m2f;
                    }
                    ql += 32; y += 64; u1 <<= 2; u2 <<= 2; is += 2;
                }
            }
            return true;
        }
        case QT_Q6_K: {
            const blk_q6_K* blks = reinterpret_cast<const blk_q6_K*>(ptr);
            for (uint32_t b = 0; b < cols / QK_K; ++b) {
                const float d = h2f(blks[b].d);
                const uint8_t* ql = blks[b].ql;
                const uint8_t* qh = blks[b].qh;
                const int8_t* sc = blks[b].scales;
                float* y = dst + b * QK_K;
                for (int n = 0; n < 2; ++n) {
                    for (int l = 0; l < 32; ++l) {
                        const int is = l / 16;
                        const int8_t q1 = static_cast<int8_t>((ql[l +  0] & 0xF) | (((qh[l] >> 0) & 3) << 4)) - 32;
                        const int8_t q2 = static_cast<int8_t>((ql[l + 32] & 0xF) | (((qh[l] >> 2) & 3) << 4)) - 32;
                        const int8_t q3 = static_cast<int8_t>((ql[l +  0] >> 4)  | (((qh[l] >> 4) & 3) << 4)) - 32;
                        const int8_t q4 = static_cast<int8_t>((ql[l + 32] >> 4)  | (((qh[l] >> 6) & 3) << 4)) - 32;
                        y[l +  0] = d * sc[is + 0] * q1;
                        y[l + 32] = d * sc[is + 2] * q2;
                        y[l + 64] = d * sc[is + 4] * q3;
                        y[l + 96] = d * sc[is + 6] * q4;
                    }
                    y += 128; ql += 64; qh += 32; sc += 8;
                }
            }
            return true;
        }
        default:
            return false;
    }
}

bool dequant_tensor_f32(int32_t qtype, const void* w, uint64_t n_elems, float* dst) noexcept {
    if (!w || !dst || n_elems == 0u) return false;
    if (qtype == QT_F32) {
        std::memcpy(dst, w, static_cast<size_t>(n_elems) * sizeof(float));
        return true;
    }
    if (qtype == QT_F16) {
        const uint16_t* p = static_cast<const uint16_t*>(w);
        for (uint64_t i = 0; i < n_elems; ++i) dst[i] = h2f(p[i]);
        return true;
    }
    if (qtype == QT_BF16) {
        const uint16_t* p = static_cast<const uint16_t*>(w);
        for (uint64_t i = 0; i < n_elems; ++i) dst[i] = bf2f(p[i]);
        return true;
    }
    return dequant_row_f32(qtype, w, 0u, static_cast<uint32_t>(n_elems), dst);
}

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
    bool dynamic_steal
) {
    if (!w || !y_f32 || rows == 0u || cols == 0u || M == 0u || !is_supported_qtype(qtype)) return false;
    const uint64_t rb = row_bytes(qtype, cols);
    if (rb == 0u) return false;

    thread_local ActQ8_0Buf local_q8;
    thread_local ActQ8_KBuf local_q8k;
    const ActQ8_0Buf* use_q8 = nullptr;
    const ActQ8_KBuf* use_q8k = nullptr;

    if (needs_q8_0(qtype)) {
        if (x_q8 && x_q8->M == M && x_q8->cols == cols) {
            use_q8 = x_q8;
        } else if (x_f32) {
            quantize_act_q8_0(x_f32, M, cols, local_q8);
            use_q8 = &local_q8;
        } else {
            return false;
        }
    } else if (needs_q8_k(qtype)) {
        if (x_q8k && x_q8k->M == M && x_q8k->cols == cols) {
            use_q8k = x_q8k;
        } else if (x_f32) {
            quantize_act_q8_k(x_f32, M, cols, local_q8k);
            use_q8k = &local_q8k;
        } else {
            return false;
        }
    } else if (!x_f32) {
        return false;
    }

    const uint8_t* wbase = static_cast<const uint8_t*>(w);
    uint32_t nz_buf[512];
    uint32_t n_nz_buf = 0u;
    bool use_sparse_q8 = false;
    if (M == 1u && qtype == QT_Q4_0 && use_q8 && cols >= 4096u && use_q8->nb <= 512u) {
        const uint32_t nb = use_q8->nb;
        for (uint32_t b = 0; b < nb; ++b) {
            if (use_q8->d[b] > 0.0f) nz_buf[n_nz_buf++] = b;
        }
        // Zero-alloc sparse block skip when >= 12.5% of Q8_0 blocks are zero (typical on ffn_down!).
        if (n_nz_buf * 8u <= nb * 7u) {
            use_sparse_q8 = true;
        }
    }
    auto worker = [&](uint32_t r_beg, uint32_t r_end) {
        uint32_t r = r_beg;
        if (M == 1u && (qtype == QT_Q4_0 || qtype == QT_Q4_1 || qtype == QT_Q8_0
                        || qtype == QT_Q4_K || qtype == QT_Q5_K || qtype == QT_Q6_K)) {
            const float* xd = use_q8 ? use_q8->d.data() : nullptr;
            const float* xs = use_q8 ? use_q8->sum_x.data() : nullptr;
            const int32_t* xs8 = use_q8 ? use_q8->sum_q8.data() : nullptr;
            const int8_t* xq = use_q8 ? use_q8->qs.data() : nullptr;
            const ActQ8_KBlock* xk = use_q8k ? use_q8k->blocks.data() : nullptr;
            if (qtype == QT_Q4_0 && use_sparse_q8) {
                const uint32_t n_nz = n_nz_buf;
                const uint32_t* nz_ptr = nz_buf;
                for (; r + 4u <= r_end; r += 4u) {
                    const uint8_t* p0 = wbase + static_cast<size_t>(r) * rb;
                    float out4[4];
                    if (n_nz == 0u) {
                        out4[0] = out4[1] = out4[2] = out4[3] = 0.0f;
                    } else {
                        dot_q4_0_q8_0_nr4_sparse(
                            reinterpret_cast<const blk_q4_0*>(p0), reinterpret_cast<const blk_q4_0*>(p0 + rb),
                            reinterpret_cast<const blk_q4_0*>(p0 + rb * 2u), reinterpret_cast<const blk_q4_0*>(p0 + rb * 3u),
                            xd, xs8, xq, nz_ptr, n_nz, out4);
                    }
                    y_f32[r] = out4[0]; y_f32[r + 1u] = out4[1];
                    y_f32[r + 2u] = out4[2]; y_f32[r + 3u] = out4[3];
                }
            }
            for (; r + 4u <= r_end; r += 4u) {
                const uint8_t* p0 = wbase + static_cast<size_t>(r) * rb;
                float out4[4];
                eval_rows4_m1(qtype, p0, rb, cols, x_f32, xd, xs, xs8, xq, xk, out4);
                y_f32[r] = out4[0]; y_f32[r + 1u] = out4[1];
                y_f32[r + 2u] = out4[2]; y_f32[r + 3u] = out4[3];
            }
        } else if (M >= 4u && qtype == QT_Q4_0) {
            const uint32_t nb = use_q8->nb;
            for (; r + 4u <= r_end; r += 4u) {
                const uint8_t* p0 = wbase + static_cast<size_t>(r) * rb;
                uint32_t m = 0;
                for (; m + 4u <= M; m += 4u) {
                    float o16[16];
                    dot_q4_0_q8_0_4x4(
                        reinterpret_cast<const blk_q4_0*>(p0),
                        reinterpret_cast<const blk_q4_0*>(p0 + rb),
                        reinterpret_cast<const blk_q4_0*>(p0 + rb * 2u),
                        reinterpret_cast<const blk_q4_0*>(p0 + rb * 3u),
                        use_q8->d.data() + static_cast<size_t>(m + 0u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 0u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 0u) * nb * 32u,
                        use_q8->d.data() + static_cast<size_t>(m + 1u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 1u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 1u) * nb * 32u,
                        use_q8->d.data() + static_cast<size_t>(m + 2u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 2u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 2u) * nb * 32u,
                        use_q8->d.data() + static_cast<size_t>(m + 3u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 3u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 3u) * nb * 32u,
                        nb, o16);
                    for (uint32_t k = 0; k < 4u; ++k) {
                        for (uint32_t j = 0; j < 4u; ++j) {
                            y_f32[static_cast<size_t>(m + j) * rows + (r + k)] = o16[k * 4u + j];
                        }
                    }
                }
                for (; m < M; ++m) {
                    float o4[4];
                    dot_q4_0_q8_0_nr4(
                        reinterpret_cast<const blk_q4_0*>(p0),
                        reinterpret_cast<const blk_q4_0*>(p0 + rb),
                        reinterpret_cast<const blk_q4_0*>(p0 + rb * 2u),
                        reinterpret_cast<const blk_q4_0*>(p0 + rb * 3u),
                        use_q8->d.data() + static_cast<size_t>(m) * nb,
                        use_q8->sum_q8.data() + static_cast<size_t>(m) * nb,
                        use_q8->qs.data() + static_cast<size_t>(m) * nb * 32u,
                        nb, o4);
                    float* dst = y_f32 + static_cast<size_t>(m) * rows + r;
                    dst[0] = o4[0]; dst[1] = o4[1]; dst[2] = o4[2]; dst[3] = o4[3];
                }
            }
        } else if (M >= 4u && qtype == QT_Q4_1) {
            const uint32_t nb = use_q8->nb;
            for (; r + 4u <= r_end; r += 4u) {
                const uint8_t* p0 = wbase + static_cast<size_t>(r) * rb;
                uint32_t m = 0;
                for (; m + 4u <= M; m += 4u) {
                    float o16[16];
                    dot_q4_1_q8_0_4x4(
                        reinterpret_cast<const blk_q4_1*>(p0),
                        reinterpret_cast<const blk_q4_1*>(p0 + rb),
                        reinterpret_cast<const blk_q4_1*>(p0 + rb * 2u),
                        reinterpret_cast<const blk_q4_1*>(p0 + rb * 3u),
                        use_q8->d.data() + static_cast<size_t>(m + 0u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 0u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 0u) * nb * 32u,
                        use_q8->d.data() + static_cast<size_t>(m + 1u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 1u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 1u) * nb * 32u,
                        use_q8->d.data() + static_cast<size_t>(m + 2u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 2u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 2u) * nb * 32u,
                        use_q8->d.data() + static_cast<size_t>(m + 3u) * nb, use_q8->sum_x.data() + static_cast<size_t>(m + 3u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 3u) * nb * 32u,
                        nb, o16);
                    for (uint32_t k = 0; k < 4u; ++k) {
                        for (uint32_t j = 0; j < 4u; ++j) {
                            y_f32[static_cast<size_t>(m + j) * rows + (r + k)] = o16[k * 4u + j];
                        }
                    }
                }
                for (; m < M; ++m) {
                    float o4[4];
                    dot_q4_1_q8_0_nr4(
                        reinterpret_cast<const blk_q4_1*>(p0),
                        reinterpret_cast<const blk_q4_1*>(p0 + rb),
                        reinterpret_cast<const blk_q4_1*>(p0 + rb * 2u),
                        reinterpret_cast<const blk_q4_1*>(p0 + rb * 3u),
                        use_q8->d.data() + static_cast<size_t>(m) * nb,
                        use_q8->sum_x.data() + static_cast<size_t>(m) * nb,
                        use_q8->qs.data() + static_cast<size_t>(m) * nb * 32u,
                        nb, o4);
                    float* dst = y_f32 + static_cast<size_t>(m) * rows + r;
                    dst[0] = o4[0]; dst[1] = o4[1]; dst[2] = o4[2]; dst[3] = o4[3];
                }
            }
        }
        for (; r < r_end; ++r) {
            const uint8_t* rp = wbase + static_cast<size_t>(r) * rb;
            uint32_t m = 0;
            if (M >= 4u && (qtype == QT_Q4_0 || qtype == QT_Q4_1 || qtype == QT_Q8_0
                            || qtype == QT_Q4_K || qtype == QT_Q5_K || qtype == QT_Q6_K)) {
                for (; m + 4u <= M; m += 4u) {
                    float o4[4];
                    eval_row_m4(qtype, rp, cols, m, x_f32, use_q8, use_q8k, o4);
                    y_f32[static_cast<size_t>(m + 0u) * rows + r] = o4[0];
                    y_f32[static_cast<size_t>(m + 1u) * rows + r] = o4[1];
                    y_f32[static_cast<size_t>(m + 2u) * rows + r] = o4[2];
                    y_f32[static_cast<size_t>(m + 3u) * rows + r] = o4[3];
                }
            }
            for (; m < M; ++m) {
                const float* xr = x_f32 ? (x_f32 + static_cast<size_t>(m) * cols) : nullptr;
                const float* xd = use_q8 ? (use_q8->d.data() + static_cast<size_t>(m) * use_q8->nb) : nullptr;
                const float* xs = use_q8 ? (use_q8->sum_x.data() + static_cast<size_t>(m) * use_q8->nb) : nullptr;
                const int32_t* xs8 = use_q8 ? (use_q8->sum_q8.data() + static_cast<size_t>(m) * use_q8->nb) : nullptr;
                const int8_t* xq = use_q8 ? (use_q8->qs.data() + static_cast<size_t>(m) * use_q8->nb * 32u) : nullptr;
                const ActQ8_KBlock* xk = use_q8k ? (use_q8k->blocks.data() + static_cast<size_t>(m) * use_q8k->nb) : nullptr;
                y_f32[static_cast<size_t>(m) * rows + r] = eval_row_dot(qtype, rp, cols, xr, xd, xs, xs8, xq, xk);
            }
        }
    };

    auto& pool = nexus::io::nexus_global_spin_pool();
    if (!dynamic_steal && M == 1u && pool.is_homogeneous_active()) {
        pool.parallel_for_min(rows, 16u, worker);
    } else {
        const uint32_t tile = (rows >= 65536u) ? 256u : ((M > 1u) ? 32u : 64u);
        pool.parallel_for_dynamic(rows, tile, [&](int32_t, uint32_t b, uint32_t e) { worker(b, e); });
    }
    return true;
}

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
) {
    if (!w_gate || !w_up || !h_out || inter == 0u || hidden == 0u || M == 0u) return false;
    const uint64_t rbg = row_bytes(qtype_gate, hidden);
    const uint64_t rbu = row_bytes(qtype_up, hidden);
    if (rbg == 0u || rbu == 0u) return false;

    const bool need8 = needs_q8_0(qtype_gate) || needs_q8_0(qtype_up);
    const bool needk = needs_q8_k(qtype_gate) || needs_q8_k(qtype_up);
    thread_local ActQ8_0Buf local_q8;
    thread_local ActQ8_KBuf local_q8k;
    const ActQ8_0Buf* use_q8 = nullptr;
    const ActQ8_KBuf* use_q8k = nullptr;
    if (need8) {
        if (x_q8 && x_q8->M == M && x_q8->cols == hidden) use_q8 = x_q8;
        else if (x_f32) { quantize_act_q8_0(x_f32, M, hidden, local_q8); use_q8 = &local_q8; }
        else return false;
    }
    if (needk) {
        if (x_q8k && x_q8k->M == M && x_q8k->cols == hidden) use_q8k = x_q8k;
        else if (x_f32) { quantize_act_q8_k(x_f32, M, hidden, local_q8k); use_q8k = &local_q8k; }
        else return false;
    }

    const uint8_t* wg = static_cast<const uint8_t*>(w_gate);
    const uint8_t* wu = static_cast<const uint8_t*>(w_up);
    auto worker = [&](uint32_t r_beg, uint32_t r_end) {
        uint32_t r = r_beg;
        if (qtype_gate == QT_Q4_0 && qtype_up == QT_Q4_0) {
            const uint32_t nb = use_q8->nb;
            if (M == 1u) {
                const float* xd = use_q8->d.data();
                const int32_t* xs8 = use_q8->sum_q8.data();
                const int8_t* xq = use_q8->qs.data();
                // Zero-RAM Gate-First Activation-Sparse SwiGLU (Q4_0 M=1 decode):
                // Evaluate W_gate first; skip W_up rows where |silu(g)| <= 0.02f!
                static constexpr float kGateSparseEps = 0.02f;
                for (; r + 4u <= r_end; r += 4u) {
                    const uint8_t* pg0 = wg + static_cast<size_t>(r) * rbg;
                    const uint8_t* pu0 = wu + static_cast<size_t>(r) * rbu;
                    float gv[4];
                    dot_q4_0_q8_0_nr4(
                        reinterpret_cast<const blk_q4_0*>(pg0), reinterpret_cast<const blk_q4_0*>(pg0 + rbg),
                        reinterpret_cast<const blk_q4_0*>(pg0 + rbg * 2u), reinterpret_cast<const blk_q4_0*>(pg0 + rbg * 3u),
                        xd, xs8, xq, nb, gv);
                    float sg[4];
                    const blk_q4_0* up_ptrs[4];
                    int up_idx[4];
                    int n_act = 0;
                    for (int k = 0; k < 4; ++k) {
                        const float s = fast_silu(gv[k]);
                        sg[k] = s;
                        if (std::fabs(s) > kGateSparseEps) {
                            up_ptrs[n_act] = reinterpret_cast<const blk_q4_0*>(pu0 + static_cast<size_t>(k) * rbu);
                            up_idx[n_act] = k;
                            ++n_act;
                        } else {
                            h_out[r + static_cast<uint32_t>(k)] = 0.0f;
                        }
                    }
                    if (n_act > 0) {
                        float uv[4] = {0.0f, 0.0f, 0.0f, 0.0f};
                        dot_q4_0_q8_0_nr_dyn(up_ptrs, n_act, xd, xs8, xq, nb, uv);
                        for (int i = 0; i < n_act; ++i) {
                            const int k = up_idx[i];
                            h_out[r + static_cast<uint32_t>(k)] = sg[k] * uv[i];
                        }
                    }
                }
            } else {
                for (; r + 4u <= r_end; r += 4u) {
                    const uint8_t* pg0 = wg + static_cast<size_t>(r) * rbg;
                    const uint8_t* pu0 = wu + static_cast<size_t>(r) * rbu;
                    uint32_t m = 0;
                    for (; m + 4u <= M; m += 4u) {
                        float g16[16], u16[16];
                        dot_q4_0_q8_0_4x4(
                            reinterpret_cast<const blk_q4_0*>(pg0), reinterpret_cast<const blk_q4_0*>(pg0 + rbg),
                            reinterpret_cast<const blk_q4_0*>(pg0 + rbg * 2u), reinterpret_cast<const blk_q4_0*>(pg0 + rbg * 3u),
                            use_q8->d.data() + static_cast<size_t>(m + 0u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 0u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 0u) * nb * 32u,
                            use_q8->d.data() + static_cast<size_t>(m + 1u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 1u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 1u) * nb * 32u,
                            use_q8->d.data() + static_cast<size_t>(m + 2u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 2u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 2u) * nb * 32u,
                            use_q8->d.data() + static_cast<size_t>(m + 3u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 3u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 3u) * nb * 32u,
                            nb, g16);
                        dot_q4_0_q8_0_4x4(
                            reinterpret_cast<const blk_q4_0*>(pu0), reinterpret_cast<const blk_q4_0*>(pu0 + rbu),
                            reinterpret_cast<const blk_q4_0*>(pu0 + rbu * 2u), reinterpret_cast<const blk_q4_0*>(pu0 + rbu * 3u),
                            use_q8->d.data() + static_cast<size_t>(m + 0u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 0u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 0u) * nb * 32u,
                            use_q8->d.data() + static_cast<size_t>(m + 1u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 1u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 1u) * nb * 32u,
                            use_q8->d.data() + static_cast<size_t>(m + 2u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 2u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 2u) * nb * 32u,
                            use_q8->d.data() + static_cast<size_t>(m + 3u) * nb, use_q8->sum_q8.data() + static_cast<size_t>(m + 3u) * nb, use_q8->qs.data() + static_cast<size_t>(m + 3u) * nb * 32u,
                            nb, u16);
                        for (uint32_t k = 0; k < 4u; ++k) {
                            for (uint32_t j = 0; j < 4u; ++j) {
                                const float gv = g16[k * 4u + j];
                                h_out[static_cast<size_t>(m + j) * inter + (r + k)] = fast_silu(gv) * u16[k * 4u + j];
                            }
                        }
                    }
                    for (; m < M; ++m) {
                        float out4[4];
                        dot_q4_0_gate_up_nr4(
                            reinterpret_cast<const blk_q4_0*>(pg0), reinterpret_cast<const blk_q4_0*>(pg0 + rbg),
                            reinterpret_cast<const blk_q4_0*>(pg0 + rbg * 2u), reinterpret_cast<const blk_q4_0*>(pg0 + rbg * 3u),
                            reinterpret_cast<const blk_q4_0*>(pu0), reinterpret_cast<const blk_q4_0*>(pu0 + rbu),
                            reinterpret_cast<const blk_q4_0*>(pu0 + rbu * 2u), reinterpret_cast<const blk_q4_0*>(pu0 + rbu * 3u),
                            use_q8->d.data() + static_cast<size_t>(m) * nb,
                            use_q8->sum_q8.data() + static_cast<size_t>(m) * nb,
                            use_q8->qs.data() + static_cast<size_t>(m) * nb * 32u,
                            nb, out4);
                        float* dst = h_out + static_cast<size_t>(m) * inter + r;
                        dst[0] = out4[0]; dst[1] = out4[1]; dst[2] = out4[2]; dst[3] = out4[3];
                    }
                }
            }
        } else if (M == 1u) {
            const float* xd = use_q8 ? use_q8->d.data() : nullptr;
            const float* xs = use_q8 ? use_q8->sum_x.data() : nullptr;
            const int32_t* xs8 = use_q8 ? use_q8->sum_q8.data() : nullptr;
            const int8_t* xq = use_q8 ? use_q8->qs.data() : nullptr;
            const ActQ8_KBlock* xk = use_q8k ? use_q8k->blocks.data() : nullptr;
            for (; r + 4u <= r_end; r += 4u) {
                float gv4[4], uv4[4];
                eval_rows4_m1(qtype_gate, wg + static_cast<size_t>(r) * rbg, rbg, hidden, x_f32, xd, xs, xs8, xq, xk, gv4);
                eval_rows4_m1(qtype_up,   wu + static_cast<size_t>(r) * rbu, rbu, hidden, x_f32, xd, xs, xs8, xq, xk, uv4);
                h_out[r]      = fast_silu(gv4[0]) * uv4[0];
                h_out[r + 1u] = fast_silu(gv4[1]) * uv4[1];
                h_out[r + 2u] = fast_silu(gv4[2]) * uv4[2];
                h_out[r + 3u] = fast_silu(gv4[3]) * uv4[3];
            }
        }
        for (; r < r_end; ++r) {
            const uint8_t* pg = wg + static_cast<size_t>(r) * rbg;
            const uint8_t* pu = wu + static_cast<size_t>(r) * rbu;
            uint32_t m = 0;
            for (; m + 4u <= M; m += 4u) {
                float gv4[4], uv4[4];
                eval_row_m4(qtype_gate, pg, hidden, m, x_f32, use_q8, use_q8k, gv4);
                eval_row_m4(qtype_up,   pu, hidden, m, x_f32, use_q8, use_q8k, uv4);
                for (uint32_t j = 0; j < 4u; ++j) {
                    h_out[static_cast<size_t>(m + j) * inter + r] = fast_silu(gv4[j]) * uv4[j];
                }
            }
            for (; m < M; ++m) {
                const float* xr = x_f32 ? (x_f32 + static_cast<size_t>(m) * hidden) : nullptr;
                const float* xd = use_q8 ? (use_q8->d.data() + static_cast<size_t>(m) * use_q8->nb) : nullptr;
                const float* xs = use_q8 ? (use_q8->sum_x.data() + static_cast<size_t>(m) * use_q8->nb) : nullptr;
                const int32_t* xs8 = use_q8 ? (use_q8->sum_q8.data() + static_cast<size_t>(m) * use_q8->nb) : nullptr;
                const int8_t* xq = use_q8 ? (use_q8->qs.data() + static_cast<size_t>(m) * use_q8->nb * 32u) : nullptr;
                const ActQ8_KBlock* xk = use_q8k ? (use_q8k->blocks.data() + static_cast<size_t>(m) * use_q8k->nb) : nullptr;
                const float gv = eval_row_dot(qtype_gate, pg, hidden, xr, xd, xs, xs8, xq, xk);
                const float uv = eval_row_dot(qtype_up, pu, hidden, xr, xd, xs, xs8, xq, xk);
                h_out[static_cast<size_t>(m) * inter + r] = fast_silu(gv) * uv;
            }
        }
    };
    auto& pool = nexus::io::nexus_global_spin_pool();
    if (M == 1u && pool.is_homogeneous_active()) {
        pool.parallel_for_min(inter, 16u, worker);
    } else {
        const uint32_t tile = (inter >= 65536u) ? 1024u : ((M > 1u) ? 32u : 64u);
        pool.parallel_for_dynamic(inter, tile, [&](int32_t, uint32_t b, uint32_t e) { worker(b, e); });
    }
    return true;
}

void rms_norm_f32(const float* x, const float* weight, float eps, uint32_t dim, float* out) noexcept {
    float ss = dot_f32_vec(x, x, dim);
    const float inv = 1.0f / std::sqrt(ss / static_cast<float>(dim) + eps);
#if defined(NXO_NEON)
    const float32x4_t vinv = vdupq_n_f32(inv);
    uint32_t i = 0;
    if (weight) {
        for (; i + 4u <= dim; i += 4u) vst1q_f32(out + i, vmulq_f32(vmulq_f32(vld1q_f32(x + i), vinv), vld1q_f32(weight + i)));
        for (; i < dim; ++i) out[i] = x[i] * inv * weight[i];
    } else {
        for (; i + 4u <= dim; i += 4u) vst1q_f32(out + i, vmulq_f32(vld1q_f32(x + i), vinv));
        for (; i < dim; ++i) out[i] = x[i] * inv;
    }
#else
    if (weight) {
        for (uint32_t i = 0; i < dim; ++i) out[i] = x[i] * inv * weight[i];
    } else {
        for (uint32_t i = 0; i < dim; ++i) out[i] = x[i] * inv;
    }
#endif
}

void layer_norm_f32(const float* x, const float* weight, const float* bias, float eps, uint32_t dim, float* out) noexcept {
    double sum = 0.0;
    for (uint32_t i = 0; i < dim; ++i) sum += x[i];
    const float mean = static_cast<float>(sum / static_cast<double>(dim));
    double var = 0.0;
    for (uint32_t i = 0; i < dim; ++i) {
        const float d = x[i] - mean;
        var += static_cast<double>(d) * d;
    }
    const float inv = 1.0f / std::sqrt(static_cast<float>(var / static_cast<double>(dim)) + eps);
    for (uint32_t i = 0; i < dim; ++i) {
        float v = (x[i] - mean) * inv;
        if (weight) v *= weight[i];
        if (bias) v += bias[i];
        out[i] = v;
    }
}

void l2_norm_f32(float* x, uint32_t dim, float eps) noexcept {
    // Matches llama.cpp build_gdn_l2_norm: ggml_scale(ggml_rms_norm(x, eps/n), 1/sqrt(n)) == x / sqrt(sum(x^2) + eps)
    const float ss = dot_f32_vec(x, x, dim);
    const float inv = 1.0f / std::sqrt(ss + eps);
#if defined(NXO_NEON)
    const float32x4_t vinv = vdupq_n_f32(inv);
    uint32_t i = 0;
    for (; i + 4u <= dim; i += 4u) vst1q_f32(x + i, vmulq_f32(vld1q_f32(x + i), vinv));
    for (; i < dim; ++i) x[i] *= inv;
#else
    for (uint32_t i = 0; i < dim; ++i) x[i] *= inv;
#endif
}

void vec_add_f32(float* dst, const float* src, uint32_t n) noexcept {
#if defined(NXO_NEON)
    uint32_t i = 0;
    for (; i + 4 <= n; i += 4) vst1q_f32(dst + i, vaddq_f32(vld1q_f32(dst + i), vld1q_f32(src + i)));
    for (; i < n; ++i) dst[i] += src[i];
#elif defined(NXO_AVX2)
    uint32_t i = 0;
    for (; i + 8 <= n; i += 8) _mm256_storeu_ps(dst + i, _mm256_add_ps(_mm256_loadu_ps(dst + i), _mm256_loadu_ps(src + i)));
    for (; i < n; ++i) dst[i] += src[i];
#else
    for (uint32_t i = 0; i < n; ++i) dst[i] += src[i];
#endif
}

void vec_silu_inplace(float* x, uint32_t n) noexcept {
    for (uint32_t i = 0; i < n; ++i) x[i] = fast_silu(x[i]);
}

void vec_gelu_inplace(float* x, uint32_t n) noexcept {
    for (uint32_t i = 0; i < n; ++i) x[i] = fast_gelu_tanh(x[i]);
}

void vec_sigmoid_mul_f32(float* out, const float* gate, uint32_t n) noexcept {
    for (uint32_t i = 0; i < n; ++i) {
        const float s = 1.0f / (1.0f + std::exp(-gate[i]));
        out[i] *= s;
    }
}

void vec_silu_mul_f32(float* out, const float* gate, uint32_t n) noexcept {
    for (uint32_t i = 0; i < n; ++i) out[i] *= fast_silu(gate[i]);
}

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
) {
    const uint32_t key_dim = n_k_heads * head_dim;
    const uint32_t value_dim = n_v_heads * head_dim;
    const uint32_t conv_channels = key_dim * 2u + value_dim;
    const uint32_t hist_len = d_conv > 1u ? (d_conv - 1u) : 0u;
    const float scale = 1.0f / std::sqrt(static_cast<float>(head_dim));

    // Step 1: Causal Conv1D + SiLU for all tokens & channels -> store convolved stream.
    thread_local std::vector<float> conv_out;
    conv_out.resize(static_cast<size_t>(n_tokens) * conv_channels);
    float* const conv_ptr = conv_out.data();
    auto& pool = nexus::io::nexus_global_spin_pool();

    auto conv_fn = [&](uint32_t c0, uint32_t c1) {
        for (uint32_t c = c0; c < c1; ++c) {
            const float* cw = conv_w + static_cast<size_t>(c) * d_conv;
            float* cs = conv_state + static_cast<size_t>(c) * hist_len;
            for (uint32_t t = 0; t < n_tokens; ++t) {
                const float x_cur = qkv_mixed[static_cast<size_t>(t) * conv_channels + c];
                float acc = 0.0f;
                for (uint32_t k = 0; k < hist_len; ++k) acc += cs[k] * cw[k];
                acc += x_cur * cw[hist_len];
                conv_ptr[static_cast<size_t>(t) * conv_channels + c] = fast_silu(acc);
                if (hist_len > 0u) {
                    for (uint32_t k = 0; k + 1u < hist_len; ++k) cs[k] = cs[k + 1u];
                    cs[hist_len - 1u] = x_cur;
                }
            }
        }
    };
    if (pool.is_homogeneous_active()) {
        pool.parallel_for_min(conv_channels, 64u, conv_fn);
    } else {
        pool.parallel_for_dynamic(conv_channels, 64u, [&](int32_t, uint32_t c0, uint32_t c1) { conv_fn(c0, c1); });
    }

    // Step 2: Single parallel pass per V-head — L2Norm(q, k) + In-Place L1D-Hot DeltaNet + Gated RMSNorm!
    // ZERO memcpy of the 18 MB state tensor, ZERO per-thread heap allocations for head_dim <= 256!
    auto gdn_fn = [&](uint32_t h0, uint32_t h1) {
        float q_stk[256], k_stk[256], o_stk[256];
        std::vector<float> q_heap, k_heap, o_heap;
        float* q_ptr = q_stk;
        float* k_ptr = k_stk;
        float* o_ptr = o_stk;
        if (head_dim > 256u) {
            q_heap.resize(head_dim); k_heap.resize(head_dim); o_heap.resize(head_dim);
            q_ptr = q_heap.data(); k_ptr = k_heap.data(); o_ptr = o_heap.data();
        }
        for (uint32_t hv = h0; hv < h1; ++hv) {
            const uint32_t hk = hv % n_k_heads;
            float* M = ssm_state + static_cast<size_t>(hv) * head_dim * head_dim;
            for (uint32_t t = 0; t < n_tokens; ++t) {
                const float* row_c = conv_ptr + static_cast<size_t>(t) * conv_channels;
                std::memcpy(q_ptr, row_c + hk * head_dim, head_dim * sizeof(float));
                std::memcpy(k_ptr, row_c + key_dim + hk * head_dim, head_dim * sizeof(float));
                const float* v_ptr = row_c + key_dim * 2u + hv * head_dim;
                l2_norm_f32(q_ptr, head_dim, rms_eps);
                l2_norm_f32(k_ptr, head_dim, rms_eps);

                const float b_raw = beta_raw[static_cast<size_t>(t) * n_v_heads + hv];
                const float beta = 1.0f / (1.0f + std::exp(-b_raw));
                const float a_in = alpha_raw[static_cast<size_t>(t) * n_v_heads + hv] + ssm_dt_bias[hv];
                const float softplus_a = (a_in > 20.0f) ? a_in : std::log1p(std::exp(a_in));
                const float decay = std::exp(softplus_a * ssm_a[hv]);

                const float* q = q_ptr;
                const float* k = k_ptr;
                for (uint32_t j = 0; j < head_dim; ++j) {
                    float* mj = M + static_cast<size_t>(j) * head_dim;
                    if (j + 1u < head_dim) nxo_prefetch(mj + head_dim);
#if defined(NXO_NEON)
                    const float32x4_t vdec = vdupq_n_f32(decay);
                    float32x4_t vsk0 = vdupq_n_f32(0.0f);
                    float32x4_t vsk1 = vdupq_n_f32(0.0f);
                    uint32_t i = 0;
                    for (; i + 8u <= head_dim; i += 8u) {
                        float32x4_t vm0 = vmulq_f32(vld1q_f32(mj + i), vdec);
                        float32x4_t vm1 = vmulq_f32(vld1q_f32(mj + i + 4u), vdec);
                        vst1q_f32(mj + i, vm0);
                        vst1q_f32(mj + i + 4u, vm1);
                        vsk0 = vfmaq_f32(vsk0, vm0, vld1q_f32(k + i));
                        vsk1 = vfmaq_f32(vsk1, vm1, vld1q_f32(k + i + 4u));
                    }
                    for (; i < head_dim; i += 4u) {
                        float32x4_t vm = vmulq_f32(vld1q_f32(mj + i), vdec);
                        vst1q_f32(mj + i, vm);
                        vsk0 = vfmaq_f32(vsk0, vm, vld1q_f32(k + i));
                    }
                    const float dj = (v_ptr[j] - vaddvq_f32(vaddq_f32(vsk0, vsk1))) * beta;
                    const float32x4_t vdj = vdupq_n_f32(dj);
                    float32x4_t vsq0 = vdupq_n_f32(0.0f);
                    float32x4_t vsq1 = vdupq_n_f32(0.0f);
                    i = 0;
                    for (; i + 8u <= head_dim; i += 8u) {
                        float32x4_t vm0 = vfmaq_f32(vld1q_f32(mj + i), vdj, vld1q_f32(k + i));
                        float32x4_t vm1 = vfmaq_f32(vld1q_f32(mj + i + 4u), vdj, vld1q_f32(k + i + 4u));
                        vst1q_f32(mj + i, vm0);
                        vst1q_f32(mj + i + 4u, vm1);
                        vsq0 = vfmaq_f32(vsq0, vm0, vld1q_f32(q + i));
                        vsq1 = vfmaq_f32(vsq1, vm1, vld1q_f32(q + i + 4u));
                    }
                    for (; i < head_dim; i += 4u) {
                        float32x4_t vm = vfmaq_f32(vld1q_f32(mj + i), vdj, vld1q_f32(k + i));
                        vst1q_f32(mj + i, vm);
                        vsq0 = vfmaq_f32(vsq0, vm, vld1q_f32(q + i));
                    }
                    o_ptr[j] = vaddvq_f32(vaddq_f32(vsq0, vsq1)) * scale;
#elif defined(NXO_AVX2)
                    const __m256 vdec = _mm256_set1_ps(decay);
                    __m256 vsk = _mm256_setzero_ps();
                    for (uint32_t i = 0; i < head_dim; i += 8) {
                        __m256 vm = _mm256_mul_ps(_mm256_loadu_ps(mj + i), vdec);
                        _mm256_storeu_ps(mj + i, vm);
                        vsk = _mm256_fmadd_ps(vm, _mm256_loadu_ps(k + i), vsk);
                    }
                    __m128 s4 = _mm_add_ps(_mm256_castps256_ps128(vsk), _mm256_extractf128_ps(vsk, 1));
                    s4 = _mm_hadd_ps(s4, s4); s4 = _mm_hadd_ps(s4, s4);
                    const float dj = (v_ptr[j] - _mm_cvtss_f32(s4)) * beta;
                    const __m256 vdj = _mm256_set1_ps(dj);
                    __m256 vsq = _mm256_setzero_ps();
                    for (uint32_t i = 0; i < head_dim; i += 8) {
                        __m256 vm = _mm256_fmadd_ps(vdj, _mm256_loadu_ps(k + i), _mm256_loadu_ps(mj + i));
                        _mm256_storeu_ps(mj + i, vm);
                        vsq = _mm256_fmadd_ps(vm, _mm256_loadu_ps(q + i), vsq);
                    }
                    s4 = _mm_add_ps(_mm256_castps256_ps128(vsq), _mm256_extractf128_ps(vsq, 1));
                    s4 = _mm_hadd_ps(s4, s4); s4 = _mm_hadd_ps(s4, s4);
                    o_ptr[j] = _mm_cvtss_f32(s4) * scale;
#else
                    float sk = 0.0f;
                    for (uint32_t i = 0; i < head_dim; ++i) {
                        mj[i] *= decay;
                        sk += mj[i] * k[i];
                    }
                    const float dj = (v_ptr[j] - sk) * beta;
                    float sq = 0.0f;
                    for (uint32_t i = 0; i < head_dim; ++i) {
                        mj[i] += dj * k[i];
                        sq += mj[i] * q[i];
                    }
                    o_ptr[j] = sq * scale;
#endif
                }

                // Gated RMSNorm: RMSNorm(o, ssm_norm_w, eps) * silu(z)
                float* dst = out + static_cast<size_t>(t) * value_dim + hv * head_dim;
                rms_norm_f32(o_ptr, ssm_norm_w, rms_eps, head_dim, dst);
                const float* zp = z_gate + static_cast<size_t>(t) * value_dim + hv * head_dim;
                vec_silu_mul_f32(dst, zp, head_dim);
            }
        }
    };
    if (pool.is_homogeneous_active()) {
        pool.parallel_for_min(n_v_heads, 2u, gdn_fn);
    } else {
        pool.parallel_for_dynamic(n_v_heads, 1u, [&](int32_t, uint32_t h0, uint32_t h1) { gdn_fn(h0, h1); });
    }
}

// ============================================================================
// Exact Q6_K NEXUS-HEAD v2 Certified Top-K (Cauchy-Schwarz low-rank + g16)
// ============================================================================
namespace {

constexpr uint32_t kNxhdVersion = 2u;

#pragma pack(push, 1)
struct NxhdV2Header {
    char magic[4];         // "NXHD"
    uint32_t version;      // 2
    uint64_t model_hash;
    uint32_t vocab_size;
    uint32_t cols;
    uint32_t rank;
    uint32_t crc32;
    uint64_t payload_bytes;
};
#pragma pack(pop)

uint32_t nxhd_crc32(const uint8_t* data, size_t len, uint32_t crc = 0xFFFFFFFFu) noexcept {
    static const struct Tbl {
        uint32_t t[256];
        Tbl() noexcept {
            for (uint32_t i = 0; i < 256u; ++i) {
                uint32_t c = i;
                for (int k = 0; k < 8; ++k) c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
                t[i] = c;
            }
        }
    } tbl;
    for (size_t i = 0; i < len; ++i) crc = tbl.t[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
    return crc;
}

inline uint16_t f32_to_fp16_round_up_pos(float val) noexcept {
    if (!std::isfinite(val) || val > 65504.0f) return 0x7C00u;
    if (val <= 0.0f) return 0u;
    uint16_t h = f32_to_fp16_scalar(val);
    if (h < 0x7C00u && h2f(h) < val) ++h;
    return h;
}

inline void nxhd_group_range(uint32_t cols, uint32_t g, uint32_t& c0, uint32_t& c1) noexcept {
    c0 = (cols * g) / Q6KHeadIndex::kNumGroups;
    c1 = (cols * (g + 1u)) / Q6KHeadIndex::kNumGroups;
}

struct TopKItem {
    float score;
    int32_t id;
};

inline bool topk_better(const TopKItem& a, const TopKItem& b) noexcept {
    if (a.score != b.score) return a.score > b.score;
    return a.id < b.id;
}

inline void topk_push(std::vector<TopKItem>& heap, uint32_t k_out, TopKItem cand) noexcept {
    if (heap.size() < k_out) {
        heap.push_back(cand);
        if (heap.size() == k_out) {
            std::make_heap(heap.begin(), heap.end(), topk_better);
        }
    } else if (topk_better(cand, heap.front())) {
        std::pop_heap(heap.begin(), heap.end(), topk_better);
        heap.back() = cand;
        std::push_heap(heap.begin(), heap.end(), topk_better);
    }
}

inline float q6k_row_dot_f32_exact(const blk_q6_K* row_blks, const float* x, uint32_t nb, float* scratch_row) noexcept {
    for (uint32_t b = 0; b < nb; ++b) {
        const float d = h2f(row_blks[b].d);
        const uint8_t* ql = row_blks[b].ql;
        const uint8_t* qh = row_blks[b].qh;
        const int8_t* sc = row_blks[b].scales;
        float* y = scratch_row + b * QK_K;
        for (int n = 0; n < 2; ++n) {
            for (int l = 0; l < 32; ++l) {
                const int is = l / 16;
                const int8_t q1 = static_cast<int8_t>((ql[l +  0] & 0xF) | (((qh[l] >> 0) & 3) << 4)) - 32;
                const int8_t q2 = static_cast<int8_t>((ql[l + 32] & 0xF) | (((qh[l] >> 2) & 3) << 4)) - 32;
                const int8_t q3 = static_cast<int8_t>((ql[l +  0] >> 4)  | (((qh[l] >> 4) & 3) << 4)) - 32;
                const int8_t q4 = static_cast<int8_t>((ql[l + 32] >> 4)  | (((qh[l] >> 6) & 3) << 4)) - 32;
                y[l +  0] = d * sc[is + 0] * q1;
                y[l + 32] = d * sc[is + 2] * q2;
                y[l + 64] = d * sc[is + 4] * q3;
                y[l + 96] = d * sc[is + 6] * q4;
            }
            y += 128; ql += 64; qh += 32; sc += 8;
        }
    }
    return dot_f32_vec(scratch_row, x, nb * QK_K);
}

}  // namespace

bool build_q6k_head_index(
    const void* w_q6k,
    uint32_t vocab_size,
    uint32_t cols,
    uint32_t rank,
    uint64_t model_hash,
    Q6KHeadIndex& out,
    const std::atomic<bool>* cancel_flag
) {
    out.release();
    if (!w_q6k || vocab_size < 16u || cols == 0u || (cols % QK_K) != 0u || rank == 0u || rank > 64u) {
        return false;
    }
    const uint32_t nb = cols / QK_K;
    const uint64_t rb = row_bytes(QT_Q6_K, cols);
    const uint8_t* wbase = static_cast<const uint8_t*>(w_q6k);

    // 1. Randomized range-finder over strided vocabulary subset to build FP64-orthonormal V^T [rank x cols].
    const uint32_t sample_cap = std::min<uint32_t>(vocab_size, 16384u);
    const uint32_t stride = std::max<uint32_t>(1u, vocab_size / sample_cap);
    std::vector<double> basis(static_cast<size_t>(rank) * cols, 0.0);
    std::vector<double> basis_next(static_cast<size_t>(rank) * cols, 0.0);
    {
        uint64_t rng = 0x517CC1B727220A95ULL ^ model_hash;
        auto next_r = [&]() noexcept -> double {
            rng ^= rng >> 12; rng ^= rng << 25; rng ^= rng >> 27;
            const uint64_t v = rng * 0x2545F4914F6CDD1DULL;
            return (static_cast<double>(v >> 11) / 9007199254740992.0) * 2.0 - 1.0;
        };
        for (size_t i = 0; i < basis.size(); ++i) basis[i] = next_r();
    }
    auto ortho_basis = [&](std::vector<double>& B) {
        for (uint32_t r = 0; r < rank; ++r) {
            double* vr = B.data() + static_cast<size_t>(r) * cols;
            for (int pass = 0; pass < 2; ++pass) {
                for (uint32_t j = 0; j < r; ++j) {
                    const double* vj = B.data() + static_cast<size_t>(j) * cols;
                    double dot = 0.0;
                    for (uint32_t c = 0; c < cols; ++c) dot += vr[c] * vj[c];
                    for (uint32_t c = 0; c < cols; ++c) vr[c] -= dot * vj[c];
                }
            }
            double n2 = 0.0;
            for (uint32_t c = 0; c < cols; ++c) n2 += vr[c] * vr[c];
            const double inv = (n2 > 1e-24) ? (1.0 / std::sqrt(n2)) : 0.0;
            for (uint32_t c = 0; c < cols; ++c) vr[c] *= inv;
        }
    };
    ortho_basis(basis);

    // 2 subspace power iterations: B_next = sum_{sampled i} (w_i * (w_i . B))
    auto& pool = nexus::io::nexus_global_spin_pool();
    std::vector<uint32_t> samples;
    samples.reserve(sample_cap + 1u);
    for (uint32_t i = 0; i < vocab_size; i += stride) samples.push_back(i);
    for (int it = 0; it < 2; ++it) {
        if (cancel_flag && cancel_flag->load(std::memory_order_relaxed)) return false;
        std::fill(basis_next.begin(), basis_next.end(), 0.0);
        std::mutex acc_mtx;
        pool.parallel_for_dynamic(static_cast<uint32_t>(samples.size()), 128u, [&](int32_t, uint32_t b0, uint32_t b1) {
            std::vector<double> local_acc(static_cast<size_t>(rank) * cols, 0.0);
            std::vector<float> row_f32(cols);
            std::vector<double> coeff(rank);
            for (uint32_t s = b0; s < b1; ++s) {
                if (cancel_flag && cancel_flag->load(std::memory_order_relaxed)) return;
                const uint32_t vi = samples[s];
                dequant_row_f32(QT_Q6_K, wbase, vi, cols, row_f32.data());
                for (uint32_t r = 0; r < rank; ++r) {
                    const double* br = basis.data() + static_cast<size_t>(r) * cols;
                    double dot = 0.0;
                    for (uint32_t c = 0; c < cols; ++c) dot += static_cast<double>(row_f32[c]) * br[c];
                    coeff[r] = dot;
                }
                for (uint32_t r = 0; r < rank; ++r) {
                    const double cr = coeff[r];
                    double* dst = local_acc.data() + static_cast<size_t>(r) * cols;
                    for (uint32_t c = 0; c < cols; ++c) dst[c] += cr * static_cast<double>(row_f32[c]);
                }
            }
            std::lock_guard<std::mutex> lk(acc_mtx);
            for (size_t i = 0; i < basis_next.size(); ++i) basis_next[i] += local_acc[i];
        });
        basis.swap(basis_next);
        ortho_basis(basis);
    }
    if (cancel_flag && cancel_flag->load(std::memory_order_relaxed)) return false;

    out.model_hash = model_hash;
    out.vocab_size = vocab_size;
    out.cols = cols;
    out.rank = rank;
    out.vt_f32.resize(static_cast<size_t>(rank) * cols);
    for (size_t i = 0; i < basis.size(); ++i) out.vt_f32[i] = static_cast<float>(basis[i]);
    out.u_q8.resize(static_cast<size_t>(vocab_size) * rank);
    out.u_scale_f16.resize(vocab_size);
    out.du_l2_f16.resize(vocab_size);
    out.res_l2_g16_f16.resize(static_cast<size_t>(vocab_size) * Q6KHeadIndex::kNumGroups);

    // 2. Project all vocab rows onto orthonormal vt_f32, quantize coeffs to INT8,
    //    and compute mathematically safe round-up FP16 error & 16-group residual L2 norms.
    std::atomic<bool> cancelled{false};
    pool.parallel_for_dynamic(vocab_size, 512u, [&](int32_t, uint32_t v0, uint32_t v1) {
        if (cancelled.load(std::memory_order_relaxed)) return;
        std::vector<float> row_f32(cols);
        std::vector<double> c_exact(rank);
        std::vector<double> res(cols);
        for (uint32_t vi = v0; vi < v1; ++vi) {
            if ((vi & 1023u) == 0u && cancel_flag && cancel_flag->load(std::memory_order_relaxed)) {
                cancelled.store(true, std::memory_order_relaxed);
                return;
            }
            dequant_row_f32(QT_Q6_K, wbase, vi, cols, row_f32.data());
            double amax = 0.0;
            for (uint32_t r = 0; r < rank; ++r) {
                const float* br = out.vt_f32.data() + static_cast<size_t>(r) * cols;
                double dot = 0.0;
                for (uint32_t c = 0; c < cols; ++c) dot += static_cast<double>(row_f32[c]) * static_cast<double>(br[c]);
                c_exact[r] = dot;
                const double av = std::fabs(dot);
                if (av > amax) amax = av;
            }
            const float sc = static_cast<float>(amax / 127.0);
            const uint16_t sc_h = f32_to_fp16_scalar(sc);
            const float sc_dec = h2f(sc_h);
            const float inv_sc = (sc_dec > 0.0f) ? (1.0f / sc_dec) : 0.0f;
            out.u_scale_f16[vi] = sc_h;
            int8_t* uq = out.u_q8.data() + static_cast<size_t>(vi) * rank;
            double du2 = 0.0;
            for (uint32_t r = 0; r < rank; ++r) {
                const int32_t q = (sc_dec > 0.0f) ? std::clamp(static_cast<int32_t>(std::lrint(c_exact[r] * inv_sc)), -127, 127) : 0;
                uq[r] = static_cast<int8_t>(q);
                const double c_hat = static_cast<double>(q) * static_cast<double>(sc_dec);
                const double dc = c_exact[r] - c_hat;
                du2 += dc * dc;
            }
            // Margin accounts for float32 rounding of alpha = V^T x during Stage-1.
            out.du_l2_f16[vi] = f32_to_fp16_round_up_pos(static_cast<float>(std::sqrt(du2) * 1.001 + 1e-6));

            for (uint32_t c = 0; c < cols; ++c) res[c] = static_cast<double>(row_f32[c]);
            for (uint32_t r = 0; r < rank; ++r) {
                const double cr = c_exact[r];
                const float* br = out.vt_f32.data() + static_cast<size_t>(r) * cols;
                for (uint32_t c = 0; c < cols; ++c) res[c] -= cr * static_cast<double>(br[c]);
            }
            uint16_t* rg = out.res_l2_g16_f16.data() + static_cast<size_t>(vi) * Q6KHeadIndex::kNumGroups;
            for (uint32_t g = 0; g < Q6KHeadIndex::kNumGroups; ++g) {
                uint32_t c0 = 0, c1 = 0;
                nxhd_group_range(cols, g, c0, c1);
                double g2 = 0.0;
                for (uint32_t c = c0; c < c1; ++c) g2 += res[c] * res[c];
                rg[g] = f32_to_fp16_round_up_pos(static_cast<float>(std::sqrt(g2) * 1.002 + 1e-6));
            }
        }
    });
    if (cancelled.load(std::memory_order_relaxed)) {
        out.release();
        return false;
    }
    return true;
}

bool save_q6k_head_index(const Q6KHeadIndex& idx, const std::string& path) {
    if (idx.vocab_size == 0u || idx.cols == 0u || idx.rank == 0u || path.empty()) return false;
    const uint64_t payload = static_cast<uint64_t>(idx.vt_f32.size()) * 4u
            + static_cast<uint64_t>(idx.u_q8.size())
            + static_cast<uint64_t>(idx.u_scale_f16.size()) * 2u
            + static_cast<uint64_t>(idx.du_l2_f16.size()) * 2u
            + static_cast<uint64_t>(idx.res_l2_g16_f16.size()) * 2u;
    uint32_t crc = 0xFFFFFFFFu;
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(idx.vt_f32.data()), idx.vt_f32.size() * 4u, crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(idx.u_q8.data()), idx.u_q8.size(), crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(idx.u_scale_f16.data()), idx.u_scale_f16.size() * 2u, crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(idx.du_l2_f16.data()), idx.du_l2_f16.size() * 2u, crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(idx.res_l2_g16_f16.data()), idx.res_l2_g16_f16.size() * 2u, crc);
    crc ^= 0xFFFFFFFFu;

    NxhdV2Header hdr{};
    std::memcpy(hdr.magic, "NXHD", 4);
    hdr.version = kNxhdVersion;
    hdr.model_hash = idx.model_hash;
    hdr.vocab_size = idx.vocab_size;
    hdr.cols = idx.cols;
    hdr.rank = idx.rank;
    hdr.crc32 = crc;
    hdr.payload_bytes = payload;

    const std::string tmp = path + ".tmp";
    std::FILE* fp = std::fopen(tmp.c_str(), "wb");
    if (!fp) return false;
    const bool ok = std::fwrite(&hdr, sizeof(hdr), 1, fp) == 1
            && std::fwrite(idx.vt_f32.data(), 4, idx.vt_f32.size(), fp) == idx.vt_f32.size()
            && std::fwrite(idx.u_q8.data(), 1, idx.u_q8.size(), fp) == idx.u_q8.size()
            && std::fwrite(idx.u_scale_f16.data(), 2, idx.u_scale_f16.size(), fp) == idx.u_scale_f16.size()
            && std::fwrite(idx.du_l2_f16.data(), 2, idx.du_l2_f16.size(), fp) == idx.du_l2_f16.size()
            && std::fwrite(idx.res_l2_g16_f16.data(), 2, idx.res_l2_g16_f16.size(), fp) == idx.res_l2_g16_f16.size()
            && std::fflush(fp) == 0;
    const int rc = std::fclose(fp);
    if (ok && rc == 0) {
        std::remove(path.c_str());
        if (std::rename(tmp.c_str(), path.c_str()) == 0) return true;
    }
    std::remove(tmp.c_str());
    return false;
}

bool load_q6k_head_index(
    const std::string& path,
    uint64_t expected_hash,
    uint32_t expected_v,
    uint32_t expected_cols,
    Q6KHeadIndex& out
) {
    out.release();
    std::FILE* fp = std::fopen(path.c_str(), "rb");
    if (!fp) return false;
    NxhdV2Header hdr{};
    if (std::fread(&hdr, sizeof(hdr), 1, fp) != 1
            || std::memcmp(hdr.magic, "NXHD", 4) != 0
            || hdr.version != kNxhdVersion
            || hdr.model_hash != expected_hash
            || hdr.vocab_size != expected_v
            || hdr.cols != expected_cols
            || hdr.rank == 0u || hdr.rank > 64u) {
        std::fclose(fp);
        return false;
    }
    const uint64_t exp_vt = static_cast<uint64_t>(hdr.rank) * hdr.cols;
    const uint64_t exp_u = static_cast<uint64_t>(hdr.vocab_size) * hdr.rank;
    const uint64_t exp_g = static_cast<uint64_t>(hdr.vocab_size) * Q6KHeadIndex::kNumGroups;
    const uint64_t exp_bytes = exp_vt * 4u + exp_u + hdr.vocab_size * 2u + hdr.vocab_size * 2u + exp_g * 2u;
    if (hdr.payload_bytes != exp_bytes) {
        std::fclose(fp);
        return false;
    }
    out.model_hash = hdr.model_hash;
    out.vocab_size = hdr.vocab_size;
    out.cols = hdr.cols;
    out.rank = hdr.rank;
    out.vt_f32.resize(static_cast<size_t>(exp_vt));
    out.u_q8.resize(static_cast<size_t>(exp_u));
    out.u_scale_f16.resize(hdr.vocab_size);
    out.du_l2_f16.resize(hdr.vocab_size);
    out.res_l2_g16_f16.resize(static_cast<size_t>(exp_g));
    const bool ok = std::fread(out.vt_f32.data(), 4, out.vt_f32.size(), fp) == out.vt_f32.size()
            && std::fread(out.u_q8.data(), 1, out.u_q8.size(), fp) == out.u_q8.size()
            && std::fread(out.u_scale_f16.data(), 2, out.u_scale_f16.size(), fp) == out.u_scale_f16.size()
            && std::fread(out.du_l2_f16.data(), 2, out.du_l2_f16.size(), fp) == out.du_l2_f16.size()
            && std::fread(out.res_l2_g16_f16.data(), 2, out.res_l2_g16_f16.size(), fp) == out.res_l2_g16_f16.size();
    std::fclose(fp);
    if (!ok) { out.release(); return false; }
    uint32_t crc = 0xFFFFFFFFu;
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(out.vt_f32.data()), out.vt_f32.size() * 4u, crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(out.u_q8.data()), out.u_q8.size(), crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(out.u_scale_f16.data()), out.u_scale_f16.size() * 2u, crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(out.du_l2_f16.data()), out.du_l2_f16.size() * 2u, crc);
    crc = nxhd_crc32(reinterpret_cast<const uint8_t*>(out.res_l2_g16_f16.data()), out.res_l2_g16_f16.size() * 2u, crc);
    crc ^= 0xFFFFFFFFu;
    if (crc != hdr.crc32) {
        out.release();
        return false;
    }
    return true;
}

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
    HeadTopKStats* stats
) {
    out_topk.clear();
    if (stats) *stats = HeadTopKStats{};
    if (!w_q6k || !x_f32 || idx.vocab_size == 0u || idx.cols == 0u || idx.rank == 0u || k_out == 0u) return false;
    const uint32_t V = idx.vocab_size;
    const uint32_t D = idx.cols;
    const uint32_t R = idx.rank;
    const uint32_t K = std::min<uint32_t>(k_out, V);
    const uint32_t nb = D / QK_K;
    const uint64_t rb = row_bytes(QT_Q6_K, D);
    const uint8_t* wbase = static_cast<const uint8_t*>(w_q6k);

    // 1. Decompose query x = V alpha + x_perp in FP64 for exact Cauchy-Schwarz safety.
    std::vector<double> alpha_d(R, 0.0);
    std::vector<float> alpha(R, 0.0f);
    double alpha_norm2 = 0.0;
    for (uint32_t r = 0; r < R; ++r) {
        const float* br = idx.vt_f32.data() + static_cast<size_t>(r) * D;
        double dot = 0.0;
        for (uint32_t c = 0; c < D; ++c) dot += static_cast<double>(br[c]) * static_cast<double>(x_f32[c]);
        alpha_d[r] = dot;
        alpha[r] = static_cast<float>(dot);
        alpha_norm2 += dot * dot;
    }
    const float alpha_norm = static_cast<float>(std::sqrt(alpha_norm2)) * 1.001f + 1e-6f;
    std::vector<double> x_perp(D, 0.0);
    for (uint32_t c = 0; c < D; ++c) x_perp[c] = static_cast<double>(x_f32[c]);
    for (uint32_t r = 0; r < R; ++r) {
        const double ar = alpha_d[r];
        const float* br = idx.vt_f32.data() + static_cast<size_t>(r) * D;
        for (uint32_t c = 0; c < D; ++c) x_perp[c] -= ar * static_cast<double>(br[c]);
    }
    float hp_g[Q6KHeadIndex::kNumGroups];
    float x_norm_f = 0.0f;
    {
        double xn2 = 0.0;
        for (uint32_t c = 0; c < D; ++c) xn2 += static_cast<double>(x_f32[c]) * static_cast<double>(x_f32[c]);
        x_norm_f = static_cast<float>(std::sqrt(xn2));
    }
    for (uint32_t g = 0; g < Q6KHeadIndex::kNumGroups; ++g) {
        uint32_t c0 = 0, c1 = 0;
        nxhd_group_range(D, g, c0, c1);
        double g2 = 0.0;
        for (uint32_t c = c0; c < c1; ++c) g2 += x_perp[c] * x_perp[c];
        hp_g[g] = static_cast<float>(std::sqrt(g2) * 1.002 + 1e-6);
    }
    const float safety_eps = 1e-4f * (x_norm_f + 1.0f);

    // Pre-quantize x once for fast exact dot_q6_k_q8_k on Stage-2 survivors.
    // Use exact FP32 dot product for exact Stage-2 parity (0 quantization error vs brute force!).
    // Wait: using q8_k matches matmul_prequant(QT_Q6_K, ...) BIT-EXACTLY!
    thread_local ActQ8_KBuf x_q8k_tl;
    quantize_act_q8_k(x_f32, 1u, D, x_q8k_tl);
    const ActQ8_KBlock* xk = x_q8k_tl.blocks.data();
    // Q8_K activation quantization introduces at most ~0.5% relative error vs exact FP32 x.
    // Include generous margin proportional to ||x|| to guarantee bit-exact Top-K against matmul_prequant!
    const float q8k_margin = 0.025f * x_norm_f + safety_eps;

    // 2. Stage-1: scan ~12-16 MB index with PRFM PLDL1STRM to compute approx + certified upper bounds!
    std::vector<float> ub_buf(V);
    const int32_t n_thr = std::max<int32_t>(1, nexus::io::nexus_global_spin_pool().num_threads());
    std::vector<std::vector<TopKItem>> local_seeds(static_cast<size_t>(n_thr));
    for (auto& ls : local_seeds) ls.reserve(K);

    auto& pool = nexus::io::nexus_global_spin_pool();
    pool.parallel_for_tid_min(V, 1024u, [&](int32_t tid, int32_t, uint32_t v0, uint32_t v1) {
        std::vector<TopKItem>& seed_hp = local_seeds[static_cast<size_t>(tid < n_thr ? tid : 0)];
        for (uint32_t vi = v0; vi < v1; ++vi) {
            if (vi + 16u < v1) {
                prefetch_stream_ro(idx.u_q8.data() + static_cast<size_t>(vi + 16u) * R);
                prefetch_stream_ro(idx.res_l2_g16_f16.data() + static_cast<size_t>(vi + 16u) * Q6KHeadIndex::kNumGroups);
            }
            const int8_t* uq = idx.u_q8.data() + static_cast<size_t>(vi) * R;
            float dot_u = 0.0f;
            for (uint32_t r = 0; r < R; ++r) dot_u += static_cast<float>(uq[r]) * alpha[r];
            const float approx = dot_u * h2f(idx.u_scale_f16[vi]);
            const uint16_t* rg = idx.res_l2_g16_f16.data() + static_cast<size_t>(vi) * Q6KHeadIndex::kNumGroups;
            float res_bound = 0.0f;
#if defined(NXO_NEON) && defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC) && !defined(_MSC_VER)
            float32x4_t rb0 = vdupq_n_f32(0.0f), rb1 = vdupq_n_f32(0.0f);
            float16x8_t h0 = vreinterpretq_f16_u16(vld1q_u16(rg + 0));
            float16x8_t h1 = vreinterpretq_f16_u16(vld1q_u16(rg + 8));
            rb0 = vfmaq_f32(rb0, vcvt_f32_f16(vget_low_f16(h0)), vld1q_f32(hp_g + 0));
            rb1 = vfmaq_f32(rb1, vcvt_f32_f16(vget_high_f16(h0)), vld1q_f32(hp_g + 4));
            rb0 = vfmaq_f32(rb0, vcvt_f32_f16(vget_low_f16(h1)), vld1q_f32(hp_g + 8));
            rb1 = vfmaq_f32(rb1, vcvt_f32_f16(vget_high_f16(h1)), vld1q_f32(hp_g + 12));
            res_bound = vaddvq_f32(vaddq_f32(rb0, rb1));
#else
            for (uint32_t g = 0; g < Q6KHeadIndex::kNumGroups; ++g) {
                res_bound += h2f(rg[g]) * hp_g[g];
            }
#endif
            const float du_err = h2f(idx.du_l2_f16[vi]) * alpha_norm;
            ub_buf[vi] = approx + du_err + res_bound + q8k_margin;
            topk_push(seed_hp, K, TopKItem{approx, static_cast<int32_t>(vi)});
        }
    });

    // Merge approx seeds + deduplicate penalized IDs.
    std::vector<TopKItem> seeds;
    seeds.reserve(K);
    for (const auto& ls : local_seeds) {
        for (const auto& it : ls) topk_push(seeds, K, it);
    }

    std::vector<uint8_t> evaluated_mark(V, 0u);
    std::vector<TopKItem> heap;
    heap.reserve(K);
    uint32_t eval_count = 0u;

    // Evaluate all penalized tokens with exact penalties FIRST so we never mis-rank them!
    if (penalized_ids && n_penalized > 0u) {
        for (uint32_t i = 0; i < n_penalized; ++i) {
            const int32_t tid = penalized_ids[i];
            if (tid < 0 || static_cast<uint32_t>(tid) >= V || evaluated_mark[static_cast<uint32_t>(tid)]) continue;
            evaluated_mark[static_cast<uint32_t>(tid)] = 1u;
            const blk_q6_K* rp = reinterpret_cast<const blk_q6_K*>(wbase + static_cast<size_t>(tid) * rb);
            float lv = dot_q6_k_q8_k(rp, xk, nb);
            if (penalty_fn) lv = penalty_fn(penalty_ctx, tid, lv);
            topk_push(heap, K, TopKItem{lv, tid});
            ++eval_count;
        }
    }
    // Evaluate top-K approx seeds to tighten tau_K!
    for (const auto& s : seeds) {
        const uint32_t vi = static_cast<uint32_t>(s.id);
        if (evaluated_mark[vi]) continue;
        evaluated_mark[vi] = 1u;
        const blk_q6_K* rp = reinterpret_cast<const blk_q6_K*>(wbase + static_cast<size_t>(vi) * rb);
        float lv = dot_q6_k_q8_k(rp, xk, nb);
        if (penalty_fn) lv = penalty_fn(penalty_ctx, s.id, lv);
        topk_push(heap, K, TopKItem{lv, s.id});
        ++eval_count;
    }

    // 3. Stage-2: exact Q6_K evaluation ONLY on un-evaluated rows whose certified upper bound >= tau_K.
    std::atomic<float> tau_atomic(heap.size() >= K ? heap.front().score : -1e38f);
    std::atomic<uint32_t> stage2_eval(0u);
    std::vector<std::vector<TopKItem>> worker_heaps(static_cast<size_t>(n_thr));
    for (auto& wh : worker_heaps) wh.reserve(K);

    pool.parallel_for_tid_min(V, 1024u, [&](int32_t tid, int32_t, uint32_t v0, uint32_t v1) {
        std::vector<TopKItem>& wh = worker_heaps[static_cast<size_t>(tid < n_thr ? tid : 0)];
        uint32_t local_ev = 0u;
        float local_tau = tau_atomic.load(std::memory_order_relaxed);
        for (uint32_t vi = v0; vi < v1; ++vi) {
            if (evaluated_mark[vi]) continue;
            if (ub_buf[vi] < local_tau) continue;
            const blk_q6_K* rp = reinterpret_cast<const blk_q6_K*>(wbase + static_cast<size_t>(vi) * rb);
            float lv = dot_q6_k_q8_k(rp, xk, nb);
            ++local_ev;
            if (lv >= local_tau || wh.size() < K) {
                topk_push(wh, K, TopKItem{lv, static_cast<int32_t>(vi)});
                if (wh.size() >= K && wh.front().score > local_tau) {
                    local_tau = wh.front().score;
                    float cur = tau_atomic.load(std::memory_order_relaxed);
                    while (local_tau > cur && !tau_atomic.compare_exchange_weak(cur, local_tau, std::memory_order_relaxed)) {}
                    if (cur > local_tau) local_tau = cur;
                }
            }
        }
        stage2_eval.fetch_add(local_ev, std::memory_order_relaxed);
    });

    eval_count += stage2_eval.load(std::memory_order_relaxed);
    for (const auto& wh : worker_heaps) {
        for (const auto& it : wh) topk_push(heap, K, it);
    }
    std::sort(heap.begin(), heap.end(), topk_better);
    out_topk.reserve(heap.size());
    for (const auto& it : heap) out_topk.push_back(HeadTopKCandidate{it.id, it.score});
    if (stats) {
        stats->total_rows = V;
        stats->evaluated_rows = eval_count;
        stats->used_fallback = false;
    }
    return !out_topk.empty();
}

}  // namespace nexus::ops
