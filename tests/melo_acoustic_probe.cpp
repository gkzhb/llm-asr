#include "native/tts/melo_acoustic.h"

#include <algorithm>
#include <iostream>

int main(int argc, char** argv) {
    using llmasr::tts::MeloAcoustic;
    if (argc != 2) return 2;
    try {
        MeloAcoustic m(argv[1]);
        // Synthetic pre-phonemized token vectors, not a front-end or text synthesis test.
        std::vector<int> phones{29, 32, 31, 76, 29, 32, 31, 76, 107};
        std::vector<int> tones{1, 1, 3, 3, 1, 1, 3, 3, 0};
        auto run = [&]() { return m.synthesize(phones, tones, MeloAcoustic::sample_rate * 5); };
        auto rejects = [&](const std::vector<int>& x, const std::vector<int>& t, std::size_t cap) {
            try { (void)m.synthesize(x, t, cap); }
            catch (const std::runtime_error&) { return; }
            throw std::logic_error("acoustic negative unexpectedly accepted");
        };
        rejects(phones, {}, MeloAcoustic::max_samples);
        rejects({112}, {1}, MeloAcoustic::max_samples);
        rejects(phones, tones, 1);
        auto result = run();
        if (result.size() < 4410 || std::none_of(result.begin(), result.end(), [](int n) { return n > 64 || n < -64; }))
            throw std::logic_error("near-silent or too short acoustic result");
        if (result != run()) throw std::logic_error("acoustic output changed for identical input");
        std::cout << "Melo acoustic CPU: " << result.size() << " nonempty, bounded PCM samples\n";
    } catch (const std::exception& e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
}
