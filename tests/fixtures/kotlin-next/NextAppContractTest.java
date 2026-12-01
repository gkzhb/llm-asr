import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.llmasr.minimal.AppGraph;
import org.llmasr.minimal.AsrImeService;
import org.llmasr.minimal.asr.InferenceAdapter;
import org.llmasr.minimal.audio.*;
import org.llmasr.minimal.ime.*;
import org.llmasr.minimal.model.*;
import org.llmasr.minimal.platform.OperationContext;
import org.llmasr.minimal.task.*;
import org.llmasr.minimal.transcription.*;

/** Calls real app/controller implementations on explicit host platform fakes, never Android acceptance. */
public final class NextAppContractTest {
    private static int checks;
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(target);
    }
    static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); f.set(target, value);
    }
    static final class GraphDirectory implements AutoCloseable {
        final Path root;
        private final List<ExecutorService> auxiliaries=new ArrayList<>();
        private AppGraph graph;
        private boolean uncertainInstall;
        GraphDirectory(Path root) { this.root=root; }
        private static Field singleton() throws ReflectiveOperationException {
            Field f=AppGraph.class.getDeclaredField("INSTANCE");f.setAccessible(true);return f;
        }
        AppGraph install(android.content.Context context) throws Exception {
            check(graph==null&&!uncertainInstall&&singleton().get(null)==null,"fixture requires its own empty graph slot");
            uncertainInstall=true;
            AppGraph.install(context);
            graph=AppGraph.get();uncertainInstall=false;
            graph.coordinator().awaitFree();return graph;
        }
        // Only the parser fault fixture has evidence installation stopped before creating any worker.
        void confirmParserFailure() throws Exception {
            check(graph==null&&uncertainInstall&&singleton().get(null)==null,"parser failure must precede graph publication");
            uncertainInstall=false;
        }
        void track(ExecutorService executor) { auxiliaries.add(executor); }
        void stopGraph(long millis) throws Exception {
            if(uncertainInstall)throw new IOException("unconfirmed graph installation; retain "+root);
            if(graph==null)return;
            Field singleton=singleton();
            check(singleton.get(null)==graph,"foreign graph must not be reset or deleted");
            ExecutorService shared=(ExecutorService)field(graph.coordinator(),"executor");
            ExecutorService log=(ExecutorService)field(graph.runtimeLogWorker(),"executor");
            ExecutorService history=(ExecutorService)field(graph.imeHistory(),"io");
            // Graceful stops only. Do not interrupt a live task, clear its reference or remove its inputs.
            shared.shutdown();history.shutdown();
            try (AutoCloseable waitForHistory=()->awaitTerminal(history,millis,"graph history");
                 AutoCloseable waitForLog=()->awaitTerminal(log,millis,"log")) {
                try (AutoCloseable closeLog=()->graph.runtimeLogWorker().close()) { awaitTerminal(shared,millis,"shared"); }
            }
            if(graph.coordinator().isBusy()&&!graph.coordinator().isPoisoned())throw new IOException("shared graph still owns work; retain "+root);
            // Poison is sticky busy even after the executor has actually terminated.
            check(singleton.get(null)==graph,"graph ownership changed before reset");
            singleton.set(null,null);graph=null;
        }
        private void awaitTerminal(ExecutorService owner,long millis,String name)throws Exception {
            if(!owner.awaitTermination(millis,TimeUnit.MILLISECONDS))throw new IOException(name+" worker not terminal; retain "+root);
        }
        void close(long millis) throws Exception {
            for(ExecutorService owner:auxiliaries)owner.shutdown();
            for(ExecutorService owner:auxiliaries)awaitTerminal(owner,millis,"auxiliary");
            stopGraph(millis);delete(root);
        }
        public void close() throws Exception { close(5000); }
    }
    static void graph() throws Exception {
        try (GraphDirectory fixture=new GraphDirectory(Files.createTempDirectory("next-graph-"))) {
            android.content.Context context = new android.content.Context(fixture.root.toFile());
            AppGraph graph = fixture.install(context);
            check(graph.context() != null && graph.modelRepository() != null, "real graph assembled");
            check(graph == AppGraph.get() && !graph.coordinator().isBusy(), "graph singleton/startup finalized");
            Throwable seen = null;
            try { AppGraph.install(null); } catch (Throwable failure) { seen = failure; }
            check(seen instanceof IllegalArgumentException && "appContext required".equals(seen.getMessage()),
                "installed Graph must still reject null context before fast return");
            AppGraph.install(context); check(graph == AppGraph.get(), "graph repeat install identity");
        }
    }
    static ModelAccess preparedAccess(Path root) throws Exception {
        return preparedAccess(root,new ModelResidency.Native(){public double prepare(String c,String cache){return 0;}public void release(){}});
    }
    static ModelAccess preparedAccess(Path root,ModelResidency.Native nativeControl) throws Exception {
        return preparedAccess(root,nativeControl,new int[1]);
    }
    static ModelAccess preparedAccess(Path root,ModelResidency.Native nativeControl,int[] ioCalls) throws Exception {
        return preparedAccess(root,nativeControl,ioCalls,null);
    }
    private static ModelAccess preparedAccess(Path root,ModelResidency.Native nativeControl,int[] ioCalls, InferenceBackend.Settings settings) throws Exception {
        Path models=Files.createDirectories(root.resolve("prepared-model"));Files.write(models.resolve("a"),new byte[]{1,2,3});
        Path journal=Files.createDirectories(root.resolve("prepared-proof"));
        ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("a",3,"039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81")));
        ModelReadiness ready=new ModelReadiness();
        ModelVerification.Io io=new ModelVerification.Io(){
            public boolean exists(File f){ioCalls[0]++;return Files.exists(f.toPath(),LinkOption.NOFOLLOW_LINKS);}
            public String identity(File f,boolean directory)throws IOException{ioCalls[0]++;return new java.util.TreeMap<>(Files.readAttributes(f.toPath(),"unix:dev,ino,mode,size,lastModifiedTime,ctime",LinkOption.NOFOLLOW_LINKS)).toString();}
            public byte[] read(String name,int limit)throws IOException{
                ioCalls[0]++;Path p=journal.resolve(name);if(!Files.exists(p))return null;
                try(InputStream in=Files.newInputStream(p)){ByteArrayOutputStream out=new ByteArrayOutputStream();for(int b;(b=in.read())!=-1;){if(out.size()==limit)throw new IOException("limit");out.write(b);}return out.toByteArray();}
            }
            public void write(String name,byte[] bytes)throws IOException{
                ioCalls[0]++;Path temp=journal.resolve(name+".tmp");try(FileOutputStream out=new FileOutputStream(temp.toFile())){out.write(bytes);out.getFD().sync();}
                Files.move(temp,journal.resolve(name),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                try(java.nio.channels.FileChannel channel=java.nio.channels.FileChannel.open(journal,StandardOpenOption.READ)){channel.force(true);}
            }
        };
        ModelVerification verification=new ModelVerification(manifest,ready,io,new ModelVerification.MaintenanceGuard(){public ModelVerification.MaintenanceLease acquire(){return ()->{};}public void invalidate(){}});ModelRepository repo=new ModelRepository(manifest,models.toFile(),()->Long.MAX_VALUE,verification);
        org.llmasr.minimal.modelmanagement.ModelOperationControl control=new org.llmasr.minimal.modelmanagement.ModelOperationControl();
        org.llmasr.minimal.modelmanagement.ModelOperationControl.Operation op=control.tryBegin(org.llmasr.minimal.modelmanagement.ModelOperationControl.Kind.VERIFY);
        ModelVerification.Token token=verification.begin(repo);repo.verifyAll();check(verification.commit(repo,token,new ModelVerification.CommitGate(){public boolean reserve(ModelReadiness.VerifyToken t){return control.tryReserveProofCommit(op,ready,t);}public boolean succeed(ModelReadiness.VerifyToken t){return control.trySucceed(op,ready,t);}}),"synthetic actual proof");control.complete(op,true);
        ModelResidency resident=new ModelResidency(nativeControl,()->true);
        ModelAccess access=new ModelAccess(repo,ready,resident);
        if(settings!=null){access.bindSettings(settings);access.loadBackendSettings();}
        access.prepare("synthetic-config","synthetic-cache");return access;
    }
    static void preInputAdmission() throws Exception {
        Path root=Files.createTempDirectory("preinput-model-");
        final int[] inputs={0};final int[] bridges={0};List<Runnable> jobs=new ArrayList<>();
        try {
            OperationContext context=new OperationContext(){public File filesDir(){return root.toFile();}public File cacheDir(){return root.toFile();}
                public InputStream openAsset(String name){inputs[0]++;return null;}
                public android.content.ContentResolver contentResolver(){inputs[0]++;return new android.content.ContentResolver();}};
            TaskCoordinator owner=new TaskCoordinator(jobs::add);AppState state=new AppState();
            ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("a",3,"039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81")));
            ModelRepository repo=ModelRepository.forWorker(manifest,root.resolve("model").toFile(),()->Long.MAX_VALUE);
            ModelAccess unprepared=new ModelAccess(repo,new ModelReadiness());
            InferenceAdapter inference=new InferenceAdapter(null,unprepared::requireReady,()->{bridges[0]++;},(c,w,l,t,p)->{bridges[0]++;return null;});
            AppReportWriter reports=new AppReportWriter(context);
            AsrOperation ops=new AsrOperation(context,owner,repo,state,new TextExportController<android.net.Uri>(u->null,Runnable::run),inference,reports,unprepared);
            android.content.ContentResolver.calls=0;org.llmasr.minimal.audio.ForegroundRecorder.calls=0;
            check(ops.startSample("Chinese")&&owner.isBusy()&&inputs[0]==0,"sample admitted no UI IO");jobs.remove(0).run();
            check(ops.startWave(new android.net.Uri(),"Chinese"),"wave admitted");jobs.remove(0).run();
            check(ops.startRecording("Chinese"),"record admitted");jobs.remove(0).run();
            check(inputs[0]==0&&android.content.ContentResolver.calls==0&&org.llmasr.minimal.audio.ForegroundRecorder.calls==0&&bridges[0]==0,"unprepared app must reject before asset/provider/capture/native");
            org.llmasr.minimal.ime.ImeBackend backend=new org.llmasr.minimal.ime.ImeBackend(context,repo,inference,unprepared);
            ImeController ime=new ImeController(owner,backend,()->{});ImeSession session=ime.begin(1,0,"editor");
            check(ime.start(session,"Chinese"),"IME admitted");jobs.remove(0).run();
            check(org.llmasr.minimal.audio.ForegroundRecorder.calls==0&&bridges[0]==0&&!owner.isBusy(),"unprepared real IME backend capture0 and owner finalized");
        } finally {check(jobs.isEmpty(),"preinput worker final exit");delete(root);}
    }
    static void operation() throws Exception {
        Path root = Files.createTempDirectory("next-operation-");
        try {
            PcmWave pcm = new PcmWave(); pcm.append(new short[PcmWave.MIN_SAMPLES], PcmWave.MIN_SAMPLES);
            byte[] sample = pcm.finish();
            OperationContext context = new OperationContext() {
                public File filesDir() { return root.toFile(); }
                public File cacheDir() { return root.toFile(); }
                public InputStream openAsset(String name) { return new ByteArrayInputStream(sample); }
                public android.content.ContentResolver contentResolver() { return new android.content.ContentResolver(); }
            };
            ModelManifest manifest = new ModelManifest(Arrays.asList(new ModelEntry("a", 0, String.join("", Collections.nCopies(64,"0")))));
            ModelRepository repository = ModelRepository.forWorker(manifest, root.resolve("model").toFile(), () -> Long.MAX_VALUE);
            TaskCoordinator coordinator = new TaskCoordinator(Runnable::run);
            AppState state = new AppState();
            InferenceAdapter inference = new InferenceAdapter(null, () -> {}, () -> {},
                (c,w,l,t,listener) -> "1 2 3\n<asr_text>synthetic".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            AppReportWriter reports = new AppReportWriter(context);
            AsrOperation operation = new AsrOperation(context, coordinator, repository, state,
                new TextExportController<android.net.Uri>(target -> new ByteArrayOutputStream(), Runnable::run), inference, reports, preparedAccess(root));
            reports.failSuccess = true;
            check(operation.startSample("Chinese"), "real operation admitted");
            check(!reports.reportedAtSuccess, "success report must precede inferenceReported");
            check(reports.successes == 1 && reports.failures == 1 && state.lastText().isEmpty(), "report failure preserves lifecycle failure");
            check(!coordinator.isBusy() && reports.lastContext.inputWav != null && !reports.lastContext.inputWav.exists(), "operation cleanup owns actual request WAV");
            reports.failSuccess = false;
            check(operation.startSample("Chinese"), "operation retry admitted");
            check(reports.lastContext.inferenceReported && state.lastText().equals("synthetic"), "real success after report");
            state.setLastText("old"); ResultState.Snapshot old = state.resultState().begin();
            check(operation.clearResults() && state.lastText().isEmpty(), "clear uses actual result facade");
            check(state.resultState().currentRevision() != old.revision && !coordinator.isBusy(), "clear revision/owner");
        } finally { delete(root); }
    }
    static void liveTerminal() throws Exception {
        for(String mode:Arrays.asList("cancel-first","success-first","io-failure","edit-before-finish","opencl-deny","opencl-reuse","release-before-start","partial-failure"))liveTerminalCase(mode);
    }

    private static void liveTerminalCase(String mode) throws Exception {
        Path root=Files.createTempDirectory("live-terminal-");
        java.util.concurrent.ExecutorService executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        TaskCoordinator coordinator=new TaskCoordinator(executor);
        java.util.concurrent.CountDownLatch reached=new java.util.concurrent.CountDownLatch(1), resume=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean streamClosed=new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger recordings=new java.util.concurrent.atomic.AtomicInteger(), commits=new java.util.concurrent.atomic.AtomicInteger();
        try {
            boolean gpu=mode.equals("opencl-reuse"), multiple=gpu||mode.equals("partial-failure");
            InferenceBackend.Settings selected=new InferenceBackend.Settings(new InferenceBackend.Store(){public String read(){return "opencl";}public boolean commit(String s){throw new AssertionError("backend must not change");}});
            java.util.concurrent.atomic.AtomicInteger loads=new java.util.concurrent.atomic.AtomicInteger(), requests=new java.util.concurrent.atomic.AtomicInteger();
            ModelAccess access=preparedAccess(root,new ModelResidency.Native(){
                public double prepare(String c,String t){throw new AssertionError("explicit backend required");}
                public double prepare(String c,String t,InferenceBackend backend){check(backend==(gpu?InferenceBackend.OPENCL:InferenceBackend.CPU),"prepared selected backend");loads.incrementAndGet();return 0;}
                public void release(){}
            },new int[1],gpu?selected:null);
            if(mode.equals("opencl-deny")){access.bindSettings(selected);access.loadBackendSettings();}
            OperationContext context=new OperationContext(){public File filesDir(){return root.toFile();}public File cacheDir(){return root.toFile();}public InputStream openAsset(String n){throw new AssertionError("unexpected asset");}public android.content.ContentResolver contentResolver(){return null;}};
            ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("a",0,String.join("",Collections.nCopies(64,"0")))));
            ModelRepository repo=ModelRepository.forWorker(manifest,root.resolve("unused").toFile(),()->Long.MAX_VALUE);
            AppState state=new AppState();state.setLastText("existing");
            AppReportWriter reports=new AppReportWriter(context);
            Thread[] worker={null};
            InferenceAdapter adapter=new InferenceAdapter(null,access::requireResidentReady,()->{throw new AssertionError("live path never loads per segment");},(c,w,l,t,p)->{
                check(Thread.currentThread()==worker[0],"score owner must also own ASR");
                int n=requests.incrementAndGet();
                if(n>1 && mode.equals("partial-failure"))throw new IllegalStateException("controlled second ASR failure");
                return ("0 1 2\n"+(n==1?"segment。":"word。")).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            },new InferenceAdapter.Session(){public Object enter()throws IOException{return access.enterRequest();}public void finish(Object t,boolean ok)throws Exception{access.finishRequest(t,ok);}
                public InferenceBackend.Report executionReport(Object t){
                    return InferenceBackend.Report.parse((gpu?"v1 opencl opencl cpu resident 0":"v1 cpu cpu cpu resident 0").getBytes(java.nio.charset.StandardCharsets.US_ASCII),access.executionBackend());
                }});
            AsrOperation operation=new AsrOperation(context,coordinator,repo,state,null,adapter,reports,access);
            ForegroundRecorder.live=(control,gate,sink)->{
                recordings.incrementAndGet();
                try {
                    check(gate.start(()->{}),"live hardware start admitted");
                    int count=multiple?12288:1664;
                    for(int at=0;at<count;at+=1600){int n=Math.min(1600,count-at);sink.accept(at,new short[n],n);}
                    control.stop();return count;
                }finally{control.captureReleased();}
            };
            reports.live=(ctx,n)->{
                check(n==(gpu?2:1) && streamClosed.get(),"successful report requires exact segments and true stream close");
                commits.incrementAndGet();reached.countDown();awaitLiveTerminal(resume);
                if(mode.equals("io-failure"))throw new IOException("live report IO failed");
            };
            // The Kotlin internal method suffix follows the compiler module name.
            java.lang.reflect.Method entry=Arrays.stream(AsrOperation.class.getMethods()).filter(m->m.getName().startsWith("startLiveRecording$")).findFirst().orElseThrow(AssertionError::new);
            LiveRecordingSession.Scorer scorer=(control,c,t,backend)->{
                check(backend==(gpu?InferenceBackend.OPENCL:InferenceBackend.CPU),"selected backend reaches native open port");
                worker[0]=Thread.currentThread();
                if(mode.equals("release-before-start"))operation.startRelease();
                return new LiveRecordingSession.ScoreStream(){
                    int frame;
                    public float score(short[] pcm,int n){check(Thread.currentThread()==worker[0],"same worker scoring");int f=frame++;return multiple&&f>=4&&f<14?0f:1f;}
                    public void close(){check(control.released()&&Thread.currentThread()==worker[0],"scorer close after capture release on worker");streamClosed.set(true);if(mode.equals("cancel-first")){reached.countDown();awaitLiveTerminal(resume);}}
                };
            };
            boolean admitted=(Boolean)entry.invoke(operation,"auto",(java.util.function.BooleanSupplier)()->true,
                new LiveRecordingSession(access,adapter,coordinator,scorer));
            check(admitted,"actual live task admitted");
            if(mode.equals("opencl-deny")||mode.equals("release-before-start")||mode.equals("partial-failure")) {
                coordinator.awaitFree();
                check(commits.get()==0&&reports.failures==1&&!reports.lastContext.inferenceReported,"rejected or partial request not success");
                if(mode.equals("opencl-deny"))check(recordings.get()==0&&worker[0]==null&&requests.get()==0&&state.lastText().equals("existing"),"mismatched resident refuses before open and capture");
                if(mode.equals("release-before-start"))check(streamClosed.get()&&requests.get()==0&&state.lastText().equals("existing"),"generation/pending release rejects hardware after open");
                if(mode.equals("partial-failure"))check(streamClosed.get()&&requests.get()==2&&state.lastText().equals("existing\nsegment"),"partial failure cannot restore pending punctuation");
                return;
            }
            awaitLiveTerminal(reached);
            RecordingControl control=operation.recording();
            check(control!=null&&control.released()&&coordinator.isBusy(),"request owner retained at terminal barrier");
            try {
                check(control.cancel()==mode.equals("cancel-first"),"cancel winner must agree with live terminal claim");
                if(mode.equals("edit-before-finish"))check(state.applyEdit(state.resultState().currentRevision(),"user edit")>=0,"edit at report barrier");
            }finally{resume.countDown();}
            coordinator.awaitFree();
            String expected=gpu?"existing\nsegment word。":mode.equals("success-first")?"existing\nsegment。":mode.equals("edit-before-finish")?"user edit":"existing\nsegment";
            check(recordings.get()==1&&streamClosed.get()&&loads.get()==1&&requests.get()==(gpu?2:1)&&state.lastText().equals(expected),"preserve text on actual terminal: "+mode+": "+state.lastText());
            if(mode.equals("cancel-first"))check(commits.get()==0&&reports.cancels==1&&!reports.lastContext.inferenceReported,"cancel winner must not write success");
            else if(mode.equals("io-failure"))check(commits.get()==1&&reports.failures==1&&reports.cause instanceof IOException&&!reports.lastContext.inferenceReported&&!state.lastStatus().contains("实时录音结束"),"report IO error is not successful completion");
            else check(commits.get()==1&&reports.failures==0&&reports.cancels==0&&reports.lastContext.inferenceReported&&state.lastStatus().contains("实时录音结束"),"single successful terminal after report IO");
            check(reports.lastContext.inputWav!=null&&!reports.lastContext.inputWav.exists()&&operation.recording()==null,"actual request cleanup before owner release");
        } finally {
            resume.countDown();executor.shutdown();
            check(executor.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS),"actual live worker must exit before fixture cleanup");
            ForegroundRecorder.live=(c,g,sink)->{throw new AssertionError("live capture fixture not installed");};delete(root);
        }
    }

    private static void awaitLiveTerminal(java.util.concurrent.CountDownLatch latch) {
        try{check(latch.await(5,java.util.concurrent.TimeUnit.SECONDS),"live terminal barrier reached");}catch(InterruptedException interrupted){throw new AssertionError(interrupted);}
    }

    static void residentOwnerRelease() throws Exception {
        Path root=Files.createTempDirectory("resident-owner-");List<Runnable> jobs=new ArrayList<>();int[] unload={0};
        try {
            ModelAccess access=preparedAccess(root,new ModelResidency.Native(){public double prepare(String c,String t){return 0;}public void release(){unload[0]++;}});
            PcmWave pcm=new PcmWave();pcm.append(new short[PcmWave.MIN_SAMPLES],PcmWave.MIN_SAMPLES);byte[] sample=pcm.finish();
            OperationContext context=new OperationContext(){public File filesDir(){return root.toFile();}public File cacheDir(){return root.toFile();}public InputStream openAsset(String n){return new ByteArrayInputStream(sample);}public android.content.ContentResolver contentResolver(){return new android.content.ContentResolver();}};
            ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("a",0,String.join("",Collections.nCopies(64,"0")))));ModelRepository repo=ModelRepository.forWorker(manifest,root.resolve("unused").toFile(),()->Long.MAX_VALUE);
            TaskCoordinator owner=new TaskCoordinator(jobs::add);AppState state=new AppState();AsrOperation[] ops={null};
            InferenceAdapter adapter=new InferenceAdapter(null,access::requireResidentReady,()->{throw new AssertionError("warm request library");},(c,w,l,t,p)->{
                check(owner.isBusy(),"native owner busy");ops[0].startRelease();ops[0].startRelease();
                check(unload[0]==0&&jobs.isEmpty(),"busy release cannot unload or queue before actual owner finish");
                try{access.requireResidentReady();throw new AssertionError("pending request admission");}catch(IOException expected){}
                p.onPhase(3);p.onPhase(4);return "0 1 2\npublic".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            },new InferenceAdapter.Session(){public Object enter()throws IOException{return access.enterRequest();}public void finish(Object token,boolean ok)throws Exception{access.finishRequest(token,ok);}});
            AppReportWriter reports=new AppReportWriter(context);
            ops[0]=new AsrOperation(context,owner,repo,state,new TextExportController<android.net.Uri>(u->null,Runnable::run),adapter,reports,access);
            check(ops[0].startSample("auto")&&jobs.size()==1,"owner inference admitted");jobs.remove(0).run();
            check(unload[0]==0&&jobs.size()==1&&owner.isBusy(),"owner true exit queues exactly one maintenance release");
            check(reports.lastContext.inputWav!=null&&!reports.lastContext.inputWav.exists(),"request cleanup before native unload");jobs.remove(0).run();
            check(unload[0]==1&&!owner.isBusy()&&!access.residentSnapshot().getPendingRelease(),"pending native unload after runner cleanup once");
            TaskCoordinator rejected=new TaskCoordinator(r->{throw new java.util.concurrent.RejectedExecutionException("controlled");});
            AsrOperation failOps=new AsrOperation(context,rejected,repo,state,new TextExportController<android.net.Uri>(u->null,Runnable::run),adapter,reports,access);
            failOps.startRelease();check(!rejected.isBusy()&&access.residentSnapshot().getPendingRelease(),"rejected maintenance leaves admission closed no spin");
            failOps.startRelease();check(!rejected.isBusy()&&access.residentSnapshot().getPendingRelease(),"explicit rejected retry bounded");
        } finally {check(jobs.isEmpty(),"resident owner worker exited before remove");delete(root);}
    }
    static void variantSelectedPaths() throws Exception {
        Path root=Files.createTempDirectory("variant-selected-path-");List<Runnable> jobs=new ArrayList<>();List<String> nativePaths=new ArrayList<>();
        try {
            Path files=Files.createDirectory(root.resolve("files")),cache=Files.createDirectory(root.resolve("cache"));
            List<ModelEntry> entries=new ArrayList<>();String hash=ModelPackagePolicy.sha(new byte[]{1,2,3});
            for(int i=0;i<7;i++)entries.add(new ModelEntry("f"+i,3,hash));
            FixedModelPackage fixed=new FixedModelPackage(new ModelManifest(entries),"selected-fixture","mnn",1048576);
            final Map<String,Map<String,byte[]>> journals=new HashMap<>();final byte[][] metadata={null};
            ModelCatalog.Io io=new ModelCatalog.Io(){byte[] recovery;public byte[]readRecovery(){return recovery;}public void writeRecovery(byte[]b){recovery=b.clone();}public void clearRecovery(){recovery=null;}public byte[]readCatalog(){return metadata[0];}public void writeCatalog(byte[]b){metadata[0]=b.clone();}public ModelVerification.Io proof(String key){return new ModelVerification.Io(){public boolean exists(File f){return f.exists();}public String identity(File f,boolean d)throws IOException{return new TreeMap<>(Files.readAttributes(f.toPath(),"unix:dev,ino,mode,size,lastModifiedTime,ctime",LinkOption.NOFOLLOW_LINKS)).toString();}public byte[]read(String n,int l){return journals.getOrDefault(key,Collections.emptyMap()).get(n);}public void write(String n,byte[]b){journals.computeIfAbsent(key,k->new HashMap<>()).put(n,b.clone());}};}};
            ModelResidency resident=new ModelResidency(new ModelResidency.Native(){public double prepare(String c,String t){nativePaths.add("prepare:"+c);return 0;}public void release(){nativePaths.add("release");}},()->true);
            ModelReadiness projected=new ModelReadiness();ModelCatalog catalog=new ModelCatalog(fixed,files.toFile(),cache.toFile(),()->Long.MAX_VALUE,resident,io,projected);catalog.load();
            ModelDeployment model=catalog.selected();Files.createDirectory(files.resolve("model"));for(int i=0;i<7;i++)Files.write(files.resolve("model/f"+i),new byte[]{1,2,3});
            ModelVerification proof=model.repository.verification();ModelVerification.Token token=proof.begin(model.repository);model.repository.verifyAll();check(proof.commit(model.repository,token,new ModelVerification.CommitGate(){public boolean reserve(ModelReadiness.VerifyToken t){return model.readiness.accepts(t);}public boolean succeed(ModelReadiness.VerifyToken t){return model.readiness.commitVerified(t);}}),"selected actual SHA proof");
            ModelAccess access=ModelAccess.forCatalog(catalog,resident);TaskCoordinator owner=new TaskCoordinator(jobs::add);
            PcmWave pcm=new PcmWave();pcm.append(new short[PcmWave.MIN_SAMPLES],PcmWave.MIN_SAMPLES);byte[] wav=pcm.finish();
            OperationContext context=new OperationContext(){public File filesDir(){return files.toFile();}public File cacheDir(){return cache.toFile();}public InputStream openAsset(String n){return new ByteArrayInputStream(wav);}public android.content.ContentResolver contentResolver(){return new android.content.ContentResolver();}};
            InferenceAdapter inference=new InferenceAdapter(null,access::requireResidentReady,()->{},(c,w,l,t,p)->{check(c.equals(model.configPath()),"AppIME native path must match selected snapshot");nativePaths.add("infer:"+c);p.onPhase(3);p.onPhase(4);return "0 1 2\npublic".getBytes(java.nio.charset.StandardCharsets.UTF_8);},new InferenceAdapter.Session(){public Object enter()throws IOException{return access.enterRequest();}public void finish(Object t,boolean ok)throws Exception{access.finishRequest(t,ok);}});
            ModelManifest wrongManifest=new ModelManifest(Arrays.asList(new ModelEntry("a",0,hash)));ModelRepository wrong=ModelRepository.forWorker(wrongManifest,root.resolve("WRONG-LEGACY-CONSTRUCTOR").toFile(),()->Long.MAX_VALUE);
            AsrOperation operation=new AsrOperation(context,owner,wrong,new AppState(),new TextExportController<android.net.Uri>(u->null,Runnable::run),inference,new AppReportWriter(context),access);
            check(operation.startPrepare(),"selected prepare admitted");jobs.remove(0).run();check(operation.startSample("auto"),"selected App request admitted");jobs.remove(0).run();
            ImeBackend backend=new ImeBackend(context,wrong,inference,access);RecordingControl control=new RecordingControl();
            check(owner.submit(()->{backend.qualify(control,s->{});backend.prepare(control,s->{});backend.requireModelReady();RequestContext request=new RequestContext("variant-ime",TaskKind.INFERENCE);try{check(backend.transcribe(request,wav,"auto").equals("public"),"IME selected result");}finally{backend.cleanup(request);}}),"selected IME request admitted");jobs.remove(0).run();
            check(nativePaths.stream().filter(s->s.equals("infer:"+model.configPath())).count()==2,"both real App and IME infer selected path");
            check(nativePaths.stream().filter(s->s.startsWith("prepare:")).count()==1,"same selected generation reused single native resident");
        } finally {check(jobs.isEmpty(),"variant request workers exited");delete(root);}
    }
    static void service() throws Exception {
        TaskCoordinator owner = new TaskCoordinator(Runnable::run);
        ImeController.Backend backend = new ImeController.Backend() {
            public void requireModelReady() { /* Explicit synthetic prepared policy. */ }
            public byte[] capture(RecordingControl control, ImeController.Progress progress) { throw new AssertionError("gated capture required"); }
            public byte[] captureWithStart(RecordingControl control, ImeController.Progress progress, RecordingControl.StartGate gate) {
                gate.start(() -> {}); control.stop(); control.captureReleased(); return new byte[]{1};
            }
            public String transcribe(RequestContext request, byte[] wav, String language) { return "synthetic preview"; }
            public void cleanup(RequestContext request) {}
        };
        ImeController controller = new ImeController(owner, backend, () -> {});
        AsrImeService service = new AsrImeService();
        set(service, "controller", controller); set(service, "alive", true);
        service.onStartInputView(new android.view.inputmethod.EditorInfo(), false);
        ImeSession original = (ImeSession)field(service, "session");
        check(original != null && controller.start(original, "Chinese"), "real Service session and controller preview");
        check(original.preview().equals("synthetic preview"), "preview produced by actual controller");
        service.onFinishInputView(true);
        check(!original.valid() && original.preview().isEmpty(), "Service finishView must invalidate old session");
        check(!controller.commit(original, "fixture:1:field:1:0", 1, 0, text -> { throw new AssertionError("stale editor write"); }), "old Service preview never commits");
        service.onStartInputView(new android.view.inputmethod.EditorInfo(), false);
        ImeSession next = (ImeSession)field(service, "session");
        check(next != original && next.preview().isEmpty(), "same editor restart fresh empty session");
        service.onDestroy(); check(!next.valid() && !owner.isBusy(), "service destroy invalidates without owner leak");
    }
    static final class ImeFixture implements AutoCloseable {
        final TaskCoordinator owner = new TaskCoordinator(Runnable::run);
        int captures, writes, hardwareStarts; Thread hardwareThread;
        final List<String> events = new ArrayList<>();
        final ImeController controller = new ImeController(owner, new ImeController.Backend() {
            public void requireModelReady() { /* Explicit synthetic prepared policy. */ }
            public byte[] capture(RecordingControl c, ImeController.Progress p) { throw new AssertionError("gated capture required"); }
            public byte[] captureWithStart(RecordingControl c, ImeController.Progress p, RecordingControl.StartGate gate) {
                captures++; gate.start(() -> {hardwareStarts++; hardwareThread=Thread.currentThread();}); c.stop(); c.captureReleased(); return new byte[]{1};
            }
            public String transcribe(RequestContext c, byte[] w, String l) { return "synthetic preview"; }
            public void cleanup(RequestContext c) {}
        }, () -> {});
        final AsrImeService service = new AsrImeService();
        final android.view.ViewGroup root;
        final ImeSession original;
        final Path graphRoot = Files.createTempDirectory("ime-ui-readiness-fixture-");
        final GraphDirectory graphDirectory = new GraphDirectory(graphRoot);
        final AppGraph graph;
        final ModelAccess access;
        final int[] proofIo = new int[1];
        boolean retainRoot; // Unconfirmed test worker exit must never permit deletion of its input tree.
        ImeFixture() throws Exception {
            this(new ModelResidency.Native(){public double prepare(String c,String t){return 0;}public void release(){}});
        }
        ImeFixture(ModelResidency.Native nativeControl) throws Exception {
            try {
            graph=graphDirectory.install(new android.content.Context(graphRoot.toFile()));
            // Real three-byte proof and real resident preparation, not a counterfeit READY flag.
            access=preparedAccess(graphRoot,nativeControl,proofIo);
            set(graph,"modelAccess",access);set(graph,"readiness",field(access,"readiness"));set(service,"graph",graph);
            android.widget.Toast.shows=0; android.widget.Toast.text="";android.widget.Toast.failure=null;android.widget.Toast.fatal=null;
            set(service,"controller",controller);set(service,"alive",true);
            service.connection=(text,n)->{writes++;return true;};
            service.onStartInputView(service.info,false);
            original=(ImeSession)field(service,"session");
            check(controller.start(original,"Chinese"),"fixture production preview admitted");
            root=(android.view.ViewGroup)service.onCreateInputView();
            service.event=()->events.add(service.previousCalls==0?"hide":"previous");
            service.manager.event=()->events.add("picker");
            } catch (Exception | Error primary) {
                closeAfterSetupFailure(service,graphDirectory,primary);throw primary;
            }
        }
        android.widget.Button button(String label) {return findButton(root,label);}
        void click(String label) throws Exception {
            android.widget.Button target=button(label);
            check(target!=null&&target.isEnabled(),"actual enabled button: "+label);
            if(!label.equals("录音")) {
                check(target.performClick(),"actual enabled button: "+label);
                return;
            }
            // This finite fake uses a direct coordinator executor. Let the host main pump
            // the real Service capture gate while the synchronous test click owns its worker.
            int beforeCaptures=captures, beforeStarts=hardwareStarts;
            Thread main=Thread.currentThread();
            check(android.os.Looper.myLooper()==android.os.Looper.getMainLooper(),"fixture record pump runs on host main");
            java.util.concurrent.atomic.AtomicReference<Throwable> failure=new java.util.concurrent.atomic.AtomicReference<>();
            Thread worker=new Thread(()->{
                try {
                    check(target.performClick(),"actual enabled button: "+label);
                    if(String.valueOf(target.getContentDescription()).equals("确认丢弃预览并录音"))target.performClick();
                } catch(Throwable caught) {failure.set(caught);}
            },"ime-fixture-record-click");
            worker.start();
            try(AutoCloseable drain=()->{
                try(AutoCloseable join=()->{
                    try {worker.join(5000);} finally {retainRoot=worker.isAlive();}
                    check(!retainRoot,"record click finally actual worker exit");
                }) {
                    if(worker.isAlive())controller.invalidate();
                    android.os.Handler.drain();
                }
            }) {
                long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while(worker.isAlive()&&System.nanoTime()<deadline){android.os.Handler.drain();worker.join(5);}
                check(!worker.isAlive(),"record click and actual main capture gate complete");
            }
            Throwable caught=failure.get();
            if(caught instanceof Error)throw (Error)caught;
            if(caught instanceof Exception)throw (Exception)caught;
            if(caught!=null)throw new AssertionError("record click worker failure",caught);
            if(captures>beforeCaptures)check(hardwareStarts==beforeStarts+1&&hardwareThread==main,
                "manual recording actual hardware callback executes once on host main");
            renderIme(service); // No-op fixture observer does not schedule production UI refresh.
        }

        void stale() throws Exception {
            check(!original.valid()&&original.preview().isEmpty()&&field(service,"session")==null,
                "external switch must invalidate before platform request");
            check(!controller.commit(original,"fixture:1:field:1:0",1,0,text->{writes++;return true;})&&writes==0,
                "external switch never commits old preview");
        }
        public void close() throws Exception {
            check(!retainRoot,"unconfirmed record worker retains fixture inputs: "+graphRoot);
            try(AutoCloseable closeGraph=()->{check(!owner.isBusy(),"IME fixture actual owner exit");graphDirectory.close();}) {
                service.onDestroy();android.os.Handler.pending.clear();android.widget.Toast.failure=null;android.widget.Toast.fatal=null;
            }
        }
    }
    static android.widget.Button findButton(android.view.ViewGroup root,String label) {
        if(!root.isVisibleForHost())return null;
        for(android.view.View child:root.children) {
            if(!child.isVisibleForHost())continue;
            if(child instanceof android.widget.Button) {
                android.widget.Button b=(android.widget.Button)child;
                String d=String.valueOf(b.getContentDescription());
                boolean match=d.equals(label) || label.equals("录音")&&(d.equals("开始录音")||d.equals("重新录音")||d.equals("重试录音")||d.equals("确认丢弃预览并录音"))
                    || label.equals("停止")&&d.equals("停止录音并转写") || label.equals("确认输入")&&d.equals("输入预览文本")
                    || label.equals("重新开始会话")&&d.equals("重新开始会话")
                    || label.equals("切换键盘")&&d.equals("选择输入法");
                if(match)return b;
            }
            if(child instanceof android.view.ViewGroup) {
                android.widget.Button b=findButton((android.view.ViewGroup)child,label);if(b!=null)return b;
            }
        }
        return null;
    }
    static void imeVisibility() throws Exception {
        try(ImeFixture f=new ImeFixture()) {
            android.widget.Button tool=f.button("输入法设置");check(tool!=null&&tool.isVisibleForHost()&&tool.isEnabled(),"Next selector requires visible enabled external tool");
            android.widget.Button action=f.button("录音");check(action!=null&&action.isVisibleForHost()&&action.isEnabled(),"Next selector requires visible enabled primary action");
        }
        try(ImeFixture f=new ImeFixture()) {
            f.button("录音").performClick();
            check(f.button("丢弃 / 重新开始")==null,"dedicated cross action removed");
            int captures=f.captures,writes=f.writes;f.button("返回上一输入法").performClick();
            check(!f.original.valid()&&f.original.preview().isEmpty()&&f.captures==captures&&f.writes==writes,"pending rerecord discard invalidates without capture or commit");
        }
        try(ImeFixture f=new ImeFixture()) {
            f.button("录音").performClick();check(field(f.service,"rerecordFor")!=null,"permission: pending confirmation starts without capture");
            f.service.permission=1;
            renderIme(f.service);check(field(f.service,"rerecordFor")==null,"permission: observed loss revokes rerecord confirmation");
            f.service.permission=0;renderIme(f.service);f.button("录音").performClick();
            check(f.captures==1&&field(f.service,"rerecordFor")!=null,"permission: restored eligibility first click only asks again");
        }
        try(ImeFixture f=new ImeFixture()) {
            f.button("录音").performClick();check(field(f.service,"rerecordFor")!=null,"shown: pending confirmation starts without capture");
            f.service.shown=false;renderIme(f.service);
            check(!f.original.valid()&&f.original.preview().isEmpty()&&field(f.service,"session")==null&&field(f.service,"rerecordFor")==null,
                "shown loss must discard old session and preview before restore");
            check(((android.widget.LinearLayout)field(f.service,"historyPanel")).getVisibility()==android.view.View.GONE&&
                ((android.view.View)field(f.service,"historyScroll")).getVisibility()==android.view.View.GONE,"shown: history panel and outer scroll hidden");
            f.service.shown=true;renderIme(f.service);f.button("录音").performClick();
            check(field(f.service,"session")==null&&field(f.service,"rerecordFor")==null&&f.captures==1&&f.writes==0,
                "shown: restore never revives preview or automatically records or commits");
            check(!f.controller.commit(f.original,"fixture:1:field:1:0",1,0,text->{f.writes++;return true;}),"shown: stale confirmation cannot write");
            f.service.onStartInputView(f.service.info,false);ImeSession fresh=(ImeSession)field(f.service,"session");
            check(fresh!=null&&fresh!=f.original&&fresh.valid()&&fresh.preview().isEmpty()&&f.captures==1&&f.writes==0,
                "shown: explicit fresh session is empty with no automatic action");
            f.click("录音");
            check(f.captures==2&&f.writes==0&&!fresh.preview().isEmpty(),"shown: only manual fresh recording produces a preview");
            renderIme(f.service);f.button("确认输入").performClick();f.button("确认输入").performClick();
            check(f.writes==1&&!f.original.valid()&&f.original.preview().isEmpty(),"shown: fresh preview confirms at most once and old preview never returns");
        }
        try(ImeFixture f=new ImeFixture()) {
            f.button("录音").performClick();check(String.valueOf(f.button("录音").getContentDescription()).equals("确认丢弃预览并录音")&&f.captures==1,"preview re-record asks explicit inline confirmation");
            f.service.info.fieldId++;f.service.onStartInputView(f.service.info,false);
            check(field(f.service,"rerecordFor")==null&&String.valueOf(f.button("录音").getContentDescription()).equals("开始录音")&&f.captures==1&&!f.owner.isBusy(),"late re-record confirmation cannot start new editor session");
        }
        android.inputmethodservice.InputMethodService direct=new android.inputmethodservice.InputMethodService();direct.visibilityModel=true;
        check(direct.switchToPreviousInputMethod()&&direct.previousVisible,"model direct previous keeps show intent");
        android.inputmethodservice.InputMethodService hidden=new android.inputmethodservice.InputMethodService();hidden.visibilityModel=true;
        hidden.requestHideSelf(0);check(hidden.switchToPreviousInputMethod()&&!hidden.previousVisible,"model accepted is not visible after hide");
        try(ImeFixture f=new ImeFixture()) {
            f.service.visibilityModel=true;final List<Boolean> invalid=new ArrayList<>();
            f.service.event=()->invalid.add(!f.original.valid()&&f.original.preview().isEmpty());
            f.click("返回上一输入法");
            check(f.service.previousCalls==1&&f.service.acceptedRequests==1&&f.service.manager.calls==0,"accepted previous never duplicates picker");
            check(f.service.previousVisible,"accepted previous request must leave previous keyboard visible in host visibility model");
            check(f.service.hides==0&&f.service.showRequested&&f.service.selectedIme.equals("previous"),"return preserves platform show intent");
            check(invalid.size()==1&&invalid.get(0),"external switch must invalidate before platform request");
            f.stale();check(f.captures==1&&f.writes==0,"visible previous never records or commits");
        }
    }
    static void imeFallback() throws Exception {
        for(int mode=0;mode<7;mode++) try(ImeFixture f=new ImeFixture()) {
            f.service.visibilityModel=true;f.service.previousResult=false;
            if(mode==1)f.service.previousFailure=new SecurityException("PRIVATE editor sentinel");
            if(mode==2)f.service.previousFailure=new IllegalStateException("PRIVATE editor sentinel");
            if(mode==3)f.service.manager.failure=new SecurityException("PRIVATE editor sentinel");
            if(mode==4)f.service.noManager=true;
            if(mode==5)f.service.serviceFailure=new IllegalStateException("PRIVATE editor sentinel");
            if(mode==6)f.service.hideFailure=new IllegalStateException("PRIVATE hide sentinel");
            f.click("返回上一输入法");
            check(f.service.previousCalls==1&&f.service.manager.calls==(mode==4||mode==5?0:1),
                "previous failure must launch picker once");
            check(f.service.hides==0&&f.service.showRequested&&f.events.get(0).equals("previous"),"return fallback must not clear show intent");
            f.stale();check(f.captures==1&&f.writes==0,"switch does not record or commit");
            check(android.widget.Toast.shows==(mode>=3&&mode<=5?1:0),"only failed picker emits one friendly hint");
            if(android.widget.Toast.shows>0)check(android.widget.Toast.text.equals("暂时无法切换，请使用系统输入法选择入口。"),"picker hint sanitized");
        }
    }
    static void imeInvalidation() throws Exception {
        try(ImeFixture f=new ImeFixture()) {
            final List<Boolean> invalid=new ArrayList<>();
            f.service.event=()->invalid.add(!f.original.valid()&&f.original.preview().isEmpty());
            f.click("返回上一输入法");
            check(invalid.size()==1&&invalid.get(0),"external switch must invalidate before platform request");
            f.stale();check(f.service.previousCalls==1&&f.service.manager.calls==0,"accepted previous never duplicates picker");
        }
    }
    static void imeHideFailure() throws Exception {
        for(String label:new String[]{"切换键盘","输入法设置"}) for(boolean failHide:new boolean[]{false,true}) try(ImeFixture f=new ImeFixture()) {
            f.service.hideChangesShown=true;
            if(failHide)f.service.hideFailure=new IllegalStateException("hide sentinel");
            try{f.click(label);}catch(RuntimeException ignored){/* Assert observable attempt outside listener. */}
            check(f.service.hides==1&&f.service.previousCalls==0,"generic actions retain hide only");
            check(f.service.manager.calls==(label.equals("切换键盘")?1:0)&&f.service.activityCalls==(label.equals("切换键盘")?0:1),"hide failure must not suppress external attempt");
            check(f.events.get(0).equals("hide"),"generic hide precedes external action");f.stale();
        }
        try(ImeFixture f=new ImeFixture()) {
            f.controller.invalidate();set(f.service,"controller",null);
            f.service.hideFailure=new SecurityException("hide sentinel");f.service.previousResult=false;
            f.click("返回上一输入法");
            check(f.service.previousCalls==1&&f.service.manager.calls==1&&f.service.hides==0,"null controller return still attempts fallback without hide");
            check(!((android.widget.Button)field(f.service,"record")).isEnabled(),"null controller cannot restart");
        }
        try(ImeFixture f=new ImeFixture()) {
            f.controller.invalidate();set(f.service,"controller",null);f.service.hideFailure=new SecurityException("hide sentinel");
            f.click("切换键盘");check(f.service.hides==1&&f.service.manager.calls==1,"null controller generic hide failure still attempts picker");
        }
        for(boolean fatalToast:new boolean[]{false,true}) try(ImeFixture f=new ImeFixture()) {
            f.service.previousResult=false;f.service.noManager=true;
            Error fatal=new AssertionError("fatal toast sentinel");
            if(fatalToast)android.widget.Toast.fatal=fatal;else android.widget.Toast.failure=new IllegalStateException("PRIVATE toast sentinel");
            Throwable seen=null;try{f.click("返回上一输入法");}catch(Throwable failure){seen=failure;}
            check(fatalToast?seen==fatal:seen==null,"return contains Toast RuntimeException but propagates Error");
            check(f.service.previousCalls==1&&f.service.hides==0,"Toast failure never retries or hides");f.stale();
        }
        try(ImeFixture f=new ImeFixture()) {
            Error fatal=new AssertionError("fatal previous sentinel");f.service.previousFatal=fatal;Throwable seen=null;
            try{f.click("返回上一输入法");}catch(Error failure){seen=failure;}
            check(seen==fatal&&f.service.manager.calls==0,"fatal previous error propagates without fallback");f.stale();
        }
        // Fatal errors are not swallowed by the RuntimeException policy.
        ImeController c=new ImeController(new TaskCoordinator(Runnable::run),null,()->{});
        Error fatal=new AssertionError("fatal sentinel");Throwable seen=null;int[] launches={0};
        try{c.leaveForExternalUi(()->{throw fatal;},()->launches[0]++);}catch(Error e){seen=e;}
        check(seen==fatal&&launches[0]==0,"fatal hide errors propagate");
    }
    static void imeRestart() throws Exception {
        for(int mode=0;mode<4;mode++) try(ImeFixture f=new ImeFixture()) {
            f.service.previousResult=false;
            if(mode==1)f.service.manager.failure=new IllegalStateException("picker sentinel");
            if(mode==2)f.service.hideFailure=new IllegalStateException("hide sentinel");
            if(mode==3)f.service.previousResult=true;
            f.click("返回上一输入法");f.stale();
            check(f.service.shown&&!f.button("确认输入").isEnabled(),"no callback leaves visible but invalid UI");
            android.widget.Button restart=f.button("重新开始会话");
            check(restart!=null&&restart.isEnabled(),"visible failed switch must allow manual fresh restart");
            restart.performClick();ImeSession fresh=(ImeSession)field(f.service,"session");
            check(fresh!=null&&fresh!=f.original&&fresh.valid()&&fresh.preview().isEmpty(),"visible failed switch must allow manual fresh restart");
            check(f.captures==1&&f.writes==0,"manual fresh never auto records/commits");
            f.click("录音");check(f.captures==2,"manual record after callback-free recovery");
            f.click("确认输入");check(f.writes==1,"explicit confirm once");
            f.click("返回上一输入法");check(f.writes==1,"return after confirm never resends");
        }
        try(ImeFixture f=new ImeFixture()) {
            f.click("切换键盘");f.stale();check(f.service.previousCalls==0&&f.service.manager.calls==1,"direct picker shares leave");
            android.widget.Button oldRestart=(android.widget.Button)field(f.service,"record");
            f.service.shown=false;oldRestart.performClick();check(field(f.service,"session")==null,"hidden restart denied");
            f.service.shown=true;f.service.info=null;oldRestart.performClick();check(field(f.service,"session")==null,"missing field restart denied");
            f.service.info=new android.view.inputmethod.EditorInfo();f.service.info.inputType=0x81;
            oldRestart.performClick();check(field(f.service,"session")==null,"sensitive restart denied");
            f.service.info.inputType=1;f.service.permission=-1;renderIme(f.service);
            f.button("重新开始会话").performClick();
            check(!f.button("录音").isEnabled()&&f.captures==1,"permission remains required after restart");
            f.service.permission=0;renderIme(f.service);
            f.service.info.fieldId=9;f.click("录音");check(f.captures==1,"changed current field cannot record old ticket");
            int captures=f.captures,writes=f.writes;
            f.service.onDestroy();oldRestart.performClick();
            check(field(f.service,"session")==null&&f.captures==captures&&f.writes==writes,"destroyed old listener cannot revive session");
            android.view.ViewGroup destroyedRoot=(android.view.ViewGroup)f.service.onCreateInputView();
            check(!((android.widget.Button)field(f.service,"record")).isEnabled(),"destroyed service cannot restart");
        }
        for(String label:new String[]{"输入法设置"})try(ImeFixture f=new ImeFixture()) {f.click(label);f.stale();check(f.service.hides==1,"old external actions retain hide");}
        try(ImeFixture f=new ImeFixture()) {
            f.service.hideChangesShown=true;f.click("返回上一输入法");f.service.shown=true;
            f.service.onStartInputView(f.service.info,false);
            ImeSession fresh=(ImeSession)field(f.service,"session");check(fresh!=f.original&&fresh.preview().isEmpty(),"normal lifecycle fresh return");
        }
    }
    static void imeActiveReturn() throws Exception {
        for(String stage:new String[]{"capture","native","cleanup"}) {
            java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<Thread> worker=new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Throwable> failure=new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<RecordingControl> control=new java.util.concurrent.atomic.AtomicReference<>();
            TaskCoordinator owner=new TaskCoordinator(task->{Thread t=new Thread(()->{try{task.run();}catch(Throwable x){failure.set(x);}});worker.set(t);t.start();});
            ImeController controller=new ImeController(owner,new ImeController.Backend(){
                void block(){entered.countDown();try{if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("return worker deadline");}catch(InterruptedException x){throw new AssertionError(x);}}
                public void requireModelReady(){}
                public byte[] capture(RecordingControl c,ImeController.Progress p){throw new AssertionError("gated capture required");}
                public byte[] captureWithStart(RecordingControl c,ImeController.Progress p,RecordingControl.StartGate gate){control.set(c);gate.start(()->{});try{if(stage.equals("capture"))block();}finally{c.captureReleased();}return new byte[]{1};}
                public String transcribe(RequestContext c,byte[] w,String l){if(stage.equals("native"))block();return "late private preview";}
                public void cleanup(RequestContext c){if(stage.equals("cleanup"))block();}
            },()->{});
            AsrImeService service=new AsrImeService();set(service,"controller",controller);set(service,"alive",true);
            service.onStartInputView(service.info,false);ImeSession old=(ImeSession)field(service,"session");
            android.view.ViewGroup root=(android.view.ViewGroup)service.onCreateInputView();
            int[] writes={0};service.connection=(text,n)->{writes[0]++;return true;};
            List<Boolean> invalid=new ArrayList<>(),cancelled=new ArrayList<>();
            service.event=()->{invalid.add(!old.valid()&&old.preview().isEmpty());cancelled.add(control.get().cancelled());};
            try {
                check(controller.start(old,"Chinese")&&entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"actual return worker entered "+stage);
                check(findButton(root,"返回上一输入法").performClick(),"active actual return button");
                check(invalid.size()==1&&invalid.get(0),"active return invalidates before previous "+stage);
                check(cancelled.get(0)==stage.equals("capture"),"active return capture cancel/native commitment "+stage);
                check(service.hides==0&&service.previousCalls==1&&writes[0]==0,"active return no hide/auto commit");
                ImeSession fresh=controller.begin(1,0,"fresh");String status=fresh.status();
                check(owner.isBusy()&&controller.ownsTask()&&!controller.start(fresh,"Chinese")&&!owner.submit(()->{}),"actual return retains owner "+stage);
                release.countDown();worker.get().join(5000);
                check(!worker.get().isAlive()&&failure.get()==null&&!owner.isBusy()&&!controller.ownsTask(),"actual return real worker terminal "+stage);
                check(!old.valid()&&old.preview().isEmpty()&&fresh.preview().isEmpty()&&fresh.status().equals(status)&&writes[0]==0,"active return rejects late preview/commit "+stage);
            } finally {
                release.countDown();if(worker.get()!=null)worker.get().join(5000);
                check(worker.get()==null||!worker.get().isAlive(),"actual return finally joined "+stage);service.onDestroy();android.os.Handler.pending.clear();
            }
        }
    }
    static void renderIme(AsrImeService service) throws Exception {
        Method render=AsrImeService.class.getDeclaredMethod("render");render.setAccessible(true);render.invoke(service);
    }
    static String imeStatus(ImeFixture f) throws Exception {return ((android.widget.TextView)field(f.service,"status")).getText().toString();}
    /** First-use transaction through real Service/Controller/Backend/ModelAccess/proof/residency. */
    static final class FirstUse implements AutoCloseable {
        final Path root=Files.createTempDirectory("ime-first-use-");
        final GraphDirectory graphDirectory=new GraphDirectory(root);
        final ModelReadiness ready=new ModelReadiness();
        final int[] loads={0},unloads={0},reads={0},writes={0},hashUpdates={0},captures={0};
        final List<String> stages=new ArrayList<>();
        final AtomicReference<Throwable> workerFailure=new AtomicReference<>();
        final List<Runnable> jobs=new ArrayList<>();
        final TaskCoordinator owner=new TaskCoordinator(jobs::add);
        final ModelResidency resident;
        final ModelRepository repo;
        final ModelAccess access;
        final AsrImeService service=new AsrImeService();
        final ImeController controller;
        final android.view.ViewGroup view;
        final OperationContext context;
        Runnable onLoad=()->{},onRead=()->{},onWrite=()->{},onStage=()->{}, onInference=()->{};
        boolean failWrite;
        Thread worker;
        boolean retained;
        FirstUse()throws Exception {
            try {
            Files.createDirectories(root.resolve("models"));Files.write(root.resolve("models/config.json"),new byte[]{1,2,3});
            resident=new ModelResidency(new ModelResidency.Native(){
                public double prepare(String c,String t){loads[0]++;onLoad.run();return 0;}
                public void release(){unloads[0]++;}
            },()->true);
            AndroidModelVerificationIo disk=new AndroidModelVerificationIo(()->root.toFile());
            ModelVerification.Io io=new ModelVerification.Io(){
                public String identity(File f,boolean d)throws IOException{return disk.identity(f,d);}
                public boolean exists(File f)throws IOException{return disk.exists(f);}
                public byte[] read(String n,int limit)throws IOException{reads[0]++;onRead.run();return disk.read(n,limit);}
                public void write(String n,byte[] b)throws IOException{writes[0]++;onWrite.run();if(failWrite&&n.equals("receipt"))throw new IOException("controlled proof disk failure");disk.write(n,b);}
            };
            ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("config.json",3,"039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81")));
            ModelVerification proof=new ModelVerification(manifest,ready,io,resident);
            repo=new ModelRepository(manifest,root.resolve("models").toFile(),()->Long.MAX_VALUE,proof);
            access=new ModelAccess(repo,ready,resident);
            context=new OperationContext(){public File filesDir(){return root.toFile();}public File cacheDir(){return root.toFile();}
                public InputStream openAsset(String n){throw new AssertionError("no asset IO");}
                public android.content.ContentResolver contentResolver(){throw new AssertionError("no provider IO");}};
            ImeBackend real=new ImeBackend(context,repo,null,access);
            controller=new ImeController(owner,new ImeController.Backend(){
                public void requireModelReady()throws IOException{real.requireModelReady();}
                public void qualify(RecordingControl c,ImeController.Preparation p)throws Exception {
                    real.qualify(c,s->{stages.add(s);if(s.contains("SHA-256："))hashUpdates[0]++;p.update(s);onStage.run();});
                }
                public void prepare(RecordingControl c,ImeController.Preparation p)throws Exception {
                    real.prepare(c,s->{stages.add(s);p.update(s);onStage.run();});
                }
                public byte[] capture(RecordingControl c,ImeController.Progress p)throws IOException{captures[0]++;return real.capture(c,p);}
                public byte[] captureWithStart(RecordingControl c,ImeController.Progress p,RecordingControl.StartGate gate)throws IOException{captures[0]++;return real.captureWithStart(c,p,gate);}
                public String transcribe(RequestContext c,byte[] w,String l)throws Exception{
                    Object token=access.enterRequest();try{onInference.run();return "manual preview";}finally{access.finishRequest(token,true);}
                }
                public void cleanup(RequestContext c)throws IOException{real.cleanup(c);}
            },()->{});
            AppGraph graph=graphDirectory.install(new android.content.Context(root.toFile()));
            set(graph,"modelAccess",access);set(graph,"readiness",ready);set(service,"graph",graph);set(service,"controller",controller);set(service,"alive",true);
            service.onStartInputView(service.info,false);view=(android.view.ViewGroup)service.onCreateInputView();
            } catch (Exception | Error primary) {
                closeAfterSetupFailure(service,graphDirectory,primary);throw primary;
            }
        }
        android.widget.Button button(String label){return findButton(view,label);}
        void click()throws Exception{android.widget.Button primary=button("录音");check(primary!=null&&primary.performClick(),"record click enabled");
            // Same key can already be WAIT/STOP after the first click; retain its identity.
            if(String.valueOf(primary.getContentDescription()).equals("确认丢弃预览并录音"))primary.performClick();}
        void run()throws Exception{check(jobs.size()==1,"exactly one owned transaction");threaded();pumpJoin();check(!owner.isBusy(),"owner released after real work");}
        void pumpJoin()throws Exception { pumpJoin(System.nanoTime()+TimeUnit.SECONDS.toNanos(5)); }
        void pumpJoin(long until)throws Exception {
            while(worker!=null&&worker.isAlive()){
                long remaining=until-System.nanoTime();if(remaining<=0)break;
                android.os.Handler.drain();
                remaining=until-System.nanoTime();
                if(remaining>0)TimeUnit.NANOSECONDS.timedJoin(worker,Math.min(remaining,TimeUnit.MILLISECONDS.toNanos(5)));
            }
            requireWorkerTerminal();
        }
        void threaded()throws Exception{
            Runnable task=jobs.remove(0);worker=new Thread(()->{try{task.run();}catch(Throwable t){workerFailure.set(t);}},"first-use-test");worker.start();
        }
        private void requireWorkerTerminal() {
            retained=worker!=null&&worker.isAlive();
            check(!retained,"actual preparation worker joined");
            check(!owner.isBusy(),"preparation owner drained with worker");
            if(workerFailure.get()!=null)throw new AssertionError("worker throwable",workerFailure.get());
        }
        void join()throws Exception{if(worker!=null)worker.join(5000);requireWorkerTerminal();}
        public void close()throws Exception{
            try(AutoCloseable closeGraph=()->{
                if(worker!=null)worker.join(5000);
                check((worker==null||!worker.isAlive())&&!owner.isBusy()&&jobs.isEmpty(),"unconfirmed fixture work; retain "+root);
                android.os.Handler.pending.clear();graphDirectory.close();
            }) {
                try(AutoCloseable drain=()->{while(!jobs.isEmpty())jobs.remove(0).run();join();}) { service.onDestroy(); }
            }
        }
    }
    static void closeAfterSetupFailure(AsrImeService service,GraphDirectory fixture,Throwable primary) {
        try(GraphDirectory owned=fixture){service.onDestroy();android.os.Handler.pending.clear();}
        catch(Exception | Error cleanup){if(cleanup!=primary)primary.addSuppressed(cleanup);}
    }
    static void imeModelReady()throws Exception{
        try(FirstUse f=new FirstUse()) {
            check(f.button("录音").isEnabled(),"first-use record must be enabled without proof or resident");
            check(f.reads[0]==0&&f.loads[0]==0&&f.hashUpdates[0]==0,"render performs no proof/hash/native IO");
            android.widget.Button primary=f.button("录音");f.click();
            check(primary==field(f.service,"record")&&f.controller.phase()==ImeController.Phase.PREPARING&&
                f.controller.presentation().getPrimary()==ImeController.PrimaryAction.WAIT&&!primary.isEnabled(),"preparing is not capturing");
            check(f.owner.isBusy()&&!f.controller.start((ImeSession)field(f.service,"session"),"Chinese"),"double click shares single owner");
            check(!f.owner.submit(()->{throw new AssertionError("foreign app overlap");}),"App and IME mutually exclusive during prepare");
            f.run();check(f.ready.isReady()&&f.hashUpdates[0]>0&&f.writes[0]>=3&&f.loads[0]==1&&f.captures[0]==1,"automatic SHA durable proof then capture with native prepare");
            check(((ImeSession)field(f.service,"session")).preview().equals("manual preview"),"preview remains manual");
            int reads=f.reads[0],writes=f.writes[0],hash=f.hashUpdates[0];
            renderIme(f.service);f.click();f.run();
            check(f.loads[0]==1&&f.unloads[0]==0&&f.reads[0]==reads&&f.writes[0]==writes&&f.hashUpdates[0]==hash,"valid current proof reuses resident without restore or SHA");
            f.access.requestRelease();f.access.release();renderIme(f.service);f.click();f.run();
            check(f.loads[0]==2&&f.unloads[0]==1&&f.hashUpdates[0]==hash,"released model re-prepares without SHA");
            // New authority objects restore the on-disk proof; real separate JVM is below.
            ModelReadiness next=new ModelReadiness();ModelVerification proof=new ModelVerification(f.repo.manifest(),next,new AndroidModelVerificationIo(()->f.root.toFile()),f.resident);
            ModelRepository nextRepo=new ModelRepository(f.repo.manifest(),f.repo.modelDir(),()->Long.MAX_VALUE,proof);
            check(new ModelAccess(nextRepo,next,f.resident).restoreFast()&&next.isReady(),"durable proof restores new authority");
            Process child=new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-cp",System.getProperty("java.class.path"),
                "NextAppContractTest","first-use-proof-child",f.root.toString()).inheritIO().start();
            try{check(child.waitFor(10,java.util.concurrent.TimeUnit.SECONDS)&&child.exitValue()==0,"separate JVM prepare restores without SHA");}
            finally{if(child.isAlive()){child.destroyForcibly();check(child.waitFor(5,java.util.concurrent.TimeUnit.SECONDS),"proof child actual exit");}}
        }
        for(String damage:Arrays.asList("missing","hash"))try(FirstUse f=new FirstUse()) {
            if(damage.equals("missing"))Files.delete(f.root.resolve("models/config.json"));else Files.write(f.root.resolve("models/config.json"),new byte[]{3,2,1});
            f.click();f.run();check(f.captures[0]==0&&f.loads[0]==0&&!f.ready.isReady(),"bad or missing model capture zero");
            check(((ImeSession)field(f.service,"session")).status().contains("返回首页→模型"),"missing model repair guidance");
        }
        for(String stage:Arrays.asList("恢复","SHA-256："))try(FirstUse f=new FirstUse()) {
            f.onStage=()->{if(!f.stages.isEmpty()&&f.stages.get(f.stages.size()-1).contains(stage))f.controller.invalidate();};
            f.click();f.run();check(f.captures[0]==0&&f.loads[0]==0,"cancel at prepare stage never captures or loads");
            check(!f.ready.isReady(),"incomplete proof cannot survive qualification cancellation");
        }
        // Cancellation can lose durable-proof publication but can never authorize the microphone.
        try(FirstUse f=new FirstUse()) {
            f.onWrite=()->{if(f.writes[0]==3)f.controller.invalidate();};f.click();f.run();
            check(f.captures[0]==0&&f.loads[0]==0&&f.ready.isReady(),"commit winner may retain valid proof but cancelled intent never captures");
        }
        try(FirstUse f=new FirstUse()) {
            f.failWrite=true;f.click();f.run();
            check(f.captures[0]==0&&f.loads[0]==0&&!f.ready.isReady(),"proof IO failure never captures");
            f.failWrite=false;
            boolean restored=false;try{restored=new ModelAccess(f.repo,f.ready,f.resident).restoreFast();}catch(IOException expected){}
            check(!restored,"failed proof publication leaves dirty journal");
            renderIme(f.service);f.click();f.run();check(f.captures[0]==1&&f.ready.isReady(),"proof IO failure retry safely prepares");
        }
        try(FirstUse f=new FirstUse()) {
            f.onLoad=f.controller::stop;f.click();f.run();
            check(f.captures[0]==1&&((ImeSession)field(f.service,"session")).preview().equals("manual preview"),"stop during native prepare finishes prior actual capture");
        }
        imePrepareRestoreCancel();imePrepareNativeCancel();imePrepareIntent();imeReadyActive();
        ImeSessionTest.main(new String[0]);
    }
    static void imePrepareRestoreCancel()throws Exception{
        try(FirstUse f=new FirstUse()){
            java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);
            f.onRead=()->{entered.countDown();try{if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("restore IO deadline");}catch(InterruptedException e){throw new AssertionError(e);}};
            f.click();f.threaded();
            try{
                check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"restore actual IO entered");f.service.onWindowHidden();
                check(f.owner.isBusy()&&f.captures[0]==0&&!f.owner.submit(()->{}),"restore cancellation retains owner during IO");
            }finally{release.countDown();f.join();}
            check(f.captures[0]==0&&f.loads[0]==0&&!f.owner.isBusy(),"restore IO actual return before cancelled owner release");
        }
    }
    static void imePrepareNativeCancel()throws Exception{
        for(String cancel:Arrays.asList("cancel","hidden","field"))try(FirstUse f=new FirstUse()){
            java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);
            f.onLoad=()->{entered.countDown();try{if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("load deadline");}catch(InterruptedException e){throw new AssertionError(e);}};
            f.click();f.threaded();
            try{
                long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while(entered.getCount()!=0&&System.nanoTime()<until){android.os.Handler.drain();entered.await(5,java.util.concurrent.TimeUnit.MILLISECONDS);}
                check(entered.getCount()==0,"native prepare entered");renderIme(f.service);
                check(f.controller.phase()==ImeController.Phase.CAPTURING&&f.captures[0]==1,"native load overlaps completed or active capture");
                f.controller.stop();
                if(cancel.equals("hidden"))f.service.onWindowHidden();else if(cancel.equals("field")){f.service.info.fieldId++;f.service.onStartInput(f.service.info,false);}else f.controller.invalidate();
                check(f.owner.isBusy()&&f.controller.ownsTask()&&f.captures[0]==1&&!f.owner.submit(()->{}),"cancel retains owner until actual native return");
            }finally{release.countDown();f.pumpJoin();}
            check(f.captures[0]==1&&!f.owner.isBusy()&&!f.controller.ownsTask(),"cancelled preparation drains already-started capture without late preview");
        }
    }
    static void imePrepareIntent()throws Exception{
        for(String change:Arrays.asList("permission","shown","field","sensitive"))try(FirstUse f=new FirstUse()){
            int[] inferences={0};f.onInference=()->inferences[0]++;
            f.onLoad=()->{if(change.equals("permission"))f.service.permission=1;else if(change.equals("shown"))f.service.shown=false;else if(change.equals("field"))f.service.info.fieldId++;else f.service.info.inputType=129;};
            f.click();f.run();
            check(f.captures[0]==1&&inferences[0]==0&&((ImeSession)field(f.service,"session")).preview().isEmpty(),
                change.equals("permission")?"permission change during prepare must prevent publication":"editor visibility or field change prevents publication");
        }
        // Exercise the worker->main Handler handshake (not an Android framework test).
        try(FirstUse f=new FirstUse()){
            int beforeStarts=org.llmasr.minimal.audio.ForegroundRecorder.starts;
            f.click();android.os.Handler.posted.drainPermits();
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);f.threaded();
            try(AutoCloseable drain=()->f.pumpJoin(until)){
                check(android.os.Handler.posted.tryAcquire(until-System.nanoTime(),TimeUnit.NANOSECONDS),"final intent posted to main");
                check(f.captures[0]==0&&f.owner.isBusy(),"worker waits for actual main intent gate");
                f.service.permission=1;
            }
            check(org.llmasr.minimal.audio.ForegroundRecorder.starts==beforeStarts,"main thread permission gate refuses late microphone");
        }
        // Keep permission valid through the pre-commit check, then revoke on
        // host main after actual inference admission, before its result post.
        // This exercises the independent same-turn publication gate.
        try(FirstUse f=new FirstUse()){
            CountDownLatch inference=new CountDownLatch(1), release=new CountDownLatch(1);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            f.onInference=()->{
                inference.countDown();
                try { if(!release.await(until-System.nanoTime(),TimeUnit.NANOSECONDS))throw new AssertionError("publication witness release timeout"); }
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
            };
            ImeSession session=(ImeSession)field(f.service,"session");
            f.click();f.threaded();
            try(AutoCloseable drain=()->{release.countDown();f.pumpJoin(until);}){
                while(inference.getCount()!=0&&System.nanoTime()<until){
                    android.os.Handler.drain();
                    long remaining=until-System.nanoTime();if(remaining>0)inference.await(Math.min(remaining,TimeUnit.MILLISECONDS.toNanos(5)),TimeUnit.NANOSECONDS);
                }
                check(inference.getCount()==0&&f.owner.isBusy()&&f.controller.phase()==ImeController.Phase.TRANSCRIBING,"actual inference committed before publication revocation");
                check(field(f.service,"session")==session&&session.valid()&&session.preview().isEmpty(),"same valid editor awaits unpublished result");
                f.service.permission=1;
            }
            check(f.captures[0]==1&&field(f.service,"session")==session&&session.valid()&&session.preview().isEmpty()&&session.recordingObservation()==null,
                "permission change during prepare must prevent publication");
        }
    }
    static void imeReadyActive() throws Exception {
        try(FirstUse f=new FirstUse()){
            // External assertion after the callback: production listeners may swallow failures.
            String[] shown={null},expected={null};
            f.onLoad=()->{try{renderIme(f.service);shown[0]=imeStatusText(f.service);expected[0]=((ImeSession)field(f.service,"session")).status();}catch(Exception e){throw new AssertionError(e);}};
            f.click();f.run();
            check(shown[0]!=null&&expected[0]!=null&&!expected[0].isEmpty()&&shown[0].endsWith("\n"+expected[0]),"owned IME task must retain session progress while resident active");
        }
    }
    static String imeStatusText(AsrImeService service)throws Exception{return ((android.widget.TextView)field(service,"status")).getText().toString();}
    static void imeReturn(String mode) throws Exception {
        if(mode.equals("ime-return")||mode.equals("ime-visibility"))imeVisibility();
        if(mode.equals("ime-return"))imeActiveReturn();
        if(mode.equals("ime-return")||mode.equals("ime-fallback"))imeFallback();
        if(mode.equals("ime-return")||mode.equals("ime-invalidation"))imeInvalidation();
        if(mode.equals("ime-return")||mode.equals("ime-hide"))imeHideFailure();
        if(mode.equals("ime-return")||mode.equals("ime-restart"))imeRestart();
        if(mode.equals("ime-return"))ImeSessionTest.main(new String[0]);
    }
    static void controller(boolean notification) throws Exception {
        if (notification) ModelNotificationTest.main(new String[0]);
        else ModelManagementControllerTest.main(new String[]{"logging-rejection-import"});
    }
    static void delete(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (java.util.stream.Stream<Path> files = Files.walk(root)) {
            for (Path path : (Iterable<Path>)files.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
        }
    }
    static final class FaultStream extends InputStream {
        final IOException primary, closing; final InputStream data; int closes;
        FaultStream(IOException p, IOException c, byte[] bytes) { primary=p;closing=c;data=new ByteArrayInputStream(bytes); }
        public int read() throws IOException { if(primary!=null)throw primary;return data.read(); }
        public int read(byte[] b,int o,int n)throws IOException {if(primary!=null)throw primary;return data.read(b,o,n);}
        public void close()throws IOException {closes++;if(closing!=null)throw closing;}
    }
    static void failureContract(Throwable actual, IOException primary, IOException closing, String label) {
        if(primary!=null && primary==closing) check(actual instanceof IllegalArgumentException && actual.getCause()==primary, label+" Java self suppression cause");
        else if(primary!=null) {check(actual==primary,label+" primary identity");check(primary.getSuppressed().length==(closing==null?0:1),label+" suppression count");if(closing!=null)check(primary.getSuppressed()[0]==closing,label+" distinct suppressed identity");}
        else check(actual==closing,label+" close-only identity");
    }
    static byte[] waveBytes()throws IOException {PcmWave pcm=new PcmWave();pcm.append(new short[PcmWave.MIN_SAMPLES],PcmWave.MIN_SAMPLES);return pcm.finish();}
    static void controllerSuppression()throws Exception {
        for(boolean runtime:new boolean[]{false,true}) for(boolean self:new boolean[]{true,false}) {
            Path dir=Files.createTempDirectory("compat-control-");List<Runnable> jobs=new ArrayList<>();TaskCoordinator owner=new TaskCoordinator(jobs::add);
            Throwable primary=runtime?new IllegalStateException("work-sentinel"):new IOException("work-sentinel");
            Throwable secondary=self?primary:(runtime?new IllegalStateException("inspect-sentinel"):new IOException("inspect-sentinel"));
            ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("a",0,String.join("",Collections.nCopies(64,"0")))));
            ModelRepository repo=new ModelRepository(manifest,dir.toFile(),()->Long.MAX_VALUE){
                public void verifyAll(Progress p,CancelGate g)throws IOException {if(primary instanceof IOException)throw(IOException)primary;throw(RuntimeException)primary;}
                public InspectReport inspect(CancelGate g)throws IOException {if(secondary instanceof IOException)throw(IOException)secondary;throw(RuntimeException)secondary;}
            };
            org.llmasr.minimal.modelmanagement.ModelOperationControl control=new org.llmasr.minimal.modelmanagement.ModelOperationControl();
            org.llmasr.minimal.modelmanagement.ModelManagementState state=new org.llmasr.minimal.modelmanagement.ModelManagementState();
            ModelReadiness ready=new ModelReadiness();int[] notifications={0};ModelReadiness.Listener listener=()->notifications[0]++;ready.addListener(listener);
            org.llmasr.minimal.modelmanagement.ModelManagementController c=new org.llmasr.minimal.modelmanagement.ModelManagementController(owner,repo,ready,control,state);
            AtomicReference<Throwable> seen=new AtomicReference<>();set(field(c,"runner"),"lifecycle",new RequestRunner.Lifecycle(){public void failed(RequestContext ctx,Throwable t){seen.set(t);}});
            try {
                check(c.startVerify()&&owner.isBusy()&&jobs.size()==1,"controller queued owned work");jobs.remove(0).run();
                if(self) check(seen.get() instanceof IllegalArgumentException && seen.get().getCause()==primary,"Controller Java self suppression cause");
                else check(seen.get()==null && primary.getSuppressed().length==1 && primary.getSuppressed()[0]==secondary,"Controller distinct suppression identity");
                check(notifications[0]==(self?1:2),"Controller self skips normal terminal readiness notification");
                check(!owner.isBusy()&&!control.isBusy()&&!state.current().pageOwnerHeld&&jobs.isEmpty(),"Controller finally releases actual owners");
            } finally {ready.removeListener(listener);check(!owner.isBusy()&&jobs.isEmpty(),"controller actual worker exit before deletion");delete(dir);}
        }
    }
    static void graphSuppression()throws Exception {
        for(int mode=0;mode<3;mode++) {
            IOException primary=mode==2?null:new IOException("read-sentinel"),closing=mode==0?primary:new IOException("close-sentinel");
            FaultStream input=new FaultStream(primary,closing,new byte[0]);Path dir=Files.createTempDirectory("compat-parser-");
            android.content.res.AssetManager.stream=input;Throwable seen=null;
            try(GraphDirectory fixture=new GraphDirectory(dir)) {
                try{fixture.install(new android.content.Context(dir.toFile()));}catch(Throwable t){seen=t;}
                failureContract(seen,primary,closing,"Graph");check(input.closes==1,"Graph stream close once");
                Throwable absent=null;try{AppGraph.get();}catch(Throwable t){absent=t;}check(absent instanceof IllegalStateException,"failed parser never publishes Graph");
                fixture.confirmParserFailure();
            } finally {android.content.res.AssetManager.stream=null;}
        }
    }
    static void trialSampleAbsent()throws Exception {
        Path dir=Files.createTempDirectory("trial-no-sample-");
        List<Runnable> jobs=new ArrayList<>(); TaskCoordinator owner=new TaskCoordinator(jobs::add);
        int[] calls={0};
        OperationContext ctx=new OperationContext(){
            public File filesDir(){return dir.toFile();}
            public File cacheDir(){return dir.toFile();}
            public InputStream openAsset(String n)throws IOException{
                check(n.equals("sample.wav"),"only original internal example path");
                calls[0]++; throw new java.io.FileNotFoundException("fixture-path-private");
            }
            public android.content.ContentResolver contentResolver(){throw new AssertionError("must not fall back to file selection");}
        };
        AppState state=new AppState(); AppReportWriter reports=new AppReportWriter(ctx);
        AsrOperation op=new AsrOperation(ctx,owner,null,state,null,null,reports,preparedAccess(dir));
        try {
            check(op.startSample("auto")&&owner.isBusy()&&calls[0]==0,"absent sample is worker-only");
            jobs.remove(0).run();
            check(calls[0]==1&&!owner.isBusy()&&jobs.isEmpty(),"sample failure drains existing owner");
            check(reports.failures==1&&reports.cause instanceof IOException&&!reports.cause.getMessage().contains("fixture-path-private")
                &&state.lastStatus().contains("未包含示例音频")&&state.lastText().isEmpty(),"missing sample is a safe explicit failure, not ASR");
        } finally {check(!owner.isBusy()&&jobs.isEmpty(),"worker terminal before cleanup");delete(dir);}
    }
    static void operationSuppression(boolean wave)throws Exception {
        for(int mode=0;mode<4;mode++) {
            IOException primary=mode<2?new IOException("read-sentinel"):null,closing=mode==0?primary:mode==3?null:new IOException("close-sentinel");
            FaultStream input=new FaultStream(primary,closing,waveBytes());Path dir=Files.createTempDirectory("compat-stream-");List<Runnable> jobs=new ArrayList<>();TaskCoordinator owner=new TaskCoordinator(jobs::add);
            OperationContext ctx=new OperationContext(){public File filesDir(){return dir.toFile();}public File cacheDir(){return dir.toFile();}public InputStream openAsset(String n){return input;}public android.content.ContentResolver contentResolver(){return new android.content.ContentResolver();}};
            ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("a",0,String.join("",Collections.nCopies(64,"0")))));ModelRepository repo=ModelRepository.forWorker(manifest,dir.resolve("model").toFile(),()->Long.MAX_VALUE);
            AppReportWriter reports=new AppReportWriter(ctx);InferenceAdapter infer=new InferenceAdapter(null,()->{},()->{},(c,w,l,t,listener)->"1 2 3\n<asr_text>compat".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            AsrOperation op=new AsrOperation(ctx,owner,repo,new AppState(),new TextExportController<android.net.Uri>(u->new ByteArrayOutputStream(),Runnable::run),infer,reports,preparedAccess(dir));
            android.content.ContentResolver.stream=input;
            try {check(wave?op.startWave(new android.net.Uri(),null):op.startSample(null),"stream request admitted");check(input.closes==0&&owner.isBusy(),"stream IO deferred to worker");jobs.remove(0).run();
                failureContract(reports.cause,primary,closing,wave?"Wave":"Sample");check(input.closes==1,"Operation stream close once");
                check(!owner.isBusy()&&jobs.isEmpty(),"Operation finalizer releases owner");check(reports.lastContext!=null&&reports.lastContext.inputWav!=null&&!reports.lastContext.inputWav.exists(),"Operation actual WAV cleanup");
                check(reports.failures==(mode==3?0:1),"Operation report failure count");
            } finally {android.content.ContentResolver.stream=null;check(!owner.isBusy()&&jobs.isEmpty(),"operation exit before deletion");delete(dir);}
        }
    }
    static void receiverReset(){android.content.ContentResolver.fail=true;android.content.ContentResolver.calls=0;android.content.ContentResolver.seen=new android.net.Uri();android.content.ContentResolver.order="";}
    static void graphNullable(boolean text)throws Exception {
        Path dir=Files.createTempDirectory("compat-backend-");
        try(GraphDirectory fixture=new GraphDirectory(dir)) {
            AppGraph actual=fixture.install(new android.content.Context(dir.toFile()));
            Object backend=field(text?actual.textExport():actual.logExports(),"backend");receiverReset();Throwable seen=null;
            try{if(text)((TextExportController.Backend<android.net.Uri>)backend).open(null);else((org.llmasr.minimal.diagnostics.LogExportController.Backend<android.net.Uri>)backend).open(null);}catch(Throwable t){seen=t;}
            check(android.content.ContentResolver.calls==1&&android.content.ContentResolver.seen==null,text?"Graph text null must reach receiver":"Graph log null must reach receiver");
            check(seen==android.content.ContentResolver.SENTINEL&&android.content.ContentResolver.order.equals("receiver;open;"),"Graph platform sentinel/receiver order");
            android.net.Uri target=new android.net.Uri();receiverReset();seen=null;
            try{if(text)((TextExportController.Backend<android.net.Uri>)backend).open(target);else((org.llmasr.minimal.diagnostics.LogExportController.Backend<android.net.Uri>)backend).open(target);}catch(Throwable t){seen=t;}
            check(android.content.ContentResolver.calls==1&&android.content.ContentResolver.seen==target&&seen==android.content.ContentResolver.SENTINEL&&android.content.ContentResolver.order.equals("receiver;open;"),"Graph nonnull identity/order");
        } finally {android.content.ContentResolver.fail=false;}
    }
    static void waveNullable()throws Exception {
        Path dir=Files.createTempDirectory("compat-null-wave-");List<Runnable> jobs=new ArrayList<>();TaskCoordinator owner=new TaskCoordinator(jobs::add);
        OperationContext ctx=new OperationContext(){public File filesDir(){return dir.toFile();}public File cacheDir(){return dir.toFile();}public InputStream openAsset(String n){return null;}public android.content.ContentResolver contentResolver(){android.content.ContentResolver.order+="receiver;";return new android.content.ContentResolver();}};
        AppReportWriter reports=new AppReportWriter(ctx);AsrOperation op=new AsrOperation(ctx,owner,null,new AppState(),new TextExportController<android.net.Uri>(u->null,Runnable::run),null,reports,preparedAccess(dir));
        try {receiverReset();check(op.startWave(null,null)&&owner.isBusy()&&android.content.ContentResolver.calls==0,"nullable wave no IO before queued worker");jobs.remove(0).run();
            check(android.content.ContentResolver.calls==1&&android.content.ContentResolver.seen==null,"Wave null must reach receiver");check(reports.cause==android.content.ContentResolver.SENTINEL&&android.content.ContentResolver.order.equals("receiver;open;"),"Wave platform sentinel/receiver order");check(!owner.isBusy()&&jobs.isEmpty(),"nullable wave actual owner finalized");
        } finally {android.content.ContentResolver.fail=false;check(!owner.isBusy()&&jobs.isEmpty(),"nullable worker exit before deletion");delete(dir);}
    }
    static void windowNullable()throws Exception {
        Method unregister=Class.forName("org.llmasr.minimal.platform.ActivityWindow$Api33").getDeclaredMethod("unregister",android.app.Activity.class,Object.class);unregister.setAccessible(true);
        int[] receivers={0};android.app.Activity activity=new android.app.Activity(){public android.window.OnBackInvokedDispatcher getOnBackInvokedDispatcher(){receivers[0]++;return new android.window.OnBackInvokedDispatcher();}};
        android.window.OnBackInvokedDispatcher.calls=0;Throwable seen=null;
        try{unregister.invoke(null,activity,null);}catch(InvocationTargetException t){seen=t.getCause();}
        check(android.window.OnBackInvokedDispatcher.calls==1&&android.window.OnBackInvokedDispatcher.seen==null,"Window null must reach receiver");check(seen==android.window.OnBackInvokedDispatcher.SENTINEL&&receivers[0]==1,"Window sentinel/receiver before callback");
        android.window.OnBackInvokedDispatcher.calls=0;seen=null;try{unregister.invoke(null,activity,new Object());}catch(InvocationTargetException t){seen=t.getCause();}
        check(seen instanceof ClassCastException&&android.window.OnBackInvokedDispatcher.calls==0&&receivers[0]==2,"Window wrongtype casts after receiver before unregister");
        android.window.OnBackInvokedCallback callback=()->{};seen=null;
        try{unregister.invoke(null,activity,callback);}catch(InvocationTargetException t){seen=t.getCause();}
        check(android.window.OnBackInvokedDispatcher.calls==1&&android.window.OnBackInvokedDispatcher.seen==callback&&receivers[0]==3&&seen==android.window.OnBackInvokedDispatcher.SENTINEL,"Window nonnull identity/order");
    }
    static void compat(String mode)throws Exception {
        if(mode.equals("compat-all")||mode.equals("compat-controller"))controllerSuppression();
        if(mode.equals("compat-all")||mode.equals("compat-parser"))graphSuppression();
        if(mode.equals("compat-all")||mode.equals("compat-sample"))operationSuppression(false);
        if(mode.equals("compat-all")||mode.equals("compat-wave"))operationSuppression(true);
        if(mode.equals("compat-all")||mode.equals("compat-graph-log"))graphNullable(false);
        if(mode.equals("compat-all")||mode.equals("compat-graph-text"))graphNullable(true);
        if(mode.equals("compat-all")||mode.equals("compat-wave-null"))waveNullable();
        if(mode.equals("compat-all")||mode.equals("compat-window-null"))windowNullable();
    }
    static void startBoundary(String mode)throws Exception{
        try(FirstUse f=new FirstUse()){
            org.llmasr.minimal.audio.ForegroundRecorder.starts=0;
            org.llmasr.minimal.audio.ForegroundRecorder.beforeStart=()->{
                if(mode.equals("start-intent")){f.service.shown=false;f.service.permission=-1;}
                else f.access.requestRelease();
            };
            try{f.click();f.run();
                check(org.llmasr.minimal.audio.ForegroundRecorder.starts==0,
                    mode.equals("start-intent")?"R1 post-gate invalidation must reject actual microphone start":"R2 pending release must reject actual microphone start");
            }finally{org.llmasr.minimal.audio.ForegroundRecorder.beforeStart=()->{};}
        }
    }
    static void startProtocol()throws Exception{
        try(FirstUse f=new FirstUse()){
            // Obtain the actual Service gate; no copy of production dispatch/arbitration logic.
            Class<?> type=Class.forName("org.llmasr.minimal.AsrImeService$CaptureGate");
            java.lang.reflect.Constructor<?> ctor=type.getDeclaredConstructor(AsrImeService.class,ImeSession.class);ctor.setAccessible(true);
            ImeController.CaptureIntent intent=(ImeController.CaptureIntent)ctor.newInstance(f.service,field(f.service,"session"));
            for(String mode:Arrays.asList("queued-cancel","queued-timeout","throw","running-interrupt")){
                android.os.Handler.pending.clear();android.os.Handler.posted.drainPermits();
                java.util.concurrent.atomic.AtomicInteger starts=new java.util.concurrent.atomic.AtomicInteger();
                AtomicReference<Throwable> failure=new AtomicReference<>();boolean[] result={true},interrupted={false};
                java.util.concurrent.CountDownLatch hardware=new java.util.concurrent.CountDownLatch(1),finish=new java.util.concurrent.CountDownLatch(1);
                RuntimeException sentinel=new RuntimeException("hardware start sentinel");
                Thread worker=new Thread(()->{try{result[0]=intent.start(()->{starts.incrementAndGet();hardware.countDown();if(mode.equals("throw"))throw sentinel;if(mode.equals("running-interrupt"))try{if(!finish.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("hardware deadline");}catch(InterruptedException e){throw new AssertionError(e);}});}catch(Throwable t){failure.set(t);}finally{interrupted[0]=Thread.currentThread().isInterrupted();}});
                Thread dispatch=null;worker.start();
                try{
                    check(android.os.Handler.posted.tryAcquire(5,java.util.concurrent.TimeUnit.SECONDS),"actual start posted");
                    if(mode.equals("queued-cancel")){worker.interrupt();worker.join(1000);android.os.Handler.drain();}
                    else if(mode.equals("queued-timeout")){worker.join(6500);android.os.Handler.drain();}
                    else if(mode.equals("throw")){android.os.Handler.drain();worker.join(1000);}
                    else{
                        dispatch=new Thread(android.os.Handler::drain);dispatch.start();
                        check(hardware.await(5,java.util.concurrent.TimeUnit.SECONDS),"hardware callback actually running");worker.interrupt();
                        worker.join(50);check(worker.isAlive(),"running start interrupt must retain worker until actual return");finish.countDown();dispatch.join(1000);worker.join(1000);
                    }
                    check(!worker.isAlive(),"start protocol worker bounded actual return");
                    if(mode.startsWith("queued"))check(starts.get()==0&&!result[0]&&failure.get()==null,"abandoned queued start must never run late");
                    if(mode.equals("queued-cancel"))check(interrupted[0],"queued interrupt preserved");
                    if(mode.equals("throw"))check(failure.get()==sentinel&&starts.get()==1,"actual start Throwable identity reaches worker");
                    if(mode.equals("running-interrupt"))check(result[0]&&interrupted[0]&&starts.get()==1,"running start finishes once and restores interrupt");
                }finally{finish.countDown();worker.interrupt();worker.join(7000);if(dispatch!=null)dispatch.join(1000);check(!worker.isAlive()&&(dispatch==null||!dispatch.isAlive()),"protocol threads really joined");android.os.Handler.pending.clear();}
            }
            f.click();f.run();String generation=f.access.readyGeneration();
            java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1),done=new java.util.concurrent.CountDownLatch(1),releaseDone=new java.util.concurrent.CountDownLatch(1);
            AtomicReference<Throwable> failure=new AtomicReference<>();
            Thread starter=new Thread(()->{try{f.access.startCapture(generation,()->{entered.countDown();try{if(!done.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("resident hardware deadline");}catch(InterruptedException e){throw new AssertionError(e);}return true;});}catch(Throwable t){failure.set(t);}});
            Thread releaser=new Thread(()->{f.access.requestRelease();releaseDone.countDown();});starter.start();
            try{check(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"resident start entered");releaser.start();check(!releaseDone.await(50,java.util.concurrent.TimeUnit.MILLISECONDS),"release cannot overtake running actual start");}
            finally{done.countDown();starter.join(1000);releaser.join(1000);check(!starter.isAlive()&&!releaser.isAlive()&&failure.get()==null,"resident start/release actual threads joined");}
            check(f.access.residentSnapshot().getPendingRelease(),"start winner precedes release pending");
        }
    }
    static void firstUseProofChild(Path root)throws Exception{
        ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("config.json",3,"039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81")));
        ModelReadiness ready=new ModelReadiness();int[] loads={0},hash={0};
        ModelResidency resident=new ModelResidency(new ModelResidency.Native(){public double prepare(String c,String t){loads[0]++;return 0;}public void release(){}},()->true);
        ModelVerification proof=new ModelVerification(manifest,ready,new AndroidModelVerificationIo(()->root.toFile()),resident);
        ModelRepository repo=new ModelRepository(manifest,root.resolve("models").toFile(),()->Long.MAX_VALUE,proof);
        new ModelAccess(repo,ready,resident).prepareForCapture(new ModelAccess.PreparationControl(){
            public boolean cancelled(){return false;}
            public boolean reserve(ModelReadiness r,ModelReadiness.VerifyToken t){throw new AssertionError("no SHA reservation on restored proof");}
            public boolean succeed(ModelReadiness r,ModelReadiness.VerifyToken t){throw new AssertionError("no full proof commit on restore");}
        },"config","cache",s->{if(s.contains("SHA-256"))hash[0]++;return kotlin.Unit.INSTANCE;});
        check(ready.isReady()&&loads[0]==1&&hash[0]==0,"cross-process helper restores valid proof without SHA");
    }
    static void sharedObservation() throws Exception {
        Path dir=Files.createTempDirectory("shared-observation-");
        android.content.Context android=new android.content.Context(dir.toFile());
        android.content.SharedPreferences pref=android.getSharedPreferences("recording-observation",0);
        try(GraphDirectory fixture=new GraphDirectory(dir)) {
            AppGraph first=fixture.install(android);
            check(first.recordingObserver()==null && pref.writes==0,"missing setting defaults off without writing");
            CountDownLatch writing=new CountDownLatch(1), allowWrite=new CountDownLatch(1);
            pref.beforeCommit=()->{writing.countDown(); try { observationAwait(allowWrite); } catch(Exception e) { throw new AssertionError(e); }};
            try(AutoCloseable drain=()->{
                allowWrite.countDown();first.coordinator().awaitFree();pref.beforeCommit=()->{};
            }) {
                check(first.saveObservation(true),"ON queued"); observationAwait(writing);
                check(first.recordingObserver()==null && !first.observationStatus().contains("已保存"),"commit in flight is not effective");
                check(!first.startObservedRecording("Chinese"),"in-flight setting owns admission");
            }
            check(first.recordingObserver()!=null && first.observationStatus().contains("已保存"),"durable ON published");
            fixture.stopGraph(5000);
            android.content.Context restarted=new android.content.Context(dir.toFile());
            android.content.SharedPreferences nextPref=restarted.getSharedPreferences("recording-observation",0);
            nextPref.values.putAll(pref.durable); // new cache populated only from simulated successful disk writes
            nextPref.durable.putAll(pref.durable);
            AppGraph next=fixture.install(restarted);
            check(next!=first && next.recordingObserver()!=null,"new graph reloads durable ON from private store");
            observeApp(next, dir, true);
            observeIme(next, true);
            check(next.saveObservation(false),"OFF queued");next.coordinator().awaitFree();
            check(next.recordingObserver()==null && "off".equals(nextPref.durable.get("silero")),"shared OFF persisted");
            observeApp(next, dir, false);
            observeIme(next, false);
            nextPref.failCommit=true;check(next.saveObservation(true),"failed save was admitted");next.coordinator().awaitFree();
            check("on".equals(nextPref.values.get("silero")) && "off".equals(nextPref.durable.get("silero")) && next.recordingObserver()==null && next.observationStatus().contains("未确认"),"failed commit dirties cache but effective state fails closed");
            nextPref.failCommit=false;check(next.saveObservation(false),"explicit repair admitted"); next.coordinator().awaitFree();
            fixture.stopGraph(5000);
            for(boolean wrongType:new boolean[]{false,true}) {
                nextPref.wrongType=wrongType;nextPref.values.put("silero","invalid");int writes=nextPref.writes;
                AppGraph bad=fixture.install(restarted);
                check(bad.recordingObserver()==null && nextPref.writes==writes && bad.observationStatus().contains("读取失败"),"malformed preference stays off and is not silently rewritten");
                fixture.stopGraph(5000);
            }
        }
    }
    static void imeObservationUi() throws Exception {
        for(String mode:Arrays.asList("off","speech","quiet","indeterminate","permission","hide","field"))try(FirstUse f=new FirstUse()) {
            AppGraph graph=AppGraph.get();boolean on=!mode.equals("off");
            check(graph.saveObservation(on),"IME UI shared selection admitted");graph.coordinator().awaitFree();
            AtomicReference<RecordingControl> observed=new AtomicReference<>();
            set(graph,"recordingObserver",(WaveInput.Observer)(pcm,c)->{
                if(!c.released()||!c.manuallyStopped()||c.committed()||!f.owner.isBusy())throw new AssertionError("service observer gates");
                observed.set(c);
                return mode.equals("quiet")?WaveInput.Observation.NO_SPEECH:mode.equals("indeterminate")?WaveInput.Observation.INDETERMINATE:WaveInput.Observation.SPEECH;
            });
            CountDownLatch inferring=new CountDownLatch(1),finished=new CountDownLatch(1);
            boolean late=Arrays.asList("permission","hide","field").contains(mode);
            if(late)f.onInference=()->{inferring.countDown();try{observationAwait(finished);}catch(InterruptedException e){throw new AssertionError(e);}};
            ImeSession session=(ImeSession)field(f.service,"session");
            ImeHistoryStore history=new ImeHistoryStore(()->f.root.resolve("dw8-history").toFile());
            Field io=ImeHistoryStore.class.getDeclaredField("io");io.setAccessible(true);
            ExecutorService historyOwner=(ExecutorService)io.get(history);
            f.graphDirectory.track(historyOwner);
            set(f.controller,"history",history);
            f.click();
            if(!late)f.run();
            else {
                f.threaded();
                try(AutoCloseable finish=()->{finished.countDown();f.pumpJoin();}) {
                    long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
                    while(inferring.getCount()!=0&&System.nanoTime()<deadline){android.os.Handler.drain();inferring.await(5,java.util.concurrent.TimeUnit.MILLISECONDS);}
                    check(inferring.getCount()==0&&observed.get().committed(),"platform changes after inference admission");
                    if(mode.equals("permission"))f.service.permission=-1;
                    else if(mode.equals("hide"))f.service.shown=false;
                    else f.service.info.fieldId++;
                }
            }
            AtomicReference<ImeHistoryStore.Snapshot> saved=new AtomicReference<>();CountDownLatch snap=new CountDownLatch(1);
            check(history.snapshot(result->{saved.set(result);snap.countDown();}),"history snapshot queued");observationAwait(snap);
            check(saved.get().available&&saved.get().records.size()==(late?0:1),"platform gate before history append");
            if(!late)check(saved.get().records.get(0).originalText.equals("manual preview"),"history receives preview alone");
            renderIme(f.service);
            android.widget.TextView diagnostic=(android.widget.TextView)field(f.service,"vadResult");
            android.widget.TextView preview=(android.widget.TextView)field(f.service,"preview");
            if(!late) {
                String expected=mode.equals("speech")?"检测到语音":mode.equals("quiet")?"未检测到语音":"无法判断";
                check(preview.getText().toString().equals("manual preview")&&(on?diagnostic.getVisibility()==android.view.View.VISIBLE&&diagnostic.getText().toString().contains(" · "+expected+"（"):diagnostic.getVisibility()==android.view.View.GONE),"real IME displays diagnostic separately: "+mode);
                List<String> inserted=new ArrayList<>();f.service.connection=(s,n)->{inserted.add(s.toString());return true;};
                check(f.button("确认输入").performClick()&&inserted.equals(Collections.singletonList("manual preview")),"manual IME confirmation inserts preview only");
                check(diagnostic.getVisibility()==android.view.View.GONE&&session.recordingObservation()==null,"confirmation clears diagnostic");
            } else check(diagnostic.getVisibility()==android.view.View.GONE&&session.recordingObservation()==null&&session.preview().isEmpty(),"platform drop suppresses late diagnostic and preview: "+mode);
        }
    }
    static void observationAwait(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(4, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("observation latch deadline");
    }
    static void observationTeardown() throws Exception {
        for(String lane:Arrays.asList("none","shared","log")) {
            GraphDirectory fixture=new GraphDirectory(Files.createTempDirectory("observation-teardown-"));
            CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1);
            AtomicReference<Throwable> workerFailure=new AtomicReference<>();
            Runnable worker=()->{
                entered.countDown();
                try {
                    if(!release.await(4,TimeUnit.SECONDS))throw new AssertionError("fixture release deadline");
                    Files.write(fixture.root.resolve("worker-finished"),new byte[]{1});
                } catch(Exception | Error t){workerFailure.set(t);}
            };
            AssertionError sentinel=new AssertionError("controlled observation body failure");
            Throwable seen=null;
            try(GraphDirectory cleanup=fixture; AutoCloseable releaseWorker=()->release.countDown()) {
                File files=fixture.root.toFile();
                if(lane.equals("log")) {
                    // Park the production startup drain at its actual persistence boundary.
                    // Do not submit extra work to its bounded queue: startup can still own it.
                    files=new File(files.getPath()) {
                        private final java.util.concurrent.atomic.AtomicBoolean held=new java.util.concurrent.atomic.AtomicBoolean();
                        @Override public File getCanonicalFile() throws IOException {
                            if(Thread.currentThread().getName().equals("runtime-log-worker")&&held.compareAndSet(false,true))worker.run();
                            return super.getCanonicalFile();
                        }
                    };
                }
                AppGraph graph=fixture.install(new android.content.Context(files));
                long deadlineMs=lane.equals("none")?5000:100;
                try(AutoCloseable close=()->fixture.close(deadlineMs)) {
                    if(lane.equals("shared"))check(graph.coordinator().submit(worker::run),"controlled shared admission");
                    if(!lane.equals("none"))observationAwait(entered);
                    throw sentinel;
                } catch(Exception | Error failure){seen=failure;}
                checks++;
                if(seen!=sentinel)throw new AssertionError("teardown never masks original body failure: "+lane,seen);
                if(lane.equals("none")) {
                    check(seen.getSuppressed().length==0&&!Files.exists(fixture.root),"terminal failure removes directory");
                } else {
                    check(seen.getSuppressed().length==1&&seen.getSuppressed()[0].getMessage().contains(lane+" worker not terminal"),"live "+lane+" cleanup refusal is suppressed");
                    check(Files.isDirectory(fixture.root)&&AppGraph.get()==graph,"unconfirmed "+lane+" retains directory and graph");
                }
            }
            check(workerFailure.get()==null&&!Files.exists(fixture.root)&&GraphDirectory.singleton().get(null)==null,"terminal cleanup succeeds after actual ownership ends");
        }
    }
    static void observeApp(AppGraph graph,Path dir,boolean enabled) throws Exception {
        ModelAccess access=preparedAccess(dir.resolve(enabled?"app-on":"app-off"));
        TaskCoordinator owner=graph.coordinator();AppState state=graph.appState();
        java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger(),inferences=new java.util.concurrent.atomic.AtomicInteger();
        OperationContext context=new OperationContext(){public File filesDir(){return dir.toFile();}public File cacheDir(){return dir.toFile();}
            public InputStream openAsset(String name){throw new AssertionError("no asset reads");}public android.content.ContentResolver contentResolver(){return null;}};
        InferenceAdapter inference=new InferenceAdapter(null,access::requireReady,()->{},(cfg,wav,lang,cache,listener)->{
            byte[] actual;try{actual=Files.readAllBytes(Paths.get(wav));}catch(IOException e){throw new AssertionError(e);}
            if(!Arrays.equals(actual,ForegroundRecorder.lastWav))throw new AssertionError("App ASR lost full WAV");
            inferences.incrementAndGet();return "0 1 2\nsynthetic app".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        });
        ModelManifest manifest=new ModelManifest(Arrays.asList(new ModelEntry("a",3,"039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81")));
        ModelRepository repo=ModelRepository.forWorker(manifest,dir.toFile(),()->Long.MAX_VALUE);
        set(graph,"asrOperation",new AsrOperation(context,owner,repo,state,null,inference,new AppReportWriter(context),access));
        set(graph,"recordingObserver",(WaveInput.Observer)(pcm,control)->{
            if(!owner.isBusy() || !control.released() || control.committed())throw new AssertionError("App observation owner or gate");
            calls.incrementAndGet();Arrays.fill(pcm,(byte)97);return WaveInput.Observation.NO_SPEECH;
        });
        state.setRecordingObservation(WaveInput.Observation.SPEECH);
        check(graph.startObservedRecording("Chinese"),"real App graph queues next recording");owner.awaitFree();
        check(calls.get()==(enabled?1:0)&&inferences.get()==1,"App OFF/ON shares the setting without gating full WAV");
        check(state.recordingObservation()==(enabled?WaveInput.Observation.NO_SPEECH:null),"App result is current recording only");
    }
    static void observeIme(AppGraph graph,boolean enabled) throws Exception {
        List<String> modes=enabled?Arrays.asList("speech","quiet","error","malformed","cap","cancel","permission","revision","late-editor"):Collections.singletonList("off");
        for(String mode:modes) {
            TaskCoordinator owner=graph.coordinator(); AtomicReference<RecordingControl> current=new AtomicReference<>();
            java.util.concurrent.atomic.AtomicInteger observed=new java.util.concurrent.atomic.AtomicInteger(),asr=new java.util.concurrent.atomic.AtomicInteger(),cleaned=new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicBoolean allowed=new java.util.concurrent.atomic.AtomicBoolean(true);
            CountDownLatch capture=new CountDownLatch(1), allowRelease=new CountDownLatch(1), observing=new CountDownLatch(1),allowInference=new CountDownLatch(1);
            byte[] wav=mode.equals("malformed")?new byte[]{1,2,3}:waveBytes(), original=wav.clone();
            ImeController ime=new ImeController(owner,new ImeController.Backend(){
                public void requireModelReady(){} public byte[] capture(RecordingControl c,ImeController.Progress p){throw new AssertionError("start gate required");}
                public byte[] captureWithStart(RecordingControl c,ImeController.Progress p,RecordingControl.StartGate start)throws IOException{
                    current.set(c);return ForegroundRecorder.capture(c,p::update,start).length>0?wav:null;
                }
                public String transcribe(RequestContext req,byte[] input,String lang){
                    if(input!=wav||!Arrays.equals(original,input))throw new AssertionError("IME ASR must receive original full WAV");
                    asr.incrementAndGet();if(mode.equals("late-editor"))allowed.set(false);return "only preview";
                }
                public void cleanup(RequestContext r){cleaned.incrementAndGet();}
            },()->{});
            ForegroundRecorder.cap=mode.equals("cap");ForegroundRecorder.stopping=c->{};
            ForegroundRecorder.afterStart=()->{capture.countDown();try { observationAwait(allowRelease); }catch(Exception e){throw new AssertionError(e);}};
            set(graph,"recordingObserver",(WaveInput.Observer)(pcm,c)->{
                if(!owner.isBusy()||!c.released()||!c.manuallyStopped()||c.committed())throw new AssertionError("IME observation must retain capture owner before commit");
                observed.incrementAndGet();Arrays.fill(pcm,(byte)89);observing.countDown();
                if(mode.equals("error"))throw new IOException("synthetic observation unavailable");
                if(mode.equals("cancel")||mode.equals("permission")||mode.equals("revision"))try{observationAwait(allowInference);}catch(InterruptedException e){throw new AssertionError(e);}
                return mode.equals("quiet")?WaveInput.Observation.NO_SPEECH:WaveInput.Observation.SPEECH;
            });
            ImeSession session=ime.begin(1,0,"editor");
            try(AutoCloseable drain=()->{
                allowRelease.countDown();allowInference.countDown();owner.awaitFree();
                ForegroundRecorder.cap=false;ForegroundRecorder.stopping=RecordingControl::stop;ForegroundRecorder.afterStart=()->{};
            }) {
                check(ime.start(session,"Chinese",allowed::get,graph::recordingObserver),"IME shared configuration admitted: "+mode);
                observationAwait(capture);ime.stop();check(observed.get()==0 && !current.get().released(),"no observation before hardware release");
                allowRelease.countDown();
                if(mode.equals("cancel")||mode.equals("permission")||mode.equals("revision")) {
                    observationAwait(observing);check(owner.isBusy()&&!owner.submit(()->{})&&cleaned.get()==0,"observer retains owner until actual exit");
                    if(mode.equals("cancel"))current.get().cancel();
                    else if(mode.equals("permission"))allowed.set(false);
                    else ime.begin(129,0,"different-sensitive-editor");
                }
            }
            boolean blocked=Arrays.asList("cancel","permission","revision").contains(mode), publish=!blocked&&!mode.equals("late-editor");
            WaveInput.Observation expected=!publish||mode.equals("cap")||mode.equals("off")?null:mode.equals("quiet")?WaveInput.Observation.NO_SPEECH:
                mode.equals("error")||mode.equals("malformed")?WaveInput.Observation.INDETERMINATE:WaveInput.Observation.SPEECH;
            check(asr.get()==(blocked?0:1)&&cleaned.get()==1&&!owner.isBusy(),"IME final winner and real cleanup: "+mode);
            check(observed.get()==(Arrays.asList("cap","off","malformed").contains(mode)?0:1),"IME observes manual stop only: "+mode);
            check(session.recordingObservation()==expected && session.preview().equals(publish?"only preview":""),"IME diagnosis never becomes text or stale preview: "+mode);
            if(publish) {
                check(ime.commit(session,"editor",1,0,text->"only preview".equals(text)),"manual confirm uses preview alone");
                check(session.recordingObservation()==null&&!ime.commit(session,"editor",1,0,text->false),"no repeat confirm or diagnosis carryover");
            }
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length>0&&args[0].equals("first-use-proof-child")){firstUseProofChild(Paths.get(args[1]));return;}
        String mode = args.length == 0 ? "all" : args[0];
        if (mode.equals("start-protocol")) startProtocol();
        else if (mode.startsWith("start-")) startBoundary(mode);
        if (mode.equals("ime-model-ready")) imeModelReady();
        else if (mode.startsWith("ime-")) imeReturn(mode);
        if (mode.startsWith("compat-")) compat(mode);
        if (mode.equals("all") || mode.equals("fallback")) controller(false);
        if (mode.equals("all") || mode.equals("notification")) controller(true);
        if (mode.equals("all") || mode.equals("graph")) graph();
        if (mode.equals("all") || mode.equals("shared-observation")) sharedObservation();
        if (mode.equals("all") || mode.equals("observation-teardown")) observationTeardown();
        if (mode.equals("all") || mode.equals("ime-observation-ui")) imeObservationUi();
        if (mode.equals("all") || mode.equals("operation")) operation();
        if (mode.equals("all") || mode.equals("live-terminal")) liveTerminal();
        if (mode.equals("all") || mode.equals("trial-no-sample")) trialSampleAbsent();
        if (mode.equals("all") || mode.equals("preinput")) preInputAdmission();
        if (mode.equals("all") || mode.equals("resident-owner")) residentOwnerRelease();
        if (mode.equals("all") || mode.equals("variant-paths")) variantSelectedPaths();
        if (mode.equals("all") || mode.equals("service")) service();
        System.out.println("PASS next real app/controller host contracts " + mode + " " + checks + " checks (NOT Android runtime)");
    }
}
