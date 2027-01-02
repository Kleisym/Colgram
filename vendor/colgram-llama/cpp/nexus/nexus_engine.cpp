/*
 * Pure-NEXUS v59.0 FRONTIER Zero-llama.cpp Inference Engine Implementation
 */

#include "nexus_engine.hpp"
#include "nexus_gemm_ext.hpp"
#include "nexus_io_portable.hpp"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <numeric>
#include <sstream>
#include <unordered_map>

#if defined(__ARM_NEON) || defined(__aarch64__) || defined(_M_ARM64)
  #define NXE_NEON 1
  #include <arm_neon.h>
#endif

#if defined(_WIN32)
  #ifndef NOMINMAX
    #define NOMINMAX
  #endif
  #include <direct.h>
  #include <io.h>
  #include <windows.h>
#else
  #include <dirent.h>
  #include <fcntl.h>
  #if defined(__ANDROID__)
    #include <dlfcn.h>
    #include <malloc.h>
  #endif
  #include <sys/mman.h>
  #include <sys/resource.h>
  #include <sys/stat.h>
  #include <unistd.h>
#endif

namespace nexus::ops {
void trim_thread_local_scratch() noexcept;
}

namespace nexus::engine {
namespace {

constexpr uint32_t kNxkvVersion = 4u;
constexpr uint32_t kPageSize = 16u;

#pragma pack(push, 1)
struct NxkvV3Header {
    char magic[4];       // "NXKV"
    uint32_t version;    // 3
    uint64_t model_hash;
    uint32_t n_ctx;
    uint32_t kv_bits;
    uint32_t token_count;
    uint32_t crc32;
    uint64_t raw_bytes;
};
#pragma pack(pop)

uint64_t fnv1a_64(const void* data, size_t len, uint64_t h = 14695981039346656037ULL) noexcept {
    const uint8_t* p = static_cast<const uint8_t*>(data);
    for (size_t i = 0; i < len; ++i) {
        h ^= p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

std::string fnv1a_hex(const std::string& s) {
    char buf[20];
    std::snprintf(buf, sizeof(buf), "%016llx", static_cast<unsigned long long>(fnv1a_64(s.data(), s.size())));
    return std::string(buf);
}

uint32_t crc32_ieee(const uint8_t* data, size_t len) noexcept {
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
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) crc = tbl.t[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
    return crc ^ 0xFFFFFFFFu;
}

bool ensure_dir_exists(const std::string& dir) {
    if (dir.empty()) return false;
#if defined(_WIN32)
    return _mkdir(dir.c_str()) == 0 || errno == EEXIST;
#else
    struct stat st{};
    if (::stat(dir.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) return true;
    std::string cur;
    for (size_t i = 0; i < dir.size(); ++i) {
        cur.push_back(dir[i]);
        if (dir[i] == '/' && cur.size() > 1) {
            ::mkdir(cur.c_str(), 0700);
        }
    }
    return ::mkdir(dir.c_str(), 0700) == 0 || errno == EEXIST;
#endif
}

uint64_t get_total_ram_mb() noexcept {
#if defined(_WIN32)
    MEMORYSTATUSEX ms{};
    ms.dwLength = sizeof(ms);
    if (::GlobalMemoryStatusEx(&ms)) return ms.ullTotalPhys / (1024ULL * 1024ULL);
    return 8192ULL;
#else
    const long pages = ::sysconf(_SC_PHYS_PAGES);
    const long page_sz = ::sysconf(_SC_PAGE_SIZE);
    if (pages > 0 && page_sz > 0) {
        return (static_cast<uint64_t>(pages) * static_cast<uint64_t>(page_sz)) / (1024ULL * 1024ULL);
    }
    return 4096ULL;
#endif
}

struct Topology {
    int32_t decode_threads = 2;
    int32_t batch_threads = 4;
    bool pin_big = false;
    std::vector<int> big_cores;
};

#if !defined(_WIN32)
long read_sysfs_long(const std::string& path) {
    std::ifstream f(path);
    long v = -1;
    if (f.is_open()) f >> v;
    return v;
}
#endif

Topology detect_topology(int32_t requested_threads, bool heavy_4b_model = false) {
    Topology t;
    const int32_t online = std::max<int32_t>(1, static_cast<int32_t>(std::thread::hardware_concurrency()));
#if !defined(_WIN32)
    std::vector<long> caps(static_cast<size_t>(online), -1);
    std::vector<long> freqs(static_cast<size_t>(online), -1);
    std::vector<int> parts(static_cast<size_t>(online), -1);
    long max_cap = -1, min_cap = -1, max_freq = -1, min_freq = -1;
    for (int i = 0; i < online; ++i) {
        const std::string base = "/sys/devices/system/cpu/cpu" + std::to_string(i);
        long c = read_sysfs_long(base + "/cpu_capacity");
        if (c > 0) {
            caps[i] = c;
            max_cap = (max_cap < 0) ? c : std::max(max_cap, c);
            min_cap = (min_cap < 0) ? c : std::min(min_cap, c);
        }
        long fr = read_sysfs_long(base + "/cpufreq/cpuinfo_max_freq");
        if (fr <= 0) fr = read_sysfs_long(base + "/cpufreq/scaling_max_freq");
        if (fr > 0) {
            freqs[i] = fr;
            max_freq = (max_freq < 0) ? fr : std::max(max_freq, fr);
            min_freq = (min_freq < 0) ? fr : std::min(min_freq, fr);
        }
    }
    {
        std::ifstream ci("/proc/cpuinfo");
        std::string line;
        int cpu = -1;
        while (std::getline(ci, line)) {
            if (line.rfind("processor", 0) == 0) {
                if (auto p = line.find(':'); p != std::string::npos) cpu = std::atoi(line.c_str() + p + 1);
            } else if (cpu >= 0 && cpu < online && line.rfind("CPU part", 0) == 0) {
                if (auto p = line.find(':'); p != std::string::npos) parts[cpu] = static_cast<int>(std::strtol(line.c_str() + p + 1, nullptr, 0));
            }
        }
    }
    if (max_cap > 0 && min_cap > 0 && max_cap * 10 >= min_cap * 12) {
        const long thresh = (max_cap * 70) / 100;
        for (int i = 0; i < online; ++i) if (caps[i] >= thresh) t.big_cores.push_back(i);
    } else if (max_freq > 0 && min_freq > 0 && max_freq > min_freq) {
        for (int i = 0; i < online; ++i) if (freqs[i] > min_freq) t.big_cores.push_back(i);
    }
    if (t.big_cores.empty()) {
        bool saw_little = false;
        std::vector<int> non_little;
        for (int i = 0; i < online; ++i) {
            if (parts[i] == 0xd03 || parts[i] == 0xd04 || parts[i] == 0xd05 || parts[i] == 0xd46 || parts[i] == 0xd80) saw_little = true;
            else if (parts[i] > 0) non_little.push_back(i);
        }
        if (saw_little && !non_little.empty()) t.big_cores = std::move(non_little);
    }
    if (!t.big_cores.empty() && static_cast<int32_t>(t.big_cores.size()) >= online) {
        t.big_cores.clear();
    }
#endif
    if (requested_threads > 0) {
        t.decode_threads = std::clamp<int32_t>(requested_threads, 1, online);
        t.pin_big = !t.big_cores.empty() && t.decode_threads <= static_cast<int32_t>(t.big_cores.size());
    } else if (!t.big_cores.empty()) {
        // On 2-big + 6-little mobile SoCs (e.g. Helio G99 mt6789):
        // - Qwen3.5-2B Q4_0 empirically peaks at 4 threads (5.8 tok/s, 6.2s cold vs 5.1 tok/s @2t, 5.5 tok/s @6t)
        //   while leaving 4 little cores free for Android UI/RenderThread.
        // - Heavy 4B+ K-quant models use 6 threads.
        if (t.big_cores.size() <= 2u && online >= 8) {
            t.decode_threads = heavy_4b_model ? 6 : 4;
            t.pin_big = false;
        } else {
            t.decode_threads = std::clamp<int32_t>(static_cast<int32_t>(t.big_cores.size()), 2, 4);
            t.pin_big = static_cast<int32_t>(t.big_cores.size()) >= t.decode_threads;
        }
    } else {
        t.decode_threads = std::clamp<int32_t>(online > 4 ? online / 2 : online, 2, 4);
        t.pin_big = false;
    }
    if (!t.big_cores.empty()) {
        // MT6789 2xA76+6xA55 -> 6 threads (2xA76 + 4xA55) with dynamic stealing; leaves 2 A55 for Android UI.
        t.batch_threads = std::min<int32_t>(online, std::max<int32_t>(t.decode_threads, std::min<int32_t>(6, static_cast<int32_t>(t.big_cores.size()) + 4)));
    } else {
        const int32_t cap = (online >= 4) ? (online - 1) : online;
        t.batch_threads = std::min<int32_t>(cap, std::max<int32_t>(t.decode_threads, 6));
    }
    return t;
}

struct NiceBoostGuard {
#if defined(__ANDROID__) || defined(__linux__)
    int prev_nice = 0;
    bool active = false;
    NiceBoostGuard() noexcept {
        errno = 0;
        const int cur = ::getpriority(PRIO_PROCESS, 0);
        if (errno == 0 && cur > -4) {
            prev_nice = cur;
            active = (::setpriority(PRIO_PROCESS, 0, -4) == 0);
        }
    }
    ~NiceBoostGuard() noexcept {
        if (active) ::setpriority(PRIO_PROCESS, 0, prev_nice);
    }
#endif
};

inline bool ends_with(const std::string& s, const char* suf) noexcept {
    const size_t n = std::strlen(suf);
    return s.size() >= n && s.compare(s.size() - n, n, suf) == 0;
}

inline size_t utf8_complete_prefix_len(const std::string& s) noexcept {
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const uint8_t b = static_cast<uint8_t>(s[i]);
        size_t need = 1;
        if (b < 0x80u) need = 1;
        else if ((b & 0xE0u) == 0xC0u) need = 2;
        else if ((b & 0xF0u) == 0xE0u) need = 3;
        else if ((b & 0xF8u) == 0xF0u) need = 4;
        else { ++i; continue; }
        if (i + need > n) break;
        i += need;
    }
    return i;
}

bool contains_stop_tag(const std::string& s, size_t* out_pos) noexcept {
    static const char* kStops[] = {"<|im_end|>", "<|endoftext|>", "<|eot_id|>", "<|im_start|>", "<|end_of_text|>"};
    size_t best = std::string::npos;
    for (const char* tag : kStops) {
        const size_t p = s.find(tag);
        if (p != std::string::npos && (best == std::string::npos || p < best)) best = p;
    }
    if (best != std::string::npos) {
        if (out_pos) *out_pos = best;
        return true;
    }
    return false;
}

size_t holdback_tag_len(const std::string& s) noexcept {
    const size_t max_check = std::min<size_t>(s.size(), 16u);
    for (size_t k = max_check; k >= 1u; --k) {
        const char* suf = s.data() + (s.size() - k);
        if (suf[0] != '<') continue;
        static const char* kPrefixes[] = {"<|im_end|>", "<|endoftext|>", "<|eot_id|>", "<|im_start|>", "<|end_of_text|>", "<think>", "</think>"};
        for (const char* tag : kPrefixes) {
            if (k < std::strlen(tag) && std::memcmp(suf, tag, k) == 0) return k;
        }
    }
    return 0u;
}

void append_bytes(std::vector<uint8_t>& dst, const void* src, size_t n) {
    const uint8_t* p = static_cast<const uint8_t*>(src);
    dst.insert(dst.end(), p, p + n);
}

bool read_bytes(const uint8_t*& cur, const uint8_t* end, void* dst, size_t n) noexcept {
    if (static_cast<size_t>(end - cur) < n) return false;
    std::memcpy(dst, cur, n);
    cur += n;
    return true;
}

}  // namespace

bool NexusEngine::PrefixSnapshot::matches_strict_prefix(const std::vector<int32_t>& prompt) const noexcept {
    if (tokens.empty() || state_blob.empty() || tokens.size() >= prompt.size()) return false;
    return std::equal(tokens.begin(), tokens.end(), prompt.begin());
}

NexusEngine::NexusEngine() = default;

NexusEngine::~NexusEngine() {
    unload();
}

void NexusEngine::set_error(const std::string& msg) const {
    std::lock_guard<std::mutex> lk(info_mutex_);
    last_error_ = msg;
}

void NexusEngine::set_timings(const std::string& msg) const {
    std::lock_guard<std::mutex> lk(info_mutex_);
    last_timings_ = msg;
}

std::string NexusEngine::get_last_error() const {
    std::lock_guard<std::mutex> lk(info_mutex_);
    return last_error_;
}

std::string NexusEngine::get_last_timings() const {
    std::lock_guard<std::mutex> lk(info_mutex_);
    return last_timings_;
}

std::string NexusEngine::get_model_info_string() const {
    std::lock_guard<std::mutex> lk(info_mutex_);
    return cached_model_info_;
}

NexusTelemetrySnapshot NexusEngine::get_telemetry_snapshot() const noexcept {
    NexusTelemetrySnapshot s;
    s.isa = nexus_isa_name();
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        s.model_desc = cached_model_desc_;
    }
    s.n_ctx = stat_n_ctx_.load(std::memory_order_relaxed);
    s.decode_threads = stat_dec_thr_.load(std::memory_order_relaxed);
    s.batch_threads = stat_bat_thr_.load(std::memory_order_relaxed);
    s.kv_bits = stat_kv_bits_.load(std::memory_order_relaxed);
    s.pin_big = stat_pin_big_.load(std::memory_order_relaxed);
    s.has_vision = has_vision_.load(std::memory_order_relaxed);
    s.guard_enabled = guard_enabled_.load(std::memory_order_relaxed);
    s.vault_enabled = vault_enabled_.load(std::memory_order_relaxed);
    s.guard_triggers = guard_triggers_.load(std::memory_order_relaxed);
    s.vault_hits = vault_hits_.load(std::memory_order_relaxed);
    s.vault_saves = vault_saves_.load(std::memory_order_relaxed);
    s.vault_bytes = vault_bytes_on_disk_.load(std::memory_order_relaxed);
    s.last_prefill_ms = last_prefill_ms_.load(std::memory_order_relaxed);
    s.last_ttft_ms = last_ttft_ms_.load(std::memory_order_relaxed);
    s.last_tps = last_tps_.load(std::memory_order_relaxed);
    s.last_reuse_tokens = last_reuse_tok_.load(std::memory_order_relaxed);
    return s;
}

std::string NexusEngine::get_stats_string() const {
    const double vault_mb = static_cast<double>(vault_bytes_on_disk_.load(std::memory_order_relaxed)) / (1024.0 * 1024.0);
    const uint32_t hev = last_head_eval_.load(std::memory_order_relaxed);
    const uint32_t htot = last_head_total_.load(std::memory_order_relaxed);
    std::ostringstream ss;
    ss << std::fixed << std::setprecision(1)
       << "NEXUS-v59 | ISA=" << nexus_isa_name()
       << " | KV=Q" << stat_kv_bits_.load(std::memory_order_relaxed)
       << " | thr=" << stat_dec_thr_.load(std::memory_order_relaxed) << "/" << stat_bat_thr_.load(std::memory_order_relaxed);
    if (htot > 0u) {
        ss << " | HEAD=" << (100.0 * static_cast<double>(hev) / static_cast<double>(htot)) << "%";
    }
    ss << " | Guard=" << (guard_enabled_.load(std::memory_order_relaxed) ? "1" : "0")
       << " trig=" << guard_triggers_.load(std::memory_order_relaxed)
       << " | Vault=" << (vault_enabled_.load(std::memory_order_relaxed) ? "1" : "0")
       << " hits=" << vault_hits_.load(std::memory_order_relaxed)
       << " saves=" << vault_saves_.load(std::memory_order_relaxed)
       << " " << vault_mb << "MB"
       << " | " << last_tps_.load(std::memory_order_relaxed) << " tok/s";
    return ss.str();
}

void NexusEngine::configure_nexus(
    const std::string& vault_dir,
    bool sam_enabled,
    bool guard_enabled,
    bool disk_vault_enabled,
    int32_t max_vault_mb
) {
    // Lock-free w.r.t. exec_mutex_ so Koliti Studio never blocks during generation!
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        vault_dir_ = vault_dir;
    }
    sam_enabled_.store(sam_enabled, std::memory_order_relaxed);
    guard_enabled_.store(guard_enabled, std::memory_order_relaxed);
    vault_enabled_.store(disk_vault_enabled, std::memory_order_relaxed);
    const uint64_t mb = static_cast<uint64_t>(std::clamp<int32_t>(max_vault_mb, 0, 512));
    max_vault_bytes_.store(mb * 1024ULL * 1024ULL, std::memory_order_relaxed);
    if (disk_vault_enabled && !vault_dir.empty()) {
        ensure_dir_exists(vault_dir);
    }
}

void NexusEngine::clear_vault() {
    stop_vault_writer(false);
    clear_vault_files();
    // Safe: turn_snapshot_ is only cleared on idle clear or inside exec_mutex_.
    if (exec_mutex_.try_lock()) {
        turn_snapshot_.clear();
        exec_mutex_.unlock();
    }
}

void NexusEngine::clear_turn_memory() {
    std::lock_guard<std::mutex> lk(exec_mutex_);
    if (!loaded_.load(std::memory_order_relaxed)) return;
    reset_runtime_state();
    turn_snapshot_.clear();
}

NexusEngine::TensorView NexusEngine::get_tensor(const std::string& name) const {
    TensorView tv;
    if (!map_base_) return tv;
    const auto* info = gguf_.find_tensor(name);
    if (!info) return tv;
    tv.data = static_cast<const uint8_t*>(map_base_) + tensor_base_offset_ + info->relative_offset;
    tv.qtype = static_cast<int32_t>(info->ggml_type);
    if (info->dims.size() > 0) tv.ne0 = static_cast<uint32_t>(info->dims[0]);
    if (info->dims.size() > 1) tv.ne1 = static_cast<uint32_t>(info->dims[1]);
    return tv;
}

bool NexusEngine::read_f32_vec(const std::string& name, std::vector<float>& dst, bool required) const {
    const auto* info = gguf_.find_tensor(name);
    if (!info || !map_base_) {
        dst.clear();
        return !required;
    }
    uint64_t n = 1u;
    for (uint64_t d : info->dims) n *= d;
    dst.resize(static_cast<size_t>(n));
    const void* src = static_cast<const uint8_t*>(map_base_) + tensor_base_offset_ + info->relative_offset;
    return nexus::ops::dequant_tensor_f32(static_cast<int32_t>(info->ggml_type), src, n, dst.data());
}

void NexusEngine::unload() noexcept {
    cancel_flag_.store(true, std::memory_order_relaxed);
    std::lock_guard<std::mutex> lk(exec_mutex_);
    unload_locked();
}

namespace {

inline bool contains_stop_tag_or_append(std::vector<int32_t>& dst, const std::vector<int32_t>& src) {
    dst.insert(dst.end(), src.begin(), src.end());
    return !src.empty();
}

inline void encode_content_with_allowed_tags(
    const nexus::tok::NexusTokenizer& tok,
    const std::string& text,
    const char* const* tags,
    size_t n_tags,
    std::vector<int32_t>& out
) {
    if (text.empty()) return;
    if (!tags || n_tags == 0u) {
        contains_stop_tag_or_append(out, tok.encode(text, false, false));
        return;
    }
    size_t pos = 0u;
    size_t plain = 0u;
    while (pos < text.size()) {
        if (text[pos] == '<') {
            size_t matched_len = 0u;
            for (size_t i = 0u; i < n_tags; ++i) {
                const size_t tlen = std::strlen(tags[i]);
                if (tlen > 0u && pos + tlen <= text.size()
                        && std::memcmp(text.data() + pos, tags[i], tlen) == 0) {
                    matched_len = tlen;
                    break;
                }
            }
            if (matched_len > 0u) {
                if (pos > plain) {
                    contains_stop_tag_or_append(out, tok.encode(text.substr(plain, pos - plain), false, false));
                }
                contains_stop_tag_or_append(out, tok.encode(text.substr(pos, matched_len), false, true));
                pos += matched_len;
                plain = pos;
                continue;
            }
        }
        ++pos;
    }
    if (plain < text.size()) {
        contains_stop_tag_or_append(out, tok.encode(text.substr(plain), false, false));
    }
}

inline void encode_user_turn_safe(
    const nexus::tok::NexusTokenizer& tok,
    const std::string& user_text,
    std::vector<int32_t>& out
) {
    static constexpr const char* kOpenResp = "<tool_response>\n";
    static constexpr const char* kCloseResp = "\n</tool_response>";
    const size_t open_len = std::strlen(kOpenResp);
    const size_t close_len = std::strlen(kCloseResp);
    if (user_text.compare(0, open_len, kOpenResp) == 0) {
        const size_t close_pos = user_text.find(kCloseResp, open_len);
        if (close_pos != std::string::npos) {
            contains_stop_tag_or_append(out, tok.encode("<tool_response>", false, true));
            contains_stop_tag_or_append(out, tok.encode("\n", false, false));
            contains_stop_tag_or_append(out, tok.encode(user_text.substr(open_len, close_pos - open_len), false, false));
            contains_stop_tag_or_append(out, tok.encode("\n", false, false));
            contains_stop_tag_or_append(out, tok.encode("</tool_response>", false, true));
            if (close_pos + close_len < user_text.size()) {
                contains_stop_tag_or_append(out, tok.encode(user_text.substr(close_pos + close_len), false, false));
            }
            return;
        }
    }
    contains_stop_tag_or_append(out, tok.encode(user_text, false, false));
}

inline void encode_assistant_turn_safe(
    const nexus::tok::NexusTokenizer& tok,
    const std::string& asst_text,
    std::vector<int32_t>& out
) {
    static constexpr const char* kAsstTags[] = {"<tool_call>", "</tool_call>", "<think>", "</think>"};
    encode_content_with_allowed_tags(tok, asst_text, kAsstTags, 4u, out);
}

inline std::vector<int32_t> encode_chat_prompt_safe(
    const nexus::tok::NexusTokenizer& tok,
    const std::string& system_prompt,
    const std::vector<std::pair<std::string, std::string>>& history,
    const std::string& user_prompt,
    bool enable_thinking,
    bool prepend_think_in_history,
    bool include_user_and_assistant_suffix = true
) {
    std::vector<int32_t> out;
    if (tok.add_bos() && tok.bos_id() >= 0) {
        out.push_back(tok.bos_id());
    }
    if (tok.is_llama3_chat()) {
        contains_stop_tag_or_append(out, tok.encode("<|begin_of_text|>", false, true));
        if (!system_prompt.empty()) {
            contains_stop_tag_or_append(out, tok.encode("<|start_header_id|>system<|end_header_id|>\n\n", false, true));
            contains_stop_tag_or_append(out, tok.encode(system_prompt, false, true));
            contains_stop_tag_or_append(out, tok.encode("<|eot_id|>", false, true));
        }
        for (const auto& turn : history) {
            contains_stop_tag_or_append(out, tok.encode("<|start_header_id|>user<|end_header_id|>\n\n", false, true));
            encode_user_turn_safe(tok, turn.first, out);
            contains_stop_tag_or_append(out, tok.encode("<|eot_id|><|start_header_id|>assistant<|end_header_id|>\n\n", false, true));
            encode_assistant_turn_safe(tok, turn.second, out);
            contains_stop_tag_or_append(out, tok.encode("<|eot_id|>", false, true));
        }
        contains_stop_tag_or_append(out, tok.encode("<|start_header_id|>user<|end_header_id|>\n\n", false, true));
        if (include_user_and_assistant_suffix) {
            encode_user_turn_safe(tok, user_prompt, out);
            contains_stop_tag_or_append(out, tok.encode("<|eot_id|><|start_header_id|>assistant<|end_header_id|>\n\n", false, true));
        }
        return out;
    }

    if (!system_prompt.empty()) {
        contains_stop_tag_or_append(out, tok.encode("<|im_start|>system\n", false, true));
        contains_stop_tag_or_append(out, tok.encode(system_prompt, false, true));
        contains_stop_tag_or_append(out, tok.encode("<|im_end|>\n", false, true));
    }
    for (const auto& turn : history) {
        contains_stop_tag_or_append(out, tok.encode("<|im_start|>user\n", false, true));
        encode_user_turn_safe(tok, turn.first, out);
        contains_stop_tag_or_append(out, tok.encode("<|im_end|>\n<|im_start|>assistant\n", false, true));
        if (prepend_think_in_history && turn.second.rfind("<think>", 0) != 0) {
            contains_stop_tag_or_append(out, tok.encode("<think>\n\n</think>\n\n", false, true));
        }
        encode_assistant_turn_safe(tok, turn.second, out);
        contains_stop_tag_or_append(out, tok.encode("<|im_end|>\n", false, true));
    }
    contains_stop_tag_or_append(out, tok.encode("<|im_start|>user\n", false, true));
    if (include_user_and_assistant_suffix) {
        encode_user_turn_safe(tok, user_prompt, out);
        contains_stop_tag_or_append(out, tok.encode("<|im_end|>\n<|im_start|>assistant\n", false, true));
        if (!tok.encode("</think>", false, true).empty() && tok.is_special(tok.encode("</think>", false, true)[0])) {
            contains_stop_tag_or_append(out, tok.encode(enable_thinking ? "<think>\n" : "<think>\n\n</think>\n\n", false, true));
        } else {
            const std::string probe = tok.format_chat_prompt("", {}, "", enable_thinking, false);
            if (probe.find("</think>") != std::string::npos || probe.find("<think>") != std::string::npos) {
                contains_stop_tag_or_append(out, tok.encode(enable_thinking ? "<think>\n" : "<think>\n\n</think>\n\n", false, true));
            }
        }
    }
    return out;
}

} // namespace

void NexusEngine::unload_locked() noexcept {
    stop_head_index_builder();
    stop_vault_writer(true);
    {
        std::lock_guard<std::mutex> hlk(head_mutex_);
        q6k_head_.reset();
    }
    head_ready_.store(false, std::memory_order_release);
    head_disabled_high_surv_.store(false, std::memory_order_relaxed);
    last_head_eval_.store(0u, std::memory_order_relaxed);
    last_head_total_.store(0u, std::memory_order_relaxed);

    vision_.unload();
    tok_.clear();
    gguf_.reset();
    std::vector<LayerWeights>().swap(layers_);
    std::vector<float>().swap(output_norm_);
    std::vector<AttnKvCache>().swap(attn_kv_);
    std::vector<int32_t>().swap(layer_to_attn_idx_);
    std::vector<std::vector<float>>().swap(conv_states_);
    std::vector<std::vector<float>>().swap(ssm_states_);
    std::vector<int32_t>().swap(cached_tokens_);
    std::vector<PrefixSnapshot>().swap(sys_snapshots_);
    std::vector<int32_t>().swap(turn_snapshot_.tokens);
    std::vector<uint8_t>().swap(turn_snapshot_.state_blob);
    turn_snapshot_.lru_stamp = 0;
    std::vector<float>().swap(rope_inv_freq_);
    // Release all ForwardScratch buffer capacities completely.
    std::vector<float>().swap(scratch_.x);
    std::vector<float>().swap(scratch_.xn);
    std::vector<float>().swap(scratch_.proj);
    std::vector<float>().swap(scratch_.ffn_h);
    std::vector<float>().swap(scratch_.qkv_mix);
    std::vector<float>().swap(scratch_.z_gate);
    std::vector<float>().swap(scratch_.beta_buf);
    std::vector<float>().swap(scratch_.alpha_buf);
    std::vector<float>().swap(scratch_.lin_out);
    std::vector<float>().swap(scratch_.q_full);
    std::vector<float>().swap(scratch_.k_buf);
    std::vector<float>().swap(scratch_.v_buf);
    std::vector<float>().swap(scratch_.attn_res);
    std::vector<float>().swap(scratch_.gate_buf);
    std::vector<float>().swap(scratch_.q_heads);
    std::vector<float>().swap(scratch_.q_one);
    std::vector<float>().swap(scratch_.o_full);
    std::vector<float>().swap(scratch_.tmp_work);
    std::vector<float>().swap(scratch_.last_h);
    scratch_.act_q8.release();
    scratch_.act_q8k.release();
    cur_pos_ = 0;
    if (guard_) {
        nexus_guard_free(guard_);
        guard_ = nullptr;
    }
    if (sam_) {
        nexus_sam_free(sam_);
        sam_ = nullptr;
    }
    nexus_nexter_trim_scratch();
#if defined(_WIN32)
    if (map_base_) { ::UnmapViewOfFile(map_base_); map_base_ = nullptr; }
    if (win_fm_) { ::CloseHandle(static_cast<HANDLE>(win_fm_)); win_fm_ = nullptr; }
    if (win_fh_) { ::CloseHandle(static_cast<HANDLE>(win_fh_)); win_fh_ = nullptr; }
#else
    if (map_base_ && map_len_ > 0) { ::munmap(map_base_, map_len_); map_base_ = nullptr; map_len_ = 0; }
    if (map_fd_ >= 0) { ::close(map_fd_); map_fd_ = -1; }
#endif
    loaded_.store(false, std::memory_order_release);
    has_vision_.store(false, std::memory_order_relaxed);
    stat_n_ctx_.store(0, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        cached_model_info_.clear();
        cached_model_desc_.clear();
    }
    nexus::io::nexus_global_spin_pool().shutdown_idle_workers();
    nexus::ops::trim_thread_local_scratch();
#if defined(__ANDROID__) && defined(M_PURGE)
    using MalloptFn = int (*)(int, int);
    static MalloptFn s_mallopt = reinterpret_cast<MalloptFn>(::dlsym(RTLD_DEFAULT, "mallopt"));
    if (s_mallopt != nullptr) {
        s_mallopt(M_PURGE, 0);
    }
#endif
}

bool NexusEngine::load_from_path(
    const std::string& model_path,
    const std::string& mmproj_path,
    int32_t n_ctx,
    int32_t n_threads,
    int32_t kv_quant_bits,
    bool flash_attn,
    std::string* err
) {
    std::lock_guard<std::mutex> lk(exec_mutex_);
    unload_locked();
    if (!gguf_.open_file(model_path, err)) {
        if (err) set_error(*err);
        return false;
    }
    tensor_base_offset_ = gguf_.data_offset();

#if defined(_WIN32)
    HANDLE fh = ::CreateFileA(model_path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (fh == INVALID_HANDLE_VALUE) { if (err) *err = "open failed: " + model_path; return false; }
    LARGE_INTEGER fsz{};
    if (!::GetFileSizeEx(fh, &fsz) || fsz.QuadPart <= 0) { ::CloseHandle(fh); return false; }
    HANDLE fm = ::CreateFileMappingA(fh, nullptr, PAGE_READONLY, 0, 0, nullptr);
    if (!fm) { ::CloseHandle(fh); return false; }
    void* base = ::MapViewOfFile(fm, FILE_MAP_READ, 0, 0, 0);
    if (!base) { ::CloseHandle(fm); ::CloseHandle(fh); return false; }
    win_fh_ = fh; win_fm_ = fm; map_base_ = base; map_len_ = static_cast<size_t>(fsz.QuadPart);
#else
    int fd = ::open(model_path.c_str(), O_RDONLY);
    if (fd < 0) { if (err) *err = "open failed: " + model_path; return false; }
    struct stat st{};
    if (::fstat(fd, &st) != 0 || st.st_size <= 0) { ::close(fd); return false; }
    void* base = ::mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
    if (base == MAP_FAILED) { ::close(fd); return false; }
    ::madvise(base, static_cast<size_t>(st.st_size), MADV_SEQUENTIAL);
    map_fd_ = fd; map_base_ = base; map_len_ = static_cast<size_t>(st.st_size);
#endif
    return finalize_init_locked(mmproj_path, n_ctx, n_threads, kv_quant_bits, flash_attn, err);
}

bool NexusEngine::load_from_fd(
    int fd,
    uint64_t offset,
    uint64_t length,
    const std::string& mmproj_path,
    int32_t n_ctx,
    int32_t n_threads,
    int32_t kv_quant_bits,
    bool flash_attn,
    std::string* err
) {
#if defined(_WIN32)
    (void)fd; (void)offset; (void)length; (void)mmproj_path; (void)n_ctx; (void)n_threads; (void)kv_quant_bits; (void)flash_attn;
    if (err) *err = "load_from_fd not supported on Win32";
    return false;
#else
    std::lock_guard<std::mutex> lk(exec_mutex_);
    unload_locked();
    if (fd < 0 || length < 1024u) {
        if (err) *err = "Invalid APK AssetFileDescriptor range";
        return false;
    }
    const int dup_fd = ::dup(fd);
    if (dup_fd < 0) {
        if (err) *err = "dup(fd) failed";
        return false;
    }
    const uint64_t page_sz = static_cast<uint64_t>(::sysconf(_SC_PAGESIZE));
    const uint64_t aligned_off = (offset / page_sz) * page_sz;
    const uint64_t delta = offset - aligned_off;
    const size_t map_len = static_cast<size_t>(delta + length);
    void* base = ::mmap(nullptr, map_len, PROT_READ, MAP_PRIVATE, dup_fd, static_cast<off_t>(aligned_off));
    if (base == MAP_FAILED) {
        ::close(dup_fd);
        if (err) *err = "mmap(apk_fd) failed";
        return false;
    }
    ::madvise(base, map_len, MADV_SEQUENTIAL);
    map_fd_ = dup_fd;
    map_base_ = base;
    map_len_ = map_len;

    const uint8_t* model_ptr = static_cast<const uint8_t*>(base) + delta;
    if (!gguf_.parse_memory(model_ptr, static_cast<size_t>(length), err)) {
        unload_locked();
        return false;
    }
    tensor_base_offset_ = delta + gguf_.data_offset();
    return finalize_init_locked(mmproj_path, n_ctx, n_threads, kv_quant_bits, flash_attn, err);
#endif
}

bool NexusEngine::finalize_init_locked(
    const std::string& mmproj_path,
    int32_t n_ctx,
    int32_t n_threads,
    int32_t kv_quant_bits,
    bool /*flash_attn*/,
    std::string* err
) {
    if (!tok_.load(gguf_, err)) {
        unload_locked();
        return false;
    }

    std::string arch_str = "llama";
    if (const auto* v = gguf_.find_kv("general.architecture"); v && v->type == nexus::gguf::GgufValueType::STRING) {
        arch_str = v->str;
    }
    if (arch_str == "qwen35") {
        arch_ = Arch::QWEN35;
    } else if (arch_str == "llama" || arch_str == "qwen2" || arch_str == "qwen3") {
        arch_ = Arch::LLAMA_DENSE;
    } else {
        if (err) *err = "Unsupported GGUF architecture: " + arch_str;
        unload_locked();
        return false;
    }

    const std::string p = arch_str + ".";
    uint64_t u = 0;
    double d = 0.0;
    auto get_u = [&](const std::string& key, uint32_t& out) {
        if (const auto* v = gguf_.find_kv(p + key); v && v->as_u64(u)) out = static_cast<uint32_t>(u);
    };
    auto get_f = [&](const std::string& key, float& out) {
        if (const auto* v = gguf_.find_kv(p + key); v && v->as_f64(d)) out = static_cast<float>(d);
    };

    get_u("block_count", n_layer_);
    get_u("embedding_length", n_embd_);
    get_u("feed_forward_length", n_ff_);
    get_u("attention.head_count", n_head_);
    n_head_kv_ = n_head_;
    get_u("attention.head_count_kv", n_head_kv_);
    get_f("attention.layer_norm_rms_epsilon", rms_eps_);
    get_f("rope.freq_base", rope_freq_base_);
    head_dim_k_ = n_head_ ? (n_embd_ / n_head_) : 0u;
    head_dim_v_ = head_dim_k_;
    get_u("attention.key_length", head_dim_k_);
    get_u("attention.value_length", head_dim_v_);
    rope_dim_ = head_dim_k_;
    get_u("rope.dimension_count", rope_dim_);
    vocab_size_ = static_cast<uint32_t>(tok_.vocab_size());

    if (const auto* rs = gguf_.find_kv(p + "rope.dimension_sections");
        rs && rs->type == nexus::gguf::GgufValueType::ARRAY) {
        for (size_t i = 0; i < std::min<size_t>(4u, rs->arr.size()); ++i) {
            uint64_t sv = 0;
            if (rs->arr[i].as_u64(sv)) rope_sections_[i] = static_cast<int32_t>(sv);
        }
    }

    if (arch_ == Arch::QWEN35) {
        get_u("ssm.conv_kernel", ssm_conv_k_);
        get_u("ssm.state_size", ssm_d_state_);
        get_u("ssm.group_count", ssm_n_group_);
        get_u("ssm.time_step_rank", ssm_dt_rank_);
        get_u("ssm.inner_size", ssm_d_inner_);
        get_u("full_attention_interval", full_attn_interval_);
        use_imrope_ = (rope_sections_[0] > 0 || rope_sections_[1] > 0 || rope_sections_[2] > 0);
        use_neox_rope_ = true;
    } else {
        use_imrope_ = false;
        use_neox_rope_ = (arch_str == "qwen2" || arch_str == "qwen3");
    }

    if (n_layer_ == 0 || n_embd_ == 0 || n_head_ == 0 || vocab_size_ == 0) {
        if (err) *err = "Invalid GGUF model hyperparameters";
        unload_locked();
        return false;
    }

    tok_embd_ = get_tensor("token_embd.weight");
    output_w_ = get_tensor("output.weight");
    if (!output_w_.valid()) output_w_ = tok_embd_;
    if (!tok_embd_.valid() || !output_w_.valid() || !read_f32_vec("output_norm.weight", output_norm_, true)) {
        if (err) *err = "Missing token_embd/output/output_norm tensors";
        unload_locked();
        return false;
    }

    layers_.resize(n_layer_);
    layer_to_attn_idx_.assign(n_layer_, -1);
    conv_states_.resize(n_layer_);
    ssm_states_.resize(n_layer_);
    uint32_t n_attn_layers = 0;

    for (uint32_t il = 0; il < n_layer_; ++il) {
        const std::string lp = "blk." + std::to_string(il) + ".";
        LayerWeights& lw = layers_[il];
        lw.is_recurrent = (arch_ == Arch::QWEN35) && (((il + 1u) % full_attn_interval_) != 0u);
        if (!read_f32_vec(lp + "attn_norm.weight", lw.attn_norm, true)) {
            if (err) *err = "Missing attn_norm at layer " + std::to_string(il);
            unload_locked();
            return false;
        }
        if (arch_ == Arch::QWEN35) {
            if (!read_f32_vec(lp + "post_attention_norm.weight", lw.post_norm, false)
                    && !read_f32_vec(lp + "attn_post_norm.weight", lw.post_norm, true)) {
                if (err) *err = "Missing post_attention_norm at layer " + std::to_string(il);
                unload_locked();
                return false;
            }
        } else {
            if (!read_f32_vec(lp + "ffn_norm.weight", lw.post_norm, true)) {
                if (err) *err = "Missing ffn_norm at layer " + std::to_string(il);
                unload_locked();
                return false;
            }
        }
        lw.ffn_gate = get_tensor(lp + "ffn_gate.weight");
        lw.ffn_up = get_tensor(lp + "ffn_up.weight");
        lw.ffn_down = get_tensor(lp + "ffn_down.weight");
        if (!lw.ffn_gate.valid() || !lw.ffn_up.valid() || !lw.ffn_down.valid()) {
            if (err) *err = "Missing FFN tensor at layer " + std::to_string(il);
            unload_locked();
            return false;
        }

        if (lw.is_recurrent) {
            lw.wqkv_z = get_tensor(lp + "attn_qkv_gate.weight");
            if (!lw.wqkv_z.valid()) {
                lw.wqkv = get_tensor(lp + "attn_qkv.weight");
                lw.wqkv_gate = get_tensor(lp + "attn_gate.weight");
                if (!lw.wqkv.valid() || !lw.wqkv_gate.valid()) {
                    if (err) *err = "Missing linear attn qkv/gate at layer " + std::to_string(il);
                    unload_locked();
                    return false;
                }
            }
            lw.ssm_ba_cat = get_tensor(lp + "ssm_beta_alpha_cat.weight");
            if (!lw.ssm_ba_cat.valid()) {
                lw.ssm_beta = get_tensor(lp + "ssm_beta.weight");
                lw.ssm_alpha = get_tensor(lp + "ssm_alpha.weight");
                if (!lw.ssm_beta.valid() || !lw.ssm_alpha.valid()) {
                    if (err) *err = "Missing ssm_beta/ssm_alpha at layer " + std::to_string(il);
                    unload_locked();
                    return false;
                }
            }
            // ssm_conv1d.weight is [d_conv, conv_channels] in GGUF (contiguous along d_conv!).
            if (!read_f32_vec(lp + "ssm_conv1d.weight", lw.ssm_conv1d, true)
                    || !read_f32_vec(lp + "ssm_dt.bias", lw.ssm_dt, true)
                    || !read_f32_vec(lp + "ssm_a", lw.ssm_a, true)
                    || !read_f32_vec(lp + "ssm_norm.weight", lw.ssm_norm, true)) {
                if (err) *err = "Missing ssm param tensor at layer " + std::to_string(il);
                unload_locked();
                return false;
            }
            lw.ssm_out = get_tensor(lp + "ssm_out.weight");
            if (!lw.ssm_out.valid()) {
                if (err) *err = "Missing ssm_out at layer " + std::to_string(il);
                unload_locked();
                return false;
            }
            const uint32_t conv_ch = ssm_n_group_ * ssm_d_state_ * 2u + ssm_d_inner_;
            conv_states_[il].assign(static_cast<size_t>(conv_ch) * (ssm_conv_k_ > 1u ? ssm_conv_k_ - 1u : 0u), 0.0f);
            ssm_states_[il].assign(static_cast<size_t>(ssm_dt_rank_) * ssm_d_state_ * ssm_d_state_, 0.0f);
        } else {
            lw.wq = get_tensor(lp + "attn_q.weight");
            lw.wk = get_tensor(lp + "attn_k.weight");
            lw.wv = get_tensor(lp + "attn_v.weight");
            lw.wo = get_tensor(lp + "attn_output.weight");
            if (!lw.wq.valid() || !lw.wk.valid() || !lw.wv.valid() || !lw.wo.valid()) {
                if (err) *err = "Missing attn Q/K/V/O at layer " + std::to_string(il);
                unload_locked();
                return false;
            }
            read_f32_vec(lp + "attn_q.bias", lw.bq, false);
            read_f32_vec(lp + "attn_k.bias", lw.bk, false);
            read_f32_vec(lp + "attn_v.bias", lw.bv, false);
            read_f32_vec(lp + "attn_q_norm.weight", lw.q_norm, false);
            read_f32_vec(lp + "attn_k_norm.weight", lw.k_norm, false);
            layer_to_attn_idx_[il] = static_cast<int32_t>(n_attn_layers++);
        }
    }

    // Configure context & NEXUS Paged KV Pool
    n_ctx_ = std::clamp<int32_t>(n_ctx >= 512 ? n_ctx : 2048, 512, 16384);
    kv_bits_ = (kv_quant_bits == 4 || kv_quant_bits == 16) ? kv_quant_bits : 8;
    const int32_t kv_mode = (kv_bits_ == 4) ? NEXUS_KV_Q4_G32 : ((kv_bits_ == 16) ? NEXUS_KV_BF16 : NEXUS_KV_Q8_G32);
    const uint32_t max_pages = (static_cast<uint32_t>(n_ctx_) + kPageSize - 1u) / kPageSize;
    const uint32_t ng = head_dim_k_ / 32u;

    attn_kv_.resize(n_attn_layers);
    for (uint32_t ai = 0; ai < n_attn_layers; ++ai) {
        AttnKvCache& kv = attn_kv_[ai];
        kv.max_pages = max_pages;
        kv.head_dim = head_dim_k_;
        kv.n_kv_heads = n_head_kv_;
        kv.page_size = kPageSize;
        kv.kv_mode = kv_mode;
        const size_t total_slots = static_cast<size_t>(n_head_kv_) * max_pages * kPageSize;
        if (kv_mode == NEXUS_KV_BF16) {
            kv.k_bf16.assign(total_slots * head_dim_k_, 0u);
            kv.v_bf16.assign(total_slots * head_dim_k_, 0u);
        } else {
            const size_t tok_bytes = (kv_mode == NEXUS_KV_Q4_G32) ? (head_dim_k_ / 2u) : head_dim_k_;
            kv.k_q.assign(total_slots * tok_bytes, 0u);
            kv.v_q.assign(total_slots * tok_bytes, 0u);
            kv.k_sc.assign(total_slots * ng, 0u);
            kv.v_sc.assign(total_slots * ng, 0u);
        }
        kv.k_cur_f32.assign(static_cast<size_t>(n_head_kv_) * kPageSize * head_dim_k_, 0.0f);
        kv.v_cur_f32.assign(static_cast<size_t>(n_head_kv_) * kPageSize * head_dim_k_, 0.0f);
        kv.cur_len = 0;
    }

    // Configure big.LITTLE threadpool topology
    const bool heavy_4b = (n_embd_ >= 2560u || n_layer_ >= 32u);
    const Topology topo = detect_topology(n_threads, heavy_4b);
    decode_threads_ = topo.decode_threads;
    batch_threads_ = topo.batch_threads;
    pin_big_ = topo.pin_big;
    big_cores_ = topo.big_cores;
    auto& pool = nexus::io::nexus_global_spin_pool();
    pool.configure_topology(batch_threads_, big_cores_);
    pool.set_active_threads(decode_threads_, pin_big_);
    pool.pause_idle();

    if (guard_) nexus_guard_free(guard_);
    guard_ = nexus_guard_create(6, 5, 4, 28, 4);
    if (sam_) nexus_sam_free(sam_);
    sam_ = nexus_sam_create(static_cast<uint32_t>(std::max<int32_t>(2048, n_ctx_)));

    if (!mmproj_path.empty()) {
        std::string verr;
        if (vision_.load(mmproj_path, &verr)) {
            has_vision_.store(true, std::memory_order_relaxed);
        } else {
            has_vision_.store(false, std::memory_order_relaxed);
        }
    }

    std::string mname = arch_str;
    if (const auto* v = gguf_.find_kv("general.name"); v && v->type == nexus::gguf::GgufValueType::STRING) {
        mname = v->str;
    }
    model_desc_ = mname + " (" + arch_str + ")";
    uint64_t h = fnv1a_64(model_desc_.data(), model_desc_.size());
    h = fnv1a_64(&n_layer_, sizeof(n_layer_), h);
    h = fnv1a_64(&n_embd_, sizeof(n_embd_), h);
    h = fnv1a_64(&vocab_size_, sizeof(vocab_size_), h);
    model_hash_ = h;
    {
        const uint32_t n_dims = rope_dim_ > 0u ? std::min(rope_dim_, head_dim_k_) : head_dim_k_;
        const uint32_t half = n_dims / 2u;
        rope_inv_freq_.resize(half);
        for (uint32_t s = 0; s < half; ++s) {
            rope_inv_freq_[s] = std::pow(rope_freq_base_, -2.0f * static_cast<float>(s) / static_cast<float>(n_dims));
        }
    }

    stat_n_ctx_.store(n_ctx_, std::memory_order_relaxed);
    stat_dec_thr_.store(decode_threads_, std::memory_order_relaxed);
    stat_bat_thr_.store(batch_threads_, std::memory_order_relaxed);
    stat_kv_bits_.store(kv_bits_, std::memory_order_relaxed);
    stat_pin_big_.store(pin_big_, std::memory_order_relaxed);
    {
        std::ostringstream ss;
        ss << model_desc_
           << " | NEXUS-v59 | ctx=" << n_ctx_
           << " | thr=" << decode_threads_ << "/" << batch_threads_
           << (pin_big_ ? "(big)" : "")
           << " | kv=Q" << kv_bits_
           << " | vision=" << (has_vision_.load(std::memory_order_relaxed) ? "ready" : "off");
        std::lock_guard<std::mutex> lk(info_mutex_);
        cached_model_desc_ = model_desc_;
        cached_model_info_ = ss.str();
    }

    // Free parsed GGUF KV metadata/tensor directory immediately (~40-70 MB saved while loaded!).
    gguf_.reset();
    loaded_.store(true, std::memory_order_release);
    cancel_flag_.store(false, std::memory_order_relaxed);
    return true;
}

void NexusEngine::reset_runtime_state() {
    for (auto& cs : conv_states_) std::fill(cs.begin(), cs.end(), 0.0f);
    for (auto& ss : ssm_states_) std::fill(ss.begin(), ss.end(), 0.0f);
    for (auto& kv : attn_kv_) {
        kv.cur_len = 0;
    }
    cached_tokens_.clear();
    cur_pos_ = 0;
}

void NexusEngine::serialize_state(std::vector<uint8_t>& out) const {
    out.clear();
    uint32_t tc = cur_pos_;
    append_bytes(out, &tc, sizeof(tc));
    // Recurrent states
    uint32_t n_recr = 0;
    for (uint32_t il = 0; il < n_layer_; ++il) if (layers_[il].is_recurrent) ++n_recr;
    append_bytes(out, &n_recr, sizeof(n_recr));
    for (uint32_t il = 0; il < n_layer_; ++il) {
        if (!layers_[il].is_recurrent) continue;
        const uint32_t cs_sz = static_cast<uint32_t>(conv_states_[il].size() * sizeof(float));
        const uint32_t ss_sz = static_cast<uint32_t>(ssm_states_[il].size() * sizeof(float));
        append_bytes(out, &il, sizeof(il));
        append_bytes(out, &cs_sz, sizeof(cs_sz));
        append_bytes(out, conv_states_[il].data(), cs_sz);
        append_bytes(out, &ss_sz, sizeof(ss_sz));
        append_bytes(out, ssm_states_[il].data(), ss_sz);
    }
    // Paged KV used pages only (super compact!)
    const uint32_t used_pages = (tc + kPageSize - 1u) / kPageSize;
    const uint32_t n_attn = static_cast<uint32_t>(attn_kv_.size());
    append_bytes(out, &n_attn, sizeof(n_attn));
    append_bytes(out, &used_pages, sizeof(used_pages));
    for (uint32_t ai = 0; ai < n_attn; ++ai) {
        const AttnKvCache& kv = attn_kv_[ai];
        const size_t ng = kv.head_dim / 32u;
        const size_t tok_bytes = (kv.kv_mode == NEXUS_KV_Q4_G32) ? (kv.head_dim / 2u) : kv.head_dim;
        for (uint32_t kh = 0; kh < kv.n_kv_heads; ++kh) {
            const size_t hp_base = static_cast<size_t>(kh) * kv.max_pages;
            const size_t slot_base = hp_base * kv.page_size;
            if (kv.kv_mode == NEXUS_KV_BF16) {
                append_bytes(out, kv.k_bf16.data() + slot_base * kv.head_dim, static_cast<size_t>(used_pages) * kv.page_size * kv.head_dim * 2u);
                append_bytes(out, kv.v_bf16.data() + slot_base * kv.head_dim, static_cast<size_t>(used_pages) * kv.page_size * kv.head_dim * 2u);
            } else {
                append_bytes(out, kv.k_q.data() + slot_base * tok_bytes, static_cast<size_t>(used_pages) * kv.page_size * tok_bytes);
                append_bytes(out, kv.v_q.data() + slot_base * tok_bytes, static_cast<size_t>(used_pages) * kv.page_size * tok_bytes);
                append_bytes(out, kv.k_sc.data() + slot_base * ng, static_cast<size_t>(used_pages) * kv.page_size * ng * 2u);
                append_bytes(out, kv.v_sc.data() + slot_base * ng, static_cast<size_t>(used_pages) * kv.page_size * ng * 2u);
            }
        }
        append_bytes(out, &kv.cur_len, sizeof(kv.cur_len));
        append_bytes(out, kv.k_cur_f32.data(), kv.k_cur_f32.size() * 4u);
        append_bytes(out, kv.v_cur_f32.data(), kv.v_cur_f32.size() * 4u);
    }
}

bool NexusEngine::deserialize_state(const uint8_t* data, size_t size, uint32_t expected_tokens) {
    const uint8_t* cur = data;
    const uint8_t* end = data + size;
    uint32_t tc = 0, n_recr = 0;
    if (!read_bytes(cur, end, &tc, 4) || tc != expected_tokens) return false;
    if (!read_bytes(cur, end, &n_recr, 4)) return false;
    for (uint32_t r = 0; r < n_recr; ++r) {
        uint32_t il = 0, cs_sz = 0, ss_sz = 0;
        if (!read_bytes(cur, end, &il, 4) || il >= n_layer_ || !layers_[il].is_recurrent) return false;
        if (!read_bytes(cur, end, &cs_sz, 4) || cs_sz != conv_states_[il].size() * 4u) return false;
        if (!read_bytes(cur, end, conv_states_[il].data(), cs_sz)) return false;
        if (!read_bytes(cur, end, &ss_sz, 4) || ss_sz != ssm_states_[il].size() * 4u) return false;
        if (!read_bytes(cur, end, ssm_states_[il].data(), ss_sz)) return false;
    }
    uint32_t n_attn = 0, used_pages = 0;
    if (!read_bytes(cur, end, &n_attn, 4) || n_attn != attn_kv_.size()) return false;
    if (!read_bytes(cur, end, &used_pages, 4)) return false;
    for (uint32_t ai = 0; ai < n_attn; ++ai) {
        AttnKvCache& kv = attn_kv_[ai];
        if (used_pages > kv.max_pages) return false;
        const size_t ng = kv.head_dim / 32u;
        const size_t tok_bytes = (kv.kv_mode == NEXUS_KV_Q4_G32) ? (kv.head_dim / 2u) : kv.head_dim;
        for (uint32_t kh = 0; kh < kv.n_kv_heads; ++kh) {
            const size_t hp_base = static_cast<size_t>(kh) * kv.max_pages;
            const size_t slot_base = hp_base * kv.page_size;
            if (kv.kv_mode == NEXUS_KV_BF16) {
                if (!read_bytes(cur, end, kv.k_bf16.data() + slot_base * kv.head_dim, static_cast<size_t>(used_pages) * kv.page_size * kv.head_dim * 2u)) return false;
                if (!read_bytes(cur, end, kv.v_bf16.data() + slot_base * kv.head_dim, static_cast<size_t>(used_pages) * kv.page_size * kv.head_dim * 2u)) return false;
            } else {
                if (!read_bytes(cur, end, kv.k_q.data() + slot_base * tok_bytes, static_cast<size_t>(used_pages) * kv.page_size * tok_bytes)) return false;
                if (!read_bytes(cur, end, kv.v_q.data() + slot_base * tok_bytes, static_cast<size_t>(used_pages) * kv.page_size * tok_bytes)) return false;
                if (!read_bytes(cur, end, kv.k_sc.data() + slot_base * ng, static_cast<size_t>(used_pages) * kv.page_size * ng * 2u)) return false;
                if (!read_bytes(cur, end, kv.v_sc.data() + slot_base * ng, static_cast<size_t>(used_pages) * kv.page_size * ng * 2u)) return false;
            }
        }
        std::fill(kv.r_pages.begin(), kv.r_pages.end(), 0.0f);
        if (!read_bytes(cur, end, &kv.cur_len, 4)) return false;
        if (!read_bytes(cur, end, kv.k_cur_f32.data(), kv.k_cur_f32.size() * 4u)) return false;
        if (!read_bytes(cur, end, kv.v_cur_f32.data(), kv.v_cur_f32.size() * 4u)) return false;
    }
    cur_pos_ = tc;
    return true;
}

const NexusEngine::PrefixSnapshot* NexusEngine::find_exact_sys_snapshot(const std::vector<int32_t>& tokens) const noexcept {
    for (const auto& s : sys_snapshots_) {
        if (s.tokens == tokens && !s.state_blob.empty()) return &s;
    }
    return nullptr;
}

void NexusEngine::save_sys_snapshot(const std::vector<int32_t>& tokens) {
    if (tokens.empty()) return;
    for (auto& s : sys_snapshots_) {
        if (s.tokens == tokens && !s.state_blob.empty()) {
            s.lru_stamp = ++lru_clock_;
            return;
        }
    }
    const size_t max_slots = (get_total_ram_mb() >= 4000ULL) ? 2u : 1u;
    PrefixSnapshot snap;
    snap.tokens = tokens;
    serialize_state(snap.state_blob);
    snap.lru_stamp = ++lru_clock_;
    if (snap.state_blob.size() > 128ULL * 1024ULL * 1024ULL) return;
    if (sys_snapshots_.size() >= max_slots) {
        auto victim = std::min_element(sys_snapshots_.begin(), sys_snapshots_.end(),
                                       [](const auto& a, const auto& b) { return a.lru_stamp < b.lru_stamp; });
        *victim = std::move(snap);
    } else {
        sys_snapshots_.push_back(std::move(snap));
    }
}

void NexusEngine::save_turn_snapshot(const std::vector<int32_t>& tokens) {
    if (tokens.empty()) return;
    turn_snapshot_.tokens = tokens;
    serialize_state(turn_snapshot_.state_blob);
    turn_snapshot_.lru_stamp = ++lru_clock_;
    if (turn_snapshot_.state_blob.size() > 128ULL * 1024ULL * 1024ULL) {
        turn_snapshot_.clear();
    }
}

void NexusEngine::start_vault_writer() {
    std::lock_guard<std::mutex> lk(vault_mutex_);
    if (vault_thread_.joinable()) return;
    vault_stop_ = false;
    vault_thread_ = std::thread([this]() {
        while (true) {
            VaultSaveJob job;
            std::string dir;
            uint64_t max_b = 0;
            uint64_t mhash = 0;
            int32_t nctx = 0, kvb = 8;
            {
                std::unique_lock<std::mutex> ulk(vault_mutex_);
                vault_cv_.wait(ulk, [&]() { return vault_stop_ || vault_has_job_; });
                if (vault_stop_ && !vault_has_job_) break;
                job = std::move(vault_job_);
                vault_has_job_ = false;
            }
            {
                std::lock_guard<std::mutex> ilk(info_mutex_);
                dir = vault_dir_;
            }
            if (dir.empty() || !vault_enabled_.load(std::memory_order_relaxed)) continue;
            max_b = max_vault_bytes_.load(std::memory_order_relaxed);
            mhash = model_hash_;
            nctx = stat_n_ctx_.load(std::memory_order_relaxed);
            kvb = stat_kv_bits_.load(std::memory_order_relaxed);
            if (max_b < 1024ULL * 1024ULL || job.state_blob.size() > max_b) continue;
            if (!ensure_dir_exists(dir)) continue;

            NxkvV3Header hdr{};
            std::memcpy(hdr.magic, "NXKV", 4);
            hdr.version = kNxkvVersion;
            hdr.model_hash = mhash;
            hdr.n_ctx = static_cast<uint32_t>(nctx);
            hdr.kv_bits = static_cast<uint32_t>(kvb);
            hdr.token_count = static_cast<uint32_t>(job.tokens.size());
            hdr.crc32 = crc32_ieee(job.state_blob.data(), job.state_blob.size());
            hdr.raw_bytes = static_cast<uint64_t>(job.state_blob.size());

            const std::string final_path = dir + "/kv_" + job.key + ".nxkv";
            const std::string tmp_path = final_path + ".tmp";
            std::FILE* fp = std::fopen(tmp_path.c_str(), "wb");
            if (!fp) continue;
            const bool ok = std::fwrite(&hdr, sizeof(hdr), 1, fp) == 1
                    && std::fwrite(job.tokens.data(), sizeof(int32_t), job.tokens.size(), fp) == job.tokens.size()
                    && std::fwrite(job.state_blob.data(), 1, job.state_blob.size(), fp) == job.state_blob.size()
                    && std::fflush(fp) == 0;
            const int crc_close = std::fclose(fp);
            if (ok && crc_close == 0) {
                std::remove(final_path.c_str());
                if (std::rename(tmp_path.c_str(), final_path.c_str()) == 0) {
                    vault_saves_.fetch_add(1u, std::memory_order_relaxed);
                    prune_vault_lru();
                } else {
                    std::remove(tmp_path.c_str());
                }
            } else {
                std::remove(tmp_path.c_str());
            }
        }
    });
}

void NexusEngine::stop_vault_writer(bool drain_pending) noexcept {
    std::thread joiner;
    {
        std::lock_guard<std::mutex> lk(vault_mutex_);
        vault_stop_ = true;
        if (!drain_pending) {
            vault_has_job_ = false;
        }
        vault_cv_.notify_all();
        if (vault_thread_.joinable()) joiner = std::move(vault_thread_);
    }
    if (joiner.joinable()) joiner.join();
}

std::string NexusEngine::head_index_cache_path(uint32_t rank) const {
    std::string dir;
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        dir = vault_dir_;
    }
    if (dir.empty()) return "";
    char buf[64];
    std::snprintf(buf, sizeof(buf), "/nxhd_%016llx_r%u_v2.bin",
                  static_cast<unsigned long long>(model_hash_), rank);
    return dir + buf;
}

void NexusEngine::stop_head_index_builder() noexcept {
    head_cancel_.store(true, std::memory_order_release);
    std::thread joiner;
    {
        std::lock_guard<std::mutex> lk(head_mutex_);
        if (head_build_thread_.joinable()) joiner = std::move(head_build_thread_);
    }
    if (joiner.joinable()) joiner.join();
    head_cancel_.store(false, std::memory_order_release);
}

bool NexusEngine::build_head_index_sync(uint32_t /*rank*/, bool /*save_to_vault*/) {
    // Disabled for D=2048 Q6_K LM head: isotropic residual norm yields 100% Cauchy-Schwarz survival.
    return false;
}

void NexusEngine::start_head_index_load_or_build() {
    // Disabled for D=2048 Q6_K LM head to avoid wasted build time, RAM, and disk space.
}

void NexusEngine::enqueue_vault_save(const std::string& key, const std::vector<int32_t>& tokens, const std::vector<uint8_t>& blob) {
    if (!vault_enabled_.load(std::memory_order_relaxed) || tokens.empty() || blob.empty()) return;
    std::string dir;
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        dir = vault_dir_;
    }
    if (dir.empty()) return;
    start_vault_writer();
    {
        std::lock_guard<std::mutex> lk(vault_mutex_);
        vault_job_.key = key;
        vault_job_.tokens = tokens;
        vault_job_.state_blob = blob;
        vault_has_job_ = true;
        vault_cv_.notify_one();
    }
}

uint32_t NexusEngine::try_restore_vault(const std::string& key, const std::vector<int32_t>& prompt_tokens) {
    if (!vault_enabled_.load(std::memory_order_relaxed)) return 0u;
    std::string dir;
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        dir = vault_dir_;
    }
    if (dir.empty()) return 0u;
    const std::string path = dir + "/kv_" + key + ".nxkv";
    std::FILE* fp = std::fopen(path.c_str(), "rb");
    if (!fp) return 0u;
    NxkvV3Header hdr{};
    if (std::fread(&hdr, sizeof(hdr), 1, fp) != 1) {
        std::fclose(fp);
        return 0u;
    }
    if (std::memcmp(hdr.magic, "NXKV", 4) != 0 || hdr.version != kNxkvVersion
            || hdr.model_hash != model_hash_ || hdr.raw_bytes == 0u || hdr.raw_bytes > 128ULL * 1024ULL * 1024ULL) {
        std::fclose(fp);
        std::remove(path.c_str());
        return 0u;
    }
    if (hdr.n_ctx != static_cast<uint32_t>(n_ctx_) || hdr.kv_bits != static_cast<uint32_t>(kv_bits_)
            || hdr.token_count == 0u || hdr.token_count >= prompt_tokens.size()) {
        std::fclose(fp);
        return 0u;
    }
    std::vector<int32_t> saved_toks(hdr.token_count);
    if (std::fread(saved_toks.data(), sizeof(int32_t), hdr.token_count, fp) != hdr.token_count
            || !std::equal(saved_toks.begin(), saved_toks.end(), prompt_tokens.begin())) {
        std::fclose(fp);
        return 0u;
    }
    std::vector<uint8_t> blob(static_cast<size_t>(hdr.raw_bytes));
    if (std::fread(blob.data(), 1, blob.size(), fp) != blob.size()) {
        std::fclose(fp);
        return 0u;
    }
    std::fclose(fp);
    if (crc32_ieee(blob.data(), blob.size()) != hdr.crc32) {
        std::remove(path.c_str());
        return 0u;
    }
    if (!deserialize_state(blob.data(), blob.size(), hdr.token_count)) return 0u;
    cached_tokens_ = std::move(saved_toks);
    vault_hits_.fetch_add(1u, std::memory_order_relaxed);
    return hdr.token_count;
}

void NexusEngine::prune_vault_lru() {
#if !defined(_WIN32)
    std::string dir;
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        dir = vault_dir_;
    }
    if (dir.empty()) return;
    DIR* dp = ::opendir(dir.c_str());
    if (!dp) return;
    struct Ent { std::string path; uint64_t sz; time_t mt; };
    std::vector<Ent> ents;
    uint64_t total = 0;
    struct dirent* d = nullptr;
    while ((d = ::readdir(dp)) != nullptr) {
        const std::string name(d->d_name);
        if (name == "." || name == "..") continue;
        const std::string full = dir + "/" + name;
        struct stat st{};
        if (::stat(full.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) continue;
        if (name.rfind("kv_", 0) == 0 && ends_with(name, ".nxkv")) {
            ents.push_back({full, static_cast<uint64_t>(st.st_size), st.st_mtime});
            total += static_cast<uint64_t>(st.st_size);
        }
    }
    ::closedir(dp);
    const uint64_t cap = max_vault_bytes_.load(std::memory_order_relaxed);
    if (total > cap) {
        std::sort(ents.begin(), ents.end(), [](const auto& a, const auto& b) { return a.mt < b.mt; });
        for (const auto& e : ents) {
            if (total <= cap) break;
            if (::unlink(e.path.c_str()) == 0) total = total > e.sz ? (total - e.sz) : 0;
        }
    }
    vault_bytes_on_disk_.store(total, std::memory_order_relaxed);
#endif
}

void NexusEngine::clear_vault_files() {
#if !defined(_WIN32)
    std::string dir;
    {
        std::lock_guard<std::mutex> lk(info_mutex_);
        dir = vault_dir_;
    }
    if (dir.empty()) return;
    DIR* dp = ::opendir(dir.c_str());
    if (!dp) return;
    struct dirent* d = nullptr;
    while ((d = ::readdir(dp)) != nullptr) {
        const std::string name(d->d_name);
        if (name.rfind("kv_", 0) == 0 || ends_with(name, ".tmp")) {
            ::unlink((dir + "/" + name).c_str());
        }
    }
    ::closedir(dp);
#endif
    vault_bytes_on_disk_.store(0u, std::memory_order_relaxed);
}

void NexusEngine::flush_kv_page_stats(AttnKvCache& kv, uint32_t /*ai*/, uint32_t page_idx, uint32_t valid_len) {
    if (valid_len == 0u || page_idx >= kv.max_pages) return;
    const uint32_t hd = kv.head_dim;
    const uint32_t ps = kv.page_size;
    const uint32_t ng = hd / 32u;
    for (uint32_t kh = 0; kh < kv.n_kv_heads; ++kh) {
        const float* k_src = kv.k_cur_f32.data() + static_cast<size_t>(kh) * ps * hd;
        const float* v_src = kv.v_cur_f32.data() + static_cast<size_t>(kh) * ps * hd;
        const size_t slot = (static_cast<size_t>(kh) * kv.max_pages + page_idx) * ps;
        float km_stk[256];
        std::vector<float> km_heap;
        float* km = km_stk;
        float rp_stk = 0.0f;
        if (kv.kv_mode != NEXUS_KV_Q8_G32 && hd > 256u) {
            km_heap.assign(hd, 0.0f);
            km = km_heap.data();
        }
        if (kv.kv_mode == NEXUS_KV_BF16) {
            nexus_kv_page_stats_f32(k_src, v_src, valid_len, hd, km, &rp_stk, nullptr, nullptr,
                                    kv.k_bf16.data() + slot * hd, kv.v_bf16.data() + slot * hd, nullptr);
        } else if (kv.kv_mode == NEXUS_KV_Q4_G32) {
            const size_t tb = hd / 2u;
            nexus_kv_quant_page_q4_f32(k_src, v_src, valid_len, hd, 0,
                                       kv.k_q.data() + slot * tb, kv.k_sc.data() + slot * ng,
                                       kv.v_q.data() + slot * tb, kv.v_sc.data() + slot * ng,
                                       km, &rp_stk, nullptr, nullptr);
        } else {
            // eps_mass is always 0.0f on inference path: skip bounding-sphere stats & vectorize Q8_G32!
            for (uint32_t t = 0; t < valid_len; ++t) {
                for (uint32_t g = 0; g < ng; ++g) {
                    const float* kp = k_src + t * hd + g * 32u;
                    const float* vp = v_src + t * hd + g * 32u;
                    int8_t* kq = reinterpret_cast<int8_t*>(kv.k_q.data() + (slot + t) * hd + g * 32u);
                    int8_t* vq = reinterpret_cast<int8_t*>(kv.v_q.data() + (slot + t) * hd + g * 32u);
#if defined(NXE_NEON)
                    auto quant32 = [&](const float* src, int8_t* dst, uint16_t& out_sc) noexcept {
                        float32x4_t v0 = vld1q_f32(src + 0),  v1 = vld1q_f32(src + 4);
                        float32x4_t v2 = vld1q_f32(src + 8),  v3 = vld1q_f32(src + 12);
                        float32x4_t v4 = vld1q_f32(src + 16), v5 = vld1q_f32(src + 20);
                        float32x4_t v6 = vld1q_f32(src + 24), v7 = vld1q_f32(src + 28);
                        float32x4_t m0 = vmaxq_f32(vmaxq_f32(vabsq_f32(v0), vabsq_f32(v1)), vmaxq_f32(vabsq_f32(v2), vabsq_f32(v3)));
                        float32x4_t m1 = vmaxq_f32(vmaxq_f32(vabsq_f32(v4), vabsq_f32(v5)), vmaxq_f32(vabsq_f32(v6), vabsq_f32(v7)));
                        const float d = vmaxvq_f32(vmaxq_f32(m0, m1)) / 127.0f;
                        const float id = d > 0.0f ? (1.0f / d) : 0.0f;
                        out_sc = nexus::ops::f32_to_fp16_scalar(d);
                        const int16x8_t lo_c = vdupq_n_s16(-127), hi_c = vdupq_n_s16(127);
                        int16x8_t q01 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                            vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v0, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v1, id))))));
                        int16x8_t q23 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                            vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v2, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v3, id))))));
                        int16x8_t q45 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                            vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v4, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v5, id))))));
                        int16x8_t q67 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                            vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v6, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v7, id))))));
                        vst1q_s8(dst + 0,  vcombine_s8(vqmovn_s16(q01), vqmovn_s16(q23)));
                        vst1q_s8(dst + 16, vcombine_s8(vqmovn_s16(q45), vqmovn_s16(q67)));
                    };
                    quant32(kp, kq, kv.k_sc[(slot + t) * ng + g]);
                    quant32(vp, vq, kv.v_sc[(slot + t) * ng + g]);
#else
                    float kam = 0.0f, vam = 0.0f;
                    for (uint32_t i = 0; i < 32u; ++i) {
                        kam = std::max(kam, std::fabs(kp[i]));
                        vam = std::max(vam, std::fabs(vp[i]));
                    }
                    const float kd = kam / 127.0f, vd = vam / 127.0f;
                    const float ikd = kd > 0.0f ? 1.0f / kd : 0.0f;
                    const float ivd = vd > 0.0f ? 1.0f / vd : 0.0f;
                    kv.k_sc[(slot + t) * ng + g] = nexus::ops::f32_to_fp16_scalar(kd);
                    kv.v_sc[(slot + t) * ng + g] = nexus::ops::f32_to_fp16_scalar(vd);
                    for (uint32_t i = 0; i < 32u; ++i) {
                        kq[i] = static_cast<int8_t>(std::clamp(static_cast<int>(std::lrintf(kp[i] * ikd)), -127, 127));
                        vq[i] = static_cast<int8_t>(std::clamp(static_cast<int>(std::lrintf(vp[i] * ivd)), -127, 127));
                    }
#endif
                }
            }
        }
    }
}

void NexusEngine::append_kv_token(AttnKvCache& kv, uint32_t ai, uint32_t pos, const float* k_all, const float* v_all) {
    const uint32_t page_idx = pos / kv.page_size;
    const uint32_t off = pos % kv.page_size;
    if (page_idx >= kv.max_pages) return;
    for (uint32_t kh = 0; kh < kv.n_kv_heads; ++kh) {
        std::memcpy(kv.k_cur_f32.data() + (static_cast<size_t>(kh) * kv.page_size + off) * kv.head_dim,
                    k_all + kh * kv.head_dim, kv.head_dim * sizeof(float));
        std::memcpy(kv.v_cur_f32.data() + (static_cast<size_t>(kh) * kv.page_size + off) * kv.head_dim,
                    v_all + kh * kv.head_dim, kv.head_dim * sizeof(float));
    }
    kv.cur_len = off + 1u;
    if (kv.cur_len == kv.page_size) {
        flush_kv_page_stats(kv, ai, page_idx, kv.page_size);
        kv.cur_len = 0u;
    }
}

void NexusEngine::apply_rope_vec(float* vec, uint32_t head_dim, int32_t p_t, int32_t p_h, int32_t p_w) const noexcept {
    const uint32_t n_dims = rope_dim_ > 0u ? std::min(rope_dim_, head_dim) : head_dim;
    const uint32_t half = n_dims / 2u;
    const bool have_tbl = (rope_inv_freq_.size() >= half);
    const float theta_scale = have_tbl ? 1.0f : std::pow(rope_freq_base_, -2.0f / static_cast<float>(n_dims));
    float theta = 1.0f;
    for (uint32_t sector = 0; sector < half; ++sector) {
        float pos = static_cast<float>(p_t);
        if (use_imrope_) {
            if (sector % 3u == 1u && static_cast<int32_t>(sector) < 3 * rope_sections_[1]) pos = static_cast<float>(p_h);
            else if (sector % 3u == 2u && static_cast<int32_t>(sector) < 3 * rope_sections_[2]) pos = static_cast<float>(p_w);
            else pos = static_cast<float>(p_t);
        }
        const float freq = have_tbl ? rope_inv_freq_[sector] : theta;
        const float ang = pos * freq;
        const float cs = std::cos(ang);
        const float sn = std::sin(ang);
        if (use_neox_rope_) {
            const float x0 = vec[sector];
            const float x1 = vec[sector + half];
            vec[sector] = x0 * cs - x1 * sn;
            vec[sector + half] = x0 * sn + x1 * cs;
        } else {
            const uint32_t i0 = sector * 2u;
            const float x0 = vec[i0];
            const float x1 = vec[i0 + 1u];
            vec[i0] = x0 * cs - x1 * sn;
            vec[i0 + 1u] = x0 * sn + x1 * cs;
        }
        theta *= theta_scale;
    }
}

bool NexusEngine::forward_tokens(
    const float* embd_in,
    uint32_t n_tokens,
    uint32_t pos_start,
    const int32_t* mrope_t,
    const int32_t* mrope_h,
    const int32_t* mrope_w,
    bool compute_logits,
    std::vector<float>& logits_out,
    std::vector<float>* out_last_hidden,
    std::vector<float>* out_all_logits
) {
    if (n_tokens == 0u || pos_start + n_tokens > static_cast<uint32_t>(n_ctx_)) return false;

    // Micro-batch prefill chunking (u_batch = 64) bounds peak scratch RAM and improves L2 locality.
    if (n_tokens > 64u && out_all_logits == nullptr) {
        constexpr uint32_t kMicroBatch = 64u;
        for (uint32_t off = 0u; off < n_tokens; off += kMicroBatch) {
            const uint32_t chunk = std::min<uint32_t>(kMicroBatch, n_tokens - off);
            const bool is_last = (off + chunk == n_tokens);
            const bool ok = forward_tokens(
                embd_in + static_cast<size_t>(off) * n_embd_,
                chunk,
                pos_start + off,
                mrope_t ? (mrope_t + off) : nullptr,
                mrope_h ? (mrope_h + off) : nullptr,
                mrope_w ? (mrope_w + off) : nullptr,
                is_last && compute_logits,
                logits_out,
                is_last ? out_last_hidden : nullptr,
                nullptr);
            if (!ok) return false;
        }
        return true;
    }

    auto& pool = nexus::io::nexus_global_spin_pool();
    if (n_tokens > 1u) {
        pool.set_active_threads(batch_threads_, false);
    } else {
        pool.set_active_threads(decode_threads_, pin_big_);
    }

    std::vector<float>& x = scratch_.x;
    x.assign(embd_in, embd_in + static_cast<size_t>(n_tokens) * n_embd_);
    std::vector<float>& xn = scratch_.xn;
    xn.resize(static_cast<size_t>(n_tokens) * n_embd_);
    std::vector<float>& proj = scratch_.proj;
    proj.resize(static_cast<size_t>(n_tokens) * n_embd_);
    std::vector<float>& ffn_h = scratch_.ffn_h;
    ffn_h.resize(static_cast<size_t>(n_tokens) * n_ff_);
    nexus::ops::ActQ8_0Buf& act_q8 = scratch_.act_q8;
    nexus::ops::ActQ8_KBuf& act_q8k = scratch_.act_q8k;

    // Reusable linear/full attention scratch buffers
    const uint32_t conv_ch = ssm_n_group_ * ssm_d_state_ * 2u + ssm_d_inner_;
    std::vector<float>& qkv_mix = scratch_.qkv_mix;
    std::vector<float>& z_gate = scratch_.z_gate;
    std::vector<float>& beta_buf = scratch_.beta_buf;
    std::vector<float>& alpha_buf = scratch_.alpha_buf;
    std::vector<float>& lin_out = scratch_.lin_out;
    std::vector<float>& q_full = scratch_.q_full;
    std::vector<float>& k_buf = scratch_.k_buf;
    std::vector<float>& v_buf = scratch_.v_buf;
    std::vector<float>& attn_res = scratch_.attn_res;
    std::vector<float>& gate_buf = scratch_.gate_buf;
    std::vector<float>& q_heads = scratch_.q_heads;
    std::vector<float>& q_one = scratch_.q_one;
    std::vector<float>& o_full = scratch_.o_full;
    std::vector<float>& tmp_work = scratch_.tmp_work;
    if (arch_ == Arch::QWEN35) {
        qkv_mix.resize(static_cast<size_t>(n_tokens) * conv_ch);
        z_gate.resize(static_cast<size_t>(n_tokens) * ssm_d_inner_);
        beta_buf.resize(static_cast<size_t>(n_tokens) * ssm_dt_rank_);
        alpha_buf.resize(static_cast<size_t>(n_tokens) * ssm_dt_rank_);
        lin_out.resize(static_cast<size_t>(n_tokens) * ssm_d_inner_);
    }
    const uint32_t q_dim = (arch_ == Arch::QWEN35) ? (n_head_ * head_dim_k_ * 2u) : (n_head_ * head_dim_k_);
    const uint32_t kv_dim = n_head_kv_ * head_dim_k_;
    q_full.resize(static_cast<size_t>(n_tokens) * q_dim);
    k_buf.resize(static_cast<size_t>(n_tokens) * kv_dim);
    v_buf.resize(static_cast<size_t>(n_tokens) * kv_dim);
    attn_res.resize(static_cast<size_t>(n_tokens) * n_head_ * head_dim_k_);
    gate_buf.resize(static_cast<size_t>(n_tokens) * n_head_ * head_dim_k_);

    const float attn_scale = 1.0f / std::sqrt(static_cast<float>(head_dim_k_));
#ifdef NEXUS_PROFILE_OPS
    auto pf_now = []() { return std::chrono::steady_clock::now(); };
    auto pf_ms = [](auto a, auto b) { return std::chrono::duration<double, std::milli>(b - a).count(); };
    double pf_quant = 0, pf_attn_proj = 0, pf_gdn = 0, pf_full_attn = 0, pf_attn_out = 0;
    double pf_ffn_gu = 0, pf_ffn_down = 0, pf_lm_head = 0, pf_other = 0;
    auto t_step_all0 = pf_now();
#endif

    for (uint32_t il = 0; il < n_layer_; ++il) {
        if (cancel_flag_.load(std::memory_order_relaxed)) return false;
        const LayerWeights& lw = layers_[il];

        // 1. Pre-attention RMSNorm -> quantize ONCE for all projections!
#ifdef NEXUS_PROFILE_OPS
        auto t_o0 = pf_now();
#endif
        for (uint32_t t = 0; t < n_tokens; ++t) {
            nexus::ops::rms_norm_f32(x.data() + static_cast<size_t>(t) * n_embd_,
                                     lw.attn_norm.data(), rms_eps_, n_embd_,
                                     xn.data() + static_cast<size_t>(t) * n_embd_);
        }
#ifdef NEXUS_PROFILE_OPS
        pf_other += pf_ms(t_o0, pf_now());
        auto t_q0 = pf_now();
#endif
        const bool need_q8 = lw.is_recurrent
                ? (nexus::ops::needs_q8_0(lw.wqkv.qtype) || nexus::ops::needs_q8_0(lw.wqkv_gate.qtype)
                   || nexus::ops::needs_q8_0(lw.ssm_beta.qtype) || nexus::ops::needs_q8_0(lw.ssm_alpha.qtype)
                   || nexus::ops::needs_q8_0(lw.wqkv_z.qtype) || nexus::ops::needs_q8_0(lw.ssm_ba_cat.qtype))
                : (nexus::ops::needs_q8_0(lw.wq.qtype) || nexus::ops::needs_q8_0(lw.wk.qtype) || nexus::ops::needs_q8_0(lw.wv.qtype));
        const bool need_qk = lw.is_recurrent
                ? (nexus::ops::needs_q8_k(lw.wqkv.qtype) || nexus::ops::needs_q8_k(lw.wqkv_gate.qtype)
                   || nexus::ops::needs_q8_k(lw.wqkv_z.qtype))
                : (nexus::ops::needs_q8_k(lw.wq.qtype) || nexus::ops::needs_q8_k(lw.wk.qtype) || nexus::ops::needs_q8_k(lw.wv.qtype));
        if (need_q8) nexus::ops::quantize_act_q8_0(xn.data(), n_tokens, n_embd_, act_q8);
        if (need_qk) nexus::ops::quantize_act_q8_k(xn.data(), n_tokens, n_embd_, act_q8k);
#ifdef NEXUS_PROFILE_OPS
        pf_quant += pf_ms(t_q0, pf_now());
        auto t_ap0 = pf_now();
#endif
        const auto* pq8 = need_q8 ? &act_q8 : nullptr;
        const auto* pqk = need_qk ? &act_q8k : nullptr;

        if (lw.is_recurrent) {
            if (lw.wqkv_z.valid()) {
                tmp_work.resize(static_cast<size_t>(n_tokens) * (conv_ch + ssm_d_inner_));
                nexus::ops::matmul_prequant(lw.wqkv_z.qtype, lw.wqkv_z.data, conv_ch + ssm_d_inner_, n_embd_,
                                            xn.data(), pq8, pqk, tmp_work.data(), n_tokens);
                for (uint32_t t = 0; t < n_tokens; ++t) {
                    const float* sr = tmp_work.data() + static_cast<size_t>(t) * (conv_ch + ssm_d_inner_);
                    std::memcpy(qkv_mix.data() + static_cast<size_t>(t) * conv_ch, sr, conv_ch * 4u);
                    std::memcpy(z_gate.data() + static_cast<size_t>(t) * ssm_d_inner_, sr + conv_ch, ssm_d_inner_ * 4u);
                }
            } else {
                nexus::ops::matmul_prequant(lw.wqkv.qtype, lw.wqkv.data, conv_ch, n_embd_, xn.data(), pq8, pqk, qkv_mix.data(), n_tokens);
                nexus::ops::matmul_prequant(lw.wqkv_gate.qtype, lw.wqkv_gate.data, ssm_d_inner_, n_embd_, xn.data(), pq8, pqk, z_gate.data(), n_tokens);
            }
            if (lw.ssm_ba_cat.valid()) {
                tmp_work.resize(static_cast<size_t>(n_tokens) * ssm_dt_rank_ * 2u);
                nexus::ops::matmul_prequant(lw.ssm_ba_cat.qtype, lw.ssm_ba_cat.data, ssm_dt_rank_ * 2u, n_embd_, xn.data(), pq8, pqk, tmp_work.data(), n_tokens);
                for (uint32_t t = 0; t < n_tokens; ++t) {
                    const float* sr = tmp_work.data() + static_cast<size_t>(t) * ssm_dt_rank_ * 2u;
                    std::memcpy(beta_buf.data() + static_cast<size_t>(t) * ssm_dt_rank_, sr, ssm_dt_rank_ * 4u);
                    std::memcpy(alpha_buf.data() + static_cast<size_t>(t) * ssm_dt_rank_, sr + ssm_dt_rank_, ssm_dt_rank_ * 4u);
                }
            } else {
                nexus::ops::matmul_prequant(lw.ssm_beta.qtype, lw.ssm_beta.data, ssm_dt_rank_, n_embd_, xn.data(), pq8, pqk, beta_buf.data(), n_tokens);
                nexus::ops::matmul_prequant(lw.ssm_alpha.qtype, lw.ssm_alpha.data, ssm_dt_rank_, n_embd_, xn.data(), pq8, pqk, alpha_buf.data(), n_tokens);
            }

            // Fused Single-Pass Conv1D + SiLU + L2Norm + In-Place L1D DeltaNet + Gated RMSNorm!
#ifdef NEXUS_PROFILE_OPS
            pf_attn_proj += pf_ms(t_ap0, pf_now());
            auto t_g0 = pf_now();
#endif
            nexus::ops::qwen35_gdn_step_tokens(
                n_tokens, ssm_n_group_, ssm_dt_rank_, ssm_d_state_, ssm_conv_k_, rms_eps_,
                qkv_mix.data(), z_gate.data(), beta_buf.data(), alpha_buf.data(),
                lw.ssm_conv1d.data(), lw.ssm_dt.data(), lw.ssm_a.data(), lw.ssm_norm.data(),
                conv_states_[il].data(), ssm_states_[il].data(), lin_out.data()
            );
#ifdef NEXUS_PROFILE_OPS
            pf_gdn += pf_ms(t_g0, pf_now());
            auto t_ao0 = pf_now();
#endif
            nexus::ops::matmul_prequant(lw.ssm_out.qtype, lw.ssm_out.data, n_embd_, ssm_d_inner_,
                                        lin_out.data(), nullptr, nullptr, proj.data(), n_tokens);
#ifdef NEXUS_PROFILE_OPS
            pf_attn_out += pf_ms(t_ao0, pf_now());
#endif
        } else {
            // Full Attention Layer with NEXUS Paged KV Pool + nexus_kv_paged_attn_multihead_f32
            const uint32_t ai = static_cast<uint32_t>(layer_to_attn_idx_[il]);
            AttnKvCache& kv = attn_kv_[ai];
            nexus::ops::matmul_prequant(lw.wq.qtype, lw.wq.data, q_dim, n_embd_, xn.data(), pq8, pqk, q_full.data(), n_tokens);
            nexus::ops::matmul_prequant(lw.wk.qtype, lw.wk.data, kv_dim, n_embd_, xn.data(), pq8, pqk, k_buf.data(), n_tokens);
            nexus::ops::matmul_prequant(lw.wv.qtype, lw.wv.data, kv_dim, n_embd_, xn.data(), pq8, pqk, v_buf.data(), n_tokens);
#ifdef NEXUS_PROFILE_OPS
            pf_attn_proj += pf_ms(t_ap0, pf_now());
            auto t_fa0 = pf_now();
#endif

            q_heads.resize(static_cast<size_t>(n_tokens) * n_head_ * head_dim_k_);
            for (uint32_t t = 0; t < n_tokens; ++t) {
                const int32_t pt = mrope_t ? mrope_t[t] : static_cast<int32_t>(pos_start + t);
                const int32_t ph = mrope_h ? mrope_h[t] : pt;
                const int32_t pw = mrope_w ? mrope_w[t] : pt;
                if (!lw.bq.empty()) nexus::ops::vec_add_f32(q_full.data() + static_cast<size_t>(t) * q_dim, lw.bq.data(), q_dim);
                if (!lw.bk.empty()) nexus::ops::vec_add_f32(k_buf.data() + static_cast<size_t>(t) * kv_dim, lw.bk.data(), kv_dim);
                if (!lw.bv.empty()) nexus::ops::vec_add_f32(v_buf.data() + static_cast<size_t>(t) * kv_dim, lw.bv.data(), kv_dim);

                for (uint32_t h = 0; h < n_head_; ++h) {
                    float* qd = q_heads.data() + (static_cast<size_t>(t) * n_head_ + h) * head_dim_k_;
                    if (arch_ == Arch::QWEN35) {
                        const float* qs = q_full.data() + static_cast<size_t>(t) * q_dim + h * head_dim_k_ * 2u;
                        const float* gs = qs + head_dim_k_;
                        std::memcpy(gate_buf.data() + (static_cast<size_t>(t) * n_head_ + h) * head_dim_k_, gs, head_dim_k_ * 4u);
                        if (!lw.q_norm.empty()) nexus::ops::rms_norm_f32(qs, lw.q_norm.data(), rms_eps_, head_dim_k_, qd);
                        else std::memcpy(qd, qs, head_dim_k_ * 4u);
                    } else {
                        const float* qs = q_full.data() + static_cast<size_t>(t) * q_dim + h * head_dim_k_;
                        if (!lw.q_norm.empty()) nexus::ops::rms_norm_f32(qs, lw.q_norm.data(), rms_eps_, head_dim_k_, qd);
                        else std::memcpy(qd, qs, head_dim_k_ * 4u);
                    }
                    apply_rope_vec(qd, head_dim_k_, pt, ph, pw);
                }
                for (uint32_t kh = 0; kh < n_head_kv_; ++kh) {
                    float* kd = k_buf.data() + (static_cast<size_t>(t) * n_head_kv_ + kh) * head_dim_k_;
                    if (!lw.k_norm.empty()) nexus::ops::rms_norm_f32(kd, lw.k_norm.data(), rms_eps_, head_dim_k_, kd);
                    apply_rope_vec(kd, head_dim_k_, pt, ph, pw);
                }
            }

            // Causal attention: flush all n_tokens into Paged KV Pool first, then parallelize across (head, token_tile)
            // in a single parallel_for per layer (eliminates n_tokens barriers during prefill!).
            const uint32_t gqa_ratio = n_head_ / n_head_kv_;
            const uint32_t ng = head_dim_k_ / 32u;
            const size_t tok_bytes = (kv.kv_mode == NEXUS_KV_Q4_G32) ? (head_dim_k_ / 2u) : head_dim_k_;
            for (uint32_t t = 0; t < n_tokens; ++t) {
                append_kv_token(kv, ai, pos_start + t,
                                k_buf.data() + static_cast<size_t>(t) * kv_dim,
                                v_buf.data() + static_cast<size_t>(t) * kv_dim);
            }
            const uint32_t end_pos_excl = pos_start + n_tokens;
            const uint32_t partial_page_idx = end_pos_excl / kPageSize;
            const uint32_t partial_page_len = end_pos_excl % kPageSize;
            const uint32_t tok_tile = (n_tokens >= 8u) ? 8u : std::max<uint32_t>(1u, n_tokens);
            const uint32_t n_tok_tiles = (n_tokens + tok_tile - 1u) / tok_tile;
            const uint32_t total_work = n_head_ * n_tok_tiles;

            const bool single_full_page_fast = (n_tokens == 1u)
                    && ((pos_start + 1u) / kPageSize > 0u)
                    && ((pos_start + 1u) % kPageSize == 0u);
            if (single_full_page_fast) {
                const uint32_t full_pages = (pos_start + 1u) / kPageSize;
                o_full.assign(static_cast<size_t>(n_head_) * head_dim_k_, 0.0f);
                const void* kp = (kv.kv_mode == NEXUS_KV_BF16) ? static_cast<const void*>(kv.k_bf16.data()) : static_cast<const void*>(kv.k_q.data());
                const void* vp = (kv.kv_mode == NEXUS_KV_BF16) ? static_cast<const void*>(kv.v_bf16.data()) : static_cast<const void*>(kv.v_q.data());
                const uint16_t* ks = (kv.kv_mode == NEXUS_KV_BF16) ? nullptr : kv.k_sc.data();
                const uint16_t* vs = (kv.kv_mode == NEXUS_KV_BF16) ? nullptr : kv.v_sc.data();
                nexus_kv_paged_attn_multihead_f32(
                    q_heads.data(), kp, ks, vp, vs, kv.kv_mode, 0,
                    nullptr, nullptr, nullptr, nullptr, nullptr,
                    nullptr, n_head_, n_head_kv_, 1u, full_pages, kv.max_pages, kPageSize, head_dim_k_,
                    attn_scale, 0.0f, o_full.data(), nullptr);
                if (arch_ == Arch::QWEN35) {
                    nexus::ops::vec_sigmoid_mul_f32(o_full.data(), gate_buf.data(), n_head_ * head_dim_k_);
                }
                std::memcpy(attn_res.data(), o_full.data(), n_head_ * head_dim_k_ * 4u);
            } else {
                std::fill(attn_res.begin(), attn_res.begin() + static_cast<size_t>(n_tokens) * n_head_ * head_dim_k_, 0.0f);
                pool.parallel_for_dynamic(total_work, 1u, [&](int32_t, uint32_t w0, uint32_t w1) {
                    float tk_stk[256], tv_stk[256];
                    int8_t qi8_stk[256];
                    float qsc_stk[8];
                    std::vector<float> tk_heap, tv_heap, qsc_heap;
                    std::vector<int8_t> qi8_heap;
                    float* tmp_k = tk_stk;
                    float* tmp_v = tv_stk;
                    int8_t* q_i8 = qi8_stk;
                    float* q_sc = qsc_stk;
                    if (head_dim_k_ > 256u) {
                        tk_heap.resize(head_dim_k_); tv_heap.resize(head_dim_k_);
                        qi8_heap.resize(head_dim_k_); qsc_heap.resize(ng);
                        tmp_k = tk_heap.data(); tmp_v = tv_heap.data();
                        q_i8 = qi8_heap.data(); q_sc = qsc_heap.data();
                    }
                    for (uint32_t wi = w0; wi < w1; ++wi) {
                        const uint32_t h = wi / n_tok_tiles;
                        const uint32_t tt = wi % n_tok_tiles;
                        const uint32_t t_beg = tt * tok_tile;
                        const uint32_t t_end = std::min<uint32_t>(n_tokens, t_beg + tok_tile);
                        const uint32_t kh = h / gqa_ratio;
                        const size_t slot_base = static_cast<size_t>(kh) * kv.max_pages * kPageSize;

                        for (uint32_t t = t_beg; t < t_end; ++t) {
                            const uint32_t pos = pos_start + t;
                            const uint32_t q_page_idx = pos / kPageSize;
                            const float* q = q_heads.data() + (static_cast<size_t>(t) * n_head_ + h) * head_dim_k_;
                            float* od = attn_res.data() + (static_cast<size_t>(t) * n_head_ + h) * head_dim_k_;
                            float m = -1e30f;
                            float l = 0.0f;

                            const bool need_q8_page = (q_page_idx > 0u || (partial_page_len == 0u || q_page_idx < partial_page_idx));
                            if (need_q8_page && kv.kv_mode != NEXUS_KV_BF16) {
                                for (uint32_t g = 0; g < ng; ++g) {
                                    const float* qg = q + g * 32u;
#if defined(NXE_NEON)
                                    float32x4_t v0 = vld1q_f32(qg + 0),  v1 = vld1q_f32(qg + 4);
                                    float32x4_t v2 = vld1q_f32(qg + 8),  v3 = vld1q_f32(qg + 12);
                                    float32x4_t v4 = vld1q_f32(qg + 16), v5 = vld1q_f32(qg + 20);
                                    float32x4_t v6 = vld1q_f32(qg + 24), v7 = vld1q_f32(qg + 28);
                                    float32x4_t mx0 = vmaxq_f32(vmaxq_f32(vabsq_f32(v0), vabsq_f32(v1)), vmaxq_f32(vabsq_f32(v2), vabsq_f32(v3)));
                                    float32x4_t mx1 = vmaxq_f32(vmaxq_f32(vabsq_f32(v4), vabsq_f32(v5)), vmaxq_f32(vabsq_f32(v6), vabsq_f32(v7)));
                                    const float d = vmaxvq_f32(vmaxq_f32(mx0, mx1)) / 127.0f;
                                    const float id = d > 0.0f ? (1.0f / d) : 0.0f;
                                    q_sc[g] = d;
                                    const int16x8_t lo_c = vdupq_n_s16(-127), hi_c = vdupq_n_s16(127);
                                    int16x8_t q01 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v0, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v1, id))))));
                                    int16x8_t q23 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v2, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v3, id))))));
                                    int16x8_t q45 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v4, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v5, id))))));
                                    int16x8_t q67 = vminq_s16(hi_c, vmaxq_s16(lo_c, vcombine_s16(
                                        vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v6, id))), vqmovn_s32(vcvtnq_s32_f32(vmulq_n_f32(v7, id))))));
                                    vst1q_s8(q_i8 + g * 32u + 0,  vcombine_s8(vqmovn_s16(q01), vqmovn_s16(q23)));
                                    vst1q_s8(q_i8 + g * 32u + 16, vcombine_s8(vqmovn_s16(q45), vqmovn_s16(q67)));
#else
                                    float am = 0.0f;
                                    for (uint32_t i = 0; i < 32u; ++i) am = std::max(am, std::fabs(qg[i]));
                                    const float d = am / 127.0f;
                                    const float id = d > 0.0f ? (1.0f / d) : 0.0f;
                                    q_sc[g] = d;
                                    for (uint32_t i = 0; i < 32u; ++i) {
                                        q_i8[g * 32u + i] = static_cast<int8_t>(std::clamp(static_cast<int>(std::lrintf(qg[i] * id)), -127, 127));
                                    }
#endif
                                }
                            }

                            auto update_softmax = [&](float dot, const float* vf) noexcept {
                                dot *= attn_scale;
                                const float mn = std::max(m, dot);
                                const float corr = (l > 0.0f) ? std::exp(m - mn) : 0.0f;
                                const float wt = std::exp(dot - mn);
#if defined(NXE_NEON)
                                const float32x4_t vc = vdupq_n_f32(corr), vw = vdupq_n_f32(wt);
                                uint32_t d = 0;
                                for (; d + 4u <= head_dim_k_; d += 4u) {
                                    vst1q_f32(od + d, vfmaq_f32(vmulq_f32(vld1q_f32(od + d), vc), vw, vld1q_f32(vf + d)));
                                }
                                for (; d < head_dim_k_; ++d) od[d] = od[d] * corr + wt * vf[d];
#else
                                for (uint32_t d = 0; d < head_dim_k_; ++d) od[d] = od[d] * corr + wt * vf[d];
#endif
                                l = l * corr + wt;
                                m = mn;
                            };

                            auto attend_quant_slot = [&](size_t sidx) noexcept {
                                if (kv.kv_mode == NEXUS_KV_BF16) {
                                    const uint16_t* kbp = kv.k_bf16.data() + sidx * head_dim_k_;
                                    const uint16_t* vbp = kv.v_bf16.data() + sidx * head_dim_k_;
                                    float dot = 0.0f;
#if defined(NXE_NEON)
                                    float32x4_t dacc = vdupq_n_f32(0.0f);
                                    uint32_t d = 0;
                                    for (; d + 4u <= head_dim_k_; d += 4u) {
                                        float32x4_t kf = vreinterpretq_f32_u32(vshlq_n_u32(vmovl_u16(vld1_u16(kbp + d)), 16));
                                        float32x4_t vf = vreinterpretq_f32_u32(vshlq_n_u32(vmovl_u16(vld1_u16(vbp + d)), 16));
                                        dacc = vfmaq_f32(dacc, vld1q_f32(q + d), kf);
                                        vst1q_f32(tmp_v + d, vf);
                                    }
                                    dot = vaddvq_f32(dacc);
                                    for (; d < head_dim_k_; ++d) {
                                        uint32_t ku = static_cast<uint32_t>(kbp[d]) << 16;
                                        uint32_t vu = static_cast<uint32_t>(vbp[d]) << 16;
                                        float kf; std::memcpy(&kf, &ku, 4);
                                        dot += q[d] * kf;
                                        std::memcpy(&tmp_v[d], &vu, 4);
                                    }
#else
                                    for (uint32_t d = 0; d < head_dim_k_; ++d) {
                                        uint32_t ku = static_cast<uint32_t>(kbp[d]) << 16;
                                        uint32_t vu = static_cast<uint32_t>(vbp[d]) << 16;
                                        std::memcpy(&tmp_k[d], &ku, 4);
                                        std::memcpy(&tmp_v[d], &vu, 4);
                                        dot += q[d] * tmp_k[d];
                                    }
#endif
                                    update_softmax(dot, tmp_v);
                                } else if (kv.kv_mode == NEXUS_KV_Q4_G32) {
                                    const uint8_t* kqp = kv.k_q.data() + sidx * tok_bytes;
                                    const uint8_t* vqp = kv.v_q.data() + sidx * tok_bytes;
                                    float dot = 0.0f;
#if defined(NXE_NEON) && defined(__ARM_FEATURE_DOTPROD)
                                    const uint8x16_t m0f = vdupq_n_u8(0x0F);
                                    const int8x16_t off8 = vdupq_n_s8(8);
                                    const int32x4_t zero = vdupq_n_s32(0);
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        const uint8x16_t kr = vld1q_u8(kqp + g * 16u);
                                        const int8x16_t k0 = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(kr, m0f)), off8);
                                        const int8x16_t k1 = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(kr, 4)), off8);
                                        int32x4_t da = vdotq_s32(vdotq_s32(zero, k0, vld1q_s8(q_i8 + g * 32u)),
                                                                 k1, vld1q_s8(q_i8 + g * 32u + 16u));
                                        dot += static_cast<float>(vaddvq_s32(da)) * (q_sc[g] * nexus::ops::fp16_to_f32_scalar(kv.k_sc[sidx * ng + g]));
                                    }
#else
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        const float kd = q_sc[g] * nexus::ops::fp16_to_f32_scalar(kv.k_sc[sidx * ng + g]);
                                        int32_t isum = 0;
                                        for (uint32_t i = 0; i < 16u; ++i) {
                                            isum += (static_cast<int>(kqp[g * 16u + i] & 0xF) - 8) * q_i8[g * 32u + i];
                                            isum += (static_cast<int>(kqp[g * 16u + i] >> 4) - 8) * q_i8[g * 32u + i + 16u];
                                        }
                                        dot += static_cast<float>(isum) * kd;
                                    }
#endif
                                    dot *= attn_scale;
                                    const float mn = std::max(m, dot);
                                    const float corr = (l > 0.0f) ? std::exp(m - mn) : 0.0f;
                                    const float wt = std::exp(dot - mn);
#if defined(NXE_NEON)
#if !defined(__ARM_FEATURE_DOTPROD)
                                    const uint8x16_t m0f = vdupq_n_u8(0x0F);
                                    const int8x16_t off8 = vdupq_n_s8(8);
#endif
                                    const float32x4_t vc = vdupq_n_f32(corr);
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        const float wv = wt * nexus::ops::fp16_to_f32_scalar(kv.v_sc[sidx * ng + g]);
                                        const float32x4_t vwv = vdupq_n_f32(wv);
                                        const uint8x16_t vr = vld1q_u8(vqp + g * 16u);
                                        const int8x16_t v0 = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(vr, m0f)), off8);
                                        const int8x16_t v1 = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(vr, 4)), off8);
                                        const int16x8_t v0l = vmovl_s8(vget_low_s8(v0)), v0h = vmovl_s8(vget_high_s8(v0));
                                        const int16x8_t v1l = vmovl_s8(vget_low_s8(v1)), v1h = vmovl_s8(vget_high_s8(v1));
                                        float* op = od + g * 32u;
                                        vst1q_f32(op + 0,  vfmaq_f32(vmulq_f32(vld1q_f32(op + 0),  vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v0l)))));
                                        vst1q_f32(op + 4,  vfmaq_f32(vmulq_f32(vld1q_f32(op + 4),  vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v0l)))));
                                        vst1q_f32(op + 8,  vfmaq_f32(vmulq_f32(vld1q_f32(op + 8),  vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v0h)))));
                                        vst1q_f32(op + 12, vfmaq_f32(vmulq_f32(vld1q_f32(op + 12), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v0h)))));
                                        vst1q_f32(op + 16, vfmaq_f32(vmulq_f32(vld1q_f32(op + 16), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v1l)))));
                                        vst1q_f32(op + 20, vfmaq_f32(vmulq_f32(vld1q_f32(op + 20), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v1l)))));
                                        vst1q_f32(op + 24, vfmaq_f32(vmulq_f32(vld1q_f32(op + 24), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v1h)))));
                                        vst1q_f32(op + 28, vfmaq_f32(vmulq_f32(vld1q_f32(op + 28), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v1h)))));
                                    }
#else
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        const float wv = wt * nexus::ops::fp16_to_f32_scalar(kv.v_sc[sidx * ng + g]);
                                        for (uint32_t i = 0; i < 16u; ++i) {
                                            od[g * 32u + i]       = od[g * 32u + i]       * corr + wv * (static_cast<int>(vqp[g * 16u + i] & 0xF) - 8);
                                            od[g * 32u + i + 16u] = od[g * 32u + i + 16u] * corr + wv * (static_cast<int>(vqp[g * 16u + i] >> 4) - 8);
                                        }
                                    }
#endif
                                    l = l * corr + wt;
                                    m = mn;
                                } else {
                                    const int8_t* kqp = reinterpret_cast<const int8_t*>(kv.k_q.data() + sidx * head_dim_k_);
                                    const int8_t* vqp = reinterpret_cast<const int8_t*>(kv.v_q.data() + sidx * head_dim_k_);
                                    float dot = 0.0f;
#if defined(NXE_NEON) && defined(__ARM_FEATURE_DOTPROD)
                                    const int32x4_t zero = vdupq_n_s32(0);
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        int32x4_t da = vdotq_s32(vdotq_s32(zero, vld1q_s8(kqp + g * 32u), vld1q_s8(q_i8 + g * 32u)),
                                                                 vld1q_s8(kqp + g * 32u + 16u), vld1q_s8(q_i8 + g * 32u + 16u));
                                        dot += static_cast<float>(vaddvq_s32(da)) * (q_sc[g] * nexus::ops::fp16_to_f32_scalar(kv.k_sc[sidx * ng + g]));
                                    }
#else
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        int32_t isum = 0;
                                        for (uint32_t i = 0; i < 32u; ++i) isum += static_cast<int32_t>(kqp[g * 32u + i]) * q_i8[g * 32u + i];
                                        dot += static_cast<float>(isum) * (q_sc[g] * nexus::ops::fp16_to_f32_scalar(kv.k_sc[sidx * ng + g]));
                                    }
#endif
                                    dot *= attn_scale;
                                    const float mn = std::max(m, dot);
                                    const float corr = (l > 0.0f) ? std::exp(m - mn) : 0.0f;
                                    const float wt = std::exp(dot - mn);
#if defined(NXE_NEON)
                                    const float32x4_t vc = vdupq_n_f32(corr);
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        const float wv = wt * nexus::ops::fp16_to_f32_scalar(kv.v_sc[sidx * ng + g]);
                                        const float32x4_t vwv = vdupq_n_f32(wv);
                                        const int8x16_t v0 = vld1q_s8(vqp + g * 32u);
                                        const int8x16_t v1 = vld1q_s8(vqp + g * 32u + 16u);
                                        const int16x8_t v0l = vmovl_s8(vget_low_s8(v0)), v0h = vmovl_s8(vget_high_s8(v0));
                                        const int16x8_t v1l = vmovl_s8(vget_low_s8(v1)), v1h = vmovl_s8(vget_high_s8(v1));
                                        float* op = od + g * 32u;
                                        vst1q_f32(op + 0,  vfmaq_f32(vmulq_f32(vld1q_f32(op + 0),  vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v0l)))));
                                        vst1q_f32(op + 4,  vfmaq_f32(vmulq_f32(vld1q_f32(op + 4),  vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v0l)))));
                                        vst1q_f32(op + 8,  vfmaq_f32(vmulq_f32(vld1q_f32(op + 8),  vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v0h)))));
                                        vst1q_f32(op + 12, vfmaq_f32(vmulq_f32(vld1q_f32(op + 12), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v0h)))));
                                        vst1q_f32(op + 16, vfmaq_f32(vmulq_f32(vld1q_f32(op + 16), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v1l)))));
                                        vst1q_f32(op + 20, vfmaq_f32(vmulq_f32(vld1q_f32(op + 20), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v1l)))));
                                        vst1q_f32(op + 24, vfmaq_f32(vmulq_f32(vld1q_f32(op + 24), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_low_s16(v1h)))));
                                        vst1q_f32(op + 28, vfmaq_f32(vmulq_f32(vld1q_f32(op + 28), vc), vwv, vcvtq_f32_s32(vmovl_s16(vget_high_s16(v1h)))));
                                    }
#else
                                    for (uint32_t g = 0; g < ng; ++g) {
                                        const float wv = wt * nexus::ops::fp16_to_f32_scalar(kv.v_sc[sidx * ng + g]);
                                        for (uint32_t i = 0; i < 32u; ++i) {
                                            od[g * 32u + i] = od[g * 32u + i] * corr + wv * static_cast<float>(vqp[g * 32u + i]);
                                        }
                                    }
#endif
                                    l = l * corr + wt;
                                    m = mn;
                                }
                            };

                            // Causal walk over all key positions [0 .. pos]
                            const uint32_t num_full_closed = (partial_page_len > 0u) ? partial_page_idx : (end_pos_excl / kPageSize);
                            for (uint32_t p = 0; p < num_full_closed; ++p) {
                                const uint32_t p_start = p * kPageSize;
                                if (p_start > pos) break;
                                const uint32_t p_lim = std::min<uint32_t>(kPageSize, (pos + 1u) - p_start);
                                for (uint32_t pt_i = 0; pt_i < p_lim; ++pt_i) {
                                    attend_quant_slot(slot_base + static_cast<size_t>(p) * kPageSize + pt_i);
                                }
                            }
                            if (partial_page_len > 0u && pos >= partial_page_idx * kPageSize) {
                                const uint32_t p_lim = std::min<uint32_t>(partial_page_len, (pos + 1u) - partial_page_idx * kPageSize);
                                for (uint32_t ti = 0; ti < p_lim; ++ti) {
                                    const float* kf = kv.k_cur_f32.data() + (static_cast<size_t>(kh) * kPageSize + ti) * head_dim_k_;
                                    const float* vf = kv.v_cur_f32.data() + (static_cast<size_t>(kh) * kPageSize + ti) * head_dim_k_;
                                    float dot = 0.0f;
#if defined(NXE_NEON)
                                    float32x4_t d0 = vdupq_n_f32(0.0f), d1 = vdupq_n_f32(0.0f);
                                    uint32_t d = 0;
                                    for (; d + 8u <= head_dim_k_; d += 8u) {
                                        d0 = vfmaq_f32(d0, vld1q_f32(q + d), vld1q_f32(kf + d));
                                        d1 = vfmaq_f32(d1, vld1q_f32(q + d + 4u), vld1q_f32(kf + d + 4u));
                                    }
                                    dot = vaddvq_f32(vaddq_f32(d0, d1));
                                    for (; d < head_dim_k_; ++d) dot += q[d] * kf[d];
#else
                                    for (uint32_t d = 0; d < head_dim_k_; ++d) dot += q[d] * kf[d];
#endif
                                    update_softmax(dot, vf);
                                }
                            }
                            const float inv = (l > 0.0f) ? (1.0f / l) : 0.0f;
#if defined(NXE_NEON)
                            const float32x4_t vi = vdupq_n_f32(inv);
                            uint32_t d = 0;
                            for (; d + 4u <= head_dim_k_; d += 4u) vst1q_f32(od + d, vmulq_f32(vld1q_f32(od + d), vi));
                            for (; d < head_dim_k_; ++d) od[d] *= inv;
#else
                            for (uint32_t d = 0; d < head_dim_k_; ++d) od[d] *= inv;
#endif
                            if (arch_ == Arch::QWEN35) {
                                nexus::ops::vec_sigmoid_mul_f32(
                                    od,
                                    gate_buf.data() + (static_cast<size_t>(t) * n_head_ + h) * head_dim_k_,
                                    head_dim_k_);
                            }
                        }
                    }
                });
            }
#ifdef NEXUS_PROFILE_OPS
            pf_full_attn += pf_ms(t_fa0, pf_now());
            auto t_ao1 = pf_now();
#endif
            nexus::ops::matmul_prequant(lw.wo.qtype, lw.wo.data, n_embd_, n_head_ * head_dim_k_,
                                        attn_res.data(), nullptr, nullptr, proj.data(), n_tokens);
#ifdef NEXUS_PROFILE_OPS
            pf_attn_out += pf_ms(t_ao1, pf_now());
#endif
        }
#ifdef NEXUS_PROFILE_OPS
        auto t_o1 = pf_now();
#endif
        nexus::ops::vec_add_f32(x.data(), proj.data(), n_tokens * n_embd_);

        // 2. Post-attention RMSNorm + Fused Gate+Up+SwiGLU + Down
        for (uint32_t t = 0; t < n_tokens; ++t) {
            nexus::ops::rms_norm_f32(x.data() + static_cast<size_t>(t) * n_embd_,
                                     lw.post_norm.data(), rms_eps_, n_embd_,
                                     xn.data() + static_cast<size_t>(t) * n_embd_);
        }
#ifdef NEXUS_PROFILE_OPS
        pf_other += pf_ms(t_o1, pf_now());
        auto t_q1 = pf_now();
#endif
        const bool f_q8 = nexus::ops::needs_q8_0(lw.ffn_gate.qtype) || nexus::ops::needs_q8_0(lw.ffn_up.qtype);
        const bool f_qk = nexus::ops::needs_q8_k(lw.ffn_gate.qtype) || nexus::ops::needs_q8_k(lw.ffn_up.qtype);
        if (f_q8) nexus::ops::quantize_act_q8_0(xn.data(), n_tokens, n_embd_, act_q8);
        if (f_qk) nexus::ops::quantize_act_q8_k(xn.data(), n_tokens, n_embd_, act_q8k);
#ifdef NEXUS_PROFILE_OPS
        pf_quant += pf_ms(t_q1, pf_now());
        auto t_gu0 = pf_now();
#endif
        nexus::ops::fused_gate_up_swiglu(
            lw.ffn_gate.qtype, lw.ffn_gate.data,
            lw.ffn_up.qtype, lw.ffn_up.data,
            n_ff_, n_embd_, xn.data(), f_q8 ? &act_q8 : nullptr, f_qk ? &act_q8k : nullptr,
            ffn_h.data(), n_tokens);
#ifdef NEXUS_PROFILE_OPS
        pf_ffn_gu += pf_ms(t_gu0, pf_now());
        auto t_dn0 = pf_now();
#endif
        nexus::ops::matmul_prequant(lw.ffn_down.qtype, lw.ffn_down.data, n_embd_, n_ff_,
                                    ffn_h.data(), nullptr, nullptr, proj.data(), n_tokens);
#ifdef NEXUS_PROFILE_OPS
        pf_ffn_down += pf_ms(t_dn0, pf_now());
        auto t_o2 = pf_now();
#endif
        nexus::ops::vec_add_f32(x.data(), proj.data(), n_tokens * n_embd_);
#ifdef NEXUS_PROFILE_OPS
        pf_other += pf_ms(t_o2, pf_now());
#endif
    }

    cur_pos_ = pos_start + n_tokens;

    if (compute_logits || out_last_hidden != nullptr || out_all_logits != nullptr) {
        if (cancel_flag_.load(std::memory_order_relaxed)) return false;
        std::vector<float>& last_h = scratch_.last_h;
        last_h.resize(n_embd_);
        nexus::ops::rms_norm_f32(x.data() + static_cast<size_t>(n_tokens - 1u) * n_embd_,
                                 output_norm_.data(), rms_eps_, n_embd_, last_h.data());
        if (out_last_hidden != nullptr) {
            *out_last_hidden = last_h;
        }
        if (out_all_logits != nullptr) {
            const bool boost_lm = (vocab_size_ >= 65536u && !big_cores_.empty() && batch_threads_ > decode_threads_);
            if (boost_lm) pool.set_active_threads(batch_threads_, false);
            else pool.set_active_threads(decode_threads_, pin_big_);
            std::vector<float> all_xn(static_cast<size_t>(n_tokens) * n_embd_);
            for (uint32_t t = 0; t < n_tokens; ++t) {
                nexus::ops::rms_norm_f32(x.data() + static_cast<size_t>(t) * n_embd_,
                                         output_norm_.data(), rms_eps_, n_embd_,
                                         all_xn.data() + static_cast<size_t>(t) * n_embd_);
            }
            out_all_logits->resize(static_cast<size_t>(n_tokens) * vocab_size_);
            nexus::ops::matmul_prequant(output_w_.qtype, output_w_.data, vocab_size_, n_embd_,
                                        all_xn.data(), nullptr, nullptr, out_all_logits->data(), n_tokens, true);
            if (compute_logits) {
                logits_out.assign(out_all_logits->data() + static_cast<size_t>(n_tokens - 1u) * vocab_size_,
                                  out_all_logits->data() + static_cast<size_t>(n_tokens) * vocab_size_);
            }
            if (boost_lm) pool.set_active_threads(decode_threads_, pin_big_);
        } else if (compute_logits) {
#ifdef NEXUS_PROFILE_OPS
            auto t_lm0 = pf_now();
#endif
            const bool boost_lm = (vocab_size_ >= 65536u && !big_cores_.empty() && batch_threads_ > decode_threads_);
            if (boost_lm) {
                pool.set_active_threads(batch_threads_, false);
            } else {
                pool.set_active_threads(decode_threads_, pin_big_);
            }
            logits_out.resize(vocab_size_);
            nexus::ops::matmul_prequant(output_w_.qtype, output_w_.data, vocab_size_, n_embd_,
                                        last_h.data(), nullptr, nullptr, logits_out.data(), 1u, true);
            if (boost_lm) {
                pool.set_active_threads(decode_threads_, pin_big_);
            }
#ifdef NEXUS_PROFILE_OPS
            pf_lm_head += pf_ms(t_lm0, pf_now());
#endif
        }
    }
#ifdef NEXUS_PROFILE_OPS
    std::fprintf(stderr,
        "[PROF M=%u thr=%d/%d] total=%.1f quant=%.1f attn_proj=%.1f gdn=%.1f full_attn=%.1f attn_out=%.1f ffn_gu=%.1f ffn_down=%.1f lm_head=%.1f other=%.1f\n",
        n_tokens, decode_threads_, batch_threads_, pf_ms(t_step_all0, pf_now()),
        pf_quant, pf_attn_proj, pf_gdn, pf_full_attn, pf_attn_out, pf_ffn_gu, pf_ffn_down, pf_lm_head, pf_other);
#endif
    return true;
}

namespace {

struct DryPenaltyMap {
    std::unordered_map<int32_t, float> penalties; // token_id -> positive subtraction
    std::unordered_map<int32_t, uint8_t> seen_rep;
    std::vector<int32_t> unique_penalized_ids;
    float repeat_penalty = 1.0f;
    float presence_penalty = 0.0f;

    float apply_to_logit(int32_t tid, float lv) const noexcept {
        if (seen_rep.find(tid) != seen_rep.end()) {
            if (repeat_penalty > 1.001f) {
                lv = lv > 0.0f ? (lv / repeat_penalty) : (lv * repeat_penalty);
            }
            if (presence_penalty > 0.001f) {
                lv -= presence_penalty;
            }
        }
        if (auto it = penalties.find(tid); it != penalties.end()) {
            lv -= it->second;
        }
        return lv;
    }
};

inline bool is_dry_breaker_piece(const std::string& p) noexcept {
    if (p.empty()) return false;
    for (unsigned char c : p) {
        if (c == '\n' || c == ':' || c == '"' || c == '*' || c == '.' || c == '!' || c == '?') return true;
    }
    // UTF-8 em-dash (E2 80 94)
    if (p.find("\xE2\x80\x94") != std::string::npos) return true;
    return false;
}

inline bool is_whitespace_or_punct_piece(const std::string& p) noexcept {
    if (p.empty()) return true;
    for (unsigned char c : p) {
        if (c > 0x7Fu) return false; // non-ASCII UTF-8 letters (Cyrillic, etc.) are content tokens
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) return false;
    }
    return true;
}

DryPenaltyMap build_assistant_penalties(
    const std::vector<int32_t>& assistant_tokens,
    uint32_t vocab_size,
    const SamplingParams& params,
    const nexus::tok::NexusTokenizer& tok
) {
    DryPenaltyMap pm;
    pm.repeat_penalty = params.repeat_penalty;
    pm.presence_penalty = params.presence_penalty;
    if (assistant_tokens.empty()) return pm;

    const size_t n_asst = assistant_tokens.size();
    // Scope presence/repeat penalty to current generation window (last 96 tokens)
    // and exempt whitespace/punctuation tokens so formatting never degrades.
    const size_t rep_win = std::min<size_t>(n_asst, 96u);
    if (params.repeat_penalty > 1.001f || params.presence_penalty > 0.001f) {
        pm.seen_rep.reserve(rep_win);
        for (size_t i = n_asst - rep_win; i < n_asst; ++i) {
            const int32_t t = assistant_tokens[i];
            if (t < 0 || static_cast<uint32_t>(t) >= vocab_size) continue;
            if (is_whitespace_or_punct_piece(tok.decode_piece(t, true))) continue;
            if (pm.seen_rep.emplace(t, 1u).second) {
                pm.unique_penalized_ids.push_back(t);
            }
        }
    }

    // Real DRY (Don't Repeat Yourself) suffix-match exponential penalty over last dry_last_n assistant tokens.
    if (params.dry_multiplier > 0.001f && params.dry_allowed_len >= 1) {
        const size_t dry_win = std::min<size_t>(n_asst, static_cast<size_t>(std::clamp<int32_t>(params.dry_last_n, 32, 1024)));
        const size_t start = n_asst - dry_win;
        const int32_t last_tok = assistant_tokens.back();
        const int32_t allowed = std::max<int32_t>(2, params.dry_allowed_len);
        const float base = std::max<float>(1.05f, params.dry_base);
        // Walk prior occurrences of last_tok inside [start, n_asst - 1) and extend backwards.
        for (size_t pos = start; pos + 1u < n_asst; ++pos) {
            if (assistant_tokens[pos] != last_tok) continue;
            const int32_t next_tok = assistant_tokens[pos + 1u];
            if (next_tok < 0 || static_cast<uint32_t>(next_tok) >= vocab_size) continue;
            if (is_dry_breaker_piece(tok.decode_piece(next_tok, true))) continue;
            int32_t match_len = 1;
            while (match_len < 32
                    && pos >= static_cast<size_t>(match_len)
                    && (n_asst - 1u) >= static_cast<size_t>(match_len)
                    && assistant_tokens[pos - match_len] == assistant_tokens[n_asst - 1u - match_len]) {
                const int32_t mt = assistant_tokens[n_asst - 1u - match_len];
                if (is_dry_breaker_piece(tok.decode_piece(mt, true))) break;
                ++match_len;
            }
            if (match_len >= allowed) {
                const float pen = std::min<float>(24.0f, params.dry_multiplier * std::pow(base, static_cast<float>(match_len - allowed)));
                auto it = pm.penalties.find(next_tok);
                if (it == pm.penalties.end()) {
                    pm.penalties.emplace(next_tok, pen);
                    if (pm.seen_rep.find(next_tok) == pm.seen_rep.end()) {
                        pm.unique_penalized_ids.push_back(next_tok);
                    }
                } else if (pen > it->second) {
                    it->second = pen;
                }
            }
        }
    }
    return pm;
}

int32_t sample_from_sorted_candidates(
    std::pair<float, int32_t>* cand,
    int32_t filled,
    const SamplingParams& params,
    uint32_t& rng_state
) noexcept {
    if (filled <= 0) return 0;
    std::sort(cand, cand + filled, [](const auto& a, const auto& b) { return a.first > b.first; });
    if (params.temperature <= 0.01f || filled == 1) {
        return cand[0].second;
    }

    // Correct sampler ordering:
    // 1. Penalties + DRY already applied to raw logits; Top-K already selected.
    // 2. Apply min_p relative to max logit: exp(logit - max_logit) >= min_p BEFORE top_k/top_p truncation.
    const float mx = cand[0].first;
    const float min_p_clamped = std::clamp(params.min_p, 0.0f, 0.5f);
    int32_t n_surv = 1;
    for (int32_t i = 1; i < filled; ++i) {
        if (std::exp(cand[i].first - mx) < min_p_clamped) break;
        ++n_surv;
    }

    // 3. Apply temperature scaling on surviving candidates, then top_p nucleus filter.
    const float inv_t = 1.0f / std::max(0.05f, params.temperature);
    float probs[200];
    double sum = 0.0;
    for (int32_t i = 0; i < n_surv; ++i) {
        const float p = std::exp((cand[i].first - mx) * inv_t);
        probs[i] = p;
        sum += p;
    }
    double kept_sum = 0.0;
    double cum = 0.0;
    int32_t keep_n = 0;
    for (int32_t i = 0; i < n_surv; ++i) {
        const float np = static_cast<float>(probs[i] / std::max(1e-12, sum));
        if (i > 0 && cum >= params.top_p) break;
        probs[i] = np;
        kept_sum += np;
        cum += np;
        ++keep_n;
    }

    uint32_t s = rng_state ? rng_state : 0x9E3779B9u;
    s ^= s << 13; s ^= s >> 17; s ^= s << 5;
    rng_state = s ? s : 0x9E3779B9u;
    const double r = (static_cast<double>(s) / 4294967296.0) * kept_sum;
    double acc = 0.0;
    for (int32_t i = 0; i < keep_n; ++i) {
        acc += probs[i];
        if (acc >= r) return cand[i].second;
    }
    return cand[keep_n > 0 ? keep_n - 1 : 0].second;
}

}  // namespace

int32_t NexusEngine::sample_token(
    float* logits,
    const std::vector<int32_t>& assistant_tokens,
    const SamplingParams& params
) {
    // 1. Apply assistant-scoped repeat, presence & real DRY penalties over last 512 tokens.
    const DryPenaltyMap pm = build_assistant_penalties(assistant_tokens, vocab_size_, params, tok_);
    for (int32_t t : pm.unique_penalized_ids) {
        if (t >= 0 && static_cast<uint32_t>(t) < vocab_size_) {
            logits[static_cast<uint32_t>(t)] = pm.apply_to_logit(t, logits[static_cast<uint32_t>(t)]);
        }
    }

    // Greedy fast path (0 alloc!)
    if (params.temperature <= 0.01f) {
        int32_t best_id = 0;
        float best_val = logits[0];
        for (uint32_t i = 1; i < vocab_size_; ++i) {
            if (logits[i] > best_val) { best_val = logits[i]; best_id = static_cast<int32_t>(i); }
        }
        return best_id;
    }

    // 2. Exact min_p filter (exp(logit - max_logit) >= min_p) BEFORE top_k / top_p truncation!
    float max_logit = logits[0];
    for (uint32_t i = 1; i < vocab_size_; ++i) {
        if (logits[i] > max_logit) max_logit = logits[i];
    }
    const float min_p_clamped = std::clamp(params.min_p, 0.0f, 0.5f);
    const float log_min_p = (min_p_clamped > 0.0f) ? std::log(min_p_clamped) : -1e38f;
    const float min_logit_thresh = max_logit + log_min_p;

    const int32_t k = std::clamp<int32_t>(params.top_k > 0 ? params.top_k : 20, 1, static_cast<int32_t>(std::min<uint32_t>(vocab_size_, 200u)));
    std::pair<float, int32_t> cand[200];
    int32_t filled = 0;
    int32_t min_idx = 0;
    float min_val = -1e38f;
    for (uint32_t i = 0; i < vocab_size_; ++i) {
        const float v = logits[i];
        if (min_p_clamped > 0.0f && v < min_logit_thresh) continue;
        if (filled < k) {
            cand[filled] = {v, static_cast<int32_t>(i)};
            if (filled == 0 || v < min_val) { min_val = v; min_idx = filled; }
            ++filled;
        } else if (v > min_val) {
            cand[min_idx] = {v, static_cast<int32_t>(i)};
            min_val = cand[0].first;
            min_idx = 0;
            for (int32_t j = 1; j < k; ++j) {
                if (cand[j].first < min_val) { min_val = cand[j].first; min_idx = j; }
            }
        }
    }
    if (filled == 0) {
        int32_t best_id = 0;
        float best_val = logits[0];
        for (uint32_t i = 1; i < vocab_size_; ++i) {
            if (logits[i] > best_val) { best_val = logits[i]; best_id = static_cast<int32_t>(i); }
        }
        return best_id;
    }
    return sample_from_sorted_candidates(cand, filled, params, rng_state_);
}

int32_t NexusEngine::sample_from_head_topk(
    const float* last_h,
    const std::vector<int32_t>& assistant_tokens,
    const SamplingParams& params,
    bool& out_used_head
) {
    out_used_head = false;
    if (!head_ready_.load(std::memory_order_acquire)
            || head_disabled_high_surv_.load(std::memory_order_relaxed)
            || output_w_.qtype != nexus::ops::QT_Q6_K
            || vocab_size_ < 16384u) {
        return -1;
    }
    std::shared_ptr<nexus::ops::Q6KHeadIndex> idx;
    {
        std::lock_guard<std::mutex> hlk(head_mutex_);
        idx = q6k_head_;
    }
    if (!idx) return -1;

    const DryPenaltyMap pm = build_assistant_penalties(assistant_tokens, vocab_size_, params, tok_);
    auto pen_cb = [](void* ctx, int32_t tid, float raw_lv) -> float {
        return static_cast<const DryPenaltyMap*>(ctx)->apply_to_logit(tid, raw_lv);
    };
    const uint32_t req_k = static_cast<uint32_t>(std::clamp<int32_t>(params.top_k > 0 ? params.top_k : 20, 1, 200));
    const uint32_t eval_k = std::max<uint32_t>(req_k, 48u);
    std::vector<nexus::ops::HeadTopKCandidate> topk;
    nexus::ops::HeadTopKStats hst{};
    if (!nexus::ops::eval_q6k_head_certified_topk(
            *idx, output_w_.data, last_h, eval_k,
            pm.unique_penalized_ids.data(), static_cast<uint32_t>(pm.unique_penalized_ids.size()),
            pen_cb, const_cast<DryPenaltyMap*>(&pm), topk, &hst)) {
        return -1;
    }
    last_head_eval_.store(hst.evaluated_rows, std::memory_order_relaxed);
    last_head_total_.store(hst.total_rows, std::memory_order_relaxed);
    if (hst.total_rows > 0u && hst.evaluated_rows * 100u > hst.total_rows * 45u) {
        head_disabled_high_surv_.store(true, std::memory_order_relaxed);
    }
    std::pair<float, int32_t> cand[200];
    const int32_t filled = static_cast<int32_t>(std::min<size_t>(req_k, std::min<size_t>(topk.size(), 200u)));
    for (int32_t i = 0; i < filled; ++i) {
        cand[i] = {topk[static_cast<size_t>(i)].logit, topk[static_cast<size_t>(i)].id};
    }
    out_used_head = true;
    return sample_from_sorted_candidates(cand, filled, params, rng_state_);
}

int32_t NexusEngine::warm_up_prompt(const std::string& system_prompt) {
    nexus::io::SpinPoolActiveGuard spin_guard;
    std::lock_guard<std::mutex> lk(exec_mutex_);
    if (!loaded_.load(std::memory_order_relaxed) || system_prompt.empty()) return 0;
    cancel_flag_.store(false, std::memory_order_relaxed);
    // Use exact encode_chat_prompt_safe helper so warmed KV/SSM prefix matches generate() byte-for-byte!
    const std::string sp_tmp = tok_.format_chat_prompt(system_prompt, {}, "__NEXUS_A__", false);
    const size_t end_pos = sp_tmp.find(tok_.turn_end_marker());
    if (end_pos == std::string::npos) return 0;
    const std::string pure_sys = sp_tmp.substr(0, end_pos + tok_.turn_end_marker().size());
    std::vector<int32_t> sys_toks;
    if (tok_.add_bos() && tok_.bos_id() >= 0) sys_toks.push_back(tok_.bos_id());
    if (tok_.is_llama3_chat()) {
        contains_stop_tag_or_append(sys_toks, tok_.encode("<|begin_of_text|>", false, true));
        contains_stop_tag_or_append(sys_toks, tok_.encode("<|start_header_id|>system<|end_header_id|>\n\n", false, true));
        contains_stop_tag_or_append(sys_toks, tok_.encode(system_prompt, false, true));
        contains_stop_tag_or_append(sys_toks, tok_.encode("<|eot_id|>", false, true));
    } else {
        contains_stop_tag_or_append(sys_toks, tok_.encode("<|im_start|>system\n", false, true));
        contains_stop_tag_or_append(sys_toks, tok_.encode(system_prompt, false, true));
        contains_stop_tag_or_append(sys_toks, tok_.encode("<|im_end|>\n", false, true));
    }
    if (sys_toks.empty() || static_cast<int32_t>(sys_toks.size()) >= n_ctx_ / 2) return 0;
    if (find_exact_sys_snapshot(sys_toks) != nullptr) return static_cast<int32_t>(sys_toks.size());

    // Zero-compute instant L2 disk vault restore check before running a neural forward pass!
    if (vault_enabled_.load(std::memory_order_relaxed)) {
        const uint32_t r = try_restore_vault("sys_" + fnv1a_hex(pure_sys), sys_toks);
        if (r == sys_toks.size()) {
            save_sys_snapshot(sys_toks);
            return static_cast<int32_t>(r);
        }
    }

    reset_runtime_state();
    std::vector<float> embd(static_cast<size_t>(sys_toks.size()) * n_embd_);
    for (size_t i = 0; i < sys_toks.size(); ++i) {
        nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(sys_toks[i]), n_embd_,
                                    embd.data() + i * n_embd_);
    }
    std::vector<float> dummy_logits;
    if (!forward_tokens(embd.data(), static_cast<uint32_t>(sys_toks.size()), 0u, nullptr, nullptr, nullptr, false, dummy_logits)) {
        reset_runtime_state();
        return -1;
    }
    cached_tokens_ = sys_toks;
    save_sys_snapshot(sys_toks);
    if (vault_enabled_.load(std::memory_order_relaxed)) {
        const auto* snap = find_exact_sys_snapshot(sys_toks);
        if (snap) enqueue_vault_save("sys_" + fnv1a_hex(pure_sys), sys_toks, snap->state_blob);
    }
    return static_cast<int32_t>(sys_toks.size());
}

int32_t NexusEngine::generate(
    const std::string& system_prompt,
    const std::vector<std::pair<std::string, std::string>>& history,
    const std::string& user_prompt,
    const std::vector<std::string>& image_paths,
    const SamplingParams& params,
    const std::function<bool(const std::string&)>& on_chunk,
    std::string* out_timings,
    std::string* err
) {
    NiceBoostGuard nice_guard;
    nexus::io::SpinPoolActiveGuard spin_guard;
    std::lock_guard<std::mutex> lk(exec_mutex_);
    if (!loaded_.load(std::memory_order_relaxed)) {
        if (err) *err = "Model not loaded";
        set_error("Model not loaded");
        return -1;
    }
    cancel_flag_.store(false, std::memory_order_relaxed);
    // Non-deterministic PRNG seeding per turn so repeated prompts never lock to the exact same sequence!
    {
        const uint64_t ns = static_cast<uint64_t>(std::chrono::steady_clock::now().time_since_epoch().count());
        const uint64_t seq = rng_seq_.fetch_add(1u, std::memory_order_relaxed);
        uint64_t mix = ns ^ (seq * 0x9E3779B97F4A7C15ULL);
        mix ^= mix >> 33; mix *= 0xFF51AFD7ED558CCDULL; mix ^= mix >> 33;
        const uint32_t seed32 = static_cast<uint32_t>(mix ^ (mix >> 32));
        rng_state_ = seed32 ? seed32 : 0x9E3779B9u;
    }
    const auto t0 = std::chrono::steady_clock::now();
#if !defined(_WIN32)
    struct rusage ru0{};
    ::getrusage(RUSAGE_SELF, &ru0);
#endif

    // Collect ONLY current turn assistant tokens (history kept separate from presence penalty scope).
    std::vector<int32_t> assistant_tokens;
    const bool use_head_v2 = false;
    std::vector<float> last_hidden;

    const bool requested_vision = !image_paths.empty() && vision_.loaded();
    const std::string session_key = "s_" + fnv1a_hex(params.session_id.empty() ? "default" : params.session_id);

    // Encode vision images if present so active_vision reflects actual multimodal tokens.
    std::vector<nexus::vision::VisionEncodedImage> vis_imgs;
    if (requested_vision) {
        for (const auto& ip : image_paths) {
            nexus::vision::VisionEncodedImage img;
            if (vision_.encode_image_file(ip, img, err)) {
                vis_imgs.push_back(std::move(img));
            }
        }
    }
    const bool active_vision = !vis_imgs.empty();

    // Format & safely tokenize prompt (drop oldest whole conversation turns on context overflow!).
    std::vector<std::pair<std::string, std::string>> active_history = history;
    std::vector<int32_t> prompt_toks = encode_chat_prompt_safe(
            tok_, system_prompt, active_history, user_prompt, params.enable_thinking, false, true);
    const int32_t max_prompt_budget = std::max<int32_t>(128, n_ctx_ - std::min<int32_t>(params.max_tokens, n_ctx_ / 2) - 16);
    while (!active_history.empty() && static_cast<int32_t>(prompt_toks.size()) > max_prompt_budget) {
        active_history.erase(active_history.begin());
        prompt_toks = encode_chat_prompt_safe(
                tok_, system_prompt, active_history, user_prompt, params.enable_thinking, false, true);
    }
    if (!active_vision && !params.enable_thinking && !active_history.empty() && !cached_tokens_.empty() && !tok_.is_llama3_chat()) {
        std::vector<int32_t> alt_toks = encode_chat_prompt_safe(
                tok_, system_prompt, active_history, user_prompt, params.enable_thinking, true, true);
        auto clen = [&](const std::vector<int32_t>& v) {
            size_t m = std::min(v.size(), cached_tokens_.size()), c = 0;
            while (c < m && v[c] == cached_tokens_[c]) ++c;
            return c;
        };
        if (clen(alt_toks) > clen(prompt_toks)) {
            prompt_toks.swap(alt_toks);
        }
    }

    // Build exact embeddings + M-RoPE positions for text + vision tokens.
    uint32_t reused = 0u;
    uint32_t initial_reused = 0u;
    int32_t next_mpos = 0;
    std::vector<float> logits;

    if (vis_imgs.empty()) {
        // Compute exact system prefix boundary using encode_chat_prompt_safe tokens!
        std::string pure_sys;
        std::vector<int32_t> sys_toks;
        if (!system_prompt.empty()) {
            const std::string sp_tmp = tok_.format_chat_prompt(system_prompt, {}, "__NEXUS_A__", false);
            const size_t ep = sp_tmp.find(tok_.turn_end_marker());
            if (ep != std::string::npos) {
                pure_sys = sp_tmp.substr(0, ep + tok_.turn_end_marker().size());
                if (tok_.add_bos() && tok_.bos_id() >= 0) sys_toks.push_back(tok_.bos_id());
                if (tok_.is_llama3_chat()) {
                    contains_stop_tag_or_append(sys_toks, tok_.encode("<|begin_of_text|>", false, true));
                    contains_stop_tag_or_append(sys_toks, tok_.encode("<|start_header_id|>system<|end_header_id|>\n\n", false, true));
                    contains_stop_tag_or_append(sys_toks, tok_.encode(system_prompt, false, true));
                    contains_stop_tag_or_append(sys_toks, tok_.encode("<|eot_id|>", false, true));
                } else {
                    contains_stop_tag_or_append(sys_toks, tok_.encode("<|im_start|>system\n", false, true));
                    contains_stop_tag_or_append(sys_toks, tok_.encode(system_prompt, false, true));
                    contains_stop_tag_or_append(sys_toks, tok_.encode("<|im_end|>\n", false, true));
                }
            }
        }
        // Final safety clamp only if system + current single user prompt still exceeds budget.
        if (static_cast<int32_t>(prompt_toks.size()) > max_prompt_budget) {
            const int32_t keep_sys = std::min<int32_t>(static_cast<int32_t>(sys_toks.size()), max_prompt_budget / 3);
            const int32_t tail = max_prompt_budget - keep_sys;
            std::vector<int32_t> trimmed;
            trimmed.reserve(static_cast<size_t>(max_prompt_budget));
            if (keep_sys > 0) {
                trimmed.insert(trimmed.end(), prompt_toks.begin(), prompt_toks.begin() + keep_sys);
            }
            trimmed.insert(trimmed.end(), prompt_toks.end() - tail, prompt_toks.end());
            prompt_toks.swap(trimmed);
        }

        // Fast Path 1: pure live append onto cached_tokens_ (0 ms!)
        bool ready = false;
        size_t common = 0;
        const size_t min_live = std::min(cached_tokens_.size(), prompt_toks.size());
        while (common < min_live && cached_tokens_[common] == prompt_toks[common]) ++common;
        if (common == prompt_toks.size() && common > 0) --common;
        if (!cached_tokens_.empty() && common == cached_tokens_.size() && common < prompt_toks.size()) {
            reused = static_cast<uint32_t>(common);
            ready = true;
        }
        // Fast Path 2: L1 RAM turn snapshot
        if (!ready && turn_snapshot_.matches_strict_prefix(prompt_toks)) {
            if (deserialize_state(turn_snapshot_.state_blob.data(), turn_snapshot_.state_blob.size(),
                                  static_cast<uint32_t>(turn_snapshot_.tokens.size()))) {
                cached_tokens_ = turn_snapshot_.tokens;
                reused = static_cast<uint32_t>(cached_tokens_.size());
                ready = true;
            }
        }
        // Fast Path 3: L2 disk session vault (check both non-think and prepend-think history variants!)
        if (!ready && !history.empty() && vault_enabled_.load(std::memory_order_relaxed)) {
            uint32_t r = try_restore_vault(session_key, prompt_toks);
            if (r == 0u && !params.enable_thinking && !tok_.is_llama3_chat()) {
                std::vector<int32_t> alt_toks = encode_chat_prompt_safe(
                        tok_, system_prompt, history, user_prompt, params.enable_thinking, true, true);
                r = try_restore_vault(session_key, alt_toks);
                if (r > 0u) {
                    prompt_toks.swap(alt_toks);
                }
            }
            if (r > 0u) { reused = r; ready = true; }
        }
        // Fast Path 4: L1 RAM system snapshots (2-slot LRU)
        if (!ready) {
            const PrefixSnapshot* best = nullptr;
            for (const auto& s : sys_snapshots_) {
                if (s.matches_strict_prefix(prompt_toks) && (!best || s.tokens.size() > best->tokens.size())) best = &s;
            }
            if (best && deserialize_state(best->state_blob.data(), best->state_blob.size(),
                                          static_cast<uint32_t>(best->tokens.size()))) {
                cached_tokens_ = best->tokens;
                reused = static_cast<uint32_t>(cached_tokens_.size());
                ready = true;
            }
        }
        // Fast Path 5: L2 disk system vault
        if (!ready && !pure_sys.empty() && vault_enabled_.load(std::memory_order_relaxed)) {
            const uint32_t r = try_restore_vault("sys_" + fnv1a_hex(pure_sys), prompt_toks);
            if (r > 0u) {
                reused = r;
                ready = true;
                if (!sys_toks.empty() && r == sys_toks.size()) save_sys_snapshot(sys_toks);
            }
        }
        if (!ready) {
            reset_runtime_state();
            reused = 0u;
        }
        initial_reused = reused;

        // Checkpoint A: cache system prompt in L1 RAM if we evaluated past it cleanly
        if (!sys_toks.empty() && sys_toks.size() > reused && sys_toks.size() < prompt_toks.size()) {
            const uint32_t sys_len = static_cast<uint32_t>(sys_toks.size() - reused);
            std::vector<float> embd(static_cast<size_t>(sys_len) * n_embd_);
            for (uint32_t i = 0; i < sys_len; ++i) {
                nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data,
                                            static_cast<uint64_t>(prompt_toks[reused + i]), n_embd_,
                                            embd.data() + static_cast<size_t>(i) * n_embd_);
            }
            if (!forward_tokens(embd.data(), sys_len, reused, nullptr, nullptr, nullptr, false, logits)) {
                reset_runtime_state();
                return cancel_flag_.load(std::memory_order_relaxed) ? 1 : -6;
            }
            reused = static_cast<uint32_t>(sys_toks.size());
            save_sys_snapshot(sys_toks);
        }

        // Evaluate remaining user delta tokens -> logits
        const uint32_t rem = static_cast<uint32_t>(prompt_toks.size() - reused);
        std::vector<float> embd(static_cast<size_t>(rem) * n_embd_);
        for (uint32_t i = 0; i < rem; ++i) {
            nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data,
                                        static_cast<uint64_t>(prompt_toks[reused + i]), n_embd_,
                                        embd.data() + static_cast<size_t>(i) * n_embd_);
        }
        if (!forward_tokens(embd.data(), rem, reused, nullptr, nullptr, nullptr, !use_head_v2, logits, use_head_v2 ? &last_hidden : nullptr)) {
            reset_runtime_state();
            return cancel_flag_.load(std::memory_order_relaxed) ? 1 : -6;
        }
        cached_tokens_ = prompt_toks;
        next_mpos = static_cast<int32_t>(cur_pos_);
    } else {
        // Vision multimodal prefill: expand <|vision_start|> [image embeddings] <|vision_end|> before user text.
        reset_runtime_state();
        std::vector<float> embd_seq;
        std::vector<int32_t> mt, mh, mw;
        auto push_tok_embd = [&](int32_t tid, int32_t pos) {
            const size_t off = embd_seq.size();
            embd_seq.resize(off + n_embd_);
            nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(tid), n_embd_, embd_seq.data() + off);
            mt.push_back(pos); mh.push_back(pos); mw.push_back(pos);
        };
        const auto vs_tok = tok_.encode("<|vision_start|>", false, true);
        const auto ve_tok = tok_.encode("<|vision_end|>", false, true);
        int32_t cur_mpos = 0;
        // System + history + user header (special delimiters parsed), then image block, then safe user text + assistant header.
        const auto head_toks = encode_chat_prompt_safe(
                tok_, system_prompt, active_history, user_prompt, params.enable_thinking, false, false);
        std::vector<int32_t> tail_toks;
        encode_user_turn_safe(tok_, user_prompt, tail_toks);
        if (tok_.is_llama3_chat()) {
            contains_stop_tag_or_append(tail_toks, tok_.encode("<|eot_id|><|start_header_id|>assistant<|end_header_id|>\n\n", false, true));
        } else {
            contains_stop_tag_or_append(tail_toks, tok_.encode("<|im_end|>\n<|im_start|>assistant\n", false, true));
            const std::string probe = tok_.format_chat_prompt("", {}, "", params.enable_thinking, false);
            if (probe.find("</think>") != std::string::npos || probe.find("<think>") != std::string::npos) {
                contains_stop_tag_or_append(tail_toks, tok_.encode(params.enable_thinking ? "<think>\n" : "<think>\n\n</think>\n\n", false, true));
            }
        }
        for (int32_t t : head_toks) push_tok_embd(t, cur_mpos++);
        for (const auto& img : vis_imgs) {
            if (img.proj_dim != n_embd_) continue;
            for (int32_t t : vs_tok) push_tok_embd(t, cur_mpos++);
            const int32_t t_base = cur_mpos;
            for (uint32_t y = 0; y < img.grid_h; ++y) {
                for (uint32_t x = 0; x < img.grid_w; ++x) {
                    const size_t idx = static_cast<size_t>(y * img.grid_w + x) * n_embd_;
                    embd_seq.insert(embd_seq.end(), img.embeddings.begin() + static_cast<ptrdiff_t>(idx),
                                    img.embeddings.begin() + static_cast<ptrdiff_t>(idx + n_embd_));
                    mt.push_back(t_base);
                    mh.push_back(t_base + static_cast<int32_t>(y));
                    mw.push_back(t_base + static_cast<int32_t>(x));
                }
            }
            cur_mpos += static_cast<int32_t>(std::max(img.grid_h, img.grid_w));
            for (int32_t t : ve_tok) push_tok_embd(t, cur_mpos++);
        }
        for (int32_t t : tail_toks) push_tok_embd(t, cur_mpos++);
        const uint32_t total_v = static_cast<uint32_t>(mt.size());
        if (total_v >= static_cast<uint32_t>(n_ctx_ - 32)) {
            if (err) *err = "Vision prompt exceeds context window";
            return -5;
        }
        if (!forward_tokens(embd_seq.data(), total_v, 0u, mt.data(), mh.data(), mw.data(), !use_head_v2, logits, use_head_v2 ? &last_hidden : nullptr)) {
            reset_runtime_state();
            return cancel_flag_.load(std::memory_order_relaxed) ? 1 : -6;
        }
        next_mpos = cur_mpos;
    }

    const auto t_prefill_end = std::chrono::steady_clock::now();
    if (guard_enabled_.load(std::memory_order_relaxed) && guard_) {
        nexus_guard_reset(guard_, 0);
    }
    const bool use_sam_spec = sam_enabled_.load(std::memory_order_relaxed)
            && sam_ != nullptr
            && !active_vision
            && params.temperature <= 0.01f
            && !use_head_v2;
    if (use_sam_spec) {
        nexus_sam_reset(sam_, 0);
        if (!prompt_toks.empty()) {
            std::vector<int64_t> p64(prompt_toks.begin(), prompt_toks.end());
            nexus_sam_extend_batch(sam_, p64.data(), static_cast<uint32_t>(p64.size()));
        }
    }

    const int32_t budget = std::min<int32_t>(params.max_tokens, std::max<int32_t>(64, n_ctx_ - static_cast<int32_t>(cur_pos_) - 8));
    bool saw_think_close = !params.enable_thinking;
    bool emergency_think_active = false;
    int32_t emergency_close_at = 0;
    const int32_t think_soft = (params.think_soft_limit > 0) ? params.think_soft_limit : ((budget <= 420) ? 56 : 110);
    const int32_t think_hard = (params.think_hard_limit > 0) ? std::max(think_soft, params.think_hard_limit) : ((budget <= 420) ? 84 : 180);

    std::string pending_utf8;
    std::string tail_win;
    std::string last_piece;
    std::vector<int32_t> recent = prompt_toks;
    std::vector<float> tok_embd_buf(n_embd_);
    int32_t generated = 0;
    bool aborted = false;
    bool guard_stop = false;
    const char* stop_reason = "max";
    bool first_vis_recorded = false;
    auto t_first_vis = t_prefill_end;
    std::vector<int32_t> sam_pending_toks;
    std::vector<uint8_t> sam_rollback_blob;
    uint32_t sam_rollback_pos = 0u;
    size_t sam_rollback_cached_sz = 0u;
    int32_t sam_rollback_mpos = 0;
    uint64_t sam_drafted = 0u;
    uint64_t sam_accepted = 0u;

    auto emit = [&](const std::string& s) -> bool {
        if (s.empty() || !on_chunk) return true;
        if (!first_vis_recorded && (saw_think_close || !params.enable_thinking)) {
            first_vis_recorded = true;
            t_first_vis = std::chrono::steady_clock::now();
        }
        if (!on_chunk(s)) {
            aborted = true;
            return false;
        }
        return true;
    };

    auto inject_think_close_inpass = [&]() -> bool {
        const std::string close_tag = "\n</think>\n\n";
        const auto ct = tok_.encode(close_tag, false, true);
        if (ct.empty() || static_cast<int32_t>(cur_pos_ + ct.size()) >= n_ctx_ - 4) return false;
        std::vector<float> ce(ct.size() * n_embd_);
        std::vector<int32_t> m_seq(ct.size());
        for (size_t i = 0; i < ct.size(); ++i) {
            nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(ct[i]), n_embd_, ce.data() + i * n_embd_);
            m_seq[i] = next_mpos + static_cast<int32_t>(i);
            recent.push_back(ct[i]);
            assistant_tokens.push_back(ct[i]);
        }
        const bool ct_head = use_head_v2 && !head_disabled_high_surv_.load(std::memory_order_relaxed);
        if (!forward_tokens(ce.data(), static_cast<uint32_t>(ct.size()), cur_pos_, m_seq.data(), m_seq.data(), m_seq.data(), !ct_head, logits, ct_head ? &last_hidden : nullptr)) {
            return false;
        }
        if (!active_vision) cached_tokens_.insert(cached_tokens_.end(), ct.begin(), ct.end());
        if (use_sam_spec) {
            std::vector<int64_t> c64(ct.begin(), ct.end());
            nexus_sam_extend_batch(sam_, c64.data(), static_cast<uint32_t>(c64.size()));
        }
        if (ct_head) logits.clear();
        next_mpos += static_cast<int32_t>(ct.size());
        generated += static_cast<int32_t>(ct.size());
        tail_win += close_tag;
        saw_think_close = true;
        emergency_think_active = false;
        sam_pending_toks.clear();
        if (!pending_utf8.empty()) {
            const size_t safe_p = utf8_complete_prefix_len(pending_utf8);
            if (safe_p > 0u) {
                if (!emit(pending_utf8.substr(0, safe_p))) { stop_reason = "abort"; return false; }
            }
            pending_utf8.clear();
        }
        if (!emit(close_tag)) { stop_reason = "abort"; return false; }
        return true;
    };

    while (generated < budget && !cancel_flag_.load(std::memory_order_relaxed) && static_cast<int32_t>(cur_pos_) < n_ctx_ - 2) {
        int32_t tok = -1;
        bool sampled_with_head = false;
        if (!sam_pending_toks.empty()) {
            tok = sam_pending_toks.front();
            sam_pending_toks.erase(sam_pending_toks.begin());
        } else {
            if (use_head_v2 && !last_hidden.empty()) {
                if (generated == 0 && guard_enabled_.load(std::memory_order_relaxed) && guard_) {
                    for (float hv : last_hidden) {
                        if (!std::isfinite(hv)) {
                            guard_triggers_.fetch_add(1u, std::memory_order_relaxed);
                            guard_stop = true;
                            stop_reason = "guard";
                            set_error("NEXUS DegenerationGuard detected invalid hidden state");
                            break;
                        }
                    }
                    if (guard_stop) break;
                }
                tok = sample_from_head_topk(last_hidden.data(), assistant_tokens, params, sampled_with_head);
            }
            if (!sampled_with_head) {
                if (logits.empty() && !last_hidden.empty()) {
                    logits.resize(vocab_size_);
                    nexus::ops::matmul_prequant(output_w_.qtype, output_w_.data, vocab_size_, n_embd_,
                                                last_hidden.data(), nullptr, nullptr, logits.data(), 1u, true);
                }
                if (generated == 0 && guard_enabled_.load(std::memory_order_relaxed) && guard_) {
                    NexusGuardResult gr{};
                    nexus_guard_check_logits_f32(logits.data(), 1u, vocab_size_, &gr);
                    if (!gr.ok) {
                        guard_triggers_.fetch_add(1u, std::memory_order_relaxed);
                        guard_stop = true;
                        stop_reason = "guard";
                        set_error("NEXUS DegenerationGuard detected invalid logits");
                        break;
                    }
                }
                tok = sample_token(logits.data(), assistant_tokens, params);
            }
        }
        if (tok_.is_eog(tok)) { stop_reason = "eog"; break; }

        const std::string piece = tok_.decode_piece(tok, true);
        if (piece == "<|im_end|>" || piece == "<|endoftext|>" || piece == "<|eot_id|>" || piece == "<|im_start|>") { stop_reason = "stop_tok"; break; }

        if (guard_enabled_.load(std::memory_order_relaxed) && guard_) {
            NexusGuardResult gr{};
            nexus_guard_observe_one(guard_, tok, 1, reinterpret_cast<const uint8_t*>(piece.data()),
                                    static_cast<uint32_t>(piece.size()), &gr);
            if (!gr.ok) {
                guard_triggers_.fetch_add(1u, std::memory_order_relaxed);
                guard_stop = true;
                stop_reason = "guard";
                break;
            }
        }

        last_piece = piece;
        pending_utf8 += piece;
        tail_win += piece;
        if (tail_win.size() > 64u) tail_win.erase(0, tail_win.size() - 64u);

        size_t stop_pos = std::string::npos;
        if (contains_stop_tag(pending_utf8, &stop_pos)) {
            const std::string before = pending_utf8.substr(0, stop_pos);
            pending_utf8.clear();
            const size_t safe = utf8_complete_prefix_len(before);
            if (safe > 0u) emit(before.substr(0, safe));
            stop_reason = "stop_tag";
            break;
        }
        if (!saw_think_close && tail_win.find("</think>") != std::string::npos) {
            saw_think_close = true;
            emergency_think_active = false;
        } else if (!params.enable_thinking && saw_think_close && !emergency_think_active
                && tail_win.find("<think>") != std::string::npos && tail_win.find("</think>") == std::string::npos) {
            saw_think_close = false;
            emergency_think_active = true;
            emergency_close_at = generated + 28;
        }

        const size_t hb = holdback_tag_len(pending_utf8);
        const size_t avail = pending_utf8.size() > hb ? (pending_utf8.size() - hb) : 0u;
        const size_t ready = avail > 0u ? utf8_complete_prefix_len(pending_utf8.substr(0, avail)) : 0u;
        if (ready > 0u) {
            const std::string chunk = pending_utf8.substr(0, ready);
            pending_utf8.erase(0, ready);
            if (!emit(chunk)) { stop_reason = "abort"; break; }
        }

        ++generated;
        recent.push_back(tok);
        assistant_tokens.push_back(tok);
        if (use_sam_spec) {
            nexus_sam_extend_one(sam_, static_cast<int64_t>(tok), 16);
        }

        const bool hit_budget = (generated >= budget);
        const bool hit_cancel = cancel_flag_.load(std::memory_order_relaxed);
        if (hit_cancel) {
            stop_reason = "cancel";
            break;
        }
        // Force-inject </think>\n in-pass at think_hard_limit - 16 so generation never restarts from scratch!
        const int32_t inpass_close_thresh = std::max<int32_t>(think_soft, think_hard - 16);
        const bool force_think_close_now =
                (emergency_think_active && generated >= emergency_close_at)
                || (!saw_think_close && !emergency_think_active && (
                        generated >= inpass_close_thresh
                        || (generated >= think_soft && (last_piece.find('\n') != std::string::npos || last_piece.find('.') != std::string::npos))));
        if (hit_budget) {
            // Forward the final sampled token before exiting on stop_reason=="max" so
            // cached_tokens_.size() == cur_pos_ invariant always holds for post-turn save.
            if (!active_vision && !aborted && !guard_stop && sam_pending_toks.empty() && static_cast<int32_t>(cur_pos_) + 4 < n_ctx_) {
                nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(tok), n_embd_, tok_embd_buf.data());
                std::vector<float> dummy_max;
                if (!forward_tokens(tok_embd_buf.data(), 1u, cur_pos_, &next_mpos, &next_mpos, &next_mpos, false, dummy_max)) {
                    reset_runtime_state();
                    return cancel_flag_.load(std::memory_order_relaxed) ? 1 : -6;
                }
                cached_tokens_.push_back(tok);
                ++next_mpos;
            }
            break;
        }

        // Already verified via lossless SAM multi-token pass: advance loop without re-forwarding!
        if (!sam_pending_toks.empty()) {
            if (force_think_close_now) {
                sam_pending_toks.clear();
            } else {
                continue;
            }
        }

        // Lossless Suffix-Automaton (SAM) speculative verification when enabled on greedy decode.
        if (use_sam_spec && !force_think_close_now && saw_think_close
                && generated + 6 < budget && static_cast<int32_t>(cur_pos_) + 10 < n_ctx_) {
            const size_t sfx_n = std::min<size_t>(recent.size(), 16u);
            int64_t sfx[16];
            for (size_t i = 0; i < sfx_n; ++i) sfx[i] = recent[recent.size() - sfx_n + i];
            int64_t draft64[4] = {};
            NexusSamProposal meta{};
            const int32_t drc = nexus_sam_propose_with_period(
                sam_, sfx, static_cast<uint32_t>(sfx_n), 4u, 3u, 1, draft64, &meta);
            if (drc == 0 && meta.out_len >= 2u) {
                const uint32_t k_draft = std::min<uint32_t>(meta.out_len, 4u);
                const uint32_t m_ver = k_draft + 1u;
                // Snapshot exact KV + Qwen3.5 Gated DeltaNet SSM state before multi-token verify so
                // any partial rejection rolls back losslessly!
                sam_rollback_pos = cur_pos_;
                sam_rollback_cached_sz = cached_tokens_.size();
                sam_rollback_mpos = next_mpos;
                serialize_state(sam_rollback_blob);

                std::vector<float> ver_embd(static_cast<size_t>(m_ver) * n_embd_);
                std::vector<int32_t> ver_mpos(m_ver);
                nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(tok), n_embd_, ver_embd.data());
                ver_mpos[0] = next_mpos;
                for (uint32_t di = 0; di < k_draft; ++di) {
                    nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(draft64[di]), n_embd_,
                                                ver_embd.data() + static_cast<size_t>(di + 1u) * n_embd_);
                    ver_mpos[di + 1u] = next_mpos + static_cast<int32_t>(di + 1u);
                }
                std::vector<float> all_ver_logits;
                if (forward_tokens(ver_embd.data(), m_ver, cur_pos_, ver_mpos.data(), ver_mpos.data(), ver_mpos.data(),
                                   true, logits, nullptr, &all_ver_logits)) {
                    sam_drafted += k_draft;
                    std::vector<int32_t> ver_asst = assistant_tokens;
                    uint32_t n_acc = 0u;
                    int32_t next_after = -1;
                    for (uint32_t di = 0; di < k_draft; ++di) {
                        const int32_t pred = sample_token(
                            all_ver_logits.data() + static_cast<size_t>(di) * vocab_size_, ver_asst, params);
                        if (pred == static_cast<int32_t>(draft64[di])) {
                            ++n_acc;
                            ver_asst.push_back(pred);
                            sam_pending_toks.push_back(pred);
                        } else {
                            next_after = pred;
                            break;
                        }
                    }
                    if (n_acc == k_draft) {
                        sam_accepted += n_acc;
                        cached_tokens_.push_back(tok);
                        for (uint32_t di = 0; di < k_draft; ++di) cached_tokens_.push_back(static_cast<int32_t>(draft64[di]));
                        next_mpos += static_cast<int32_t>(m_ver);
                        continue;
                    }
                    // Partial reject: exact rollback of KV + SSM state, then re-commit only verified (1 + n_acc) tokens!
                    sam_accepted += n_acc;
                    if (deserialize_state(sam_rollback_blob.data(), sam_rollback_blob.size(), sam_rollback_pos)) {
                        cached_tokens_.resize(sam_rollback_cached_sz);
                        const uint32_t keep_m = 1u + n_acc;
                        std::vector<float> dummy_rb;
                        if (!forward_tokens(ver_embd.data(), keep_m, sam_rollback_pos, ver_mpos.data(), ver_mpos.data(), ver_mpos.data(),
                                            true, logits, nullptr, nullptr)) {
                            reset_runtime_state();
                            return cancel_flag_.load(std::memory_order_relaxed) ? 1 : -6;
                        }
                        cached_tokens_.push_back(tok);
                        for (uint32_t di = 0; di < n_acc; ++di) cached_tokens_.push_back(static_cast<int32_t>(draft64[di]));
                        next_mpos = sam_rollback_mpos + static_cast<int32_t>(keep_m);
                        if (n_acc > 0u) {
                            continue;
                        } else {
                            // 0 accepted: logits already holds next token distribution!
                            (void)next_after;
                            continue;
                        }
                    }
                    sam_pending_toks.clear();
                }
            }
        }

        // Decode next token into KV+SSM state (exact M-RoPE continuation via next_mpos)
        nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(tok), n_embd_, tok_embd_buf.data());
        const bool step_head = use_head_v2 && !head_disabled_high_surv_.load(std::memory_order_relaxed);
        if (!forward_tokens(tok_embd_buf.data(), 1u, cur_pos_, &next_mpos, &next_mpos, &next_mpos, !step_head, logits, step_head ? &last_hidden : nullptr)) {
            reset_runtime_state();
            return cancel_flag_.load(std::memory_order_relaxed) ? 1 : -6;
        }
        if (!active_vision) cached_tokens_.push_back(tok);
        if (step_head) logits.clear();
        ++next_mpos;

        // Bounded thinking closure (and 28-token emergency cap in Turbo mode)
        if (force_think_close_now) {
            if (!inject_think_close_inpass()) {
                if (std::strcmp(stop_reason, "abort") == 0) break;
                reset_runtime_state();
                return cancel_flag_.load(std::memory_order_relaxed) ? 1 : -6;
            }
        }
    }
    if (cancel_flag_.load(std::memory_order_relaxed) && std::strcmp(stop_reason, "max") == 0) {
        stop_reason = "cancel";
    } else if (static_cast<int32_t>(cur_pos_) >= n_ctx_ - 2 && generated < budget && std::strcmp(stop_reason, "max") == 0) {
        stop_reason = "ctx";
    }

    if (!pending_utf8.empty() && !aborted && !guard_stop && !cancel_flag_.load(std::memory_order_relaxed)) {
        size_t stop_pos = std::string::npos;
        if (contains_stop_tag(pending_utf8, &stop_pos)) pending_utf8.resize(stop_pos);
        const size_t safe = utf8_complete_prefix_len(pending_utf8);
        if (safe > 0u) emit(pending_utf8.substr(0, safe));
    }

    // Post-turn clean <|im_end|>\n boundary -> 100% Fast Path 1 reuse + async raw L2 vault save!
    if (!active_vision && !aborted && !guard_stop && !cancel_flag_.load(std::memory_order_relaxed)
            && static_cast<int32_t>(cur_pos_) + 4 < n_ctx_
            && cached_tokens_.size() == static_cast<size_t>(cur_pos_)) {
        const auto end_toks = tok_.encode(tok_.turn_end_marker(), false, true);
        if (!end_toks.empty()) {
            std::vector<float> ee(end_toks.size() * n_embd_);
            for (size_t i = 0; i < end_toks.size(); ++i) {
                nexus::ops::dequant_row_f32(tok_embd_.qtype, tok_embd_.data, static_cast<uint64_t>(end_toks[i]), n_embd_, ee.data() + i * n_embd_);
            }
            std::vector<float> dummy;
            if (forward_tokens(ee.data(), static_cast<uint32_t>(end_toks.size()), cur_pos_, nullptr, nullptr, nullptr, false, dummy)) {
                cached_tokens_.insert(cached_tokens_.end(), end_toks.begin(), end_toks.end());
                save_turn_snapshot(cached_tokens_);
                if (vault_enabled_.load(std::memory_order_relaxed) && !turn_snapshot_.state_blob.empty()) {
                    enqueue_vault_save(session_key, cached_tokens_, turn_snapshot_.state_blob);
                }
            }
        }
    }

    const auto t_end = std::chrono::steady_clock::now();
    long majflt_delta = 0L;
#if !defined(_WIN32)
    struct rusage ru1{};
    ::getrusage(RUSAGE_SELF, &ru1);
    majflt_delta = std::max<long>(0L, ru1.ru_majflt - ru0.ru_majflt);
#endif
    const double prefill_ms = std::chrono::duration<double, std::milli>(t_prefill_end - t0).count();
    const double ttft_ms = std::chrono::duration<double, std::milli>((first_vis_recorded ? t_first_vis : t_end) - t0).count();
    const double gen_sec = std::max(0.001, std::chrono::duration<double>(t_end - t_prefill_end).count());
    const double tps = generated / gen_sec;

    last_prefill_ms_.store(prefill_ms, std::memory_order_relaxed);
    last_ttft_ms_.store(ttft_ms, std::memory_order_relaxed);
    last_tps_.store(tps, std::memory_order_relaxed);
    last_reuse_tok_.store(static_cast<int32_t>(initial_reused), std::memory_order_relaxed);

    std::ostringstream ts;
    ts << std::fixed << std::setprecision(1)
       << "NEXUS reuse " << initial_reused << "tok"
       << " | ptoks " << prompt_toks.size()
       << " | prefill " << prefill_ms << "ms"
       << " | ttft " << ttft_ms << "ms"
       << " | gen " << generated << " tok (" << tps << " tok/s)"
       << " | stop=" << stop_reason
       << " | majflt=" << majflt_delta;
    if (guard_stop) ts << " | guard";
    if (use_sam_spec && sam_drafted > 0u) {
        ts << " | sam=" << sam_accepted << "/" << sam_drafted;
    }
    set_timings(ts.str());
    if (out_timings) *out_timings = ts.str();

    return cancel_flag_.load(std::memory_order_relaxed) ? 1 : 0;
}

}  // namespace nexus::engine
