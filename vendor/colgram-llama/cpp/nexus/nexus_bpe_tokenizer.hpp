#pragma once
/*
 * Pure-NEXUS v32 GPT-2/Qwen3.5/Llama3 BPE Tokenizer & Chat Formatter
 * Zero llama.cpp / std::regex dependency. Loads directly from nexus::gguf::GgufFile.
 */

#include "nexus_gguf_reader.hpp"

#include <cstdint>
#include <string>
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

    std::vector<std::string> id_to_token_;
    std::vector<uint8_t> id_to_type_;
    std::vector<uint8_t> id_is_eog_;
    std::unordered_map<std::string, int32_t> token_to_id_;
    std::unordered_map<std::string, int32_t> special_to_id_;
    std::vector<std::pair<std::string, int32_t>> special_sorted_;
    std::unordered_map<std::string, int32_t> merge_ranks_;

    std::string byte_to_u8_[256];
    std::unordered_map<uint32_t, uint8_t> cp_to_byte_;
};

}  // namespace nexus::tok
