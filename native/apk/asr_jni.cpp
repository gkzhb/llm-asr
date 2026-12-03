// This terminal policy is shared verbatim with the bounded controlled-port probe.
// Android production never defines LLM_ASR_TERMINAL_POLICY_ONLY.
namespace llm_asr_terminal {
template<class OwnedGraph>
bool complete(OwnedGraph& graph) noexcept {
    // drain() must join real host work and check all queues, even after an error.
    if (!graph.drain()) { graph.quarantine(); return false; }
    graph.dispose();
    return true;
}
}
#ifndef LLM_ASR_TERMINAL_POLICY_ONLY
#include <jni.h>
#include "llm/llm.hpp"
#include "model_graph_policy.h"
#include "silero_observation.h"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <memory>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#ifndef LLM_ASR_ENGINE_FACTORY
#define LLM_ASR_ENGINE_FACTORY MNN::Transformer::Llm::createLLM
#endif
#ifndef LLM_ASR_RESPONSE
#define LLM_ASR_RESPONSE(engine, prompt, stream) (engine)->response((prompt), (stream))
#endif
#ifndef LLM_ASR_PRIMARY
#define LLM_ASR_PRIMARY(engine) (engine)->primaryBackend()
#endif
#ifndef LLM_ASR_PROCESSOR
#define LLM_ASR_PROCESSOR(engine) (engine)->processorBackend()
#endif
#ifndef LLM_ASR_COMPLETE_WORK
#define LLM_ASR_COMPLETE_WORK(engine) (engine)->completeAsrWork()
#endif
#ifndef LLM_ASR_COMPLETE_REQUEST
#define LLM_ASR_COMPLETE_REQUEST(engine) (engine)->completeAsrRequest()
#endif
#ifndef LLM_ASR_DESTROY_TERMINAL
#define LLM_ASR_DESTROY_TERMINAL(engine) Llm::destroyAsrTerminal(engine)
#endif
namespace {
using MNN::Transformer::Llm;
using MNN::Transformer::LlmStatus;
using Clock = std::chrono::steady_clock;
constexpr int PHASE_MODEL_LOAD_STARTED=1, PHASE_MODEL_LOAD_COMPLETED=2;
constexpr int PHASE_INFERENCE_STARTED=3, PHASE_INFERENCE_COMPLETED=4;
std::mutex engine_mutex;
std::atomic<bool> engine_poisoned{false};
thread_local bool native_entry_active=false;
struct NativeEntry {
    bool entered;
    NativeEntry() : entered(!native_entry_active) { if (entered) native_entry_active=true; }
    ~NativeEntry() { if (entered) native_entry_active=false; }
};
std::unique_ptr<Llm> resident;
std::string resident_config, resident_cache;
struct RequestGraph;
RequestGraph* gpu_resident=nullptr;
bool closeGpuResident() noexcept;
void requireGpuWorker();
struct LiveSilero {
    llm_asr_vad::Stream stream;
    const std::thread::id owner = std::this_thread::get_id();
    const jlong id;
    Llm* const engine; // Identity only. May no longer be alive after a failed ASR request.
    const bool gpu;
    bool failed = false;
    LiveSilero(const uint8_t* model, std::size_t size, jlong id, Llm* engine, bool gpu)
        : stream(model, size), id(id), engine(engine), gpu(gpu) {}
};
LiveSilero* live_silero = nullptr; // Never destroyed by a process-exit destructor on another thread.
jlong silero_generation = 0;
LiveSilero& ownedSilero(jlong id) {
    if (!live_silero || live_silero->id != id || live_silero->owner != std::this_thread::get_id())
        throw std::runtime_error("Silero stream owner mismatch");
    return *live_silero;
}
void requireNoSilero() {
    if (live_silero) throw std::runtime_error("Silero stream still owned");
}
const char* last_report=nullptr;
constexpr const char* CPU_REPORT="v1 cpu cpu cpu resident 0";
constexpr const char* GPU_REPORT="v1 opencl opencl cpu resident 0";
constexpr const char* POISON_FAILURE="OpenCL completion unconfirmed; inference disabled until full process restart; resources retained";
void healthy() { if (engine_poisoned.load()) throw std::runtime_error(POISON_FAILURE); }
void evict() {
    // A quarantined graph is deliberately never owned by a static destructor.
    if (engine_poisoned.load()) return;
    if (!closeGpuResident()) return;
    resident.reset(); resident_config.clear(); resident_cache.clear(); last_report=nullptr;
}
struct EvictUnlessCommitted {
    bool committed=false;
    ~EvictUnlessCommitted() { if (!committed) evict(); }
};
std::string utf(JNIEnv* env,jstring input) {
    if (!input) throw std::runtime_error("Missing native input");
    const char* chars=env->GetStringUTFChars(input,nullptr);
    if (!chars) throw std::runtime_error("Cannot read native input");
    struct Guard { JNIEnv* env; jstring input; const char* chars;
        ~Guard() { env->ReleaseStringUTFChars(input,chars); }
    } guard{env,input,chars};
    return std::string(chars); // no borrowed Java pointer survives this call
}
constexpr std::size_t MAX_CONTEXT_BYTES=1024; // App passes an ASCII-space-joined list.
bool contextControl(uint32_t cp) {
    if (cp < 0x20 || (cp >= 0x7f && cp <= 0x9f)) return true;
    // Unicode 16 format controls (Cf), plus line/paragraph separators, including non-BMP.
    constexpr uint32_t ranges[][2] = {
        {0xad,0xad}, {0x600,0x605}, {0x61c,0x61c}, {0x6dd,0x6dd}, {0x70f,0x70f},
        {0x890,0x891}, {0x8e2,0x8e2}, {0x180e,0x180e}, {0x200b,0x200f}, {0x2028,0x202e},
        {0x2060,0x2064}, {0x2066,0x206f}, {0xfeff,0xfeff}, {0xfff9,0xfffb}, {0x110bd,0x110bd},
        {0x110cd,0x110cd}, {0x13430,0x1343f}, {0x1bca0,0x1bca3}, {0x1d173,0x1d17a},
        {0xe0001,0xe0001}, {0xe0020,0xe007f}
    };
    for (const auto& range : ranges) if (cp >= range[0] && cp <= range[1]) return true;
    return false;
}
uint32_t readScalar(const jchar* chars, jsize size, jsize& i) {
    const uint32_t first=chars[i++];
    if (first < 0xd800 || first > 0xdfff) return first;
    if (first >= 0xdc00 || i == size || chars[i] < 0xdc00 || chars[i] > 0xdfff)
        throw std::runtime_error("Invalid UTF-16 request input");
    return 0x10000 + ((first - 0xd800) << 10) + (chars[i++] - 0xdc00);
}
void appendUtf8(std::string& out, uint32_t cp) {
    const auto add=[&](uint32_t byte) { out.push_back(static_cast<char>(byte)); };
    if (cp < 0x80) { add(cp); return; }
    if (cp < 0x800) add(0xc0 | (cp >> 6));
    else if (cp < 0x10000) add(0xe0 | (cp >> 12));
    else { add(0xf0 | (cp >> 18)); add(0x80 | ((cp >> 12) & 0x3f)); }
    if (cp >= 0x800) add(0x80 | ((cp >> 6) & 0x3f));
    add(0x80 | (cp & 0x3f));
}
std::string requestUtf8(JNIEnv* env, jstring input, bool context) {
    if (!input) throw std::runtime_error("Missing native input");
    const auto size=env->GetStringLength(input);
    if (context && static_cast<std::size_t>(size) > MAX_CONTEXT_BYTES)
        throw std::runtime_error("Invalid hotword context");
    if (size == 0) return {};
    const auto* chars=env->GetStringChars(input,nullptr);
    if (!chars) throw std::runtime_error("Cannot read native input");
    struct Guard { JNIEnv* env; jstring input; const jchar* chars;
        ~Guard() { env->ReleaseStringChars(input,chars); }
    } guard{env,input,chars};
    std::string out;
    for (jsize i=0; i<size;) {
        const auto cp=readScalar(chars,size,i);
        // All Qwen/Omni control markers use angle brackets. No markup from terms.
        if (cp == 0 || (context && (cp == '<' || cp == '>' || contextControl(cp))))
            throw std::runtime_error("Invalid native text input");
        appendUtf8(out,cp);
        if (context && out.size() > MAX_CONTEXT_BYTES) throw std::runtime_error("Invalid hotword context");
    }
    return out;
}
// Fixed Qwen3-ASR role template; user terms are data, never Jinja source or config.
// The only Omni tag is code-owned; its separately bound file is never prompt text.
constexpr const char* ASR_AUDIO_PART="asr-wav";
std::string contextualPrompt(const std::string& context, const std::string& language) {
    std::string prompt="<|im_start|>system\n";
    prompt+=context;
    prompt+="<|im_end|>\n<|im_start|>user\n<audio>";
    prompt+=ASR_AUDIO_PART;
    prompt+="</audio><|im_end|>\n<|im_start|>assistant\n";
    if (language != "auto") prompt+="language "+language+"<asr_text>";
    return prompt;
}
void requireAudioTokens(const std::vector<int>& ids) {
    // Fixed package contract (ModelPackagePolicy): Omni inserts these boundaries
    // and at least one pad only when the Qwen3-ASR audio encoder supplied input.
    constexpr int start=151669, end=151670, pad=151676;
    const auto first=std::find(ids.begin(),ids.end(),start);
    const auto last=std::find(ids.begin(),ids.end(),end);
    if (first == ids.end() || last == ids.end() || last-first < 2 ||
        !std::all_of(first+1,last,[](int id) { return id == pad; }))
        throw std::runtime_error("Missing native audio tokens");
}
void responseWithContext(Llm* engine, const std::string& prompt, const std::string& wav, std::ostream* stream) {
    if (wav.empty() || !engine->getContext() || engine->getContext()->status != LlmStatus::RUNNING)
        throw std::runtime_error("Invalid contextual inference state");
    MNN::Express::ExecutorScope scope(engine->getExecutor());
    MNN::Transformer::MultimodalPrompt request;
    request.prompt_template=prompt;
    request.audios.emplace(ASR_AUDIO_PART,MNN::Transformer::PromptAudioPart{wav,{}});
    // response(MultimodalPrompt) would re-render with the legacy (empty system)
    // Jinja template. Enter its same virtual Omni tokenizer and vector response
    // directly with the already-rendered prompt, retaining the default limits.
    const auto ids=engine->tokenizer_encode(request);
    if (engine->getContext()->status != LlmStatus::RUNNING)
        throw std::runtime_error("Native audio tokenization failed");
    requireAudioTokens(ids);
    engine->response(ids,stream);
}
struct PhaseNotifier {
    JNIEnv* env; jobject listener; jmethodID onPhase=nullptr;
    PhaseNotifier(JNIEnv* e,jobject l):env(e),listener(l) {
        if (env->ExceptionCheck() || !listener) return;
        jclass cls=env->GetObjectClass(listener);
        if (env->ExceptionCheck()) { env->ExceptionClear(); if (cls) env->DeleteLocalRef(cls); return; }
        if (!cls) return;
        onPhase=env->GetMethodID(cls,"onPhase","(I)V");
        if (env->ExceptionCheck()) { env->ExceptionClear(); onPhase=nullptr; }
        env->DeleteLocalRef(cls);
    }
    void phase(int code) {
        if (env->ExceptionCheck() || !onPhase) return;
        env->CallVoidMethod(listener,onPhase,static_cast<jint>(code));
        if (env->ExceptionCheck()) { env->ExceptionClear(); onPhase=nullptr; }
    }
};
void throwFailure(JNIEnv* env,const char* message) {
    if (env->ExceptionCheck()) return;
    jclass cls=env->FindClass("java/lang/RuntimeException");
    if (cls) { env->ThrowNew(cls,message); env->DeleteLocalRef(cls); }
}
std::string settings(const std::string& tmp,bool gpu) {
    if (tmp.find_first_of("\"\\\n")!=std::string::npos) throw std::runtime_error("Invalid cache path");
    std::string value="{\"async\":false,\"sampler_type\":\"greedy\",\"max_new_tokens\":128,\"backend_type\":\"";
    value+=gpu?"opencl":"cpu";
    value+="\",\"thread_num\":";
    value+=gpu?"16":"2"; // OpenCL FAST mode, not a CPU thread count.
    value+=",\"tmp_path\":\""+tmp+"\",\"asr_language\":\"\"";
    if (gpu) value+=",\"mllm\":{\"backend_type\":\"cpu\",\"thread_num\":2,\"precision\":\"high\",\"power\":\"normal\",\"memory\":\"low\"}";
    return value+"}";
}
void freshState(Llm* engine) {
    const auto* context=engine->getContext();
    if (!context || context->status!=LlmStatus::RUNNING || context->os ||
        !context->history_tokens.empty() || !context->output_tokens.empty() || !context->generate_str.empty())
        throw std::runtime_error("Fresh model state invalid");
}
void gpuPrimary(Llm* engine) {
    if (LLM_ASR_PRIMARY(engine)!=MNN_FORWARD_OPENCL || LLM_ASR_PROCESSOR(engine)!=MNN_FORWARD_CPU)
        throw std::runtime_error("OpenCL unavailable or actual primary mismatch; select CPU");
}
// Allocate envelope and all request-owned streams/strings BEFORE GPU work. On
// unconfirmed completion retain this entire graph, independently of JNI/TLS.
struct RequestGraph {
    Llm* engine=nullptr;
    std::shared_ptr<MNN::Express::Executor> executor;
    std::unique_ptr<MNN::Express::ExecutorScope> scope;
    std::thread::id worker;
    std::ostringstream raw;
    std::string config, cache, wav, prompt, languageSetting;
    bool drain() noexcept {
        // Helper consumes engine only when true, after checked worker/queue drain.
        return !engine || LLM_ASR_DESTROY_TERMINAL(engine);
    }
    void dispose() noexcept { engine=nullptr; delete this; }
    void quarantine() noexcept;
};
RequestGraph* quarantined_graph=nullptr; // intentionally never deleted at shutdown
void RequestGraph::quarantine() noexcept {
    engine_poisoned.store(true); // sticky before any JNI failure can escape
    last_report=nullptr;
    gpu_resident=nullptr;
    quarantined_graph=this;
}
void requireGpuWorker() {
    if (gpu_resident && gpu_resident->worker != std::this_thread::get_id())
        throw std::runtime_error("OpenCL owner worker mismatch");
}
Llm* liveResident(bool gpu) {
    if (gpu && gpu_resident && !resident) {
        requireGpuWorker();
        if (MNN::Express::ExecutorScope::Current() != gpu_resident->executor)
            throw std::runtime_error("OpenCL executor scope mismatch");
        auto* engine = gpu_resident->engine;
        gpuPrimary(engine);
        return engine;
    }
    if (!gpu && !gpu_resident && resident && LLM_ASR_PRIMARY(resident.get()) == MNN_FORWARD_CPU &&
        LLM_ASR_PROCESSOR(resident.get()) == MNN_FORWARD_CPU) return resident.get();
    throw std::runtime_error("Requested live ASR backend is not resident");
}
void checkLiveResident(const LiveSilero& owner) {
    if (owner.failed || liveResident(owner.gpu) != owner.engine)
        throw std::runtime_error("Live ASR resident changed or failed");
}
bool matchesLivePaths(bool gpu, const std::string& config, const std::string& cache) {
    // Only called after liveResident checked the selected instance.
    return gpu ? gpu_resident->config == config && gpu_resident->cache == cache :
        resident_config == config && resident_cache == cache;
}
std::string livePath(JNIEnv* env, jstring input) {
    if (env->ExceptionCheck()) throw std::runtime_error("Pending JNI exception");
    return utf(env, input);
}
bool closeGpuResident() noexcept {
    if (!gpu_resident) return !engine_poisoned.load();
    if (gpu_resident->worker != std::this_thread::get_id()) {
        gpu_resident->quarantine(); return false;
    }
    auto* graph=gpu_resident; gpu_resident=nullptr;
    return llm_asr_terminal::complete(*graph);
}
void createGpuResident(const std::string& c,const std::string& tmp) {
    std::unique_ptr<RequestGraph> graph(new RequestGraph);
    graph->config=c; graph->cache=tmp; graph->worker=std::this_thread::get_id();
    llm_asr_graph::inspectDeployment(c);
    graph->engine=LLM_ASR_ENGINE_FACTORY(c);
    if (!graph->engine) throw std::runtime_error("createLLM failed");
    try {
        graph->executor=graph->engine->getExecutor();
        graph->scope.reset(new MNN::Express::ExecutorScope(graph->executor)); // before GPU load
    } catch (...) { delete graph->engine; graph->engine=nullptr; throw; }
    gpu_resident=graph.release(); // no shutdown destructor may release a live graph
}
void clearGpuEnvelope(RequestGraph& graph) {
    graph.raw.str(""); graph.raw.clear();
    graph.wav.clear(); graph.prompt.clear(); graph.languageSetting.clear();
}
jbyteArray bytes(JNIEnv* env,const std::string& data) {
    jbyteArray out=env->NewByteArray(static_cast<jsize>(data.size()));
    if (!out || env->ExceptionCheck()) return nullptr;
    env->SetByteArrayRegion(out,0,static_cast<jsize>(data.size()),reinterpret_cast<const jbyte*>(data.data()));
    if (env->ExceptionCheck()) { env->DeleteLocalRef(out); return nullptr; }
    return out;
}
double prepare(JNIEnv* env,jstring config,jstring cache,int backend,jobject listener) {
    NativeEntry entry;
    if (!entry.entered) { throwFailure(env,"Reentrant native call rejected"); return -1; }
    try {
        std::lock_guard<std::mutex> lock(engine_mutex);
        healthy(); requireGpuWorker(); requireNoSilero(); EvictUnlessCommitted guard; last_report=nullptr;
        if (env->ExceptionCheck()) return -1;
        if (backend!=0 && backend!=1) throw std::runtime_error("Unknown inference backend");
        const std::string c=utf(env,config),tmp=utf(env,cache);
        const auto configSettings=settings(tmp,backend==1);
        if ((backend==0 && resident && resident_config==c && resident_cache==tmp) ||
            (backend==1 && gpu_resident && gpu_resident->config==c && gpu_resident->cache==tmp)) {
            if (backend==1) gpuPrimary(gpu_resident->engine);
            last_report=backend==1?GPU_REPORT:CPU_REPORT; guard.committed=true; return 0;
        }
        evict(); healthy(); PhaseNotifier notifier(env,listener);
        const auto begin=Clock::now(); notifier.phase(PHASE_MODEL_LOAD_STARTED);
        if (backend==1) {
            createGpuResident(c,tmp);
            auto* engine=gpu_resident->engine;
            if (!engine->set_config(configSettings) || !engine->load()) throw std::runtime_error("OpenCL preparation failed; select CPU");
            freshState(engine); gpuPrimary(engine);
            if (!LLM_ASR_COMPLETE_WORK(engine)) { gpu_resident->quarantine(); throw std::runtime_error(POISON_FAILURE); }
            last_report=GPU_REPORT;
        } else {
            llm_asr_graph::inspectDeployment(c);
            std::unique_ptr<Llm> fresh(LLM_ASR_ENGINE_FACTORY(c));
            if (!fresh) throw std::runtime_error("createLLM failed");
            if (!fresh->set_config(configSettings) || !fresh->load()) throw std::runtime_error("Model preparation failed");
            freshState(fresh.get());
            if (LLM_ASR_PRIMARY(fresh.get())!=MNN_FORWARD_CPU) throw std::runtime_error("CPU actual primary mismatch");
            resident=std::move(fresh); resident_config=c; resident_cache=tmp; last_report=CPU_REPORT;
        }
        notifier.phase(PHASE_MODEL_LOAD_COMPLETED);
        if (env->ExceptionCheck()) return -1;
        guard.committed=true;
        return std::chrono::duration<double>(Clock::now()-begin).count();
    } catch (...) { throwFailure(env,engine_poisoned.load()?POISON_FAILURE:"Model preparation failed; select CPU or prepare again"); }
    return -1;
}
}
extern "C" JNIEXPORT jdouble JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_prepareNative(JNIEnv* env,jclass,jstring config,jstring cache,jobject listener) {
    return prepare(env,config,cache,0,listener);
}
extern "C" JNIEXPORT jdouble JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_prepareBackendNative(JNIEnv* env,jclass,jstring config,jstring cache,jint backend,jobject listener) {
    return prepare(env,config,cache,backend,listener);
}
extern "C" JNIEXPORT jboolean JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_enginePoisonedNative(JNIEnv*,jclass) {
    return engine_poisoned.load()?JNI_TRUE:JNI_FALSE;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(JNIEnv* env,jclass) {
    NativeEntry entry;
    if (!entry.entered) { throwFailure(env,"Reentrant native call rejected"); return nullptr; }
    try { std::lock_guard<std::mutex> lock(engine_mutex); healthy(); requireGpuWorker();
        EvictUnlessCommitted guard;
        if (env->ExceptionCheck()) return nullptr;
        if (!last_report) throw std::runtime_error("Missing execution report");
        auto out=bytes(env,last_report);
        if (!out || env->ExceptionCheck()) return nullptr;
        guard.committed=true;
        return out;
    } catch (...) { throwFailure(env,"Execution report unavailable"); return nullptr; }
}
extern "C" JNIEXPORT void JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(JNIEnv* env,jclass) {
    NativeEntry entry;
    if (!entry.entered) { throwFailure(env,"Reentrant native call rejected"); return; }
    try { std::lock_guard<std::mutex> lock(engine_mutex); healthy(); requireGpuWorker(); requireNoSilero(); evict(); healthy(); }
    catch (...) { throwFailure(env,"Native release unavailable; full process restart may be required"); }
}
namespace {
jbyteArray runTranscription(JNIEnv* env,jstring config,jstring wav,jstring language,jstring cache,
                            jstring hotwordContext,jobject listener) {
    NativeEntry entry;
    if (!entry.entered) { throwFailure(env,"Reentrant native call rejected"); return nullptr; }
    try {
        std::lock_guard<std::mutex> lock(engine_mutex);
        healthy(); requireGpuWorker();
        std::string c, tmp;
        if (live_silero) {
            const auto& owner = ownedSilero(live_silero->id);
            checkLiveResident(owner);
            c=livePath(env,config); tmp=livePath(env,cache);
            if (!matchesLivePaths(owner.gpu,c,tmp)) throw std::runtime_error("Live ASR config/cache mismatch");
        }
        std::ostringstream raw;
        std::string prompt;
        EvictUnlessCommitted guard; last_report=nullptr;
        if (env->ExceptionCheck()) return nullptr;
        if (!live_silero) { c=utf(env,config); }
        const auto context=hotwordContext?requestUtf8(env,hotwordContext,true):std::string{};
        const auto a=context.empty()?utf(env,wav):requestUtf8(env,wav,false);
        const auto lang=utf(env,language);
        if (!live_silero) { tmp=utf(env,cache); }
        if (lang!="Chinese" && lang!="English" && lang!="auto") throw std::runtime_error("Invalid language");
        const bool gpu=live_silero ? live_silero->gpu : gpu_resident && gpu_resident->config==c && gpu_resident->cache==tmp;
        if (!gpu && (!resident || resident_config!=c || resident_cache!=tmp)) throw std::runtime_error("Model not explicitly prepared");
        const std::string languageSetting="{\"asr_language\":\""+(lang=="auto"?std::string(""):lang)+"\"}";
        PhaseNotifier notifier(env,listener);
        const double load=0;
        Llm* engine=gpu?gpu_resident->engine:resident.get();
        std::ostream* stream=&raw;
        if (gpu) {
            gpu_resident->wav=a;
            gpu_resident->prompt=context.empty()?"<audio>"+a+"</audio>":contextualPrompt(context,lang);
            gpu_resident->languageSetting=languageSetting;
            gpuPrimary(engine); stream=&gpu_resident->raw;
        }
        if (!engine->set_config(languageSetting)) throw std::runtime_error("Language configuration failed");
        notifier.phase(PHASE_INFERENCE_STARTED);
        const auto begin=Clock::now();
        if (context.empty()) {
            LLM_ASR_RESPONSE(engine,gpu?gpu_resident->prompt:"<audio>"+a+"</audio>",stream);
        } else if (gpu) {
            responseWithContext(engine,gpu_resident->prompt,gpu_resident->wav,stream);
        } else {
            prompt=contextualPrompt(context,lang);
            responseWithContext(engine,prompt,a,stream);
        }
        const auto done=Clock::now();
        const auto* ctx=engine->getContext();
        if (!ctx || ctx->status!=LlmStatus::NORMAL_FINISHED) throw std::runtime_error("Inference did not finish normally; use a shorter WAV");
        const auto generated=ctx->gen_seq_len;
        const auto text=gpu?gpu_resident->raw.str():raw.str();
        if (gpu) {
            gpuPrimary(engine);
            const auto completion=LLM_ASR_COMPLETE_REQUEST(engine);
            if (completion==Llm::AsrCompletion::UNCONFIRMED) {
                gpu_resident->quarantine(); throw std::runtime_error(POISON_FAILURE);
            }
            if (completion!=Llm::AsrCompletion::COMPLETE) throw std::runtime_error("Native request cleanup failed");
            clearGpuEnvelope(*gpu_resident);
        }
        else {
            if (LLM_ASR_PRIMARY(resident.get())!=MNN_FORWARD_CPU || (live_silero && LLM_ASR_PROCESSOR(resident.get())!=MNN_FORWARD_CPU))
                throw std::runtime_error("CPU actual backend mismatch");
            if (!resident->clearRequestState()) throw std::runtime_error("Native request cleanup failed");
        }
        notifier.phase(PHASE_INFERENCE_COMPLETED);
        std::ostringstream result;
        result<<load<<" "<<std::chrono::duration<double>(done-begin).count()<<" "<<generated<<"\n"<<text;
        auto out=bytes(env,result.str());
        if (!out || env->ExceptionCheck()) return nullptr;
        last_report=gpu?GPU_REPORT:CPU_REPORT; guard.committed=true;
        return out;
    } catch (...) { throwFailure(env,engine_poisoned.load()?POISON_FAILURE:"Native inference failed; select CPU or prepare again"); }
    return nullptr;
}
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribe(JNIEnv* env,jclass,jstring config,jstring wav,jstring language,jstring cache) {
    return runTranscription(env,config,wav,language,cache,nullptr,nullptr);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithListener(JNIEnv* env,jclass,jstring config,jstring wav,jstring language,jstring cache,jobject listener) {
    return runTranscription(env,config,wav,language,cache,nullptr,listener);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithContext(JNIEnv* env,jclass,jstring config,jstring wav,jstring language,jstring cache,jstring hotwordContext,jobject listener) {
    if (!hotwordContext) { throwFailure(env,"Missing hotword context"); return nullptr; }
    return runTranscription(env,config,wav,language,cache,hotwordContext,listener);
}
extern "C" JNIEXPORT jint JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_observeSileroNative(JNIEnv* env, jclass, jbyteArray model,
                                                                    jbyteArray pcm, jobject control) {
    using namespace llm_asr_vad;
    if (!model || !pcm || !control || env->ExceptionCheck()) return indeterminate;
    try {
        const jsize size = env->GetArrayLength(model), bytes = env->GetArrayLength(pcm);
        if (size != model_size || !valid_pcm(bytes)) return indeterminate;
        jclass type = env->GetObjectClass(control);
        if (!type || env->ExceptionCheck()) return indeterminate;
        jmethodID method = env->GetMethodID(type, "cancelled", "()Z");
        if (!method || env->ExceptionCheck()) return indeterminate;
        auto cancelled = [&] {
            if (env->ExceptionCheck()) return true;
            const bool result = env->CallBooleanMethod(control, method) == JNI_TRUE;
            return result || env->ExceptionCheck();
        };
        if (cancelled()) return indeterminate;
        // No pinned JNI arrays across synchronous inference. Only bounded copies.
        std::vector<uint8_t> model_bytes(size), audio(bytes);
        env->GetByteArrayRegion(model, 0, size, reinterpret_cast<jbyte*>(model_bytes.data()));
        if (env->ExceptionCheck()) return indeterminate;
        env->GetByteArrayRegion(pcm, 0, bytes, reinterpret_cast<jbyte*>(audio.data()));
        if (env->ExceptionCheck()) return indeterminate;
        NativeEntry entry;
        if (!entry.entered) return indeterminate;
        std::lock_guard<std::mutex> lock(engine_mutex);
        healthy(); requireNoSilero();
        return observe(model_bytes.data(), model_bytes.size(), audio.data(), audio.size(), cancelled);
    } catch (...) {
        return indeterminate;
    }
}
extern "C" JNIEXPORT jlong JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_openSileroNative(JNIEnv* env, jclass, jbyteArray model,
                                                                   jstring config, jstring cache, jint backend) {
    NativeEntry entry;
    try {
        llm_asr_vad::require(entry.entered && !env->ExceptionCheck() && model && env->GetArrayLength(model) == llm_asr_vad::model_size);
        std::lock_guard<std::mutex> lock(engine_mutex);
        healthy(); requireNoSilero();
        if (backend != 0 && backend != 1) throw std::runtime_error("Unknown live ASR backend");
        const bool gpu = backend == 1;
        auto* engine = liveResident(gpu);
        if (!matchesLivePaths(gpu, livePath(env,config), livePath(env,cache)))
            throw std::runtime_error("Live ASR config/cache mismatch");
        std::vector<uint8_t> data(llm_asr_vad::model_size);
        env->GetByteArrayRegion(model, 0, data.size(), reinterpret_cast<jbyte*>(data.data()));
        if (env->ExceptionCheck()) return 0;
        llm_asr_vad::require(silero_generation < INT64_MAX);
        live_silero = new LiveSilero(data.data(), data.size(), ++silero_generation, engine, gpu);
        return live_silero->id;
    } catch (...) { throwFailure(env, "Cannot open CPU Silero stream"); return 0; }
}
extern "C" JNIEXPORT jfloat JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_stepSileroNative(JNIEnv* env, jclass, jlong id,
                                                                   jshortArray frame, jint count) {
    NativeEntry entry;
    try {
        llm_asr_vad::require(entry.entered);
        std::lock_guard<std::mutex> lock(engine_mutex);
        auto& owned = ownedSilero(id);
        healthy(); checkLiveResident(owned);
        owned.failed = true;
        constexpr auto width = static_cast<jint>(llm_asr_vad::frame_size);
        llm_asr_vad::require(frame && env->GetArrayLength(frame) == width && count > 0 && count <= width);
        std::array<int16_t, llm_asr_vad::frame_size> pcm{};
        env->GetShortArrayRegion(frame, 0, count, pcm.data());
        if (env->ExceptionCheck()) return -1;
        const float p = owned.stream.step(pcm.data(), count);
        owned.failed = false;
        return p;
    } catch (...) { throwFailure(env, "Cannot score CPU Silero frame"); return -1; }
}
extern "C" JNIEXPORT void JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_closeSileroNative(JNIEnv* env, jclass, jlong id) {
    NativeEntry entry;
    try {
        llm_asr_vad::require(entry.entered);
        std::lock_guard<std::mutex> lock(engine_mutex);
        // Only the independent CPU Interpreter is released here. In particular
        // the resident/quarantined GPU scope remains owned by the existing graph.
        delete &ownedSilero(id);
        live_silero = nullptr;
    } catch (...) { throwFailure(env, "Cannot release CPU Silero stream"); }
}
#endif
