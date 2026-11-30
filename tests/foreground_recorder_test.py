#!/usr/bin/env python3
"""Run real capture + real gate/PCM with fake Android media; NOT microphone acceptance."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'android/app/src/org/llmasr/minimal/audio'
STUBS = {
    'android/media/AudioFormat.java': '''package android.media;
public class AudioFormat { public static final int CHANNEL_IN_MONO=1,ENCODING_PCM_16BIT=2; }
''',
    'android/media/MediaRecorder.java': '''package android.media;
public class MediaRecorder { public static class AudioSource { public static final int MIC=1; } }
''',
    'android/os/SystemClock.java': '''package android.os;
public class SystemClock { public static long elapsedRealtime(){return 1;} public static void sleep(long n){} }
''',
    'android/media/AudioRecord.java': '''package android.media;
import org.llmasr.minimal.audio.RecordingControl;
public class AudioRecord {
public static final int STATE_INITIALIZED=1,RECORDSTATE_RECORDING=3,READ_NON_BLOCKING=1;
public static String fail=""; public static int made,starts,reads,stops,releases;
public interface Read { int run(short[] b,int n,int mode); }
public static Read liveRead; public static Runnable beforeRelease=()->{};
public static RecordingControl control; public static final AssertionError fatal=new AssertionError("fixture fatal");
static void hit(String phase){if(fail.equals(phase))throw new SecurityException("content://PRIVATE/secret");}
public static void reset(String phase,RecordingControl c){fail=phase;control=c;made=starts=reads=stops=releases=0;}
public static int getMinBufferSize(int a,int b,int c){hit("minimum");return 6400;}
public AudioRecord(int a,int b,int c,int d,int e){hit("constructor");made++;}
public int getState(){hit("state");return STATE_INITIALIZED;} public int getSampleRate(){return 16000;}
public void startRecording(){starts++;hit("start");}
public int getRecordingState(){hit("recordingState");return starts>0?RECORDSTATE_RECORDING:0;}
public int read(short[] b,int o,int n,int mode){reads++;if(fail.equals("fatal"))throw fatal;
hit("read");if(liveRead!=null)return liveRead.run(b,n,mode);if(fail.equals("live-cap"))return 1599;control.stop();return n;}
public void stop(){stops++;if(fail.equals("illegalStop"))throw new IllegalStateException();hit("stop");}
public void release(){beforeRelease.run();releases++;hit("release");}
}
''',
    'RecorderContractTest.java': '''import org.llmasr.minimal.audio.*;
import android.media.AudioRecord; import java.io.IOException; import java.util.concurrent.CancellationException;
public class RecorderContractTest {
static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
public static void main(String[] args)throws Exception{
String phase=args[0]; RecordingControl c=new RecordingControl();AudioRecord.reset(phase,c);
if(phase.startsWith("live-")) { live(phase,c); return; }
if(phase.equals("cancel"))c.cancel();
Throwable observed=null;byte[] result=null;
try{result=ForegroundRecorder.capture(c,s->{});}catch(Throwable t){observed=t;}
check(c.released(),"captureReleased acknowledgement must survive every exit");
int expectedMade=(phase.equals("minimum")||phase.equals("constructor")||phase.equals("cancel"))?0:1;
check(AudioRecord.made==expectedMade,"constructor identity");
check(AudioRecord.releases==expectedMade,"created recorder released exactly once even after stop/state failure");
if(phase.equals("cancel")){
check(observed instanceof CancellationException,"cancel stays cancellation");
check(AudioRecord.starts==0 && !c.tryCommitInference(),"cancel wins before create/start/commit");
}else if(phase.equals("fatal")){
check(observed==AudioRecord.fatal,"Error must propagate, not normalize");
}else if(phase.equals("success")||phase.equals("illegalStop")){
check(observed==null && result!=null && result.length==3244,"success retains real PCM/WAV");
check(AudioRecord.starts==1 && AudioRecord.reads==1 && AudioRecord.stops==1,"start/read/stop once");
check(c.tryCommitInference(),"normal gate commit after release");
}else{
check(observed instanceof IOException,"permission "+phase+" must be normalized IOException, got "+
(observed==null?"none":observed.getClass().getName()));
check("麦克风权限不可用，请重新授权后重试".equals(observed.getMessage()),"fixed safe permission message");
check(observed.getCause()==null && observed.getSuppressed().length==0,"no raw permission cause/URI retained");
if(phase.equals("minimum")||phase.equals("constructor")||phase.equals("state")||phase.equals("start"))
check(!c.tryCommitInference(),"failed start cannot commit");
}
System.out.println("PASS production capture fake Android phase="+phase+" (NOT device)");
}
static void live(String phase,RecordingControl control)throws Exception {
int[] samples={0}; boolean cap=phase.equals("live-cap"), overflow=phase.equals("live-overflow");
IOException expected=new IOException("bounded sink failed");
try {
 int total=ForegroundRecorder.captureLive(control,s->{},control::start,(offset,pcm,count)->{
    check(offset==samples[0]&&count>0&&count<=pcm.length,"contiguous real PCM while hardware owned");
    check(!control.released(),"no PCM after release");
    if(overflow)throw expected;
    samples[0]+=count;
 });
 check(!overflow && total==samples[0]&&total==(cap?480000:1600),"real count must clip the final cap chunk");
} catch(IOException e) { check(overflow&&e==expected,"sink error must keep its identity"); }
check(AudioRecord.starts==1&&AudioRecord.releases==1&&control.released(),"live capture really released");
check(control.manuallyStopped()==(!cap&&!overflow),"cap and overflow never impersonate manual EOF");
System.out.println("PASS production capture fake Android phase="+phase+" (NOT device)");
}}
''',
    'org/llmasr/minimal/transcription/CapturePriorityContractTest.java': '''
package org.llmasr.minimal.transcription;
import android.media.AudioRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.llmasr.minimal.audio.*;
import org.llmasr.minimal.task.TaskCoordinator;

public final class CapturePriorityContractTest {
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    static boolean within(CountDownLatch latch) {
        try {return latch.await(5,TimeUnit.SECONDS);}
        catch(InterruptedException e){throw new AssertionError(e);}
    }
    static void await(CountDownLatch latch,String stage){check(within(latch),stage);}
    static SpeechSegmenter segmenter(SpeechSegmenter.Scorer scorer,AtomicInteger published){
        return new SpeechSegmenter(new SpeechSegmenter.Policy(.7f,.3f,1,1,0,0,1,1600),scorer,s->published.incrementAndGet());
    }
    static int capture(RecordingControl control,RecordingControl.StartGate start,ForegroundRecorder.PcmSink sink){
        try {return ForegroundRecorder.captureLive(control,s->{},start,sink);}
        catch(IOException failure){throw new UncheckedIOException(failure);}
    }
    static void priority()throws Exception {
        RecordingControl control=new RecordingControl(); AudioRecord.reset("",control);
        TaskCoordinator owner=new TaskCoordinator();
        CountDownLatch platformEntered=new CountDownLatch(1), unblockPlatform=new CountDownLatch(1),
            secondEnqueued=new CountDownLatch(1), releaseEntered=new CountDownLatch(1), finishRelease=new CountDownLatch(1);
        AtomicBoolean probe=new AtomicBoolean(), allowed=new AtomicBoolean(true);
        AtomicInteger published=new AtomicInteger(), offered=new AtomicInteger();
        AtomicReference<Throwable> result=new AtomicReference<>();
        Thread[] worker={null}; // Only read/written by the worker when probe is set.
        LiveRecording live=new LiveRecording(control,()->{
            if(probe.get()&&Thread.currentThread()==worker[0]){
                check(Thread.holdsLock(control),"worker permission must hold the original arbitration gate");
                platformEntered.countDown();
                // Bound cleanup even if the outer fixture itself fails. Red and green share budgets.
                try {check(unblockPlatform.await(20,TimeUnit.SECONDS),"release blocked fake permission");}
                catch(InterruptedException e){throw new AssertionError(e);}
            }
            return allowed.get();
        });
        AudioRecord.liveRead=(pcm,n,mode)->{
            check(mode==AudioRecord.READ_NON_BLOCKING,"production must read nonblocking");
            if(AudioRecord.reads<=2)return n;
            return 0;
        };
        AudioRecord.beforeRelease=()->{releaseEntered.countDown();await(finishRelease,"finish real recorder release");};
        SpeechSegmenter cut=segmenter((pcm,n)->{probe.set(true);live.checkActive();return 1f;},published);
        check(owner.submit(()->{
            worker[0]=Thread.currentThread();
            try {live.run((start,sink)->capture(control,start,(at,pcm,n)->{
                sink.accept(at,pcm,n);
                check(at==offered.getAndAdd(n),"continuous offered PCM");
                if(at==0)await(platformEntered,"worker in permission before next read loop");
                if(at==1600)secondEnqueued.countDown();
            }),cut);} catch(Throwable failure){result.set(failure);}
        }),"worker owner admitted");
        boolean advanced=false;
        try {
            await(platformEntered,"worker holds gate inside permission check");
            advanced=within(secondEnqueued);
            check(owner.isBusy()&&!owner.submit(()->{}),"blocked permission retains the worker");
            if(advanced)check(AudioRecord.reads>=2&&offered.get()==3200,"actual next read and successful PCM enqueue");
        } finally {
            allowed.set(false);unblockPlatform.countDown();
            try {
                await(releaseEntered,"actual recorder must enter release after permission veto");
                check(owner.isBusy()&&AudioRecord.releases==0&&!owner.submit(()->{}),"no owner release before hardware");
            } finally {finishRelease.countDown();owner.awaitFree();}
        }
        check(result.get() instanceof CancellationException&&published.get()==0,"revocation prevents late scorer/publish success");
        check(AudioRecord.starts==1&&AudioRecord.stops==1&&AudioRecord.releases==1&&control.released(),"actual stop/release acknowledged exactly once");
        check(advanced,"capture read and PCM enqueue stalled behind worker permission monitor");
    }
    static void deniedStart(){
        RecordingControl control=new RecordingControl();AudioRecord.reset("",control);
        AudioRecord.liveRead=null;AudioRecord.beforeRelease=()->{};
        AtomicInteger published=new AtomicInteger();
        Thread worker=Thread.currentThread();LiveRecording live=new LiveRecording(control,()->Thread.currentThread()==worker);
        try {
            live.run((start,sink)->capture(control,start,sink),segmenter((pcm,n)->1f,published));
            throw new AssertionError("revoked hardware startup admitted");
        } catch(CancellationException expected) { /* worker remained eligible but hardware was denied */ }
        check(AudioRecord.made==1&&AudioRecord.starts==0&&AudioRecord.reads==0&&AudioRecord.releases==1&&control.released()&&published.get()==0,
            "pre-start veto never starts hardware or publishes");
    }
    public static void main(String[] args)throws Exception {
        priority();deniedStart();System.out.println("PASS actual recorder read+enqueue during blocked worker permission, revoke/release/owner and pre-start veto (NOT device)");
    }
}
''',
}


def compile_capture(root, source):
    paths = []
    for name, text in STUBS.items():
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        paths.append(path)
    actual = [BASE / ('ForegroundRecorder' + ext) for ext in ('.java', '.kt') if (BASE / ('ForegroundRecorder' + ext)).is_file()]
    if len(actual) != 1:
        raise AssertionError('missing/duplicate capture source')
    production = root / actual[0].name
    production.write_text(source)
    gate = [BASE / ('RecordingControl' + ext) for ext in ('.java', '.kt')
            if (BASE / ('RecordingControl' + ext)).is_file()]
    if len(gate) != 1:
        raise AssertionError('missing/duplicate RecordingControl source')
    paths += [production, gate[0], BASE / 'PcmWave.kt', BASE / 'WaveInput.java', BASE / 'SpeechSegmenter.kt',
              BASE.parent / 'transcription/LiveRecording.kt', BASE.parent / 'task/TaskCoordinator.kt']
    classes = root / 'classes'
    result = subprocess.run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '',
                             *map(str, paths)], capture_output=True, text=True, timeout=150)
    if result.returncode:
        raise AssertionError('Compilation failure is NOT target red:\n' + result.stdout + result.stderr)
    return str(classes) + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar'


class RecorderTests(unittest.TestCase):
    def test_permission_revocation_and_cleanup(self):
        with tempfile.TemporaryDirectory(prefix='recorder-contract-') as temporary:
            actual = [BASE / ('ForegroundRecorder' + ext) for ext in ('.java', '.kt') if (BASE / ('ForegroundRecorder' + ext)).is_file()]
            self.assertEqual(len(actual), 1, 'unique real capture source')
            cp = compile_capture(Path(temporary), actual[0].read_text())
            for phase in ('minimum', 'constructor', 'state', 'start', 'read', 'recordingState',
                          'stop', 'release', 'cancel', 'fatal', 'success', 'illegalStop',
                          'live-manual', 'live-cap', 'live-overflow'):
                with self.subTest(phase=phase):
                    result = subprocess.run(['java', '-cp', cp, 'RecorderContractTest', phase],
                                            capture_output=True, text=True, timeout=10)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    print(result.stdout.strip())
            priority = subprocess.run(['java', '-cp', cp, 'org.llmasr.minimal.transcription.CapturePriorityContractTest'],
                                      capture_output=True, text=True, timeout=40)
            self.assertEqual(priority.returncode, 0, priority.stderr)
            print(priority.stdout.strip())


if __name__ == '__main__':
    unittest.main()
