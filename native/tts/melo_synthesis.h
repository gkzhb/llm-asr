#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace llmasr::tts {

struct MeloCancelled {};

// A request owns all native state to completion. A cancelled request does
// not return partial samples; an in-flight graph is not preempted.
std::vector<int16_t> synthesize_melo(const std::string& verified_root, const std::string& utf8,
                                     const std::function<bool()>& cancelled, int pause_ms = 0, bool provider = false);

} // namespace llmasr::tts
