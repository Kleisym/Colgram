#include <android/log.h>
#include <dirent.h>
#include <jni.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <unistd.h>
#if defined(__ANDROID__) || defined(__linux__)
#include <sys/resource.h>
#endif

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <fstream>
#include <iomanip>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <type_traits>
#include <unordered_map>
#include <vector>

#include "chat.h"
#include "common.h"
#include "ggml-cpu.h"
#include "llama.h"
#include "mtmd-helper.h"
#include "mtmd.h"
#include "nexus_c_api.h"
#include "sampling.h"

#define TAG "ColgramLlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct CpuTopology {
    int online_cores = 2;
    std::vector<int> big_cores;
    int decode_threads = 2;
    int batch_threads = 4;
    bool pin_decode_big = false;
    std::string source = "default";
};

struct PrefixSnapshot {
    llama_tokens tokens;
    std::vector<uint8_t> state;

    void clear() {
        tokens.clear();
        state.clear();
        state.shrink_to_fit();
    }

    bool matches_strict_prefix(const llama_tokens & prompt) const {
        return !tokens.empty()
                && !state.empty()
                && tokens.size() < prompt.size()
                && std::equal(tokens.begin(), tokens.end(), prompt.begin());
    }
};

// ============================================================================
// NEXUS Engine 1: Exact Online Suffix Automaton (SAM) Draft Accelerator (C++20)
// Port of nexus/core/sam_drafter.py — O(1) amortized extend, LZ77 cyclic
// extension, endpos + prev_endpos tracking, lossless KL == 0 verification.
// ============================================================================
class NexusSamDrafter {
public:
    explicit NexusSamDrafter(size_t max_tokens = 16384u) : max_tokens_(max_tokens) {
        reset();
    }

    void reset() {
        tokens_.clear();
        states_.clear();
        states_.emplace_back();
        last_ = 0;
    }

    void extend_token(llama_token tok) {
        rollover_if_needed();
        append_single(tok);
    }

    void extend_many(const llama_tokens & toks) {
        for (llama_token t : toks) {
            extend_token(t);
        }
    }

    llama_tokens propose(const llama_tokens & suffix, size_t max_len = 3u, size_t min_match = 4u) const {
        const size_t n = tokens_.size();
        const size_t mm = std::max<size_t>(4u, min_match);
        if (max_len == 0u || n < mm + 1u || suffix.empty()) {
            return {};
        }

        const size_t tail_len = std::min<size_t>(suffix.size(), 16u);
        const size_t tail_off = suffix.size() - tail_len;
        size_t best_match_len = 0u;
        int best_endpos = -1;

        for (size_t start = 0u; start < tail_len; ++start) {
            const size_t span_len = tail_len - start;
            if (span_len < mm || span_len <= best_match_len) {
                break;
            }
            int st = 0;
            bool ok = true;
            for (size_t k = start; k < tail_len; ++k) {
                auto it = states_[static_cast<size_t>(st)].next_map.find(suffix[tail_off + k]);
                if (it == states_[static_cast<size_t>(st)].next_map.end()) {
                    ok = false;
                    break;
                }
                st = it->second;
            }
            if (ok) {
                const State & st_obj = states_[static_cast<size_t>(st)];
                int ep = -1;
                if (st_obj.endpos >= 0 && static_cast<size_t>(st_obj.endpos) + 1u < n) {
                    ep = st_obj.endpos;
                } else if (st_obj.prev_endpos >= 0 && static_cast<size_t>(st_obj.prev_endpos) + 1u < n) {
                    ep = st_obj.prev_endpos;
                }
                if (ep >= 0) {
                    best_match_len = span_len;
                    best_endpos = ep;
                    break;
                }
                int lnk = st_obj.link;
                while (lnk > 0 && static_cast<size_t>(states_[static_cast<size_t>(lnk)].length) >= mm) {
                    const State & st_l = states_[static_cast<size_t>(lnk)];
                    int ep2 = -1;
                    if (st_l.endpos >= 0 && static_cast<size_t>(st_l.endpos) + 1u < n) {
                        ep2 = st_l.endpos;
                    } else if (st_l.prev_endpos >= 0 && static_cast<size_t>(st_l.prev_endpos) + 1u < n) {
                        ep2 = st_l.prev_endpos;
                    }
                    if (ep2 >= 0) {
                        best_match_len = static_cast<size_t>(st_l.length);
                        best_endpos = ep2;
                        break;
                    }
                    lnk = st_l.link;
                }
                if (best_endpos >= 0) {
                    break;
                }
            }
        }

        if (best_endpos < 0) {
            return {};
        }

        const size_t ep_sz = static_cast<size_t>(best_endpos);
        const size_t cont_end = std::min(n, ep_sz + 1u + max_len);
        llama_tokens cont;
        cont.reserve(max_len);
        for (size_t i = ep_sz + 1u; i < cont_end; ++i) {
            cont.push_back(tokens_[i]);
        }

        const size_t period = (n - 1u) - ep_sz;
        if (best_match_len >= 2u
                && period > 0u
                && period < max_len
                && cont.size() == period
                && ep_sz + 1u >= best_match_len
                && n >= best_match_len
                && tail_len >= best_match_len) {
            bool match_tail = true;
            for (size_t k = 0u; k < best_match_len; ++k) {
                const llama_token tail_tok = suffix[suffix.size() - best_match_len + k];
                if (tokens_[n - best_match_len + k] != tail_tok
                        || tokens_[ep_sz + 1u - best_match_len + k] != tail_tok) {
                    match_tail = false;
                    break;
                }
            }
            if (match_tail) {
                while (cont.size() < max_len) {
                    cont.push_back(cont[cont.size() - period]);
                }
            }
        }
        return cont;
    }

    llama_tokens propose_with_fallback(const llama_tokens & suffix, size_t max_len = 3u) const {
        const size_t cap = std::min<size_t>(max_len, 3u);
        return propose(suffix, cap, 4u);
    }

private:
    struct State {
        int length = 0;
        int link = -1;
        int endpos = -1;
        int prev_endpos = -1;
        std::unordered_map<llama_token, int> next_map;
    };

    void rollover_if_needed() {
        if (max_tokens_ == 0u || tokens_.size() < max_tokens_) {
            return;
        }
        const size_t keep = std::min(tokens_.size() - 1u, std::max<size_t>(16u, max_tokens_ / 2u));
        if (keep == 0u) {
            reset();
            return;
        }
        llama_tokens tail(tokens_.end() - static_cast<ptrdiff_t>(keep), tokens_.end());
        reset();
        for (llama_token t : tail) {
            append_single(t);
        }
    }

    void append_single(llama_token tok) {
        const int pos = static_cast<int>(tokens_.size());
        tokens_.push_back(tok);
        const int cur = static_cast<int>(states_.size());
        State cur_st;
        cur_st.length = states_[static_cast<size_t>(last_)].length + 1;
        cur_st.link = 0;
        cur_st.endpos = pos;
        states_.push_back(std::move(cur_st));

        int p = last_;
        while (p != -1 && states_[static_cast<size_t>(p)].next_map.find(tok) == states_[static_cast<size_t>(p)].next_map.end()) {
            states_[static_cast<size_t>(p)].next_map[tok] = cur;
            p = states_[static_cast<size_t>(p)].link;
        }
        if (p == -1) {
            states_[static_cast<size_t>(cur)].link = 0;
        } else {
            const int q = states_[static_cast<size_t>(p)].next_map[tok];
            if (states_[static_cast<size_t>(p)].length + 1 == states_[static_cast<size_t>(q)].length) {
                states_[static_cast<size_t>(cur)].link = q;
            } else {
                const int clone = static_cast<int>(states_.size());
                State clone_st;
                {
                    const State & q_st = states_[static_cast<size_t>(q)];
                    clone_st.length = states_[static_cast<size_t>(p)].length + 1;
                    clone_st.link = q_st.link;
                    clone_st.endpos = q_st.endpos;
                    clone_st.prev_endpos = q_st.prev_endpos;
                    clone_st.next_map = q_st.next_map;
                }
                states_.push_back(std::move(clone_st));
                while (p != -1) {
                    auto it = states_[static_cast<size_t>(p)].next_map.find(tok);
                    if (it == states_[static_cast<size_t>(p)].next_map.end() || it->second != q) {
                        break;
                    }
                    it->second = clone;
                    p = states_[static_cast<size_t>(p)].link;
                }
                states_[static_cast<size_t>(q)].link = clone;
                states_[static_cast<size_t>(cur)].link = clone;
            }
        }
        last_ = cur;

        int s = states_[static_cast<size_t>(cur)].link;
        int steps = 0;
        while (s > 0 && steps < 16) {
            State & st_s = states_[static_cast<size_t>(s)];
            if (st_s.endpos != pos) {
                st_s.prev_endpos = st_s.endpos;
                st_s.endpos = pos;
            }
            s = st_s.link;
            ++steps;
        }
    }

    size_t max_tokens_ = 16384u;
    llama_tokens tokens_;
    std::vector<State> states_;
    int last_ = 0;
};

// ============================================================================
// NEXUS Engine 3: Zero-RAM Compressed Disk Context Vault (NXKV container)
// ============================================================================
constexpr uint32_t kNxkvVersion = 2u;
constexpr uint32_t kNxkvCodecRaw = 0u;
constexpr uint32_t kNxkvCodecZexpCompact = 11u;

struct NxkvHeader {
    char magic[4];
    uint32_t version;
    uint64_t model_hash;
    uint32_t n_ctx;
    uint32_t kv_type;
    uint32_t codec;
    uint32_t reserved;
    uint64_t raw_bytes;
    uint64_t comp_bytes;
    uint32_t crc32;
    uint32_t token_count;
};
static_assert(sizeof(NxkvHeader) == 56u, "NxkvHeader layout must stay packed 56B");
static_assert(std::is_trivially_copyable_v<NxkvHeader>, "NxkvHeader must be trivially copyable");

uint64_t fnv1a_64(const void * data, size_t len, uint64_t seed = 14695981039346656037ULL) noexcept {
    const uint8_t * bytes = static_cast<const uint8_t *>(data);
    uint64_t h = seed;
    for (size_t i = 0; i < len; ++i) {
        h ^= static_cast<uint64_t>(bytes[i]);
        h *= 1099511628211ULL;
    }
    return h;
}

std::string fnv1a_hex(const std::string & s) {
    std::ostringstream os;
    os << std::hex << std::setfill('0') << std::setw(16) << fnv1a_64(s.data(), s.size());
    return os.str();
}

uint32_t compute_crc32_ieee(const uint8_t * data, size_t len) {
    static uint32_t table[256];
    static std::once_flag once;
    std::call_once(once, []() {
        for (uint32_t i = 0u; i < 256u; ++i) {
            uint32_t c = i;
            for (int k = 0; k < 8; ++k) {
                c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
            }
            table[i] = c;
        }
    });
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        crc = table[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
    }
    return crc ^ 0xFFFFFFFFu;
}

bool ensure_dir_recursive(const std::string & dirPath) {
    if (dirPath.empty()) return false;
    struct stat st{};
    if (::stat(dirPath.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) {
        return true;
    }
    std::string cur;
    cur.reserve(dirPath.size());
    for (size_t i = 0; i < dirPath.size(); ++i) {
        const char ch = dirPath[i];
        cur.push_back(ch);
        if (ch == '/' && cur.size() > 1) {
            ::mkdir(cur.c_str(), 0700);
        }
    }
    if (::mkdir(dirPath.c_str(), 0700) == 0) return true;
    return ::stat(dirPath.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

std::mutex g_engine_mutex;
std::mutex g_error_mutex;
std::atomic<bool> g_cancel{false};
std::once_flag g_backend_once;

llama_model * g_model = nullptr;
std::FILE * g_model_fp = nullptr;
llama_context * g_ctx = nullptr;
mtmd_context * g_mtmd = nullptr;
ggml_threadpool_t g_tp_decode = nullptr;
ggml_threadpool_t g_tp_batch = nullptr;
common_chat_templates_ptr g_tmpls;
NexusGuardHandle * g_nexus_guard = nullptr;

int g_n_ctx = 2048;
int g_n_batch = 512;
int g_n_threads = 2;
int g_n_threads_batch = 4;
uint32_t g_n_rs_seq = 0;
int g_kv_quant_bits = 8;
uint64_t g_model_hash = 0;
std::string g_model_id_hint;
CpuTopology g_topology;
bool g_has_vision = false;
std::string g_mmproj_path;
std::chrono::steady_clock::time_point g_last_vision_use{};
bool g_vision_used_once = false;
constexpr int64_t kVisionIdleReleaseSec = 60;
enum llama_flash_attn_type g_flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;

// NEXUS v31 runtime configuration & telemetry
std::string g_nexus_vault_dir;
bool g_nexus_sam_enabled = false;
bool g_nexus_guard_enabled = true;
bool g_nexus_disk_vault_enabled = true;
uint64_t g_nexus_max_vault_bytes = 64ULL * 1024ULL * 1024ULL;
uint64_t g_sam_drafted_tokens = 0;
uint64_t g_sam_accepted_tokens = 0;
uint64_t g_nexus_guard_triggers = 0;
std::atomic<uint64_t> g_vault_hits{0};
std::atomic<uint64_t> g_vault_saves{0};
std::atomic<uint64_t> g_vault_bytes_on_disk{0};
float g_vault_last_entropy_raw = 0.0f;
float g_vault_last_entropy_delta = 0.0f;
std::atomic<uint64_t> g_vault_last_raw_bytes{0};
std::atomic<uint64_t> g_vault_last_comp_bytes{0};

struct VaultWriteJob {
    std::string vaultDir;
    std::string vaultKey;
    uint64_t modelHash = 0;
    uint32_t nCtx = 0;
    uint32_t kvBits = 8;
    uint64_t maxVaultBytes = 64ULL * 1024ULL * 1024ULL;
    llama_tokens tokens;
    std::vector<uint8_t> rawState;
};

// Lock order: g_engine_mutex may acquire g_vault_mutex; background writer only acquires g_vault_mutex.
std::mutex g_vault_mutex;
std::condition_variable g_vault_cv;
std::thread g_vault_writer_thread;
bool g_vault_has_pending = false;
bool g_vault_stop = false;
VaultWriteJob g_vault_pending_job;

llama_tokens g_cached_tokens;
std::vector<PrefixSnapshot> g_sys_snapshots;
PrefixSnapshot g_turn_snapshot;

std::string g_last_error;
std::string g_last_timings;
std::string g_model_desc;

void set_last_error(const std::string & msg) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = msg;
    if (!msg.empty()) {
        LOGE("%s", msg.c_str());
    }
}

std::string get_last_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

void colgram_llama_log_cb(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (!text) return;
    int prio = ANDROID_LOG_DEBUG;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
        case GGML_LOG_LEVEL_WARN:  prio = ANDROID_LOG_WARN;  break;
        case GGML_LOG_LEVEL_INFO:  prio = ANDROID_LOG_INFO;  break;
        default:                   prio = ANDROID_LOG_DEBUG; break;
    }
    if (prio >= ANDROID_LOG_INFO) {
        __android_log_print(prio, TAG, "%s", text);
    }
}

bool colgram_abort_cb(void * /*data*/) {
    return g_cancel.load(std::memory_order_relaxed);
}

void ensure_backend_initialized() {
    std::call_once(g_backend_once, []() {
        llama_log_set(colgram_llama_log_cb, nullptr);
        mtmd_helper_log_set(colgram_llama_log_cb, nullptr);
        llama_backend_init();
    });
}

long read_sysfs_long(const std::string & path) {
    std::ifstream f(path);
    if (!f.is_open()) return -1;
    long v = -1;
    f >> v;
    return f.fail() ? -1 : v;
}

uint64_t get_total_ram_mb() {
    long pages = sysconf(_SC_PHYS_PAGES);
    long page_sz = sysconf(_SC_PAGE_SIZE);
    if (pages > 0 && page_sz > 0) {
        return (static_cast<uint64_t>(pages) * static_cast<uint64_t>(page_sz)) / (1024ULL * 1024ULL);
    }
    return 4096ULL;
}

bool is_arm_little_cpu_part(int part) {
    // Cortex-A53 (0xd03), Cortex-A35 (0xd04), Cortex-A55 (0xd05), Cortex-A510 (0xd46), Cortex-A520 (0xd80)
    return part == 0xd03 || part == 0xd04 || part == 0xd05 || part == 0xd46 || part == 0xd80;
}

// Detect Android ARM64 big.LITTLE topology accurately (including closely-clocked SoCs like
// MediaTek Helio G99 where A76=2.2GHz vs A55=2.0GHz -> 90.9% ratio, easily distinguished by
// cpu_capacity, CPU part, and >min_freq!).
CpuTopology detect_cpu_topology(int requested_threads) {
    CpuTopology topo;
    const int online = std::clamp<int>(
            static_cast<int>(sysconf(_SC_NPROCESSORS_ONLN)), 1, GGML_MAX_N_THREADS);
    topo.online_cores = online;

    std::vector<long> caps(online, -1);
    std::vector<long> freqs(online, -1);
    std::vector<int> parts(online, -1);

    long max_cap = -1, min_cap = -1;
    long max_freq = -1, min_freq = -1;
    for (int i = 0; i < online; ++i) {
        const std::string base = "/sys/devices/system/cpu/cpu" + std::to_string(i);
        long c = read_sysfs_long(base + "/cpu_capacity");
        if (c > 0) {
            caps[i] = c;
            max_cap = (max_cap < 0) ? c : std::max(max_cap, c);
            min_cap = (min_cap < 0) ? c : std::min(min_cap, c);
        }
        long fr = read_sysfs_long(base + "/cpufreq/cpuinfo_max_freq");
        if (fr <= 0) {
            fr = read_sysfs_long(base + "/cpufreq/scaling_max_freq");
        }
        if (fr > 0) {
            freqs[i] = fr;
            max_freq = (max_freq < 0) ? fr : std::max(max_freq, fr);
            min_freq = (min_freq < 0) ? fr : std::min(min_freq, fr);
        }
    }

    // Parse /proc/cpuinfo CPU part per processor as an extra ground-truth signal.
    {
        std::ifstream cpuinfo("/proc/cpuinfo");
        std::string line;
        int cur_cpu = -1;
        while (std::getline(cpuinfo, line)) {
            if (line.rfind("processor", 0) == 0) {
                size_t col = line.find(':');
                if (col != std::string::npos) {
                    try {
                        cur_cpu = std::stoi(line.substr(col + 1));
                    } catch (...) {
                        cur_cpu = -1;
                    }
                }
            } else if (cur_cpu >= 0 && cur_cpu < online && line.rfind("CPU part", 0) == 0) {
                size_t col = line.find(':');
                if (col != std::string::npos) {
                    try {
                        parts[cur_cpu] = std::stoi(line.substr(col + 1), nullptr, 0);
                    } catch (...) {}
                }
            }
        }
    }

    // Priority 1: ARM EAS cpu_capacity (e.g. Helio G99: A76=1024 vs A55=~440; SD 1+3+4: 1024/820 vs 350).
    if (max_cap > 0 && min_cap > 0 && max_cap * 10 >= min_cap * 12) {
        const long thresh = (max_cap * 70) / 100;
        for (int i = 0; i < online; ++i) {
            if (caps[i] >= thresh) {
                topo.big_cores.push_back(i);
            }
        }
        if (!topo.big_cores.empty() && static_cast<int>(topo.big_cores.size()) < online) {
            topo.source = "cpu_capacity";
        } else {
            topo.big_cores.clear();
        }
    }

    // Priority 2: /proc/cpuinfo ARM CPU part heterogeneity (excludes A53/A55/A510/A520 little cores).
    if (topo.big_cores.empty()) {
        bool saw_little = false;
        std::vector<int> non_little;
        for (int i = 0; i < online; ++i) {
            if (parts[i] < 0) continue;
            if (is_arm_little_cpu_part(parts[i])) {
                saw_little = true;
            } else {
                non_little.push_back(i);
            }
        }
        if (saw_little && !non_little.empty()) {
            topo.big_cores = std::move(non_little);
            topo.source = "cpu_part";
        }
    }

    // Priority 3: cpufreq cpuinfo_max_freq cluster split.
    if (topo.big_cores.empty() && max_freq > 0 && min_freq > 0 && max_freq > min_freq) {
        std::vector<int> above_min;
        for (int i = 0; i < online; ++i) {
            if (freqs[i] > min_freq) {
                above_min.push_back(i);
            }
        }
        if (above_min.size() >= 2 && above_min.size() <= 4) {
            topo.big_cores = std::move(above_min);
            topo.source = "max_freq_cluster";
        } else {
            const long thresh = (max_freq * 90) / 100;
            for (int i = 0; i < online; ++i) {
                if (freqs[i] >= thresh) {
                    topo.big_cores.push_back(i);
                }
            }
            if (!topo.big_cores.empty() && static_cast<int>(topo.big_cores.size()) < online) {
                topo.source = "max_freq_90pct";
            } else {
                topo.big_cores.clear();
            }
        }
    }

    // Sort big cores highest capacity & frequency first (Prime -> Big).
    std::sort(topo.big_cores.begin(), topo.big_cores.end(), [&](int a, int b) {
        if (caps[a] != caps[b]) return caps[a] > caps[b];
        if (freqs[a] != freqs[b]) return freqs[a] > freqs[b];
        return a > b;
    });

    if (requested_threads > 0) {
        topo.decode_threads = std::clamp<int>(requested_threads, 1, online);
        topo.pin_decode_big = !topo.big_cores.empty()
                && topo.decode_threads <= static_cast<int>(topo.big_cores.size());
        topo.source += "+override";
    } else if (!topo.big_cores.empty()) {
        // Clamp big-core decode threads to [2..4] (if single prime core, fall back to 2).
        const int big_cnt = static_cast<int>(topo.big_cores.size());
        topo.decode_threads = std::clamp<int>(big_cnt, 2, 4);
        topo.pin_decode_big = (big_cnt >= topo.decode_threads);
    } else {
        // Homogeneous CPU (e.g. emulator / x86_64): use up to 4 threads.
        topo.decode_threads = (online > 4) ? std::clamp<int>(online / 2, 2, 4) : std::clamp<int>(online, 1, 4);
        topo.pin_decode_big = false;
        topo.source = "homogeneous";
    }

    // Prompt prefill is GEMM compute-bound and uses dynamic chunk stealing in ggml_compute_forward_mul_mat:
    // on big.LITTLE SoCs cap prefill to big_cores + 2 (so 2xA76+6xA55 uses 4 threads instead of 6,
    // avoiding A55 barrier stalls & thermal collapse while 4+4 still scales to 6!).
    int max_batch = std::min(online, 6);
    if (!topo.big_cores.empty() && static_cast<int>(topo.big_cores.size()) < online) {
        max_batch = std::min(online, std::min(6, std::max(topo.decode_threads, static_cast<int>(topo.big_cores.size()) + 2)));
    }
    topo.batch_threads = std::clamp<int>(max_batch, topo.decode_threads, std::max(topo.decode_threads, max_batch));
    return topo;
}

struct ThreadpoolPauseGuard {
    ~ThreadpoolPauseGuard() {
        if (g_tp_decode) ggml_threadpool_pause(g_tp_decode);
        if (g_tp_batch) ggml_threadpool_pause(g_tp_batch);
    }
};

struct NiceBoostGuard {
    int oldNice = 0;
    bool changed = false;
    NiceBoostGuard() {
#if defined(__ANDROID__) || defined(__linux__)
        errno = 0;
        const int cur = ::getpriority(PRIO_PROCESS, 0);
        if (errno == 0 && cur > -4) {
            if (::setpriority(PRIO_PROCESS, 0, -4) == 0) {
                oldNice = cur;
                changed = true;
            }
        }
#endif
    }
    ~NiceBoostGuard() {
#if defined(__ANDROID__) || defined(__linux__)
        if (changed) {
            ::setpriority(PRIO_PROCESS, 0, oldNice);
        }
#endif
    }
};

// Convert valid UTF-8 bytes into Android JNI jstring via UTF-16 so 4-byte emoji/math never abort CheckJNI.
jstring utf8_to_jstring(JNIEnv * env, const std::string & utf8) {
    std::vector<jchar> utf16;
    utf16.reserve(utf8.size());
    const unsigned char * p = reinterpret_cast<const unsigned char *>(utf8.data());
    const size_t n = utf8.size();
    size_t i = 0;
    while (i < n) {
        uint32_t cp = 0xFFFDu;
        unsigned char c = p[i];
        if ((c & 0x80u) == 0u) {
            cp = c;
            i += 1;
        } else if ((c & 0xE0u) == 0xC0u) {
            if (i + 1 < n && (p[i + 1] & 0xC0u) == 0x80u) {
                uint32_t v = ((uint32_t)(c & 0x1Fu) << 6) | (p[i + 1] & 0x3Fu);
                if (v >= 0x80u) {
                    cp = v;
                    i += 2;
                } else {
                    i += 1;
                }
            } else {
                i += 1;
            }
        } else if ((c & 0xF0u) == 0xE0u) {
            if (i + 2 < n && (p[i + 1] & 0xC0u) == 0x80u && (p[i + 2] & 0xC0u) == 0x80u) {
                uint32_t v = ((uint32_t)(c & 0x0Fu) << 12)
                           | ((uint32_t)(p[i + 1] & 0x3Fu) << 6)
                           | (p[i + 2] & 0x3Fu);
                if (v >= 0x800u && !(v >= 0xD800u && v <= 0xDFFFu)) {
                    cp = v;
                    i += 3;
                } else {
                    i += 1;
                }
            } else {
                i += 1;
            }
        } else if ((c & 0xF8u) == 0xF0u) {
            if (i + 3 < n && (p[i + 1] & 0xC0u) == 0x80u && (p[i + 2] & 0xC0u) == 0x80u && (p[i + 3] & 0xC0u) == 0x80u) {
                uint32_t v = ((uint32_t)(c & 0x07u) << 18)
                           | ((uint32_t)(p[i + 1] & 0x3Fu) << 12)
                           | ((uint32_t)(p[i + 2] & 0x3Fu) << 6)
                           | (p[i + 3] & 0x3Fu);
                if (v >= 0x10000u && v <= 0x10FFFFu) {
                    cp = v;
                    i += 4;
                } else {
                    i += 1;
                }
            } else {
                i += 1;
            }
        } else {
            i += 1;
        }

        if (cp <= 0xFFFFu) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000u;
            utf16.push_back(static_cast<jchar>(0xD800u + (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00u + (cp & 0x3FFu)));
        }
    }
    return env->NewString(utf16.empty() ? nullptr : utf16.data(), static_cast<jsize>(utf16.size()));
}

size_t utf8_complete_prefix_len(const std::string & buf) {
    const size_t n = buf.size();
    size_t i = 0;
    while (i < n) {
        unsigned char c = static_cast<unsigned char>(buf[i]);
        size_t need = 1;
        if ((c & 0x80) == 0) need = 1;
        else if ((c & 0xE0) == 0xC0) need = 2;
        else if ((c & 0xF0) == 0xE0) need = 3;
        else if ((c & 0xF8) == 0xF0) need = 4;
        else {
            i += 1;
            continue;
        }
        if (i + need > n) {
            break;
        }
        i += need;
    }
    return i;
}

// Hold back any trailing bytes that could be the prefix of a special stop tag (<|im_end|>, <|endoftext|>, <|eot_id|>)
// so stop markers NEVER leak into streamed UI text.
size_t holdback_special_tag_len(const std::string & buf) {
    static const char * kStopTags[] = {"<|im_end|>", "<|endoftext|>", "<|eot_id|>", "<|im_start|>"};
    size_t maxHold = 0;
    for (const char * tag : kStopTags) {
        const size_t tlen = std::strlen(tag);
        const size_t checkMax = std::min(buf.size(), tlen - 1);
        for (size_t k = checkMax; k >= 1; --k) {
            if (buf.compare(buf.size() - k, k, tag, k) == 0) {
                maxHold = std::max(maxHold, k);
                break;
            }
        }
    }
    return maxHold;
}

bool contains_stop_tag(const std::string & s, size_t * out_pos) {
    static const char * kStopTags[] = {"<|im_end|>", "<|endoftext|>", "<|eot_id|>"};
    size_t earliest = std::string::npos;
    for (const char * tag : kStopTags) {
        const size_t pos = s.find(tag);
        if (pos != std::string::npos && (earliest == std::string::npos || pos < earliest)) {
            earliest = pos;
        }
    }
    if (earliest != std::string::npos) {
        if (out_pos) *out_pos = earliest;
        return true;
    }
    return false;
}

std::string jstring_to_std(JNIEnv * env, jstring jstr) {
    if (!jstr) return "";
    const char * chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return "";
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

void release_mtmd_locked(const char * reason) {
    if (g_mtmd != nullptr) {
        LOGI("Releasing Vision mmproj (%s)", reason ? reason : "idle");
        mtmd_free(g_mtmd);
        g_mtmd = nullptr;
    }
    g_vision_used_once = false;
}

void maybe_release_idle_mtmd_locked() {
    if (g_mtmd == nullptr || !g_vision_used_once) {
        return;
    }
    const auto idleSec = std::chrono::duration_cast<std::chrono::seconds>(
            std::chrono::steady_clock::now() - g_last_vision_use).count();
    if (idleSec >= kVisionIdleReleaseSec) {
        release_mtmd_locked("60s without vision turn");
    }
}

void stop_vault_writer_locked();

void unload_locked() {
    stop_vault_writer_locked();
    release_mtmd_locked("unload");
    if (g_nexus_guard) {
        nexus_guard_free(g_nexus_guard);
        g_nexus_guard = nullptr;
    }
    g_tmpls.reset();
    if (g_ctx) {
        llama_detach_threadpool(g_ctx);
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_tp_batch) {
        ggml_threadpool_free(g_tp_batch);
        g_tp_batch = nullptr;
    }
    if (g_tp_decode) {
        ggml_threadpool_free(g_tp_decode);
        g_tp_decode = nullptr;
    }
    if (g_model) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    if (g_model_fp) {
        std::fclose(g_model_fp);
        g_model_fp = nullptr;
    }
    g_n_rs_seq = 0;
    g_has_vision = false;
    g_mmproj_path.clear();
    g_cached_tokens.clear();
    g_sys_snapshots.clear();
    g_turn_snapshot.clear();
    g_model_desc.clear();
    g_model_id_hint.clear();
    g_model_hash = 0;
}

bool ensure_mtmd_loaded_locked() {
    if (g_mtmd != nullptr) {
        return g_has_vision;
    }
    if (!g_model || !g_ctx || g_mmproj_path.empty()) {
        return false;
    }
    mtmd_context_params vparams = mtmd_context_params_default();
    vparams.use_gpu = false;
    vparams.n_threads = g_n_threads_batch;
    vparams.flash_attn_type = g_flash_attn_type;
    vparams.warmup = false;
    vparams.image_min_tokens = 48;
    vparams.image_max_tokens = 384; // sharper OCR/UI readability with fast mobile ViT prefill

    auto mem = mtmd_get_memory_usage(g_mmproj_path.c_str(), vparams);
    const int n_ubatch = static_cast<int>(llama_n_ubatch(g_ctx));
    if (mem.use_non_causal && mem.image_max_tokens > n_ubatch) {
        vparams.image_max_tokens = n_ubatch;
        vparams.image_min_tokens = std::min(vparams.image_min_tokens, n_ubatch);
    }

    LOGI("Lazy-loading Vision mmproj (thr=%d, max_tok=%d): %s",
         vparams.n_threads, vparams.image_max_tokens, g_mmproj_path.c_str());
    g_mtmd = mtmd_init_from_file(g_mmproj_path.c_str(), g_model, vparams);
    if (!g_mtmd) {
        LOGW("Vision mmproj failed to load (%s), continuing text-only", g_mmproj_path.c_str());
        g_has_vision = false;
        return false;
    }
    g_has_vision = mtmd_support_vision(g_mtmd);
    if (g_has_vision) {
        g_last_vision_use = std::chrono::steady_clock::now();
        g_vision_used_once = true;
    }
    LOGI("Vision mmproj ready=%d", g_has_vision ? 1 : 0);
    return g_has_vision;
}

bool decode_tokens(llama_context * ctx, common_batch & batch, const llama_tokens & tokens,
                   size_t offset, size_t count, llama_pos start_pos, int n_batch, bool logits_last) {
    for (size_t i = 0; i < count; i += static_cast<size_t>(n_batch)) {
        if (g_cancel.load(std::memory_order_relaxed)) {
            return false;
        }
        const size_t cur = std::min(count - i, static_cast<size_t>(n_batch));
        batch.clear();
        for (size_t j = 0; j < cur; ++j) {
            const bool want_logit = logits_last && (i + j == count - 1);
            batch.add(tokens[offset + i + j], start_pos + static_cast<llama_pos>(i + j), 0, want_logit);
        }
        const int rc = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get());
        if (rc != 0) {
            set_last_error(g_cancel.load() ? "Cancelled" : ("llama_process decode failed rc=" + std::to_string(rc)));
            return false;
        }
    }
    return true;
}

bool ends_with(const std::string & s, const std::string & suffix) {
    return s.size() >= suffix.size() &&
           s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

std::string format_messages_prompt(
        const std::string & systemPrompt,
        const std::vector<std::pair<std::string, std::string>> & historyTurns,
        const std::string & userPrompt,
        bool enableThinking,
        bool matchLiveCache = false,
        llama_tokens * outTokens = nullptr) {
    std::string formattedPrompt;
    std::vector<common_chat_msg> msgs;
    if (!systemPrompt.empty()) {
        common_chat_msg sys;
        sys.role = "system";
        sys.content = systemPrompt;
        msgs.push_back(std::move(sys));
    }
    for (const auto & turn : historyTurns) {
        common_chat_msg hu;
        hu.role = "user";
        hu.content = turn.first;
        msgs.push_back(std::move(hu));
        common_chat_msg ha;
        ha.role = "assistant";
        ha.content = turn.second;
        msgs.push_back(std::move(ha));
    }
    common_chat_msg usr;
    usr.role = "user";
    usr.content = userPrompt;
    msgs.push_back(std::move(usr));

    if (g_tmpls) {
        common_chat_templates_inputs inputs;
        inputs.messages = msgs;
        inputs.add_generation_prompt = true;
        inputs.use_jinja = true;
        inputs.enable_thinking = enableThinking;
        common_chat_params chatParams = common_chat_templates_apply(g_tmpls.get(), inputs);
        formattedPrompt = chatParams.prompt.str();
    } else {
        if (!systemPrompt.empty()) {
            formattedPrompt += "<|im_start|>system\n" + systemPrompt + "<|im_end|>\n";
        }
        for (const auto & turn : historyTurns) {
            formattedPrompt += "<|im_start|>user\n" + turn.first + "<|im_end|>\n";
            formattedPrompt += "<|im_start|>assistant\n" + turn.second + "<|im_end|>\n";
        }
        formattedPrompt += "<|im_start|>user\n" + userPrompt + "<|im_end|>\n<|im_start|>assistant\n";
    }
    if (!enableThinking) {
        const size_t lastAsst = formattedPrompt.rfind("<|im_start|>assistant");
        const bool alreadyClosedThink = lastAsst != std::string::npos
                && formattedPrompt.find("</think>", lastAsst) != std::string::npos;
        if (!alreadyClosedThink && ends_with(formattedPrompt, "<|im_start|>assistant\n")) {
            formattedPrompt += "<think>\n\n</think>\n\n";
        }
    }

    // Qwen3.5 live multi-turn Fast Path 1 alignment: when Turbo mode previously evaluated
    // "<|im_start|>assistant\n<think>\n\n</think>\n\n" on earlier turns, test prefixing
    // historical assistant messages with the same marker and keep whichever matches
    // g_cached_tokens strictly better (leaving all non-Qwen templates untouched).
    static const std::string kAsstOpen = "<|im_start|>assistant\n";
    static const std::string kEmptyThink = "<think>\n\n</think>\n\n";
    static const std::string kGenSuffix = kAsstOpen + kEmptyThink;
    if (matchLiveCache && g_ctx && !enableThinking && !historyTurns.empty() && !g_cached_tokens.empty()
            && ends_with(formattedPrompt, kGenSuffix)) {
        std::string altPrompt;
        altPrompt.reserve(formattedPrompt.size() + historyTurns.size() * kEmptyThink.size());
        size_t pos = 0;
        bool changed = false;
        const size_t bodyEnd = formattedPrompt.size() - kGenSuffix.size();
        while (pos < bodyEnd) {
            const size_t hit = formattedPrompt.find(kAsstOpen, pos);
            if (hit == std::string::npos || hit >= bodyEnd) {
                altPrompt.append(formattedPrompt, pos, formattedPrompt.size() - pos);
                pos = formattedPrompt.size();
                break;
            }
            const size_t after = hit + kAsstOpen.size();
            altPrompt.append(formattedPrompt, pos, after - pos);
            if (after + 7 <= formattedPrompt.size() && formattedPrompt.compare(after, 7, "<think>") != 0) {
                altPrompt.append(kEmptyThink);
                changed = true;
            }
            pos = after;
        }
        if (pos < formattedPrompt.size()) {
            altPrompt.append(formattedPrompt, pos, formattedPrompt.size() - pos);
        }
        if (changed) {
            llama_tokens baseToks = common_tokenize(g_ctx, formattedPrompt, true, true);
            llama_tokens altToks = common_tokenize(g_ctx, altPrompt, true, true);
            auto common_prefix_len = [](const llama_tokens & a, const llama_tokens & b) -> size_t {
                size_t k = 0;
                const size_t lim = std::min(a.size(), b.size());
                while (k < lim && a[k] == b[k]) ++k;
                return k;
            };
            const size_t baseCommon = common_prefix_len(g_cached_tokens, baseToks);
            const size_t altCommon = common_prefix_len(g_cached_tokens, altToks);
            const bool altExact = (altCommon == g_cached_tokens.size() && altCommon < altToks.size());
            const bool baseExact = (baseCommon == g_cached_tokens.size() && baseCommon < baseToks.size());
            if ((altExact && !baseExact) || (altExact == baseExact && altCommon > baseCommon)) {
                if (outTokens) *outTokens = std::move(altToks);
                return altPrompt;
            }
            if (outTokens) *outTokens = std::move(baseToks);
        }
    }
    return formattedPrompt;
}

// Compute the exact chat-template-rendered prefix string before the final user message,
// trimmed cleanly to the last turn-end marker so BPE token boundaries match 100% across turns.
std::string extract_prefix_before_user_turn(
        const std::string & systemPrompt,
        const std::vector<std::pair<std::string, std::string>> & historyTurns) {
    if (systemPrompt.empty() && historyTurns.empty()) {
        return "";
    }
    const std::string pA = format_messages_prompt(systemPrompt, historyTurns, "__COLGRAM_A__", false);
    const std::string pB = format_messages_prompt(systemPrompt, historyTurns, "__COLGRAM_B__", false);
    size_t common = 0;
    const size_t lim = std::min(pA.size(), pB.size());
    while (common < lim && pA[common] == pB[common]) {
        ++common;
    }
    std::string pref = pA.substr(0, common);
    // Align cleanly right after the last turn-closing special delimiter (e.g. "<|im_end|>\n").
    static const char * kTurnEnds[] = {"<|im_end|>\n", "<|eot_id|>", "<end_of_turn>\n", "</s>"};
    size_t bestCut = 0;
    for (const char * marker : kTurnEnds) {
        const size_t mlen = std::strlen(marker);
        const size_t pos = pref.rfind(marker);
        if (pos != std::string::npos && pos + mlen > bestCut) {
            bestCut = pos + mlen;
        }
    }
    return bestCut > 0 ? pref.substr(0, bestCut) : "";
}

size_t compute_matching_prefix_len(const llama_tokens & promptTokens, const std::string & prefixStr) {
    if (!g_ctx || prefixStr.empty()) return 0;
    llama_tokens prefToks = common_tokenize(g_ctx, prefixStr, true, true);
    if (prefToks.empty() || prefToks.size() >= promptTokens.size()) return 0;
    if (std::equal(prefToks.begin(), prefToks.end(), promptTokens.begin())) {
        return prefToks.size();
    }
    return 0;
}

size_t max_sys_snapshot_slots() {
    return (get_total_ram_mb() >= 4000ULL) ? 2u : 1u;
}

size_t best_sys_snapshot_tokens_locked() {
    size_t best = 0u;
    for (const auto & s : g_sys_snapshots) {
        if (!s.state.empty() && s.tokens.size() > best) {
            best = s.tokens.size();
        }
    }
    return best;
}

const PrefixSnapshot * find_exact_sys_snapshot_locked(const llama_tokens & tokens) {
    for (auto it = g_sys_snapshots.begin(); it != g_sys_snapshots.end(); ++it) {
        if (!it->state.empty() && it->tokens == tokens) {
            if (std::next(it) != g_sys_snapshots.end()) {
                PrefixSnapshot hit = std::move(*it);
                g_sys_snapshots.erase(it);
                g_sys_snapshots.push_back(std::move(hit));
                return &g_sys_snapshots.back();
            }
            return &(*it);
        }
    }
    return nullptr;
}

const PrefixSnapshot * find_best_prefix_sys_snapshot_locked(const llama_tokens & promptTokens) {
    size_t bestIdx = g_sys_snapshots.size();
    size_t bestLen = 0u;
    for (size_t i = 0; i < g_sys_snapshots.size(); ++i) {
        if (g_sys_snapshots[i].matches_strict_prefix(promptTokens)
                && g_sys_snapshots[i].tokens.size() > bestLen) {
            bestLen = g_sys_snapshots[i].tokens.size();
            bestIdx = i;
        }
    }
    if (bestIdx == g_sys_snapshots.size()) {
        return nullptr;
    }
    if (bestIdx + 1u != g_sys_snapshots.size()) {
        PrefixSnapshot hit = std::move(g_sys_snapshots[bestIdx]);
        g_sys_snapshots.erase(g_sys_snapshots.begin() + static_cast<ptrdiff_t>(bestIdx));
        g_sys_snapshots.push_back(std::move(hit));
        return &g_sys_snapshots.back();
    }
    return &g_sys_snapshots[bestIdx];
}

void save_snapshot_locked(PrefixSnapshot & dst, const llama_tokens & tokens, size_t prefixLen) {
    if (!g_ctx || prefixLen == 0 || prefixLen > tokens.size()) return;
    if (dst.tokens.size() == prefixLen
            && !dst.state.empty()
            && std::equal(dst.tokens.begin(), dst.tokens.end(), tokens.begin())) {
        return;
    }
    const uint64_t ramMb = get_total_ram_mb();
    const size_t maxSnapBytes = (ramMb >= 4000ULL) ? (64ULL * 1024ULL * 1024ULL) : (32ULL * 1024ULL * 1024ULL);
    const size_t stateSize = llama_state_seq_get_size(g_ctx, 0);
    if (stateSize == 0 || stateSize > maxSnapBytes) {
        return;
    }
    std::vector<uint8_t> buf(stateSize);
    const size_t written = llama_state_seq_get_data(g_ctx, buf.data(), buf.size(), 0);
    if (written == 0) {
        return;
    }
    buf.resize(written);
    dst.tokens.assign(tokens.begin(), tokens.begin() + static_cast<ptrdiff_t>(prefixLen));
    dst.state.swap(buf);
}

void save_sys_snapshot_locked(const llama_tokens & tokens, size_t prefixLen) {
    if (!g_ctx || prefixLen == 0 || prefixLen > tokens.size()) return;
    for (auto it = g_sys_snapshots.begin(); it != g_sys_snapshots.end(); ++it) {
        if (it->tokens.size() == prefixLen
                && !it->state.empty()
                && std::equal(it->tokens.begin(), it->tokens.end(), tokens.begin())) {
            if (std::next(it) != g_sys_snapshots.end()) {
                PrefixSnapshot hit = std::move(*it);
                g_sys_snapshots.erase(it);
                g_sys_snapshots.push_back(std::move(hit));
            }
            return;
        }
    }
    PrefixSnapshot snap;
    save_snapshot_locked(snap, tokens, prefixLen);
    if (snap.state.empty()) {
        return;
    }
    g_sys_snapshots.push_back(std::move(snap));
    const size_t maxSlots = max_sys_snapshot_slots();
    while (g_sys_snapshots.size() > maxSlots) {
        g_sys_snapshots.erase(g_sys_snapshots.begin());
    }
}

bool restore_snapshot_locked(llama_memory_t mem, const PrefixSnapshot & snap) {
    if (!g_ctx || snap.tokens.empty() || snap.state.empty()) return false;
    llama_memory_clear(mem, true);
    const size_t read = llama_state_seq_set_data(g_ctx, snap.state.data(), snap.state.size(), 0);
    if (read == 0) {
        llama_memory_clear(mem, true);
        return false;
    }
    return true;
}

std::string vault_file_path(const std::string & vaultKey) {
    return g_nexus_vault_dir + "/kv_" + vaultKey + ".nxkv";
}

uint64_t prune_vault_lru_dir(const std::string & vaultDir, uint64_t maxVaultBytes) {
    if (vaultDir.empty()) {
        return 0;
    }
    DIR * dp = ::opendir(vaultDir.c_str());
    if (!dp) {
        return 0;
    }
    struct VaultEntry {
        std::string path;
        uint64_t size = 0;
        time_t mtime = 0;
    };
    std::vector<VaultEntry> entries;
    uint64_t totalBytes = 0;
    const time_t nowSec = ::time(nullptr);
    struct dirent * ent = nullptr;
    while ((ent = ::readdir(dp)) != nullptr) {
        const std::string name(ent->d_name);
        if (name == "." || name == "..") continue;
        const std::string full = vaultDir + "/" + name;
        struct stat st{};
        if (::stat(full.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) continue;
        if (name.size() > 4 && name.compare(name.size() - 4, 4, ".tmp") == 0) {
            if (nowSec > st.st_mtime && (nowSec - st.st_mtime) > 60) {
                ::unlink(full.c_str());
            }
            continue;
        }
        if (name.rfind("kv_", 0) == 0 && name.size() > 5 && name.compare(name.size() - 5, 5, ".nxkv") == 0) {
            const uint64_t fsz = static_cast<uint64_t>(std::max<off_t>(0, st.st_size));
            bool staleVersion = (fsz < sizeof(NxkvHeader));
            if (!staleVersion) {
                std::FILE * hfp = std::fopen(full.c_str(), "rb");
                if (hfp) {
                    NxkvHeader hdr{};
                    if (std::fread(&hdr, sizeof(hdr), 1, hfp) != 1
                            || std::memcmp(hdr.magic, "NXKV", 4) != 0
                            || hdr.version != kNxkvVersion) {
                        staleVersion = true;
                    }
                    std::fclose(hfp);
                }
            }
            if (staleVersion) {
                ::unlink(full.c_str());
                continue;
            }
            entries.push_back({full, fsz, st.st_mtime});
            totalBytes += fsz;
        }
    }
    ::closedir(dp);

    if (totalBytes > maxVaultBytes) {
        std::sort(entries.begin(), entries.end(), [](const VaultEntry & a, const VaultEntry & b) {
            return a.mtime < b.mtime;
        });
        for (const auto & e : entries) {
            if (totalBytes <= maxVaultBytes) break;
            if (::unlink(e.path.c_str()) == 0) {
                totalBytes = (totalBytes > e.size) ? (totalBytes - e.size) : 0;
            }
        }
    }
    return totalBytes;
}

void prune_vault_lru_locked() {
    g_vault_bytes_on_disk.store(
            prune_vault_lru_dir(g_nexus_vault_dir, g_nexus_max_vault_bytes),
            std::memory_order_relaxed);
}

void write_vault_job_raw(const VaultWriteJob & job) {
    if (job.vaultDir.empty() || job.vaultKey.empty() || job.tokens.empty() || job.rawState.empty()) {
        return;
    }
    if (!ensure_dir_recursive(job.vaultDir)) {
        return;
    }
    NxkvHeader hdr{};
    std::memcpy(hdr.magic, "NXKV", 4);
    hdr.version = kNxkvVersion;
    hdr.model_hash = job.modelHash;
    hdr.n_ctx = job.nCtx;
    hdr.kv_type = job.kvBits;
    hdr.codec = kNxkvCodecRaw;
    hdr.reserved = 0u;
    hdr.raw_bytes = static_cast<uint64_t>(job.rawState.size());
    hdr.comp_bytes = static_cast<uint64_t>(job.rawState.size());
    hdr.crc32 = compute_crc32_ieee(job.rawState.data(), job.rawState.size());
    hdr.token_count = static_cast<uint32_t>(job.tokens.size());

    const std::string finalPath = job.vaultDir + "/kv_" + job.vaultKey + ".nxkv";
    const std::string tmpPath = finalPath + ".tmp";
    std::FILE * fp = std::fopen(tmpPath.c_str(), "wb");
    if (!fp) {
        return;
    }
    bool writeOk = std::fwrite(&hdr, sizeof(hdr), 1, fp) == 1
            && std::fwrite(job.tokens.data(), sizeof(llama_token), job.tokens.size(), fp) == job.tokens.size()
            && std::fwrite(job.rawState.data(), 1, job.rawState.size(), fp) == job.rawState.size();
    if (writeOk) {
        writeOk = (std::fflush(fp) == 0);
    }
    const int closeRc = std::fclose(fp);
    if (!writeOk || closeRc != 0) {
        ::unlink(tmpPath.c_str());
        return;
    }
    if (::rename(tmpPath.c_str(), finalPath.c_str()) != 0) {
        ::unlink(tmpPath.c_str());
        return;
    }

    g_vault_saves.fetch_add(1, std::memory_order_relaxed);
    g_vault_last_raw_bytes.store(hdr.raw_bytes, std::memory_order_relaxed);
    g_vault_last_comp_bytes.store(hdr.comp_bytes, std::memory_order_relaxed);
    g_vault_bytes_on_disk.store(
            prune_vault_lru_dir(job.vaultDir, job.maxVaultBytes),
            std::memory_order_relaxed);
    LOGI("NEXUS vault async saved key=%s tok=%zu raw=%lluKB codec=%u",
         job.vaultKey.c_str(), job.tokens.size(),
         static_cast<unsigned long long>(hdr.raw_bytes / 1024ULL),
         hdr.codec);
}

void vault_writer_loop() {
    while (true) {
        VaultWriteJob job;
        {
            std::unique_lock<std::mutex> lock(g_vault_mutex);
            g_vault_cv.wait(lock, []() {
                return g_vault_stop || g_vault_has_pending;
            });
            if (g_vault_stop && !g_vault_has_pending) {
                return;
            }
            if (!g_vault_has_pending) {
                continue;
            }
            job = std::move(g_vault_pending_job);
            g_vault_pending_job = VaultWriteJob{};
            g_vault_has_pending = false;
        }
        write_vault_job_raw(job);
    }
}

void stop_vault_writer_locked() {
    std::thread toJoin;
    VaultWriteJob discarded;
    {
        std::lock_guard<std::mutex> vlock(g_vault_mutex);
        g_vault_stop = true;
        g_vault_has_pending = false;
        discarded = std::move(g_vault_pending_job);
        g_vault_pending_job = VaultWriteJob{};
        if (g_vault_writer_thread.joinable()) {
            toJoin = std::move(g_vault_writer_thread);
        }
    }
    g_vault_cv.notify_all();
    if (toJoin.joinable()) {
        toJoin.join();
    }
    {
        std::lock_guard<std::mutex> vlock(g_vault_mutex);
        g_vault_stop = false;
    }
}

void clear_vault_locked() {
    if (g_nexus_vault_dir.empty()) {
        g_vault_bytes_on_disk.store(0, std::memory_order_relaxed);
        return;
    }
    DIR * dp = ::opendir(g_nexus_vault_dir.c_str());
    if (!dp) {
        g_vault_bytes_on_disk.store(0, std::memory_order_relaxed);
        return;
    }
    struct dirent * ent = nullptr;
    while ((ent = ::readdir(dp)) != nullptr) {
        const std::string name(ent->d_name);
        if (name == "." || name == "..") continue;
        if (name.rfind("kv_", 0) == 0 || (name.size() > 4 && name.compare(name.size() - 4, 4, ".tmp") == 0)) {
            const std::string full = g_nexus_vault_dir + "/" + name;
            ::unlink(full.c_str());
        }
    }
    ::closedir(dp);
    g_vault_bytes_on_disk.store(0, std::memory_order_relaxed);
    g_vault_last_raw_bytes.store(0, std::memory_order_relaxed);
    g_vault_last_comp_bytes.store(0, std::memory_order_relaxed);
}

bool enqueue_vault_save_locked(
        const std::string & vaultKey,
        const llama_tokens & tokens,
        size_t prefixLen,
        const std::vector<uint8_t> * preCapturedState = nullptr) {
    if (!g_nexus_disk_vault_enabled || g_nexus_vault_dir.empty() || !g_ctx || prefixLen == 0 || prefixLen > tokens.size()) {
        return false;
    }
    if (g_nexus_max_vault_bytes < 1024ULL * 1024ULL) {
        return false;
    }
    const size_t maxVaultItemBytes = std::min<size_t>(128ULL * 1024ULL * 1024ULL, static_cast<size_t>(g_nexus_max_vault_bytes));
    std::vector<uint8_t> rawBuf;
    if (preCapturedState != nullptr && !preCapturedState->empty()) {
        if (preCapturedState->size() > maxVaultItemBytes) {
            return false;
        }
        rawBuf = *preCapturedState;
    } else {
        const size_t stateSize = llama_state_seq_get_size(g_ctx, 0);
        if (stateSize == 0 || stateSize > maxVaultItemBytes) {
            return false;
        }
        rawBuf.resize(stateSize);
        const size_t written = llama_state_seq_get_data(g_ctx, rawBuf.data(), rawBuf.size(), 0);
        if (written == 0) {
            return false;
        }
        rawBuf.resize(written);
    }

    VaultWriteJob job;
    job.vaultDir = g_nexus_vault_dir;
    job.vaultKey = vaultKey;
    job.modelHash = g_model_hash;
    job.nCtx = static_cast<uint32_t>(g_n_ctx);
    job.kvBits = static_cast<uint32_t>(g_kv_quant_bits);
    job.maxVaultBytes = g_nexus_max_vault_bytes;
    job.tokens.assign(tokens.begin(), tokens.begin() + static_cast<ptrdiff_t>(prefixLen));
    job.rawState = std::move(rawBuf);

    {
        std::lock_guard<std::mutex> vlock(g_vault_mutex);
        g_vault_stop = false;
        if (!g_vault_writer_thread.joinable()) {
            g_vault_writer_thread = std::thread(vault_writer_loop);
        }
        // Coalesce: latest pending job replaces any older unsaved job.
        g_vault_pending_job = std::move(job);
        g_vault_has_pending = true;
    }
    g_vault_cv.notify_one();
    return true;
}

size_t try_restore_state_from_vault_locked(
        llama_memory_t mem,
        const std::string & vaultKey,
        const llama_tokens & promptTokens) {
    if (!g_nexus_disk_vault_enabled || g_nexus_vault_dir.empty() || !g_ctx || promptTokens.empty()) {
        return 0;
    }
    const std::string path = vault_file_path(vaultKey);
    struct stat st{};
    if (::stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) {
        return 0;
    }
    const uint64_t fileSize = static_cast<uint64_t>(std::max<off_t>(0, st.st_size));
    if (fileSize < sizeof(NxkvHeader)) {
        ::unlink(path.c_str());
        return 0;
    }
    std::FILE * fp = std::fopen(path.c_str(), "rb");
    if (!fp) {
        return 0;
    }
    NxkvHeader hdr{};
    if (std::fread(&hdr, sizeof(hdr), 1, fp) != 1) {
        std::fclose(fp);
        return 0;
    }
    if (std::memcmp(hdr.magic, "NXKV", 4) != 0 || hdr.version != kNxkvVersion) {
        std::fclose(fp);
        ::unlink(path.c_str());
        return 0;
    }
    const bool hdrValid = hdr.model_hash == g_model_hash
            && hdr.n_ctx == static_cast<uint32_t>(g_n_ctx)
            && hdr.kv_type == static_cast<uint32_t>(g_kv_quant_bits)
            && hdr.codec == kNxkvCodecRaw
            && hdr.token_count > 0u
            && hdr.token_count < promptTokens.size()
            && hdr.raw_bytes > 0ULL
            && hdr.raw_bytes <= (192ULL * 1024ULL * 1024ULL)
            && hdr.comp_bytes == hdr.raw_bytes;
    const uint64_t expectedFileSize = sizeof(NxkvHeader)
            + static_cast<uint64_t>(hdr.token_count) * sizeof(llama_token)
            + hdr.comp_bytes;
    if (!hdrValid || expectedFileSize != fileSize) {
        std::fclose(fp);
        return 0;
    }

    llama_tokens savedTokens(hdr.token_count);
    if (std::fread(savedTokens.data(), sizeof(llama_token), hdr.token_count, fp) != hdr.token_count) {
        std::fclose(fp);
        return 0;
    }
    // Reject non-matching session prefixes before reading payload bytes.
    if (!std::equal(savedTokens.begin(), savedTokens.end(), promptTokens.begin())) {
        std::fclose(fp);
        return 0;
    }

    std::vector<uint8_t> rawBuf(static_cast<size_t>(hdr.raw_bytes));
    if (std::fread(rawBuf.data(), 1, rawBuf.size(), fp) != rawBuf.size()) {
        std::fclose(fp);
        return 0;
    }
    std::fclose(fp);

    if (compute_crc32_ieee(rawBuf.data(), rawBuf.size()) != hdr.crc32) {
        LOGW("NEXUS vault CRC32 mismatch key=%s; discarding corrupt entry", vaultKey.c_str());
        ::unlink(path.c_str());
        return 0;
    }

    llama_memory_clear(mem, true);
    const size_t read = llama_state_seq_set_data(g_ctx, rawBuf.data(), static_cast<size_t>(hdr.raw_bytes), 0);
    if (read == 0) {
        llama_memory_clear(mem, true);
        return 0;
    }
    ::utimes(path.c_str(), nullptr);
    g_cached_tokens = savedTokens;
    g_vault_hits.fetch_add(1, std::memory_order_relaxed);
    LOGI("NEXUS vault hit key=%s tok=%zu raw=%lluKB codec=%u",
         vaultKey.c_str(), savedTokens.size(),
         static_cast<unsigned long long>(hdr.raw_bytes / 1024ULL),
         hdr.codec);
    return savedTokens.size();
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetSystemInfo(JNIEnv * env, jclass /*clazz*/) {
    try {
        ensure_backend_initialized();
        const char * info = llama_print_system_info();
        return utf8_to_jstring(env, info ? std::string(info) : std::string("llama.cpp"));
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeGetSystemInfo exception: ") + e.what());
        return utf8_to_jstring(env, "llama.cpp");
    } catch (...) {
        set_last_error("nativeGetSystemInfo unknown exception");
        return utf8_to_jstring(env, "llama.cpp");
    }
}

static llama_model_params make_default_mmap_model_params() {
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP;
    mparams.check_tensors = false;
    mparams.use_extra_bufts = false;
    return mparams;
}

static jint finish_model_init_locked(
        const std::string & mmprojPath,
        jint nCtx,
        jint nThreads,
        jint kvQuantBits,
        jboolean flashAttn,
        std::chrono::steady_clock::time_point tLoad0) {
    g_topology = detect_cpu_topology(static_cast<int>(nThreads));
    const int decodeThreads = g_topology.decode_threads;
    const int batchThreads = g_topology.batch_threads;

    const int32_t trainCtx = llama_model_n_ctx_train(g_model);
    int requestedCtx = nCtx >= 512 ? static_cast<int>(nCtx) : 2048;
    if (trainCtx > 0 && requestedCtx > trainCtx) {
        requestedCtx = trainCtx;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(requestedCtx);
    cparams.n_batch = 512;
    cparams.n_ubatch = 512;
    cparams.n_threads = decodeThreads;
    cparams.n_threads_batch = batchThreads;
    cparams.flash_attn_type = flashAttn ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_DISABLED;
    g_flash_attn_type = cparams.flash_attn_type;

    if (kvQuantBits == 4) {
        cparams.type_k = GGML_TYPE_Q4_0;
        cparams.type_v = GGML_TYPE_Q4_0;
    } else if (kvQuantBits == 16) {
        cparams.type_k = GGML_TYPE_F16;
        cparams.type_v = GGML_TYPE_F16;
    } else {
        // Default Q8_0 KV cache cuts LPDDR4X attention bandwidth in half with lossless quality.
        cparams.type_k = GGML_TYPE_Q8_0;
        cparams.type_v = GGML_TYPE_Q8_0;
    }
    cparams.abort_callback = colgram_abort_cb;
    cparams.abort_callback_data = nullptr;
    cparams.no_perf = true;
    const uint64_t ramMb = get_total_ram_mb();
    cparams.n_rs_seq = (g_nexus_sam_enabled && decodeThreads >= 4 && ramMb >= 6000ULL) ? 4u : 0u;
    g_kv_quant_bits = (kvQuantBits == 4 || kvQuantBits == 16) ? static_cast<int>(kvQuantBits) : 8;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (!g_ctx) {
        set_last_error("Failed to initialize llama_context (try lower context or smaller quant)");
        unload_locked();
        return -3;
    }
    g_n_rs_seq = llama_n_rs_seq(g_ctx);
    if (g_nexus_guard) {
        nexus_guard_free(g_nexus_guard);
    }
    g_nexus_guard = nexus_guard_create(6, 5, 4, 28, 4);

    // Create persistent native ggml threadpools:
    // - g_tp_decode: strictly pinned 1-to-1 to big performance cores at NORMAL priority (Android-safe, zero EPERM!)
    // - g_tp_batch: multi-core prompt prefill pool (paused to 0% CPU during single-token decode & idle!)
    {
        struct ggml_threadpool_params tpp_dec = ggml_threadpool_params_default(decodeThreads);
        tpp_dec.prio = GGML_SCHED_PRIO_NORMAL;
        tpp_dec.poll = 25;
        tpp_dec.paused = true;
        if (g_topology.pin_decode_big) {
            std::memset(tpp_dec.cpumask, 0, sizeof(tpp_dec.cpumask));
            for (int k = 0; k < decodeThreads && k < static_cast<int>(g_topology.big_cores.size()); ++k) {
                const int cid = g_topology.big_cores[k];
                if (cid >= 0 && cid < GGML_MAX_N_THREADS) {
                    tpp_dec.cpumask[cid] = true;
                }
            }
            tpp_dec.strict_cpu = true;
        }
        g_tp_decode = ggml_threadpool_new(&tpp_dec);

        if (batchThreads != decodeThreads) {
            struct ggml_threadpool_params tpp_bat = ggml_threadpool_params_default(batchThreads);
            tpp_bat.prio = GGML_SCHED_PRIO_NORMAL;
            tpp_bat.poll = 10;
            tpp_bat.paused = true;
            tpp_bat.strict_cpu = false;
            g_tp_batch = ggml_threadpool_new(&tpp_bat);
        }
        if (g_tp_decode) {
            llama_attach_threadpool(g_ctx, g_tp_decode, g_tp_batch ? g_tp_batch : g_tp_decode);
        }
    }
    ThreadpoolPauseGuard initPauseGuard;

    g_n_ctx = static_cast<int>(llama_n_ctx(g_ctx));
    g_n_batch = static_cast<int>(cparams.n_batch);
    g_n_threads = decodeThreads;
    g_n_threads_batch = batchThreads;
    g_tmpls = common_chat_templates_init(g_model, "");

    char desc[256] = {};
    llama_model_desc(g_model, desc, sizeof(desc));
    g_model_desc = desc;

    const uint64_t mSize = llama_model_size(g_model);
    const uint64_t mParams = llama_model_n_params(g_model);
    uint64_t h = fnv1a_64(g_model_id_hint.data(), g_model_id_hint.size());
    h = fnv1a_64(g_model_desc.data(), g_model_desc.size(), h);
    h = fnv1a_64(&mSize, sizeof(mSize), h);
    h = fnv1a_64(&mParams, sizeof(mParams), h);
    g_model_hash = h;

    // Lazy-load Vision mmproj on first photo/video turn so text turns initialize fast & stay light on RAM.
    g_mmproj_path = mmprojPath;
    g_has_vision = !mmprojPath.empty();

    std::ostringstream bigList;
    for (size_t i = 0; i < g_topology.big_cores.size(); ++i) {
        if (i > 0) bigList << ',';
        bigList << g_topology.big_cores[i];
    }
    const double loadMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tLoad0).count();
    LOGI("Initialized model=%s ctx=%d batch=%d/%d rs_seq=%u decode_thr=%d batch_thr=%d big=[%s] pin=%d src=%s kv=Q%d flash=%d vision=%d(lazy) isa=%s load_ms=%.1f",
         g_model_desc.c_str(), g_n_ctx, g_n_batch, static_cast<int>(cparams.n_ubatch), g_n_rs_seq,
         g_n_threads, g_n_threads_batch, bigList.str().c_str(), g_topology.pin_decode_big ? 1 : 0,
         g_topology.source.c_str(), g_kv_quant_bits,
         flashAttn ? 1 : 0, g_has_vision ? 1 : 0, nexus_isa_name(), loadMs);
    return 0;
}

static jint native_init_impl(
        JNIEnv * env,
        jstring jModelPath,
        jstring jMmprojPath,
        jint nCtx,
        jint nThreads,
        jint kvQuantBits,
        jboolean flashAttn) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    ensure_backend_initialized();
    g_cancel.store(false);
    set_last_error("");
    unload_locked();

    const std::string modelPath = jstring_to_std(env, jModelPath);
    const std::string mmprojPath = jstring_to_std(env, jMmprojPath);
    if (modelPath.empty()) {
        set_last_error("Empty GGUF model path");
        return -1;
    }

    llama_model_params mparams = make_default_mmap_model_params();

    const auto tLoad0 = std::chrono::steady_clock::now();
    LOGI("Loading GGUF model (mmap): %s", modelPath.c_str());
    g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
    if (!g_model) {
        set_last_error("Failed to load GGUF model: " + modelPath);
        return -2;
    }
    g_model_id_hint = modelPath;

    return finish_model_init_locked(mmprojPath, nCtx, nThreads, kvQuantBits, flashAttn, tLoad0);
}

static jint native_init_from_fd_impl(
        JNIEnv * env,
        jint fd,
        jlong offset,
        jlong length,
        jstring jMmprojPath,
        jint nCtx,
        jint nThreads,
        jint kvQuantBits,
        jboolean flashAttn) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    ensure_backend_initialized();
    g_cancel.store(false);
    set_last_error("");
    unload_locked();

    if (fd < 0 || offset < 0 || length <= 0) {
        set_last_error("Invalid APK GGUF asset descriptor parameters");
        return -1;
    }
    if ((static_cast<uint64_t>(offset) % 32ULL) != 0ULL) {
        set_last_error("APK GGUF offset is not 32-byte aligned for zero-copy mmap");
        return -4;
    }

    const int dupFd = dup(static_cast<int>(fd));
    if (dupFd < 0) {
        set_last_error(std::string("dup(fd) failed: ") + std::strerror(errno));
        return -1;
    }
    std::FILE * fp = fdopen(dupFd, "rb");
    if (!fp) {
        const int err = errno;
        close(dupFd);
        set_last_error(std::string("fdopen(dupFd) failed: ") + std::strerror(err));
        return -1;
    }
    if (fseeko(fp, static_cast<off_t>(offset), SEEK_SET) != 0) {
        const int err = errno;
        std::fclose(fp);
        set_last_error(std::string("fseeko(offset) failed: ") + std::strerror(err));
        return -1;
    }

    g_model_fp = fp;
    const std::string mmprojPath = jstring_to_std(env, jMmprojPath);
    llama_model_params mparams = make_default_mmap_model_params();

    const auto tLoad0 = std::chrono::steady_clock::now();
    LOGI("Loading GGUF model directly from FD (mmap, offset=%lld, length=%lld)",
         static_cast<long long>(offset), static_cast<long long>(length));
    g_model = llama_model_load_from_file_ptr(g_model_fp, mparams);
    if (!g_model) {
        unload_locked();
        set_last_error("Failed to load GGUF model directly from APK asset descriptor");
        return -2;
    }
    g_model_id_hint = "fd:" + std::to_string(static_cast<long long>(offset)) + ":" + std::to_string(static_cast<long long>(length));

    return finish_model_init_locked(mmprojPath, nCtx, nThreads, kvQuantBits, flashAttn, tLoad0);
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeConfigureNexus(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring jVaultDir,
        jboolean samEnabled,
        jboolean guardEnabled,
        jboolean diskVaultEnabled,
        jint maxVaultMb) {
    try {
        std::lock_guard<std::mutex> lock(g_engine_mutex);
        g_nexus_vault_dir = jstring_to_std(env, jVaultDir);
        g_nexus_sam_enabled = samEnabled ? true : false;
        g_nexus_guard_enabled = guardEnabled ? true : false;
        g_nexus_disk_vault_enabled = diskVaultEnabled ? true : false;
        const int clampedMb = std::clamp<int>(static_cast<int>(maxVaultMb), 0, 512);
        g_nexus_max_vault_bytes = static_cast<uint64_t>(clampedMb) * 1024ULL * 1024ULL;
        if (g_nexus_disk_vault_enabled && !g_nexus_vault_dir.empty()) {
            ensure_dir_recursive(g_nexus_vault_dir);
            prune_vault_lru_locked();
        }
        LOGI("NEXUS configured: isa=%s sam=%d(rs=%u) guard=%d vault=%d max=%dMB dir=%s",
             nexus_isa_name(),
             g_nexus_sam_enabled ? 1 : 0,
             g_n_rs_seq,
             g_nexus_guard_enabled ? 1 : 0,
             g_nexus_disk_vault_enabled ? 1 : 0,
             clampedMb,
             g_nexus_vault_dir.c_str());
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeConfigureNexus exception: ") + e.what());
    } catch (...) {
        set_last_error("nativeConfigureNexus unknown exception");
    }
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeClearNexusVault(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        std::lock_guard<std::mutex> lock(g_engine_mutex);
        stop_vault_writer_locked();
        clear_vault_locked();
        g_turn_snapshot.clear();
        LOGI("NEXUS disk context vault cleared");
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeClearNexusVault exception: ") + e.what());
    } catch (...) {
        set_last_error("nativeClearNexusVault unknown exception");
    }
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetNexusStats(JNIEnv * env, jclass /*clazz*/) {
    try {
        std::lock_guard<std::mutex> lock(g_engine_mutex);
        const double samPct = (g_sam_drafted_tokens > 0ULL)
                ? (100.0 * static_cast<double>(g_sam_accepted_tokens) / static_cast<double>(g_sam_drafted_tokens))
                : 0.0;
        const double vaultMb = static_cast<double>(g_vault_bytes_on_disk.load(std::memory_order_relaxed)) / (1024.0 * 1024.0);
        std::ostringstream ss;
        ss << std::fixed << std::setprecision(1)
           << "ISA=" << nexus_isa_name()
           << " | SAM=" << (g_nexus_sam_enabled ? "1" : "0")
           << " " << g_sam_accepted_tokens << "/" << g_sam_drafted_tokens
           << " (" << samPct << "%)"
           << " | Guard=" << (g_nexus_guard_enabled ? "1" : "0")
           << " trig=" << g_nexus_guard_triggers
           << " | Vault=" << (g_nexus_disk_vault_enabled ? "1" : "0")
           << " hits=" << g_vault_hits.load(std::memory_order_relaxed)
           << " saves=" << g_vault_saves.load(std::memory_order_relaxed)
           << " " << vaultMb << "MB"
           << " | rs=" << g_n_rs_seq;
        return utf8_to_jstring(env, ss.str());
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeGetNexusStats exception: ") + e.what());
        return utf8_to_jstring(env, "");
    } catch (...) {
        set_last_error("nativeGetNexusStats unknown exception");
        return utf8_to_jstring(env, "");
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeInit(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring jModelPath,
        jstring jMmprojPath,
        jint nCtx,
        jint nThreads,
        jint kvQuantBits,
        jboolean flashAttn) {
    try {
        return native_init_impl(env, jModelPath, jMmprojPath, nCtx, nThreads, kvQuantBits, flashAttn);
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeInit exception: ") + e.what());
        return -99;
    } catch (...) {
        set_last_error("nativeInit unknown exception");
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd(
        JNIEnv * env,
        jclass /*clazz*/,
        jint fd,
        jlong offset,
        jlong length,
        jstring jMmprojPath,
        jint nCtx,
        jint nThreads,
        jint kvQuantBits,
        jboolean flashAttn) {
    try {
        return native_init_from_fd_impl(env, fd, offset, length, jMmprojPath, nCtx, nThreads, kvQuantBits, flashAttn);
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeInitFromFd exception: ") + e.what());
        return -99;
    } catch (...) {
        set_last_error("nativeInitFromFd unknown exception");
        return -99;
    }
}

static jint native_warmup_impl(JNIEnv * env, jstring jSystemPrompt) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_model || !g_ctx || g_cancel.load(std::memory_order_relaxed)) {
        return 0;
    }
    const std::string systemPrompt = jstring_to_std(env, jSystemPrompt);
    if (systemPrompt.empty()) {
        return 0;
    }
    const std::string sysPrefix = extract_prefix_before_user_turn(systemPrompt, {});
    if (sysPrefix.empty()) {
        return 0;
    }
    llama_tokens sysTokens = common_tokenize(g_ctx, sysPrefix, true, true);
    if (sysTokens.empty() || static_cast<int>(sysTokens.size()) >= g_n_ctx / 2) {
        return 0;
    }
    if (find_exact_sys_snapshot_locked(sysTokens) != nullptr) {
        return static_cast<jint>(sysTokens.size());
    }

    ThreadpoolPauseGuard pauseGuard;
    const auto t0 = std::chrono::steady_clock::now();
    llama_memory_t mem = llama_get_memory(g_ctx);
    llama_memory_clear(mem, true);
    g_cached_tokens.clear();

    common_batch batch(g_ctx);
    if (!decode_tokens(g_ctx, batch, sysTokens, 0, sysTokens.size(), 0, g_n_batch, false)) {
        llama_memory_clear(mem, true);
        g_cached_tokens.clear();
        return -1;
    }
    g_cached_tokens = sysTokens;
    save_sys_snapshot_locked(sysTokens, sysTokens.size());
    const PrefixSnapshot * savedSnap = find_exact_sys_snapshot_locked(sysTokens);
    if (g_nexus_disk_vault_enabled && !g_nexus_vault_dir.empty()) {
        const std::string sysKey = "sys_" + fnv1a_hex(sysPrefix);
        enqueue_vault_save_locked(sysKey, sysTokens, sysTokens.size(), savedSnap ? &savedSnap->state : nullptr);
    }
    const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    LOGI("Warm-up prefilled static system prompt: %zu tok in %.1f ms (snap=%zu KB slots=%zu)",
         sysTokens.size(), ms, (savedSnap ? savedSnap->state.size() : 0u) / 1024, g_sys_snapshots.size());
    return static_cast<jint>(sysTokens.size());
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeWarmUpPrompt(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring jSystemPrompt) {
    try {
        return native_warmup_impl(env, jSystemPrompt);
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeWarmUpPrompt exception: ") + e.what());
        return -99;
    } catch (...) {
        set_last_error("nativeWarmUpPrompt unknown exception");
        return -99;
    }
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetModelInfo(JNIEnv * env, jclass /*clazz*/) {
    try {
        std::lock_guard<std::mutex> lock(g_engine_mutex);
        if (!g_model || !g_ctx) {
            return utf8_to_jstring(env, "");
        }
        std::ostringstream ss;
        ss << g_model_desc
           << " | ctx=" << g_n_ctx
           << " | thr=" << g_n_threads << "/" << g_n_threads_batch
           << (g_topology.pin_decode_big ? "(big)" : "")
           << " | mmap=1"
           << " | flash=" << (g_flash_attn_type == LLAMA_FLASH_ATTN_TYPE_ENABLED ? "1" : "0")
           << " | vision=" << (g_has_vision ? "ready" : "off");
        return utf8_to_jstring(env, ss.str());
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeGetModelInfo exception: ") + e.what());
        return utf8_to_jstring(env, "");
    } catch (...) {
        set_last_error("nativeGetModelInfo unknown exception");
        return utf8_to_jstring(env, "");
    }
}

static jint generate_internal(
        JNIEnv * env,
        jstring jSessionId,
        jstring jSystemPrompt,
        jobjectArray jHistoryPairs,
        jstring jUserPrompt,
        jobjectArray jImagePaths,
        jint maxTokens,
        jint thinkSoftOverride,
        jint thinkHardOverride,
        jfloat temperature,
        jfloat topP,
        jfloat minPOverride,
        jint topKOverride,
        jint repeatPenalty100,
        jfloat presencePenaltyOverride,
        jfloat dryMultiplierOverride,
        jboolean enableThinking,
        jobject jCallback) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_model || !g_ctx) {
        set_last_error("Model is not loaded");
        return -1;
    }

    ThreadpoolPauseGuard pauseGuard;
    NiceBoostGuard niceGuard;
    g_cancel.store(false);
    set_last_error("");

    jmethodID onTokenMethod = nullptr;
    if (jCallback != nullptr) {
        jclass cbClass = env->GetObjectClass(jCallback);
        if (cbClass != nullptr) {
            onTokenMethod = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)Z");
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                onTokenMethod = nullptr;
            }
            env->DeleteLocalRef(cbClass);
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }

    const std::string sessionId = jstring_to_std(env, jSessionId);
    const std::string sessionVaultKey = sessionId.empty() ? "default" : ("s_" + fnv1a_hex(sessionId));
    const std::string systemPrompt = jstring_to_std(env, jSystemPrompt);
    std::string userPrompt = jstring_to_std(env, jUserPrompt);

    std::vector<std::pair<std::string, std::string>> historyTurns;
    if (jHistoryPairs != nullptr) {
        const jsize pairLen = env->GetArrayLength(jHistoryPairs);
        for (jsize i = 0; i + 1 < pairLen; i += 2) {
            jstring jU = static_cast<jstring>(env->GetObjectArrayElement(jHistoryPairs, i));
            jstring jA = static_cast<jstring>(env->GetObjectArrayElement(jHistoryPairs, i + 1));
            std::string uStr = jstring_to_std(env, jU);
            std::string aStr = jstring_to_std(env, jA);
            if (jU) env->DeleteLocalRef(jU);
            if (jA) env->DeleteLocalRef(jA);
            if (!uStr.empty() && !aStr.empty()) {
                historyTurns.emplace_back(std::move(uStr), std::move(aStr));
            }
        }
    }

    std::vector<std::string> imagePaths;
    if (jImagePaths != nullptr) {
        const jsize arrLen = env->GetArrayLength(jImagePaths);
        for (jsize i = 0; i < arrLen; ++i) {
            jstring item = static_cast<jstring>(env->GetObjectArrayElement(jImagePaths, i));
            std::string p = jstring_to_std(env, item);
            if (item) env->DeleteLocalRef(item);
            if (!p.empty()) {
                imagePaths.push_back(std::move(p));
            }
        }
    }

    const bool useVision = !imagePaths.empty() && ensure_mtmd_loaded_locked();
    const std::string marker = mtmd_default_marker();

    std::vector<mtmd_bitmap *> rawBitmaps;
    std::vector<mtmd_helper_video *> rawVideos;
    struct MediaCleanupGuard {
        std::vector<mtmd_bitmap *> & bitmaps;
        std::vector<mtmd_helper_video *> & videos;
        void clear() {
            for (mtmd_bitmap * b : bitmaps) {
                if (b) mtmd_bitmap_free(b);
            }
            bitmaps.clear();
            for (mtmd_helper_video * v : videos) {
                if (v) mtmd_helper_video_free(v);
            }
            videos.clear();
        }
        ~MediaCleanupGuard() {
            clear();
        }
    };
    MediaCleanupGuard mediaGuard{rawBitmaps, rawVideos};
    if (useVision) {
        mtmd_helper_init_opt opt = mtmd_helper_init_opt_default();
        std::string markerPrefix;
        for (const std::string & imgPath : imagePaths) {
            auto w = mtmd_helper_bitmap_init_from_file(g_mtmd, imgPath.c_str(), false, opt);
            if (w.bitmap != nullptr) {
                rawBitmaps.push_back(w.bitmap);
                if (w.video_ctx != nullptr) {
                    rawVideos.push_back(w.video_ctx);
                }
                markerPrefix += marker;
                markerPrefix += "\n";
            }
        }
        if (!rawBitmaps.empty() && userPrompt.find(marker) == std::string::npos) {
            userPrompt = markerPrefix + userPrompt;
        }
    }

    const bool thinkingOn = enableThinking ? true : false;
    llama_tokens preTokenizedPrompt;
    const std::string formattedPrompt = format_messages_prompt(
            systemPrompt, historyTurns, userPrompt, thinkingOn, rawBitmaps.empty(), &preTokenizedPrompt);

    const auto t0 = std::chrono::steady_clock::now();
    llama_pos n_past = 0;
    size_t reusedPrefixTokens = 0;
    size_t evaluatedDeltaTokens = 0;
    llama_memory_t mem = llama_get_memory(g_ctx);
    const bool hadVision = !rawBitmaps.empty();
    llama_tokens promptTokens;
    std::string sysPrefStr;

    if (hadVision) {
        g_last_vision_use = std::chrono::steady_clock::now();
        g_vision_used_once = true;
        g_cached_tokens.clear();
        g_turn_snapshot.clear();
        llama_memory_clear(mem, true);

        std::vector<std::string> segments;
        size_t start = 0;
        size_t found;
        while ((found = formattedPrompt.find(marker, start)) != std::string::npos) {
            segments.push_back(formattedPrompt.substr(start, found - start));
            start = found + marker.size();
        }
        segments.push_back(formattedPrompt.substr(start));

        const size_t nMedia = std::min(rawBitmaps.size(), segments.size() > 0 ? segments.size() - 1 : 0);
        std::vector<mtmd_input_text> texts(segments.size());
        std::vector<mtmd_input_part> parts;
        parts.reserve(segments.size() + nMedia);
        for (size_t i = 0; i < segments.size(); ++i) {
            texts[i] = {segments[i].data(), segments[i].size(), false, true};
            parts.push_back({&texts[i], nullptr});
            if (i < nMedia) {
                parts.push_back({nullptr, rawBitmaps[i]});
            }
        }
        std::vector<const mtmd_input_part *> partPtrs;
        partPtrs.reserve(parts.size());
        for (const auto & p : parts) {
            partPtrs.push_back(&p);
        }

        mtmd_input_chunks * chunks = mtmd_input_chunks_init();
        const int32_t tokRc = mtmd_tokenize_from_parts(g_mtmd, chunks, partPtrs.data(), partPtrs.size(), true);
        mediaGuard.clear();
        if (tokRc != 0) {
            mtmd_input_chunks_free(chunks);
            set_last_error("mtmd_tokenize_from_parts failed rc=" + std::to_string(tokRc));
            return -4;
        }
        const int32_t evalRc = mtmd_helper_eval_chunks(g_mtmd, g_ctx, chunks, 0, 0, g_n_batch, true, &n_past);
        mtmd_input_chunks_free(chunks);
        if (evalRc != 0) {
            set_last_error(g_cancel.load() ? "Cancelled" : ("mtmd_helper_eval_chunks failed rc=" + std::to_string(evalRc)));
            return g_cancel.load() ? -99 : -5;
        }
        evaluatedDeltaTokens = static_cast<size_t>(std::max<llama_pos>(0, n_past));
    } else {
        maybe_release_idle_mtmd_locked();
        mediaGuard.clear();
        promptTokens = preTokenizedPrompt.empty()
                ? common_tokenize(g_ctx, formattedPrompt, true, true)
                : std::move(preTokenizedPrompt);
        if (!systemPrompt.empty()) {
            sysPrefStr = extract_prefix_before_user_turn(systemPrompt, {});
        }
        const int maxPromptTokens = std::max(128, g_n_ctx - std::min(static_cast<int>(maxTokens), g_n_ctx / 2) - 16);
        bool promptTrimmed = false;
        if (static_cast<int>(promptTokens.size()) > maxPromptTokens) {
            const int keepHead = std::min(256, maxPromptTokens / 4);
            const int keepTail = maxPromptTokens - keepHead;
            llama_tokens trimmed;
            trimmed.reserve(maxPromptTokens);
            trimmed.insert(trimmed.end(), promptTokens.begin(), promptTokens.begin() + keepHead);
            trimmed.insert(trimmed.end(), promptTokens.end() - keepTail, promptTokens.end());
            promptTokens.swap(trimmed);
            promptTrimmed = true;
        }

        // Identify exact checkpoint boundaries upfront so RAM snapshots and vault restores stay aligned.
        size_t sysBoundary = 0;
        size_t histBoundary = 0;
        if (!promptTrimmed) {
            if (!sysPrefStr.empty()) {
                sysBoundary = compute_matching_prefix_len(promptTokens, sysPrefStr);
            }
            if (!historyTurns.empty() && get_total_ram_mb() >= 3000ULL) {
                const std::string histPref = extract_prefix_before_user_turn(systemPrompt, historyTurns);
                histBoundary = compute_matching_prefix_len(promptTokens, histPref);
            }
        }

        // Compute exact common prefix with currently live KV/SSM cache.
        size_t commonLen = 0;
        const size_t minLive = std::min(g_cached_tokens.size(), promptTokens.size());
        while (commonLen < minLive && g_cached_tokens[commonLen] == promptTokens[commonLen]) {
            ++commonLen;
        }
        // Always evaluate at least the final token so logits are freshly available.
        if (commonLen == promptTokens.size() && commonLen > 0) {
            --commonLen;
        }

        bool stateReady = false;
        // Fast path 1: Exact pure append onto live cache (0ms, zero memory copy).
        if (!g_cached_tokens.empty() && commonLen == g_cached_tokens.size() && commonLen < promptTokens.size()) {
            reusedPrefixTokens = commonLen;
            stateReady = true;
        }
        // Fast path 2: In-place partial rewind via llama_memory_seq_rm (succeeds on pure Attention
        // models and within recurrent rollback window on Hybrid DeltaNet without corrupting SSM state!).
        if (!stateReady && commonLen > 0 && commonLen < g_cached_tokens.size()) {
            if (llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(commonLen), -1)) {
                reusedPrefixTokens = commonLen;
                g_cached_tokens.resize(commonLen);
                stateReady = true;
            }
        }
        // Fast path 3a: L1 RAM turn snapshot (~2 ms restore, zero disk I/O).
        if (!stateReady && g_turn_snapshot.matches_strict_prefix(promptTokens)) {
            if (restore_snapshot_locked(mem, g_turn_snapshot)) {
                reusedPrefixTokens = g_turn_snapshot.tokens.size();
                g_cached_tokens = g_turn_snapshot.tokens;
                stateReady = true;
            }
        }
        // Fast path 3b: NEXUS L2 Raw Disk Context Vault (session restore after cold unload/switch;
        // checked before L1 sys snapshots so an 800-tok session beats a 120-tok sys prompt).
        if (!stateReady && !historyTurns.empty() && g_nexus_disk_vault_enabled && !g_nexus_vault_dir.empty()) {
            const size_t restored = try_restore_state_from_vault_locked(mem, sessionVaultKey, promptTokens);
            if (restored > 0) {
                reusedPrefixTokens = restored;
                stateReady = true;
                if (sysBoundary > 0 && restored == sysBoundary) {
                    save_sys_snapshot_locked(promptTokens, sysBoundary);
                }
            }
        }
        // Fast path 4: In-RAM L1 system prompt LRU snapshots (2-slot, ~2 ms restore).
        if (!stateReady) {
            if (const PrefixSnapshot * bestSys = find_best_prefix_sys_snapshot_locked(promptTokens)) {
                if (restore_snapshot_locked(mem, *bestSys)) {
                    reusedPrefixTokens = bestSys->tokens.size();
                    g_cached_tokens = bestSys->tokens;
                    stateReady = true;
                }
            }
        }
        // Fast path 5: System prompt snapshot from L2 disk vault after cold unload.
        if (!stateReady && g_nexus_disk_vault_enabled && !g_nexus_vault_dir.empty() && !sysPrefStr.empty()) {
            const std::string sysKey = "sys_" + fnv1a_hex(sysPrefStr);
            const size_t restoredSys = try_restore_state_from_vault_locked(mem, sysKey, promptTokens);
            if (restoredSys > 0) {
                reusedPrefixTokens = restoredSys;
                stateReady = true;
                if (sysBoundary > 0 && restoredSys == sysBoundary) {
                    save_sys_snapshot_locked(promptTokens, sysBoundary);
                }
            }
        }
        // Fallback: cold clear.
        if (!stateReady) {
            llama_memory_clear(mem, true);
            g_cached_tokens.clear();
            reusedPrefixTokens = 0;
        }

        common_batch batch(g_ctx);
        size_t curPos = reusedPrefixTokens;

        // Checkpoint A: evaluate & snapshot system prompt prefix into L1 RAM (zero blocking vault I/O before TTFT!).
        if (sysBoundary > curPos && sysBoundary < promptTokens.size()) {
            if (!decode_tokens(g_ctx, batch, promptTokens, curPos, sysBoundary - curPos,
                               static_cast<llama_pos>(curPos), g_n_batch, false)) {
                g_cached_tokens.clear();
                llama_memory_clear(mem, true);
                return g_cancel.load() ? -99 : -6;
            }
            curPos = sysBoundary;
            save_sys_snapshot_locked(promptTokens, sysBoundary);
        }

        // Checkpoint B: evaluate & keep clean multi-turn history prefix in L1 RAM (zero blocking vault I/O before TTFT!).
        if (histBoundary > curPos && histBoundary < promptTokens.size()) {
            if (!decode_tokens(g_ctx, batch, promptTokens, curPos, histBoundary - curPos,
                               static_cast<llama_pos>(curPos), g_n_batch, false)) {
                g_cached_tokens.clear();
                llama_memory_clear(mem, true);
                return g_cancel.load() ? -99 : -6;
            }
            curPos = histBoundary;
            save_snapshot_locked(g_turn_snapshot, promptTokens, histBoundary);
        }

        // Final delta: evaluate remaining user turn + assistant open tokens with logits on the last token.
        if (curPos < promptTokens.size()) {
            if (!decode_tokens(g_ctx, batch, promptTokens, curPos, promptTokens.size() - curPos,
                               static_cast<llama_pos>(curPos), g_n_batch, true)) {
                g_cached_tokens.clear();
                llama_memory_clear(mem, true);
                return g_cancel.load() ? -99 : -6;
            }
        }

        evaluatedDeltaTokens = promptTokens.size() - reusedPrefixTokens;
        g_cached_tokens = promptTokens;
        n_past = static_cast<llama_pos>(promptTokens.size());
    }

    const auto tPrefillEnd = std::chrono::steady_clock::now();

    // Official Qwen3.5 clean Russian-safe sampling chain:
    // repeat_penalty=1.0 + dry_allowed_length>=5 preserves multi-subword Cyrillic fluency cleanly.
    common_params_sampling sparams;
    sparams.temp = std::max(0.0f, static_cast<float>(temperature));
    sparams.top_p = std::clamp(static_cast<float>(topP), 0.1f, 1.0f);
    sparams.top_k = (topKOverride > 0) ? std::clamp<int>(static_cast<int>(topKOverride), 1, 200) : 20;
    sparams.min_p = (minPOverride >= 0.0f)
            ? std::clamp(static_cast<float>(minPOverride), 0.0f, 0.5f)
            : (thinkingOn ? 0.02f : 0.04f);
    sparams.penalty_repeat = (repeatPenalty100 > 100)
            ? std::clamp(static_cast<float>(repeatPenalty100) / 100.0f, 1.0f, 1.08f)
            : 1.0f;
    sparams.penalty_freq = 0.0f;
    sparams.penalty_present = (presencePenaltyOverride >= 0.0f)
            ? std::clamp(static_cast<float>(presencePenaltyOverride), 0.0f, 1.5f)
            : (thinkingOn ? 0.15f : 0.25f);
    sparams.penalty_last_n = 128;
    sparams.dry_multiplier = (dryMultiplierOverride >= 0.0f)
            ? std::clamp(static_cast<float>(dryMultiplierOverride), 0.0f, 1.5f)
            : 0.25f;
    sparams.dry_base = 1.75f;
    sparams.dry_allowed_length = 5;
    sparams.dry_penalty_last_n = 256;
    common_sampler * sampler = common_sampler_init(g_model, sparams);
    if (!sampler) {
        set_last_error("Failed to create sampler");
        return -7;
    }

    if (g_nexus_guard_enabled && g_nexus_guard) {
        nexus_guard_reset(g_nexus_guard, 0);
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    common_batch genBatch(g_ctx);
    const int budget = std::min(static_cast<int>(maxTokens), std::max(64, g_n_ctx - static_cast<int>(n_past) - 8));

    // Compact bounded thinking closure when explicit deep reasoning is enabled (never stalls for 30s+).
    bool sawThinkClose = !thinkingOn;
    bool emergencyThinkCloseActive = false;
    int emergencyCloseAt = 0;
    const int thinkSoftLimit = (thinkSoftOverride > 0)
            ? static_cast<int>(thinkSoftOverride)
            : ((budget <= 420) ? 56 : ((budget <= 680) ? 96 : 140));
    const int thinkHardLimit = (thinkHardOverride > 0)
            ? std::max(thinkSoftLimit, static_cast<int>(thinkHardOverride))
            : ((budget <= 420) ? 84 : ((budget <= 680) ? 140 : 200));

    std::string pendingUtf8;
    std::string tailWindow;
    std::string lastPiece;
    int generatedCount = 0;
    int turnSamDrafted = 0;
    int turnSamAccepted = 0;
    bool abortedByCallback = false;
    bool stopDueToGuard = false;
    bool recordedFirstVisible = false;
    auto tFirstVisible = tPrefillEnd;

    auto emit_chunk = [&](const std::string & chunk) -> bool {
        if (chunk.empty() || jCallback == nullptr || onTokenMethod == nullptr) return true;
        if (!recordedFirstVisible && (sawThinkClose || !thinkingOn)) {
            recordedFirstVisible = true;
            tFirstVisible = std::chrono::steady_clock::now();
        }
        jstring jPiece = utf8_to_jstring(env, chunk);
        const jboolean keepGoing = env->CallBooleanMethod(jCallback, onTokenMethod, jPiece);
        if (jPiece) env->DeleteLocalRef(jPiece);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            abortedByCallback = true;
            return false;
        }
        if (!keepGoing) {
            abortedByCallback = true;
            return false;
        }
        return true;
    };

    auto process_accepted_token = [&](llama_token tok) -> bool {
        if (llama_vocab_is_eog(vocab, tok)) {
            return false;
        }
        std::string piece = common_token_to_piece(g_ctx, tok, false);
        if (piece.empty()) {
            const std::string sp = common_token_to_piece(g_ctx, tok, true);
            if (sp == "</think>" || sp == "<think>") {
                piece = sp;
            } else if (sp == "<|im_end|>" || sp == "<|endoftext|>" || sp == "<|eot_id|>" || sp == "<|im_start|>") {
                return false;
            }
        }
        if (piece == "<|im_end|>" || piece == "<|endoftext|>" || piece == "<|eot_id|>" || piece == "<|im_start|>") {
            return false;
        }

        // NEXUS Engine 2: Native C++20 DegenerationGuard (stops repetition/whitespace/table collapse cleanly).
        if (g_nexus_guard_enabled && g_nexus_guard) {
            NexusGuardResult gr{};
            nexus_guard_observe_one(
                    g_nexus_guard,
                    static_cast<int64_t>(tok),
                    1,
                    reinterpret_cast<const uint8_t *>(piece.data()),
                    static_cast<uint32_t>(piece.size()),
                    &gr);
            if (!gr.ok) {
                ++g_nexus_guard_triggers;
                stopDueToGuard = true;
                LOGI("NEXUS DegenerationGuard triggered reason=%d detail_a=%lld",
                     gr.reason_code, static_cast<long long>(gr.detail_a));
                return false;
            }
        }

        lastPiece = piece;
        pendingUtf8 += piece;
        tailWindow += piece;
        if (tailWindow.size() > 64) {
            tailWindow.erase(0, tailWindow.size() - 64);
        }

        // Catch any stop marker that formed across multiple pieces BEFORE emitting to UI!
        size_t stopPos = std::string::npos;
        if (contains_stop_tag(pendingUtf8, &stopPos)) {
            const std::string beforeStop = pendingUtf8.substr(0, stopPos);
            pendingUtf8.clear();
            const size_t safeUtf8 = utf8_complete_prefix_len(beforeStop);
            if (safeUtf8 > 0) {
                emit_chunk(beforeStop.substr(0, safeUtf8));
            }
            return false;
        }

        if (!sawThinkClose && tailWindow.find("</think>") != std::string::npos) {
            sawThinkClose = true;
            emergencyThinkCloseActive = false;
        }
        if (!thinkingOn && sawThinkClose && !emergencyThinkCloseActive) {
            const size_t openPos = tailWindow.rfind("<think>");
            if (openPos != std::string::npos) {
                const size_t closePos = tailWindow.rfind("</think>");
                if (closePos == std::string::npos || closePos < openPos) {
                    sawThinkClose = false;
                    emergencyThinkCloseActive = true;
                    emergencyCloseAt = generatedCount + 28;
                    LOGI("Emergency <think> cap armed at gen=%d", emergencyCloseAt);
                }
            }
        }

        const size_t holdBack = holdback_special_tag_len(pendingUtf8);
        const size_t avail = (pendingUtf8.size() > holdBack) ? (pendingUtf8.size() - holdBack) : 0;
        const size_t ready = avail > 0 ? utf8_complete_prefix_len(pendingUtf8.substr(0, avail)) : 0;
        if (ready > 0) {
            const std::string emit = pendingUtf8.substr(0, ready);
            pendingUtf8.erase(0, ready);
            if (!emit_chunk(emit)) {
                return false;
            }
        }

        generatedCount++;
        return true;
    };

    // NEXUS Engine 1: Online Suffix Automaton (SAM) speculative drafter (lossless KL == 0 verification).
    bool samActiveThisTurn = g_nexus_sam_enabled && g_n_rs_seq > 0u && !hadVision;
    bool samDisableLogged = false;
    NexusSamDrafter sam(16384u);
    llama_tokens recentTokens;
    auto push_recent_token = [&](llama_token t) {
        sam.extend_token(t);
        recentTokens.push_back(t);
        if (recentTokens.size() > 16u) {
            recentTokens.erase(recentTokens.begin());
        }
    };
    if (samActiveThisTurn) {
        sam.extend_many(promptTokens);
        const size_t tailKeep = std::min<size_t>(promptTokens.size(), 16u);
        if (tailKeep > 0u) {
            recentTokens.assign(promptTokens.end() - static_cast<ptrdiff_t>(tailKeep), promptTokens.end());
        }
    }

    auto rollback_or_disable_sam = [&](llama_pos keepEndPos) -> bool {
        if (llama_memory_seq_rm(mem, 0, keepEndPos, -1)) {
            n_past = keepEndPos;
            return true;
        }
        samActiveThisTurn = false;
        if (!samDisableLogged) {
            samDisableLogged = true;
            LOGW("NexusSamDrafter: llama_memory_seq_rm returned false; disabling SAM and resyncing context");
        }
        llama_memory_clear(mem, true);
        if (!g_cached_tokens.empty()) {
            if (!decode_tokens(g_ctx, genBatch, g_cached_tokens, 0, g_cached_tokens.size(), 0, g_n_batch, false)) {
                g_cached_tokens.clear();
                return false;
            }
        }
        n_past = static_cast<llama_pos>(g_cached_tokens.size());
        return true;
    };

    bool hasPendingTok = false;
    llama_token pendingTok = LLAMA_TOKEN_NULL;
    bool decodeFailed = false;

    while (generatedCount < budget) {
        if (g_cancel.load(std::memory_order_relaxed) || n_past >= g_n_ctx - 2) {
            break;
        }

        llama_token tok = LLAMA_TOKEN_NULL;
        if (hasPendingTok) {
            tok = pendingTok;
            hasPendingTok = false;
        } else {
            if (generatedCount == 0 && g_nexus_guard_enabled) {
                const float * firstLogits = llama_get_logits_ith(g_ctx, -1);
                const int32_t nVocab = llama_vocab_n_tokens(vocab);
                if (firstLogits && nVocab > 0) {
                    NexusGuardResult gr{};
                    nexus_guard_check_logits_f32(firstLogits, 1u, static_cast<uint32_t>(nVocab), &gr);
                    if (!gr.ok) {
                        ++g_nexus_guard_triggers;
                        stopDueToGuard = true;
                        set_last_error("DegenerationGuard detected invalid logits (code=" + std::to_string(gr.reason_code) + ")");
                        LOGW("NEXUS DegenerationGuard first-token logits failed reason=%d", gr.reason_code);
                        break;
                    }
                }
            }
            tok = common_sampler_sample(sampler, g_ctx, -1);
            common_sampler_accept(sampler, tok, true);
        }

        if (!process_accepted_token(tok)) {
            break;
        }
        if (generatedCount >= budget || n_past >= g_n_ctx - 2 || g_cancel.load(std::memory_order_relaxed)) {
            break;
        }

        bool wantThinkClose = false;
        if (!sawThinkClose) {
            const bool midTag = ends_with(tailWindow, "<") || ends_with(tailWindow, "</")
                    || ends_with(tailWindow, "</t") || ends_with(tailWindow, "</th")
                    || ends_with(tailWindow, "</thi") || ends_with(tailWindow, "</thin")
                    || ends_with(tailWindow, "</think");
            if (emergencyThinkCloseActive) {
                wantThinkClose = !midTag && generatedCount >= emergencyCloseAt;
            } else if (generatedCount >= thinkSoftLimit) {
                const bool goodBoundary = lastPiece.find('\n') != std::string::npos || lastPiece.find('.') != std::string::npos;
                wantThinkClose = !midTag && (goodBoundary || generatedCount >= thinkHardLimit);
            }
        }

        // Speculative SAM batch verification: evaluate [tok, d_0, ..., d_{k-1}] in ONE llama_process() call.
        bool extendedSamForTok = false;
        if (!wantThinkClose && samActiveThisTurn && (n_past + 8 < g_n_ctx)) {
            push_recent_token(tok);
            extendedSamForTok = true;
            int maxDraft = std::min<int>(3, static_cast<int>(g_n_rs_seq));
            maxDraft = std::min(maxDraft, budget - generatedCount);
            maxDraft = std::min(maxDraft, g_n_ctx - static_cast<int>(n_past) - 4);
            maxDraft = std::min(maxDraft, std::max(0, g_n_batch - 1));
            if (!sawThinkClose) {
                const int activeCap = emergencyThinkCloseActive ? emergencyCloseAt : thinkSoftLimit;
                maxDraft = std::min(maxDraft, std::max(0, activeCap - generatedCount));
            }
            if (maxDraft >= 1) {
                const llama_tokens draft = sam.propose_with_fallback(recentTokens, static_cast<size_t>(maxDraft));
                if (!draft.empty()) {
                    const llama_pos nPastBefore = n_past;
                    genBatch.clear();
                    genBatch.add(tok, nPastBefore, 0, true);
                    for (size_t j = 0; j < draft.size(); ++j) {
                        genBatch.add(draft[j], nPastBefore + 1 + static_cast<llama_pos>(j), 0, true);
                    }
                    if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, genBatch.get()) != 0) {
                        set_last_error(g_cancel.load() ? "Cancelled" : "Speculative decode step failed");
                        g_cached_tokens.clear();
                        llama_memory_clear(mem, true);
                        decodeFailed = true;
                        break;
                    }
                    if (!hadVision) {
                        g_cached_tokens.push_back(tok);
                    }
                    g_sam_drafted_tokens += static_cast<uint64_t>(draft.size());
                    turnSamDrafted += static_cast<int>(draft.size());

                    const std::vector<llama_token> verified = common_sampler_sample_and_accept_n(sampler, g_ctx, draft);
                    if (verified.empty()) {
                        if (!rollback_or_disable_sam(nPastBefore + 1)) {
                            decodeFailed = true;
                        }
                        break;
                    }
                    const size_t acceptedDraft = verified.size() - 1u;
                    g_sam_accepted_tokens += static_cast<uint64_t>(acceptedDraft);
                    turnSamAccepted += static_cast<int>(acceptedDraft);
                    if (turnSamDrafted >= 24
                            && static_cast<int64_t>(turnSamAccepted) * 100 < static_cast<int64_t>(turnSamDrafted) * 35) {
                        samActiveThisTurn = false;
                        if (!samDisableLogged) {
                            samDisableLogged = true;
                            LOGI("NexusSamDrafter: adaptive circuit breaker tripped (%d/%d); disabling SAM for turn",
                                 turnSamAccepted, turnSamDrafted);
                        }
                    }

                    bool stoppedInDraft = false;
                    size_t keptDraft = 0u;
                    for (size_t j = 0; j < acceptedDraft; ++j) {
                        const llama_token dt = draft[j];
                        if (!process_accepted_token(dt)) {
                            stoppedInDraft = true;
                            break;
                        }
                        if (!hadVision) {
                            g_cached_tokens.push_back(dt);
                        }
                        push_recent_token(dt);
                        ++keptDraft;
                        if (generatedCount >= budget) {
                            stoppedInDraft = true;
                            break;
                        }
                    }

                    if (keptDraft < draft.size()) {
                        if (!rollback_or_disable_sam(nPastBefore + 1 + static_cast<llama_pos>(keptDraft))) {
                            decodeFailed = true;
                            break;
                        }
                    } else {
                        n_past = nPastBefore + 1 + static_cast<llama_pos>(draft.size());
                    }

                    if (stoppedInDraft) {
                        break;
                    }
                    pendingTok = verified.back();
                    hasPendingTok = true;
                    continue;
                }
            }
        }

        // Standard single-token decode path.
        genBatch.clear();
        genBatch.add(tok, n_past++, 0, true);
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, genBatch.get()) != 0) {
            set_last_error(g_cancel.load() ? "Cancelled" : "Decode step failed");
            g_cached_tokens.clear();
            llama_memory_clear(mem, true);
            decodeFailed = true;
            break;
        }
        if (!hadVision) {
            g_cached_tokens.push_back(tok);
            if (samActiveThisTurn && !extendedSamForTok) {
                push_recent_token(tok);
            }
        }

        // Bounded thinking closure: inject Qwen3.5's exact </think> transition so final answer begins cleanly.
        if (wantThinkClose) {
            const std::string closeTag = "\n</think>\n\n";
            llama_tokens closeToks = common_tokenize(g_ctx, closeTag, false, true);
            if (!closeToks.empty() && n_past + static_cast<llama_pos>(closeToks.size()) < g_n_ctx - 4) {
                if (!decode_tokens(g_ctx, genBatch, closeToks, 0, closeToks.size(), n_past, g_n_batch, true)) {
                    g_cached_tokens.clear();
                    llama_memory_clear(mem, true);
                    decodeFailed = true;
                    break;
                }
                for (llama_token ct : closeToks) {
                    common_sampler_accept(sampler, ct, true);
                    if (!hadVision) {
                        g_cached_tokens.push_back(ct);
                        if (samActiveThisTurn) {
                            push_recent_token(ct);
                        }
                    }
                }
                n_past += static_cast<llama_pos>(closeToks.size());
                generatedCount += static_cast<int>(closeToks.size());
                tailWindow += closeTag;
                sawThinkClose = true;
                emergencyThinkCloseActive = false;
                if (!emit_chunk(closeTag)) {
                    break;
                }
            }
        }
    }

    if (!pendingUtf8.empty() && !abortedByCallback && !stopDueToGuard && !decodeFailed && !g_cancel.load(std::memory_order_relaxed)) {
        size_t stopPos = std::string::npos;
        if (contains_stop_tag(pendingUtf8, &stopPos)) {
            pendingUtf8.resize(stopPos);
        }
        const size_t safeRem = utf8_complete_prefix_len(pendingUtf8);
        if (safeRem > 0) {
            emit_chunk(pendingUtf8.substr(0, safeRem));
        }
    }

    common_sampler_free(sampler);

    const auto tEnd = std::chrono::steady_clock::now();

    // Close the turn boundary cleanly ("<|im_end|>\n") on live KV+SSM cache so follow-up
    // turns hit Fast Path 1 (0 ms reuse), then persist L1 RAM + async L2 raw vault.
    if (!hadVision && !abortedByCallback && !stopDueToGuard && !decodeFailed
            && !g_cancel.load(std::memory_order_relaxed)
            && !g_cached_tokens.empty()
            && static_cast<size_t>(n_past) == g_cached_tokens.size()
            && n_past + 4 < g_n_ctx
            && formattedPrompt.find("<|im_end|>") != std::string::npos) {
        llama_tokens turnEndToks = common_tokenize(g_ctx, "<|im_end|>\n", false, true);
        if (!turnEndToks.empty() && n_past + static_cast<llama_pos>(turnEndToks.size()) < g_n_ctx) {
            if (decode_tokens(g_ctx, genBatch, turnEndToks, 0, turnEndToks.size(), n_past, g_n_batch, false)) {
                g_cached_tokens.insert(g_cached_tokens.end(), turnEndToks.begin(), turnEndToks.end());
                n_past += static_cast<llama_pos>(turnEndToks.size());
                save_snapshot_locked(g_turn_snapshot, g_cached_tokens, g_cached_tokens.size());
                if (g_nexus_disk_vault_enabled && !g_nexus_vault_dir.empty()) {
                    const bool turnMatches = (g_turn_snapshot.tokens.size() == g_cached_tokens.size()
                            && !g_turn_snapshot.state.empty()
                            && std::equal(g_turn_snapshot.tokens.begin(), g_turn_snapshot.tokens.end(), g_cached_tokens.begin()));
                    enqueue_vault_save_locked(
                            sessionVaultKey,
                            g_cached_tokens,
                            g_cached_tokens.size(),
                            turnMatches ? &g_turn_snapshot.state : nullptr);
                }
            } else {
                g_cached_tokens.clear();
                llama_memory_clear(mem, true);
            }
        }
    }

    const double prefillMs = std::chrono::duration<double, std::milli>(tPrefillEnd - t0).count();
    const double ttftMs = std::chrono::duration<double, std::milli>(
            (recordedFirstVisible ? tFirstVisible : tEnd) - t0).count();
    const double genSec = std::max(0.001, std::chrono::duration<double>(tEnd - tPrefillEnd).count());
    const double tps = generatedCount / genSec;

    std::ostringstream ts;
    ts.precision(1);
    ts << std::fixed
       << "reuse " << reusedPrefixTokens << "tok"
       << " | prefill " << prefillMs << "ms"
       << " | ttft " << ttftMs << "ms"
       << " | gen " << generatedCount << " tok (" << tps << " tok/s)";
    if (turnSamDrafted > 0) {
        ts << " | sam " << turnSamAccepted << "/" << turnSamDrafted;
    }
    if (stopDueToGuard) {
        ts << " | guard";
    }
    {
        std::lock_guard<std::mutex> errLock(g_error_mutex);
        g_last_timings = ts.str();
    }
    LOGI("Generate done: prompt_eval_ms=%.1f ttft_ms=%.1f eval_tok_per_s=%.2f kv_reused_tokens=%zu prompt_delta_tokens=%zu gen_tokens=%d sam=%d/%d guard_stop=%d decode_thr=%d batch_thr=%d",
         prefillMs, ttftMs, tps, reusedPrefixTokens, evaluatedDeltaTokens, generatedCount,
         turnSamAccepted, turnSamDrafted, stopDueToGuard ? 1 : 0, g_n_threads, g_n_threads_batch);

    return (g_cancel.load() || abortedByCallback) ? 1 : 0;
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGenerate(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring jSystemPrompt,
        jstring jUserPrompt,
        jobjectArray jImagePaths,
        jint maxTokens,
        jfloat temperature,
        jfloat topP,
        jint repeatPenalty100,
        jboolean enableThinking,
        jobject jCallback) {
    try {
        return generate_internal(env, nullptr, jSystemPrompt, nullptr, jUserPrompt, jImagePaths,
                                 maxTokens, -1, -1, temperature, topP, -1.0f, -1,
                                 repeatPenalty100, -1.0f, -1.0f, enableThinking, jCallback);
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeGenerate exception: ") + e.what());
        return -99;
    } catch (...) {
        set_last_error("nativeGenerate unknown exception");
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGenerateWithHistory(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring jSystemPrompt,
        jobjectArray jHistoryPairs,
        jstring jUserPrompt,
        jobjectArray jImagePaths,
        jint maxTokens,
        jfloat temperature,
        jfloat topP,
        jint repeatPenalty100,
        jboolean enableThinking,
        jobject jCallback) {
    try {
        return generate_internal(env, nullptr, jSystemPrompt, jHistoryPairs, jUserPrompt, jImagePaths,
                                 maxTokens, -1, -1, temperature, topP, -1.0f, -1,
                                 repeatPenalty100, -1.0f, -1.0f, enableThinking, jCallback);
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeGenerateWithHistory exception: ") + e.what());
        return -99;
    } catch (...) {
        set_last_error("nativeGenerateWithHistory unknown exception");
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGenerateEx(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring jSessionId,
        jstring jSystemPrompt,
        jobjectArray jHistoryPairs,
        jstring jUserPrompt,
        jobjectArray jImagePaths,
        jint maxTokens,
        jint thinkSoftLimit,
        jint thinkHardLimit,
        jfloat temperature,
        jfloat topP,
        jfloat minP,
        jint topK,
        jint repeatPenalty100,
        jfloat presencePenalty,
        jfloat dryMultiplier,
        jboolean enableThinking,
        jobject jCallback) {
    try {
        return generate_internal(env, jSessionId, jSystemPrompt, jHistoryPairs, jUserPrompt, jImagePaths,
                                 maxTokens, thinkSoftLimit, thinkHardLimit, temperature, topP, minP, topK,
                                 repeatPenalty100, presencePenalty, dryMultiplier, enableThinking, jCallback);
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeGenerateEx exception: ") + e.what());
        return -99;
    } catch (...) {
        set_last_error("nativeGenerateEx unknown exception");
        return -99;
    }
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeClearMemory(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        std::lock_guard<std::mutex> lock(g_engine_mutex);
        g_cached_tokens.clear();
        g_turn_snapshot.clear();
        // Preserve g_sys_snapshots so starting a fresh chat still reuses the prefilled system prompt in ~2ms!
        if (g_ctx) {
            llama_memory_t mem = llama_get_memory(g_ctx);
            if (mem) {
                llama_memory_clear(mem, true);
            }
        }
        LOGI("Cleared active KV/recurrent turn memory (kept sys snapshot=%zu tok)", best_sys_snapshot_tokens_locked());
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeClearMemory exception: ") + e.what());
    } catch (...) {
        set_last_error("nativeClearMemory unknown exception");
    }
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeCancel(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        g_cancel.store(true);
    } catch (...) {
    }
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeUnload(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        g_cancel.store(true);
        std::lock_guard<std::mutex> lock(g_engine_mutex);
        unload_locked();
    } catch (const std::exception & e) {
        set_last_error(std::string("nativeUnload exception: ") + e.what());
    } catch (...) {
        set_last_error("nativeUnload unknown exception");
    }
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetLastError(JNIEnv * env, jclass /*clazz*/) {
    try {
        return utf8_to_jstring(env, get_last_error());
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetLastTimings(JNIEnv * env, jclass /*clazz*/) {
    try {
        std::lock_guard<std::mutex> lock(g_error_mutex);
        return utf8_to_jstring(env, g_last_timings);
    } catch (...) {
        return nullptr;
    }
}

} // extern "C"
