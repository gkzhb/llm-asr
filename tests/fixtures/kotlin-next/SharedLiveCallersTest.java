import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.llmasr.minimal.AppGraph;
import org.llmasr.minimal.AsrImeService;
import org.llmasr.minimal.asr.InferenceAdapter;
import org.llmasr.minimal.asr.InferencePhaseListener;
import org.llmasr.minimal.asr.NativeTranscription;
import org.llmasr.minimal.asr.TranscriptOptions;
import org.llmasr.minimal.audio.*;
import org.llmasr.minimal.diagnostics.*;
import org.llmasr.minimal.ime.*;
import org.llmasr.minimal.model.*;
import org.llmasr.minimal.platform.OperationContext;
import org.llmasr.minimal.task.*;
import org.llmasr.minimal.transcription.*;

/** Production App and Service/controllers, real shared session and deterministic synthetic hardware/native ports. */
public final class SharedLiveCallersTest {
    private static final String[] OUTPUT = {"甲。", "乙。", "", "word。", "next。", ""};
    private static final String BODY = "甲乙。word next", FINAL = BODY + "。";
    private static final int CAP = 480000;
    private static void check(boolean b, String m) { if (!b) throw new AssertionError(m); }
    private static void set(Object o, String field, Object v) throws Exception { NextAppContractTest.set(o, field, v); }
    private static Object get(Object o, String field) throws Exception { return NextAppContractTest.field(o, field); }
    private static void await(CountDownLatch l) {
        try { check(l.await(8, TimeUnit.SECONDS), "fixture latch timeout"); }
        catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
    }
    private static int samples(byte[] wav) { return (wav.length - 44) / 2; }
    private static boolean voiced(int sample) {
        int f = sample / 512;
        return (f >= 2 && f < 9) || (f >= 20 && f < 27) || (f >= 38 && f < 45) ||
            (f >= 68 && f < 75) || (f >= 86 && f < 93) || (f >= 104 && f < 112);
    }
    private static void until(java.util.function.BooleanSupplier done) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            android.os.Handler.drain();
            android.os.Handler.posted.tryAcquire(3, TimeUnit.MILLISECONDS);
        }
        check(done.getAsBoolean(), "main/worker bounded handshake");
        android.os.Handler.drain();
    }
    private static final class Attempt {
        final String mode;
        final boolean ime;
        final CountDownLatch continueNative = new CountDownLatch(1), continueClose = new CountDownLatch(1), stopAck = new CountDownLatch(1);
        final CountDownLatch late = new CountDownLatch(1), closing = new CountDownLatch(1), released = new CountDownLatch(1), allOffered = new CountDownLatch(1);
        final AtomicInteger frames = new AtomicInteger(), calls = new AtomicInteger(), hardware = new AtomicInteger();
        final AtomicReference<Throwable> captureFailure = new AtomicReference<>();
        final AtomicInteger requestDrains = new AtomicInteger(), maintenanceRetries = new AtomicInteger();
        final CountDownLatch maintenanceAttempted = new CountDownLatch(1);
        final List<String> wavs = new ArrayList<>();
        final List<String> contexts = new ArrayList<>();
        volatile RecordingControl control;
        volatile Thread worker;
        volatile Path invalidWrite, lastWav;
        final RuntimeException nativeError = new IllegalStateException("controlled native response error");
        final IOException releaseError = new IOException("controlled physical release error");
        final IllegalStateException closeError = new IllegalStateException("controlled scorer close error");
        volatile boolean scorerClosed;
        volatile boolean cap;
        Attempt(String mode, boolean ime) { this.mode=mode; this.ime=ime; }
        boolean delayed() { return Arrays.asList("field","hide","revoke","sensitive","connection","cancel","locked-partial").contains(mode); }
        boolean closingBarrier() { return mode.equals("late-final") || mode.equals("revoke-final") || mode.equals("app-edit") || mode.equals("app-cancel") || mode.equals("locked-final") || mode.equals("unlink-final") || mode.startsWith("fail-"); }
        void unblock() { continueNative.countDown();continueClose.countDown();stopAck.countDown(); }
    }

    private static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory("os9-callers-");
        final NextAppContractTest.GraphDirectory directory = new NextAppContractTest.GraphDirectory(root);
        final android.content.Context settings = new android.content.Context(root.toFile());
        final AsrImeService service = new AsrImeService();
        final Thread ui = Thread.currentThread();
        final AtomicInteger loads = new AtomicInteger(), releases = new AtomicInteger(), reports = new AtomicInteger(), commits = new AtomicInteger();
        final AtomicReference<String> committed = new AtomicReference<>();
        final AtomicReference<Throwable> violation = new AtomicReference<>();
        final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        final AtomicReference<Thread> loadedOn = new AtomicReference<>();
        final AppState state = new AppState();
        final AtomicReference<Throwable> reportedFailure = new AtomicReference<>();
        final AtomicInteger prematureRelease = new AtomicInteger();
        final TaskCoordinator owner;
        final AppGraph graph;
        final ImeController controller;
        final ImeHistoryStore history;
        final android.view.ViewGroup view;
        final InferenceBackend backend;
        final ModelAccess access;
        final InferenceAdapter inference;
        volatile Attempt active;
        volatile Runnable preparing = () -> {};
        volatile Path badFiles;

        Fixture(boolean gpu) throws Exception {
            backend = gpu ? InferenceBackend.OPENCL : InferenceBackend.CPU;
            try {
                settings.getSharedPreferences("app-live-recording",0).edit().putString("silero","on").commit();
                graph = directory.install(settings); owner = graph.coordinator(); history=graph.imeHistory();
                ExecutorService executor=(ExecutorService)get(owner,"executor");
                executor.submit(()->Thread.currentThread().setUncaughtExceptionHandler((thread,failure)->workerFailure.compareAndSet(null,failure)))
                    .get(8,TimeUnit.SECONDS);
                check(graph.liveRecordingStatus().contains("开启") && !graph.imeLiveRecordingEnabled(), "existing App opt-in never opts IME in");
                Path model = Files.createDirectories(root.resolve("model"));
                Files.write(model.resolve("config.json"), new byte[]{1,2,3});
                ModelManifest manifest = new ModelManifest(Collections.singletonList(new ModelEntry("config.json",3,"039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81")));
                ModelReadiness ready = new ModelReadiness();
                ModelResidency resident = new ModelResidency(new ModelResidency.Native() {
                    public double prepare(String c,String cache) { throw new AssertionError("explicit backend required"); }
                    public double prepare(String c,String cache,InferenceBackend selected) {
                        check(selected==backend,"no CPU fallback during selected prepare");
                        check(active==null || active.hardware.get()==0,"live qualification/native prepare precedes hardware");
                        check(Thread.currentThread()!=ui,"native prepare not on main");
                        loadedOn.set(Thread.currentThread());loads.incrementAndGet();preparing.run();return 0;
                    }
                    public void release() throws IOException {
                        Attempt a=active;
                        if (a!=null && a.worker!=null && !a.scorerClosed) {
                            prematureRelease.incrementAndGet();throw new IOException("JNI refuses release while scorer is open");
                        }
                        if(a!=null && a.worker!=null && a.mode.startsWith("fail-")) {
                            try {
                                check(a.worker==Thread.currentThread() && a.control.released() && owner.isBusy(),"physical drain stays on owned worker after mic/scorer close");
                                if(a.requestDrains.get()==0) {
                                    // The selected negative already attempted one early drain. Its
                                    // later retry is the first call to reach this post-close branch.
                                    if(prematureRelease.get()==0) {
                                        check(Files.isRegularFile(a.lastWav),"request drain precedes outer WAV cleanup");
                                        a.requestDrains.incrementAndGet();
                                    } else check(graph.asrOperation().recording()==null && Files.notExists(a.lastWav),
                                        "mutant's recovery maintenance follows request cleanup");
                                } else {
                                    check(a.mode.equals("fail-release") && graph.asrOperation().recording()==null &&
                                        Files.notExists(a.lastWav),"maintenance retry follows outer WAV cleanup and recording release");
                                    check(a.maintenanceRetries.incrementAndGet()==1,"one automatic maintenance retry");
                                }
                            } catch(AssertionError unexpected) { workerFailure.compareAndSet(null,unexpected);throw unexpected; }
                        }
                        releases.incrementAndGet();
                        if(a!=null && a.mode.equals("fail-release")) {
                            if(a.maintenanceRetries.get()!=0)a.maintenanceAttempted.countDown();
                            throw a.releaseError;
                        }
                    }
                }, () -> Thread.currentThread().getName().equals("asr-task-worker"));
                ModelVerification proof = new ModelVerification(manifest,ready,new AndroidModelVerificationIo(()->root.toFile()),resident);
                ModelRepository repo = new ModelRepository(manifest,model.toFile(),()->Long.MAX_VALUE,proof);
                access = new ModelAccess(repo,ready,resident);
                access.bindSettings(new InferenceBackend.Settings(new InferenceBackend.Store(){
                    public String read(){return backend.id;} public boolean commit(String s){throw new AssertionError("settings not changed by recording");}
                }));
                access.loadBackendSettings();
                OperationContext context = new OperationContext(){
                    public File filesDir(){ return (badFiles==null ? root : badFiles).toFile(); }
                    public File cacheDir(){return root.toFile();}
                    public InputStream openAsset(String n){throw new AssertionError("no asset IO");}
                    public android.content.ContentResolver contentResolver(){throw new AssertionError("no provider IO");}
                };
                inference = new InferenceAdapter(null,access::requireResidentReady,()->{throw new AssertionError("never load per segment");},
                    new NativeTranscription() {
                        public byte[] invokeWithListener(String c,String w,String l,String k,InferencePhaseListener p) {
                            return nativeRequest(c,w,l,k,"",p);
                        }
                        public byte[] invokeWithContext(String c,String w,String l,String k,String hotwords,InferencePhaseListener p) {
                            return nativeRequest(c,w,l,k,hotwords,p);
                        }
                    },new InferenceAdapter.Session(){
                        public Object enter()throws IOException{return access.enterRequest();}
                        public void finish(Object t, boolean ok)throws Exception{access.finishRequest(t,ok);}
                        public InferenceBackend.Report executionReport(Object t){
                            Attempt a=active; String primary=(a.mode.equals("bad-primary")||a.mode.equals("fail-primary"))&&a.calls.get()>=1?"cpu":backend.id;
                            return InferenceBackend.Report.parse(("v1 "+backend.id+" "+primary+" cpu resident 0").getBytes(StandardCharsets.US_ASCII),backend);
                        }
                    });
                LiveRecordingSession shared = new LiveRecordingSession(access,inference,owner,(control,c,cache,selected)->{
                    Attempt a = active; a.worker=Thread.currentThread(); a.control=control;
                    check(a.worker==loadedOn.get() && selected==backend,"same prepared graph worker and backend at scorer open");
                    check(resident.snapshot().getState()==ModelResidency.State.LOADED,"scorer opens a loaded resident");
                    return new LiveRecordingSession.ScoreStream(){
                        public float score(short[] pcm,int count){
                            check(Thread.currentThread()==a.worker && !a.scorerClosed,"scoring is sequential on the model worker");
                            a.frames.incrementAndGet();return pcm[0]>0 ? 1 : 0;
                        }
                        public void close(){
                            check(Thread.currentThread()==a.worker && control.released(),"scorer closes on worker after microphone release");
                            if(a.closingBarrier()) { a.closing.countDown(); await(a.continueClose); }
                            if(a.mode.equals("fail-close"))throw a.closeError;
                            a.scorerClosed=true;
                            if(a.mode.equals("unlink-final")) {
                                try { Files.delete(a.lastWav);Files.createDirectory(a.lastWav);Files.createFile(a.lastWav.resolve("cannot-unlink-nonempty")); }
                                catch(IOException failure) { violation.compareAndSet(null,failure);throw new UncheckedIOException(failure); }
                            }
                        }
                    };
                });
                AppReportWriter report = new AppReportWriter(context);
                report.failed = reportedFailure::set;
                report.live = (ctx,n)->{
                    check(active.scorerClosed && n==OUTPUT.length && owner.isBusy(),"App report only after clean capture and actual scorer close");
                    reports.incrementAndGet();
                };
                kotlin.jvm.functions.Function0<TranscriptOptions> options=()->graph.transcriptSettings().getOptions();
                AsrOperation ops=new AsrOperation(context,owner,repo,state,null,inference,report,access,options);
                set(graph,"asrOperation",ops);set(graph,"appState",state);set(graph,"modelAccess",access);set(graph,"readiness",ready);
                set(graph,"liveSession",shared);set(graph,"imeBackend",new ImeBackend(context,repo,inference,access,shared,options));
                service.connection = (text,n)->{check(Thread.currentThread()==ui && n==1,"only main-thread explicit editor write");commits.incrementAndGet();committed.set(text.toString());return true;};
                service.onCreate(); controller = (ImeController)get(service,"controller");
                service.onStartInputView(service.info,false);view=(android.view.ViewGroup)service.onCreateInputView();
                ForegroundRecorder.live=this::capture;
            } catch(Exception | Error failure) { NextAppContractTest.closeAfterSetupFailure(service,directory,failure);throw failure; }
        }
        private byte[] nativeRequest(String config,String wav,String language,String cache,String hotwords,InferencePhaseListener phases) {
            Attempt a=active;
            try {
                a.contexts.add(hotwords);
                int n=a.calls.getAndIncrement();
                check((a.worker==null ? Thread.currentThread()==loadedOn.get() : Thread.currentThread()==a.worker && !a.scorerClosed) &&
                    language.equals(a.ime?"Chinese":"auto"),"sequential ASR language/resident worker");
                a.lastWav=Paths.get(wav);
                byte[] bytes=Files.readAllBytes(a.lastWav);
                check(samples(bytes)>=PcmWave.MIN_SAMPLES,"real canonical segment WAV");
                a.wavs.add(Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
                if(n==1 && a.delayed()) { a.late.countDown(); await(a.continueNative); }
                if(n==0 && a.mode.equals("wav-failure")) {
                    a.invalidWrite=Paths.get(wav);Files.delete(a.invalidWrite);Files.createDirectory(a.invalidWrite);
                }
                if(a.mode.equals("fail-response"))return "bad response".getBytes(StandardCharsets.UTF_8);
                if(a.mode.equals("fail-error")||a.mode.equals("fail-release")||a.mode.equals("fail-close"))throw a.nativeError;
                return ("0 1 2\n"+OUTPUT[n]).getBytes(StandardCharsets.UTF_8);
            } catch(Throwable e) {
                if(e==a.nativeError)throw a.nativeError;
                violation.compareAndSet(null,e);throw new AssertionError(e);
            }
        }
        private int capture(RecordingControl control,RecordingControl.StartGate gate,ForegroundRecorder.PcmSink sink) throws IOException {
            Attempt a=active;
            try {
                if(a.mode.equals("locked-start")) { a.late.countDown(); await(a.continueNative); }
                if(!gate.start(()->{
                    check(Thread.currentThread()==(a.ime?ui:Thread.currentThread()),"IME hardware starts in checked main turn");
                    check(loads.get()==1 && a.worker==loadedOn.get() && a.frames.get()==0,"no PCM and no fallback before live scorer");
                    a.hardware.incrementAndGet();
                }))throw new CancellationException();
                int wanted=a.mode.equals("cap")?CAP:60800;
                int at=0;
                while(at<wanted && !control.stopped()){
                    int n=Math.min(1600,wanted-at);short[] pcm=new short[n];
                    for(int i=0;i<n;i++)pcm[i]=(short)(voiced(at+i)?600:-600);
                    sink.accept(at,pcm,n);at+=n;
                    // Eight queued slots of tail permit recording to drain even while ASR is held.
                    if(a.delayed() && at>=20800) {
                        await(a.late);break;
                    }
                    int target=Math.max(0,at/512-5);
                    long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                    while(a.frames.get()<target && !control.stopped() && System.nanoTime()<limit)Thread.yield();
                    if(a.frames.get()<target && !control.stopped())throw new AssertionError("capture fixture no scoring progress");
                    if(a.mode.equals("wav-failure") && at>=20800)break;
                }
                a.allOffered.countDown();
                if(a.mode.equals("manual"))await(a.stopAck);
                if(a.mode.equals("match-manual"))control.stop();
                a.cap=at==CAP;
                // Main fake recorder delegates the real terminal accounting instead of forging commit.
                Method ended=RecordingControl.class.getDeclaredMethod("captureEnded",boolean.class);ended.setAccessible(true);ended.invoke(control,a.cap);
                return at;
            } catch(CancellationException | IOException expected) { throw expected; }
            catch(Throwable e) { a.captureFailure.set(e);throw new AssertionError(e); }
            finally { control.captureReleased();a.released.countDown(); }
        }
        void enableIme() throws Exception {
            check(graph.saveImeLiveRecording(true),"explicit IME option admitted");owner.awaitFree();
            check(graph.imeLiveRecordingEnabled() && settings.getSharedPreferences("ime-live-recording",0).durable.get("silero").equals("on"),"IME opt-in durably stored");
            android.os.Handler.drain();
        }
        Attempt start(String mode,boolean ime) throws Exception {
            check(!owner.isBusy(),"prior owner finished");Attempt a = new Attempt(mode,ime);active=a;
            if(ime) {
                NextAppContractTest.PanelKey key=button("录音");
                check(key!=null && key.tap(),"real explicit IME click admitted: "+mode);
                NextAppContractTest.PanelKey latest=button("录音");
                if(!owner.isBusy() && latest!=null && latest.description().equals("确认丢弃预览并录音"))check(latest.tap(),"explicit rerecord confirmation");
                check(owner.isBusy(),"real IME start owns worker: "+mode);
            } else {
                check(graph.startAppRecording("auto",()->true),"real App graph start admitted");
            }
            return a;
        }
        void finish(Attempt a) throws Exception {
            if(a.mode.equals("fail-release"))until(()->a.maintenanceAttempted.getCount()==0 || workerFailure.get()!=null);
            until(()->!owner.isBusy());
            check(workerFailure.get()==null,"unexpected worker failure: "+workerFailure.get());
            check(violation.get()==null && a.captureFailure.get()==null,"fixture stage fault: "+violation.get()+" / "+a.captureFailure.get());
            try(java.util.stream.Stream<Path> children=Files.list(root)) {
                check(children.noneMatch(p->p.getFileName().toString().startsWith("input-") && p.toFile().isFile()),"temporary WAV removed before owner release");
            }
        }
        NextAppContractTest.PanelKey button(String label) { return NextAppContractTest.voiceKey(service,label); }
        String preview() throws Exception { ImeSession s=(ImeSession)get(service,"session"); return s==null?"":s.preview(); }
        List<ImeHistory> saved() throws Exception {
            AtomicReference<ImeHistoryStore.Snapshot> snapshot=new AtomicReference<>();
            CountDownLatch ready=new CountDownLatch(1);
            check(history.snapshot(s->{snapshot.set(s);ready.countDown();}),"history snapshot admitted");await(ready);
            check(snapshot.get().available,"history accessible");return snapshot.get().records;
        }
        void contend() {
            check(owner.isBusy()&&!owner.submit(()->{})&&!graph.saveImeLiveRecording(false),"coordinator retained by real live transaction");
        }
        public void close() throws Exception {
            if(active!=null)active.unblock();
            try(AutoCloseable exhausted=directory) {
                android.app.KeyguardManager.locked=false;
                service.onDestroy();
                if(owner.isPoisoned()) ((ExecutorService)get(owner,"executor")).shutdown();
                else until(()->!owner.isBusy());
                ForegroundRecorder.live=(c,g,s)->{throw new AssertionError("live capture fixture not installed");};android.os.Handler.pending.clear();
            }
            check(workerFailure.get()==null,"unexpected worker failure after executor join: "+workerFailure.get());
        }
    }

    private static void equivalence(boolean gpu) throws Exception {
        try(Fixture f=new Fixture(gpu)) {
            f.enableIme();
            check(f.loads.get()==0,"IME no App warm-up") ;
            Attempt ime=f.start(gpu?"cap":"manual",true);
            if(!gpu) {
                until(()->ime.allOffered.getCount()==0 && f.button("停止")!=null && f.button("停止").isEnabled());
                check(f.controller.capturing(),"actual live recording stoppable");
                check(f.button("停止").tap(),"manual stop accepted");ime.stopAck.countDown();
            }
            f.finish(ime);
            check(ime.control.manuallyStopped()!=gpu && ime.cap==gpu,"actual manual vs cap terminal");
            check(ime.calls.get()==OUTPUT.length && f.preview().equals(FINAL),"IME exact shared live paragraph");
            check(f.commits.get()==0 && f.saved().size()==1 && f.saved().get(0).originalText.equals(FINAL),"history final only, no automatic editor write");
            check(f.button("确认输入").tap() && f.commits.get()==1 && f.committed.get().equals(FINAL),"manual confirm uses final paragraph");
            f.button("确认输入").tap();check(f.commits.get()==1 && f.saved().size()==1,"manual confirmation never duplicates history or editor writes");
            f.state.setLastText("已有");Attempt app=f.start(gpu?"cap":"match-manual",false);f.finish(app);
            check(app.wavs.equals(ime.wavs),"App and IME same real per-segment PCM and ordinal sequence");
            check(f.state.lastText().equals("已有\n"+FINAL) && f.reports.get()==1,"App exact shared live paragraph and old-text boundary");
            check(f.loads.get()==1 && f.releases.get()==0 && app.scorerClosed && ime.scorerClosed,"both use same retained selected graph");
        }
    }

    private static void revoke(String mode) throws Exception {
        try(Fixture f=new Fixture(false)) {
            f.enableIme();Attempt a=f.start(mode,true);
            until(()->a.late.getCount()==0 && a.released.getCount()==0);
            check(f.preview().equals("甲") && f.saved().isEmpty() && f.commits.get()==0,"running partial remains keyboard-only");
            check(!f.button("确认输入").tap() && f.commits.get()==0,"running partial never manually committable");
            f.contend();
            switch(mode) {
                case "field": f.service.info.fieldId++; f.service.onStartInputView(f.service.info,false);break;
                case "hide": f.service.onWindowHidden();break;
                case "sensitive": f.service.info.inputType=129;break;
                case "connection": f.service.connection=(text,n)->{throw new AssertionError("stale preview crossed editor connection");};break;
                case "cancel": f.controller.invalidate(); break;
                case "revoke": f.service.permission=-1;break;
                default: throw new AssertionError(mode);
            }
            a.continueNative.countDown();f.finish(a);
            check(a.scorerClosed && f.preview().isEmpty() && f.saved().isEmpty() && f.commits.get()==0,"late partial must not publish: "+mode);
            if(mode.equals("field")) {
                Attempt newer=f.start("new-field",true);f.finish(newer);
                check(f.preview().equals(FINAL) && f.saved().size()==1 && f.commits.get()==0,"new IME session independent of discarded partial");
            }
        }
    }

    private static void terminalAndDisk(String mode) throws Exception {
        try(Fixture f=new Fixture(mode.equals("bad-primary"))) {
            f.enableIme();boolean app=mode.startsWith("app-");
            if(app) { Attempt warm=f.start("warm",true);f.finish(warm); }
            Attempt a=f.start(mode,!app);
            if(a.closingBarrier()) {
                until(()->a.closing.getCount()==0); f.contend();
                if(mode.equals("late-final")) { check(f.preview().equals(BODY),"last stop still pending while closing");f.service.onWindowHidden(); }
                else if(mode.equals("revoke-final")) f.service.permission=-1;
                else if(mode.equals("app-edit")) f.state.applyEdit(f.state.resultState().currentRevision(),"user edit");
                else f.graph.cancelLiveRecording();
                a.continueClose.countDown();
            }
            f.finish(a);
            if(app) {
                check(f.state.lastText().equals(mode.equals("app-edit")?"user edit":BODY),"real App preserves edit/cancel and pending punctuation");
                check(f.reports.get()==(mode.equals("app-edit")?1:0),"App clean claim vs cancel at scorer close");
            } else {
                check(f.preview().isEmpty() && f.saved().isEmpty() && f.commits.get()==0 && a.scorerClosed,"dirty live terminal never promoted: "+mode);
                if(mode.equals("wav-failure"))check(a.calls.get()==1 && !Files.exists(a.invalidWrite),"second WAV write failure cleans owned input and does not infer");
                if(mode.equals("bad-primary"))check(a.calls.get()==1 && f.loads.get()==1,"wrong actual OpenCL primary never falls back");
            }
        }
    }

    private static void publishGate() throws Exception {
        try(Fixture f=new Fixture(false)) {
            f.enableIme();Attempt a=f.start("revoke",true);
            until(()->a.late.getCount()==0 && a.released.getCount()==0);
            f.contend();
            // Revoke after first publish, then restore only after exactly the queued permission-sensitive
            // worker->main callback runs. Assert before any refresh can clear a leaked partial.
            android.os.Handler.drain();android.os.Handler.posted.drainPermits();
            a.continueNative.countDown();
            check(android.os.Handler.posted.tryAcquire(8,TimeUnit.SECONDS),"late segment callback actually queued");
            f.service.permission=-1;
            android.os.Handler.tick();
            String preview = f.preview();
            // Cancellation may already have cleared the earlier valid partial. It must never add 乙.
            check(preview.isEmpty() || preview.equals("甲"),"live publication must recheck microphone permission on main turn");
            f.service.permission=0;
            f.finish(a);
            check(f.preview().isEmpty() && f.saved().isEmpty(),"revoked late segment cannot become final");
        }
    }

    private static void lockedIme() throws Exception {
        for(String mode:Arrays.asList("locked-start","locked-partial","locked-final","locked-commit"))try(Fixture f=new Fixture(false)) {
            f.enableIme();Attempt a=f.start(mode,true);
            if(mode.equals("locked-start")) {
                until(()->a.late.getCount()==0); f.contend();
                android.app.KeyguardManager.locked=true;a.continueNative.countDown();f.finish(a);
                check(a.hardware.get()==0 && a.calls.get()==0,"locked live gate blocks actual queued microphone");
            } else if(mode.equals("locked-partial")) {
                until(()->a.late.getCount()==0&&a.released.getCount()==0);
                check(f.preview().equals("甲")&&f.saved().isEmpty(),"first partial before lock");f.contend();
                android.os.Handler.drain();android.os.Handler.posted.drainPermits();a.continueNative.countDown();
                check(android.os.Handler.posted.tryAcquire(8,TimeUnit.SECONDS),"late live callback queued");
                android.app.KeyguardManager.locked=true;android.os.Handler.tick();
                String preview=f.preview();check(preview.isEmpty()||preview.equals("甲"),"locked late segment cannot change partial");
                f.finish(a);
            } else if(mode.equals("locked-final")) {
                until(()->a.closing.getCount()==0);f.contend();
                check(f.preview().equals(BODY),"partial before locked final callback");
                android.app.KeyguardManager.locked=true;a.continueClose.countDown();f.finish(a);
            } else {
                f.finish(a);check(f.preview().equals(FINAL)&&f.saved().size()==1,"unlocked final written once");
                android.app.KeyguardManager.locked=true;
                f.button("确认输入").tap();
                check(f.commits.get()==0 && f.preview().isEmpty() && f.saved().size()==1,"locked manual commit revokes preview without editor or history write");
                continue;
            }
            check(f.preview().isEmpty() && f.saved().isEmpty() && f.commits.get()==0,"locked live request cannot publish final or history: "+mode);
        }
    }

    private static void failedDrain() throws Exception {
        for(String mode:Arrays.asList("fail-primary","fail-response","fail-error","fail-release","fail-close"))try(Fixture f=new Fixture(mode.equals("fail-primary"))) {
            f.enableIme();Attempt warm=f.start("warm",true);f.finish(warm);
            Attempt a=f.start(mode,false);
            until(()->a.closing.getCount()==0); f.contend();
            boolean premature=f.prematureRelease.get()!=0 || f.releases.get()!=0;
            boolean invalidated=f.access.residentSnapshot().getState()==ModelResidency.State.EVICTING;
            a.continueClose.countDown();
            if(premature) {
                f.finish(a);
                check(!premature,"no physical release while live scorer is open");
            }
            check(invalidated,"failed segment closes readiness immediately");
            if(mode.equals("fail-close")) {
                until(()->f.reportedFailure.get()!=null);
                // Quarantined coordinator is intentionally always busy; join its executor in close().
                check(f.owner.isPoisoned() && f.access.residentSnapshot().getState()==ModelResidency.State.POISONED &&
                    f.releases.get()==0 && f.reportedFailure.get()==a.nativeError &&
                    Arrays.asList(a.nativeError.getSuppressed()).contains(a.closeError),"scorer close failure quarantines and preserves primary without native drain");
                continue;
            }
            f.finish(a);
            Throwable failure=f.reportedFailure.get();
            int retry=mode.equals("fail-release")?1:0;
            check(failure!=null && a.requestDrains.get()==1 && a.maintenanceRetries.get()==retry &&
                f.releases.get()==1+retry && a.scorerClosed,"failed live attempt closes then drains once before any maintenance retry");
            if(mode.equals("fail-error")||mode.equals("fail-release"))check(failure==a.nativeError,"original bridge failure identity must survive outer drain");
            else if(mode.equals("fail-response"))check(failure instanceof IOException && failure.getMessage().contains("Invalid native response"),"original bad response survives drain");
            else check(failure.getMessage().contains("OpenCL"),"original wrong selected primary survives drain");
            check(f.inference!=null && f.reports.get()==0,"failed App segment cannot finalize");
            if(mode.equals("fail-release")) {
                check(Arrays.asList(failure.getSuppressed()).contains(a.releaseError)
                    && f.access.residentSnapshot().getState()==ModelResidency.State.EVICTING,"release failure suppressed without granting reuse");
            } else check(failure.getSuppressed().length==0 && f.access.residentSnapshot().getState()==ModelResidency.State.EMPTY,"confirmed drain leaves EMPTY without false secondary failure");
        }
        try(Fixture f=new Fixture(false)) {
            f.enableIme();Attempt warm=f.start("warm",true);f.finish(warm);
            Attempt a=new Attempt("fail-error",false);f.active=a;
            Path wav=f.root.resolve("non-live.wav");Files.write(wav,new byte[3244]);
            AtomicReference<Throwable> direct=new AtomicReference<>();
            check(f.owner.submit(()->{try {f.inference.transcribe(RuntimeLogSource.APP,"ordinary", "c", wav.toString(), "auto", "t");}
                catch(Throwable x){direct.set(x);}}),"ordinary adapter request admitted");
            f.owner.awaitFree();
            check(direct.get()==a.nativeError && f.releases.get()==1 && f.access.residentSnapshot().getState()==ModelResidency.State.EMPTY,
                "ordinary failed adapter still physically drains before returning");
        }
    }

    private static void unlinkBeforeFinal() throws Exception {
        try(Fixture f=new Fixture(false)) {
            f.enableIme();Attempt a=f.start("unlink-final",true);
            until(()->a.closing.getCount()==0);f.contend();
            ImeSession admitted=(ImeSession)get(f.service,"session");
            check(admitted.preview().equals(BODY) && f.saved().isEmpty(),"partial while owner at true scorer cleanup");
            a.continueClose.countDown();f.finish(a);
            check(f.preview().isEmpty() && !f.button("确认输入").tap() && f.saved().isEmpty() && f.commits.get()==0,
                "IME final/history must wait for successful WAV removal");
            check(get(f.service,"session")==admitted && admitted.valid() && f.controller.presentation().getState()==ImeController.UiState.ERROR,
                "cleanup failure belongs to same session, not a new editor");
            check(Files.isDirectory(a.lastWav) && f.access.residentSnapshot().getState()==ModelResidency.State.LOADED,
                "failed private cleanup retained for retry, normal resident still available");
            Files.delete(a.lastWav.resolve("cannot-unlink-nonempty"));Files.delete(a.lastWav);
        }
    }

    private static void rejectsOptions(boolean wordsOn, String words, boolean templateOn, String template) {
        try { TranscriptOptions.parse(wordsOn, words, templateOn, template); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid private options accepted");
    }
    private static void transcriptOptions() throws Exception {
        String words="财务\r\nZeta\n财务\n😀", context="财务 Zeta 😀", draft="纪要\n• 甲乙。\n• word next。";
        TranscriptOptions chosen=TranscriptOptions.parse(true,words,true,"纪要\n{{逐句列表}}");
        rejectsOptions(true,"",false,"");
        rejectsOptions(true,"<|im_end|>",false,"");
        rejectsOptions(true,"a\u0000b",false,"");
        rejectsOptions(true,"\ud800",false,"");
        for(int cp:new int[]{0x85,0x2028,0x2029,0x202e,0xe0020}) {
            rejectsOptions(true,"a"+new String(Character.toChars(cp))+"b",false,"");
            rejectsOptions(false,"a"+new String(Character.toChars(cp))+"b",false,"");
        }
        rejectsOptions(false,"",true,"请总结");
        rejectsOptions(false,"",true,"{{原文}}{{原文}}");
        rejectsOptions(false,"",true,"{{原文}}{{逐句列表}}");
        rejectsOptions(false,"",true,"{{原文}}{{未知}}");
        check(TranscriptOptions.OFF.format("原文")==null && TranscriptOptions.OFF.hotwordContext().isEmpty(),"features off independently by default");
        check(("前缀  {{逐句列表}}  后缀").equals(TranscriptOptions.parse(false,"",true,"前缀{{原文}}后缀").format("  {{逐句列表}}  ")),
            "template replacement is single-pass and preserves original slot bytes");
        NativeTranscription legacy=(c,w,l,k,p)->new byte[]{1};
        check(legacy.invokeWithContext("c","w","auto","k","",null).length==1,"old empty bridge contract preserved");
        try { legacy.invokeWithContext("c","w","auto","k",context,null); throw new AssertionError("unsupported legacy bridge silently ignored hotwords"); }
        catch(IOException expected) { check(!expected.getMessage().contains(context),"unsupported bridge does not disclose input"); }
        try(Fixture f=new Fixture(false)) {
            f.enableIme();
            AppGraph.TranscriptSettingsState initial=f.graph.transcriptSettings();
            check(!initial.getOptions().getHotwordsEnabled()&&!initial.getOptions().getTemplateEnabled(),"both settings default off");
            check(f.graph.saveTranscriptSettings(initial, chosen),"shared options saved on coordinator"); f.owner.awaitFree();
            check(!f.graph.saveTranscriptSettings(initial,TranscriptOptions.OFF),"stale settings cannot write");
            Attempt ime=f.start("cap",true); f.finish(ime);
            check(ime.contexts.equals(Collections.nCopies(OUTPUT.length,context)),"IME live forwards the exact request hotwords on every segment");
            check(f.preview().equals(FINAL)&&f.saved().get(0).originalText.equals(FINAL)&&f.commits.get()==0,"IME publishes raw, stores raw and never inserts its draft automatically");
            check(f.button("整理稿").tap()&&NextAppContractTest.voice(f.service).getPreview().equals(draft),"actual IME projection shows separate formatted draft");
            check(!f.button("确认输入").tap() && f.commits.get()==0,"draft preview disallows host commit");
            NextAppContractTest.PanelKey stale=f.button("采用整理稿");
            check(f.button("保留原文").tap()&&f.preview().equals(FINAL),"dismiss retains original preview");
            stale.invoke();check(f.preview().equals(FINAL),"dismissed draft callback cannot replace original");
            check(f.button("整理稿").tap()&&f.button("采用整理稿").tap()&&f.preview().equals(draft)&&f.commits.get()==0,"explicit draft adoption remains local");
            check(f.button("确认输入").tap()&&f.committed.get().equals(draft)&&f.saved().get(0).originalText.equals(FINAL),"second action inserts draft but leaves history raw");
            f.state.setLastText("已有"); Attempt app=f.start("cap",false); f.finish(app);
            ResultState.Snapshot appText=f.state.resultState().begin();
            check(app.contexts.equals(Collections.nCopies(OUTPUT.length,context)),"App live forwards exact hotwords for every segment");
            check(appText.text.equals("已有\n"+FINAL)&&appText.organized.equals("已有\n"+draft),"App formats only the new recording and keeps raw visible");
            check(f.graph.asrOperation().adoptOrganized(appText),"App explicitly adopts the organized candidate"); f.owner.awaitFree();
            ResultState.Snapshot adopted=f.state.resultState().begin();
            check(adopted.originalAvailable && adopted.text.equals("已有\n"+draft) && adopted.organized==null,"App live draft retains original independently of count-only report");
            check(f.state.applyEdit(adopted.revision,"manual")>=0 && f.state.resultState().begin().originalAvailable,"subsequent edits do not erase original");
            check(!f.state.resultState().restoreOriginal(adopted),"stale restore callback cannot overwrite a later edit");
            check(f.graph.asrOperation().restoreOriginal(f.state.resultState().begin()),"current restore command admitted"); f.owner.awaitFree();
            check(f.state.lastText().equals(appText.text) && !f.state.resultState().begin().originalAvailable,"restores exact raw App live text and consumes retained original");
            check(!f.state.resultState().adoptOrganized(appText),"expired App draft cannot overwrite restored text");
            check(f.graph.saveLiveRecording(false),"disable App live for ordinary path");
            f.owner.awaitFree();
            check(f.graph.saveImeLiveRecording(false),"disable IME live for ordinary path"); f.owner.awaitFree();
            Attempt ordinaryApp=f.start("ordinary",false); f.finish(ordinaryApp);
            ResultState.Snapshot ordinary=f.state.resultState().begin();
            check(ordinaryApp.contexts.equals(Collections.singletonList(context))&&ordinary.text.equals("甲。")&&ordinary.organized.equals("纪要\n• 甲。"),
                "ordinary App uses request context and keeps its report text separate from formatting");
            Attempt ordinaryIme=f.start("ordinary",true); f.finish(ordinaryIme);
            check(ordinaryIme.contexts.equals(Collections.singletonList(context))&&f.preview().equals("甲。")&&f.button("整理稿")!=null,
                "ordinary IME uses the same request snapshot and raw preview");
            check(f.button("整理稿").tap() && f.button("采用整理稿").tap(),"ordinary IME draft explicitly adopted before the late input race");
            NextAppContractTest.PanelKey lateInput=f.button("确认输入"); int beforeLock=f.commits.get();
            android.app.KeyguardManager.locked=true;
            lateInput.invoke();
            check(f.commits.get()==beforeLock && f.preview().isEmpty(),"locked ordinary IME cannot commit adopted draft before platform hide callback");
            android.app.KeyguardManager.locked=false;
            f.service.onStartInputView(f.service.info,false);
            check(f.graph.saveTranscriptSettings(f.graph.transcriptSettings(),TranscriptOptions.OFF),"save off"); f.owner.awaitFree();
            Attempt off=f.start("ordinary",true);f.finish(off);
            check(off.contexts.equals(Collections.singletonList(""))&&f.button("整理稿")==null,"next IME request uses off; resident context and draft do not leak");
        }
    }

    public static void main(String[] args)throws Exception {
        check(android.os.Looper.myLooper()==android.os.Looper.getMainLooper(),"fixture main looper");
        if(args.length==1 && args[0].equals("permission-gate")){publishGate();System.out.println("PASS shared live App and IME callers permission gate");return;}
        if(args.length==1 && args[0].startsWith("repair-")) {
            switch(args[0]) {
                case "repair-lock": lockedIme();break;
                case "repair-drain": failedDrain();break;
                case "repair-unlink": unlinkBeforeFinal();break;
                default: throw new AssertionError(args[0]);
            }
            System.out.println("PASS shared live App and IME callers "+args[0]);return;
        }
        equivalence(false);equivalence(true);transcriptOptions();
        for(String m:Arrays.asList("field","hide","revoke","sensitive","connection","cancel"))revoke(m);
        for(String m:Arrays.asList("late-final","revoke-final","wav-failure","bad-primary","app-edit","app-cancel"))terminalAndDisk(m);
        publishGate();lockedIme();failedDrain();unlinkBeforeFinal();
        System.out.println("PASS shared live App and IME callers: exact PCM/segment order/text, CPU/OpenCL, fresh prepare, same-turn gate, manual/history and actual cleanup");
    }
}
