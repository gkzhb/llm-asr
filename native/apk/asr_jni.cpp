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
#include <atomic>
#include <chrono>
#include <memory>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <string>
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
bool recipe=false;
std::string recipe_config, recipe_cache;
const char* last_report=nullptr;
constexpr const char* CPU_REPORT="v1 cpu cpu cpu resident 0";
constexpr const char* GPU_REPORT="v1 opencl opencl cpu oneshot 1";
constexpr const char* POISON_FAILURE="OpenCL completion unconfirmed; inference disabled until full process restart; resources retained";
void healthy() { if (engine_poisoned.load()) throw std::runtime_error(POISON_FAILURE); }
void evict() {
    // A quarantined graph is deliberately never owned by a static destructor.
    if (engine_poisoned.load()) return;
    resident.reset(); resident_config.clear(); resident_cache.clear();
    recipe=false; recipe_config.clear(); recipe_cache.clear(); last_report=nullptr;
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
    std::ostringstream raw;
    std::string config, cache, wav, prompt, languageSetting;
    bool drain() noexcept {
        // Helper consumes engine only when true, after checked worker/queue drain.
        return !engine || Llm::destroyAsrTerminal(engine);
    }
    void dispose() noexcept { engine=nullptr; delete this; }
    void quarantine() noexcept;
};
RequestGraph* quarantined_graph=nullptr; // intentionally never deleted at shutdown
void RequestGraph::quarantine() noexcept {
    engine_poisoned.store(true); // sticky before any JNI failure can escape
    recipe=false; last_report=nullptr;
    quarantined_graph=this;
}
struct GpuCall {
    RequestGraph* graph;
    std::unique_ptr<MNN::Express::ExecutorScope> scope;
    explicit GpuCall(const std::string& c,const std::string& tmp):graph(new RequestGraph) {
        try {
            graph->config=c; graph->cache=tmp;
            llm_asr_graph::inspectDeployment(c);
            graph->engine=LLM_ASR_ENGINE_FACTORY(c);
            if (!graph->engine) throw std::runtime_error("createLLM failed");
            graph->executor=graph->engine->getExecutor();
            scope.reset(new MNN::Express::ExecutorScope(graph->executor)); // before GPU load
        } catch (...) { delete graph->engine; delete graph; throw; }
    }
    bool close() noexcept {
        if (!graph) return !engine_poisoned.load();
        auto* owned=graph; graph=nullptr;
        return llm_asr_terminal::complete(*owned);
    }
    ~GpuCall() { close(); } // graph close precedes outer scope unwinding
};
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
        healthy(); EvictUnlessCommitted guard; last_report=nullptr;
        if (env->ExceptionCheck()) return -1;
        if (backend!=0 && backend!=1) throw std::runtime_error("Unknown inference backend");
        const std::string c=utf(env,config),tmp=utf(env,cache);
        const auto configSettings=settings(tmp,backend==1);
        if ((backend==0 && resident && resident_config==c && resident_cache==tmp) ||
            (backend==1 && recipe && recipe_config==c && recipe_cache==tmp)) { guard.committed=true; return 0; }
        evict(); PhaseNotifier notifier(env,listener);
        const auto begin=Clock::now(); notifier.phase(PHASE_MODEL_LOAD_STARTED);
        if (backend==1) {
            GpuCall call(c,tmp);
            if (!call.graph->engine->set_config(configSettings) || !call.graph->engine->load()) throw std::runtime_error("OpenCL preparation failed; select CPU");
            freshState(call.graph->engine); gpuPrimary(call.graph->engine);
            if (!call.close()) throw std::runtime_error(POISON_FAILURE);
            recipe_config=c; recipe_cache=tmp; recipe=true; last_report=GPU_REPORT;
        } else {
            llm_asr_graph::inspectDeployment(c);
            std::unique_ptr<Llm> fresh(LLM_ASR_ENGINE_FACTORY(c));
            if (!fresh) throw std::runtime_error("createLLM failed");
            if (!fresh->set_config(configSettings) || !fresh->load()) throw std::runtime_error("Model preparation failed");
            freshState(fresh.get());
            if (LLM_ASR_PRIMARY(fresh.get())!=MNN_FORWARD_CPU) throw std::runtime_error("CPU actual primary mismatch");
            resident=std::move(fresh); resident_config=c; resident_cache=tmp;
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
    try { std::lock_guard<std::mutex> lock(engine_mutex); healthy();
        if (env->ExceptionCheck()) { evict(); return nullptr; }
        if (!last_report) { evict(); throw std::runtime_error("Missing execution report"); }
        auto out=bytes(env,last_report);
        if (!out || env->ExceptionCheck()) evict();
        return out;
    } catch (...) { throwFailure(env,"Execution report unavailable"); return nullptr; }
}
extern "C" JNIEXPORT void JNICALL
Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(JNIEnv* env,jclass) {
    NativeEntry entry;
    if (!entry.entered) { throwFailure(env,"Reentrant native call rejected"); return; }
    try { std::lock_guard<std::mutex> lock(engine_mutex); healthy(); evict(); }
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
        healthy(); std::ostringstream raw; EvictUnlessCommitted guard; last_report=nullptr;
        if (env->ExceptionCheck()) return nullptr;
        const std::string c=utf(env,config),a=utf(env,wav),lang=utf(env,language),tmp=utf(env,cache);
        if (lang!="Chinese" && lang!="English" && lang!="auto") throw std::runtime_error("Invalid language");
        const bool gpu=recipe && recipe_config==c && recipe_cache==tmp;
        if (!gpu && (!resident || resident_config!=c || resident_cache!=tmp)) throw std::runtime_error("Model not explicitly prepared");
        const std::string languageSetting="{\"asr_language\":\""+(lang=="auto"?std::string(""):lang)+"\"}";
        PhaseNotifier notifier(env,listener);
        double load=0; std::unique_ptr<GpuCall> call;
        Llm* engine=resident.get();
        std::ostream* stream=&raw;
        if (gpu) {
            const auto loadBegin=Clock::now(); notifier.phase(PHASE_MODEL_LOAD_STARTED);
            call.reset(new GpuCall(c,tmp)); engine=call->graph->engine;
            call->graph->wav=a; call->graph->prompt="<audio>"+a+"</audio>"; call->graph->languageSetting=languageSetting;
            if (!engine->set_config(settings(tmp,true)) || !engine->load()) throw std::runtime_error("OpenCL request load failed");
            freshState(engine); gpuPrimary(engine);
            load=std::chrono::duration<double>(Clock::now()-loadBegin).count();
            notifier.phase(PHASE_MODEL_LOAD_COMPLETED); stream=&call->graph->raw;
        }
        if (!engine->set_config(languageSetting)) throw std::runtime_error("Language configuration failed");
        notifier.phase(PHASE_INFERENCE_STARTED);
        const auto begin=Clock::now();
        LLM_ASR_RESPONSE(engine,gpu?call->graph->prompt:"<audio>"+a+"</audio>",stream);
        const auto done=Clock::now();
        const auto* ctx=engine->getContext();
        if (!ctx || ctx->status!=LlmStatus::NORMAL_FINISHED) throw std::runtime_error("Inference did not finish normally; use a shorter WAV");
        const auto generated=ctx->gen_seq_len;
        const auto text=gpu?call->graph->raw.str():raw.str();
        if (gpu) { gpuPrimary(engine); if (!call->close()) throw std::runtime_error(POISON_FAILURE); }
        else {
            if (LLM_ASR_PRIMARY(resident.get())!=MNN_FORWARD_CPU) throw std::runtime_error("CPU actual primary mismatch");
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
#endif
