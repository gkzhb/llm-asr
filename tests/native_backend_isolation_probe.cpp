// Standalone control/ownership test of the actual production terminal routine.
// No fake Llm declaration, MNN linking, OpenCL driver or kernel execution.
#define LLM_ASR_TERMINAL_POLICY_ONLY
#include "../native/apk/asr_jni.cpp"
#include <atomic>
#include <memory>
#include <condition_variable>
#include <iostream>
#include <mutex>
#include <stdexcept>
#include <thread>
#include <chrono>
#include <string>
#include <vector>
#ifdef LLM_ASR_CACHE_SOURCE
#define LLM_ASR_CACHE_POLICY_PROBE
#include LLM_ASR_CACHE_SOURCE
#endif
#ifdef LLM_ASR_OPENCL_DRAIN_SOURCE
namespace drain_probe { static std::vector<int> finished; static std::atomic<int>* joins=nullptr; static bool premature=false; }
constexpr int CL_SUCCESS=0;
namespace cl { struct CommandQueue {
    int handle; bool good; CommandQueue(int h,bool g=true):handle(h),good(g){}
    int get()const{return handle;}
    int finish(){if(drain_probe::joins && drain_probe::joins->load()!=2)drain_probe::premature=true;drain_probe::finished.push_back(handle);return good?0:-5;}
}; }
namespace MNN { class OpenCLRuntime { public:
    bool asrTerminalDrain() noexcept;
    bool asrRequestComplete() noexcept;
    bool asrFinishQueues() noexcept;
    std::atomic<bool> mAsrDrainFailed{false};
    bool mAsrDrainDone=false,mGemmTuneStop=false,mPrebuildStop=false;
    bool mGemmTuneInFlight=false,mGemmAdmissionClosed=false,mPrebuildAdmissionClosed=false,mPrebuildInFlight=false;
    int mPrebuildResizeDepth=0,mPrebuildTuneDepth=0;
    std::vector<int> mGemmTuneJobs,mPrebuildQueue;
    std::mutex mGemmParamsMutex,mPrebuildMutex;
    std::condition_variable mGemmTuneCV,mPrebuildCV,mGemmIdleCV;
    std::thread mGemmTuneThread,mPrebuildThread;
    std::shared_ptr<cl::CommandQueue> mCommandQueuePtr,mCommandQueueTuning,mRecordableQueuePtr,mGemmCommandQueue;
}; }
#define LLM_ASR_TERMINAL_DRAIN_PROBE
#define LLM_ASR_TERMINAL_DRAIN_PORTS <cstddef>
#include LLM_ASR_OPENCL_DRAIN_SOURCE
#endif
struct Graph {
    bool confirmed, retained=false, poisoned=false;
    int disposed=0, queues=0, joined=0;
    bool drain() noexcept { joined=2; queues=4; return confirmed; }
    void quarantine() noexcept { retained=true; poisoned=true; }
    void dispose() noexcept { ++disposed; }
};
void require(bool v,const char* text) { if (!v) throw std::runtime_error(text); }
int main() {
    try {
#ifdef LLM_ASR_CACHE_SOURCE
        {
            bool handled=false,succeeded=false;int exports=0;
            auto failed=[&]{++exports;throw std::bad_alloc();};
            require(!MNN::Express::asrPrepareCacheOnce(handled,succeeded,failed),"cache allocation failure must precede disposal commit");
            require(handled && !succeeded && exports==1,"terminal cache failure records suppression");
            require(!MNN::Express::asrPrepareCacheOnce(handled,succeeded,failed) && exports==1,"terminal cache failure sticky no retry");
            try { MNN::Express::asrCacheOnDestruction(handled,failed); }
            catch (...) { throw std::runtime_error("terminal destructor must not repeat fallible cache export"); }
            require(exports==1,"terminal destructor must not repeat fallible cache export");
            bool ordinary=false;
            MNN::Express::asrCacheOnDestruction(ordinary,[&]{++exports;});
            require(exports==2,"ordinary CPU cache export preserved");
            handled=false;succeeded=false;
            require(MNN::Express::asrPrepareCacheOnce(handled,succeeded,[&]{++exports;}),"successful cache preparation");
            MNN::Express::asrCacheOnDestruction(handled,failed);
            require(exports==3,"prepared terminal destructor skips repeated export");
        }
#endif
        Graph good{true};
        require(llm_asr_terminal::complete(good),"confirmed completion succeeds");
        require(good.disposed==1 && !good.retained && good.joined==2 && good.queues==4,"confirmed graph disposes exactly once");
        // A genuinely blocked drain retains synchronous ownership until return.
        struct Blocked {
            std::mutex mutex; std::condition_variable ready; bool entered=false,allow=false;
            int disposed=0;
            bool drain() noexcept { std::unique_lock<std::mutex> lock(mutex);entered=true;ready.notify_all();ready.wait(lock,[&]{return allow;});return true; }
            void dispose() noexcept {++disposed;}
            void quarantine() noexcept {}
        } blocked;
        std::atomic<bool> returned{false};
        std::thread worker([&]{llm_asr_terminal::complete(blocked);returned=true;});
        {
            std::unique_lock<std::mutex> lock(blocked.mutex);
            if (!blocked.ready.wait_for(lock,std::chrono::seconds(3),[&]{return blocked.entered;})) {
                blocked.allow=true;blocked.ready.notify_all();lock.unlock();worker.join();
                throw std::runtime_error("bounded controlled drain entry");
            }
            const bool premature=returned.load() || blocked.disposed!=0;
            blocked.allow=true; blocked.ready.notify_all(); lock.unlock(); worker.join();
            require(!premature && returned && blocked.disposed==1,"blocked drain must retain owner until actual return");
        }
        Graph bad{false};
        require(!llm_asr_terminal::complete(bad),"unconfirmed completion fails finitely");
        require(bad.disposed==0 && bad.retained && bad.poisoned,"unconfirmed completion must retain complete graph without disposal");
#ifdef LLM_ASR_OPENCL_DRAIN_SOURCE
        for(bool good:{true,false}) {
            MNN::OpenCLRuntime runtime; drain_probe::finished.clear(); drain_probe::premature=false;
            runtime.mCommandQueuePtr=std::make_shared<cl::CommandQueue>(1,good);
            runtime.mCommandQueueTuning=std::make_shared<cl::CommandQueue>(2);
            runtime.mRecordableQueuePtr=std::make_shared<cl::CommandQueue>(1);
            runtime.mGemmCommandQueue=std::make_shared<cl::CommandQueue>(3);
            std::atomic<int> joined{0}; drain_probe::joins=&joined;
            runtime.mGemmTuneThread=std::thread([&]{std::unique_lock<std::mutex> l(runtime.mGemmParamsMutex);runtime.mGemmTuneCV.wait(l,[&]{return runtime.mGemmTuneStop;});++joined;});
            runtime.mPrebuildThread=std::thread([&]{std::unique_lock<std::mutex> l(runtime.mPrebuildMutex);runtime.mPrebuildCV.wait(l,[&]{return runtime.mPrebuildStop;});++joined;});
            const bool drained=runtime.asrTerminalDrain();
            // Emergency join is test-owned cleanup, never evidence of early success.
            if (runtime.mGemmTuneThread.joinable() || runtime.mPrebuildThread.joinable()) {
                {std::lock_guard<std::mutex> l(runtime.mGemmParamsMutex);runtime.mGemmTuneStop=true;}
                {std::lock_guard<std::mutex> l(runtime.mPrebuildMutex);runtime.mPrebuildStop=true;}
                runtime.mGemmTuneCV.notify_all();runtime.mPrebuildCV.notify_all();
                if(runtime.mGemmTuneThread.joinable())runtime.mGemmTuneThread.join();
                if(runtime.mPrebuildThread.joinable())runtime.mPrebuildThread.join();
                throw std::runtime_error("production drain did not join owned workers");
            }
            require(drained==good,"queue error must reject completion");
            require(joined==2 && !drain_probe::premature,"queue finish must follow both real worker joins");
            require(drain_probe::finished==std::vector<int>{1,2,3},"all distinct queue handles must be finished");
            auto before=drain_probe::finished;
            require(runtime.asrTerminalDrain()==good && drain_probe::finished==before,"drain idempotence and sticky failure");
        }
        drain_probe::joins=nullptr;
        MNN::OpenCLRuntime partial; require(partial.asrTerminalDrain(),"partial null queues safe");
#endif
        std::cout<<"PASS production terminal policy confirmed/retained poison\n";
        return 0;
    } catch (const std::exception& e) { std::cerr<<"ASSERTION: "<<e.what()<<'\n'; return 1; }
}
