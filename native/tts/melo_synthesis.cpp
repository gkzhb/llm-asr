#include "melo_synthesis.h"
#include "melo_acoustic.h"
#include "melo_pause.h"

#include <kaldifst/csrc/text-normalizer.h>
#include <sherpa-mnn/csrc/melo-tts-lexicon.h>

#include <fstream>
#include <stdexcept>
#include <string>

namespace llmasr::tts {
namespace {

// Shared with the JNI input cap. Reject NUL, overlong forms, isolated UTF-16
// surrogates, and malformed UTF-8 before invoking third-party frontends.
bool valid_text(const std::string& text, bool provider) {
    if (text.empty() || text.size() > (provider ? 3072u : 576u)) return false;
    for (std::size_t i = 0; i < text.size();) {
        const unsigned char first = text[i++];
        if (first < 0x80) {
            if (first < 32 && first != '\n' && first != '\r' && first != '\t') return false;
            continue;
        }
        const int tails = first >= 0xF0 ? 3 : first >= 0xE0 ? 2 : first >= 0xC2 ? 1 : 0;
        if (first < 0xC2 || first > 0xF4 || text.size() - i < std::size_t(tails)) return false;
        const unsigned char second = text[i];
        if ((first == 0xE0 && second < 0xA0) || (first == 0xED && second >= 0xA0) ||
            (first == 0xF0 && second < 0x90) || (first == 0xF4 && second >= 0x90)) return false;
        for (int z = 0; z < tails; ++z) {
            if ((static_cast<unsigned char>(text[i++]) & 0xC0) != 0x80) return false;
        }
    }
    return true;
}

void checkpoint(const std::function<bool()>& cancelled) {
    if (cancelled && cancelled()) throw MeloCancelled{};
}

std::unique_ptr<fst::StdConstFst> read_rules(const std::string& path) {
    // Both admitted FSTs are binary standard VectorFst files. Avoid Kaldi's
    // filename/pipe/stdin dispatcher, and own the read result even on failure.
    std::ifstream file(path, std::ios::binary);
    if (!file) throw std::runtime_error("MeloTTS rules unavailable");
    std::unique_ptr<fst::StdVectorFst> input(fst::StdVectorFst::Read(file, fst::FstReadOptions("melo")));
    if (!input) throw std::runtime_error("MeloTTS rules invalid");
    return std::make_unique<fst::StdConstFst>(*input);
}

struct SpeechPart { sherpa_mnn::TokenIDs phones; std::size_t pause_before = 0; };

std::string readable_text(const std::string& text) {
    std::string result;
    const std::string ignored = "，、；：。！？…“”‘’（）【】《》";
    for (std::size_t i = 0; i < text.size();) {
        const auto first = static_cast<unsigned char>(text[i]);
        const std::size_t width = first < 0x80 ? 1 : first < 0xE0 ? 2 : first < 0xF0 ? 3 : 4;
        const auto ch = text.substr(i, width);
        if (first < 0x80 ? ((first >= '0' && first <= '9') || (first >= 'A' && first <= 'Z') ||
                           (first >= 'a' && first <= 'z')) : ignored.find(ch) == std::string::npos) result += ch;
        i += width;
    }
    return result;
}

std::vector<SpeechPart> phonemes(const std::string& root, const std::string& text, int pause_ms,
                                 const std::function<bool()>& cancelled, bool provider) {
    kaldifst::TextNormalizer date(read_rules(root + "/date.fst"));
    kaldifst::TextNormalizer number(read_rules(root + "/number.fst"));
    sherpa_mnn::OfflineTtsVitsModelMetaData meta{};
    meta.is_melo_tts = true;
    meta.sample_rate = MeloAcoustic::sample_rate;
    sherpa_mnn::MeloTtsLexicon lexicon(root + "/lexicon.txt", root + "/tokens.txt", root + "/dict", meta, false);
    const auto normalize = [&](const std::string& input) {
        auto normalized = number.Normalize(date.Normalize(input));
        if (normalized.empty() || normalized.size() > 3072)
            throw std::runtime_error("MeloTTS normalization limit");
        return normalized;
    };
    std::vector<SpeechPart> result;
    if (pause_ms == 0 && !provider) {
        // Exact v35 frontend calls and phone order, including its natural punctuation.
        for (auto& ids : lexicon.ConvertTextToTokenIds(normalize(text))) result.push_back({std::move(ids), 0});
        return result;
    }
    int pending_pause = 0;
    const auto pieces = pause_ms == 0 ? std::vector<MeloTextPart>{{text, 0}} : melo_text_parts(text);
    for (const auto& part : pieces) {
        checkpoint(cancelled);
        if (readable_text(part.text).empty()) {
            pending_pause = std::max(pending_pause, part.pause_halves);
            continue;
        }
        const auto chunks = provider ? melo_provider_chunks(part.text) : std::vector<std::string>{part.text};
        for (const auto& chunk : chunks) {
            checkpoint(cancelled);
            const auto normalized = normalize(chunk);
            const auto readable = readable_text(normalized);
            // Real frontend decides OOV support; punctuation-only spans never buy silence.
            if (!readable.empty() && !lexicon.ConvertTextToTokenIds(readable).empty()) {
                auto phones = lexicon.ConvertTextToTokenIds(normalized);
                bool first = true;
                for (auto& ids : phones) {
                    result.push_back({std::move(ids), first && !result.empty() ? melo_pause_frames(pause_ms, pending_pause) : 0});
                    first = false;
                }
                if (!phones.empty()) pending_pause = 0;
            }
        }
        pending_pause = std::max(pending_pause, part.pause_halves);
    }
    return result;
}

} // namespace

std::vector<int16_t> synthesize_melo(const std::string& verified_root, const std::string& utf8,
                                     const std::function<bool()>& cancelled, int pause_ms, bool provider) {
    if (verified_root.empty() || verified_root.front() != '/' || !valid_text(utf8, provider) || !melo_pause_valid(pause_ms))
        throw std::invalid_argument("MeloTTS input contract");
    checkpoint(cancelled);
    const auto sentences = phonemes(verified_root, utf8, pause_ms, cancelled, provider);
    const std::size_t span_limit = provider ? 1024 : pause_ms == 0 ? 24 : 192;
    if (sentences.empty() || sentences.size() > span_limit)
        throw std::runtime_error("MeloTTS has no supported text or too many sentences");
    checkpoint(cancelled);
    MeloAcoustic acoustic(verified_root + "/model.mnn");
    std::vector<int16_t> result;
    const std::size_t budget = MeloAcoustic::sample_rate * (provider ? 120u : 30u);
    for (const auto& sentence : sentences) {
        checkpoint(cancelled);
        melo_append_pause(result, sentence.pause_before, budget);
        checkpoint(cancelled);
        auto part = acoustic.synthesize(sentence.phones.tokens, sentence.phones.tones, budget - result.size());
        result.insert(result.end(), part.begin(), part.end());
    }
    checkpoint(cancelled);
    return result;
}

} // namespace llmasr::tts
