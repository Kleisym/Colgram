#pragma once
/*
 * Pure-NEXUS v33 GPT-2/Qwen3.5/Llama3 BPE Tokenizer & Chat Formatter
 * Zero llama.cpp / std::regex dependency. Loads directly from nexus::gguf::GgufFile.
 */

#include "nexus_gguf_reader.hpp"

#include <cstdint>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>
#include <vector>

namespace nexus::tok {

class NexusTokenizer {
public:
    bool load(const nexus::gguf::GgufFile& gguf, std::string* err = nullptr);
    void clear() noexcept;
    bool loaded() const noexcept { return loaded_; }

    int32_t vocab_size() const noexcept { return static_cast<int32_t>(id_to_token_.size()); }
    int32_t bos_id() const noexcept { return bos_id_; }
    int32_t eos_id() const noexcept { return eos_id_; }
    int32_t pad_id() const noexcept { return pad_id_; }
    bool add_bos() const noexcept { return add_bos_; }
    const std::string& pre_type() const noexcept { return pre_type_; }
    const std::string& chat_template() const noexcept { return chat_template_; }

    bool is_special(int32_t id) const noexcept;
    bool is_eog(int32_t id) const noexcept;

    std::vector<int32_t> encode(const std::string& text, bool add_bos_tok, bool parse_special) const;
    std::string decode_piece(int32_t id, bool special) const;
    std::string decode(const std::vector<int32_t>& ids, bool special = false) const;

    // Exact Qwen3.5 / ChatML / Llama3 prompt formatting
    std::string format_chat_prompt(
        const std::string& system_prompt,
        const std::vector<std::pair<std::string, std::string>>& history,
        const std::string& user_prompt,
        bool enable_thinking,
        bool prepend_think_in_history = false
    ) const;

    std::string turn_end_marker() const noexcept;
    bool is_llama3_chat() const noexcept { return is_llama3_; }

private:
    void init_gpt2_byte_maps();
    void encode_ordinary(const std::string& text, std::vector<int32_t>& out) const;
    void encode_bpe_word(const std::string& word, std::vector<int32_t>& out) const;
    std::vector<std::string> split_pretokenize(const std::string& text) const;

    bool loaded_ = false;
    bool add_bos_ = false;
    bool is_llama3_ = false;
    int32_t bos_id_ = -1;
    int32_t eos_id_ = -1;
    int32_t pad_id_ = -1;
    std::string pre_type_;
    std::string chat_template_;

    struct FlatSvMap {
        struct Entry {
            uint64_t hash = 0;
            uint32_t off = 0;
            uint32_t len = 0;
            int32_t val = -1;
        };
        std::vector<Entry> slots;
        uint32_t mask = 0;
        const char* arena = nullptr;

        static uint64_t fnv1a(std::string_view sv) noexcept {
            uint64_t h = 14695981039346656037ULL;
            for (unsigned char c : sv) {
                h ^= c;
                h *= 1099511628211ULL;
            }
            return h ? h : 1ULL;
        }
        void clear() noexcept { std::vector<Entry>().swap(slots); mask = 0; arena = nullptr; }
        void init(size_t count, const char* base) {
            size_t cap = 16u;
            while (cap < count * 2u) cap <<= 1u;
            slots.assign(cap, Entry{});
            mask = static_cast<uint32_t>(cap - 1u);
            arena = base;
        }
        void insert_if_absent(uint32_t off, uint32_t len, int32_t val) noexcept {
            if (mask == 0u || !arena) return;
            std::string_view sv(arena + off, len);
            const uint64_t h = fnv1a(sv);
            uint32_t idx = static_cast<uint32_t>(h) & mask;
            while (true) {
                Entry& e = slots[idx];
                if (e.hash == 0u) {
                    e.hash = h; e.off = off; e.len = len; e.val = val;
                    return;
                }
                if (e.hash == h && e.len == len && std::memcmp(arena + e.off, sv.data(), len) == 0) {
                    return;
                }
                idx = (idx + 1u) & mask;
            }
        }
        int32_t find(std::string_view sv) const noexcept {
            if (mask == 0u || !arena) return -1;
            const uint64_t h = fnv1a(sv);
            uint32_t idx = static_cast<uint32_t>(h) & mask;
            while (true) {
                const Entry& e = slots[idx];
                if (e.hash == 0u) return -1;
                if (e.hash == h && e.len == sv.size() && (sv.empty() || std::memcmp(arena + e.off, sv.data(), e.len) == 0)) {
                    return e.val;
                }
                idx = (idx + 1u) & mask;
            }
        }
    };

    std::string tok_arena_;
    std::string merge_arena_;
    std::vector<std::string> id_to_token_;
    std::vector<uint8_t> id_to_type_;
    std::vector<uint8_t> id_is_eog_;
    FlatSvMap token_to_id_;
    std::unordered_map<std::string, int32_t> special_to_id_;
    std::vector<std::pair<std::string, int32_t>> special_sorted_;
    FlatSvMap merge_ranks_;

    std::string byte_to_u8_[256];
    std::unordered_map<uint32_t, uint8_t> cp_to_byte_;
};

}  // namespace nexus::tok
