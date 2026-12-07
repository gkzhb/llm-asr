#include "native/tts/melo_synthesis.h"

#include <algorithm>
#include <iostream>
#include <stdexcept>

int main(int argc, char** argv) {
    using namespace llmasr::tts;
    if (argc != 2) return 2;
    const std::string root(argv[1]);
    try {
        try {
            (void)synthesize_melo(root, std::string("\x80", 1), [] { return false; });
            return 3;
        } catch (const std::invalid_argument&) { }
        try {
            (void)synthesize_melo(root, "取消测试", [] { return true; });
            return 4;
        } catch (const MeloCancelled&) { }
        const std::string lines[] = {
            "这是离线语音合成测试。请慢慢读完这句话。",
            "今天是2026年12月4日，室温21.5摄氏度。The meeting starts at nine.",
        };
        for (const auto& line : lines) {
            const auto pcm = synthesize_melo(root, line, [] { return false; });
            if (pcm.size() < 4410 || pcm.size() > 30 * 44100 ||
                std::none_of(pcm.begin(), pcm.end(), [](int x) { return x > 64 || x < -64; }))
                throw std::runtime_error("unusable PCM");
            std::cout << pcm.size() << " PCM16 samples\n";
        }
        try {
            (void)synthesize_melo(root + "/missing", "文件错误测试", [] { return false; });
            return 5;
        } catch (const std::exception&) { }
    } catch (const std::exception&) {
        // Do not surface third-party exception content.
        std::cerr << "MeloTTS text probe failed\n";
        return 1;
    }
}
