/*
 * Pure-NEXUS v33 GPT-2 / Qwen3.5 / Qwen2 / Llama3 BPE Tokenizer
 */

#include "nexus_bpe_tokenizer.hpp"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <queue>

namespace nexus::tok {
namespace {

inline bool decode_utf8(const std::string& s, size_t pos, uint32_t& cp, size_t& len) noexcept {
    if (pos >= s.size()) return false;
    const uint8_t b0 = static_cast<uint8_t>(s[pos]);
    if (b0 < 0x80u) {
        cp = b0; len = 1; return true;
    }
    if ((b0 & 0xE0u) == 0xC0u && pos + 1 < s.size()) {
        const uint8_t b1 = static_cast<uint8_t>(s[pos + 1]);
        if ((b1 & 0xC0u) == 0x80u) {
            cp = ((b0 & 0x1Fu) << 6) | (b1 & 0x3Fu); len = 2; return true;
        }
    }
    if ((b0 & 0xF0u) == 0xE0u && pos + 2 < s.size()) {
        const uint8_t b1 = static_cast<uint8_t>(s[pos + 1]);
        const uint8_t b2 = static_cast<uint8_t>(s[pos + 2]);
        if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u) {
            cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu); len = 3; return true;
        }
    }
    if ((b0 & 0xF8u) == 0xF0u && pos + 3 < s.size()) {
        const uint8_t b1 = static_cast<uint8_t>(s[pos + 1]);
        const uint8_t b2 = static_cast<uint8_t>(s[pos + 2]);
        const uint8_t b3 = static_cast<uint8_t>(s[pos + 3]);
        if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u && (b3 & 0xC0u) == 0x80u) {
            cp = ((b0 & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) | ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
            len = 4; return true;
        }
    }
    cp = b0; len = 1; return true;
}

inline void append_utf8(std::string& dst, uint32_t cp) {
    if (cp <= 0x7Fu) {
        dst.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FFu) {
        dst.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        dst.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0xFFFFu) {
        dst.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        dst.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        dst.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else {
        dst.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        dst.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        dst.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        dst.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    }
}

inline bool is_ws(uint32_t cp) noexcept {
    return cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r' || cp == '\v' || cp == '\f'
            || cp == 0x00A0u || cp == 0x1680u || (cp >= 0x2000u && cp <= 0x200Au)
            || cp == 0x2028u || cp == 0x2029u || cp == 0x202Fu || cp == 0x205Fu || cp == 0x3000u;
}

inline bool is_number(uint32_t cp) noexcept {
    if (cp >= '0' && cp <= '9') return true;
    if (cp >= 0x0660u && cp <= 0x0669u) return true;
    if (cp >= 0x06F0u && cp <= 0x06F9u) return true;
    if (cp >= 0x0966u && cp <= 0x096Fu) return true;
    if (cp >= 0xFF10u && cp <= 0xFF19u) return true;
    return false;
}

inline bool is_mark(uint32_t cp) noexcept {
    return (cp >= 0x0300u && cp <= 0x036Fu)
            || (cp >= 0x0483u && cp <= 0x0489u)
            || (cp >= 0x0591u && cp <= 0x05BDu)
            || (cp >= 0x064Bu && cp <= 0x065Fu)
            || (cp >= 0x1AB0u && cp <= 0x1AFFu)
            || (cp >= 0x1DC0u && cp <= 0x1DFFu)
            || (cp >= 0x20D0u && cp <= 0x20FFu)
            || (cp >= 0xFE20u && cp <= 0xFE2Fu)
            || (cp >= 0xFE00u && cp <= 0xFE0Fu);
}

inline bool is_letter(uint32_t cp) noexcept {
    if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) return true;
    if (cp >= 0x00C0u && cp <= 0x024Fu && cp != 0x00D7u && cp != 0x00F7u) return true; // Latin-1/Ext
    if (cp >= 0x0250u && cp <= 0x02AFu) return true; // IPA
    if (cp >= 0x0370u && cp <= 0x03FFu) return true; // Greek
    if (cp >= 0x0400u && cp <= 0x052Fu) return true; // Cyrillic
    if (cp >= 0x0530u && cp <= 0x058Fu) return true; // Armenian
    if (cp >= 0x05D0u && cp <= 0x05EAu) return true; // Hebrew
    if (cp >= 0x0620u && cp <= 0x064Au) return true; // Arabic
    if (cp >= 0x066Eu && cp <= 0x06D3u) return true; // Arabic ext
    if (cp >= 0x0904u && cp <= 0x0939u) return true; // Devanagari
    if (cp >= 0x0E01u && cp <= 0x0E3Au) return true; // Thai
    if (cp >= 0x10A0u && cp <= 0x10FFu) return true; // Georgian
    if (cp >= 0x1E00u && cp <= 0x1EFFu) return true; // Latin Ext Add
    if (cp >= 0x2C00u && cp <= 0x2DFFu) return true; // Cyrillic/Glagolitic Ext
    if (cp >= 0x3040u && cp <= 0x30FFu) return true; // Hiragana / Katakana
    if (cp >= 0x3400u && cp <= 0x4DBFu) return true; // CJK Ext A
    if (cp >= 0x4E00u && cp <= 0x9FFFu) return true; // CJK Unified
    if (cp >= 0xAC00u && cp <= 0xD7AFu) return true; // Hangul
    if (cp >= 0xA640u && cp <= 0xA69Fu) return true; // Cyrillic Ext B
    if (cp >= 0xF900u && cp <= 0xFAFFu) return true; // CJK Compat
    if (cp >= 0x20000u && cp <= 0x2CEAFu) return true;
    return false;
}

inline int match_contraction(const std::string& s, size_t pos) noexcept {
    if (pos + 2 > s.size() || s[pos] != '\'') return 0;
    auto lo = [](char c) noexcept -> char { return (c >= 'A' && c <= 'Z') ? static_cast<char>(c + 32) : c; };
    const char c1 = lo(s[pos + 1]);
    if (c1 == 's' || c1 == 't' || c1 == 'm' || c1 == 'd') return 2;
    if (pos + 3 <= s.size()) {
        const char c2 = lo(s[pos + 2]);
        if ((c1 == 'r' && c2 == 'e') || (c1 == 'v' && c2 == 'e') || (c1 == 'l' && c2 == 'l')) return 3;
    }
    return 0;
}

inline bool is_byte_hex_token(const std::string& t, uint8_t& out) noexcept {
    if (t.size() == 6 && t[0] == '<' && t[1] == '0' && t[2] == 'x' && t[5] == '>') {
        auto hv = [](char c) noexcept -> int {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return c - 'a' + 10;
            if (c >= 'A' && c <= 'F') return c - 'A' + 10;
            return -1;
        };
        const int hi = hv(t[3]);
        const int lo = hv(t[4]);
        if (hi >= 0 && lo >= 0) {
            out = static_cast<uint8_t>((hi << 4) | lo);
            return true;
        }
    }
    return false;
}

inline bool ends_with(const std::string& s, const char* suf) noexcept {
    const size_t n = std::strlen(suf);
    return s.size() >= n && s.compare(s.size() - n, n, suf) == 0;
}

}  // namespace

void NexusTokenizer::init_gpt2_byte_maps() {
    cp_to_byte_.clear();
    bool is_direct[256] = {};
    for (int b = 33; b <= 126; ++b) is_direct[b] = true;
    for (int b = 161; b <= 172; ++b) is_direct[b] = true;
    for (int b = 174; b <= 255; ++b) is_direct[b] = true;
    uint32_t next_cp = 256u;
    for (int b = 0; b < 256; ++b) {
        const uint32_t cp = is_direct[b] ? static_cast<uint32_t>(b) : next_cp++;
        byte_to_u8_[b].clear();
        append_utf8(byte_to_u8_[b], cp);
        cp_to_byte_[cp] = static_cast<uint8_t>(b);
    }
}

void NexusTokenizer::clear() noexcept {
    loaded_ = false;
    add_bos_ = false;
    is_llama3_ = false;
    bos_id_ = -1;
    eos_id_ = -1;
    pad_id_ = -1;
    std::string().swap(pre_type_);
    std::string().swap(chat_template_);
    std::string().swap(tok_arena_);
    std::string().swap(merge_arena_);
    std::vector<std::string>().swap(id_to_token_);
    std::vector<uint8_t>().swap(id_to_type_);
    std::vector<uint8_t>().swap(id_is_eog_);
    token_to_id_.clear();
    std::unordered_map<std::string, int32_t>().swap(special_to_id_);
    std::vector<std::pair<std::string, int32_t>>().swap(special_sorted_);
    merge_ranks_.clear();
}

bool NexusTokenizer::load(const nexus::gguf::GgufFile& gguf, std::string* err) {
    clear();
    init_gpt2_byte_maps();

    const auto* tok_val = gguf.find_kv("tokenizer.ggml.tokens");
    if (!tok_val || tok_val->type != nexus::gguf::GgufValueType::ARRAY || tok_val->arr.empty()) {
        if (err) *err = "Missing tokenizer.ggml.tokens array in GGUF";
        return false;
    }

    const size_t n_vocab = tok_val->arr.size();
    id_to_token_.resize(n_vocab);
    id_to_type_.assign(n_vocab, 1u); // NORMAL
    id_is_eog_.assign(n_vocab, 0u);

    size_t tok_bytes = 0;
    for (size_t i = 0; i < n_vocab; ++i) tok_bytes += tok_val->arr[i].str.size();
    tok_arena_.reserve(tok_bytes + 1u);
    std::vector<std::pair<uint32_t, uint32_t>> tok_spans(n_vocab);
    for (size_t i = 0; i < n_vocab; ++i) {
        const std::string& t = tok_val->arr[i].str;
        id_to_token_[i] = t;
        const uint32_t off = static_cast<uint32_t>(tok_arena_.size());
        tok_arena_.append(t);
        tok_spans[i] = {off, static_cast<uint32_t>(t.size())};
    }
    token_to_id_.init(n_vocab, tok_arena_.data());
    for (size_t i = 0; i < n_vocab; ++i) {
        if (tok_spans[i].second > 0u) {
            token_to_id_.insert_if_absent(tok_spans[i].first, tok_spans[i].second, static_cast<int32_t>(i));
        }
    }

    if (const auto* tv = gguf.find_kv("tokenizer.ggml.token_type");
        tv && tv->type == nexus::gguf::GgufValueType::ARRAY) {
        const size_t lim = std::min(n_vocab, tv->arr.size());
        for (size_t i = 0; i < lim; ++i) {
            uint64_t ty = 1u;
            tv->arr[i].as_u64(ty);
            id_to_type_[i] = static_cast<uint8_t>(ty);
        }
    }

    if (const auto* mv = gguf.find_kv("tokenizer.ggml.merges");
        mv && mv->type == nexus::gguf::GgufValueType::ARRAY) {
        const size_t nm = mv->arr.size();
        size_t m_bytes = 0;
        for (size_t i = 0; i < nm; ++i) m_bytes += mv->arr[i].str.size();
        merge_arena_.reserve(m_bytes + 1u);
        std::vector<std::pair<uint32_t, uint32_t>> m_spans(nm);
        for (size_t i = 0; i < nm; ++i) {
            const std::string& m = mv->arr[i].str;
            const uint32_t off = static_cast<uint32_t>(merge_arena_.size());
            merge_arena_.append(m);
            m_spans[i] = {off, static_cast<uint32_t>(m.size())};
        }
        merge_ranks_.init(nm, merge_arena_.data());
        for (size_t i = 0; i < nm; ++i) {
            if (m_spans[i].second > 0u) {
                merge_ranks_.insert_if_absent(m_spans[i].first, m_spans[i].second, static_cast<int32_t>(i));
            }
        }
    }

    uint64_t u = 0;
    if (const auto* v = gguf.find_kv("tokenizer.ggml.eos_token_id"); v && v->as_u64(u)) {
        eos_id_ = static_cast<int32_t>(u);
    }
    if (const auto* v = gguf.find_kv("tokenizer.ggml.bos_token_id"); v && v->as_u64(u)) {
        bos_id_ = static_cast<int32_t>(u);
    }
    if (const auto* v = gguf.find_kv("tokenizer.ggml.padding_token_id"); v && v->as_u64(u)) {
        pad_id_ = static_cast<int32_t>(u);
    }
    if (const auto* v = gguf.find_kv("tokenizer.ggml.add_bos_token"); v && v->type == nexus::gguf::GgufValueType::BOOL) {
        add_bos_ = v->b;
    }
    if (const auto* v = gguf.find_kv("tokenizer.ggml.pre"); v && v->type == nexus::gguf::GgufValueType::STRING) {
        pre_type_ = v->str;
    }
    if (const auto* v = gguf.find_kv("tokenizer.chat_template"); v && v->type == nexus::gguf::GgufValueType::STRING) {
        chat_template_ = v->str;
    }

    // Register control / user-defined special tokens (type 3=control, 4=user_defined) + known tags.
    static const char* kKnownSpecial[] = {
        "<|im_start|>", "<|im_end|>", "<|endoftext|>", "<|eot_id|>", "<|begin_of_text|>",
        "<|end_of_text|>", "<think>", "</think>", "<|vision_start|>", "<|image_pad|>",
        "<|vision_end|>", "<|video_pad|>", "<tool_call>", "</tool_call>", "<tool_response>", "</tool_response>"
    };
    static const char* kEogTokens[] = {
        "<|im_end|>", "<|endoftext|>", "<|eot_id|>", "<|end_of_text|>", "</s>", "<end_of_turn>"
    };
    for (size_t i = 0; i < n_vocab; ++i) {
        const std::string& t = id_to_token_[i];
        const bool is_ctrl = (id_to_type_[i] == 3u || id_to_type_[i] == 4u);
        if (is_ctrl && !t.empty()) {
            special_to_id_.emplace(t, static_cast<int32_t>(i));
        }
    }
    for (const char* sp : kKnownSpecial) {
        const int32_t tid = token_to_id_.find(sp);
        if (tid >= 0) {
            special_to_id_.emplace(sp, tid);
        }
    }
    for (const auto& kv : special_to_id_) {
        special_sorted_.push_back(kv);
    }
    std::sort(special_sorted_.begin(), special_sorted_.end(),
              [](const auto& a, const auto& b) { return a.first.size() > b.first.size(); });

    if (eos_id_ >= 0 && static_cast<size_t>(eos_id_) < n_vocab) {
        id_is_eog_[static_cast<size_t>(eos_id_)] = 1u;
    }
    for (const char* eg : kEogTokens) {
        const int32_t tid = token_to_id_.find(eg);
        if (tid >= 0) {
            id_is_eog_[static_cast<size_t>(tid)] = 1u;
        }
    }
    is_llama3_ = (token_to_id_.find("<|start_header_id|>") >= 0
                  && token_to_id_.find("<|eot_id|>") >= 0
                  && token_to_id_.find("<|im_start|>") < 0);

    loaded_ = true;
    return true;
}

bool NexusTokenizer::is_special(int32_t id) const noexcept {
    if (id < 0 || static_cast<size_t>(id) >= id_to_type_.size()) return false;
    return id_to_type_[static_cast<size_t>(id)] == 3u || id_to_type_[static_cast<size_t>(id)] == 4u;
}

bool NexusTokenizer::is_eog(int32_t id) const noexcept {
    if (id < 0 || static_cast<size_t>(id) >= id_is_eog_.size()) return false;
    return id_is_eog_[static_cast<size_t>(id)] != 0u;
}

std::vector<std::string> NexusTokenizer::split_pretokenize(const std::string& text) const {
    std::vector<std::string> pieces;
    const size_t n = text.size();
    const bool allow_marks = (pre_type_ == "qwen35");
    size_t i = 0;
    while (i < n) {
        // 1. English contractions: 's, 't, 're, 've, 'm, 'll, 'd (case-insensitive)
        if (int cl = match_contraction(text, i); cl > 0) {
            pieces.emplace_back(text, i, static_cast<size_t>(cl));
            i += static_cast<size_t>(cl);
            continue;
        }
        uint32_t cp = 0;
        size_t len = 1;
        decode_utf8(text, i, cp, len);

        // 2. [^\r\n\p{L}\p{N}]?[\p{L}\p{M}]+
        if (is_letter(cp) || (allow_marks && is_mark(cp))) {
            size_t j = i + len;
            while (j < n) {
                uint32_t c2 = 0; size_t l2 = 1;
                decode_utf8(text, j, c2, l2);
                if (is_letter(c2) || (allow_marks && is_mark(c2))) j += l2;
                else break;
            }
            pieces.emplace_back(text, i, j - i);
            i = j;
            continue;
        }
        if (cp != '\r' && cp != '\n' && !is_number(cp) && i + len < n) {
            uint32_t c1 = 0; size_t l1 = 1;
            decode_utf8(text, i + len, c1, l1);
            if (is_letter(c1) || (allow_marks && is_mark(c1))) {
                size_t j = i + len + l1;
                while (j < n) {
                    uint32_t c2 = 0; size_t l2 = 1;
                    decode_utf8(text, j, c2, l2);
                    if (is_letter(c2) || (allow_marks && is_mark(c2))) j += l2;
                    else break;
                }
                pieces.emplace_back(text, i, j - i);
                i = j;
                continue;
            }
        }

        // 3. \p{N} (single digit for Qwen2/Qwen3.5!)
        if (is_number(cp)) {
            pieces.emplace_back(text, i, len);
            i += len;
            continue;
        }

        // 4.  ?[^\s\p{L}\p{M}\p{N}]+[\r\n]*
        if (cp == ' ' && i + len < n) {
            uint32_t c1 = 0; size_t l1 = 1;
            decode_utf8(text, i + len, c1, l1);
            if (!is_ws(c1) && !is_letter(c1) && !is_number(c1) && !(allow_marks && is_mark(c1))) {
                size_t j = i + len;
                while (j < n) {
                    uint32_t c2 = 0; size_t l2 = 1;
                    decode_utf8(text, j, c2, l2);
                    if (!is_ws(c2) && !is_letter(c2) && !is_number(c2) && !(allow_marks && is_mark(c2))) j += l2;
                    else break;
                }
                while (j < n && (text[j] == '\r' || text[j] == '\n')) ++j;
                pieces.emplace_back(text, i, j - i);
                i = j;
                continue;
            }
        }
        if (!is_ws(cp)) {
            size_t j = i + len;
            while (j < n) {
                uint32_t c2 = 0; size_t l2 = 1;
                decode_utf8(text, j, c2, l2);
                if (!is_ws(c2) && !is_letter(c2) && !is_number(c2) && !(allow_marks && is_mark(c2))) j += l2;
                else break;
            }
            while (j < n && (text[j] == '\r' || text[j] == '\n')) ++j;
            pieces.emplace_back(text, i, j - i);
            i = j;
            continue;
        }

        // 5. \s*[\r\n]+ | \s+(?!\S) | \s+
        size_t j = i;
        size_t last_nl = std::string::npos;
        while (j < n) {
            uint32_t c2 = 0; size_t l2 = 1;
            decode_utf8(text, j, c2, l2);
            if (!is_ws(c2)) break;
            if (c2 == '\r' || c2 == '\n') last_nl = j + l2;
            j += l2;
        }
        if (last_nl != std::string::npos) {
            pieces.emplace_back(text, i, last_nl - i);
            i = last_nl;
        } else if (j < n && j > i) {
            // Keep trailing single space attached to next token rule if any: emit ws[0..len-1], leave last ws byte
            uint32_t prev_start = static_cast<uint32_t>(j - 1u);
            while (prev_start > i && (static_cast<uint8_t>(text[prev_start]) & 0xC0u) == 0x80u) --prev_start;
            if (prev_start > i) {
                pieces.emplace_back(text, i, prev_start - i);
                i = prev_start;
            } else {
                pieces.emplace_back(text, i, j - i);
                i = j;
            }
        } else {
            pieces.emplace_back(text, i, j - i);
            i = j;
        }
    }
    return pieces;
}

void NexusTokenizer::encode_bpe_word(const std::string& raw_word, std::vector<int32_t>& out) const {
    if (raw_word.empty()) return;
    // Map raw bytes -> GPT-2 unicode symbols.
    std::string mapped;
    mapped.reserve(raw_word.size() * 2u);
    std::vector<std::string> syms;
    syms.reserve(raw_word.size());
    for (unsigned char b : raw_word) {
        const std::string& u = byte_to_u8_[b];
        mapped += u;
        syms.push_back(u);
    }
    // Fast path: whole word already in vocab.
    if (const int32_t tid = token_to_id_.find(mapped); tid >= 0) {
        out.push_back(tid);
        return;
    }
    if (syms.size() == 1u) {
        char buf[8];
        std::snprintf(buf, sizeof(buf), "<0x%02X>", static_cast<unsigned char>(raw_word[0]));
        if (const int32_t tid = token_to_id_.find(buf); tid >= 0) {
            out.push_back(tid);
        }
        return;
    }

    // Linked-list + min-heap O(N log N) BPE merge loop.
    struct Node {
        std::string text;
        int prev;
        int next;
        bool alive;
    };
    struct Cand {
        int32_t rank;
        int left;
        int right;
        std::string merged;
        bool operator>(const Cand& o) const noexcept {
            if (rank != o.rank) return rank > o.rank;
            return left > o.left;
        }
    };

    const int ns = static_cast<int>(syms.size());
    std::vector<Node> nodes(static_cast<size_t>(ns));
    for (int i = 0; i < ns; ++i) {
        nodes[i].text = std::move(syms[i]);
        nodes[i].prev = i - 1;
        nodes[i].next = (i + 1 < ns) ? (i + 1) : -1;
        nodes[i].alive = true;
    }

    std::priority_queue<Cand, std::vector<Cand>, std::greater<Cand>> pq;
    std::string key;
    auto push_pair = [&](int l, int r) {
        if (l < 0 || r < 0 || !nodes[l].alive || !nodes[r].alive) return;
        key.clear();
        key.reserve(nodes[l].text.size() + 1u + nodes[r].text.size());
        key += nodes[l].text;
        key.push_back(' ');
        key += nodes[r].text;
        const int32_t rk = merge_ranks_.find(key);
        if (rk >= 0) {
            pq.push({rk, l, r, nodes[l].text + nodes[r].text});
        }
    };

    for (int i = 0; i + 1 < ns; ++i) push_pair(i, i + 1);

    while (!pq.empty()) {
        Cand c = pq.top();
        pq.pop();
        if (!nodes[c.left].alive || !nodes[c.right].alive || nodes[c.left].next != c.right) continue;
        // Guard against stale entry whose left/right text changed after another merge.
        key.clear();
        key += nodes[c.left].text;
        key.push_back(' ');
        key += nodes[c.right].text;
        const int32_t rk = merge_ranks_.find(key);
        if (rk < 0 || rk != c.rank) continue;

        nodes[c.left].text = std::move(c.merged);
        const int rnext = nodes[c.right].next;
        nodes[c.left].next = rnext;
        if (rnext >= 0) nodes[rnext].prev = c.left;
        nodes[c.right].alive = false;

        if (nodes[c.left].prev >= 0) push_pair(nodes[c.left].prev, c.left);
        if (rnext >= 0) push_pair(c.left, rnext);
    }

    for (int idx = 0; idx >= 0; idx = nodes[idx].next) {
        if (!nodes[idx].alive) continue;
        if (const int32_t tid = token_to_id_.find(nodes[idx].text); tid >= 0) {
            out.push_back(tid);
        } else {
            // Byte fallback
            size_t p = 0;
            while (p < nodes[idx].text.size()) {
                uint32_t cp = 0; size_t l = 1;
                decode_utf8(nodes[idx].text, p, cp, l);
                if (auto bi = cp_to_byte_.find(cp); bi != cp_to_byte_.end()) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "<0x%02X>", bi->second);
                    if (const int32_t btid = token_to_id_.find(buf); btid >= 0) {
                        out.push_back(btid);
                    }
                }
                p += l;
            }
        }
    }
}

void NexusTokenizer::encode_ordinary(const std::string& text, std::vector<int32_t>& out) const {
    if (text.empty()) return;
    const auto words = split_pretokenize(text);
    for (const auto& w : words) {
        encode_bpe_word(w, out);
    }
}

std::vector<int32_t> NexusTokenizer::encode(const std::string& text, bool add_bos_tok, bool parse_special) const {
    std::vector<int32_t> out;
    if (!loaded_) return out;
    if (add_bos_tok && add_bos_ && bos_id_ >= 0) {
        out.push_back(bos_id_);
    }
    if (text.empty()) return out;
    if (!parse_special || special_sorted_.empty()) {
        encode_ordinary(text, out);
        return out;
    }

    // Split text on longest-match special tokens first (O(N * |special|), fast with first-char check).
    size_t pos = 0;
    size_t plain_start = 0;
    while (pos < text.size()) {
        int32_t matched_id = -1;
        size_t matched_len = 0;
        const char ch = text[pos];
        if (ch == '<' || ch == '[') {
            for (const auto& sp : special_sorted_) {
                if (sp.first[0] == ch && sp.first.size() <= text.size() - pos
                        && std::memcmp(text.data() + pos, sp.first.data(), sp.first.size()) == 0) {
                    matched_id = sp.second;
                    matched_len = sp.first.size();
                    break;
                }
            }
        }
        if (matched_id >= 0) {
            if (pos > plain_start) {
                encode_ordinary(text.substr(plain_start, pos - plain_start), out);
            }
            out.push_back(matched_id);
            pos += matched_len;
            plain_start = pos;
        } else {
            ++pos;
        }
    }
    if (plain_start < text.size()) {
        encode_ordinary(text.substr(plain_start), out);
    }
    return out;
}

std::string NexusTokenizer::decode_piece(int32_t id, bool special) const {
    if (id < 0 || static_cast<size_t>(id) >= id_to_token_.size()) return "";
    const std::string& tok = id_to_token_[static_cast<size_t>(id)];
    if (is_special(id)) {
        return special ? tok : "";
    }
    uint8_t hb = 0;
    if (is_byte_hex_token(tok, hb)) {
        return std::string(1, static_cast<char>(hb));
    }
    std::string out;
    out.reserve(tok.size());
    size_t pos = 0;
    while (pos < tok.size()) {
        uint32_t cp = 0; size_t len = 1;
        decode_utf8(tok, pos, cp, len);
        if (auto it = cp_to_byte_.find(cp); it != cp_to_byte_.end()) {
            out.push_back(static_cast<char>(it->second));
        } else {
            out.append(tok, pos, len);
        }
        pos += len;
    }
    return out;
}

std::string NexusTokenizer::decode(const std::vector<int32_t>& ids, bool special) const {
    std::string out;
    for (int32_t id : ids) out += decode_piece(id, special);
    return out;
}

std::string NexusTokenizer::turn_end_marker() const noexcept {
    return is_llama3_ ? "<|eot_id|>" : "<|im_end|>\n";
}

std::string NexusTokenizer::format_chat_prompt(
    const std::string& system_prompt,
    const std::vector<std::pair<std::string, std::string>>& history,
    const std::string& user_prompt,
    bool enable_thinking,
    bool prepend_think_in_history
) const {
    std::string p;
    if (is_llama3_) {
        p += "<|begin_of_text|>";
        if (!system_prompt.empty()) {
            p += "<|start_header_id|>system<|end_header_id|>\n\n" + system_prompt + "<|eot_id|>";
        }
        for (const auto& turn : history) {
            p += "<|start_header_id|>user<|end_header_id|>\n\n" + turn.first + "<|eot_id|>";
            p += "<|start_header_id|>assistant<|end_header_id|>\n\n" + turn.second + "<|eot_id|>";
        }
        p += "<|start_header_id|>user<|end_header_id|>\n\n" + user_prompt + "<|eot_id|>";
        p += "<|start_header_id|>assistant<|end_header_id|>\n\n";
        return p;
    }

    // Qwen3.5 / ChatML exact Jinja template parity
    if (!system_prompt.empty()) {
        p += "<|im_start|>system\n" + system_prompt + "<|im_end|>\n";
    }
    for (const auto& turn : history) {
        p += "<|im_start|>user\n" + turn.first + "<|im_end|>\n";
        p += "<|im_start|>assistant\n";
        if (prepend_think_in_history && turn.second.rfind("<think>", 0) != 0) {
            p += "<think>\n\n</think>\n\n";
        }
        p += turn.second + "<|im_end|>\n";
    }
    p += "<|im_start|>user\n" + user_prompt + "<|im_end|>\n<|im_start|>assistant\n";
    if (token_to_id_.find("</think>") >= 0) {
        if (enable_thinking) {
            p += "<think>\n";
        } else {
            p += "<think>\n\n</think>\n\n";
        }
    }
    return p;
}

}  // namespace nexus::tok
