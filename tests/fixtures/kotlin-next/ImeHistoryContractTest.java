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
    static void serviceHistory()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("history-fixture").toFile());
            set(f.graph,"imeHistory",store);
            try {
                store.append("synthetic selectable history");snapshot(store);
                Method toggle=AsrImeService.class.getDeclaredMethod("toggleHistory");toggle.setAccessible(true);
                check(((android.widget.ScrollView)((android.widget.LinearLayout)field(f.service,"historyPanel")).parent).getVisibility()==android.view.View.GONE,"closed history outer scroll must not reserve blank space");
                toggle.invoke(f.service);
                check(((android.widget.TextView)((android.widget.LinearLayout)field(f.service,"historyPanel")).children.get(0)).getText().toString().contains("正在加载"),"history loading explicitly waits earlier writes");
                assertHistoryLayout(f,true);
                snapshot(store);android.os.Handler.drain();
                check(((android.widget.ScrollView)((android.widget.LinearLayout)field(f.service,"historyPanel")).parent).getVisibility()==android.view.View.VISIBLE,"open history outer scroll visible");
                android.widget.LinearLayout panel=(android.widget.LinearLayout)field(f.service,"historyPanel");
                check(panel.children.size()==1,"eligible field history list visible without an in-list controls row");
                android.widget.LinearLayout row=(android.widget.LinearLayout)panel.children.get(0);
                android.widget.Button select=historyButton(row.children.get(0));
                String beforePreview=f.original.preview();
                check(f.writes==0&&select.performClick()&&f.writes==1&&f.original.preview().equals(beforePreview),"history UI explicitly confirms record without changing preview");
                assertHistoryLayout(f,false);
                check(f.original.valid()&&field(f.service,"session")==f.original&&f.writes==1,"record confirmation keeps live preview session");
                check(snapshot(store).records.size()==1,"history UI reuse never appends");
                check(((android.widget.ScrollView)((android.widget.LinearLayout)field(f.service,"historyPanel")).parent).getVisibility()==android.view.View.GONE,"selection closes outer history scroll");
                // Snapshot callback queued for an old editor cannot populate the new/sensitive panel.
                toggle.invoke(f.service);snapshot(store);
                f.service.info.inputType=129;f.service.onStartInputView(f.service.info,false);android.os.Handler.drain();
                check(panel.children.isEmpty()&&panel.getVisibility()==android.view.View.GONE,"late history snapshot cannot cross sensitive field");
                select.performClick();check(f.writes==1&&field(f.service,"session")==null,"old history row cannot commit sensitive field");
                f.service.info.inputType=1;f.service.onStartInputView(f.service.info,false);
                toggle.invoke(f.service);snapshot(store);f.service.onWindowHidden();android.os.Handler.drain();
                check(panel.children.isEmpty(),"hide drops late history callback and text views");
            }finally{shutdown(store);}
        }
    }
    static void assertHistoryLayout(NextAppContractTest.ImeFixture f,boolean open)throws Exception {
        android.view.View body=(android.view.View)field(f.service,"voiceBody"),actions=(android.view.View)field(f.service,"voiceActions");
        android.widget.ScrollView history=(android.widget.ScrollView)field(f.service,"historyScroll");
        android.view.ViewGroup panel=(android.view.ViewGroup)body.parent,tools=(android.view.ViewGroup)panel.children.get(0);
        check(history.parent==panel&&history.layoutParams.height==0&&((android.widget.LinearLayout.LayoutParams)history.layoutParams).weight==1f&&history.fill,"history fills toolbar remainder without nested voice scroll");
        check(body.getVisibility()==(open?8:0)&&actions.getVisibility()==(open?8:0)&&history.getVisibility()==(open?0:8),"history exclusively replaces voice body and primary actions");
        check(tools.children.size()==5&&tools.children.get(4).getContentDescription().toString().equals("输入法设置"),"same toolbar preserves rightmost settings");
        android.widget.LinearLayout bar=historyHeader(f);
        check(bar!=null&&bar.parent==panel&&bar.getVisibility()==(open?0:8)&&tools.getVisibility()==(open?8:0)&&
            panel.children.indexOf(bar)+1==panel.children.indexOf(history),"history must have a dedicated fixed toolbar above its list");
        check(tools.children.get(3).getContentDescription().toString().equals("查看最近50条文字"),"voice toolbar retains its original entry");
        check(bar.children.size()==3&&"返回语音面板".contentEquals(historyBack(f).getContentDescription())&&bar.children.get(2)==historyClear(f)&&
            "删除全部历史记录".contentEquals(historyClear(f).getContentDescription()),"header only has leading back, title and trailing delete-all");
        android.widget.TextView title=(android.widget.TextView)bar.children.get(1);
        check(title.getText().toString().equals("历史记录")&&title.isAccessibilityHeading()&&((android.widget.LinearLayout.LayoutParams)title.layoutParams).weight==1f,"history title fills space between actions");
        android.widget.Button clear=historyClear(f);
        check(clear.layoutParams.width==48&&clear.layoutParams.height==48&&clear.icon!=null&&clear.background instanceof android.graphics.drawable.RippleDrawable&&
            ((android.graphics.drawable.RippleDrawable)clear.background).content instanceof android.graphics.drawable.GradientDrawable&&
            ((android.graphics.drawable.GradientDrawable)((android.graphics.drawable.RippleDrawable)clear.background).content).getShape()==android.graphics.drawable.GradientDrawable.OVAL,"delete-all has a round background and 48dp target");
        if(open){
            check(((android.view.View)field(f.service,"floatingFooter")).getVisibility()==8,"history hides floating handles");
            int writes=f.writes,reads=f.service.connectionReads;
            for(String name:Arrays.asList("enter","commit")) {
                android.widget.Button button=(android.widget.Button)field(f.service,name);
                Field listener=android.widget.Button.class.getDeclaredField("listener");listener.setAccessible(true);
                ((android.view.View.OnClickListener)listener.get(button)).onClick(button);
            }
            check(f.writes==writes&&f.service.connectionReads==reads&&f.original.valid(),"retained hidden voice listeners do not read connection input or invalidate session");
        }
    }
    static void historyStates()throws Exception {
        for(boolean floating:new boolean[]{false,true})try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("state-history").toFile());set(f.graph,"imeHistory",store);
            try {
                if(floating){
                    f.root.width=800;f.root.height=600;f.service.getWindow().getWindow().decor.width=900;f.service.getWindow().getWindow().decor.height=700;
                    f.button("悬浮输入法").performClick();android.os.Handler.drain();f.root.dispatchLayout();
                    f.root.measure(android.view.View.MeasureSpec.makeMeasureSpec(800,1073741824),android.view.View.MeasureSpec.makeMeasureSpec(600,1073741824));
                    f.root.dispatchLayout();f.root.dispatchLayout();
                }
                org.llmasr.minimal.ime.ImePanelGeometry geometry=(org.llmasr.minimal.ime.ImePanelGeometry)field(f.service,"panelGeometry");
                String before=geometry.snapshot();ImeSession expected=(ImeSession)field(f.service,"session");
                f.button("查看最近50条文字").performClick();assertHistoryLayout(f,true);snapshot(store);android.os.Handler.drain();
                android.widget.LinearLayout list=(android.widget.LinearLayout)field(f.service,"historyPanel");
                check(list.children.size()==1&&((android.widget.TextView)list.children.get(0)).getText().toString().equals("暂无文字历史")&&!historyClear(f).isEnabled(),"empty history is explicit and cannot be cleared");
                historyBack(f).performClick();assertHistoryLayout(f,false);
                check(geometry.snapshot().equals(before)&&field(f.service,"session")==expected&&expected.valid(),"history back preserves mode dimensions and live session");
                String longText=String.join("",Collections.nCopies(500,"合成长记录·"));store.append(longText);snapshot(store);
                f.button("查看最近50条文字").performClick();snapshot(store);android.os.Handler.drain();
                android.widget.LinearLayout row=(android.widget.LinearLayout)list.children.get(0);
                android.view.View cell=row.children.get(0);android.widget.Button card=historyButton(cell);
                check(row.orientation==0&&card.getText().toString().equals(longText)&&cell.layoutParams.width==0&&cell.layoutParams.height==-2&&card.textSize==14f,"long history wraps equal-column untruncated readable card");
                card.performLongClick();menuButton(f,"删除此条文字历史，无法撤销").performClick();snapshot(store);android.os.Handler.drain();check(snapshot(store).records.isEmpty(),"history row delete persists");
                historyBack(f).performClick();
                store.append("clear me");snapshot(store);f.button("查看最近50条文字").performClick();
                check(!historyClear(f).isEnabled(),"fixed clear stays disabled while loading");
                snapshot(store);android.os.Handler.drain();
                check(historyClear(f).isEnabled()&&historyClear(f).performClick(),"ready history allows delete-all from its fixed header");
                check(!historyClear(f).isEnabled(),"fixed clear is disabled before asynchronous persistence finishes");
                snapshot(store);android.os.Handler.drain();check(snapshot(store).records.isEmpty()&&!historyClear(f).isEnabled(),"history clear persists and remains disabled when empty");
                historyBack(f).performClick();
                shutdown(store);f.button("查看最近50条文字").performClick();assertHistoryLayout(f,true);
                check(list.children.size()==1&&((android.widget.TextView)list.children.get(0)).getText().toString().contains("历史繁忙")&&!historyClear(f).isEnabled(),"queue rejection distinct and clear disabled");
                historyBack(f).performClick();check(expected.valid()&&f.writes==0,"error return retains original preview without input");
            }finally{shutdown(store);}
        }
    }
    static android.widget.Button historyButton(android.view.View cell) {
        // Historical sources used a direct Button; replay those sources with the same caller.
        return (android.widget.Button)(cell instanceof android.widget.FrameLayout?((android.widget.FrameLayout)cell).getChildAt(0):cell);
    }
    static android.widget.LinearLayout historyHeader(NextAppContractTest.ImeFixture f)throws Exception {
        try{return (android.widget.LinearLayout)field(f.service,"historyToolbar");}catch(NoSuchFieldException oldReplay){return null;}
    }
    static android.widget.Button historyBack(NextAppContractTest.ImeFixture f)throws Exception {
        android.widget.LinearLayout bar=historyHeader(f);
        return bar==null?f.button("返回语音面板，关闭文字历史"):(android.widget.Button)bar.getChildAt(0);
    }
    static android.widget.Button historyClear(NextAppContractTest.ImeFixture f)throws Exception {return (android.widget.Button)field(f.service,"historyClear");}
    static android.widget.Button card(NextAppContractTest.ImeFixture f)throws Exception {
        android.widget.LinearLayout panel=(android.widget.LinearLayout)field(f.service,"historyPanel");
        return historyButton(((android.widget.LinearLayout)panel.children.get(historyHeader(f)==null?1:0)).children.get(0));
    }
    static android.widget.Button menuButton(NextAppContractTest.ImeFixture f,String description)throws Exception {
        Object menu=field(f.service,"historyMenu");
        // Older contract replays still use the inline view.
        if (!(menu instanceof android.widget.PopupWindow)) return f.button(description);
        return NextAppContractTest.findButton((android.view.ViewGroup)((android.widget.PopupWindow)menu).getContentView(),description);
    }
    static void openCards(NextAppContractTest.ImeFixture f,ImeHistoryStore store)throws Exception {
        f.button("查看最近50条文字").performClick();snapshot(store);android.os.Handler.drain();
    }
    static void cardsPolicy()throws Exception {
        for(String mode:Arrays.asList("left","right","rtl","vertical","short-horizontal","small","cancel","multi","long","copy","copy-fail","menu-cancel","a11y","stale-session","stale-generation","stale-revision","connection","getter-renew","false","throw","getter-throw","worker","back")) {
            try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
                ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("card-policy").toFile());set(f.graph,"imeHistory",store);
                try {
                    for(int n=0;n<3;n++)store.append("card policy "+n);snapshot(store);openCards(f,store);
                    android.widget.Button c=card(f);android.view.View.OnClickListener click;
                    Field lf=android.widget.Button.class.getDeclaredField("listener");lf.setAccessible(true);click=(android.view.View.OnClickListener)lf.get(c);
                    String preview=f.original.preview();ImeHistory original=snapshot(store).records.get(0);int reads=f.service.connectionReads;
                    AtomicInteger writes=new AtomicInteger();f.service.connection=(t,n)->{writes.incrementAndGet();check(t.toString().equals(original.originalText),"card must commit selected record only");if(mode.equals("throw"))throw new IllegalStateException();return !mode.equals("false");};
                    // A different current connection is rejected; normal cases bind this one on reopening.
                    if(!mode.equals("connection")){historyBack(f).performClick();openCards(f,store);c=card(f);click=(android.view.View.OnClickListener)lf.get(c);}
                    if(Arrays.asList("left","right","rtl","vertical","short-horizontal","small","cancel","multi").contains(mode)) {
                        if(mode.equals("rtl"))c.layoutDirection=1;
                        android.view.View.OnTouchListener touch=c.touch;check(touch!=null,"history swipe listener installed");
                        touch.onTouch(c,pointer(0,4,100,100));
                        if(mode.equals("multi"))touch.onTouch(c,new android.view.MotionEvent(5,1,new int[]{4,5},new float[]{100,110},new float[]{100,100}));
                        if(mode.equals("cancel"))touch.onTouch(c,pointer(3,4,100,100));
                        float x=mode.equals("left")?20:mode.equals("small")?103:mode.equals("short-horizontal")?120:180;
                        float y=mode.equals("vertical")?240:100;
                        touch.onTouch(c,pointer(2,4,x,y));boolean consumed=touch.onTouch(c,pointer(1,4,x,y));
                        if(!consumed)click.onClick(c); // Native small/no-move Button UP dispatches a normal click.
                        if(!mode.equals("small"))click.onClick(c); // retained callback cannot bypass suppression.
                        snapshot(store);android.os.Handler.drain();
                        boolean deleted=mode.equals("left")||mode.equals("right")||mode.equals("rtl");
                        check(snapshot(store).records.size()==(deleted?2:3),"swipe deletes only horizontal single pointer completed gesture");
                        if(deleted)check(snapshot(store).records.stream().noneMatch(r->r.id.equals(original.id)),"swipe deletion uses stable selected ID");
                        check(writes.get()==(mode.equals("small")?1:0),"swipe vertical cancel multitouch must never commit");
                    } else if(Arrays.asList("long","copy","copy-fail","menu-cancel","a11y","back").contains(mode)) {
                        android.content.ClipboardManager.writes=0;android.content.ClipboardManager.last=null;android.content.ClipboardManager.fail=mode.equals("copy-fail");
                        if(mode.equals("a11y")) {
                            android.view.accessibility.AccessibilityNodeInfo info=new android.view.accessibility.AccessibilityNodeInfo();c.accessibilityDelegate.onInitializeAccessibilityNodeInfo(c,info);
                            check(info.actions.size()==1&&info.actions.get(0).label.toString().contains("复制、编辑或删除"),"named non-touch history action");
                            check(c.accessibilityDelegate.performAccessibilityAction(c,info.actions.get(0).id,null),"history accessibility opens same menu");
                        } else check(c.performLongClick(),"native long-click consumed");
                        click.onClick(c);check(writes.get()==0,"long click menu must not trigger card commit");
                        if(mode.startsWith("copy")) {
                            menuButton(f,"复制此条文字历史").performClick();
                            check(android.content.ClipboardManager.writes==(mode.equals("copy-fail")?0:1),"copy only explicit write and safe failure");
                            if(!mode.equals("copy-fail"))check(android.content.ClipboardManager.last.text.toString().equals(original.originalText)&&android.content.ClipboardManager.last.description.extras.sensitive,"clipboard write marked sensitive with selected text");
                        } else if(mode.equals("menu-cancel"))menuButton(f,"取消文字操作").performClick();
                        else if(mode.equals("back")) {check(f.service.onKeyDown(4,new android.view.KeyEvent()),"Back consumes open menu");check(f.service.onKeyUp(4,new android.view.KeyEvent()),"Back UP consumed");check((boolean)field(f.service,"historyOpen"),"first Back returns to cards");f.service.onKeyDown(4,new android.view.KeyEvent());f.service.onKeyUp(4,new android.view.KeyEvent());check(!(boolean)field(f.service,"historyOpen"),"second Back restores voice");}
                        else {android.widget.Button delete=menuButton(f,"删除此条文字历史，无法撤销");android.view.View.OnClickListener retained=(android.view.View.OnClickListener)lf.get(delete);delete.performClick();retained.onClick(delete);snapshot(store);android.os.Handler.drain();check(snapshot(store).records.size()==2,"menu delete admitted once");}
                        check(writes.get()==0&&android.content.ClipboardManager.writes<2,"menu operations never input or duplicate copy");android.content.ClipboardManager.fail=false;
                    } else {
                        if(mode.equals("stale-session"))f.service.onStartInputView(f.service.info,false);
                        if(mode.equals("stale-generation"))f.service.onCreateInputView();
                        if(mode.equals("stale-revision"))f.controller.restoreHistory(f.original,f.original.revision(),original);
                        if(mode.equals("getter-renew"))f.service.connectionEvent=()->f.service.onStartInputView(f.service.info,false);
                        if(mode.equals("getter-throw"))f.service.connectionFailure=new IllegalStateException();
                        if(mode.equals("worker")) {AtomicReference<Throwable> failure=new AtomicReference<>();final android.view.View.OnClickListener callback=click;final android.widget.Button target=c;Thread t=new Thread(()->{try{callback.onClick(target);}catch(Throwable e){failure.set(e);}});t.start();t.join(5000);check(!t.isAlive()&&failure.get()==null,"worker callback safely rejected");}
                        else {click.onClick(c);click.onClick(c);}
                        check(writes.get()==(mode.equals("false")||mode.equals("throw")?1:0),"stale callback or uncertain host must never retry");
                    }
                    if(f.original.valid()&&!mode.equals("stale-revision"))check(f.original.preview().equals(preview),"history action preserves independent original preview");
                    check(snapshot(store).records.size()<=3,"no history action appends duplicate record");
                }finally{shutdown(store);}
            }
        }
        cardsHeight();cardsDeleteFailure();cardsDeletePending();
        for(String mode:Arrays.asList("text","short","cancel","multi","restart","vertical","delete-left","delete-right"))cardsSlideVisual(mode);
        historyPopover();
    }
    static void historyPopover()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("popover-history").toFile());set(f.graph,"imeHistory",store);
            try {
                store.append("menu selection");snapshot(store);openCards(f,store);
                android.widget.LinearLayout panel=(android.widget.LinearLayout)field(f.service,"historyPanel");
                java.util.List<android.view.View> rows=new ArrayList<>(panel.children);
                android.widget.Button anchor=card(f);anchor.performLongClick();
                Object opened=field(f.service,"historyMenu");
                check(opened instanceof android.widget.PopupWindow&&panel.children.equals(rows),"history actions must open a popover without shifting rows");
                android.widget.PopupWindow popup=(android.widget.PopupWindow)opened;
                checkTextOnlyMenu(popup);
                check(popup.anchor==anchor&&popup.isShowing()&&popup.focusable&&popup.outsideTouchable,"popover must anchor to the selected card and allow dismissal");
                Field listener=android.widget.Button.class.getDeclaredField("listener");listener.setAccessible(true);
                android.widget.Button edit=menuButton(f,"编辑此条文字历史");
                android.view.View.OnClickListener oldEdit=(android.view.View.OnClickListener)listener.get(edit);
                android.widget.PopupWindow.OnDismissListener oldDismiss=popup.dismissListenerForHost();
                popup.dismiss();
                check(field(f.service,"historyMenu")==null&&!popup.isShowing()&&card(f)!=anchor,"outside dismiss renews actionable cards");
                card(f).performLongClick();Object next=field(f.service,"historyMenu");oldDismiss.onDismiss();oldEdit.onClick(edit);
                check(field(f.service,"historyMenu")==next&&f.service.activityCalls==0&&f.writes==0,"late popup callbacks cannot act on or close the new menu");
                menuButton(f,"编辑此条文字历史").performClick();
                check(field(f.service,"historyMenu")==null&&f.service.activityCalls==1&&f.writes==0,"popover edit launches once without committing input");
                f.service.onStartInputView(f.service.info,false);openCards(f,store);
                android.widget.PopupWindow.failShow=true;card(f).performLongClick();android.widget.PopupWindow.failShow=false;
                check(field(f.service,"historyMenu")==null,"failed window attach must not leave a menu owner");
                card(f).performLongClick();android.widget.PopupWindow closing=(android.widget.PopupWindow)field(f.service,"historyMenu");
                f.service.onWindowHidden();
                check(!closing.isShowing()&&field(f.service,"historyMenu")==null&&panel.children.isEmpty(),"hiding IME dismisses the popover and drops history");
            }finally{android.widget.PopupWindow.failShow=false;org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS.clear();shutdown(store);}
        }
    }
    static void checkTextOnlyMenu(android.widget.PopupWindow popup) {
        android.view.ViewGroup content=(android.view.ViewGroup)popup.getContentView();
        android.widget.LinearLayout menu=(android.widget.LinearLayout)content.getChildAt(0);
        check(menu.orientation==1&&menu.getChildCount()==4,"history menu actions are a vertical list of four buttons");
        String[] labels={"复制","编辑","删除","取消"};
        for(int i=0;i<labels.length;i++){
            android.widget.Button b=(android.widget.Button)menu.getChildAt(i);
            check(b.icon==null&&b.getText().toString().equals(labels[i])&&b.layoutParams.width==-1&&b.layoutParams.height==-2&&b.minimumHeight>=48,
                "history menu options must be text-only and grow with their labels");
        }
    }
    static void cardsDeletePending()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            Path dir=f.graphRoot.resolve("pending-delete");ImeHistoryStore store=new ImeHistoryStore(()->dir.toFile());set(f.graph,"imeHistory",store);
            CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AtomicReference<Throwable> failure=new AtomicReference<>();
            try {
                store.append("stable first");store.append("stable selected");snapshot(store);openCards(f,store);android.widget.Button c=card(f);String id=snapshot(store).records.get(0).id;
                ((ThreadPoolExecutor)field(store,"io")).execute(()->{entered.countDown();try{await(release);}catch(Throwable t){failure.set(t);}});await(entered);
                c.performLongClick();menuButton(f,"删除此条文字历史，无法撤销").performClick();
                android.widget.LinearLayout panel=(android.widget.LinearLayout)field(f.service,"historyPanel");
                android.view.View row=c.parent instanceof android.widget.FrameLayout?c.parent.parent:c.parent;
                check(panel.children.contains(row)&&c.getText().toString().equals("stable selected")&&!historyClear(f).isEnabled(),"pending delete retains old card until async success and disables clear");
                c.performClick();check(f.writes==0,"pending mutation invalidates retained card input");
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
                byte[] before=Files.readAllBytes(dir.resolve("ime-history-v1.bin"));openCards(f,store);card(f).performLongClick();
                menuButton(f,"删除此条文字历史，无法撤销").performClick();snapshot(store);android.os.Handler.drain();
                android.widget.LinearLayout panel=(android.widget.LinearLayout)field(f.service,"historyPanel");
                check(panel.children.size()==1&&((android.widget.TextView)panel.children.get(0)).getText().toString().contains("保存失败"),"delete failure cannot present deleted success");
                check(Arrays.equals(before,Files.readAllBytes(dir.resolve("ime-history-v1.bin")))&&f.writes==0,"failed delete preserves authority and never inputs");
            }finally{shutdown(store);}
        }
    }
    static void cardsHeight()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("card-height").toFile());set(f.graph,"imeHistory",store);
            try {
                android.widget.LinearLayout.measureContentForHost=true;
                android.view.View root=(android.view.View)field(f.service,"historyRoot"),body=(android.view.View)field(f.service,"voiceBody");
                int width=android.view.View.MeasureSpec.makeMeasureSpec(450,1073741824);
                for(int limit:new int[]{700,150,320}) {
                    body.height=limit==320?250:170;int constraint=android.view.View.MeasureSpec.makeMeasureSpec(limit,-2147483648);
                    root.measure(width,constraint);int ordinary=root.getMeasuredHeight();
                    f.button("查看最近50条文字").performClick();root.measure(width,constraint);
                    check(root.getMeasuredHeight()==ordinary&&root.getMeasuredHeight()<=limit,"history uses current ordinary panel height even before async layout");
                    snapshot(store);android.os.Handler.drain();root.measure(width,constraint);
                    check(root.getMeasuredHeight()==ordinary,"async history cannot expand dock height");historyBack(f).performClick();
                }
            }finally{android.widget.LinearLayout.measureContentForHost=false;shutdown(store);}
        }
    }
    static void editingPolicy()throws Exception { editingStore();editingDraft();editingActivity(); editorKeyboard(); }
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
            android.widget.Button load=(android.widget.Button)field(f.service,"draftLoad");Field listener=android.widget.Button.class.getDeclaredField("listener");listener.setAccessible(true);android.view.View.OnClickListener retained=(android.view.View.OnClickListener)listener.get(load);
            load.performClick();check(session.preview().equals("adopted temporary")&&drafts.pending()&&f.writes==0,"nonempty preview requires second explicit replace confirmation");
            retained.onClick(load);check(session.preview().equals("adopted temporary")&&drafts.pending(),"first-stage retained callback cannot authorize replacement");
            load.performClick();check(session.preview().equals("pending adopted")&&!drafts.pending()&&f.writes==0,"explicit pending adoption never commits host");
            retained.onClick(load);check(session.preview().equals("pending adopted")&&f.writes==0,"old adoption callback cannot reapply or input");
            f.service.info.inputType=129;f.service.onStartInputView(f.service.info,false);check(((android.widget.Button)field(f.service,"draftLoad")).getVisibility()==8,"sensitive fields never offer pending draft action");drafts.clear();
        }
    }
    static void lifecycle(Object o,String name)throws Exception {Class<?> c=o.getClass();while(c!=null){try{Method m=c.getDeclaredMethod(name);m.setAccessible(true);m.invoke(o);return;}catch(NoSuchMethodException absent){c=c.getSuperclass();}}throw new AssertionError("missing lifecycle "+name);}
    static ImeTextEditActivity localEditor()throws Exception {
        org.llmasr.minimal.platform.ImeTextEditDraft.PROCESS.begin("review local",false,null);ImeTextEditActivity a=new ImeTextEditActivity();Method m=ImeTextEditActivity.class.getDeclaredMethod("onCreate",android.os.Bundle.class);m.setAccessible(true);m.invoke(a,new Object[]{null});lifecycle(a,"onResume");android.os.Handler.pending.remove((Runnable)field(a,"timeout"));return a;
    }
    static android.widget.Button editorAction(ImeTextEditActivity a,String label) {
        android.widget.ScrollView host=(android.widget.ScrollView)a.content;
        android.widget.LinearLayout root=(android.widget.LinearLayout)host.getChildAt(host.getChildCount()-1);
        for(android.view.View v:root.children)if(v instanceof android.widget.Button && label.contentEquals(((android.widget.Button)v).getText()))return (android.widget.Button)v;
        throw new AssertionError("editor projection missing action: " + label);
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
            a.onWindowFocusChanged(false);check(a.keyboardManager.shows==0,"keyboard cannot show before window focus");
            a.onWindowFocusChanged(true);a.onWindowFocusChanged(false);android.os.Handler.drain();
            check(a.keyboardManager.shows==0,"losing focus revokes queued keyboard request");
            a.onWindowFocusChanged(true);a.onWindowFocusChanged(true);android.os.Handler.drain();
            check(a.keyboardManager.restarts==1&&a.keyboardManager.shows==1&&a.keyboardManager.shown==edit&&a.keyboardManager.restarted==edit,"focused modal requests soft keyboard once for its own editor");
            android.view.inputmethod.EditorInfo info=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(info);
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("self","org.llmasr.minimal",1,typing));
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("voice","other.voice",1,voice));
            f.service.info=info;f.service.onStartInput(info,false);android.os.Handler.drain();
            check(f.service.keyboardSwitches==0,"no enabled typing keyboard keeps picker fallback");
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("user","other.user",0,typing));
            f.service.manager.enabled.add(new android.view.inputmethod.InputMethodInfo("system","other.system",1,voice,typing));
            f.service.onStartInput(info,true);f.service.info=new android.view.inputmethod.EditorInfo();android.os.Handler.drain();
            check(f.service.keyboardSwitches==0,"deferred switch cannot affect a newer editor");
            f.service.info=info;f.service.onStartInput(info,true);f.service.onStartInputView(info,true);android.os.Handler.drain();
            check(f.service.keyboardSwitches==1&&"system".equals(f.service.keyboardId)&&f.service.keyboardSubtype==typing,"owned editor switches once to enabled system typing keyboard");
            android.view.inputmethod.EditorInfo restart=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(restart);
            f.service.info=restart;f.service.onStartInput(restart,true);android.os.Handler.drain();
            check(f.service.keyboardSwitches==1&&field(f.service,"session")==null&&f.writes==0,"restart cannot re-switch or authorize host input");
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
                    check(field(f.service,"session")==null&&f.writes==0&&((android.widget.Button)field(f.service,"draftLoad")).getVisibility()==8,"own editor never grants host session or adoption");
                    editorAction(a,"保存为待接纳草稿").performClick();android.os.Handler.drain();android.view.inputmethod.EditorInfo savedInfo=new android.view.inputmethod.EditorInfo();edit.onCreateInputConnection(savedInfo);f.service.info=savedInfo;f.service.onStartInput(savedInfo,true);f.service.onStartInputView(savedInfo,true);check(drafts.pending(),"R1 fresh saved-source EditorInfo must preserve pending draft");
                    check(savedInfo!=info&&field(f.service,"session")==null&&f.writes==0,"new own no-learn connection never authorizes host session");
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
                ImeTextEditActivity a=localEditor();editorAction(a,"保存为待接纳草稿").performClick();android.os.Handler.drain();check(drafts.pending(),"saved local draft exists before cancel");a.onBackPressed();check(!drafts.pending(),"R3 saved draft Back must cancel source-owned pending");lifecycle(a,"onDestroy");
                for(String choice:Arrays.asList("done","cancel","new-owner")) {
                    ImeTextEditActivity saved=localEditor();editorAction(saved,"保存为待接纳草稿").performClick();android.os.Handler.drain();
                    if(choice.equals("done")){editorAction(saved,"完成返回").performClick();lifecycle(saved,"onDestroy");check(drafts.pending(),"Done preserves source pending draft");drafts.clear();}
                    else if(choice.equals("cancel")){Method cancel=ImeTextEditActivity.class.getDeclaredMethod("cancel");cancel.setAccessible(true);cancel.invoke(saved);check(!drafts.pending(),"saved cancel action clears source pending");lifecycle(saved,"onDestroy");}
                    else {drafts.begin("new pending",false,null);Object owner=new Object();org.llmasr.minimal.platform.ImeTextEditDraft.Ticket t=drafts.claim(owner);drafts.save(t,owner,"new saved",(s,m)->{});saved.onBackPressed();lifecycle(saved,"onDestroy");check(drafts.pending()&&drafts.adopt().equals("new saved"),"old Activity cannot cancel newer owner pending");}
                }
            } else if(mode.equals("r4")) {
                ImeTextEditActivity a=localEditor();set(a,"picker",true);lifecycle(a,"onPause");lifecycle(a,"onStop");lifecycle(a,"onResume");
                check(!drafts.active((org.llmasr.minimal.platform.ImeTextEditDraft.Ticket)field(a,"ticket"),a),"R4 picker then ordinary stop must revoke editor");lifecycle(a,"onDestroy");
                ImeTextEditActivity genuine=localEditor();set(genuine,"picker",true);set(genuine,"pickerDeadline",android.os.SystemClock.elapsedRealtime()+5000);lifecycle(genuine,"onPause");lifecycle(genuine,"onResume");check(drafts.active((org.llmasr.minimal.platform.ImeTextEditDraft.Ticket)field(genuine,"ticket"),genuine),"bounded picker pause/resume without stop retains editor");genuine.onBackPressed();lifecycle(genuine,"onDestroy");
                ImeTextEditActivity late=localEditor();set(late,"picker",true);set(late,"pickerDeadline",0L);lifecycle(late,"onPause");lifecycle(late,"onResume");check(!drafts.active((org.llmasr.minimal.platform.ImeTextEditDraft.Ticket)field(late,"ticket"),late),"late picker return rechecks deadline without queued timer");lifecycle(late,"onDestroy");
                ImeTextEditActivity abandoned=localEditor();set(abandoned,"picker",true);lifecycle(abandoned,"onPause");((Runnable)field(abandoned,"clearPickerTransition")).run();check(!drafts.active((org.llmasr.minimal.platform.ImeTextEditDraft.Ticket)field(abandoned,"ticket"),abandoned),"unreturned picker timeout revokes retained editor");lifecycle(abandoned,"onDestroy");
            } else try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
                ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("review-policy").toFile());set(f.graph,"imeHistory",store);
                try {
                    store.append("review selected");snapshot(store);openCards(f,store);android.widget.Button c=card(f);Field lf=android.widget.Button.class.getDeclaredField("listener");lf.setAccessible(true);android.view.View.OnClickListener old=(android.view.View.OnClickListener)lf.get(c);
                    if(mode.equals("r2")){
                        byte[] before=Files.readAllBytes(f.graphRoot.resolve("review-policy/ime-history-v1.bin"));android.app.KeyguardManager.locked=true;old.onClick(c);check(f.writes==0,"R2 locked retained history click must not input");
                        android.app.KeyguardManager.locked=false;c.performLongClick();android.widget.Button copy=menuButton(f,"复制此条文字历史"),delete=menuButton(f,"删除此条文字历史，无法撤销"),edit=menuButton(f,"编辑此条文字历史");
                        int copied=android.content.ClipboardManager.writes;android.app.KeyguardManager.locked=true;
                        for(android.widget.Button b:Arrays.asList(copy,delete,edit))((android.view.View.OnClickListener)lf.get(b)).onClick(b);
                        snapshot(store);check(android.content.ClipboardManager.writes==copied&&Arrays.equals(before,Files.readAllBytes(f.graphRoot.resolve("review-policy/ime-history-v1.bin")))&&f.writes==0,"locked menu actions cannot copy mutate or launch edit");
                        android.app.KeyguardManager.locked=false;f.service.onStartInputView(f.service.info,false);openCards(f,store);c=card(f);f.service.connectionEvent=()->android.app.KeyguardManager.locked=true;c.performClick();check(f.writes==0,"lock during connection getter cannot cross final commit boundary");f.service.connectionEvent=()->{};
                        android.app.KeyguardManager.locked=false;f.service.onStartInputView(f.service.info,false);f.button("查看最近50条文字").performClick();snapshot(store);android.app.KeyguardManager.locked=true;android.os.Handler.drain();android.widget.LinearLayout panel=(android.widget.LinearLayout)field(f.service,"historyPanel");check(panel.children.size()==1&&((android.widget.TextView)panel.children.get(0)).getText().toString().contains("正在加载"),"locked async callback cannot publish history body");
                        android.app.KeyguardManager.locked=false;f.service.onStartInputView(f.service.info,false);int reads=f.service.connectionReads;android.app.KeyguardManager.locked=true;f.button("查看最近50条文字").performClick();check(!(boolean)field(f.service,"historyOpen")&&f.service.connectionReads==reads,"locked history entry rejects before connection read");
                    }
                    else {c.performLongClick();menuButton(f,"取消文字操作").performClick();old.onClick(c);check(f.writes==0,"menu cancellation must reject old retained click");android.widget.Button fresh=card(f);fresh.performClick();check(f.writes==1,"R5 new non-touch click after menu cancel must work");
                        if(c.touch!=null){c.touch.onTouch(c,pointer(1,4,100,100));old.onClick(c);}check(f.writes==1,"old gesture tail cannot input after new non-touch authorization");}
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
                android.widget.EditText editor=(android.widget.EditText)field(a,"editor");editor.setText("activity local edited");android.widget.Button save=editorAction(a,"保存为待接纳草稿");
                Field listener=android.widget.Button.class.getDeclaredField("listener");listener.setAccessible(true);android.view.View.OnClickListener old=(android.view.View.OnClickListener)listener.get(save);
                if(mode.equals("save")){save.performClick();save.performClick();android.os.Handler.drain();check(drafts.pending()&&drafts.adopt().equals("activity local edited"),"Activity save creates only one pending local draft");}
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
    static void cardsTarget(boolean tap)throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("cards-target").toFile());set(f.graph,"imeHistory",store);
            try {
                for(int n=0;n<3;n++)store.append("synthetic card "+n);snapshot(store);
                f.button("查看最近50条文字").performClick();snapshot(store);android.os.Handler.drain();
                android.widget.LinearLayout panel=(android.widget.LinearLayout)field(f.service,"historyPanel");
                int start=historyHeader(f)==null?1:0;
                android.widget.LinearLayout row=(android.widget.LinearLayout)panel.children.get(start);
                if(!tap)check(panel.children.size()==start+2&&row.orientation==0&&row.children.size()==2&&historyButton(row.children.get(1)).getText().toString().equals("synthetic card 1"),"history cards must use two equal columns");
                else {
                    String preview=f.original.preview();android.widget.Button card=historyButton(row.children.get(0));
                    card.performClick();card.performClick();
                    check(f.writes==1&&f.original.preview().equals(preview),"history card explicitly commits once without replacing preview");
                }
            }finally{shutdown(store);}
        }
    }
    static void deliverCardTouch(android.widget.Button c,int action,float screenX,float screenY) {
        // Model the local-X adjustment Android applies when a translated child receives touch.
        android.view.MotionEvent event=pointer(action,4,screenX-c.translationX,screenY);
        event.rawOffsetX=c.translationX;
        c.touch.onTouch(c,event);
    }
    static void cardsSlideVisual(String mode)throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            ImeHistoryStore store=new ImeHistoryStore(()->f.graphRoot.resolve("slide-cards").toFile());set(f.graph,"imeHistory",store);
            try {
                store.append("neighbor");store.append("selected");String id=snapshot(store).records.get(0).id;openCards(f,store);
                android.widget.Button c=card(f);c.width=120;
                if(mode.equals("text")){check(c.icon==null,"history cards must show text without a checkmark");return;}
                deliverCardTouch(c,0,200,100);
                deliverCardTouch(c,2,202,100);check(c.translationX==0f,"within slop must not move the card");
                if(mode.equals("vertical")) {
                    deliverCardTouch(c,2,210,160);deliverCardTouch(c,2,280,160);
                    check(c.translationX==0f&&!c.animate().running,"vertical scroll must not move or animate the card");
                    deliverCardTouch(c,1,280,160);
                } else {
                    float sign=mode.equals("delete-right")?1f:-1f;
                    deliverCardTouch(c,2,200+sign*24,100);
                    check(c.translationX==sign*24,"card must follow horizontal finger movement");
                    deliverCardTouch(c,2,200+sign*30,100);
                    check(c.translationX==sign*30,"continued drag uses screen coordinates despite card translation");
                    android.widget.FrameLayout slot=(android.widget.FrameLayout)c.parent;
                    check(slot.getClipChildren()&&slot.disallow&&((android.widget.LinearLayout.LayoutParams)slot.layoutParams).weight==1f,"weighted card slot clips swipe and disallows parent intercept");
                    if(mode.startsWith("delete")) {
                        deliverCardTouch(c,2,200+sign*80,100);
                        check(c.translationX==sign*80&&snapshot(store).records.size()==2,"drag past threshold does not delete before release");
                        deliverCardTouch(c,1,200+sign*80,100);
                        check(!c.animate().running&&c.translationX==sign*80,"accepted swipe holds its offset until storage responds");
                        snapshot(store);android.os.Handler.drain();
                        check(card(f)!=c&&card(f).translationX==0f&&snapshot(store).records.stream().noneMatch(r->r.id.equals(id)),"only the selected card disappears after successful save");
                    } else {
                        if(mode.equals("multi"))c.touch.onTouch(c,new android.view.MotionEvent(5,1,new int[]{4,5},new float[]{100,110},new float[]{100,100}));
                        else deliverCardTouch(c,mode.equals("cancel")?3:1,200+sign*30,100);
                        check(c.animate().running&&c.animate().targetX==0f&&c.animate().duration>0&&c.translationX==sign*30,"cancelled or short swipe animates back instead of snapping");
                        if(mode.equals("restart")) {
                            deliverCardTouch(c,0,200,100);check(c.translationX==0f&&!c.animate().running,"new touch cancels prior rebound and starts at rest");
                            deliverCardTouch(c,3,200,100);
                        } else c.animate().finishForHost();
                        check(c.translationX==0f,"rebound restores original position");
                    }
                }
                check(f.writes==0&&snapshot(store).records.size()==(mode.startsWith("delete")?1:2),"swipe feedback does not commit text or delete unqualified records");
            }finally{shutdown(store);}
        }
    }
    static void layoutTarget()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            android.view.ViewGroup root=(android.view.ViewGroup)f.root.children.get(0);
            android.view.View history=(android.view.View)field(f.service,"historyScroll");
            check(history.parent==root,"history viewport must replace root content below toolbar");
        }
    }
    static android.view.MotionEvent pointer(int action,int id,float x,float y) {
        return new android.view.MotionEvent(action,0,new int[]{id},new float[]{x},new float[]{y});
    }
    static void hiddenGrips()throws Exception {
        try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()) {
            try {
            f.root.width=800;f.root.height=600;f.service.getWindow().getWindow().decor.width=900;f.service.getWindow().getWindow().decor.height=700;
            f.button("悬浮输入法").performClick();android.os.Handler.drain();f.root.dispatchLayout();
            f.root.measure(android.view.View.MeasureSpec.makeMeasureSpec(800,1073741824),android.view.View.MeasureSpec.makeMeasureSpec(600,1073741824));f.root.dispatchLayout();f.root.dispatchLayout();
            org.llmasr.minimal.ime.ImePanelGeometry geometry=(org.llmasr.minimal.ime.ImePanelGeometry)field(f.service,"panelGeometry");
            android.view.ViewGroup footer=(android.view.ViewGroup)field(f.service,"floatingFooter");
            android.content.SharedPreferences prefs=f.service.getSharedPreferences("ime_panel_ui",0);
            for(int i=0;i<3;i++) {
                android.view.View grip=footer.children.get(i);android.view.View.OnTouchListener touch=grip.touch;
                android.view.View.AccessibilityDelegate delegate=grip.accessibilityDelegate;
                String before=geometry.snapshot();int writes=prefs.writes;
                f.button("查看最近50条文字").performClick();
                int reads=f.service.connectionReads; // Opening binds the initiating host; hidden grips must not fetch it.
                check(!touch.onTouch(grip,pointer(0,3,200,200)),"hidden retained grip must reject new DOWN");
                touch.onTouch(grip,pointer(2,3,260,250));touch.onTouch(grip,pointer(1,3,260,250));
                check(!delegate.performAccessibilityAction(grip,i==1?0x01020002:0x01020006,null),"hidden retained grip must reject accessibility action");
                check(geometry.snapshot().equals(before)&&geometry.getActivePointer()==-1&&prefs.writes==writes&&f.service.connectionReads==reads&&f.writes==0,"hidden callbacks cannot move resize persist or read editor");
                historyBack(f).performClick();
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
                f.button("查看最近50条文字").performClick();snapshot(store);android.os.Handler.drain();assertHistoryLayout(f,true);
                android.widget.LinearLayout list=(android.widget.LinearLayout)field(f.service,"historyPanel");
                check(list.children.size()==1&&((android.widget.TextView)list.children.get(0)).getText().toString().contains("读取失败"),"unavailable UI must distinguish failed reread from empty");
                historyBack(f).performClick();check(f.original.valid()&&f.writes==0,"unavailable history return preserves session");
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
                    ((android.widget.Button)field(service,"record")).performClick();
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);Thread worker=r.worker.get();
                    while(worker.isAlive()&&System.nanoTime()<deadline){android.os.Handler.drain();worker.join(5);}r.join();service.onDestroy();
                    check(Files.isDirectory(root),"owned fixture root exists");
                }
                ImeHistoryStore.Snapshot s=snapshot(store);check(s.available&&s.records.size()==1&&s.records.get(0).originalText.equals("synthetic publication"),"cold Service append persists through Android graph port");
            } else {
                AsrImeService service=new AsrImeService();set(service,"alive",true);set(service,"graph",graph);set(service,"controller",new ImeController(new TaskCoordinator(Runnable::run),null,()->{}));
                service.onStartInputView(service.info,false);service.onCreateInputView();
                ((android.widget.Button)field(service,"historyButton")).performClick();snapshot(store);android.os.Handler.drain();
                android.widget.LinearLayout panel=(android.widget.LinearLayout)field(service,"historyPanel");
                check(panel.children.size()==1&&historyButton(((android.widget.LinearLayout)panel.children.get(0)).children.get(0)).getText().toString().equals("synthetic publication"),"fresh process history loads compatible bytes before warmup");service.onDestroy();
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

        switch(args.length==0?"all":args[0]){case "history-popover":historyPopover();break;case "editor-keyboard":editorKeyboard();break;case "cards-text":cardsSlideVisual("text");break;case "cards-slide-target":cardsSlideVisual("short");break;case "parallel":parallel();break;case "publication":publication();break;case "history":history();boundedIo();break;case "orphans":orphanRecovery();break;case "history-ui":serviceHistory();historyStates();break;case "r1":case "r2":case "r3":case "r4":case "r5":reviewTarget(args[0]);break;case "review-repair":for(String r:Arrays.asList("r1","r2","r3","r4","r5"))reviewTarget(r);break;case "editing-store":editingStore();break;case "editing-draft":editingDraft();break;case "editing-policy":editingPolicy();break;case "editing-and-cards":editingPolicy();cardsPolicy();break;case "cards-height":cardsHeight();break;case "cards-policy":cardsPolicy();break;case "cards-target":cardsTarget(false);break;case "tap-target":cardsTarget(true);break;case "layout-target":layoutTarget();break;case "panel-restart":serviceHistory();historyStates();failureStages();androidPortBoundaries();hiddenGrips();metadataErrors();break;case "repair-mutants":repairMutants();break;case "terminal-faults":captureTerminalFaults();break;default:history();orphanRecovery();boundedIo();parallel();publication();actualBackendParallel();captureTerminalFaults();serviceHistory();historyStates();}
        System.out.println("PASS IME history and actual parallel capture production contracts (host only)");
    }
}
