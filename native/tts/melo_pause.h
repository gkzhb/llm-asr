#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <stdexcept>
#include <string>
#include <vector>

namespace llmasr::tts {

// Original UTF-8 boundaries, before number/date normalization loses punctuation.
// This planner never opens a model and never decides whether OOV text is readable.
struct MeloTextPart { std::string text; int pause_halves = 0; };

inline bool melo_pause_valid(int milliseconds) {
    return milliseconds >= 0 && milliseconds <= 200 && milliseconds % 25 == 0;
}

inline std::size_t melo_pause_frames(int milliseconds, int halves, int sample_rate = 44100) {
    if (!melo_pause_valid(milliseconds) || halves < 0 || halves > 8 || sample_rate <= 0)
        throw std::invalid_argument("MeloTTS pause contract");
    // Positive rational duration: nearest frame, ties round up (not truncation).
    return (std::uint64_t(milliseconds) * halves * sample_rate + 1000) / 2000;
}

inline void melo_append_pause(std::vector<int16_t>& pcm, std::size_t frames, std::size_t limit) {
    // Leave at least one frame for the following readable acoustic segment.
    if (pcm.size() >= limit || frames >= limit - pcm.size())
        throw std::runtime_error("MeloTTS pause budget");
    pcm.insert(pcm.end(), frames, 0);
}

// Provider-only bounded acoustic inputs. Preserve every UTF-8 byte; prefer
// whitespace/punctuation boundaries and CJK scalar boundaries, never cut a
// contiguous ASCII word/number (in particular 3.14,1,000,12:30).
inline std::vector<std::string> melo_provider_chunks(const std::string& text) {
    std::vector<std::string> chunks;
    std::size_t begin = 0, i = 0, scalars = 0, safe = 0;
    while (i < text.size()) {
        const auto c = static_cast<unsigned char>(text[i]);
        const std::size_t width = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
        i += width;
        ++scalars;
        if (c >= 0x80 || c == ' ' || c == '\n' || c == '\r' || c == '\t') safe = i;
        if (scalars >= 64 && i < text.size()) {
            if (safe <= begin) throw std::runtime_error("MeloTTS indivisible provider text limit");
            chunks.push_back(text.substr(begin, safe - begin));
            begin = safe;
            i = begin;
            scalars = 0;
        }
    }
    if (begin < text.size()) chunks.push_back(text.substr(begin));
    return chunks;
}

inline std::vector<MeloTextPart> melo_text_parts(const std::string& text) {
    std::vector<MeloTextPart> parts;
    std::string pending;
    int pause = 0;
    const auto digit = [&](std::size_t p) { return p < text.size() && text[p] >= '0' && text[p] <= '9'; };
    for (std::size_t i = 0; i < text.size();) {
        const auto first = static_cast<unsigned char>(text[i]);
        const std::size_t width = first < 0x80 ? 1 : first < 0xE0 ? 2 : first < 0xF0 ? 3 : 4;
        const auto ch = text.substr(i, width);
        int weight = 0;
        if (ch == "," || ch == "，" || ch == "、") weight = 3;
        else if (ch == ";" || ch == ":" || ch == "；" || ch == "：") weight = 5;
        else if (ch == "." || ch == "!" || ch == "?" || ch == "。" || ch == "！" || ch == "？" ||
                 ch == "…" || ch == "\n" || ch == "\r") weight = 8;
        // Keep decimal, numeric grouping and clock fields intact for the real FSTs.
        if ((ch == "." || ch == "," || ch == ":") && i > 0 && digit(i - 1) && digit(i + width)) weight = 0;
        const bool whitespace = ch == " " || ch == "\t";
        if (pause != 0 && weight == 0 && !whitespace) {
            parts.push_back({std::move(pending), pause});
            pending.clear();
            pause = 0;
        }
        // Keep the first natural punctuation phone, not extra punctuation-only
        // acoustic spans for a cluster. The added silence still uses its maximum.
        if (pause == 0 || weight == 0) pending += ch;
        pause = std::max(pause, weight);
        i += width;
    }
    if (!pending.empty()) parts.push_back({std::move(pending), pause});
    return parts;
}

} // namespace llmasr::tts
