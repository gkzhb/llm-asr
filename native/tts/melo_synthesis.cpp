#include "melo_synthesis.h"
#include "melo_acoustic.h"

#include <kaldifst/csrc/text-normalizer.h>
#include <sherpa-mnn/csrc/melo-tts-lexicon.h>

#include <fstream>
#include <stdexcept>
#include <string>

namespace llmasr::tts {
namespace {

// Shared with the JNI input cap. Reject NUL, overlong forms, isolated UTF-16
// surrogates, and malformed UTF-8 before invoking third-party frontends.
bool valid_text(const std::string& text) {
    if (text.empty() || text.size() > 576) return false;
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

std::vector<sherpa_mnn::TokenIDs> phonemes(const std::string& root, const std::string& text) {
    kaldifst::TextNormalizer date(read_rules(root + "/date.fst"));
    kaldifst::TextNormalizer number(read_rules(root + "/number.fst"));
    auto normalized = number.Normalize(date.Normalize(text));
    if (normalized.empty() || normalized.size() > 3072)
        throw std::runtime_error("MeloTTS normalization limit");
    sherpa_mnn::OfflineTtsVitsModelMetaData meta{};
    meta.is_melo_tts = true;
    meta.sample_rate = MeloAcoustic::sample_rate;
    sherpa_mnn::MeloTtsLexicon lexicon(root + "/lexicon.txt", root + "/tokens.txt", root + "/dict", meta, false);
    return lexicon.ConvertTextToTokenIds(normalized);
}

} // namespace

std::vector<int16_t> synthesize_melo(const std::string& verified_root, const std::string& utf8,
                                     const std::function<bool()>& cancelled) {
    if (verified_root.empty() || verified_root.front() != '/' || !valid_text(utf8))
        throw std::invalid_argument("MeloTTS input contract");
    checkpoint(cancelled);
    const auto sentences = phonemes(verified_root, utf8);
    if (sentences.empty() || sentences.size() > 24)
        throw std::runtime_error("MeloTTS has no supported text or too many sentences");
    checkpoint(cancelled);
    MeloAcoustic acoustic(verified_root + "/model.mnn");
    std::vector<int16_t> result;
    for (const auto& sentence : sentences) {
        checkpoint(cancelled);
        auto part = acoustic.synthesize(sentence.tokens, sentence.tones, MeloAcoustic::max_samples - result.size());
        result.insert(result.end(), part.begin(), part.end());
    }
    checkpoint(cancelled);
    return result;
}

} // namespace llmasr::tts
