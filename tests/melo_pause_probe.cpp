#include "native/tts/melo_synthesis.h"
#include "native/tts/melo_pause.h"
#include <algorithm>
#include <iostream>
#include <stdexcept>

static void require(bool ok) { if (!ok) throw std::runtime_error("pause contract"); }
int main(int argc, char** argv) {
    using namespace llmasr::tts;
    if (argc != 2) return 2;
    try {
        require(melo_pause_frames(25, 3) == 1654 && melo_pause_frames(25, 5) == 2756 && melo_pause_frames(100, 8) == 17640);
        require(melo_text_parts("3.14/1,000/12:30").size() == 1);
        std::vector<int16_t> budget{1, 2};
        melo_append_pause(budget, 2, 5);
        require(budget == std::vector<int16_t>({1,2,0,0}));
        try { melo_append_pause(budget, 1, 5); return 6; } catch (const std::runtime_error&) {}
        try { melo_append_pause(budget, 0, 4); return 7; } catch (const std::runtime_error&) {}
        const auto chunks = melo_provider_chunks("你好，世界。" + std::string(30, ' ') + "3.14 1,000 12:30" + std::string(30, ' ') + "再见。再见。再见。再见。再见。再见。再见。");
        std::string rejoined;
        for (const auto& chunk : chunks) rejoined += chunk;
        require(rejoined == "你好，世界。" + std::string(30, ' ') + "3.14 1,000 12:30" + std::string(30, ' ') + "再见。再见。再见。再见。再见。再见。再见。");
        const auto cluster = melo_text_parts("甲，；！\n乙");
        require(cluster.size() == 2 && cluster.front().pause_halves == 8);
        const std::string root = argv[1];
        const auto no_cancel = [] { return false; };
        // True acoustic PCM: adding a comma pause must preserve both existing spans byte-for-byte.
        const std::string text = "你好，世界。";
        const auto legacy = synthesize_melo(root, text, no_cancel, 0);
        const auto left = synthesize_melo(root, "你好，", no_cancel, 0);
        const auto right = synthesize_melo(root, "世界。", no_cancel, 0);
        require(legacy.size() == left.size() + right.size());
        require(std::equal(left.begin(), left.end(), legacy.begin()));
        require(std::equal(right.begin(), right.end(), legacy.begin() + left.size()));
        for (int base : {0, 25, 100, 200}) {
            const auto pcm = synthesize_melo(root, text, no_cancel, base);
            const auto frames = melo_pause_frames(base, 3);
            require(pcm.size() == left.size() + frames + right.size());
            require(std::equal(left.begin(), left.end(), pcm.begin()));
            require(std::all_of(pcm.begin() + left.size(), pcm.begin() + left.size() + frames, [](int x) { return x == 0; }));
            require(std::equal(right.begin(), right.end(), pcm.begin() + left.size() + frames));
            std::cout << "PASS true PCM comma timeline base=" << base << " frames=" << frames << '\n';
        }
        // Actual frontend does not split semicolon/colon/顿号/newline/ellipsis itself.
        for (const auto& entry : std::vector<std::pair<std::string, int>>{{"、",3},{"；",5},{":",5},{"…",8},{"\n",8},{"，；！\n",8}}) {
            const auto pcm = synthesize_melo(root, "你好" + entry.first + "世界", no_cancel, 25);
            const auto a = synthesize_melo(root, "你好" + entry.first.substr(0, entry.first.front() < 0 ? 3 : 1), no_cancel, 0);
            const auto b = synthesize_melo(root, "世界", no_cancel, 0);
            const auto frames = melo_pause_frames(25, entry.second);
            require(pcm.size() == a.size() + frames + b.size());
            require(std::equal(a.begin(), a.end(), pcm.begin()));
            require(std::equal(b.begin(), b.end(), pcm.begin() + a.size() + frames));
            std::cout << "PASS real frontend non-legacy boundary frames=" << frames << '\n';
        }
        const auto merged = synthesize_melo(root, "你好，🙂；世界", no_cancel, 25);
        const auto merged_left = synthesize_melo(root, "你好，", no_cancel, 0);
        const auto merged_right = synthesize_melo(root, "世界", no_cancel, 0);
        require(merged.size() == merged_left.size() + melo_pause_frames(25, 5) + merged_right.size());
        require(synthesize_melo(root, "你好，🙂；", no_cancel, 100) == merged_left);
        std::string dense;
        for (int i = 0; i < 25; ++i) dense += "一；";
        const auto dense_pcm = synthesize_melo(root, dense, no_cancel, 100);
        require(!dense_pcm.empty() && dense_pcm.size() <= 30 * 44100);
        std::string long_text;
        for (int i = 0; i < 36; ++i) long_text += "你好，世界。";
        require(long_text.size() > 576);
        const auto long_pcm = synthesize_melo(root, long_text, no_cancel, 100, true);
        require(long_pcm.size() > 30 * 44100 && long_pcm.size() <= 120 * 44100);
        try { (void)synthesize_melo(root, long_text, no_cancel, 100); return 8; } catch (const std::invalid_argument&) {}
        try { (void)synthesize_melo(root, std::string(65, 'a'), no_cancel, 0, true); return 9; } catch (const std::runtime_error&) {}
        std::cout << "PASS provider over192 actual PCM one frontend/acoustic request and dense25 semicolon spans\n";
        const auto last = synthesize_melo(root, "你好。", no_cancel, 0);
        require(last == synthesize_melo(root, "你好。", no_cancel, 100));
        require(synthesize_melo(root, "3.14 1,000 12:30", no_cancel, 0) == synthesize_melo(root, "3.14 1,000 12:30", no_cancel, 100));
        try { (void)synthesize_melo(root, "，；\n", no_cancel, 100); return 3; } catch (const std::runtime_error&) {}
        try { (void)synthesize_melo(root, text, [] { return true; }, 100); return 4; } catch (const MeloCancelled&) {}
        try { (void)synthesize_melo(root, text, no_cancel, 26); return 5; } catch (const std::invalid_argument&) {}
        std::cout << "PASS true native pause timeline/zero legacy/numeric/terminal/empty/cancel validation\n";
    } catch (const std::exception&) { std::cerr << "FAIL true native pause contract\n"; return 1; }
}
