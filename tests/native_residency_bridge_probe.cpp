// Actual JNI bridge + real patched Llm header/class; controlled engine and JNI
// tables prove bridge control flow only, never Android or actual ASR inference.
#include <jni.h>
#include "llm/llm.hpp"
#include "llmconfig.hpp"
#include <map>
#include <vector>
#include <cstring>
#include <iostream>
#include <stdexcept>
#include <thread>
#include <atomic>
#include <fstream>
using MNN::Transformer::Llm;using MNN::Transformer::LlmStatus;
static int creates,loads,releases,responses,cleanups;
static bool loadBad,responseBad,cleanupBad,cleanupThrow,allocateBad,copyBad,utfBad,pending,callbackBad;
static bool gpuMode,completionBad,terminalBad,primaryBad,processorBad;
static int nonterminalCalls,terminalCalls;
static std::vector<int> phases;
static std::string reentry;
static int reentryPhase;
static bool nestedRan,nestedRejected,nestedPreserved;
static jstring argConfig,argWav,argLanguage,argCache;
static std::thread otherThread;
static std::atomic<bool> otherFinished{false};
static std::map<jstring,std::string> strings;
static std::map<jbyteArray,std::vector<jbyte>> arrays;
struct ControlledEngine final : Llm {
 ControlledEngine():Llm(makeConfig()){}
 static std::shared_ptr<MNN::Transformer::LlmConfig> makeConfig(){auto c=std::make_shared<MNN::Transformer::LlmConfig>();c->config_=ujson::json::parse("{}");return c;}
 ~ControlledEngine() override{++releases;}
 bool load()override{++loads;if(loadBad)return false;const_cast<MNN::Transformer::LlmContext*>(getContext())->status=LlmStatus::RUNNING;return true;}
 void response(const std::vector<int>&,std::ostream*,const char*,int)override{}
 // string overload is nonvirtual but calls tokenizer then vector overload;
 // bridge test uses a deliberately narrow response port below, not fake headers.
 bool clearRequestState()override{++cleanups;if(cleanupThrow)throw std::runtime_error("controlled cleanup throw");const_cast<MNN::Transformer::LlmContext*>(getContext())->os=nullptr;return !cleanupBad;}
};
static Llm* controlCreate(const std::string&){++creates;return new ControlledEngine;}
static void controlResponse(Llm* l,const std::string&,std::ostream* out){++responses;auto*c=const_cast<MNN::Transformer::LlmContext*>(l->getContext());c->os=out;c->status=responseBad?LlmStatus::INTERNAL_ERROR:LlmStatus::NORMAL_FINISHED;c->gen_seq_len=2;*out<<"public";}
#define LLM_ASR_ENGINE_FACTORY controlCreate
#define LLM_ASR_RESPONSE controlResponse
// Real Llm ABI, controlled loader/queues: this does NOT certify a GPU driver.
static bool controlWork(Llm*){++nonterminalCalls;return !completionBad;}
static Llm::AsrCompletion controlComplete(Llm* l){++nonterminalCalls;if(completionBad)return Llm::AsrCompletion::UNCONFIRMED;return l->clearRequestState()?Llm::AsrCompletion::COMPLETE:Llm::AsrCompletion::CLEANUP_FAILED;}
static bool controlTerminal(Llm* l){++terminalCalls;if(terminalBad)return false;delete l;return true;}
#define LLM_ASR_PRIMARY(engine) (gpuMode && !primaryBad?MNN_FORWARD_OPENCL:MNN_FORWARD_CPU)
#define LLM_ASR_PROCESSOR(engine) (processorBad?MNN_FORWARD_OPENCL:MNN_FORWARD_CPU)
#define LLM_ASR_COMPLETE_WORK(engine) controlWork(engine)
#define LLM_ASR_COMPLETE_REQUEST(engine) controlComplete(engine)
#define LLM_ASR_DESTROY_TERMINAL(engine) controlTerminal(engine)
#ifndef LLM_ASR_BRIDGE_SOURCE
#define LLM_ASR_BRIDGE_SOURCE "../native/apk/asr_jni.cpp"
#endif
#include LLM_ASR_BRIDGE_SOURCE
static jboolean JNICALL exceptionCheck(JNIEnv*){return pending?JNI_TRUE:JNI_FALSE;}
static void JNICALL exceptionClear(JNIEnv*){pending=false;}
static const char* JNICALL chars(JNIEnv*,jstring s,jboolean*){if(utfBad){pending=true;return nullptr;}return strings.at(s).c_str();}
static void JNICALL releaseChars(JNIEnv*,jstring,const char*){}
static jclass JNICALL findClass(JNIEnv*,const char*){return reinterpret_cast<jclass>(uintptr_t(8));}
static jint JNICALL throwNew(JNIEnv*,jclass,const char*){pending=true;return 0;}
static jclass JNICALL getClass(JNIEnv*,jobject){return reinterpret_cast<jclass>(uintptr_t(8));}
static jmethodID JNICALL getMethod(JNIEnv*,jclass,const char*,const char*){return reinterpret_cast<jmethodID>(uintptr_t(9));}
static void JNICALL callVoid(JNIEnv* env,jobject,jmethodID,va_list args){
 int phase=va_arg(args,int);phases.push_back(phase);if(callbackBad)pending=true;
 if(!nestedRan && phase==reentryPhase && !reentry.empty()) {
  nestedRan=true;auto before=resident.get();
  if(reentry=="thread") {
   otherThread=std::thread([env](){Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(env,nullptr);otherFinished=true;});return;
  }
  if(reentry=="release")Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(env,nullptr);
  else if(reentry=="prepare")Java_org_llmasr_minimal_asr_JniNativeTranscription_prepareNative(env,nullptr,argConfig,argCache,nullptr);
  else Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithListener(env,nullptr,argConfig,argWav,argLanguage,argCache,nullptr);
  nestedRejected=pending;nestedPreserved=resident.get()==before;
 }
}
static void JNICALL deleteRef(JNIEnv*,jobject){}
static jbyteArray JNICALL newBytes(JNIEnv*,jsize n){if(allocateBad){pending=true;return nullptr;}auto a=reinterpret_cast<jbyteArray>(uintptr_t(100+arrays.size()));arrays[a].resize(n);return a;}
static void JNICALL putBytes(JNIEnv*,jbyteArray a,jsize start,jsize n,const jbyte*b){if(copyBad){pending=true;return;}std::copy(b,b+n,arrays[a].begin()+start);}
static void require(bool b,const char*m){if(!b)throw std::runtime_error(m);}
static jsize JNICALL arrayLength(JNIEnv*,jarray a){
 if(a==reinterpret_cast<jarray>(uintptr_t(20)))return llm_asr_vad::model_size;
 return llm_asr_vad::frame_size;
}
static void JNICALL getBytes(JNIEnv*,jbyteArray,jsize start,jsize n,jbyte* out){
 std::ifstream file("/inputs/silero.mnn",std::ios::binary);
 if(!file.seekg(start)||!file.read(reinterpret_cast<char*>(out),n))pending=true;
}
static void JNICALL getShorts(JNIEnv*,jshortArray,jsize start,jsize n,jshort* out){
 for(int i=0;i<n;i++)out[i]=static_cast<jshort>((i+start)%13*997-6000);
}
static void liveProbe(JNIEnv* env,jstring c,jstring w,jstring lang,jstring cache) {
 auto model=reinterpret_cast<jbyteArray>(uintptr_t(20)); auto frame=reinterpret_cast<jshortArray>(uintptr_t(21));
 auto wrong=reinterpret_cast<jstring>(uintptr_t(22)); strings[wrong]="unprepared";
 auto open=[&](int backend,jstring config,jstring tmp){return Java_org_llmasr_minimal_asr_JniNativeTranscription_openSileroNative(env,nullptr,model,config,tmp,backend);};
 auto score=[&](jlong id,int n){return Java_org_llmasr_minimal_asr_JniNativeTranscription_stepSileroNative(env,nullptr,id,frame,n);};
 auto close=[&](jlong id){Java_org_llmasr_minimal_asr_JniNativeTranscription_closeSileroNative(env,nullptr,id);};
 auto asr=[&](jstring config,jstring tmp){return Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribe(env,nullptr,config,w,lang,tmp);};
 auto scope=MNN::Express::ExecutorScope::Current(); auto* graph=gpu_resident;
 auto retained=[&](){return gpu_resident==graph&&creates==1&&loads==1&&releases==0&&terminalCalls==0&&MNN::Express::ExecutorScope::Current()==scope;};
 int selected=gpuMode?1:0;
 require(open(1-selected,c,cache)==0&&pending&&retained(),"WRONG_OPEN_BACKEND_NO_FALLBACK");pending=false;
 require(open(selected,wrong,cache)==0&&pending&&retained(),"WRONG_OPEN_CONFIG_NO_EVICT");pending=false;
 require(open(selected,c,wrong)==0&&pending&&retained(),"WRONG_OPEN_CACHE_NO_EVICT");pending=false;
 processorBad=true;require(open(selected,c,cache)==0&&pending&&retained(),"WRONG_ACTUAL_PROCESSOR_NO_OPEN");pending=false;processorBad=false;
 auto id=open(selected,c,cache);require(id>0&&!pending&&retained(),"CPU_SILERO_OPEN_WITH_RESIDENT");
 if(gpuMode){
  require(scope==graph->executor,"GPU_SCOPE_PIN");
  std::thread foreign([&]{require(open(selected,c,cache)==0&&pending,"FOREIGN_OPEN");pending=false;require(score(id,512)<0&&pending,"FOREIGN_STEP");pending=false;close(id);require(pending,"FOREIGN_CLOSE");pending=false;require(!asr(c,cache)&&pending,"FOREIGN_INFERENCE");pending=false;}); foreign.join();
 }
 require(open(selected,c,cache)==0&&pending&&retained(),"DOUBLE_STREAM");pending=false;
 require(!asr(wrong,cache)&&pending&&retained()&&responses==0,"WRONG_LIVE_CONFIG_NO_EVICT");pending=false;
 require(!asr(c,wrong)&&pending&&retained()&&responses==0,"WRONG_LIVE_CACHE_NO_EVICT");pending=false;
 if(gpuMode){primaryBad=true;require(score(id,512)<0&&pending&&retained(),"WRONG_GPU_PRIMARY_REJECT");pending=false;primaryBad=false;}
 auto first=score(id,512);require(first>=0&&first<=1&&!pending&&retained(),"REAL_FIXED_SILERO_FIRST_SCORE");
 for(int i=0;i<3;++i){
  require(asr(c,cache)&&!pending&&retained(),"LIVE_SEGMENT_MUST_REUSE_ACTUAL_RESIDENT");
  auto r=Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(env,nullptr);
  require(r&&!pending&&std::string(arrays[r].begin(),arrays[r].end())==(gpuMode?GPU_REPORT:CPU_REPORT),"LIVE_SEGMENT_EXECUTION_REPORT");
  auto p=score(id,512);require(p>=0&&p<=1&&!pending&&retained(),"LIVE_SCORER_AFTER_ASR");
 }
 require(responses==3&&cleanups==3&&(!gpuMode||nonterminalCalls==4),"ACTUAL_TERMINAL_REQUESTS");
 require(score(id,0)<0&&pending,"BAD_FRAME_FAILS_STREAM");pending=false;
 require(!asr(c,cache)&&pending&&retained()&&responses==3,"FAILED_STREAM_VETO_WITHOUT_EVICT");pending=false;
 close(id);require(!pending&&retained(),"CPU_ONLY_CLOSE_PRESERVES_GRAPH");
 auto next=open(selected,c,cache);require(next>id&&!pending,"GENERATION_ADVANCES");
 require(score(id,512)<0&&pending,"STALE_STREAM_REJECTED");pending=false;
 require(score(next,512)==first&&!pending&&retained(),"CPU_RECURRENT_STATE_RESETS_IN_PERSISTENT_TLS");
 if(gpuMode){
  completionBad=true;require(!asr(c,cache)&&pending&&engine_poisoned&&quarantined_graph==graph&&!gpu_resident&&releases==0&&terminalCalls==0,"UNCONFIRMED_GPU_RETAINED");pending=false;
  require(score(next,512)<0&&pending,"POISON_PREVENTS_STEP");pending=false;
  close(next);require(!pending&&!live_silero&&quarantined_graph==graph&&graph->scope&&MNN::Express::ExecutorScope::Current()==scope&&releases==0&&terminalCalls==0,"CLOSE_CPU_AFTER_QUARANTINE");
 }else{close(next);require(!pending&&retained(),"CPU_CLOSE");}
}
int main(int argc,char**argv){try{
 require(argc==2,"ARGS");std::string scenario=argv[1];
 JNINativeInterface_ table{};table.ExceptionCheck=exceptionCheck;table.ExceptionClear=exceptionClear;table.GetStringUTFChars=chars;table.ReleaseStringUTFChars=releaseChars;table.FindClass=findClass;table.ThrowNew=throwNew;table.GetObjectClass=getClass;table.GetMethodID=getMethod;table.CallVoidMethodV=callVoid;table.DeleteLocalRef=deleteRef;table.NewByteArray=newBytes;table.SetByteArrayRegion=putBytes;table.GetArrayLength=arrayLength;table.GetByteArrayRegion=getBytes;table.GetShortArrayRegion=getShorts;JNIEnv env{&table};
 char directoryTemplate[]="/tmp/llm-asr-bridge-XXXXXX";
 char* directory=::mkdtemp(directoryTemplate);require(directory,"SYNTHETIC_GRAPH_DIRECTORY");
 const std::string graphDirectory(directory);
 struct FixtureCleanup { std::string path; ~FixtureCleanup(){for(const char* name:{"audio.mnn","llm.mnn","audio.mnn.weight","llm.mnn.weight"})::unlink((path+"/"+name).c_str());::rmdir(path.c_str());} } fixture{graphDirectory};
 MNN::NetT graph;std::unique_ptr<MNN::OpT> node(new MNN::OpT);node->type=MNN::OpType_Const;MNN::BlobT blob;blob.dataType=MNN::DataType_DT_FLOAT;blob.dims={1};blob.float32s={1.0f};node->main.Set(std::move(blob));graph.oplists.push_back(std::move(node));flatbuffers::FlatBufferBuilder graphBuilder;graphBuilder.Finish(MNN::Net::Pack(graphBuilder,&graph));
 for(const char* name:{"audio.mnn","llm.mnn"}){std::ofstream output(graphDirectory+"/"+name,std::ios::binary);output.write(reinterpret_cast<const char*>(graphBuilder.GetBufferPointer()),graphBuilder.GetSize());require(output.good(),"SYNTHETIC_GRAPH_WRITE");}
 for(const char* name:{"audio.mnn.weight","llm.mnn.weight"}){std::ofstream output(graphDirectory+"/"+name,std::ios::binary);output.put('x');require(output.good(),"SYNTHETIC_WEIGHT_WRITE");}
 auto str=[](int id,const char*v){auto s=reinterpret_cast<jstring>(uintptr_t(id));strings[s]=v;return s;};auto c=str(1,"config"),w=str(2,"wav"),lang=str(3,"auto"),cache=str(4,"cache");auto listener=reinterpret_cast<jobject>(uintptr_t(7));
 strings[c]=graphDirectory+"/config.json";
 argConfig=c;argWav=w;argLanguage=lang;argCache=cache;
 if(scenario.find("reentry-")==0){reentryPhase=scenario[8]-'0';reentry=scenario.substr(10);}
 if(scenario=="thread-serial"){reentry="thread";reentryPhase=3;}
 gpuMode=scenario.find("gpu-")==0;
 auto prepare=[&](){return gpuMode?Java_org_llmasr_minimal_asr_JniNativeTranscription_prepareBackendNative(&env,nullptr,c,cache,1,listener):Java_org_llmasr_minimal_asr_JniNativeTranscription_prepareNative(&env,nullptr,c,cache,listener);};
 auto request=[&](){return Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithListener(&env,nullptr,c,w,lang,cache,listener);};
 if(gpuMode){
  require(prepare()>=0&&!pending&&gpu_resident&&creates==1&&loads==1,"GPU_PREPARE_NOT_RESIDENT");
  auto* same=gpu_resident->engine;require(prepare()==0&&creates==1&&gpu_resident->engine==same,"GPU_WARM_PREPARE_RELOAD");
  phases.clear();
  if(scenario=="gpu-live"){liveProbe(&env,c,w,lang,cache);}
  else if(scenario=="gpu-normal"){
   for(int i=0;i<3;++i){require(request()&&!pending&&gpu_resident&&gpu_resident->engine==same,"GPU_WARM_GRAPH_CHANGED");require(gpu_resident->raw.str().empty()&&gpu_resident->prompt.empty()&&gpu_resident->wav.empty(),"GPU_SENSITIVE_ENVELOPE_RETAINED");}
   require(creates==1&&loads==1&&responses==3&&cleanups==3&&terminalCalls==0,"GPU_REQUEST_RELOADED_OR_STOPPED");
   require(phases==std::vector<int>({3,4,3,4,3,4}),"GPU_WARM_FAKE_LOAD_PHASES");
   auto report=Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(&env,nullptr);require(report&&!pending&&std::string(arrays[report].begin(),arrays[report].end())=="v1 opencl opencl cpu resident 0","GPU_RESIDENT_REPORT");
   Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(&env,nullptr);require(!gpu_resident&&releases==1&&terminalCalls==1,"GPU_FINAL_RELEASE");
  }else if(scenario=="gpu-foreign-worker"){
   auto* graph=gpu_resident;auto* scope=graph->scope.get();auto executor=graph->executor;const auto worker=graph->worker;
   for(const std::string operation:{"prepare","request","report","release"}){
    const int workBefore=nonterminalCalls,responseBefore=responses,terminalBefore=terminalCalls;
    bool rejected=false;std::exception_ptr failure;
    std::thread foreign([&]{try{
     JNIEnv foreignEnv{&table}; // controlled table only, never a real cross-thread JNIEnv
     if(operation=="prepare")rejected=Java_org_llmasr_minimal_asr_JniNativeTranscription_prepareBackendNative(&foreignEnv,nullptr,c,cache,1,nullptr)<0;
     else if(operation=="request")rejected=Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribeWithListener(&foreignEnv,nullptr,c,w,lang,cache,nullptr)==nullptr;
     else if(operation=="report")rejected=Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(&foreignEnv,nullptr)==nullptr;
     else{Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(&foreignEnv,nullptr);rejected=pending;}
    }catch(...){failure=std::current_exception();}});foreign.join();if(failure)std::rethrow_exception(failure);
    require(rejected&&pending,"GPU_FOREIGN_WORKER_MUST_REJECT");
    require(gpu_resident==graph&&graph->engine==same&&graph->scope.get()==scope&&graph->executor==executor&&graph->worker==worker&&!engine_poisoned&&!quarantined_graph&&releases==0&&creates==1&&loads==1&&nonterminalCalls==workBefore&&responses==responseBefore&&terminalCalls==terminalBefore&&!resident,"GPU_FOREIGN_WORKER_MUTATED_OWNER");
    pending=false;require(prepare()==0&&request()&&!pending&&gpu_resident==graph,"GPU_OWNER_AFTER_FOREIGN_REJECTION");
    auto report=Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(&env,nullptr);
    require(report&&!pending&&std::string(arrays[report].begin(),arrays[report].end())=="v1 opencl opencl cpu resident 0","GPU_OWNER_REPORT_AFTER_FOREIGN");
   }
   Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(&env,nullptr);
   require(!gpu_resident&&releases==1&&terminalCalls==1&&!engine_poisoned,"GPU_OWNER_RELEASE_AFTER_FOREIGN");
  }else if(scenario.find("gpu-report-")==0){
   require(request()&&!pending&&responses==1&&cleanups==1,"GPU_REPORT_FAULT_REQUEST_PRECONDITION");
   auto healthyReport=Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(&env,nullptr);
   require(healthyReport&&!pending&&std::string(arrays[healthyReport].begin(),arrays[healthyReport].end())=="v1 opencl opencl cpu resident 0","GPU_REPORT_FAULT_VALID_REPORT_PRECONDITION");
   const bool allocation=scenario.find("allocation")!=std::string::npos;
   terminalBad=scenario.find("terminal")!=std::string::npos;allocateBad=allocation;copyBad=!allocation;
   auto failedReport=Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(&env,nullptr);
   require(!failedReport&&pending,"GPU_REPORT_FAULT_MUST_NOT_RETURN_SUCCESS");
   allocateBad=copyBad=false; // Only the independent report call had a JNI fault.
   if(terminalBad){
    require(engine_poisoned&&quarantined_graph&&quarantined_graph->engine==same&&quarantined_graph->scope&&quarantined_graph->executor&&!gpu_resident&&releases==0&&terminalCalls==1&&!last_report,"GPU_REPORT_FAILURE_FULL_GRAPH_QUARANTINE_REQUIRED");
    const int before=responses;pending=false;require(prepare()<0&&pending,"GPU_REPORT_POISON_PREPARE_ADMITTED");pending=false;require(!request()&&pending&&responses==before,"GPU_REPORT_POISON_REQUEST_ADMITTED");
    pending=false;require(!Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(&env,nullptr)&&pending,"GPU_REPORT_POISON_REPORT_AVAILABLE");
    pending=false;Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(&env,nullptr);require(pending&&releases==0&&terminalCalls==1,"GPU_REPORT_POISON_RELEASE_FREED_GRAPH");
   }else{
    require(!gpu_resident&&releases==1&&terminalCalls==1&&!engine_poisoned&&!last_report,"GPU_REPORT_FAILURE_CHECKED_EVICTION_REQUIRED");
    pending=false;require(!Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(&env,nullptr)&&pending,"GPU_REPORT_FAILURE_LATER_REPORT_AVAILABLE");
   }
  }else{
   completionBad=scenario=="gpu-unconfirmed";terminalBad=scenario=="gpu-terminal-failure";
   allocateBad=scenario=="gpu-allocation";copyBad=scenario=="gpu-copy";responseBad=terminalBad;
   require(!request()&&pending,"GPU_FAILED_REQUEST_SUCCESS");
   if(completionBad||terminalBad){require(engine_poisoned&&quarantined_graph&&quarantined_graph->engine==same&&quarantined_graph->scope&&quarantined_graph->executor&&releases==0&&!quarantined_graph->prompt.empty(),"GPU_FULL_GRAPH_NOT_RETAINED");}
   else require(!gpu_resident&&releases==1&&terminalCalls==1,"GPU_JNI_FAILURE_NOT_EVICTED");
  }
  std::cout<<"PASS actual JNI bridge controlled "<<scenario<<std::endl;return 0;
 }
 if(scenario=="unprepared"){ require(request()==nullptr&&creates==0&&pending,"UNPREPARED_FALLBACK_LOAD");}
 else if(scenario=="loadfail"){loadBad=true;require(prepare()<0&&pending&&releases==1&&!resident,"LOAD_FAILURE_RETAINED");}
 else{
  require(prepare()>=0&&!pending&&creates==1&&loads==1&&cleanups==0,"FRESH_PREPARE_CALLED_NORMAL_CLEANUP");
  require(phases==(reentryPhase==1?std::vector<int>({1}):std::vector<int>({1,2})),"PREPARE_PHASES");phases.clear();
  if(scenario=="cpu-live"){liveProbe(&env,c,w,lang,cache);}
  else if(!reentry.empty() || scenario=="legacy") {
   if(reentryPhase<=2 && !reentry.empty())require(nestedRan&&nestedRejected&&nestedPreserved&&!pending,"PREPARE_REENTRY_NOT_REJECTED_SAFELY");
   auto out=scenario=="legacy"?Java_org_llmasr_minimal_asr_JniNativeTranscription_transcribe(&env,nullptr,c,w,lang,cache):request();
   require(out&&!pending,"OUTER_REENTRY_REQUEST_FAILED");
   if(reentry=="thread") {otherThread.join();require(otherFinished&&!resident&&releases==1,"CROSS_THREAD_VALID_SERIALIZATION_FAILED");}
   else {
    if(!reentry.empty())require(nestedRan&&nestedRejected&&nestedPreserved&&resident,"NESTED_REENTRY_EVICTED_OUTER");
    reentry.clear();require(request()&&!pending&&resident&&cleanups==2,"SUBSEQUENT_REQUEST_AFTER_REENTRY_FAILED");
   }
  }else if(scenario=="normal"){
   require(prepare()==0&&creates==1,"PREPARE_NOT_IDEMPOTENT");
   for(int i=0;i<3;++i){auto a=request();require(a&&!pending&&resident,"WARM_REQUEST_EVICTED");std::string text(arrays[a].begin(),arrays[a].end());require(text.find("0 ")==0&&text.find("\npublic")!=std::string::npos,"WARM_PROTOCOL");}
   require(creates==1&&loads==1&&responses==3&&cleanups==3&&releases==0,"REQUEST_RELOADED");require(phases==std::vector<int>({3,4,3,4,3,4}),"WARM_FAKE_LOAD_PHASES");
  }else{
   allocateBad=scenario=="allocation";copyBad=scenario=="copy";utfBad=scenario=="utf";responseBad=scenario=="response";cleanupBad=scenario=="cleanup";cleanupThrow=scenario=="cleanupthrow";pending=scenario=="pending";callbackBad=scenario=="callback";
   auto out=request();
   if(callbackBad)require(out&&!pending&&resident,"OPTIONAL_CALLBACK_CHANGED_RESULT");
   else require(!out&&pending&&!resident&&releases==1,"FAILED_REQUEST_RESIDENT_RETAINED");
   if(allocateBad||copyBad)require(cleanups==1,"ALLOCATION_BEFORE_CLEANUP");
  }
 }
 Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(&env,nullptr);
 require(!resident,"RELEASE_RETAINED");std::cout<<"PASS actual JNI bridge controlled "<<scenario<<std::endl;return 0;
}catch(const std::exception&e){std::cerr<<"ASSERTION: "<<e.what()<<std::endl;return 1;}}
