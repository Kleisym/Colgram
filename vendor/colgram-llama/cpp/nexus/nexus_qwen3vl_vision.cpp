/*
 * Pure-NEXUS v32 Qwen3-VL Vision Encoder (zero mtmd / llama.cpp)
 */

#include "nexus_qwen3vl_vision.hpp"
#include "nexus_gemm_ext.hpp"
#include "nexus_io_portable.hpp"

#define STB_IMAGE_IMPLEMENTATION
#define STBI_NO_HDR
#define STBI_NO_LINEAR
#define STBI_NO_PIC
#define STBI_NO_PNM
#include "stb_image.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#if defined(_WIN32)
  #ifndef NOMINMAX
    #define NOMINMAX
  #endif
  #include <windows.h>
#else
  #include <fcntl.h>
  #include <sys/mman.h>
  #include <sys/stat.h>
  #include <unistd.h>
#endif

namespace nexus::vision {
namespace {

void smart_resize(int w, int h, int factor, int64_t min_px, int64_t max_px, int& out_w, int& out_h) {
    int h_bar = std::max(factor, static_cast<int>(std::llround(static_cast<double>(h) / factor)) * factor);
    int w_bar = std::max(factor, static_cast<int>(std::llround(static_cast<double>(w) / factor)) * factor);
    if (static_cast<int64_t>(h_bar) * w_bar > max_px) {
        const double beta = std::sqrt((static_cast<double>(h_bar) * w_bar) / static_cast<double>(max_px));
        h_bar = std::max(factor, static_cast<int>(std::floor(h_bar / beta / factor)) * factor);
        w_bar = std::max(factor, static_cast<int>(std::floor(w_bar / beta / factor)) * factor);
        while (static_cast<int64_t>(h_bar) * w_bar > max_px && (w_bar > factor || h_bar > factor)) {
            if (w_bar >= h_bar && w_bar > factor) w_bar -= factor;
            else if (h_bar > factor) h_bar -= factor;
            else break;
        }
    } else if (static_cast<int64_t>(h_bar) * w_bar < min_px) {
        const double beta = std::sqrt(static_cast<double>(min_px) / (static_cast<double>(h) * w));
        h_bar = std::max(factor, static_cast<int>(std::ceil(h * beta / factor)) * factor);
        w_bar = std::max(factor, static_cast<int>(std::ceil(w * beta / factor)) * factor);
    }
    out_w = w_bar;
    out_h = h_bar;
}

void resize_rgb_bilinear(const uint8_t* src, int sw, int sh, int dw, int dh, float* dst_chw, const float mean[3], const float stdv[3]) {
    const float inv_std[3] = {1.0f / stdv[0], 1.0f / stdv[1], 1.0f / stdv[2]};
    for (int y = 0; y < dh; ++y) {
        const float fy = (dh > 1) ? (static_cast<float>(y) + 0.5f) * static_cast<float>(sh) / static_cast<float>(dh) - 0.5f : 0.0f;
        const float cy = std::clamp(fy, 0.0f, static_cast<float>(sh - 1));
        const int y0 = static_cast<int>(std::floor(cy));
        const int y1 = std::min(y0 + 1, sh - 1);
        const float wy = cy - y0;
        for (int x = 0; x < dw; ++x) {
            const float fx = (dw > 1) ? (static_cast<float>(x) + 0.5f) * static_cast<float>(sw) / static_cast<float>(dw) - 0.5f : 0.0f;
            const float cx = std::clamp(fx, 0.0f, static_cast<float>(sw - 1));
            const int x0 = static_cast<int>(std::floor(cx));
            const int x1 = std::min(x0 + 1, sw - 1);
            const float wx = cx - x0;
            for (int c = 0; c < 3; ++c) {
                const float v00 = src[(y0 * sw + x0) * 3 + c];
                const float v01 = src[(y0 * sw + x1) * 3 + c];
                const float v10 = src[(y1 * sw + x0) * 3 + c];
                const float v11 = src[(y1 * sw + x1) * 3 + c];
                const float v0 = v00 + (v01 - v00) * wx;
                const float v1 = v10 + (v11 - v10) * wx;
                const float v = (v0 + (v1 - v0) * wy) * (1.0f / 255.0f);
                dst_chw[static_cast<size_t>(c) * dw * dh + y * dw + x] = (v - mean[c]) * inv_std[c];
            }
        }
    }
}

void apply_vision_rope_2d(float* vec, uint32_t d_head, int y, int x) {
    // Matches llama.cpp GGML_ROPE_TYPE_VISION: n_dims = d_head/2, sections = {d/4, d/4, d/4, d/4}, freq_base = 10000
    const uint32_t n_dims = d_head / 2u;
    const uint32_t sec = d_head / 4u;
    const float theta_scale = std::pow(10000.0f, -2.0f / static_cast<float>(n_dims));
    float theta = 1.0f;
    for (uint32_t i0 = 0; i0 < d_head; i0 += 2u) {
        const uint32_t sector = (i0 / 2u) % n_dims;
        if (sector == 0u || sector == sec) theta = 1.0f;
        const float pos = (sector < sec) ? static_cast<float>(y) : static_cast<float>(x);
        const float ang = pos * theta;
        const float cs = std::cos(ang);
        const float sn = std::sin(ang);
        const uint32_t ic = i0 / 2u;
        const float x0 = vec[ic];
        const float x1 = vec[ic + n_dims];
        vec[ic] = x0 * cs - x1 * sn;
        vec[ic + n_dims] = x0 * sn + x1 * cs;
        theta *= theta_scale;
    }
}

}  // namespace

void NexusQwen3VlVision::unload() noexcept {
#if defined(_WIN32)
    if (map_base_) { ::UnmapViewOfFile(map_base_); map_base_ = nullptr; }
    if (win_fm_) { ::CloseHandle(static_cast<HANDLE>(win_fm_)); win_fm_ = nullptr; }
    if (win_fh_) { ::CloseHandle(static_cast<HANDLE>(win_fh_)); win_fh_ = nullptr; }
#else
    if (map_base_ && map_len_ > 0) { ::munmap(map_base_, map_len_); map_base_ = nullptr; map_len_ = 0; }
    if (map_fd_ >= 0) { ::close(map_fd_); map_fd_ = -1; }
#endif
    blocks_.clear(); std::vector<BlockWeights>().swap(blocks_);
    patch_w0_.clear(); std::vector<float>().swap(patch_w0_);
    patch_b_.clear(); std::vector<float>().swap(patch_b_);
    pos_embd_.clear(); std::vector<float>().swap(pos_embd_);
    post_ln_w_.clear(); std::vector<float>().swap(post_ln_w_);
    post_ln_b_.clear(); std::vector<float>().swap(post_ln_b_);
    mm0_b_.clear(); std::vector<float>().swap(mm0_b_);
    mm2_b_.clear(); std::vector<float>().swap(mm2_b_);
    gguf_.reset();
    loaded_ = false;
}

NexusQwen3VlVision::TensorView NexusQwen3VlVision::get_tensor(const std::string& name) const {
    TensorView tv;
    if (!map_base_) return tv;
    const auto* info = gguf_.find_tensor(name);
    if (!info) return tv;
    tv.data = static_cast<const uint8_t*>(map_base_) + data_offset_ + info->relative_offset;
    tv.qtype = static_cast<int32_t>(info->ggml_type);
    if (info->dims.size() > 0) tv.ne0 = static_cast<uint32_t>(info->dims[0]);
    if (info->dims.size() > 1) tv.ne1 = static_cast<uint32_t>(info->dims[1]);
    if (info->dims.size() > 2) tv.ne2 = static_cast<uint32_t>(info->dims[2]);
    if (info->dims.size() > 3) tv.ne3 = static_cast<uint32_t>(info->dims[3]);
    return tv;
}

bool NexusQwen3VlVision::read_f32_vec(const std::string& name, std::vector<float>& dst, bool required) const {
    const auto* info = gguf_.find_tensor(name);
    if (!info || !map_base_) {
        dst.clear();
        return !required;
    }
    uint64_t n = 1u;
    for (uint64_t d : info->dims) n *= d;
    dst.resize(static_cast<size_t>(n));
    const void* src = static_cast<const uint8_t*>(map_base_) + data_offset_ + info->relative_offset;
    return nexus::ops::dequant_tensor_f32(static_cast<int32_t>(info->ggml_type), src, n, dst.data());
}

bool NexusQwen3VlVision::load(const std::string& path, std::string* err) {
    unload();
    if (!gguf_.open_file(path, err)) return false;
    data_offset_ = gguf_.data_offset();

#if defined(_WIN32)
    HANDLE fh = ::CreateFileA(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (fh == INVALID_HANDLE_VALUE) { if (err) *err = "vision open failed"; return false; }
    LARGE_INTEGER fsz{};
    if (!::GetFileSizeEx(fh, &fsz) || fsz.QuadPart <= 0) { ::CloseHandle(fh); return false; }
    HANDLE fm = ::CreateFileMappingA(fh, nullptr, PAGE_READONLY, 0, 0, nullptr);
    if (!fm) { ::CloseHandle(fh); return false; }
    void* base = ::MapViewOfFile(fm, FILE_MAP_READ, 0, 0, 0);
    if (!base) { ::CloseHandle(fm); ::CloseHandle(fh); return false; }
    win_fh_ = fh; win_fm_ = fm; map_base_ = base; map_len_ = static_cast<size_t>(fsz.QuadPart);
#else
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd < 0) { if (err) *err = "vision open failed"; return false; }
    struct stat st{};
    if (::fstat(fd, &st) != 0 || st.st_size <= 0) { ::close(fd); return false; }
    void* base = ::mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
    if (base == MAP_FAILED) { ::close(fd); return false; }
    map_fd_ = fd; map_base_ = base; map_len_ = static_cast<size_t>(st.st_size);
#endif

    uint64_t u = 0;
    double d = 0.0;
    if (const auto* v = gguf_.find_kv("clip.vision.embedding_length"); v && v->as_u64(u)) n_embd_ = static_cast<uint32_t>(u);
    if (const auto* v = gguf_.find_kv("clip.vision.feed_forward_length"); v && v->as_u64(u)) n_ff_ = static_cast<uint32_t>(u);
    if (const auto* v = gguf_.find_kv("clip.vision.attention.head_count"); v && v->as_u64(u)) n_head_ = static_cast<uint32_t>(u);
    if (const auto* v = gguf_.find_kv("clip.vision.block_count"); v && v->as_u64(u)) n_layer_ = static_cast<uint32_t>(u);
    if (const auto* v = gguf_.find_kv("clip.vision.patch_size"); v && v->as_u64(u)) patch_size_ = static_cast<uint32_t>(u);
    if (const auto* v = gguf_.find_kv("clip.vision.spatial_merge_size"); v && v->as_u64(u)) merge_size_ = static_cast<uint32_t>(u);
    if (const auto* v = gguf_.find_kv("clip.vision.projection_dim"); v && v->as_u64(u)) proj_dim_ = static_cast<uint32_t>(u);
    if (const auto* v = gguf_.find_kv("clip.vision.attention.layer_norm_epsilon"); v && v->as_f64(d)) eps_ = static_cast<float>(d);
    if (const auto* v = gguf_.find_kv("clip.vision.image_mean"); v && v->type == nexus::gguf::GgufValueType::ARRAY && v->arr.size() >= 3) {
        for (int c = 0; c < 3; ++c) { double m = 0.5; v->arr[c].as_f64(m); img_mean_[c] = static_cast<float>(m); }
    }
    if (const auto* v = gguf_.find_kv("clip.vision.image_std"); v && v->type == nexus::gguf::GgufValueType::ARRAY && v->arr.size() >= 3) {
        for (int c = 0; c < 3; ++c) { double s = 0.5; v->arr[c].as_f64(s); img_std_[c] = static_cast<float>(s); }
    }

    if (n_embd_ == 0 || n_head_ == 0 || n_layer_ == 0 || proj_dim_ == 0
            || patch_size_ == 0 || merge_size_ == 0) {
        if (err) *err = "Invalid vision GGUF hyperparams";
        unload();
        return false;
    }
    d_head_ = n_embd_ / n_head_;

    // Pre-fuse still-image temporal patch kernels: patch_w = patch_embd.weight + patch_embd.weight.1
    std::vector<float> pw1;
    if (!read_f32_vec("v.patch_embd.weight", patch_w0_, true) || !read_f32_vec("v.patch_embd.bias", patch_b_, true)) {
        if (err) *err = "Missing vision patch_embd tensors";
        unload();
        return false;
    }
    if (read_f32_vec("v.patch_embd.weight.1", pw1, false) && pw1.size() == patch_w0_.size()) {
        for (size_t i = 0; i < patch_w0_.size(); ++i) patch_w0_[i] += pw1[i];
    }

    if (!read_f32_vec("v.position_embd.weight", pos_embd_, true)) {
        if (err) *err = "Missing vision position_embd";
        unload();
        return false;
    }
    const auto* pos_info = gguf_.find_tensor("v.position_embd.weight");
    if (pos_info && pos_info->dims.size() >= 2) {
        pos_grid_ = static_cast<uint32_t>(std::llround(std::sqrt(static_cast<double>(pos_info->dims[1]))));
    }
    if (pos_grid_ == 0) {
        if (err) *err = "Invalid vision pos_grid_";
        unload();
        return false;
    }

    read_f32_vec("v.post_ln.weight", post_ln_w_, false);
    read_f32_vec("v.post_ln.bias", post_ln_b_, false);
    mm0_w_ = get_tensor("mm.0.weight");
    mm2_w_ = get_tensor("mm.2.weight");
    read_f32_vec("mm.0.bias", mm0_b_, false);
    read_f32_vec("mm.2.bias", mm2_b_, false);
    if (!mm0_w_.valid() || !mm2_w_.valid()) {
        if (err) *err = "Missing mm.0/mm.2 projection weights";
        unload();
        return false;
    }

    blocks_.resize(n_layer_);
    for (uint32_t il = 0; il < n_layer_; ++il) {
        const std::string p = "v.blk." + std::to_string(il) + ".";
        BlockWeights& b = blocks_[il];
        if (!read_f32_vec(p + "ln1.weight", b.ln1_w, true)
                || !read_f32_vec(p + "ln1.bias", b.ln1_b, true)
                || !read_f32_vec(p + "ln2.weight", b.ln2_w, true)
                || !read_f32_vec(p + "ln2.bias", b.ln2_b, true)) {
            if (err) *err = "Missing vision layer norm tensor at layer " + std::to_string(il);
            unload();
            return false;
        }
        read_f32_vec(p + "attn_qkv.bias", b.qkv_b, false);
        read_f32_vec(p + "attn_out.bias", b.attn_out_b, false);
        read_f32_vec(p + "ffn_up.bias", b.ffn_up_b, false);
        read_f32_vec(p + "ffn_down.bias", b.ffn_down_b, false);
        b.qkv_w = get_tensor(p + "attn_qkv.weight");
        b.attn_out_w = get_tensor(p + "attn_out.weight");
        b.ffn_up_w = get_tensor(p + "ffn_up.weight");
        b.ffn_down_w = get_tensor(p + "ffn_down.weight");
        if (!b.qkv_w.valid() || !b.attn_out_w.valid() || !b.ffn_up_w.valid() || !b.ffn_down_w.valid()) {
            if (err) *err = "Missing vision block tensor at layer " + std::to_string(il);
            unload();
            return false;
        }
    }

    gguf_.reset();
    loaded_ = true;
    return true;
}

bool NexusQwen3VlVision::encode_image_file(const std::string& path, VisionEncodedImage& out, std::string* err) {
    if (!loaded_) {
        if (err) *err = "Vision encoder not loaded";
        return false;
    }
    int w = 0, h = 0, comp = 0;
    stbi_uc* pixels = stbi_load(path.c_str(), &w, &h, &comp, 3);
    if (!pixels || w <= 0 || h <= 0) {
        if (err) *err = "Failed to decode image: " + path;
        return false;
    }

    const int factor = static_cast<int>(patch_size_ * merge_size_);
    int tw = 0, th = 0;
    // Cap at 512x512 (<= 256 vision tokens) for responsive mobile VLM latency & quality.
    smart_resize(w, h, factor, static_cast<int64_t>(factor) * factor * 4, 512LL * 512LL, tw, th);
    std::vector<float> chw(static_cast<size_t>(3) * tw * th);
    resize_rgb_bilinear(pixels, w, h, tw, th, chw.data(), img_mean_, img_std_);
    stbi_image_free(pixels);

    const uint32_t ps = patch_size_;
    const uint32_t ms = merge_size_;
    const uint32_t gw = static_cast<uint32_t>(tw) / ps;
    const uint32_t gh = static_cast<uint32_t>(th) / ps;
    const uint32_t pw = gw / ms;
    const uint32_t ph = gh / ms;
    const uint32_t n_pos = gw * gh;
    const uint32_t patch_dim = 3u * ps * ps;

    // Pack patches in 2x2 spatial-merge order: (ty, tx, dy, dx).
    std::vector<float> patches(static_cast<size_t>(n_pos) * patch_dim);
    std::vector<int> pos_y(n_pos), pos_x(n_pos);
    uint32_t ptr = 0;
    for (uint32_t ty = 0; ty < ph; ++ty) {
        for (uint32_t tx = 0; tx < pw; ++tx) {
            for (uint32_t dy = 0; dy < ms; ++dy) {
                for (uint32_t dx = 0; dx < ms; ++dx) {
                    const uint32_t py = ty * ms + dy;
                    const uint32_t px = tx * ms + dx;
                    pos_y[ptr] = static_cast<int>(py);
                    pos_x[ptr] = static_cast<int>(px);
                    float* dst = patches.data() + static_cast<size_t>(ptr) * patch_dim;
                    for (uint32_t c = 0; c < 3u; ++c) {
                        for (uint32_t yy = 0; yy < ps; ++yy) {
                            const float* sr = chw.data() + (static_cast<size_t>(c) * th + (py * ps + yy)) * tw + px * ps;
                            std::memcpy(dst + (c * ps + yy) * ps, sr, ps * sizeof(float));
                        }
                    }
                    ++ptr;
                }
            }
        }
    }

    // Patch embedding matmul: [n_pos, patch_dim] @ [n_embd, patch_dim]^T + bias
    std::vector<float> x(static_cast<size_t>(n_pos) * n_embd_);
    nexus::ops::matmul_prequant(nexus::ops::QT_F32, patch_w0_.data(), n_embd_, patch_dim,
                                patches.data(), nullptr, nullptr, x.data(), n_pos, true);

    // Bilinear align_corners=true resize of learned pos_embd [pos_grid, pos_grid, n_embd] -> [gh, gw, n_embd]
    for (uint32_t p = 0; p < n_pos; ++p) {
        const float gy = (gh > 1u) ? static_cast<float>(pos_y[p]) * static_cast<float>(pos_grid_ - 1u) / static_cast<float>(gh - 1u) : 0.0f;
        const float gx = (gw > 1u) ? static_cast<float>(pos_x[p]) * static_cast<float>(pos_grid_ - 1u) / static_cast<float>(gw - 1u) : 0.0f;
        const uint32_t y0 = static_cast<uint32_t>(std::floor(gy));
        const uint32_t x0 = static_cast<uint32_t>(std::floor(gx));
        const uint32_t y1 = std::min(y0 + 1u, pos_grid_ - 1u);
        const uint32_t x1 = std::min(x0 + 1u, pos_grid_ - 1u);
        const float wy = gy - static_cast<float>(y0);
        const float wx = gx - static_cast<float>(x0);
        const float w00 = (1.0f - wy) * (1.0f - wx);
        const float w01 = (1.0f - wy) * wx;
        const float w10 = wy * (1.0f - wx);
        const float w11 = wy * wx;
        const float* e00 = pos_embd_.data() + static_cast<size_t>(y0 * pos_grid_ + x0) * n_embd_;
        const float* e01 = pos_embd_.data() + static_cast<size_t>(y0 * pos_grid_ + x1) * n_embd_;
        const float* e10 = pos_embd_.data() + static_cast<size_t>(y1 * pos_grid_ + x0) * n_embd_;
        const float* e11 = pos_embd_.data() + static_cast<size_t>(y1 * pos_grid_ + x1) * n_embd_;
        float* dst = x.data() + static_cast<size_t>(p) * n_embd_;
        for (uint32_t d = 0; d < n_embd_; ++d) {
            dst[d] += patch_b_[d] + w00 * e00[d] + w01 * e01[d] + w10 * e10[d] + w11 * e11[d];
        }
    }

    // Transformer ViT layers
    std::vector<float> norm(static_cast<size_t>(n_pos) * n_embd_);
    std::vector<float> qkv(static_cast<size_t>(n_pos) * n_embd_ * 3u);
    std::vector<float> attn_out(static_cast<size_t>(n_pos) * n_embd_);
    std::vector<float> proj(static_cast<size_t>(n_pos) * n_embd_);
    std::vector<float> ff(static_cast<size_t>(n_pos) * n_ff_);
    const float kq_scale = 1.0f / std::sqrt(static_cast<float>(d_head_));
    auto& pool = nexus::io::nexus_global_spin_pool();

    for (uint32_t il = 0; il < n_layer_; ++il) {
        const BlockWeights& b = blocks_[il];
        for (uint32_t p = 0; p < n_pos; ++p) {
            nexus::ops::layer_norm_f32(x.data() + static_cast<size_t>(p) * n_embd_,
                                       b.ln1_w.data(), b.ln1_b.data(), eps_, n_embd_,
                                       norm.data() + static_cast<size_t>(p) * n_embd_);
        }
        nexus::ops::matmul_prequant(b.qkv_w.qtype, b.qkv_w.data, n_embd_ * 3u, n_embd_,
                                    norm.data(), nullptr, nullptr, qkv.data(), n_pos, true);
        if (b.qkv_b.size() == n_embd_ * 3u) {
            for (uint32_t p = 0; p < n_pos; ++p) {
                nexus::ops::vec_add_f32(qkv.data() + static_cast<size_t>(p) * n_embd_ * 3u, b.qkv_b.data(), n_embd_ * 3u);
            }
        }
        // Apply 2D Vision RoPE to Q and K
        for (uint32_t p = 0; p < n_pos; ++p) {
            float* qp = qkv.data() + static_cast<size_t>(p) * n_embd_ * 3u;
            float* kp = qp + n_embd_;
            for (uint32_t h_i = 0; h_i < n_head_; ++h_i) {
                apply_vision_rope_2d(qp + h_i * d_head_, d_head_, pos_y[p], pos_x[p]);
                apply_vision_rope_2d(kp + h_i * d_head_, d_head_, pos_y[p], pos_x[p]);
            }
        }
        // Full multi-head self-attention (parallel across heads)
        pool.parallel_for_min(n_head_, 2u, [&](uint32_t h0, uint32_t h1) {
            std::vector<float> scores(n_pos);
            for (uint32_t hi = h0; hi < h1; ++hi) {
                for (uint32_t pi = 0; pi < n_pos; ++pi) {
                    const float* q = qkv.data() + static_cast<size_t>(pi) * n_embd_ * 3u + hi * d_head_;
                    float mx = -1e30f;
                    for (uint32_t pj = 0; pj < n_pos; ++pj) {
                        const float* k = qkv.data() + static_cast<size_t>(pj) * n_embd_ * 3u + n_embd_ + hi * d_head_;
                        float dot = 0.0f;
                        for (uint32_t d = 0; d < d_head_; ++d) dot += q[d] * k[d];
                        dot *= kq_scale;
                        scores[pj] = dot;
                        if (dot > mx) mx = dot;
                    }
                    double sum = 0.0;
                    for (uint32_t pj = 0; pj < n_pos; ++pj) {
                        const float ev = std::exp(scores[pj] - mx);
                        scores[pj] = ev;
                        sum += ev;
                    }
                    const float inv = static_cast<float>(1.0 / (sum + 1e-12));
                    float* od = attn_out.data() + static_cast<size_t>(pi) * n_embd_ + hi * d_head_;
                    std::memset(od, 0, d_head_ * sizeof(float));
                    for (uint32_t pj = 0; pj < n_pos; ++pj) {
                        const float wt = scores[pj] * inv;
                        const float* v = qkv.data() + static_cast<size_t>(pj) * n_embd_ * 3u + n_embd_ * 2u + hi * d_head_;
                        for (uint32_t d = 0; d < d_head_; ++d) od[d] += wt * v[d];
                    }
                }
            }
        });
        nexus::ops::matmul_prequant(b.attn_out_w.qtype, b.attn_out_w.data, n_embd_, n_embd_,
                                    attn_out.data(), nullptr, nullptr, proj.data(), n_pos, true);
        for (uint32_t p = 0; p < n_pos; ++p) {
            float* xd = x.data() + static_cast<size_t>(p) * n_embd_;
            nexus::ops::vec_add_f32(xd, proj.data() + static_cast<size_t>(p) * n_embd_, n_embd_);
            if (b.attn_out_b.size() == n_embd_) nexus::ops::vec_add_f32(xd, b.attn_out_b.data(), n_embd_);
        }

        // FFN (LayerNorm2 -> up+bias -> GELU -> down+bias -> residual)
        for (uint32_t p = 0; p < n_pos; ++p) {
            nexus::ops::layer_norm_f32(x.data() + static_cast<size_t>(p) * n_embd_,
                                       b.ln2_w.data(), b.ln2_b.data(), eps_, n_embd_,
                                       norm.data() + static_cast<size_t>(p) * n_embd_);
        }
        nexus::ops::matmul_prequant(b.ffn_up_w.qtype, b.ffn_up_w.data, n_ff_, n_embd_,
                                    norm.data(), nullptr, nullptr, ff.data(), n_pos, true);
        for (uint32_t p = 0; p < n_pos; ++p) {
            float* fp = ff.data() + static_cast<size_t>(p) * n_ff_;
            if (b.ffn_up_b.size() == n_ff_) nexus::ops::vec_add_f32(fp, b.ffn_up_b.data(), n_ff_);
            nexus::ops::vec_gelu_inplace(fp, n_ff_);
        }
        nexus::ops::matmul_prequant(b.ffn_down_w.qtype, b.ffn_down_w.data, n_embd_, n_ff_,
                                    ff.data(), nullptr, nullptr, proj.data(), n_pos, true);
        for (uint32_t p = 0; p < n_pos; ++p) {
            float* xd = x.data() + static_cast<size_t>(p) * n_embd_;
            nexus::ops::vec_add_f32(xd, proj.data() + static_cast<size_t>(p) * n_embd_, n_embd_);
            if (b.ffn_down_b.size() == n_embd_) nexus::ops::vec_add_f32(xd, b.ffn_down_b.data(), n_embd_);
        }
    }

    if (post_ln_w_.size() == n_embd_) {
        for (uint32_t p = 0; p < n_pos; ++p) {
            float* xd = x.data() + static_cast<size_t>(p) * n_embd_;
            nexus::ops::layer_norm_f32(xd, post_ln_w_.data(), post_ln_b_.empty() ? nullptr : post_ln_b_.data(), eps_, n_embd_, xd);
        }
    }

    // Spatial merger MLP: [n_img_tokens, 4 * n_embd] -> mm0 -> GELU -> mm2 -> [n_img_tokens, proj_dim]
    const uint32_t n_img_toks = n_pos / (ms * ms);
    const uint32_t merged_dim = n_embd_ * ms * ms;
    std::vector<float> mm_mid(static_cast<size_t>(n_img_toks) * merged_dim);
    nexus::ops::matmul_prequant(mm0_w_.qtype, mm0_w_.data, merged_dim, merged_dim,
                                x.data(), nullptr, nullptr, mm_mid.data(), n_img_toks, true);
    for (uint32_t t = 0; t < n_img_toks; ++t) {
        float* mp = mm_mid.data() + static_cast<size_t>(t) * merged_dim;
        if (mm0_b_.size() == merged_dim) nexus::ops::vec_add_f32(mp, mm0_b_.data(), merged_dim);
        nexus::ops::vec_gelu_inplace(mp, merged_dim);
    }

    out.n_tokens = n_img_toks;
    out.proj_dim = proj_dim_;
    out.grid_h = ph;
    out.grid_w = pw;
    out.embeddings.resize(static_cast<size_t>(n_img_toks) * proj_dim_);
    nexus::ops::matmul_prequant(mm2_w_.qtype, mm2_w_.data, proj_dim_, merged_dim,
                                mm_mid.data(), nullptr, nullptr, out.embeddings.data(), n_img_toks, true);
    if (mm2_b_.size() == proj_dim_) {
        for (uint32_t t = 0; t < n_img_toks; ++t) {
            nexus::ops::vec_add_f32(out.embeddings.data() + static_cast<size_t>(t) * proj_dim_, mm2_b_.data(), proj_dim_);
        }
    }
    return true;
}

}  // namespace nexus::vision
