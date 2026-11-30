package org.llmasr.minimal.transcription;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.llmasr.minimal.audio.RecordingControl;
import org.llmasr.minimal.audio.SpeechSegmenter;
import org.llmasr.minimal.task.TaskCoordinator;

/** Actual live queue, segmenter, text gate and task owner; a deterministic capture/ASR port, not Android. */
public final class LiveRecordingContractTest {
    private static final int FRAME = 512, MAX = 480000;
    private static final short[] PCM = new short[1600];
    private static short sample(int n) { return (short)(n*379); }
    private static final SpeechSegmenter.Policy POLICY = new SpeechSegmenter.Policy(.7f,.3f,1,1,0,0,1,1600);
    private static void check(boolean b, String label) { if(!b)throw new AssertionError(label); }
    private static void await(CountDownLatch latch) {
        try { check(latch.await(5,TimeUnit.SECONDS),"fixture terminal handshake"); }
        catch(InterruptedException x) { throw new AssertionError(x); }
    }

    private static void blockedConsumer(String mode) throws Exception {
        RecordingControl control=new RecordingControl();
        AtomicBoolean permission=new AtomicBoolean(true);
        LiveRecording live=new LiveRecording(control,permission::get);
        CountDownLatch scoring=new CountDownLatch(1), canContinue=new CountDownLatch(1), captureExited=new CountDownLatch(1);
        AtomicReference<Throwable> failed=new AtomicReference<>();
        TaskCoordinator owner=new TaskCoordinator();
        AtomicBoolean published=new AtomicBoolean();
        SpeechSegmenter cut=new SpeechSegmenter(POLICY,(pcm,valid)->1f,seg->{
            scoring.countDown(); await(canContinue);
            live.publish(()->{published.set(true);return true;});
        });
        check(owner.submit(()->{
            try { live.run((gate,sink)->{
                try {
                    check(gate.start(()->{}),"hardware starts for actual request");
                    sink.accept(0,PCM,1600); sink.accept(1600,PCM,1600);
                    await(scoring);
                    if(mode.equals("overflow")) for(int i=0;i<64;i++)sink.accept(3200+i*FRAME,PCM,FRAME);
                    return 3200;
                } catch(IOException io) { throw new java.io.UncheckedIOException(io); }
                finally { control.captureReleased(); captureExited.countDown(); }
            },cut); } catch(Throwable outcome) { failed.set(outcome); }
        }),"request admitted");
        try {
            await(scoring); await(captureExited);
            check(owner.isBusy() && !owner.submit(()->{}),"capture completed without unblocking ASR; owner retained");
            if(mode.equals("permission"))permission.set(false);
            if(mode.equals("cancel"))control.cancel();
        } finally { canContinue.countDown(); }
        owner.awaitFree();
        Throwable error=failed.get();
        check(!published.get() && control.released(),"no late result; hardware released");
        if(mode.equals("overflow"))check(error instanceof IOException && error.getMessage().contains("缓冲已满"),"explicit overflow");
        else check(error instanceof CancellationException,"permission/cancel failure");
    }

    private static void exactCapacity(int total) throws Exception {
        RecordingControl control=new RecordingControl();
        AtomicReference<Thread> producer=new AtomicReference<>();
        AtomicBoolean hardwareActive=new AtomicBoolean(), releasedNotified=new AtomicBoolean();
        LiveRecording live=new LiveRecording(control,()->{
            if(Thread.currentThread()==producer.get())check(!hardwareActive.get(),"capture callback must not query platform after hardware start");
            return true;
        });
        TaskCoordinator owner=new TaskCoordinator();
        CountDownLatch busyNative=new CountDownLatch(1), allowNative=new CountDownLatch(1), allOffered=new CountDownLatch(1);
        AtomicReference<Throwable> failure=new AtomicReference<>();
        List<Short> observed=new ArrayList<>();
        AtomicBoolean firstFrame=new AtomicBoolean(true);
        SpeechSegmenter segmenter=new SpeechSegmenter(POLICY,(pcm,count)->{
            if(firstFrame.getAndSet(false)){busyNative.countDown();await(allowNative);live.checkCapture();}
            return 1f;
        }, segment->{for(short x:segment.getPcm())observed.add(x);});
        check(owner.submit(()->{try{ live.run((gate,sink)->{
            producer.set(Thread.currentThread()); short[] read=new short[73];
            try {
                check(gate.start(()->hardwareActive.set(true)),"actual start gate");
                int at=0;
                while(at<total){
                    // Cross a slot boundary after 1599; recycle the read buffer immediately.
                    int n=at==1599?2:at<1599?Math.min(31,1599-at):Math.min(73,total-at);
                    for(int k=0;k<n;k++)read[k]=sample(at+k);
                    sink.accept(at,read,n);Arrays.fill(read,(short)0);at+=n;
                    if(at==1601)await(busyNative); // first slot stays in-flight for the entire burst
                }
                return at;
            }catch(IOException e){throw new java.io.UncheckedIOException(e);}
            finally {control.captureReleased();releasedNotified.set(true);allOffered.countDown();}
        },segmenter); }catch(Throwable e){failure.set(e);} }),"exact-capacity request admitted");
        try {
            await(allOffered);
            if(!firstFrame.get())check(owner.isBusy()&&releasedNotified.get(),"producer terminal while ASR blocked");
        } finally {allowNative.countDown();}
        owner.awaitFree();
        check(total==25600?failure.get()==null:failure.get() instanceof IOException,"short-read sample capacity: "+failure.get());
        if(total==25600){check(observed.size()==total,"true sample count");for(int n=0;n<total;n++)check(observed.get(n)==sample(n),"sample continuity after caller reuse");}
        else check(observed.isEmpty()&&failure.get().getMessage().contains("缓冲已满"),"exact capacity overflow diagnostic and no late publication");
    }

    private static void discardPartial(boolean cancel) {
        RecordingControl control=new RecordingControl();
        LiveRecording live=new LiveRecording(control,()->true);
        java.util.concurrent.atomic.AtomicInteger scores=new java.util.concurrent.atomic.AtomicInteger();
        IOException denied=new IOException("platform read revoked");
        SpeechSegmenter cut=new SpeechSegmenter(POLICY,(pcm,count)->{scores.incrementAndGet();return 1f;},s->{throw new AssertionError("dirty tail emitted");});
        Throwable terminal=null;
        try {
            live.run((gate,sink)->{
                try {
                    check(gate.start(()->{}),"partial recording started");
                    sink.accept(0,PCM,700);
                    if(cancel){check(control.cancel(),"cancel pending partial");return 700;}
                    throw denied;
                } catch(IOException e){throw new java.io.UncheckedIOException(e);}
                finally {control.captureReleased();}
            },cut);
        } catch(Throwable observed){terminal=observed;}
        check(cancel?terminal instanceof CancellationException:terminal!=null&&terminal.getCause()==denied,"dirty EOF terminal and exception identity");
        check(scores.get()==0&&control.released(),"never flush a partial slot on abort");
    }

    private static void eof(boolean cap) {
        RecordingControl control=new RecordingControl(); LiveRecording live=new LiveRecording(control,()->true);
        List<Integer> end=new ArrayList<>();
        java.util.concurrent.Semaphore emitted = new java.util.concurrent.Semaphore(0);
        SpeechSegmenter cut=new SpeechSegmenter(POLICY,(pcm,valid)->{
            if(valid<FRAME)check(control.released(),"tail scored only after actual release");
            return 1f;
        },seg->{end.add(seg.getEndSample());emitted.release();});
        final int wanted=cap?MAX:2085;
        live.run((gate,sink)->{
            try {
                check(gate.start(()->{}),"started");
                for(int at=0;at<wanted;at+=1600){
                    int n=Math.min(1600,wanted-at);sink.accept(at,PCM,n);
                    if(at>=1600&&n==1600)check(emitted.tryAcquire(5,TimeUnit.SECONDS),"each full paced burst must be consumed");
                }
                if (!cap) control.stop();
                return wanted;
            } catch(IOException io) { throw new java.io.UncheckedIOException(io); }
            catch(InterruptedException interrupted){throw new AssertionError(interrupted);}
            finally { control.captureReleased(); }
        },cut);
        check(!end.isEmpty() && end.get(end.size()-1)==wanted,"clean exact EOF and real tail");
    }

    private static void textGate() {
        ResultState result=new ResultState(); result.setText("old");
        ResultState.LiveText one=result.beginLive();
        check(result.appendLive(one,0,0,512,"same。")&&result.appendLive(one,1,512,1024,"same。"),"equal text differs by ordinal");
        check(!result.appendLive(one,1,1024,1536,"late") && result.currentText().equals("old\nsame same"),"never duplicate ordinal");
        check(result.applyEdit(result.currentRevision(),"user")>0&&!result.appendLive(one,2,1024,1536,"late"),"edit wins");
        result.finishLive(one,2);
        ResultState.LiveText next=result.beginLive();
        result.endLive(one);
        check(!result.appendLive(one,0,0,512,"late")&&result.appendLive(next,0,0,512,"next。"),"new session rejects old token");
        check(result.currentText().equals("user\nnext"),"preserve user edit");
        result.clear();check(!result.appendLive(next,1,512,1024,"late"),"clear revokes publication");
        result.finishLive(next,1);check(result.currentText().isEmpty(),"clear revokes terminal punctuation");
    }
    private static void joins() {
        ResultState r=new ResultState(); r.setText("原文。\n");
        ResultState.LiveText t=r.beginLive();
        int i=0;
        check(r.appendLive(t,i++,0,512,"甲。中。"),"model punctuation");
        check(r.appendLive(t,i++,2000,3000,"字。"),"short gap");
        long revision=r.currentRevision();
        check(r.appendLive(t,i++,8000,9000,"")&&r.currentRevision()==revision,"empty output advances ordinal only");
        check(r.appendLive(t,i++,19000,19512,"乙。"),"16k gap from last text, not from empty segment");
        check(r.appendLive(t,i++,40000,40512,"？丙？！"),"leading punctuation owns boundary");
        check(r.appendLive(t,i++,40512,41024,"好……"),"ellipsis stays");
        check(r.appendLive(t,i++,41024,41536,"好。。"),"double stop stays");
        check(r.appendLive(t,i++,41536,42048,"3.14."),"ASCII digits and period unchanged");
        check(r.appendLive(t,i++,42048,42560,"cafe\u0301"),"combining accent");
        check(r.appendLive(t,i++,42560,43072,"word。"),"word separator and final pending");
        check(r.appendLive(t,i++,43072,43584,null),"empty final advances ordinal");
        String body="原文。\n甲。中字。乙？丙？！好……好。。3.14.cafe\u0301 word";
        check(r.currentText().equals(body),"exact conservative paragraph: "+r.currentText());
        r.finishLive(t,i-1);check(r.currentText().equals(body),"wrong final ordinal no-op");
        r.finishLive(t,i);r.finishLive(t,i);check(r.currentText().equals(body+"。"),"final pending mark once");
        t=r.beginLive();check(r.appendLive(t,0,0,512,"𠀀。")&&r.appendLive(t,1,512,1024,"汉"),"astral Han");
        check(r.currentText().endsWith("\n𠀀汉"),"no spaces inside CJK");
    }

    public static void main(String[] args) throws Exception {
        for(String mode:Arrays.asList("overflow","permission","cancel"))blockedConsumer(mode);
        exactCapacity(25600);exactCapacity(25601);
        discardPartial(false);discardPartial(true);
        eof(false);eof(true);textGate();joins();
        System.out.println("PASS live production handoff/segmenter/owner/text: 25600/25601 samples including in-flight, clean/dirty tail, overflow/cancel/revoke and ordered append");
    }
}
