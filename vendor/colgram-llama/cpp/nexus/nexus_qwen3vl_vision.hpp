#pragma once
/*
 * Pure-NEXUS v32 Qwen3-VL Vision Encoder (mmproj GGUF, zero mtmd/llama.cpp dependency)
 * Zero-copy mmap loading of koliti_vision.gguf / koliti-lite-vision-v3.gguf.
 */

#include "nexus_gguf_reader.hpp"

#include <cstdint>
#include <string>
#include <vector>

namespace nexus::vision {

struct VisionEncodedImage {
    uint32_t n_tokens = 0;   // ph * pw
    uint32_t proj_dim = 0;   // matches LLM n_embd (2048 or 1024)
    uint32_t grid_h = 0;     // ph (merged rows)
    uint32_t grid_w = 0;     // pw (merged cols)
    std::vector<float> embeddings; // [n_tokens, proj_dim]
};

class NexusQwen3VlVision {
public:
    ~NexusQwen3VlVision() { unload(); }

    bool load(const std::string& path, std::string* err = nullptr);
    void unload() noexcept;
    bool loaded() const noexcept { return loaded_; }
    uint32_t proj_dim() const noexcept { return proj_dim_; }

    bool encode_image_file(const std::string& path, VisionEncodedImage& out, std::string* err = nullptr);

private:
    struct TensorView {
        const void* data = nullptr;
        int32_t qtype = 0;
        uint32_t ne0 = 0;
        uint32_t ne1 = 0;
        uint32_t ne2 = 0;
        uint32_t ne3 = 0;
        bool valid() const noexcept { return data != nullptr; }
    };

    struct BlockWeights {
        std::vector<float> ln1_w, ln1_b, ln2_w, ln2_b;
        std::vector<float> qkv_b, attn_out_b, ffn_up_b, ffn_down_b;
        TensorView qkv_w, attn_out_w, ffn_up_w, ffn_down_w;
    };

    TensorView get_tensor(const std::string& name) const;
    bool read_f32_vec(const std::string& name, std::vector<float>& dst, bool required = true) const;

    bool loaded_ = false;
    void* map_base_ = nullptr;
    size_t map_len_ = 0;
    uint64_t data_offset_ = 0;
    int map_fd_ = -1;
#if defined(_WIN32)
    void* win_fh_ = nullptr;
    void* win_fm_ = nullptr;
#endif
    nexus::gguf::GgufFile gguf_;

    uint32_t n_embd_ = 0;
    uint32_t n_ff_ = 0;
    uint32_t n_head_ = 0;
    uint32_t d_head_ = 0;
    uint32_t n_layer_ = 0;
    uint32_t patch_size_ = 16;
    uint32_t merge_size_ = 2;
    uint32_t proj_dim_ = 0;
    float eps_ = 1e-6f;
    float img_mean_[3] = {0.5f, 0.5f, 0.5f};
    float img_std_[3] = {0.5f, 0.5f, 0.5f};

    std::vector<float> patch_w0_;      // [n_embd, 3 * ps * ps] sum of patch_embd.weight + .1
    std::vector<float> patch_b_;       // [n_embd]
    std::vector<float> pos_embd_;      // [pos_grid * pos_grid, n_embd]
    uint32_t pos_grid_ = 48;
    std::vector<float> post_ln_w_, post_ln_b_;
    std::vector<float> mm0_b_, mm2_b_;
    TensorView mm0_w_, mm2_w_;
    std::vector<BlockWeights> blocks_;
};

}  // namespace nexus::vision
