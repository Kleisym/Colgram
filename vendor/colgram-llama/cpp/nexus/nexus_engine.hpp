#pragma once
/*
 * Pure-NEXUS v59.0 FRONTIER Zero-llama.cpp Inference Engine
 *
 * Supports:
 *   - Qwen3.5 Hybrid Gated DeltaNet + Full Attention + IMRoPE (`qwen35`: 2B Core, 0.8B Turbo, 2B Pro)
 *   - Standard dense Transformers (`llama`, `qwen2`, `qwen3` custom GGUFs)
 *   - Qwen3-VL multimodal Vision encoder (`koliti_vision.gguf` / `koliti-lite-vision-v3.gguf`)
 *   - Zero-copy mmap loading from path OR Android AssetFileDescriptor (`load_from_fd`)
 *   - Exact Q6_K NEXUS-HEAD v2 Certified Top-K (`398 MB -> ~14 MB` Stage-1 + exact survivors)
 *   - Real DRY + assistant-scoped presence/repeat penalties + fixed sampler ordering
 *   - Zero-RAM gate-first sparse SwiGLU FFN + non-temporal streaming prefetch
 *   - NEXUS Paged KV Pool (`NEXUS_KV_Q8_G32` / `Q4_G32` / `BF16`) + `nexus_kv_paged_attn_multihead_f32`
 *   - Dynamic big.LITTLE work-stealing + SpinPool v2 zero-thread unload + mallopt(M_PURGE)
 *   - L1 2-slot LRU RAM prefix cache + non-blocking async L2 RAW disk vault (`NXKV v3`)
 *   - Native C++20 `DegenerationGuard` + lock-free atomic telemetry (zero UI-thread deadlocks!)
 */

#include "nexus_bpe_tokenizer.hpp"
#include "nexus_c_api.h"
#include "nexus_gemm_ext.hpp"
#include "nexus_gguf_reader.hpp"
#include "nexus_qwen3vl_vision.hpp"

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

namespace nexus::engine {

struct SamplingParams {
    int32_t max_tokens = 512;
    float temperature = 0.65f;
    float top_p = 0.88f;
    int32_t top_k = 20;
    float min_p = 0.04f;
    float repeat_penalty = 1.0f;
    float presence_penalty = 0.85f;
    float dry_multiplier = 0.65f;
    float dry_base = 1.75f;
    int32_t dry_allowed_len = 3;
    int32_t dry_last_n = 512;
    bool enable_thinking = false;
    int32_t think_soft_limit = -1;
    int32_t think_hard_limit = -1;
    std::string session_id;
};

struct NexusTelemetrySnapshot {
    std::string isa;
    std::string model_desc;
    int32_t n_ctx = 0;
    int32_t decode_threads = 0;
    int32_t batch_threads = 0;
    int32_t kv_bits = 8;
    bool pin_big = false;
    bool has_vision = false;
    bool guard_enabled = true;
    bool vault_enabled = true;
    uint64_t guard_triggers = 0;
    uint64_t vault_hits = 0;
    uint64_t vault_saves = 0;
    uint64_t vault_bytes = 0;
    double last_prefill_ms = 0.0;
    double last_ttft_ms = 0.0;
    double last_tps = 0.0;
    int32_t last_reuse_tokens = 0;
};

class NexusEngine {
public:
    NexusEngine();
    ~NexusEngine();

    NexusEngine(const NexusEngine&) = delete;
    NexusEngine& operator=(const NexusEngine&) = delete;

    bool load_from_path(
        const std::string& model_path,
        const std::string& mmproj_path,
        int32_t n_ctx,
        int32_t n_threads,
        int32_t kv_quant_bits,
        bool flash_attn,
        std::string* err = nullptr
    );

    bool load_from_fd(
        int fd,
        uint64_t offset,
        uint64_t length,
        const std::string& mmproj_path,
        int32_t n_ctx,
        int32_t n_threads,
        int32_t kv_quant_bits,
        bool flash_attn,
        std::string* err = nullptr
    );

    void unload() noexcept;
    bool is_loaded() const noexcept { return loaded_.load(std::memory_order_acquire); }

    void configure_nexus(
        const std::string& vault_dir,
        bool sam_enabled,
        bool guard_enabled,
        bool disk_vault_enabled,
        int32_t max_vault_mb
    );
    void clear_vault();
    void clear_turn_memory();
    void request_cancel() noexcept { cancel_flag_.store(true, std::memory_order_relaxed); }

    int32_t warm_up_prompt(const std::string& system_prompt);
    bool build_head_index_sync(uint32_t rank = 24u, bool save_to_vault = true);
    bool has_head_index() const noexcept { return head_ready_.load(std::memory_order_acquire); }
    void get_last_head_stats(uint32_t& avg_eval, uint32_t& total_rows) const noexcept {
        avg_eval = last_head_eval_.load(std::memory_order_relaxed);
        total_rows = last_head_total_.load(std::memory_order_relaxed);
    }

    // Returns 0 on success, 1 if cancelled, negative on error.
    // Callback returns true to continue, false to stop.
    int32_t generate(
        const std::string& system_prompt,
        const std::vector<std::pair<std::string, std::string>>& history,
        const std::string& user_prompt,
        const std::vector<std::string>& image_paths,
        const SamplingParams& params,
        const std::function<bool(const std::string&)>& on_chunk,
        std::string* out_timings = nullptr,
        std::string* err = nullptr
    );

    // 100% LOCK-FREE telemetry/info queries (never block on generation mutex!).
    NexusTelemetrySnapshot get_telemetry_snapshot() const noexcept;
    std::string get_stats_string() const;
    std::string get_model_info_string() const;
    std::string get_last_error() const;
    std::string get_last_timings() const;
    const nexus::tok::NexusTokenizer& tokenizer() const noexcept { return tok_; }

private:
    enum class Arch { UNKNOWN, QWEN35, LLAMA_DENSE };

    struct TensorView {
        const void* data = nullptr;
        int32_t qtype = 0;
        uint32_t ne0 = 0;
        uint32_t ne1 = 0;
        bool valid() const noexcept { return data != nullptr; }
    };

    struct LayerWeights {
        bool is_recurrent = false;
        std::vector<float> attn_norm;
        std::vector<float> post_norm;
        // Full attention
        TensorView wq, wk, wv, wo;
        std::vector<float> bq, bk, bv;
        std::vector<float> q_norm, k_norm;
        // Qwen3.5 Gated DeltaNet
        TensorView wqkv, wqkv_gate, wqkv_z;
        TensorView ssm_beta, ssm_alpha, ssm_ba_cat;
        std::vector<float> ssm_conv1d; // transposed [conv_channels, d_conv]
        std::vector<float> ssm_dt;
        std::vector<float> ssm_a;
        std::vector<float> ssm_norm;
        TensorView ssm_out;
        // SwiGLU FFN
        TensorView ffn_gate, ffn_up, ffn_down;
    };

    struct AttnKvCache {
        uint32_t max_pages = 0;
        uint32_t head_dim = 0;
        uint32_t n_kv_heads = 0;
        uint32_t page_size = 16u;
        int32_t kv_mode = NEXUS_KV_Q8_G32; // NEXUS_KV_Q8_G32, NEXUS_KV_Q4_G32, NEXUS_KV_BF16
        // Storage layouts match nexus_kv_paged_attn_multihead_f32:
        // k/v data: [n_kv_heads, max_pages, page_size, ...]
        std::vector<uint8_t> k_q;
        std::vector<uint16_t> k_sc;
        std::vector<uint8_t> v_q;
        std::vector<uint16_t> v_sc;
        std::vector<uint16_t> k_bf16;
        std::vector<uint16_t> v_bf16;
        // Page statistics for certified pruning (computed when page closes)
        std::vector<float> k_means;
        std::vector<float> r_pages;
        std::vector<float> k_mins;
        std::vector<float> k_maxs;
        std::vector<float> k_cur_f32; // [n_kv_heads, page_size, head_dim]
        std::vector<float> v_cur_f32; // [n_kv_heads, page_size, head_dim]
        uint32_t cur_len = 0;
    };

    struct PrefixSnapshot {
        std::vector<int32_t> tokens;
        std::vector<uint8_t> state_blob;
        uint64_t lru_stamp = 0;
        bool matches_strict_prefix(const std::vector<int32_t>& prompt) const noexcept;
        void clear() noexcept { tokens.clear(); state_blob.clear(); lru_stamp = 0; }
    };

    struct VaultSaveJob {
        std::string key;
        std::vector<int32_t> tokens;
        std::vector<uint8_t> state_blob;
    };

    bool finalize_init_locked(
        const std::string& mmproj_path,
        int32_t n_ctx,
        int32_t n_threads,
        int32_t kv_quant_bits,
        bool flash_attn,
        std::string* err
    );
    void unload_locked() noexcept;
    TensorView get_tensor(const std::string& name) const;
    bool read_f32_vec(const std::string& name, std::vector<float>& dst, bool required) const;

    void reset_runtime_state();
    void serialize_state(std::vector<uint8_t>& out) const;
    bool deserialize_state(const uint8_t* data, size_t size, uint32_t token_count);
    void save_sys_snapshot(const std::vector<int32_t>& tokens);
    void save_turn_snapshot(const std::vector<int32_t>& tokens);
    const PrefixSnapshot* find_exact_sys_snapshot(const std::vector<int32_t>& tokens) const noexcept;

    void enqueue_vault_save(const std::string& key, const std::vector<int32_t>& tokens, const std::vector<uint8_t>& blob);
    uint32_t try_restore_vault(const std::string& key, const std::vector<int32_t>& prompt_tokens);
    void start_vault_writer();
    void stop_vault_writer(bool drain_pending = true) noexcept;
    void start_head_index_load_or_build();
    void stop_head_index_builder() noexcept;
    std::string head_index_cache_path(uint32_t rank) const;
    void prune_vault_lru();
    void clear_vault_files();

    void flush_kv_page_stats(AttnKvCache& kv, uint32_t kv_layer_idx, uint32_t page_idx, uint32_t valid_len);
    void append_kv_token(AttnKvCache& kv, uint32_t kv_layer_idx, uint32_t pos, const float* k_all, const float* v_all);
    void apply_rope_vec(float* vec, uint32_t head_dim, int32_t p_t, int32_t p_h, int32_t p_w) const noexcept;

    bool forward_tokens(
        const float* embd_in, // [n_tokens, n_embd]
        uint32_t n_tokens,
        uint32_t pos_start,
        const int32_t* mrope_t,
        const int32_t* mrope_h,
        const int32_t* mrope_w,
        bool compute_logits,
        std::vector<float>& logits_out,
        std::vector<float>* out_last_hidden = nullptr,
        std::vector<float>* out_all_logits = nullptr
    );

    int32_t sample_token(
        float* logits,
        const std::vector<int32_t>& assistant_tokens,
        const SamplingParams& params
    );

    int32_t sample_from_head_topk(
        const float* last_h,
        const std::vector<int32_t>& assistant_tokens,
        const SamplingParams& params,
        bool& out_used_head
    );

    void set_error(const std::string& msg) const;
    void set_timings(const std::string& msg) const;

    // Protected by exec_mutex_ (only held by init/unload/generate/warmup)
    std::mutex exec_mutex_;
    nexus::gguf::GgufFile gguf_;
    nexus::tok::NexusTokenizer tok_;
    nexus::vision::NexusQwen3VlVision vision_;

    void* map_base_ = nullptr;
    size_t map_len_ = 0;
    uint64_t tensor_base_offset_ = 0;
    int map_fd_ = -1;
#if defined(_WIN32)
    void* win_fh_ = nullptr;
    void* win_fm_ = nullptr;
#endif

    Arch arch_ = Arch::UNKNOWN;
    std::string model_desc_;
    uint64_t model_hash_ = 0;
    uint32_t n_layer_ = 0;
    uint32_t n_embd_ = 0;
    uint32_t n_ff_ = 0;
    uint32_t n_head_ = 0;
    uint32_t n_head_kv_ = 0;
    uint32_t head_dim_k_ = 0;
    uint32_t head_dim_v_ = 0;
    uint32_t vocab_size_ = 0;
    uint32_t rope_dim_ = 0;
    int32_t rope_sections_[4] = {0, 0, 0, 0};
    float rope_freq_base_ = 10000.0f;
    float rms_eps_ = 1e-6f;
    uint32_t ssm_conv_k_ = 4;
    uint32_t ssm_d_state_ = 128;
    uint32_t ssm_n_group_ = 16;
    uint32_t ssm_dt_rank_ = 16;
    uint32_t ssm_d_inner_ = 2048;
    uint32_t full_attn_interval_ = 4;
    bool use_imrope_ = false;
    bool use_neox_rope_ = false;
    std::vector<float> rope_inv_freq_;

    TensorView tok_embd_;
    TensorView output_w_;
    std::vector<float> output_norm_;
    std::vector<LayerWeights> layers_;

    // Mutable inference state
    int32_t n_ctx_ = 2048;
    int32_t kv_bits_ = 8;
    int32_t decode_threads_ = 2;
    int32_t batch_threads_ = 4;
    bool pin_big_ = false;
    std::vector<int> big_cores_;

    std::vector<AttnKvCache> attn_kv_;
    std::vector<int32_t> layer_to_attn_idx_;
    std::vector<std::vector<float>> conv_states_; // per layer if recurrent
    std::vector<std::vector<float>> ssm_states_;  // per layer if recurrent
    std::vector<int32_t> cached_tokens_;
    uint32_t cur_pos_ = 0;
    NexusSamHandle* sam_ = nullptr;

    struct ForwardScratch {
        std::vector<float> x, xn, proj, ffn_h;
        std::vector<float> qkv_mix, z_gate, beta_buf, alpha_buf, lin_out;
        std::vector<float> q_full, k_buf, v_buf, attn_res, gate_buf;
        std::vector<float> q_heads, q_one, o_full, tmp_work, last_h;
        nexus::ops::ActQ8_0Buf act_q8;
        nexus::ops::ActQ8_KBuf act_q8k;
    };

    std::vector<PrefixSnapshot> sys_snapshots_;
    PrefixSnapshot turn_snapshot_;
    ForwardScratch scratch_;
    uint64_t lru_clock_ = 1;
    NexusGuardHandle* guard_ = nullptr;
    uint32_t rng_state_ = 0x9E3779B9u;

    // Config & lock-free telemetry (NEVER blocked by exec_mutex_!)
    mutable std::mutex info_mutex_;
    std::string cached_model_info_;
    std::string cached_model_desc_;
    std::string vault_dir_;
    mutable std::string last_error_;
    mutable std::string last_timings_;

    std::atomic<bool> loaded_{false};
    std::atomic<bool> has_vision_{false};
    std::atomic<bool> cancel_flag_{false};
    std::atomic<bool> guard_enabled_{true};
    std::atomic<bool> vault_enabled_{true};
    std::atomic<bool> sam_enabled_{false};
    std::atomic<uint64_t> max_vault_bytes_{64ULL * 1024ULL * 1024ULL};
    std::atomic<int32_t> stat_n_ctx_{0};
    std::atomic<int32_t> stat_dec_thr_{0};
    std::atomic<int32_t> stat_bat_thr_{0};
    std::atomic<int32_t> stat_kv_bits_{8};
    std::atomic<bool> stat_pin_big_{false};
    std::atomic<uint64_t> guard_triggers_{0};
    std::atomic<uint64_t> vault_hits_{0};
    std::atomic<uint64_t> vault_saves_{0};
    std::atomic<uint64_t> vault_bytes_on_disk_{0};
    std::atomic<double> last_prefill_ms_{0.0};
    std::atomic<double> last_ttft_ms_{0.0};
    std::atomic<double> last_tps_{0.0};
    std::atomic<int32_t> last_reuse_tok_{0};

    // Async background L2 raw vault writer (independent vault_mutex_)
    std::mutex vault_mutex_;
    std::condition_variable vault_cv_;
    std::thread vault_thread_;
    bool vault_stop_ = false;
    bool vault_has_job_ = false;
    VaultSaveJob vault_job_;

    // Exact Q6_K NEXUS-HEAD v2 Certified Top-K index (built asynchronously once & cached on disk)
    mutable std::mutex head_mutex_;
    std::shared_ptr<nexus::ops::Q6KHeadIndex> q6k_head_;
    std::atomic<bool> head_ready_{false};
    std::atomic<bool> head_cancel_{false};
    std::atomic<bool> head_disabled_high_surv_{false};
    std::atomic<uint32_t> last_head_eval_{0u};
    std::atomic<uint32_t> last_head_total_{0u};
    std::thread head_build_thread_;
    std::atomic<uint64_t> rng_seq_{1u};
};

}  // namespace nexus::engine
