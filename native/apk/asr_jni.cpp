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
#include <atomic>
#include <chrono>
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
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithListener(JNIEnv*,jclass,jstring,jstring,jstring,jstring,jobject);
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribe(JNIEnv* env,jclass,jstring config,jstring wav,jstring language,jstring cache) {
    return Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithListener(env,nullptr,config,wav,language,cache,nullptr);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithListener(JNIEnv* env,jclass,jstring config,jstring wav,jstring language,jstring cache,jobject listener) {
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
        std::ostringstream raw; EvictUnlessCommitted guard; last_report=nullptr;
        if (env->ExceptionCheck()) return nullptr;
        if (!live_silero) { c=utf(env,config); }
        const auto a=utf(env,wav),lang=utf(env,language);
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
            gpu_resident->wav=a; gpu_resident->prompt="<audio>"+a+"</audio>";
            gpu_resident->languageSetting=languageSetting;
            gpuPrimary(engine); stream=&gpu_resident->raw;
        }
        if (!engine->set_config(languageSetting)) throw std::runtime_error("Language configuration failed");
        notifier.phase(PHASE_INFERENCE_STARTED);
        const auto begin=Clock::now();
        LLM_ASR_RESPONSE(engine,gpu?gpu_resident->prompt:"<audio>"+a+"</audio>",stream);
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
