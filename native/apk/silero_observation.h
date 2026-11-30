#pragma once

// Fixed Silero v6.3 direct MNN, shared state pump for observation and App live capture.
// Its Java caller verifies the exact SHA-256 before passing model bytes.
#include <MNN/Interpreter.hpp>
#include <MNN/Tensor.hpp>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <stdexcept>

namespace llm_asr_vad {
constexpr std::size_t model_size = 1255144;
constexpr std::size_t frame_size = 512, context_size = 64, state_size = 256;
constexpr std::size_t min_pcm_bytes = 3200, max_pcm_bytes = 960000;
constexpr float diagnostic_threshold = 0.5f;
enum Verdict { indeterminate = 0, speech = 1, no_speech = 2 };
using Chunk = std::array<float, context_size + frame_size>;
using Recurrent = std::array<float, state_size>;

inline void require(bool ok) {
    if (!ok) throw std::runtime_error("Silero tensor/session contract");
}
inline void feed(MNN::Tensor* dst, const float* values, std::size_t count) {
    MNN::Tensor cpu(dst, MNN::Tensor::TENSORFLOW);
    require(cpu.getType() == halide_type_of<float>() && cpu.elementSize() == int(count) && cpu.host<float>());
    std::memcpy(cpu.host<float>(), values, count * sizeof(float));
    require(dst->copyFromHostTensor(&cpu));
}
inline void drain(const MNN::Tensor* src, float* values, std::size_t count) {
    MNN::Tensor cpu(src, MNN::Tensor::TENSORFLOW);
    require(cpu.getType() == halide_type_of<float>() && cpu.elementSize() == int(count) && cpu.host<float>());
    require(src->copyToHostTensor(&cpu));
    std::memcpy(values, cpu.host<float>(), count * sizeof(float));
}
inline void set_sample_rate(MNN::Tensor* rate) {
    // The admitted converter graph may fold sr. If present, require one known scalar type.
    if (!rate) return;
    MNN::Tensor cpu(rate, MNN::Tensor::TENSORFLOW);
    require(cpu.elementSize() == 1 && cpu.host<uint8_t>());
    if (cpu.getType() == halide_type_of<int32_t>()) *cpu.host<int32_t>() = 16000;
    else if (cpu.getType() == halide_type_of<int64_t>()) *cpu.host<int64_t>() = 16000;
    else require(false);
    require(rate->copyFromHostTensor(&cpu));
}

class Session {
    std::unique_ptr<MNN::Interpreter> net_;
    MNN::Session* session_ = nullptr;
    MNN::Tensor *audio_ = nullptr, *state_ = nullptr;
    const MNN::Tensor *probability_ = nullptr, *next_ = nullptr;
public:
    explicit Session(const uint8_t* model, std::size_t size)
        : net_(MNN::Interpreter::createFromBuffer(model, size)) {
        require(bool(net_));
        MNN::BackendConfig backend;
        backend.precision = MNN::BackendConfig::Precision_High;
        MNN::ScheduleConfig config;
        config.type = MNN_FORWARD_CPU;
        config.backupType = MNN_FORWARD_CPU;
        config.numThread = 1;
        config.backendConfig = &backend;
        session_ = net_->createSession(config);
        require(session_);
        // The one ScheduleConfig above gives one direct Interpreter pipeline;
        // verify its actual backend, independent of any Express TLS scope.
        int32_t backendType = -1;
        require(net_->getSessionInfo(session_, MNN::Interpreter::BACKENDS, &backendType) &&
                (backendType == MNN_FORWARD_CPU || backendType == MNN_FORWARD_CPU_EXTENSION));
        audio_ = net_->getSessionInput(session_, "input");
        state_ = net_->getSessionInput(session_, "state");
        require(audio_ && state_);
        net_->resizeTensor(audio_, {1, int(frame_size + context_size)});
        net_->resizeTensor(state_, {2, 1, 128});
        net_->resizeSession(session_);
        const auto& inputs = net_->getSessionInputAll(session_);
        const auto rate = inputs.find("sr");
        set_sample_rate(rate == inputs.end() ? nullptr : rate->second);
        probability_ = net_->getSessionOutput(session_, "output");
        next_ = net_->getSessionOutput(session_, "stateN");
        require(probability_ && next_);
    }
    // Interpreter owns its sessions; its destructor destroys them, including
    // partial construction. The stream owns its recurrent state for one recording.
    float step(const Chunk& chunk, Recurrent& state) {
        feed(audio_, chunk.data(), chunk.size());
        feed(state_, state.data(), state.size());
        require(net_->runSession(session_) == MNN::NO_ERROR);
        float p = 0;
        drain(probability_, &p, 1);
        drain(next_, state.data(), state.size());
        require(std::isfinite(p) && p >= 0 && p <= 1);
        require(std::all_of(state.begin(), state.end(), [](float x) { return std::isfinite(x); }));
        return p;
    }
};

class Stream {
    Session session_;
    Chunk chunk_{};
    Recurrent state_{};
    std::size_t consumed_ = 0;
    bool can_step_ = true;
public:
    Stream(const uint8_t* model, std::size_t size) : session_(model, size) {}
    float step(const int16_t* frame, std::size_t count) {
        require(can_step_ && frame && count > 0 && count <= frame_size &&
                count <= max_pcm_bytes / 2 - consumed_);
        can_step_ = false; // Neither an uncertain native step nor a final short frame is replayable.
        std::fill(chunk_.begin() + context_size, chunk_.end(), 0.0f);
        for (std::size_t i = 0; i < count; ++i)
            chunk_[context_size + i] = float(frame[i]) / 32768.0f;
        const float score = session_.step(chunk_, state_);
        std::copy(chunk_.end() - context_size, chunk_.end(), chunk_.begin());
        consumed_ += count;
        can_step_ = count == frame_size;
        return score;
    }
};

inline bool valid_pcm(std::size_t size) {
    return size >= min_pcm_bytes && size <= max_pcm_bytes && (size & 1) == 0;
}

template<class Cancelled>
Verdict observe(const uint8_t* model, std::size_t size, const uint8_t* pcm,
                std::size_t bytes, Cancelled cancelled) {
    if (!model || size != model_size || !pcm || !valid_pcm(bytes) || cancelled()) return indeterminate;
    Stream stream(model, size);
    std::array<int16_t, frame_size> frame{};
    bool detected = false;
    const std::size_t samples = bytes / 2;
    for (std::size_t offset = 0; offset < samples; offset += frame_size) {
        if (cancelled()) return indeterminate;
        const auto count = std::min(frame_size, samples - offset);
        for (std::size_t i = 0; i < count; ++i) {
            const auto p = 2 * (offset + i);
            const int raw = int(pcm[p]) | (int(pcm[p + 1]) << 8);
            frame[i] = static_cast<int16_t>(raw < 32768 ? raw : raw - 65536);
        }
        const float p = stream.step(frame.data(), count);
        detected = detected || p >= diagnostic_threshold;
    }
    if (cancelled()) return indeterminate;
    return detected ? speech : no_speech;
}
}  // namespace llm_asr_vad
