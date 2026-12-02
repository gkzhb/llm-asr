import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.llmasr.minimal.*;
import org.llmasr.minimal.audio.*;
import org.llmasr.minimal.ime.*;
import org.llmasr.minimal.task.*;
import org.llmasr.minimal.model.*;

/** Synthetic text/audio only; actual production controller/store/resident/Service, never device acceptance. */
public final class ImeHistoryContractTest {
    static void check(boolean value,String diagnostic){if(!value)throw new AssertionError(diagnostic);}
    static void await(CountDownLatch latch)throws Exception{check(latch.await(5,TimeUnit.SECONDS),"bounded latch");}
    static Object field(Object o,String n)throws Exception{Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);return f.get(o);}
    static void set(Object o,String n,Object v)throws Exception{Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);f.set(o,v);}
    static ImeHistoryStore.Snapshot snapshot(ImeHistoryStore store)throws Exception{
        AtomicReference<ImeHistoryStore.Snapshot> result=new AtomicReference<>();CountDownLatch done=new CountDownLatch(1);
        check(store.snapshot(s->{result.set(s);done.countDown();}),"snapshot admitted");await(done);return result.get();
    }
    static void shutdown(ImeHistoryStore store)throws Exception{
        ThreadPoolExecutor io=(ThreadPoolExecutor)field(store,"io");io.shutdown();check(io.awaitTermination(5,TimeUnit.SECONDS),"history actual worker exit before files removal");
    }
    static void delete(Path root)throws Exception{try(java.util.stream.Stream<Path> paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.delete(p);}}
    static void history()throws Exception{
        Path root=Files.createTempDirectory("ime-history-synthetic-");List<ImeHistoryStore> stores=new ArrayList<>();
        try{
            ImeHistoryStore store=new ImeHistoryStore(()->root.toFile());stores.add(store);
            check(snapshot(store).records.isEmpty(),"new private history empty");
            for(int n=0;n<55;n++)check(store.append("synthetic-"+n),"bounded append admission");
            ImeHistoryStore.Snapshot s=snapshot(store);
            check(s.available&&s.records.size()==50&&s.records.get(0).originalText.equals("synthetic-54")&&s.records.get(49).originalText.equals("synthetic-5"),"history newest-first bounded at fifty");
            Set<String> ids=new HashSet<>();for(ImeHistory r:s.records)check(ids.add(r.id)&&r.schemaVersion==1&&r.createdAt>0&&r.correctedText==null,"stable ID schema timestamp correction seam");
            String id=s.records.get(0).id;
            ImeHistoryStore restart=new ImeHistoryStore(()->root.toFile());stores.add(restart);
            check(snapshot(restart).records.get(0).id.equals(id),"restart preserves record identity");shutdown(restart);stores.remove(restart);
            CountDownLatch deleted=new CountDownLatch(1);check(store.delete(id,x->deleted.countDown()),"delete admitted");await(deleted);
            check(snapshot(store).records.size()==49&&!snapshot(store).records.get(0).id.equals(id),"delete exactly one");
            CountDownLatch cleared=new CountDownLatch(1);check(store.clear(x->cleared.countDown()),"clear admitted");await(cleared);
            check(snapshot(store).records.isEmpty(),"explicit clear persisted");
            check(!store.append("")&&!store.append(String.join("",Collections.nCopies(32769,"x"))),"empty oversized text rejected");
            shutdown(store);stores.remove(store);
            for(String damage:Arrays.asList("future","corrupt","oversize")){
                byte[] bytes=damage.equals("future")?new byte[]{0x49,0x4d,0x45,0x48,0,0,0,2}:damage.equals("corrupt")?new byte[]{1,2,3}:new byte[2097153];
                Path file=root.resolve("ime-history-v1.bin");Files.write(file,bytes);
                ImeHistoryStore broken=new ImeHistoryStore(()->root.toFile());stores.add(broken);
                check(!snapshot(broken).available,"damaged future schema read-only unavailable");
                broken.append("must-not-overwrite");broken.clear(x->{});broken.delete(id,x->{});snapshot(broken);
                check(Arrays.equals(bytes,Files.readAllBytes(file)),"unknown history must preserve original bytes");shutdown(broken);stores.remove(broken);
            }
            Path notDirectory=root.resolve("not-directory");Files.write(notDirectory,new byte[]{1});
            ImeHistoryStore failed=new ImeHistoryStore(()->notDirectory.toFile());stores.add(failed);failed.append("synthetic-failure");
            check(!snapshot(failed).available,"write failure unavailable without text exposure");
        }finally{for(ImeHistoryStore store:stores)shutdown(store);delete(root);}
    }
    static void orphanRecovery()throws Exception {
        for(String operation:Arrays.asList("delete","clear","future","corrupt")) {
            Path root=Files.createTempDirectory("ime-orphan-synthetic-");List<ImeHistoryStore> stores=new ArrayList<>();
            try {
                ImeHistoryStore first=new ImeHistoryStore(()->root.toFile());stores.add(first);first.append("synthetic orphan record");
                ImeHistory entry=snapshot(first).records.get(0);shutdown(first);stores.remove(first);
                Path orphan=root.resolve("ime-history-123456789.tmp");Files.write(orphan,new byte[]{1,2,3});
                Path bin=root.resolve("ime-history-v1.bin");
                byte[] unknown=operation.equals("future")?new byte[]{0x49,0x4d,0x45,0x48,0,0,0,2}:new byte[]{1,2,3};
                if(operation.equals("future")||operation.equals("corrupt"))Files.write(bin,unknown);
                ImeHistoryStore restart=new ImeHistoryStore(()->root.toFile());stores.add(restart);snapshot(restart);
                check(!Files.exists(orphan),"restart must remove owned orphan text before history use");
                CountDownLatch done=new CountDownLatch(1);
                if(operation.equals("delete"))restart.delete(entry.id,s->done.countDown());else restart.clear(s->done.countDown());await(done);
                if(operation.equals("future")||operation.equals("corrupt"))check(Arrays.equals(unknown,Files.readAllBytes(bin)),"orphan cleanup must preserve unsupported authoritative binary");
                else check(snapshot(restart).records.isEmpty(),"delete clear after restart leaves no orphan copy");
            }finally{for(ImeHistoryStore s:stores)shutdown(s);delete(root);}
        }
        for(String boundary:Arrays.asList("symlink","hardlink","unknown","directory","oversize","overflow","failure")) {
            Path root=Files.createTempDirectory("ime-orphan-boundary-");ImeHistoryStore store=null;
            try {
                Path outside=root.resolveSibling(root.getFileName()+"-outside");Files.write(outside,new byte[]{7});
                Path suspicious=root.resolve(boundary.equals("unknown")?"unrelated.txt":"ime-history-123.tmp");
                try {
                    if(boundary.equals("symlink"))Files.createSymbolicLink(suspicious,outside);
                    else if(boundary.equals("hardlink"))Files.createLink(suspicious,outside);
                    else if(boundary.equals("directory"))Files.createDirectory(suspicious);
                    else Files.write(suspicious,boundary.equals("oversize")?new byte[2097153]:new byte[]{1});
                    if(boundary.equals("overflow"))for(int n=0;n<65;n++)Files.write(root.resolve("ime-history-"+(1000+n)+".tmp"),new byte[]{1});
                    if(boundary.equals("failure"))Files.setPosixFilePermissions(root,java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
                    store=new ImeHistoryStore(()->root.toFile());check(!snapshot(store).available,"unsafe orphan cleanup must fail closed");
                    check(Files.exists(suspicious,LinkOption.NOFOLLOW_LINKS)&&Arrays.equals(new byte[]{7},Files.readAllBytes(outside)),"cleanup must preserve unknown links files and failed deletions");
                    store.append("must not create more copies");snapshot(store);
                    check(!Files.exists(root.resolve("ime-history-v1.bin")),"unsafe orphan state must never save");
                }finally{Files.setPosixFilePermissions(root,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));Files.deleteIfExists(outside);}
            }finally{if(store!=null)shutdown(store);delete(root);}
        }
    }
    static void boundedIo()throws Exception{
        Path root=Files.createTempDirectory("ime-history-queue-");CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        AtomicReference<Throwable> failure=new AtomicReference<>();
        ImeHistoryStore store=new ImeHistoryStore(()->{entered.countDown();try{check(release.await(5,TimeUnit.SECONDS),"bounded supplier");}catch(Throwable t){failure.set(t);throw new IllegalStateException();}return root.toFile();});
        try{
            check(store.append("first"),"first append asynchronous");await(entered);
            int accepted=0;for(int n=0;n<80;n++)if(store.append("queued-"+n))accepted++;
            check(accepted==64,"IO queue must be bounded at sixty-four");
            release.countDown();shutdown(store);check(failure.get()==null,"IO worker Throwable carried out");
        }finally{release.countDown();shutdown(store);delete(root);}
    }
    static final class Run implements AutoCloseable {
        final AtomicReference<Throwable> failure=new AtomicReference<>();final AtomicReference<Thread> worker=new AtomicReference<>();
        final TaskCoordinator owner=new TaskCoordinator(r->{Thread t=new Thread(()->{try{r.run();}catch(Throwable f){failure.set(f);}},"asr-task-worker");worker.set(t);t.start();});
        final CountDownLatch captureStarted=new CountDownLatch(1),captureRelease=new CountDownLatch(1),loadStarted=new CountDownLatch(1),loadRelease=new CountDownLatch(1);
        final AtomicInteger nativeCalls=new AtomicInteger(),cleanups=new AtomicInteger(),starts=new AtomicInteger();
        final AtomicBoolean permitted=new AtomicBoolean(true);boolean failLoad,failCapture;final ImeController controller;final ImeSession session;
        final ImeHistoryStore history;
        Run(ImeHistoryStore history){this.history=history;controller=new ImeController(owner,new ImeController.Backend(){
            public void qualify(RecordingControl c,ImeController.Preparation p){}
            public void requireModelReady(){}
            public void prepare(RecordingControl c,ImeController.Preparation p)throws Exception{loadStarted.countDown();await(loadRelease);if(failLoad)throw new IOException("synthetic load failure");}
            public byte[] capture(RecordingControl c,ImeController.Progress p){throw new AssertionError("actual gate path required");}
            public byte[] captureWithStart(RecordingControl c,ImeController.Progress p,RecordingControl.StartGate gate)throws IOException{
                try{check(gate.start(()->starts.incrementAndGet()),"actual capture gate allowed");captureStarted.countDown();await(captureRelease);if(failCapture)throw new IOException("synthetic capture failure");return new byte[]{1};}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}catch(IOException e){throw e;}catch(RuntimeException|Error e){throw e;}catch(Exception e){throw new AssertionError(e);}finally{c.captureReleased();}
            }
            public String transcribe(RequestContext r,byte[] w,String l){nativeCalls.incrementAndGet();return "synthetic publication";}
            public void cleanup(RequestContext r){cleanups.incrementAndGet();}
        },()->{},history);session=controller.begin(1,0,"synthetic-field");}
        void start(){check(controller.start(session,"Chinese",()->permitted.get()),"single outer owner admitted");}
        void join()throws Exception{Thread t=worker.get();t.join(5000);check(!t.isAlive(),"actual outer worker joined");if(failure.get()!=null)throw new AssertionError("worker Throwable",failure.get());}
        public void close()throws Exception{captureRelease.countDown();loadRelease.countDown();if(worker.get()!=null)join();check(!owner.isBusy(),"owner actual terminal");}
    }
    static void parallel()throws Exception{
        for(String mode:Arrays.asList("early-stop","cancel","hide-field","permission","load-failure","capture-failure"))try(Run r=new Run(null)){
            r.failLoad=mode.equals("load-failure");r.failCapture=mode.equals("capture-failure");r.start();await(r.captureStarted);await(r.loadStarted);
            check(r.starts.get()==1&&r.owner.isBusy(),"actual capture must start before native load finishes");
            check(!r.owner.submit(()->{})&&!r.controller.start(r.session,"Chinese"),"single owner excludes App and second IME");
            if(mode.equals("cancel"))r.controller.invalidate();
            if(mode.equals("hide-field"))r.controller.begin(1,0,"new-field");
            if(mode.equals("permission"))r.permitted.set(false);
            r.controller.stop();r.captureRelease.countDown();
            check(r.owner.isBusy()&&r.nativeCalls.get()==0&&r.cleanups.get()==0,"early stop retains owner while native prepares");
            r.loadRelease.countDown();r.join();
            check(r.cleanups.get()==1&&r.nativeCalls.get()==(mode.equals("early-stop")?1:0),"cancel failure permission rejects inference and cleans once");
            check(r.session.preview().isEmpty()!=mode.equals("early-stop"),"only live successful transaction publishes preview");
        }
        // Release/maintenance must still arbitrate the final actual hardware callback without a loaded gate.
        ModelResidency resident=new ModelResidency(new ModelResidency.Native(){public double prepare(String c,String t){return 0;}public void release(){}},()->true);
        long epoch=resident.captureEpoch();AtomicInteger starts=new AtomicInteger();
        check(resident.startEarlyCapture(epoch,()->{starts.incrementAndGet();return true;}),"EMPTY resident permits qualified early capture");
        resident.requestRelease();try{resident.startEarlyCapture(epoch,()->{starts.incrementAndGet();return true;});}catch(IOException expected){}
        check(starts.get()==1,"early capture must reject release winner");resident.drainRelease();
        try(ModelVerification.MaintenanceLease lease=resident.acquire()){
            try{resident.startEarlyCapture(resident.captureEpoch(),()->{starts.incrementAndGet();return true;});}catch(IOException expected){}
            check(starts.get()==1,"early capture must reject maintenance");
        }
    }
    static void publication()throws Exception{
        Path root=Files.createTempDirectory("ime-history-publication-");ImeHistoryStore store=new ImeHistoryStore(()->root.toFile());
        try{
            try(Run r=new Run(store)){r.start();await(r.loadStarted);r.captureRelease.countDown();r.loadRelease.countDown();r.join();
                check(snapshot(store).records.size()==1,"successful current preview must append once");
                ImeHistory entry=snapshot(store).records.get(0);long rev=r.session.revision();
                check(r.controller.restoreHistory(r.session,rev,entry),"selected history restores preview only");
                check(!r.controller.restoreHistory(r.session,rev,entry),"stale history revision rejected");
                check(snapshot(store).records.size()==1,"history selection must not append again");
                AtomicInteger writes=new AtomicInteger();check(r.controller.commit(r.session,"synthetic-field",1,0,t->{writes.incrementAndGet();return true;}),"explicit confirm inputs selected preview");
                check(writes.get()==1&&snapshot(store).records.size()==1,"commit selected record does not duplicate history");
                check(r.controller.begin(129,0,"secret")==null&&!r.controller.restoreHistory(r.session,r.session.revision(),entry),"sensitive field invalidates historical preview");
            }
            try(Run r=new Run(store)){r.start();await(r.loadStarted);r.controller.invalidate();r.captureRelease.countDown();r.loadRelease.countDown();r.join();check(snapshot(store).records.size()==1,"invalidated result must not append history");}
        }finally{shutdown(store);delete(root);}
    }
    static void actualBackendParallel()throws Exception {
        try(NextAppContractTest.FirstUse f=new NextAppContractTest.FirstUse()) {
            CountDownLatch captured=new CountDownLatch(1),captureRelease=new CountDownLatch(1),loaded=new CountDownLatch(1),loadRelease=new CountDownLatch(1);
            AtomicReference<Throwable> fixtureFailure=new AtomicReference<>();
            int startsBefore=org.llmasr.minimal.audio.ForegroundRecorder.starts;
            int[] startsAtLoad={0};
            org.llmasr.minimal.audio.ForegroundRecorder.afterStart=()->{captured.countDown();try{await(captureRelease);}catch(Throwable t){fixtureFailure.set(t);throw new AssertionError(t);}};
            f.onLoad=()->{
                startsAtLoad[0]=org.llmasr.minimal.audio.ForegroundRecorder.starts-startsBefore;
                loaded.countDown();try{await(loadRelease);}catch(Throwable t){fixtureFailure.set(t);throw new AssertionError(t);}
            };
            try {
                f.click();f.threaded();long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                // The real gate acknowledges hardware start before the fake recorder's afterStart hook.
                // Either hook may arrive first; leave both release latches closed while observing them.
                while(loaded.getCount()!=0||captured.getCount()!=0){
                    long remaining=deadline-System.nanoTime();if(remaining<=0)break;
                    android.os.Handler.drain();
                    remaining=deadline-System.nanoTime();if(remaining<=0)break;
                    CountDownLatch pending=loaded.getCount()!=0?loaded:captured;
                    pending.await(Math.min(remaining,TimeUnit.MILLISECONDS.toNanos(5)),TimeUnit.NANOSECONDS);
                }
                check(loaded.await(0,TimeUnit.NANOSECONDS),"real backend native load hook did not enter");
                check(captured.await(0,TimeUnit.NANOSECONDS),"real backend capture hook did not enter");
                check(startsAtLoad[0]==1,"real backend requires exactly one hardware start before load: "+startsAtLoad[0]);
                check(f.loads[0]==1&&f.captures[0]==1,"real backend overlapping loads="+f.loads[0]+" captures="+f.captures[0]);
                f.controller.stop();captureRelease.countDown();
                check(f.owner.isBusy()&&!f.owner.submit(()->{}),"real backend early stop cannot release loading owner");
                loadRelease.countDown();f.pumpJoin();
                check(fixtureFailure.get()==null&&f.workerFailure.get()==null&&((ImeSession)field(f.service,"session")).preview().equals("manual preview"),"real backend early stop waits prepare then transcribes");
            }finally{captureRelease.countDown();loadRelease.countDown();f.pumpJoin();org.llmasr.minimal.audio.ForegroundRecorder.afterStart=()->{};}
        }
    }
    static void captureTerminalFaults()throws Exception {
        for(String mode:Arrays.asList("await-interrupt","finish-interrupt","capture-error","prepare-error","both-errors")) {
            CountDownLatch beforeStart=new CountDownLatch(1),allowStart=new CountDownLatch(1),captureEntered=new CountDownLatch(1),allowCapture=new CountDownLatch(1),prepareEntered=new CountDownLatch(1),allowPrepare=new CountDownLatch(1);
            AtomicReference<Thread> worker=new AtomicReference<>();AtomicReference<Throwable> failure=new AtomicReference<>();AtomicReference<RecordingControl> control=new AtomicReference<>();
            AtomicBoolean interrupted=new AtomicBoolean();AtomicInteger cleanups=new AtomicInteger(),inferences=new AtomicInteger();
            Error captureError=new AssertionError("synthetic capture Error"),prepareError=new AssertionError("synthetic prepare Error");
            TaskCoordinator owner=new TaskCoordinator(r->{Thread t=new Thread(()->{try{r.run();}catch(Throwable x){failure.set(x);}finally{interrupted.set(Thread.currentThread().isInterrupted());}},"asr-task-worker");worker.set(t);t.start();});
            ImeController controller=new ImeController(owner,new ImeController.Backend(){
                public void requireModelReady(){}public void qualify(RecordingControl c,ImeController.Preparation p){}
                public void prepare(RecordingControl c,ImeController.Preparation p)throws Exception{prepareEntered.countDown();await(allowPrepare);if(mode.contains("prepare")||mode.equals("both-errors"))throw prepareError;}
                public byte[] capture(RecordingControl c,ImeController.Progress p){throw new AssertionError("gated path");}
                public byte[] captureWithStart(RecordingControl c,ImeController.Progress p,RecordingControl.StartGate gate)throws IOException {
                    control.set(c);beforeStart.countDown();
                    try {await(allowStart);if(!gate.start(()->{}))throw new CancellationException();captureEntered.countDown();await(allowCapture);if(mode.contains("capture")||mode.equals("both-errors"))throw captureError;return new byte[]{1};}
                    catch(RuntimeException|Error x){throw x;}catch(Exception x){throw new AssertionError(x);}finally{c.captureReleased();}
                }
                public String transcribe(RequestContext r,byte[] w,String l){inferences.incrementAndGet();return "must not publish";}
                public void cleanup(RequestContext r){cleanups.incrementAndGet();}
            },()->{});
            try {
                ImeSession session=controller.begin(1,0,"terminal-fault");check(controller.start(session,"Chinese"),"fault transaction admitted");await(beforeStart);
                if(mode.equals("await-interrupt")) {
                    waitBlocked(worker.get(),"awaitStart");worker.get().interrupt();waitCancelled(control.get());
                    check(owner.isBusy()&&cleanups.get()==0&&!owner.submit(()->{}),"awaitStart interrupt retains actual capture owner");allowStart.countDown();
                } else {
                    allowStart.countDown();await(captureEntered);await(prepareEntered);
                    if(mode.equals("finish-interrupt")){allowPrepare.countDown();waitBlocked(worker.get(),"finish");worker.get().interrupt();waitCancelled(control.get());check(owner.isBusy()&&cleanups.get()==0,"finish interrupt retains actual capture owner");}
                    else if(mode.equals("capture-error")){allowCapture.countDown();waitCancelled(control.get());check(owner.isBusy()&&cleanups.get()==0,"capture Error waits actual prepare terminal");allowPrepare.countDown();}
                    else {allowPrepare.countDown();waitCancelled(control.get());check(owner.isBusy()&&cleanups.get()==0,"prepare Error waits actual capture terminal");}
                }
                allowCapture.countDown();allowPrepare.countDown();worker.get().join(5000);
                check(!worker.get().isAlive()&&!owner.isBusy()&&cleanups.get()==1&&inferences.get()==0&&session.preview().isEmpty(),"all terminal faults cleanup once after actual return");
                if(mode.endsWith("interrupt"))check(interrupted.get()&&failure.get()==null,"capture wait interruption flag preserved");
                else check(failure.get()==(mode.equals("capture-error")?captureError:prepareError),"actual worker Error identity propagated externally");
                if(mode.equals("both-errors"))check(Arrays.asList(prepareError.getSuppressed()).contains(captureError),"secondary capture Error suppressed on prepare primary");
            } finally {
                allowStart.countDown();allowCapture.countDown();allowPrepare.countDown();if(worker.get()!=null){worker.get().join(5000);check(!worker.get().isAlive(),"fault finally actual worker exit");}
            }
        }
    }
    static void waitBlocked(Thread worker,String method)throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);boolean observed=false;
        while(!observed&&System.nanoTime()<deadline){for(StackTraceElement frame:worker.getStackTrace())if(frame.getClassName().endsWith(".ImeCapture")&&frame.getMethodName().equals(method))observed=true;Thread.yield();}
        check(observed,"bounded real capture wait reached "+method);
    }
    static void waitCancelled(RecordingControl control)throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(!control.cancelled()&&System.nanoTime()<deadline)Thread.yield();
        check(control.cancelled(),"interrupt Error cancellation observed");
    }
    static ImePanelUi.ImeHistoryUi historyUi(AsrImeService service) {
        return NextAppContractTest.panel(service).getHistory();
    }
    static ImePanelUi.ImeHistoryUi historyUi(NextAppContractTest.ImeFixture f) { return historyUi(f.service); }
    static void open(NextAppContractTest.ImeFixture f) {check(f.key("查看最近50条文字").tap(),"history entry enabled");}
    static void serviceHistory()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("history-fixture").toFile());set(f.graph,"imeHistory",store);
            try {
                store.append("synthetic selectable history");snapshot(store);
                NextAppContractTest.PanelKey enter=f.key("插入换行");NextAppContractTest.PanelKey commit=f.key("输入预览文本");assertHistoryLayout(f,false);
                open(f);assertHistoryLayout(f,true);
                check(historyUi(f).getMessage().contains("正在加载")&&historyUi(f).getCards().isEmpty(),"history loading explicitly waits earlier writes");
                int reads=f.service.connectionReads;enter.invoke();commit.invoke();
                check(f.writes==0&&f.service.connectionReads==reads&&f.original.valid(),"retained hidden voice callbacks cannot read connection or input");
                snapshot(store);android.os.Handler.drain();
                check(historyUi(f).getCards().size()==1,"eligible field projects exactly one card");
                ImePanelUi.ImeHistoryCardUi select=card(f);String before=f.original.preview();
                check(f.writes==0,"history never writes automatically");select.getInsert().invoke();assertHistoryLayout(f,false);
                check(f.writes==1&&f.original.preview().equals(before)&&f.original.valid()&&field(f.service,"session")==f.original,"record confirmation keeps live voice preview");
                check(snapshot(store).records.size()==1,"history UI reuse never appends");
                open(f);snapshot(store);f.service.info.inputType=129;f.service.onStartInputView(f.service.info,false);android.os.Handler.drain();
                check(historyUi(f)==null,"late history snapshot cannot cross sensitive field");
                select.getInsert().invoke();check(f.writes==1&&field(f.service,"session")==null,"old history card cannot commit sensitive field");
                f.service.info.inputType=1;f.service.onStartInputView(f.service.info,false);
                open(f);snapshot(store);f.service.onWindowHidden();android.os.Handler.drain();check(historyUi(f)==null,"hide drops late history callback and text");
            }finally{shutdown(store);}
        }
    }
    static void assertHistoryLayout(NextAppContractTest.ImeFixture f,boolean open) {
        ImePanelUi.ImeVoiceUi voice=NextAppContractTest.voice(f.service);ImePanelUi.ImeHistoryUi history=historyUi(f);
        check((history!=null)==open,"history must project only while open");
        check(voice.getTools().size()==5&&voice.getTools().get(4).getDescription().equals("输入法设置"),"same toolbar preserves rightmost settings");
        check(voice.getTools().get(3).getDescription().equals("查看最近50条文字"),"voice toolbar retains its original entry");
        if(open)check(history.getBack().getIcon()==ImePanelUi.ImeIcon.BACK&&history.getBack().getDescription().equals("返回语音面板")&&
              history.getClear().getIcon()==ImePanelUi.ImeIcon.DELETE_ALL&&history.getClear().getDescription().equals("删除全部历史记录"),"history projects independent Back and clear controls");
    }
    static void historyStates()throws Exception {
        for(boolean floating:new boolean[]{false,true})try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("state-history").toFile());set(f.graph,"imeHistory",store);
            try {
                if(floating)floatPanel(f);
                ImePanelGeometry geometry=(ImePanelGeometry)field(f.service,"panelGeometry");
                String before=geometry.snapshot();ImeSession expected=(ImeSession)field(f.service,"session");
                openCards(f,store);assertHistoryLayout(f,true);
                check(historyUi(f).getCards().isEmpty()&&"暂无文字历史".equals(historyUi(f).getMessage())&&!historyClear(f).isEnabled(),"empty history is explicit and cannot be cleared");
                historyBack(f).tap();assertHistoryLayout(f,false);
                check(geometry.snapshot().equals(before)&&field(f.service,"session")==expected&&expected.valid(),"history back preserves mode dimensions and live session");
                String longText=String.join("",Collections.nCopies(500,"合成长记录·"));store.append(longText);snapshot(store);openCards(f,store);
                check(card(f).getEntry().originalText.equals(longText),"history projects complete long text");
                card(f).getMore().invoke();menuOption(f,"删除").run();snapshot(store);android.os.Handler.drain();check(snapshot(store).records.isEmpty(),"history row delete persists");
                historyBack(f).tap();store.append("clear me");snapshot(store);open(f);
                check(!historyClear(f).isEnabled(),"clear disabled while loading");
                snapshot(store);android.os.Handler.drain();check(historyClear(f).tap(),"ready history allows delete-all");
                check(!historyClear(f).isEnabled(),"clear disabled until persistence finishes");
                snapshot(store);android.os.Handler.drain();check(snapshot(store).records.isEmpty()&&!historyClear(f).isEnabled(),"clear persists and stays disabled when empty");
                historyBack(f).tap();shutdown(store);open(f);assertHistoryLayout(f,true);
                check(historyUi(f).getCards().isEmpty()&&historyUi(f).getMessage().contains("历史繁忙")&&!historyClear(f).isEnabled(),"queue rejection distinct and clear disabled");
                historyBack(f).tap();check(expected.valid()&&f.writes==0,"error return retains original preview without input");
            }finally{shutdown(store);}
        }
    }
    static void floatPanel(NextAppContractTest.ImeFixture f) {
        f.root.width=800;f.root.height=600;f.service.getWindow().getWindow().decor.width=900;f.service.getWindow().getWindow().decor.height=700;
        f.key("悬浮输入法").tap();android.os.Handler.drain();f.root.dispatchLayout();
        f.root.measure(android.view.View.MeasureSpec.makeMeasureSpec(800,1073741824),android.view.View.MeasureSpec.makeMeasureSpec(600,1073741824));
        f.root.dispatchLayout();f.root.dispatchLayout();
    }
    static NextAppContractTest.PanelKey historyBack(NextAppContractTest.ImeFixture f) {return new NextAppContractTest.PanelKey(historyUi(f).getBack());}
    static NextAppContractTest.PanelKey historyClear(NextAppContractTest.ImeFixture f) {return new NextAppContractTest.PanelKey(historyUi(f).getClear());}
    static ImePanelUi.ImeHistoryCardUi card(NextAppContractTest.ImeFixture f) {return historyUi(f).getCards().get(0);}
    static Runnable menuOption(NextAppContractTest.ImeFixture f,String label) {
        for(kotlin.Pair<String,kotlin.jvm.functions.Function0<kotlin.Unit>> option:historyUi(f).getMenu().getOptions()) {
            if(label.equals(option.getFirst()))return option.getSecond()::invoke;
        }
        throw new AssertionError("missing history menu option: "+label);
    }
    static void openCards(NextAppContractTest.ImeFixture f,ImeHistoryStore store)throws Exception {open(f);snapshot(store);android.os.Handler.drain();}
    static void cardsPolicy()throws Exception {
        for(String mode:Arrays.asList("delete","menu-delete","copy","copy-fail","menu-cancel","stale-session","stale-generation","stale-revision","connection","getter-renew","false","throw","getter-throw","worker","back")) {
            try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
                ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("card-policy").toFile());set(f.graph,"imeHistory",store);
                try {
                    for(int n=0;n<3;n++)store.append("card policy "+n);snapshot(store);openCards(f,store);
                    String preview=f.original.preview();ImeHistory original=card(f).getEntry();
                    AtomicInteger writes=new AtomicInteger();f.service.connection=(t,n)->{writes.incrementAndGet();check(t.toString().equals(original.originalText),"card must commit selected record only");if(mode.equals("throw"))throw new IllegalStateException();return !mode.equals("false");};
                    if(!mode.equals("connection")){historyBack(f).tap();openCards(f,store);}
                    ImePanelUi.ImeHistoryCardUi c=card(f);int reads=f.service.connectionReads;
                    if(mode.equals("delete")) {
                        c.getRemove().invoke();c.getInsert().invoke();snapshot(store);android.os.Handler.drain();
                        check(snapshot(store).records.size()==2&&snapshot(store).records.stream().noneMatch(r->r.id.equals(original.id)),"card removal uses stable selected ID");
                        check(writes.get()==0,"retained insert cannot input after card removal");
                    } else if(Arrays.asList("menu-delete","copy","copy-fail","menu-cancel","back").contains(mode)) {
                        android.content.ClipboardManager.writes=0;android.content.ClipboardManager.last=null;android.content.ClipboardManager.fail=mode.equals("copy-fail");
                        c.getMore().invoke();c.getInsert().invoke();check(writes.get()==0,"open menu must not trigger card commit");
                        if(mode.startsWith("copy")) {
                            Runnable copy=menuOption(f,"复制");copy.run();copy.run();
                            check(android.content.ClipboardManager.writes==(mode.equals("copy-fail")?0:1),"copy only explicit write and safe failure");
                            if(!mode.equals("copy-fail"))check(android.content.ClipboardManager.last.text.toString().equals(original.originalText)&&android.content.ClipboardManager.last.description.extras.sensitive,"clipboard write marked sensitive with selected text");
                        } else if(mode.equals("menu-cancel"))menuOption(f,"取消").run();
                        else if(mode.equals("back")) {check(f.service.onKeyDown(4,new android.view.KeyEvent())&&f.service.onKeyUp(4,new android.view.KeyEvent()),"Back consumes open menu");check(historyUi(f)!=null&&historyUi(f).getMenu()==null,"first Back returns to cards");check(f.service.onKeyDown(4,new android.view.KeyEvent())&&f.service.onKeyUp(4,new android.view.KeyEvent()),"second Back consumed");check(historyUi(f)==null,"second Back restores voice");}
                        else {Runnable delete=menuOption(f,"删除");delete.run();delete.run();snapshot(store);android.os.Handler.drain();check(snapshot(store).records.size()==2,"menu delete admitted once");}
                        check(writes.get()==0,"menu operations never input");
                    } else {
                        if(mode.equals("stale-session"))f.service.onStartInputView(f.service.info,false);
                        if(mode.equals("stale-generation"))f.service.onCreateInputView();
                        if(mode.equals("stale-revision"))f.controller.restoreHistory(f.original,f.original.revision(),original);
                        if(mode.equals("getter-renew"))f.service.connectionEvent=()->f.service.onStartInputView(f.service.info,false);
                        if(mode.equals("getter-throw"))f.service.connectionFailure=new IllegalStateException();
                        if(mode.equals("worker")) {AtomicReference<Throwable> failure=new AtomicReference<>();Thread t=new Thread(()->{try{c.getInsert().invoke();}catch(Throwable e){failure.set(e);}});t.start();t.join(5000);check(!t.isAlive()&&failure.get()==null,"worker callback safely rejected");}
                        else {c.getInsert().invoke();c.getInsert().invoke();}
                        check(writes.get()==(mode.equals("false")||mode.equals("throw")?1:0),"stale or failed card action never retries: "+mode);
                        if(Arrays.asList("stale-session","stale-generation","stale-revision","worker").contains(mode))check(f.service.connectionReads==reads,"stale card must fail before connection getter: "+mode);
                    }
                    if(!Arrays.asList("stale-session","stale-revision","getter-renew").contains(mode))check(f.original.preview().equals(preview),"history action preserves live voice preview");
                }finally{android.content.ClipboardManager.fail=false;shutdown(store);}
            }
        }
        cardsDeletePending();cardsDeleteFailure();
    }
    static void historyPopover()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("history-menu").toFile());set(f.graph,"imeHistory",store);
            try {
                store.append("selected");snapshot(store);openCards(f,store);
                ImePanelUi.ImeHistoryCardUi anchor=card(f);long version=historyUi(f).getBodyVersion();anchor.getMore().invoke();
                ImePanelUi.ImeHistoryMenuUi old=historyUi(f).getMenu();Runnable edit=menuOption(f,"编辑");
                check(old.getEntryId().equals(anchor.getEntry().id)&&historyUi(f).getBodyVersion()==version&&card(f)==anchor,"history actions must open a menu without replacing rows");
                check(old.getOptions().stream().map(k->k.getFirst()).collect(java.util.stream.Collectors.toList())
                    .equals(Arrays.asList("复制","编辑","删除","取消")),"history menu projects exact textual options");
                old.getDismiss().invoke();check(historyUi(f).getMenu()==null&&card(f)!=anchor,"outside dismiss renews actionable cards");
                card(f).getMore().invoke();ImePanelUi.ImeHistoryMenuUi next=historyUi(f).getMenu();old.getDismiss().invoke();edit.run();
                check(historyUi(f).getMenu()==next&&f.service.activityCalls==0&&f.writes==0,"late menu callbacks cannot act on or close the new menu");
                Runnable fresh=menuOption(f,"编辑");fresh.run();fresh.run();
                check(historyUi(f)==null&&f.service.activityCalls==1&&f.writes==0,"menu edit launches once without committing input");
                f.service.onStartInputView(f.service.info,false);openCards(f,store);card(f).getMore().invoke();
                f.service.onWindowHidden();check(historyUi(f)==null,"hiding IME dismisses the menu and drops history");
            }finally{org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS.clear();shutdown(store);}
        }
    }
    static void cardsDeletePending()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            Path dir=f.graphRoot.resolve("pending-delete");ImeHistoryStore store=new ImeHistoryStore(()->dir.toFile());set(f.graph,"imeHistory",store);
            CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AtomicReference<Throwable> failure=new AtomicReference<>();
            try {
                store.append("stable first");store.append("stable selected");snapshot(store);openCards(f,store);ImePanelUi.ImeHistoryCardUi c=card(f);String id=c.getEntry().id;
                ((ThreadPoolExecutor)field(store,"io")).execute(()->{entered.countDown();try{await(release);}catch(Throwable t){failure.set(t);}});await(entered);
                c.getMore().invoke();menuOption(f,"删除").run();
                check(card(f).getEntry().id.equals(id)&&card(f).getEntry().originalText.equals("stable selected")&&!card(f).getEnabled()&&!historyClear(f).isEnabled(),"pending delete retains inert card until async success and disables clear");
                c.getInsert().invoke();card(f).getInsert().invoke();check(f.writes==0,"pending mutation invalidates retained card input");
                release.countDown();snapshot(store);android.os.Handler.drain();check(failure.get()==null&&snapshot(store).records.size()==1,"pending worker completes and deletion publishes once");
                shutdown(store);ImeHistoryStore cold=new ImeHistoryStore(()->dir.toFile());
                try{check(snapshot(cold).records.size()==1&&snapshot(cold).records.stream().noneMatch(r->r.id.equals(id)),"cold store preserves stable-id deletion");}finally{shutdown(cold);}
            }finally{release.countDown();shutdown(store);}
        }
    }
    static void cardsDeleteFailure()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            Path dir=f.graphRoot.resolve("delete-failure");ImeHistoryStore seed=new ImeHistoryStore(()->dir.toFile());seed.append("preserved authority");snapshot(seed);shutdown(seed);
            ImeHistoryStore.FileAccess actual=(ImeHistoryStore.FileAccess)field(seed,"files");
            ImeHistoryStore store=new ImeHistoryStore(()->dir.toFile(),new ImeHistoryStore.FileAccess(){public String identity(Path p)throws IOException{return actual.identity(p);}public void replace(Path a,Path b)throws IOException{throw new IOException("controlled failure");}});set(f.graph,"imeHistory",store);
            try {
                byte[] before=Files.readAllBytes(dir.resolve("ime-history-v1.bin"));openCards(f,store);card(f).getMore().invoke();
                menuOption(f,"删除").run();snapshot(store);android.os.Handler.drain();
                check(historyUi(f).getCards().isEmpty()&&historyUi(f).getMessage().contains("保存失败"),"delete failure cannot present deleted success");
                check(Arrays.equals(before,Files.readAllBytes(dir.resolve("ime-history-v1.bin")))&&f.writes==0,"failed delete preserves authority and never inputs");
            }finally{shutdown(store);}
        }
    }

    static void editingPolicy()throws Exception { editingStore();editingDraft();editingActivity();editorKeyboard();modalConfirm();reviewTarget("r1"); }
    static void editingStore()throws Exception {
        Path root=Files.createTempDirectory("ime-edit-store-");ImeHistoryStore store=new ImeHistoryStore(()->root.toFile());
        try {
            store.append("original old");store.append("newer unchanged");ImeHistoryStore.Snapshot initial=snapshot(store);ImeHistory old=initial.records.get(1);
            AtomicReference<ImeHistoryStore.Snapshot> result=new AtomicReference<>();CountDownLatch done=new CountDownLatch(1);
            check(store.update(old,"edited local",s->{result.set(s);done.countDown();}),"edit queued");await(done);
            ImeHistory edited=result.get().records.get(1);
            check(edited.id.equals(old.id)&&edited.createdAt==old.createdAt&&edited.originalText.equals("edited local")&&result.get().records.get(0).id.equals(initial.records.get(0).id),"history edit preserves stable id timestamp and order");
            byte[] bytes=Files.readAllBytes(root.resolve("ime-history-v1.bin"));
            for(String text:Arrays.asList("",String.join("",Collections.nCopies(11000,"字")),"\ud800")) {
                CountDownLatch rejected=new CountDownLatch(1);store.update(edited,text,s->{result.set(s);rejected.countDown();});await(rejected);
                check(result.get().available&&result.get().failure==ImeHistoryStore.Failure.VALIDATION&&Arrays.equals(bytes,Files.readAllBytes(root.resolve("ime-history-v1.bin"))),"invalid edit preserves previous authority");
            }
            CountDownLatch stale=new CountDownLatch(1);store.update(old,"stale overwrite",s->{result.set(s);stale.countDown();});await(stale);
            check(result.get().failure==ImeHistoryStore.Failure.CONFLICT&&Arrays.equals(bytes,Files.readAllBytes(root.resolve("ime-history-v1.bin"))),"stale old-value edit refused without rewrite");
            shutdown(store);ImeHistoryStore cold=new ImeHistoryStore(()->root.toFile());
            try{check(snapshot(cold).records.get(1).originalText.equals("edited local"),"cold store restores edited v1 bytes");CountDownLatch deleted=new CountDownLatch(1);cold.delete(edited.id,s->deleted.countDown());await(deleted);CountDownLatch missing=new CountDownLatch(1);cold.update(edited,"missing",s->{result.set(s);missing.countDown();});await(missing);check(result.get().failure==ImeHistoryStore.Failure.CONFLICT,"deleted id cannot be resurrected by editor");}finally{shutdown(cold);}
        }finally{shutdown(store);delete(root);}
        Path fault=Files.createTempDirectory("ime-edit-fault-");ImeHistoryStore seed=new ImeHistoryStore(()->fault.toFile());seed.append("edit fault original");ImeHistory original=snapshot(seed).records.get(0);shutdown(seed);
        ImeHistoryStore.FileAccess files=(ImeHistoryStore.FileAccess)field(seed,"files");ImeHistoryStore failed=new ImeHistoryStore(()->fault.toFile(),new ImeHistoryStore.FileAccess(){public String identity(Path p)throws IOException{return files.identity(p);}public void replace(Path a,Path b)throws IOException{throw new IOException("controlled edit failure");}});
        try{byte[] before=Files.readAllBytes(fault.resolve("ime-history-v1.bin"));CountDownLatch done=new CountDownLatch(1);AtomicReference<ImeHistoryStore.Snapshot> result=new AtomicReference<>();failed.update(original,"not persisted",s->{result.set(s);done.countDown();});await(done);check(!result.get().available&&result.get().failure==ImeHistoryStore.Failure.WRITE&&Arrays.equals(before,Files.readAllBytes(fault.resolve("ime-history-v1.bin"))),"failed edit publish preserves prior file bytes");}finally{shutdown(failed);delete(fault);}
    }
    static void editingDraft()throws Exception {
        java.util.concurrent.atomic.AtomicLong clock=new java.util.concurrent.atomic.AtomicLong(1);
        org.llmasr.minimal.platform.ImeTextEditDraft draft=new org.llmasr.minimal.platform.ImeTextEditDraft(clock::get);Object owner=new Object(),other=new Object();AtomicInteger callbacks=new AtomicInteger();
        draft.begin("synthetic preview",false,null);org.llmasr.minimal.platform.ImeTextEditDraft.Ticket ticket=draft.claim(owner);
        check(ticket!=null&&draft.claim(other)==null&&!draft.save(ticket,other,"foreign",(s,m)->callbacks.incrementAndGet()),"draft claim requires exact single Activity owner");
        check(draft.save(ticket,owner,"edited preview",(s,m)->callbacks.incrementAndGet())&&draft.pending()&&callbacks.get()==1,"preview editor save only makes pending draft");
        check(!draft.save(ticket,owner,"duplicate",(s,m)->callbacks.incrementAndGet()),"retained editor save cannot run twice");
        check(draft.adopt().equals("edited preview")&&draft.adopt()==null,"pending adoption one shot");
        draft.begin("expires",false,null);ticket=draft.claim(owner);clock.addAndGet(org.llmasr.minimal.platform.ImeTextEditDraft.LIFETIME_MS);
        check(!draft.valid(ticket,owner)&&!draft.save(ticket,owner,"late",(s,m)->callbacks.incrementAndGet()),"expired editor has no save authority");
        draft.begin("cancel",false,null);ticket=draft.claim(owner);draft.cancel(ticket,owner);check(!draft.valid(ticket,owner),"cancel revokes retained editor callback");
        draft.begin("screen lock",false,null);ticket=draft.claim(owner);draft.watch(new android.content.Context());check(android.content.Context.receiver!=null,"draft registers process-only screen-off revocation");android.content.Context.receiver.onReceive(new android.content.Context(),new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF));check(!draft.valid(ticket,owner)&&android.content.Context.receiver==null,"screen off revokes draft without depending on Service lifecycle");
        AtomicReference<org.llmasr.minimal.platform.ImeTextEditDraft.Result> late=new AtomicReference<>();draft.begin("history",true,(t,r)->{late.set(r);return true;});ticket=draft.claim(owner);draft.save(ticket,owner,"updated",(s,m)->callbacks.incrementAndGet());draft.clear();late.get().complete(true,"ok");check(callbacks.get()==1,"late history completion cannot revive cancelled editor");
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeSession session=f.original;long revision=session.revision();
            check(f.controller.editPreview(session,revision,"adopted temporary")&&f.writes==0&&session.preview().equals("adopted temporary"),"preview edit changes only temporary preview");
            check(!f.controller.editPreview(session,revision,"old callback"),"old preview revision cannot overwrite edit");
            org.llmasr.minimal.platform.ImeTextEditDraft drafts=org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS;drafts.begin("local",false,null);Object activity=new Object();org.llmasr.minimal.platform.ImeTextEditDraft.Ticket t=drafts.claim(activity);drafts.save(t,activity,"pending adopted",(s,m)->{});
            Method render=AsrImeService.class.getDeclaredMethod("render");render.setAccessible(true);render.invoke(f.service);
            NextAppContractTest.PanelKey load=f.key("载入草稿");
            load.tap();check(session.preview().equals("adopted temporary")&&drafts.pending()&&f.writes==0,"nonempty preview requires second explicit replace confirmation");
            load.invoke();check(session.preview().equals("adopted temporary")&&drafts.pending(),"first-stage retained callback cannot authorize replacement");
            f.key("确认替换预览").tap();check(session.preview().equals("pending adopted")&&!drafts.pending()&&f.writes==0,"explicit pending adoption never commits host");
            load.invoke();check(session.preview().equals("pending adopted")&&f.writes==0,"old adoption callback cannot reapply or input");
            f.service.info.inputType=129;f.service.onStartInputView(f.service.info,false);check(f.key("载入草稿")==null,"sensitive fields never offer pending draft action");drafts.clear();
        }
    }
    static void lifecycle(Object o,String name)throws Exception {Class<?> c=o.getClass();while(c!=null){try{Method m=c.getDeclaredMethod(name);m.setAccessible(true);m.invoke(o);return;}catch(NoSuchMethodException absent){c=c.getSuperclass();}}throw new AssertionError("missing lifecycle "+name);}
    static ImeTextEditActivity localEditor()throws Exception {
        return localEditor(false,null);
    }
    static ImeTextEditActivity localEditor(boolean history, org.llmasr.minimal.platform.ImeTextEditDraft.Save save)throws Exception {
        org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS.begin("review local",history,save);ImeTextEditActivity a=new ImeTextEditActivity();Method m=ImeTextEditActivity.class.getDeclaredMethod("onCreate",android.os.Bundle.class);m.setAccessible(true);m.invoke(a,new Object[]{null});lifecycle(a,"onResume");android.os.Handler.pending.remove((Runnable)field(a,"timeout"));return a;
    }
    static android.widget.Button editorAction(ImeTextEditActivity a,String label) {
        android.widget.ScrollView host=(android.widget.ScrollView)a.content;
        android.widget.LinearLayout root=(android.widget.LinearLayout)host.getChildAt(host.getChildCount()-1);
        for(android.view.View v:root.children)if(v instanceof android.widget.Button && label.contentEquals(((android.widget.Button)v).getText()))return (android.widget.Button)v;
        throw new AssertionError("editor projection missing action: " + label);
    }
    static List<String> editorActions(ImeTextEditActivity a) {
        android.widget.ScrollView host=(android.widget.ScrollView)a.content;
        android.widget.LinearLayout root=(android.widget.LinearLayout)host.getChildAt(host.getChildCount()-1);
        List<String> labels=new ArrayList<>();
        for(android.view.View v:root.children)if(v instanceof android.widget.Button)labels.add(((android.widget.Button)v).getText().toString());
        return labels;
    }
    static void editorColors(ImeTextEditActivity owner, android.widget.EditText editor) throws Exception {
        Method style=ImeTextEditActivity.class.getDeclaredMethod("colorEditor",android.widget.EditText.class,int.class);style.setAccessible(true);
        String text=editor.getText().toString();int cursor=editor.selection;
        for(int onSurface:new int[]{0xff1b1b1f,0xffe4e2e7}) {
            style.invoke(null,editor,onSurface);
            check(editor.textColor==onSurface&&editor.hintColor==onSurface&&editor.caret.color==onSurface&&editor.caret.width>=2
                && editor.highlightColor==((onSurface&0xffffff)|0x42000000),"native editor follows light and dark onSurface, caret and selection tint");
            check(text.contentEquals(editor.getText())&&editor.selection==cursor&&field(owner,"editor")==editor,"tint retains native editable identity, text and cursor");
        }
    }
    static void editorKeyboard()throws Exception {
        org.llmasr.minimal.platform.ImeTextEditDraft drafts=org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS;
        android.view.inputmethod.InputMethodSubtype typing=new android.view.inputmethod.InputMethodSubtype("keyboard",false);
        android.view.inputmethod.InputMethodSubtype voice=new android.view.inputmethod.InputMethodSubtype("voice",true);
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeTextEditActivity a=localEditor();android.widget.EditText edit=(android.widget.EditText)field(a,"editor");
            check(edit.focusRequests==1&&edit.selection==edit.length(),"modal editor must autofocus with the cursor at the end");
            editorColors(a,edit);
            check((a.getWindow().addedFlags&8192)!=0,"modal editor retains secure window");
            check(a.getWindow().background instanceof android.graphics.drawable.ColorDrawable &&
                ((android.graphics.drawable.ColorDrawable)a.getWindow().background).color==0 &&
                (a.getWindow().clearedFlags&2)!=0&&!a.finishOnTouchOutside,"modal window is transparent and outside taps cannot save");
            a.onWindowFocusChanged(false);check(a.keyboardManager.shows==0,"keyboard cannot show before window focus");
            a.onWindowFocusChanged(true);a.onWindowFocusChanged(false);android.os.Handler.drain();
            check(a.keyboardManager.shows==0,"losing focus revokes queued keyboard request");
            a.onWindowFocusChanged(true);a.onWindowFocusChanged(true);android.os.Handler.drain();
            check(a.keyboardManager.restarts==1&&a.keyboardManager.shows==1&&a.keyboardManager.shown==edit&&a.keyboardManager.restarted==edit,"focused modal requests soft keyboard once for its own editor");
            android.view.inputmethod.EditorInfo info=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(info);
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("self","org.llmasr.minimal",1,typing));
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("voice","other.voice",1,voice));
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("user","other.user",0,typing));
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("system","other.system",1,voice,typing));
            f.service.info=info;f.service.onStartInput(info,true);f.service.info=new android.view.inputmethod.EditorInfo();android.os.Handler.drain();
            check(f.service.previousCalls==0&&f.service.keyboardSwitches==0,"deferred switch cannot affect a newer editor");
            android.view.inputmethod.InputConnection connection=f.service.connection;
            f.service.info=info;f.service.connection=null;f.service.onStartInput(info,true);android.os.Handler.drain();
            check(f.service.previousCalls==0&&f.service.keyboardSwitches==0,"modal without a bound connection cannot switch input methods");
            f.service.connection=connection;f.service.onStartInput(info,true);
            f.service.connection=(text,cursor)->{throw new AssertionError("no automatic input");};android.os.Handler.drain();
            check(f.service.previousCalls==0&&f.service.keyboardSwitches==0,"same EditorInfo with a replaced connection cannot switch input methods");
            f.service.connection=connection;
            f.service.info=info;f.service.onStartInput(info,true);f.service.onStartInputView(info,true);android.os.Handler.drain();
            check(f.service.previousCalls==1&&f.service.keyboardSwitches==0,"owned modal prefers the previous input method exactly once");
            android.view.inputmethod.EditorInfo restart=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(restart);
            f.service.info=restart;f.service.onStartInput(restart,true);android.os.Handler.drain();
            check(f.service.previousCalls==1&&f.service.keyboardSwitches==0&&field(f.service,"session")==null&&f.writes==0,"restart cannot re-switch or authorize host input");
            lifecycle(a,"onDestroy");
            f.service.previousResult=false;
            ImeTextEditActivity fallback=localEditor();android.widget.EditText freshEdit=(android.widget.EditText)field(fallback,"editor");
            info=new android.view.inputmethod.EditorInfo();freshEdit.onCreateInputConnection(info);
            f.service.info=info;f.service.onStartInput(info,false);f.service.onStartInputView(info,false);android.os.Handler.drain();
            check(f.service.previousCalls==2&&f.service.keyboardSwitches==1&&"system".equals(f.service.keyboardId)&&f.service.keyboardSubtype==typing,
                "rejected previous falls back once to enabled system typing keyboard");
            lifecycle(fallback,"onDestroy");
            f.service.manager.enabled.clear();
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("voice","other.voice",1,voice));
            a=localEditor();edit=(android.widget.EditText)field(a,"editor");info=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(info);
            f.service.info=info;f.service.onStartInput(info,false);android.os.Handler.drain();
            check(f.service.previousCalls==3&&f.service.keyboardSwitches==1&&f.service.manager.calls==0,"no typing fallback cannot select voice or open a picker");
            lifecycle(a,"onDestroy");
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("system","other.system",1,typing));
            a=localEditor();edit=(android.widget.EditText)field(a,"editor");info=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(info);
            f.service.info=info;f.service.event=()->f.service.connection=(text,cursor)->true;
            f.service.onStartInput(info,false);android.os.Handler.drain();
            check(f.service.previousCalls==4&&f.service.keyboardSwitches==1,"previous rejection after connection replacement cannot switch a fallback");
            lifecycle(a,"onDestroy");
        }finally{drafts.clear();android.os.Handler.pending.clear();}
    }
    static void freshEditorBoundary(String boundary)throws Exception {
        org.llmasr.minimal.platform.ImeTextEditDraft drafts=org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS;
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeTextEditActivity a=localEditor();android.widget.EditText edit=(android.widget.EditText)field(a,"editor");android.view.inputmethod.EditorInfo first=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(first);
            if(boundary.equals("detached"))edit.attached=false;
            if(boundary.equals("unfocused"))edit.focused=false;
            if(boundary.equals("window"))edit.windowFocused=false;
            if(boundary.equals("expired"))set(drafts,"deadline",0L);
            if(boundary.equals("old-source")){drafts.begin("different source",false,null);drafts.claim(new Object());}
            android.view.inputmethod.EditorInfo next=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(next);
            f.service.info=next;f.service.onStartInput(next,true);f.service.onStartInputView(next,true);
            check(!drafts.ownsEditor(next)&&!drafts.pending()&&field(f.service,"session")==null&&f.writes==0,"fresh invalid own editor cannot exempt source: "+boundary);
            lifecycle(a,"onDestroy");
        }finally{drafts.clear();android.os.Handler.pending.clear();}
    }
    static void reviewTarget(String mode)throws Exception {
        org.llmasr.minimal.platform.ImeTextEditDraft drafts=org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS;
        try {
            if(mode.equals("r1")) {
                try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
                    ImeTextEditActivity a=localEditor();android.widget.EditText edit=(android.widget.EditText)field(a,"editor");android.view.inputmethod.EditorInfo info=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(info);
                    f.service.info=info;f.service.onStartInput(info,false);f.service.onStartInputView(info,false);
                    check(drafts.active((org.llmasr.minimal.platform.ImeTextEditDraft.Ticket)field(a,"ticket"),a),"R1 own no-learn editor must preserve live editing ticket");
                    check(field(f.service,"session")==null&&f.writes==0&&f.key("载入草稿")==null,"own editor never grants host session or adoption");
                    editorAction(a,"确认").performClick();check(a.isFinishing(),"confirm closes source editor");
                    edit.windowFocused=false;edit.focused=false; // Android may revoke focus before delivering the teardown callbacks.
                    check(!drafts.ownsEditor(info)&&drafts.pending(),"defocused no-learn source still has confirmed pending draft");
                    f.service.onFinishInputView(true);f.service.onFinishInput();f.service.onWindowHidden();android.os.Handler.drain();
                    check(drafts.pending(),"defocused modal teardown must not clear a confirmed draft");
                    check(field(f.service,"session")==null&&f.writes==0,"teardown never authorizes a host session");
                    android.view.inputmethod.EditorInfo forged=new android.view.inputmethod.EditorInfo();forged.packageName=info.packageName;forged.imeOptions=info.imeOptions;f.service.info=forged;f.service.onStartInputView(forged,false);
                    check(!drafts.active((org.llmasr.minimal.platform.ImeTextEditDraft.Ticket)field(a,"ticket"),a)&&!drafts.pending(),"same package sensitive spoof clears ticket");
                    drafts.begin("new ticket",false,null);Object newOwner=new Object();org.llmasr.minimal.platform.ImeTextEditDraft.Ticket fresh=drafts.claim(newOwner);f.service.info=info;f.service.onStartInputView(info,false);check(!drafts.valid(fresh,newOwner),"stale own EditorInfo cannot exempt later ticket");
                    lifecycle(a,"onDestroy");
                }
                // Each boundary owns its own graph; begin only after the outer fixture closes.
                for(String boundary:Arrays.asList("detached","unfocused","window","expired","old-source"))freshEditorBoundary(boundary);
                java.util.concurrent.atomic.AtomicLong clock=new java.util.concurrent.atomic.AtomicLong(1);org.llmasr.minimal.platform.ImeTextEditDraft local=new org.llmasr.minimal.platform.ImeTextEditDraft(clock::get);
                local.begin("owned",true,(text,result)->true);Object owner=new Object();org.llmasr.minimal.platform.ImeTextEditDraft.Ticket t=local.claim(owner);android.view.View originalView=new android.view.View(new android.content.Context());android.view.inputmethod.EditorInfo start=new android.view.inputmethod.EditorInfo();start.packageName="org.llmasr.minimal";local.stampEditor(t,owner,originalView,start);local.save(t,owner,"saving",(ok,message)->{});android.view.inputmethod.EditorInfo during=new android.view.inputmethod.EditorInfo();during.packageName=start.packageName;local.stampEditor(t,owner,originalView,during);check(local.ownsEditor(during),"exact current saving ticket may restamp fresh own Info");
                android.view.inputmethod.EditorInfo wrongView=new android.view.inputmethod.EditorInfo();wrongView.packageName=start.packageName;local.stampEditor(t,owner,new android.view.View(new android.content.Context()),wrongView);check(!local.ownsEditor(wrongView),"same owner cannot stamp different editor view");local.clear();
            } else if(mode.equals("r3")) {
                ImeTextEditActivity a=localEditor();
                check(editorActions(a).equals(Arrays.asList("确认","取消")),"modal has only Confirm and Cancel buttons");
                editorAction(a,"取消").performClick();check(a.isFinishing()&&!drafts.pending(),"Cancel closes and revokes the draft");lifecycle(a,"onDestroy");
                ImeTextEditActivity saved=localEditor();editorAction(saved,"确认").performClick();
                check(saved.isFinishing()&&drafts.pending(),"one successful Confirm closes the modal and retains pending draft");
                saved.onBackPressed();lifecycle(saved,"onPause");lifecycle(saved,"onDestroy");
                check(drafts.adopt().equals("review local"),"post-finish Back and lifecycle cannot discard confirmed pending");
                ImeTextEditActivity old=localEditor();editorAction(old,"取消").performClick();
                drafts.begin("new pending",false,null);Object owner=new Object();org.llmasr.minimal.platform.ImeTextEditDraft.Ticket t=drafts.claim(owner);
                drafts.save(t,owner,"new saved",(ok,msg)->{});old.onBackPressed();lifecycle(old,"onDestroy");
                check(drafts.pending()&&drafts.adopt().equals("new saved"),"old Activity cannot cancel newer owner pending");
            } else if(mode.equals("r4")) {
                ImeTextEditActivity a=localEditor();lifecycle(a,"onPause");lifecycle(a,"onStop");
                check(a.isFinishing()&&!drafts.active((org.llmasr.minimal.platform.ImeTextEditDraft.Ticket)field(a,"ticket"),a),"ordinary stop must revoke editor");lifecycle(a,"onDestroy");
            } else try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
                ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("review-policy").toFile());set(f.graph,"imeHistory",store);
                try {
                    store.append("review selected");snapshot(store);openCards(f,store);ImePanelUi.ImeHistoryCardUi c=card(f);kotlin.jvm.functions.Function0<kotlin.Unit> old=c.getInsert();
                    if(mode.equals("r2")){
                        byte[] before=Files.readAllBytes(f.graphRoot.resolve("review-policy/ime-history-v1.bin"));android.app.KeyguardManager.locked=true;old.invoke();check(f.writes==0,"R2 locked retained history click must not input");
                        android.app.KeyguardManager.locked=false;c.getMore().invoke();
                        List<Runnable> actions=Arrays.asList(menuOption(f,"复制"),menuOption(f,"删除"),menuOption(f,"编辑"));
                        int copied=android.content.ClipboardManager.writes;android.app.KeyguardManager.locked=true;
                        actions.forEach(Runnable::run);
                        snapshot(store);check(android.content.ClipboardManager.writes==copied&&Arrays.equals(before,Files.readAllBytes(f.graphRoot.resolve("review-policy/ime-history-v1.bin")))&&f.writes==0&&f.service.activityCalls==0,"locked menu actions cannot copy mutate or launch edit");
                        android.app.KeyguardManager.locked=false;f.service.onStartInputView(f.service.info,false);openCards(f,store);f.service.connectionEvent=()->android.app.KeyguardManager.locked=true;card(f).getInsert().invoke();check(f.writes==0,"lock during connection getter cannot cross final commit boundary");f.service.connectionEvent=()->{};
                        android.app.KeyguardManager.locked=false;f.service.onStartInputView(f.service.info,false);open(f);snapshot(store);android.app.KeyguardManager.locked=true;android.os.Handler.drain();check(historyUi(f).getCards().isEmpty()&&historyUi(f).getMessage().contains("正在加载"),"locked async callback cannot publish history body");
                        android.app.KeyguardManager.locked=false;f.service.onStartInputView(f.service.info,false);int reads=f.service.connectionReads;NextAppContractTest.PanelKey entry=f.key("查看最近50条文字");android.app.KeyguardManager.locked=true;entry.invoke();check(historyUi(f)==null&&f.service.connectionReads==reads,"locked history entry rejects before connection read");
                    } else {
                        c.getMore().invoke();menuOption(f,"取消").run();old.invoke();check(f.writes==0,"menu cancellation must reject old retained click");
                        card(f).getInsert().invoke();check(f.writes==1,"R5 new non-touch click after menu cancel must work");
                        old.invoke();check(f.writes==1,"old gesture tail cannot input after new non-touch authorization");}
                }finally{android.app.KeyguardManager.locked=false;shutdown(store);}
            }
        }finally{drafts.clear();android.os.Handler.pending.clear();}
    }
    static void editingActivity()throws Exception {
        org.llmasr.minimal.platform.ImeTextEditDraft drafts=org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS;
        for(String mode:Arrays.asList("save","cancel","recreate","pause","lock")) {
            drafts.clear();drafts.begin("activity local original",false,null);ImeTextEditActivity a=new ImeTextEditActivity();
            Method create=ImeTextEditActivity.class.getDeclaredMethod("onCreate",android.os.Bundle.class);create.setAccessible(true);create.invoke(a,mode.equals("recreate")?new android.os.Bundle():null);
            Method resume=ImeTextEditActivity.class.getDeclaredMethod("onResume");resume.setAccessible(true);resume.invoke(a);
            android.os.Handler.pending.remove((Runnable)field(a,"timeout")); // Fake drain has no wall-clock scheduler; expiry is explicitly probed.
            if(!mode.equals("recreate")) {
                android.widget.EditText editor=(android.widget.EditText)field(a,"editor");editor.setText("activity local edited");android.widget.Button save=editorAction(a,"确认");
                Field listener=android.widget.Button.class.getDeclaredField("listener");listener.setAccessible(true);android.view.View.OnClickListener old=(android.view.View.OnClickListener)listener.get(save);
                if(mode.equals("save")){save.performClick();save.performClick();android.os.Handler.drain();check(a.isFinishing()&&drafts.pending()&&drafts.adopt().equals("activity local edited"),"Activity confirm closes and creates only one pending local draft");}
                else {
                    if(mode.equals("pause")){Method pause=ImeTextEditActivity.class.getDeclaredMethod("onPause");pause.setAccessible(true);pause.invoke(a);}
                    else if(mode.equals("lock"))android.app.KeyguardManager.locked=true;
                    else a.onBackPressed();
                    old.onClick(save);android.os.Handler.drain();check(!drafts.pending(),"cancel pause lock retained Activity save cannot publish draft");android.app.KeyguardManager.locked=false;
                }
            } else check(!drafts.pending(),"recreated Activity cannot recover local draft");
            Method destroy=ImeTextEditActivity.class.getDeclaredMethod("onDestroy");destroy.setAccessible(true);destroy.invoke(a);drafts.clear();android.os.Handler.pending.clear();
        }
    }
    static void modalConfirm() throws Exception {
        org.llmasr.minimal.platform.ImeTextEditDraft drafts=org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS;
        for (String mode : Arrays.asList("success","failed","cancelled","invalid","refused")) {
            AtomicReference<org.llmasr.minimal.platform.ImeTextEditDraft.Result> pending=new AtomicReference<>();
            java.util.concurrent.atomic.AtomicInteger submissions=new java.util.concurrent.atomic.AtomicInteger();
            ImeTextEditActivity a=localEditor(true,(text,result)-> {
                submissions.incrementAndGet();pending.set(result);return !mode.equals("refused");
            });
            try {
                android.widget.EditText editor=(android.widget.EditText)field(a,"editor");
                if(mode.equals("invalid"))editor.setText("");
                editorAction(a,"确认").performClick();
                check(!a.isFinishing(),"history modal stays open until successful save");
                if (mode.equals("invalid")) { check(submissions.get()==0,"invalid text not submitted"); continue; }
                editorAction(a,"确认").performClick();check(submissions.get()==1,"history confirm cannot double submit");
                if (mode.equals("cancelled")) editorAction(a,"取消").performClick();
                if (!mode.equals("refused")) pending.get().complete(!mode.equals("failed"),"save-result");
                android.os.Handler.drain();
                check(a.isFinishing()==(mode.equals("success")||mode.equals("cancelled")), "only confirmed success or Cancel closes history modal: "+mode);
                check(!drafts.pending(),"history confirmation does not insert or create a preview draft");
            } finally { lifecycle(a,"onDestroy");drafts.clear();android.os.Handler.pending.clear(); }
        }
    }
    static void cardsTarget(boolean tap)throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("cards-target").toFile());set(f.graph,"imeHistory",store);
            try {
                store.append("older row");store.append("newer row");snapshot(store);openCards(f,store);
                List<ImePanelUi.ImeHistoryCardUi> cards=historyUi(f).getCards();
                check(cards.size()==2,"history contains exact current records");
                if(!tap)check(cards.get(0).getNumber()==1&&cards.get(1).getNumber()==2&&
                    cards.get(0).getEntry().originalText.equals("newer row")&&cards.get(1).getEntry().originalText.equals("older row"),"history cards project exact order and sequence");
                if(tap){String preview=f.original.preview();cards.get(0).getInsert().invoke();cards.get(0).getInsert().invoke();
                    check(f.writes==1&&f.original.preview().equals(preview),"history card explicitly commits once without replacing preview");}
            }finally{shutdown(store);}
        }
    }
    static android.view.MotionEvent pointer(int action,int id,float x,float y) {
        return new android.view.MotionEvent(action,0,new int[]{id},new float[]{x},new float[]{y});
    }
    static void hiddenGrips()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            try {
            f.root.width=800;f.root.height=600;f.service.getWindow().getWindow().decor.width=900;f.service.getWindow().getWindow().decor.height=700;
            floatPanel(f);
            ImePanelGeometry geometry=(ImePanelGeometry)field(f.service,"panelGeometry");
            ImePanelUi ui=NextAppContractTest.panel(f.service);
            List<android.view.View> grips=Arrays.asList(ui.getLeftGrip(),ui.getDragHandle(),ui.getRightGrip());
            android.content.SharedPreferences prefs=f.service.getSharedPreferences("ime_panel_ui",0);
            for(int i=0;i<3;i++) {
                android.view.View grip=grips.get(i);android.view.View.OnTouchListener touch=grip.touch;
                android.view.View.AccessibilityDelegate delegate=grip.accessibilityDelegate;
                String before=geometry.snapshot();int writes=prefs.writes;open(f);
                // Renderer removes the AndroidView grips; model the platform detach only.
                grip.dispatchAttached(false);
                int reads=f.service.connectionReads; // Opening binds the initiating host; hidden grips must not fetch it.
                check(!touch.onTouch(grip,pointer(0,3,200,200)),"hidden retained grip must reject new DOWN");
                touch.onTouch(grip,pointer(2,3,260,250));touch.onTouch(grip,pointer(1,3,260,250));
                check(!delegate.performAccessibilityAction(grip,i==1?0x01020002:0x01020006,null),"hidden retained grip must reject accessibility action");
                check(geometry.snapshot().equals(before)&&geometry.getActivePointer()==-1&&prefs.writes==writes&&f.service.connectionReads==reads&&f.writes==0,"hidden callbacks cannot move resize persist or read editor");
                historyBack(f).tap();grip.dispatchAttached(true);
                check(touch.onTouch(grip,pointer(0,4,200,200)),"visible retained grip new DOWN works after history return");
                touch.onTouch(grip,pointer(2,4,220,210));
                // Size may be pending relayout: UP still settles active resize and persists exactly once.
                touch.onTouch(grip,pointer(1,4,220,210));check(geometry.getActivePointer()==-1&&prefs.writes==writes+1,"active resize UP retains stable completion before layout");
                f.root.dispatchLayout();f.root.dispatchLayout();
                check(delegate.performAccessibilityAction(grip,i==1?0x01020001:0x01020007,null),"visible grip accessibility works after return");f.root.dispatchLayout();f.root.dispatchLayout();
            }
            } finally {shutdown(f.graph.imeHistory());}
        }
    }
    static void metadataErrors()throws Exception {
        for(String stage:Arrays.asList("root-access","authority-io","save-existing","save-missing")) {
            Path root=Files.createTempDirectory("ime-history-metadata-");ImeHistoryStore store=null,seed=null;
            try {
                Path authority=root.resolve("ime-history-v1.bin");byte[] before=null;
                if(!stage.equals("save-missing")) {
                    seed=new ImeHistoryStore(()->root.toFile());seed.append("retained authority");snapshot(seed);shutdown(seed);
                    before=Files.readAllBytes(authority);
                }
                Field hostFiles=ImeHistoryStore.class.getDeclaredField("HOST_FILES");hostFiles.setAccessible(true);
                final ImeHistoryStore.FileAccess actual=(ImeHistoryStore.FileAccess)hostFiles.get(null);
                AtomicBoolean saveFailure=new AtomicBoolean();AtomicInteger replaces=new AtomicInteger();
                store=new ImeHistoryStore(()->root.toFile(),new ImeHistoryStore.FileAccess(){
                    public boolean exists(Path p)throws IOException {
                        if((stage.equals("root-access")&&p.equals(root))||(stage.equals("authority-io")&&p.equals(authority))||
                            (saveFailure.get()&&p.equals(authority))) {
                            if(stage.equals("root-access"))throw new AccessDeniedException("synthetic metadata denial");
                            throw new IOException("synthetic metadata IO");
                        }
                        return actual.exists(p);
                    }
                    public String identity(Path p)throws IOException{return actual.identity(p);}
                    public void replace(Path a,Path b)throws IOException{replaces.incrementAndGet();actual.replace(a,b);}
                });
                if(stage.startsWith("save")){check(snapshot(store).available,"definite missing or existing metadata read succeeds");saveFailure.set(true);store.append("unpersisted");}
                ImeHistoryStore.Snapshot s=snapshot(store);
                check(!s.available&&s.failure==(stage.startsWith("save")?ImeHistoryStore.Failure.WRITE:ImeHistoryStore.Failure.READ),"metadata IO must fail rather than report empty history");
                store.clear(x->{});store.append("do not overwrite");snapshot(store);
                check(replaces.get()==0,"metadata uncertainty never publishes replacement");
                check(before==null?!Files.exists(authority):Arrays.equals(before,Files.readAllBytes(authority)),"metadata failures preserve authoritative bytes and missing state");
            }finally{if(store!=null)shutdown(store);if(seed!=null)shutdown(seed);delete(root);}
        }
        // Public Android errno mapping on existing narrow OS fake: dangling path is present, ENOENT absent,
        // ENOTDIR maps to IOException, never a new-install empty history. No shared fake behavior changed.
        Class<?> type=Class.forName("org.llmasr.minimal.AppGraph$HistoryFiles");Constructor<?> ctor=type.getDeclaredConstructor();ctor.setAccessible(true);
        ImeHistoryStore.FileAccess androidFiles=(ImeHistoryStore.FileAccess)ctor.newInstance();Path root=Files.createTempDirectory("ime-history-errno-");
        try {
            check(!androidFiles.exists(root.resolve("missing")),"Android ENOENT alone means missing");
            Path plain=root.resolve("plain");Files.write(plain,new byte[]{1});boolean failed=false;
            try{androidFiles.exists(plain.resolve("child"));}catch(IOException expected){failed=true;}
            check(failed,"Android metadata errno other than ENOENT must propagate");
            Files.createSymbolicLink(root.resolve("dangling"),root.resolve("missing"));check(androidFiles.exists(root.resolve("dangling")),"nofollow dangling link is not missing");
        }finally{delete(root);}
    }
    static void repairMutants()throws Exception {
        String grip=null,metadata=null;
        try{hiddenGrips();}catch(AssertionError expected){grip=expected.getMessage();}
        try{metadataErrors();}catch(AssertionError expected){metadata=expected.getMessage();}
        check("hidden retained grip must reject new DOWN".equals(grip)&&"metadata IO must fail rather than report empty history".equals(metadata),"repair mutants must fail both hidden grip and metadata uncertainty targets");
        throw new AssertionError("hidden grip and metadata uncertainty mutants rejected by production caller");
    }
    static void androidPortBoundaries()throws Exception {
        Class<?> type=Class.forName("org.llmasr.minimal.AppGraph$HistoryFiles");Constructor<?> ctor=type.getDeclaredConstructor();ctor.setAccessible(true);
        ImeHistoryStore.FileAccess files=(ImeHistoryStore.FileAccess)ctor.newInstance();
        for(String kind:Arrays.asList("authority-symlink","authority-hardlink","orphan-symlink","orphan-hardlink","unknown")) {
            Path root=Files.createTempDirectory("ime-history-os-boundary-"),outside=root.resolveSibling(root.getFileName()+"-outside");ImeHistoryStore store=null;
            try {
                Files.write(outside,new byte[]{7});Path entry=root.resolve(kind.startsWith("authority")?"ime-history-v1.bin":kind.equals("unknown")?"unknown.txt":"ime-history-123.tmp");
                if(kind.endsWith("symlink"))Files.createSymbolicLink(entry,outside);else if(kind.endsWith("hardlink"))Files.createLink(entry,outside);else Files.write(entry,new byte[]{3});
                store=new ImeHistoryStore(()->root.toFile(),files);check(!snapshot(store).available,"Android history port must reject links and unknown directory content");
                store.append("not saved");store.clear(s->{});snapshot(store);
                check(Files.exists(entry,LinkOption.NOFOLLOW_LINKS)&&Arrays.equals(new byte[]{7},Files.readAllBytes(outside)),"Android history port preserves linked and unknown files");
            }finally{if(store!=null)shutdown(store);Files.deleteIfExists(outside);delete(root);}
        }
    }
    static void failureStages()throws Exception {
        Path root=Files.createTempDirectory("ime-history-faults-");List<ImeHistoryStore> stores=new ArrayList<>();
        try {
            ImeHistoryStore first=new ImeHistoryStore(()->root.toFile());stores.add(first);first.append("retained synthetic");snapshot(first);shutdown(first);stores.remove(first);
            byte[] before=Files.readAllBytes(root.resolve("ime-history-v1.bin"));
            ImeHistoryStore.FileAccess actual=(ImeHistoryStore.FileAccess)field(first,"files");
            for(boolean write:new boolean[]{false,true}) {
                ImeHistoryStore failed=new ImeHistoryStore(()->root.toFile(),new ImeHistoryStore.FileAccess(){
                    public String identity(Path p)throws IOException{if(!write)throw new IOException("synthetic read failure");return actual.identity(p);}
                    public void replace(Path a,Path b)throws IOException{throw new IOException("synthetic write failure");}
                });stores.add(failed);
                if(write)failed.append("must not erase prior history");
                ImeHistoryStore.Snapshot s=snapshot(failed);
                check(!s.available&&s.failure==(write?ImeHistoryStore.Failure.WRITE:ImeHistoryStore.Failure.READ),"read versus write failure must not become empty success");
                failed.clear(x->{});failed.append("do not overwrite");snapshot(failed);
                check(Arrays.equals(before,Files.readAllBytes(root.resolve("ime-history-v1.bin"))),"failed history must preserve prior compatible bytes");
                shutdown(failed);stores.remove(failed);
            }
            // Authoritative binary hard links are never read/overwritten, not only orphan links.
            Path alias=root.resolveSibling(root.getFileName()+"-link");Files.createLink(alias,root.resolve("ime-history-v1.bin"));
            try{ImeHistoryStore linked=new ImeHistoryStore(()->root.toFile());stores.add(linked);check(!snapshot(linked).available,"authoritative hardlink refused");linked.append("unsafe");snapshot(linked);check(Arrays.equals(before,Files.readAllBytes(alias)),"linked authority preserved");shutdown(linked);stores.remove(linked);}finally{Files.delete(alias);}
        } finally {for(ImeHistoryStore s:stores)shutdown(s);delete(root);}
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("unavailable-history").toFile());set(f.graph,"imeHistory",store);
            try {
                Files.createDirectory(f.graphRoot.resolve("unavailable-history"));Files.write(f.graphRoot.resolve("unavailable-history/ime-history-v1.bin"),new byte[]{1,2,3});
                openCards(f,store);assertHistoryLayout(f,true);
                check(historyUi(f).getCards().isEmpty()&&historyUi(f).getMessage().contains("读取失败"),"unavailable UI must distinguish failed reread from empty");
                historyBack(f).tap();check(f.original.valid()&&f.writes==0,"unavailable history return preserves session");
            } finally {shutdown(store);}
        }
    }
    static void closeGraph(AppGraph graph)throws Exception {
        shutdown(graph.imeHistory());graph.coordinator().awaitFree();graph.runtimeLogWorker().close();
        ExecutorService executor=(ExecutorService)field(graph.runtimeLogWorker(),"executor");executor.shutdown();check(executor.awaitTermination(5,TimeUnit.SECONDS),"restart graph worker exit");
        Field singleton=AppGraph.class.getDeclaredField("INSTANCE");singleton.setAccessible(true);singleton.set(null,null);
    }
    static void restartProcess(String mode,Path root)throws Exception {
        AppGraph.install(new android.content.Context(root.toFile()));AppGraph graph=AppGraph.get();graph.coordinator().awaitFree();
        ImeHistoryStore store=graph.imeHistory();
        try {
            if(mode.equals("restart-write")) {
                // No snapshot/preload: real Service recording click -> controller preview publication -> Graph store.
                try(Run r=new Run(store)) {
                    AsrImeService service=new AsrImeService();set(service,"alive",true);set(service,"graph",graph);set(service,"controller",r.controller);
                    service.onStartInputView(service.info,false);service.onCreateInputView();r.loadRelease.countDown();r.captureRelease.countDown();
                    check(NextAppContractTest.voiceKey(service,"录音").tap(),"cold Service admits actual recording action");
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);Thread worker=r.worker.get();
                    while(worker.isAlive()&&System.nanoTime()<deadline){android.os.Handler.drain();worker.join(5);}r.join();service.onDestroy();
                    check(Files.isDirectory(root),"owned fixture root exists");
                }
                ImeHistoryStore.Snapshot s=snapshot(store);check(s.available&&s.records.size()==1&&s.records.get(0).originalText.equals("synthetic publication"),"cold Service append persists through Android graph port");
            } else {
                AsrImeService service=new AsrImeService();set(service,"alive",true);set(service,"graph",graph);set(service,"controller",new ImeController(new TaskCoordinator(Runnable::run),null,()->{}));
                service.onStartInputView(service.info,false);service.onCreateInputView();
                check(NextAppContractTest.voiceKey(service,"查看最近50条文字").tap(),"cold Service admits actual history action");snapshot(store);android.os.Handler.drain();
                check(historyUi(service).getCards().size()==1&&historyUi(service).getCards().get(0).getEntry().originalText.equals("synthetic publication"),"fresh process history loads compatible bytes before warmup");service.onDestroy();
            }
        } finally {closeGraph(graph);}
    }
    public static void main(String[] args)throws Exception{
        if(args.length==2&&args[0].startsWith("editor-cold-")) {
            Path root=Paths.get(args[1]);ImeHistoryStore store=new ImeHistoryStore(()->root.toFile());
            try {
                if(args[0].equals("editor-cold-write")){store.append("cold original");ImeHistory old=snapshot(store).records.get(0);CountDownLatch done=new CountDownLatch(1);store.update(old,"cold edited v1",s->done.countDown());await(done);}
                check(snapshot(store).available&&snapshot(store).records.size()==1&&snapshot(store).records.get(0).originalText.equals("cold edited v1"),"cold independent JVM restores actual edited file");
            }finally{shutdown(store);}System.out.println("PASS IME history cold editor process");return;
        }
        if(args.length==2&&args[0].startsWith("restart-")){restartProcess(args[0],Paths.get(args[1]));System.out.println("PASS IME history cold process "+args[0]);return;}

        switch(args.length==0?"all":args[0]){case "history-popover":historyPopover();break;case "editor-keyboard":editorKeyboard();break;case "modal-confirm":modalConfirm();break;case "parallel":parallel();break;case "publication":publication();break;case "history":history();boundedIo();break;case "orphans":orphanRecovery();break;case "history-ui":serviceHistory();historyStates();break;case "r1":case "r2":case "r3":case "r4":case "r5":reviewTarget(args[0]);break;case "review-repair":for(String r:Arrays.asList("r1","r2","r3","r4","r5"))reviewTarget(r);break;case "editing-store":editingStore();break;case "editing-draft":editingDraft();break;case "editing-policy":editingPolicy();break;case "editing-and-cards":editingPolicy();cardsPolicy();historyPopover();break;case "cards-policy":cardsPolicy();break;case "cards-target":cardsTarget(false);break;case "tap-target":cardsTarget(true);break;case "panel-restart":serviceHistory();historyStates();failureStages();androidPortBoundaries();hiddenGrips();metadataErrors();break;case "repair-mutants":repairMutants();break;case "terminal-faults":captureTerminalFaults();break;default:history();orphanRecovery();boundedIo();parallel();publication();actualBackendParallel();captureTerminalFaults();serviceHistory();historyStates();}
        System.out.println("PASS IME history and actual parallel capture production contracts (host only)");
    }
}
