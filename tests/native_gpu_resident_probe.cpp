// Controlled ports compile the ACTUAL authored OpenCL barrier/terminal definitions.
// Not real Runtime/Llm ABI, a device driver, kernel, model or ASR proof.
#include <atomic>
#include <condition_variable>
#include <future>
#include <iostream>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <thread>
#include <vector>
#include <chrono>
#include <map>
#include <set>
#include <string>
#include <tuple>
#include <deque>
constexpr int CL_SUCCESS=0;
namespace ports { static std::vector<int> finished; static int fail=0,throwing=0; }
namespace cl { struct CommandQueue {
    int handle; explicit CommandQueue(int h):handle(h){}
    int get() const {return handle;}
    int finish(){ports::finished.push_back(handle);if(handle==ports::throwing)throw std::runtime_error("queue");return handle==ports::fail?-5:0;}
}; }
namespace worker_ports {
static std::mutex gate;static std::condition_variable cv;
static bool fault=false,unwind=false,release=false;
struct Key {
 std::string a,b;
 Key()=default;Key(const Key&)=default;
 Key& operator=(const Key& other){a=other.a;b=other.b;return *this;}
 Key& operator=(const std::tuple<std::string,std::string>& value){
  if(fault)throw std::bad_alloc();a=std::get<0>(value);b=std::get<1>(value);return *this;
 }
 ~Key(){if(fault&&std::uncaught_exception()){
  std::unique_lock<std::mutex> lock(gate);unwind=true;cv.notify_all();cv.wait(lock,[]{return release;});
 }}
 bool operator<(const Key& other)const{return std::tie(a,b)<std::tie(other.a,other.b);}
};
}
namespace cl {struct Program{};}
namespace MNN { class OpenCLRuntime { public:
    bool asrRequestComplete() noexcept;
    bool asrTerminalDrain() noexcept;
    bool asrFinishQueues() noexcept;
    std::atomic<bool> mAsrDrainFailed{false};bool mAsrDrainDone=false;
    bool mGemmTuneStop=false,mPrebuildStop=false,mGemmTuneInFlight=false,mGemmAdmissionClosed=false,mPrebuildAdmissionClosed=false,mPrebuildInFlight=false;
    int mPrebuildResizeDepth=0,mPrebuildTuneDepth=0;
    std::mutex mGemmParamsMutex,mPrebuildMutex;
    std::condition_variable mGemmTuneCV,mPrebuildCV,mGemmIdleCV;
    std::thread mGemmTuneThread,mPrebuildThread;
    std::vector<int> mGemmTuneJobs;
    using PrebuildKey=worker_ports::Key;
    struct PrebuildTask {std::string programName,buildOptionsStr;bool required=false,highPriority=false;};
    struct ProgramWithKernel {cl::Program program;};
    std::deque<PrebuildTask> mPrebuildQueue;
    std::map<PrebuildKey,ProgramWithKernel> mBuildProgramMap;
    std::set<PrebuildKey> mPrebuildCompleted,mPrebuildFailed;
    PrebuildKey mPrebuildInFlightKey;
    std::mutex mProgramBuildMutex,mBuildProgramMutex;
    void loadProgram(const std::string&,cl::Program*){}
    bool buildProgram(const std::string&,cl::Program*){return true;}
    void prebuildWorker();
    std::shared_ptr<cl::CommandQueue> mCommandQueuePtr,mCommandQueueTuning,mRecordableQueuePtr,mGemmCommandQueue;
}; }
#define LLM_ASR_TERMINAL_DRAIN_PROBE
#define LLM_ASR_TERMINAL_DRAIN_PORTS <cstddef>
#include LLM_ASR_OPENCL_DRAIN_SOURCE
#ifdef LLM_ASR_PREBUILD_BODY
namespace MNN {
#include LLM_ASR_PREBUILD_BODY
}
#endif
#define LLM_ASR_KV_RANGE_PROBE
#include LLM_ASR_KV_SOURCE
static void check(bool value,const char* message){if(!value)throw std::runtime_error(message);}
static void queues(MNN::OpenCLRuntime& r){
 r.mCommandQueuePtr=std::make_shared<cl::CommandQueue>(1);
 r.mCommandQueueTuning=std::make_shared<cl::CommandQueue>(2);
 r.mRecordableQueuePtr=std::make_shared<cl::CommandQueue>(1);
 r.mGemmCommandQueue=std::make_shared<cl::CommandQueue>(3);
}
static void actualWorker(){
#ifdef LLM_ASR_PREBUILD_BODY
 MNN::OpenCLRuntime r;queues(r);
 {std::lock_guard<std::mutex> lock(r.mPrebuildMutex);r.mPrebuildQueue.push_back({"one","options",false,false});}
 worker_ports::fault=true;worker_ports::unwind=false;worker_ports::release=false;
 std::thread worker([&]{r.prebuildWorker();});
 bool reached;
 {std::unique_lock<std::mutex> lock(worker_ports::gate);reached=worker_ports::cv.wait_for(lock,std::chrono::seconds(3),[]{return worker_ports::unwind;});}
 std::promise<bool> result;auto future=result.get_future();
 std::thread boundary([&]{result.set_value(r.asrRequestComplete());});
 const bool early=future.wait_for(std::chrono::milliseconds(100))==std::future_status::ready;
 const bool healthy=early?future.get():false;
 {std::lock_guard<std::mutex> lock(worker_ports::gate);worker_ports::release=true;}
 worker_ports::cv.notify_all();worker.join();boundary.join();
 const bool completed=early?healthy:future.get();worker_ports::fault=false;
 check(reached&&!healthy&&!completed&&r.mAsrDrainFailed,"actual prebuild exception must not publish healthy completion");
 check(r.mPrebuildAdmissionClosed,"failed worker completion keeps admission closed");
 // Real production worker body accepts normal queued work across two boundaries.
 MNN::OpenCLRuntime good;queues(good);good.mPrebuildThread=std::thread([&]{good.prebuildWorker();});
 bool ok=true;
 for(int i=0;i<2;++i){
  {std::lock_guard<std::mutex> lock(good.mPrebuildMutex);good.mPrebuildQueue.push_back({std::to_string(i),"options",false,false});}
  good.mPrebuildCV.notify_all();ok=good.asrRequestComplete()&&ok;
  {std::lock_guard<std::mutex> lock(good.mPrebuildMutex);ok=ok&&good.mPrebuildCompleted.size()==size_t(i+1)&&!good.mPrebuildStop;}
 }
 ok=good.asrTerminalDrain()&&ok;check(ok,"actual queued prebuild worker remains reusable across requests");
#endif
}
int main(int argc,char**argv){try{
 if(argc==2&&std::string(argv[1])=="worker"){actualWorker();std::cout<<"PASS actual prebuild worker body exception and queued reuse\n";return 0;}
 MNN::OpenCLRuntime r;queues(r);
 // Idle worker threads stay alive across both successful request boundaries.
 std::atomic<int> joined{0};
 r.mGemmTuneThread=std::thread([&]{std::unique_lock<std::mutex> l(r.mGemmParamsMutex);r.mGemmTuneCV.wait(l,[&]{return r.mGemmTuneStop;});++joined;});
 r.mPrebuildThread=std::thread([&]{std::unique_lock<std::mutex> l(r.mPrebuildMutex);r.mPrebuildCV.wait(l,[&]{return r.mPrebuildStop;});++joined;});
 struct FinalJoin {MNN::OpenCLRuntime& r;~FinalJoin(){
  {std::lock_guard<std::mutex> l(r.mGemmParamsMutex);r.mGemmTuneStop=true;}
  {std::lock_guard<std::mutex> l(r.mPrebuildMutex);r.mPrebuildStop=true;}
  r.mGemmTuneCV.notify_all();r.mPrebuildCV.notify_all();
  if(r.mGemmTuneThread.joinable())r.mGemmTuneThread.join();if(r.mPrebuildThread.joinable())r.mPrebuildThread.join();
 }} finalJoin{r};
 for(int n=0;n<2;++n){ports::finished.clear();check(r.asrRequestComplete(),"reusable completion rejected");
 check(!r.mGemmTuneStop&&!r.mPrebuildStop&&!r.mAsrDrainDone&&joined==0&&r.mGemmTuneThread.joinable()&&r.mPrebuildThread.joinable(),"request boundary must not terminal-stop workers");
 check(!r.mGemmAdmissionClosed&&!r.mPrebuildAdmissionClosed,"successful completion reopens admission");
 check(ports::finished==std::vector<int>({1,2,3}),"request checks all distinct owned queues each time");}
 // Independently blocked producer acknowledgements: no result before both exits.
 {std::lock_guard<std::mutex> l(r.mGemmParamsMutex);r.mGemmTuneInFlight=true;}
 {std::lock_guard<std::mutex> l(r.mPrebuildMutex);r.mPrebuildInFlight=true;}
 std::atomic<bool> done{false};bool result=false;
 std::promise<void> entered;auto start=entered.get_future();
 std::thread boundary([&]{entered.set_value();result=r.asrRequestComplete();done=true;});
 const bool started=start.wait_for(std::chrono::seconds(3))==std::future_status::ready;
 bool premature=done.load();
 {std::lock_guard<std::mutex> l(r.mGemmParamsMutex);r.mGemmTuneInFlight=false;}
 r.mGemmIdleCV.notify_all();
 {std::lock_guard<std::mutex> l(r.mPrebuildMutex);premature=premature||done.load();r.mPrebuildInFlight=false;}
 r.mPrebuildCV.notify_all();boundary.join();
 check(started&&!premature&&done&&result,"request completion retains owner until both worker acknowledgements");
 ports::finished.clear();check(r.asrTerminalDrain()&&r.mAsrDrainDone&&r.mGemmTuneStop&&r.mPrebuildStop&&joined==2&&!r.mGemmTuneThread.joinable()&&!r.mPrebuildThread.joinable(),"final boundary remains terminal");
 check(ports::finished==std::vector<int>({1,2,3}),"terminal shares same all-queue checker");
 auto before=ports::finished;check(r.asrTerminalDrain()&&ports::finished==before,"terminal remains idempotent");
 for(int mode=0;mode<2;++mode){MNN::OpenCLRuntime bad;queues(bad);ports::finished.clear();ports::fail=mode==0?1:0;ports::throwing=mode==1?1:0;
 check(!bad.asrRequestComplete(),"queue error must reject reusable completion");
 check(ports::finished==std::vector<int>({1,2,3}),"queue failure still checks remaining distinct handles");
 ports::fail=ports::throwing=0;check(!bad.asrRequestComplete()&&!bad.asrTerminalDrain(),"unconfirmed completion sticky through final drain");}
 MNN::OpenCLRuntime depth;depth.mPrebuildResizeDepth=1;
 check(!depth.asrRequestComplete(),"active foreground resize must reject without deadlock");
 for(int previous:{0,1,128})for(int seq:{1,9,128}){
 auto range=MNN::OpenCL::asrKVRange(previous,previous,seq,0);
 check(range.start==0&&range.length==seq,"new request KV must not copy old prefix");}
 std::cout<<"PASS actual nonterminal/terminal queue routines and production KV helper; controlled ports only\n";return 0;
}catch(const std::exception& e){std::cerr<<"ASSERTION: "<<e.what()<<'\n';return 1;}}
