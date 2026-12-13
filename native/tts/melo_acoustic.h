#pragma once

#include <MNN/expr/ExecutorScope.hpp>
#include <MNN/expr/Module.hpp>
#include <MNN/expr/NeuralNetWorkOp.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace llmasr::tts {

// Used only after complete model-package verification. Each instance lives and
// dies on one worker; PCM is the only value allowed to escape its MNN scope.
class MeloAcoustic final {
public:
    static constexpr int sample_rate = 44100;
    static constexpr std::size_t max_tokens = 256; // before blank insertion
    static constexpr std::size_t max_samples = sample_rate * 30;
    static constexpr std::size_t model_size = 85829760;

    explicit MeloAcoustic(const std::string& verified_model_path)
        : executor_(make_executor()), scope_(executor_), runtime_(make_runtime()),
          model_(open(verified_model_path, runtime_)) {}
    MeloAcoustic(const MeloAcoustic&) = delete;
    MeloAcoustic& operator=(const MeloAcoustic&) = delete;

    std::vector<int16_t> synthesize(const std::vector<int>& phones, const std::vector<int>& tones,
                                    std::size_t samples_budget) {
        require(!phones.empty() && phones.size() <= max_tokens && phones.size() == tones.size() &&
                samples_budget > 0 && samples_budget <= sample_rate * 120u);
        auto x = with_blanks(phones, 112);
        auto t = with_blanks(tones, 32);
        const int length = static_cast<int>(x.size()), speaker = 1;
        const float noise = 0, speed = 1;
        auto out = model_->onForward({tensor(x.data(), {1, length}), tensor(&length, {1}),
                                     tensor(t.data(), {1, length}), tensor(&speaker, {1}),
                                     tensor(&noise, {1}), tensor(&speed, {1}), tensor(&noise, {1})});
        require(out.size() == 1 && out.front().get());
        auto& audio = out.front();
        auto* info = audio->getInfo();
        require(info && info->type == halide_type_of<float>() && !info->dim.empty() && info->dim.size() <= 3);
        std::size_t count = 1;
        for (int dim : info->dim) {
            require(dim > 0 && std::size_t(dim) <= samples_budget / count);
            count *= dim;
        }
        const auto* data = audio->readMap<float>();
        require(data);
        std::vector<int16_t> pcm;
        pcm.reserve(count);
        for (std::size_t i = 0; i < count; ++i) {
            require(std::isfinite(data[i]));
            pcm.push_back(static_cast<int16_t>(std::lround(std::clamp(data[i], -1.0f, 1.0f) * 32767.0f)));
        }
        return pcm;
    }

private:
    using Executor = MNN::Express::Executor;
    using Runtime = Executor::RuntimeManager;
    using Module = MNN::Express::Module;

    static void require(bool valid) {
        if (!valid) throw std::runtime_error("MeloTTS acoustic contract failed");
    }
    static MNN::BackendConfig backend() {
        MNN::BackendConfig config;
        config.memory = MNN::BackendConfig::Memory_Low;
        return config;
    }
    static std::shared_ptr<Executor> make_executor() {
        auto executor = Executor::newExecutor(MNN_FORWARD_CPU, backend(), 2);
        require(bool(executor));
        return executor;
    }
    static std::shared_ptr<Runtime> make_runtime() {
        auto config = backend();
        MNN::ScheduleConfig schedule;
        schedule.type = schedule.backupType = MNN_FORWARD_CPU;
        schedule.numThread = 2;
        schedule.backendConfig = &config;
        std::shared_ptr<Runtime> runtime(Runtime::createRuntimeManager(schedule), &Runtime::destroy);
        require(bool(runtime));
        return runtime;
    }
    static std::unique_ptr<Module> open(const std::string& p, const std::shared_ptr<Runtime>& runtime) {
        Module::Config cfg;
        cfg.rearrange = true;
        // The Java store already verifies all model bytes and owns the private
        // generation. Loading from memory avoids MNN's path-bearing diagnostics
        // or its automatic .weight sidecar when reopening a verified file.
        std::ifstream file(p, std::ios::ate | std::ios::binary);
        require(file && file.tellg() == static_cast<std::streamoff>(model_size));
        file.seekg(0);
        std::vector<uint8_t> model_bytes(model_size);
        require(bool(file.read(reinterpret_cast<char*>(model_bytes.data()), model_bytes.size())) &&
                file.peek() == std::char_traits<char>::eof());
        std::unique_ptr<Module> module(Module::load({}, {}, model_bytes.data(), model_bytes.size(), runtime, &cfg));
        const auto* info = module ? module->getInfo() : nullptr;
        require(info && info->inputNames == std::vector<std::string>{"x", "x_lengths", "tones", "sid",
                    "noise_scale", "length_scale", "noise_scale_w"} && info->outputNames == std::vector<std::string>{"y"});
        const auto& meta = info->metaData;
        require(meta.at("model_type") == "melo-vits" && meta.at("version") == "2" &&
                meta.at("sample_rate") == "44100" && meta.at("n_speakers") == "1" &&
                meta.at("speaker_id") == "1" && meta.at("add_blank") == "1");
        return module;
    }
    template <typename T>
    static MNN::Express::VARP tensor(const T* data, MNN::Express::INTS dims) {
        auto v = MNN::Express::_Const(data, dims, MNN::Express::NCHW, halide_type_of<T>());
        require(v.get());
        return v;
    }
    static std::vector<int> with_blanks(const std::vector<int>& seq, int upper_bound) {
        std::vector<int> result(2 * seq.size() + 1, 0);
        for (std::size_t i = 0; i < seq.size(); ++i) {
            require(seq[i] >= 0 && seq[i] < upper_bound);
            result[2 * i + 1] = seq[i];
        }
        return result;
    }

    std::shared_ptr<Executor> executor_;
    MNN::Express::ExecutorScope scope_;
    std::shared_ptr<Runtime> runtime_;
    std::unique_ptr<Module> model_;
};

} // namespace llmasr::tts
