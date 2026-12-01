#!/usr/bin/env python3
"""Real Service + typed controller presentation; host Canvas commands, not device pixels."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import time

ROOT = Path(__file__).resolve().parents[1]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


mixed = load('_ime_ui_mixed', ROOT / 'tests/kotlin_next_migration_test.py')
lifecycle = load('_ime_ui_lifecycle', ROOT / 'tests/mixed_compiler_lifecycle.py')
owned = mixed.owned


def require(value, message):
    if not value:
        raise AssertionError(message)


HARNESS = r'''import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;import java.lang.reflect.*;
import android.view.*;import android.widget.*;import org.llmasr.minimal.*;import org.llmasr.minimal.ime.*;import org.llmasr.minimal.audio.*;import org.llmasr.minimal.task.*;
public class ImeUiContractTest {
static void check(boolean v,String s){if(!v)throw new AssertionError(s);}
static Object field(Object a,String n)throws Exception{Field f=a.getClass().getDeclaredField(n);f.setAccessible(true);return f.get(a);}
static void set(Object a,String n,Object v)throws Exception{Field f=a.getClass().getDeclaredField(n);f.setAccessible(true);f.set(a,v);}
static void render(AsrImeService s)throws Exception{Method m=AsrImeService.class.getDeclaredMethod("render");m.setAccessible(true);m.invoke(s);}
static Button button(AsrImeService s,String name)throws Exception{Button b=(Button)field(s,name);check(b.isVisibleForHost(),"required IME action remains visible");return b;}
static void reachable(Button b,String message){check(b!=null&&b.isVisibleForHost()&&b.isEnabled(),message);}
static void actions(View v){if(!v.isVisibleForHost())return;if(v instanceof Button){Button b=(Button)v;check(b.getContentDescription()!=null&&!b.getContentDescription().toString().isEmpty()&&b.getContentDescription().equals(b.getTooltipText())&&b.minimumWidth>=48&&b.minimumHeight>=48,"every visible action has semantic description and 48dp target");check(b.icon!=null&&b.icon.isStateful(),"font independent stateful drawable");b.icon.setState(new int[]{android.R.attr.state_enabled});b.icon.setState(new int[]{});android.graphics.Canvas canvas=new android.graphics.Canvas();b.icon.draw(canvas);check(canvas.commands>0,"real icon emits drawing commands");}if(v instanceof ViewGroup)for(View child:((ViewGroup)v).children)actions(child);}
static Button find(View v,String d){if(!v.isVisibleForHost())return null;if(v instanceof Button&&d.equals(String.valueOf(v.getContentDescription())))return(Button)v;if(v instanceof ViewGroup)for(View c:((ViewGroup)v).children){Button b=find(c,d);if(b!=null)return b;}return null;}
static final class Fixture implements AutoCloseable {
final AsrImeService service=new AsrImeService();final List<Runnable> jobs=new ArrayList<>();final TaskCoordinator owner=new TaskCoordinator(jobs::add);final AtomicReference<Throwable> failure=new AtomicReference<>();final CountDownLatch preparing=new CountDownLatch(1),allowPrepare=new CountDownLatch(1),capturing=new CountDownLatch(1),allowCapture=new CountDownLatch(1),nativeStarted=new CountDownLatch(1),allowNative=new CountDownLatch(1),hardwareEntered=new CountDownLatch(1),allowHardware=new CountDownLatch(1);Thread worker;boolean blockPrepare,blockCapture,blockNative,blockHardware,failPrepare,observe,blockModel,blockBeforeStart;int captures,nativeCalls,cleanups;final CountDownLatch beforeStart=new CountDownLatch(1),allowStart=new CountDownLatch(1);final CountDownLatch secondCapturing=new CountDownLatch(1),allowSecondCapture=new CountDownLatch(1),modelPreparing=new CountDownLatch(1),allowModel=new CountDownLatch(1);final ImeController controller;final ViewGroup root;
Fixture()throws Exception{controller=new ImeController(owner,new ImeController.Backend(){
public void requireModelReady(){}public void qualify(RecordingControl c,ImeController.Preparation p)throws Exception{p.update("opaque localized stage");preparing.countDown();if(blockPrepare)await(allowPrepare);if(failPrepare)throw new java.io.IOException("synthetic-safe");}
public byte[] capture(RecordingControl c,ImeController.Progress p){throw new AssertionError("actual gated capture required");}
public void prepare(RecordingControl c,ImeController.Preparation p){modelPreparing.countDown();if(blockModel)await(allowModel);}
public byte[] captureWithStart(RecordingControl c,ImeController.Progress p,RecordingControl.StartGate gate){captures++;beforeStart.countDown();if(blockBeforeStart)await(allowStart);gate.start(()->{hardwareEntered.countDown();if(blockHardware)await(allowHardware);});capturing.countDown();try{if(captures==2){secondCapturing.countDown();await(allowSecondCapture);}else if(blockCapture)await(allowCapture);c.stop();return new byte[]{1};}finally{c.captureReleased();}}
public String transcribe(RequestContext r,byte[]w,String l){nativeCalls++;nativeStarted.countDown();if(blockNative)await(allowNative);return "public preview";}public void cleanup(RequestContext r){cleanups++;}},()->{if(observe)new android.os.Handler(android.os.Looper.getMainLooper()).post(()->{try{render(service);}catch(Exception e){throw new AssertionError(e);}});});
set(service,"graph",new AppGraph(owner));set(service,"controller",controller);set(service,"alive",true);service.onStartInputView(service.info,false);root=(ViewGroup)service.onCreateInputView();}
void begin(){ImeSession session;try{session=(ImeSession)field(service,"session");}catch(Exception e){throw new AssertionError(e);}check(controller.start(session,"Chinese"),"real controller admission");Runnable job=jobs.remove(0);worker=new Thread(()->{try{job.run();}catch(Throwable t){failure.set(t);}},"bva-ime-owned");worker.start();}
void join()throws Exception{worker.join(5000);check(!worker.isAlive(),"bounded owned worker exit before cleanup");if(failure.get()!=null)throw new AssertionError("worker failure",failure.get());}
public void close()throws Exception{allowPrepare.countDown();allowCapture.countDown();allowNative.countDown();allowHardware.countDown();allowSecondCapture.countDown();allowModel.countDown();allowStart.countDown();if(worker!=null)join();else for(int n=0;!jobs.isEmpty()&&n<2;n++)jobs.remove(0).run();check(jobs.isEmpty()&&(!owner.isBusy()||owner.isPoisoned()),"real owner execution finish before close");service.onDestroy();android.os.Handler.pending.clear();}}
static void await(CountDownLatch l){try{check(l.await(5,TimeUnit.SECONDS),"bounded test latch");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}}
static Button enter(Fixture f){Button b=find(f.root,"插入换行");check(b!=null,"distinct Enter control must exist");return b;}
static View.OnClickListener listener(Button b)throws Exception{return (View.OnClickListener)field(b,"listener");}
static void enterPositive()throws Exception{try(Fixture f=new Fixture()){
Button b=enter(f);check(b.getText().toString().equals("回车")&&b.minimumWidth>=48&&b.minimumHeight>=48,"Enter labelled 48dp target");
ImeSession s=(ImeSession)field(f.service,"session");long revision=s.revision();String preview=s.preview();AtomicInteger old=new AtomicInteger(),current=new AtomicInteger();
f.service.connection=(text,n)->{old.incrementAndGet();return true;};render(f.service);
f.service.connection=(text,n)->{check(text.toString().equals("\n")&&n==1,"Enter must commit literal newline only");current.incrementAndGet();return true;};
f.service.permission=1;set(f.service,"graph",null);render(f.service);check(b.isEnabled()&&!button(f.service,"record").isEnabled(),"manual Enter independent of microphone and model");
b.performClick();b.performClick();check(current.get()==2&&old.get()==0&&f.service.connectionReads==2,"two explicit Enter taps use only current connection");
check(field(f.service,"session")==s&&s.revision()==revision&&s.preview().equals(preview)&&f.captures==0&&f.nativeCalls==0&&f.jobs.isEmpty(),"Enter preserves session preview history and ASR owner");
}}
static void enterFailures()throws Exception{for(String mode:new String[]{"null","false","throw","getter","editor"})try(Fixture f=new Fixture()){
Button b=enter(f);AtomicInteger writes=new AtomicInteger();f.service.connection=(text,n)->{writes.incrementAndGet();if(mode.equals("throw"))throw new IllegalStateException("private-sentinel");return !mode.equals("false");};
if(mode.equals("null"))f.service.connection=null;if(mode.equals("getter"))f.service.connectionFailure=new IllegalStateException("private-getter");if(mode.equals("editor"))f.service.editorFailure=new IllegalStateException("private-editor");
b.performClick();android.os.Handler.drain();check(writes.get()==((mode.equals("false")||mode.equals("throw"))?1:0),"Enter null false exception must not retry");
check(!((TextView)field(f.service,"status")).getText().toString().contains("private-"),"Enter failure must not expose exception content");
f.service.editorFailure=null;f.service.connectionFailure=null;
}}
static void enterDenied()throws Exception{for(String mode:new String[]{"hidden","not-visible","dead","null-editor","field","invalid","sensitive","null-type","no-learning","detach","worker"})try(Fixture f=new Fixture()){
Button b=enter(f);View.OnClickListener click=listener(b);ImeSession s=(ImeSession)field(f.service,"session");AtomicInteger writes=new AtomicInteger();f.service.connection=(text,n)->{writes.incrementAndGet();return true;};
switch(mode){case "hidden":f.service.shown=false;break;case "not-visible":set(f.service,"visible",false);break;case "dead":set(f.service,"alive",false);break;case "null-editor":f.service.info=null;break;case "field":f.service.info.fieldId++;break;case "invalid":f.controller.invalidate();break;case "sensitive":f.service.info.inputType=129;break;case "null-type":f.service.info.inputType=0;break;case "no-learning":f.service.info.imeOptions=0x01000000;break;case "detach":f.root.attached=false;break;}
if(mode.equals("worker")){AtomicReference<Throwable> failure=new AtomicReference<>();Thread t=new Thread(()->{try{click.onClick(b);}catch(Throwable x){failure.set(x);}});t.start();t.join(1000);check(!t.isAlive()&&failure.get()==null,"Enter worker rejection bounded and safe");}else click.onClick(b);
check(writes.get()==0&&f.service.connectionReads==0,"Enter invalid context rejected before connection getter: "+mode);
}}
static void enterStale()throws Exception{for(String mode:new String[]{"renew","recreate","config","finish","unbind","destroy","getter-renew"})try(Fixture f=new Fixture()){
Button old=enter(f);View.OnClickListener click=listener(old);AtomicInteger writes=new AtomicInteger();f.service.connection=(text,n)->{writes.incrementAndGet();return true;};
switch(mode){case "renew":f.service.onStartInputView(f.service.info,true);break;case "recreate":f.service.onCreateInputView();break;case "config":f.service.onConfigurationChanged(new android.content.res.Configuration());f.service.onStartInputView(f.service.info,false);f.service.onCreateInputView();break;case "finish":f.service.onFinishInputView(true);break;case "unbind":f.service.onUnbindInput();break;case "destroy":f.service.onDestroy();break;case "getter-renew":f.service.connectionEvent=()->f.service.onStartInputView(f.service.info,true);break;}
click.onClick(old);check(writes.get()==0&&f.service.connectionReads==(mode.equals("getter-renew")?1:0),"Enter stale listener or reentrant getter cannot write: "+mode);
}}
static void enterPreviewAndBusy()throws Exception{try(Fixture f=new Fixture()){f.begin();f.join();render(f.service);ImeSession s=(ImeSession)field(f.service,"session");String preview=s.preview();long revision=s.revision();AtomicInteger writes=new AtomicInteger();List<String> texts=new ArrayList<>();f.service.connection=(text,n)->{texts.add(text.toString());writes.incrementAndGet();return true;};
enter(f).performClick();check(s.preview().equals(preview)&&s.revision()==revision&&button(f.service,"commit").isEnabled(),"Enter cannot confirm or consume voice preview");button(f.service,"commit").performClick();button(f.service,"commit").performClick();check(texts.equals(Arrays.asList("\n",preview))&&writes.get()==2,"voice confirmation stays one-shot and independent");}
try(Fixture f=new Fixture()){f.blockNative=true;f.begin();await(f.nativeStarted);render(f.service);AtomicInteger writes=new AtomicInteger();f.service.connection=(text,n)->{writes.incrementAndGet();return true;};enter(f).performClick();check(writes.get()==1&&f.owner.isBusy(),"manual Enter does not require idle ASR worker");f.allowNative.countDown();f.join();}}
static void attachmentOrder(){LinearLayout parent=new LinearLayout(new android.content.Context());Button child=new Button(parent.getContext());parent.addView(child);parent.attached=false;child.attached=false;List<String> events=new ArrayList<>();parent.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){public void onViewAttachedToWindow(View v){check(parent.isAttachedToWindow()&&!child.isAttachedToWindow(),"attachment callback must be parent-first before child");events.add("parent+");}public void onViewDetachedFromWindow(View v){check(!parent.isAttachedToWindow()&&!child.isAttachedToWindow(),"detach parent callback follows child detach");events.add("parent-");}});child.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){public void onViewAttachedToWindow(View v){check(parent.isAttachedToWindow()&&child.isAttachedToWindow(),"child callback sees attached ancestors");events.add("child+");}public void onViewDetachedFromWindow(View v){check(parent.isAttachedToWindow()&&!child.isAttachedToWindow(),"detach child callback precedes parent detach");events.add("child-");}});parent.dispatchAttached(true);parent.dispatchAttached(false);check(events.equals(Arrays.asList("parent+","child+","child-","parent-")),"independent attach/detach order trace");}
static void enterReattach()throws Exception{try(Fixture f=new Fixture()){
Button b=enter(f);ImeSession original=(ImeSession)field(f.service,"session");long revision=original.revision();AtomicInteger writes=new AtomicInteger();f.service.connection=(text,n)->{check(text.toString().equals("\n")&&n==1,"reattached Enter literal newline");writes.incrementAndGet();return true;};
for(int cycle=0;cycle<3;cycle++){View.OnClickListener old=listener(b);int beforeReads=f.service.connectionReads,beforeWrites=writes.get();f.root.dispatchAttached(false);old.onClick(b);check(f.service.connectionReads==beforeReads,"detached callback cannot fetch connection");f.root.dispatchAttached(true);check(b.isEnabled(),"same current stage reattachment must reenable Enter");old.onClick(b);check(f.service.connectionReads==beforeReads&&writes.get()==beforeWrites,"pre-detach listener must remain stale after reattach");check(field(f.service,"session")==original&&original.revision()==revision&&f.captures==0&&f.nativeCalls==0&&f.jobs.isEmpty(),"attachment cannot renew session or start ASR");b.performClick();check(writes.get()==beforeWrites+1&&f.service.connectionReads==beforeReads+1,"fresh reattached listener writes once to current connection");}
}}
static void enterOldStage()throws Exception{for(String mode:new String[]{"recreate","config","destroy"})try(Fixture f=new Fixture()){
ViewGroup old=f.root;Button oldButton=enter(f);View.OnClickListener oldClick=listener(oldButton);ImeSession initial=(ImeSession)field(f.service,"session");
if(mode.equals("destroy")){f.service.onDestroy();old.dispatchAttached(false);old.dispatchAttached(true);check(field(f.service,"inputView")==null,"destroyed stage cannot restore input view");}
else{if(mode.equals("config")){f.service.onConfigurationChanged(new android.content.res.Configuration());f.service.onStartInputView(f.service.info,false);}ViewGroup current=(ViewGroup)f.service.onCreateInputView();Button fresh=find(current,"插入换行");ImeSession s=(ImeSession)field(f.service,"session");long revision=s.revision();old.dispatchAttached(false);old.dispatchAttached(true);check(field(f.service,"inputView")==current&&field(f.service,"session")==s&&s.revision()==revision&&fresh.isEnabled(),"delayed old stage callbacks cannot clobber current stage");}
View.OnClickListener currentBefore=null;if(!mode.equals("destroy"))currentBefore=listener((Button)field(f.service,"enter"));oldButton.dispatchAttached(false);oldButton.dispatchAttached(true);if(currentBefore!=null)check(listener((Button)field(f.service,"enter"))==currentBefore,"retired button attach cannot rebind current listener");oldClick.onClick(oldButton);check(f.service.connectionReads==0&&f.captures==0&&f.nativeCalls==0,"retired stage callbacks never fetch connection or start ASR");
}}
static void enterRenderInvalidation()throws Exception{try(Fixture f=new Fixture()){
Button b=enter(f);check(b.isEnabled(),"valid initial Enter enabled");f.blockPrepare=true;f.begin();await(f.preparing);f.service.permission=1;render(f.service);check(field(f.service,"session")==null&&!b.isEnabled(),"same render invalidating owned session must disable Enter");check(f.service.connectionReads==0,"render must not read connection");f.allowPrepare.countDown();f.join();
}}
static void enterAll()throws Exception{attachmentOrder();enterPositive();enterFailures();enterDenied();enterStale();enterPreviewAndBusy();enterReattach();enterOldStage();enterRenderInvalidation();}
static void base()throws Exception{try(Fixture f=new Fixture()){actions(f.root);ViewGroup panel=(ViewGroup)f.root.getChildAt(0);ViewGroup row=(ViewGroup)panel.getChildAt(2);check(row.getChildCount()==3&&row.getChildAt(0)==button(f.service,"record"),"ONE_PRIMARY_NO_CROSS_REQUIRED");Button app=find(f.root,"输入法设置");reachable(app,"three external tools must be visible and enabled");reachable(find(f.root,"返回上一输入法"),"three external tools must be visible and enabled");reachable(find(f.root,"选择输入法"),"three external tools must be visible and enabled");app.performClick();check(f.service.activityCalls==1&&f.service.lastIntent.target==MainActivity.class,"IME app action must target Main only");check((f.service.lastIntent.flags&android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)!=0,"settings clears existing activity stack");check("org.llmasr.minimal.action.IME_SETTINGS".equals(f.service.lastIntent.getAction()),"IME settings intent must select its dedicated page");}}
static void preparing()throws Exception{try(Fixture f=new Fixture()){f.blockPrepare=true;f.begin();await(f.preparing);render(f.service);check(f.controller.presentation().getState()==ImeController.UiState.PREPARING&&!button(f.service,"record").isEnabled(),"preparing has one waiting primary and no stop");find(f.root,"返回上一输入法").performClick();render(f.service);check(f.owner.isBusy()&&!button(f.service,"record").isEnabled()&&f.controller.presentation().getState()==ImeController.UiState.CANCELLING,"cancel pending retains busy UI until owned exit");f.allowPrepare.countDown();f.join();check(f.captures==0&&!f.owner.isBusy(),"cancel preparation prevents late capture");}}
static void hardwareStart()throws Exception{try(Fixture f=new Fixture()){f.blockHardware=true;f.begin();await(f.hardwareEntered);
// Presentation reads started under the same short start monitor. Release hardware
// from another bounded thread; it must never infer STOP merely from CAPTURING phase.
f.allowHardware.countDown();f.join();render(f.service);check(f.nativeCalls==1,"actual hardware start drains before inference");
}
// Pure controller admission before capture start uses a capture gate that rejects
// hardware without taking RecordingControl.start, while the capture worker stays owned.
final List<Runnable> jobs=new ArrayList<>();TaskCoordinator owner=new TaskCoordinator(jobs::add);final CountDownLatch entered=new CountDownLatch(1),allow=new CountDownLatch(1);
ImeController c=new ImeController(owner,new ImeController.Backend(){public void requireModelReady(){}public byte[] capture(RecordingControl r,ImeController.Progress p){throw new AssertionError();}public byte[] captureWithStart(RecordingControl r,ImeController.Progress p,RecordingControl.StartGate g){entered.countDown();try{await(allow);return new byte[]{1};}finally{r.captureReleased();}}public String transcribe(RequestContext r,byte[]b,String l){return "";}public void cleanup(RequestContext r){}},()->{});
ImeSession s=c.begin(1,0,"field");check(c.start(s,"Chinese"),"unstarted request admitted");Thread t=new Thread(()->jobs.remove(0).run());t.start();try{await(entered);check(!c.capturing()&&c.presentation().getPrimary()==ImeController.PrimaryAction.WAIT,"unstarted hardware must not offer STOP");}finally{c.invalidate();allow.countDown();t.join(5000);check(!t.isAlive()&&!owner.isBusy(),"unstarted worker drained");}}
static void staleStop()throws Exception{try(Fixture f=new Fixture()){
f.blockCapture=true;f.begin();await(f.capturing);render(f.service);Button primary=button(f.service,"record");View.OnClickListener old=listener(primary);ImeSession same=(ImeSession)field(f.service,"session");long revision=same.revision();
f.allowCapture.countDown();f.join();f.begin();await(f.secondCapturing);render(f.service);
check(field(f.service,"session")==same&&same.revision()>revision&&button(f.service,"record")==primary,"same session/button spans two capture requests");
old.onClick(primary);check(f.controller.capturing(),"old STOP callback must not stop newer request");
primary.performClick();check(!f.controller.capturing(),"current STOP callback stops current request once");f.allowSecondCapture.countDown();f.join();}}
static void observerStart()throws Exception{try(Fixture f=new Fixture()){
f.observe=true;f.blockBeforeStart=true;f.blockCapture=true;f.blockModel=true;f.begin();await(f.beforeStart);
android.os.Handler.drain();Button waiting=button(f.service,"record");check(!waiting.isEnabled()&&f.controller.presentation().getPrimary()==ImeController.PrimaryAction.WAIT,"observer before actual start remains WAIT");
f.allowStart.countDown();await(f.modelPreparing);android.os.Handler.drain();
Button primary=button(f.service,"record");check(primary.isEnabled()&&primary.getContentDescription().equals("停止录音并转写"),"actual start observer must publish same primary STOP");
primary.performClick();check(!primary.isEnabled()&&f.owner.isBusy(),"observer STOP accepted waits owned model/capture completion");f.allowCapture.countDown();f.allowModel.countDown();f.join();}}
static void recording()throws Exception{try(Fixture f=new Fixture()){Button primary=button(f.service,"record");f.blockCapture=true;f.begin();await(f.capturing);render(f.service);check(button(f.service,"record")==primary&&primary.isEnabled()&&primary.getContentDescription().equals("停止录音并转写")&&!button(f.service,"commit").isEnabled()&&f.controller.presentation().getState()==ImeController.UiState.RECORDING,"recording stop belongs actual capture");primary.performClick();render(f.service);check(!primary.isEnabled(),"accepted stop waits actual capture release");f.allowCapture.countDown();f.join();render(f.service);check(button(f.service,"record")==primary&&f.nativeCalls==1&&button(f.service,"commit").isEnabled(),"real preview after native owner release");AtomicInteger writes=new AtomicInteger();f.service.connection=(text,n)->{writes.incrementAndGet();return true;};button(f.service,"commit").performClick();button(f.service,"commit").performClick();check(writes.get()==1,"preview commit at most once");}}
static void nativeDiscard()throws Exception{try(Fixture f=new Fixture()){f.blockNative=true;f.begin();await(f.nativeStarted);render(f.service);check(!button(f.service,"record").isEnabled()&&((TextView)field(f.service,"status")).getText().toString().contains("返回上一键盘 / 收起键盘可丢弃"),"discard does not cancel native or release owner");ImeSession old=(ImeSession)field(f.service,"session");find(f.root,"返回上一输入法").performClick();render(f.service);check(f.owner.isBusy()&&f.controller.presentation().getState()==ImeController.UiState.TRANSCRIBING&&!button(f.service,"record").isEnabled(),"discard does not cancel native or release owner");f.allowNative.countDown();f.join();check(!old.valid()&&old.preview().isEmpty()&&field(f.service,"session")==null,"late native preview cannot revive discarded session");}}
static void errorAndPolicy()throws Exception{try(Fixture f=new Fixture()){f.failPrepare=true;f.begin();f.join();render(f.service);check(f.controller.presentation().getState()==ImeController.UiState.ERROR&&((TextView)field(f.service,"status")).getText().toString().contains("synthetic-safe"),"typed failure visible without parsing status");reachable(find(f.root,"输入法设置"),"tools reachable in error");f.failPrepare=false;button(f.service,"record").performClick();check(f.controller.presentation().getState()==ImeController.UiState.PREPARING,"explicit retry clears typed failure");f.service.onWindowHidden();for(int n=0;!f.jobs.isEmpty()&&n<2;n++)f.jobs.remove(0).run();f.service.info.inputType=129;f.service.onStartInputView(f.service.info,false);render(f.service);check(!button(f.service,"record").isEnabled()&&!button(f.service,"commit").isEnabled()&&find(f.root,"选择输入法").isEnabled(),"sensitive field no record or commit tools remain");f.service.info.inputType=1;f.service.onStartInputView(f.service.info,false);f.service.permission=1;render(f.service);check(!button(f.service,"record").isEnabled(),"permission no auto record");}}
static void poisoned()throws Exception{try(Fixture f=new Fixture()){f.owner.poison();render(f.service);check(((TextView)field(f.service,"status")).getText().toString().equals(TaskCoordinator.RESTART_REQUIRED),"global poison label must outrank session text");check(!button(f.service,"record").isEnabled()&&!button(f.service,"commit").isEnabled(),"poison disables inference actions");f.service.onFinishInput();f.service.onStartInputView(f.service.info,false);render(f.service);check(((TextView)field(f.service,"status")).getText().toString().equals(TaskCoordinator.RESTART_REQUIRED),"poison survives session turnover");}}
public static void main(String[] args)throws Exception{String mode=args.length==0?"all":args[0];switch(mode){case "attachment-order":attachmentOrder();break;case "enter-reattach":enterReattach();break;case "enter-render":enterRenderInvalidation();break;case "enter-stale":enterStale();break;case "enter":enterAll();break;case "base":base();break;case "preparing":preparing();break;case "stale-stop":staleStop();break;case "observer-start":observerStart();break;case "hardware-start":hardwareStart();break;case "recording":recording();break;case "native":nativeDiscard();break;case "poison":poisoned();break;default:enterAll();base();preparing();hardwareStart();recording();staleStop();observerStart();nativeDiscard();errorAndPolicy();poisoned();}System.out.println("PASS real IME UI "+mode);}
}
'''

MUTATIONS = [
    ('Enter-child-attached', 'AsrImeService', 'if (alive && inputView === stage && enter === view) bindEnter()', 'if (false && alive && inputView === stage && enter === view) bindEnter()', 'enter-reattach', 'same current stage reattachment must reenable Enter'),
    ('Enter-reattach-generation', 'AsrImeService', 'if (inputView === view) { inputViewGeneration++; enter?.isEnabled = false }', 'if (inputView === view) { enter?.isEnabled = false }', 'enter-reattach', 'pre-detach listener must remain stale after reattach'),
    ('Enter-render-order', 'AsrImeService',
     '        if (session != null && (!eligible() || !isInputViewShown || liveRecordingGate?.allowed() == false ||\n'
     '                (!permitted() && controller?.ownsTask() == true))) invalidate()\n        bindEnter()',
     '        bindEnter()\n        if (session != null && (!eligible() || !isInputViewShown || liveRecordingGate?.allowed() == false ||\n'
     '                (!permitted() && controller?.ownsTask() == true))) invalidate()',
     'enter-render', 'same render invalidating owned session must disable Enter'),
    ('Enter-literal', 'AsrImeService', 'connection.commitText("\\n", 1) // False/throw', 'connection.commitText("sent instead", 1) // False/throw', 'enter', 'Enter must commit literal newline only'),
    ('Enter-permission', 'AsrImeService', 'if (!enterAllowed(view, generation, expected)) return\n            val connection', 'if (!permitted() || !enterAllowed(view, generation, expected)) return\n            val connection', 'enter', 'two explicit Enter taps use only current connection'),
    ('Enter-session', 'AsrImeService', '!view.isAttachedToWindow || expected == null || session !== expected || !expected.valid()', '!view.isAttachedToWindow || expected == null || false', 'enter-stale', 'Enter stale listener or reentrant getter cannot write: renew'),
    ('Enter-generation', 'AsrImeService', 'inputViewGeneration != generation || inputView?.isAttachedToWindow != true ||', 'false || inputView?.isAttachedToWindow != true ||', 'enter', 'Enter stale listener or reentrant getter cannot write: recreate'),
    ('Enter-main', 'AsrImeService', 'Looper.myLooper() != Looper.getMainLooper() || !alive', 'false || !alive', 'enter', 'Enter invalid context rejected before connection getter: worker'),
    ('Enter-retry', 'AsrImeService', 'connection.commitText("\\n", 1) // False/throw', 'connection.commitText("\\n", 1); connection.commitText("\\n", 1) // False/throw', 'enter', 'two explicit Enter taps use only current connection'),
    ('UI-poison', 'AsrImeService', 'if (poisoned) graph!!.coordinator()!!.poisonStatus()', 'if (false) graph!!.coordinator()!!.poisonStatus()', 'poison', 'global poison label must outrank session text'),
    ('UI-1', 'ImeController', 'owned && phase == Phase.PREPARING -> UiState.PREPARING', 'owned && phase == Phase.PREPARING -> UiState.RECORDING', 'preparing', 'preparing has one waiting primary and no stop'),
    ('UI-2', 'ImeController', 'owned && recording!!.cancelled() -> UiState.CANCELLING', 'owned && recording!!.cancelled() -> UiState.IDLE', 'preparing', 'cancel pending retains busy UI until owned exit'),
    ('UI-3', 'AsrImeService', '        semantics(b, description)\n        if (icon != null) setIcon(b, icon)', '        semantics(b, if (icon == Icon.SETTINGS) "" else description)\n        if (icon != null) setIcon(b, icon)', 'base', 'every visible action has semantic description and 48dp target'),
    ('UI-4', 'AsrImeService', 'Intent(this, MainActivity::class.java)', 'Intent(this, ModelManagementActivity::class.java)', 'base', 'IME app action must target Main only'),
    ('UI-5', 'AsrImeService', '"转写中，完成后预览；返回上一键盘 / 收起键盘可丢弃"', '"停止推理"', 'native', 'discard does not cancel native or release owner'),
    ('UI-R2-tools', 'AsrImeService', 'voiceToolbar?.visibility = normal', 'voiceToolbar?.visibility = View.GONE', 'base', 'three external tools must be visible and enabled'),
    ('UI-R2-action', 'AsrImeService', 'voiceBody?.visibility = normal; voiceActions?.visibility = normal', 'voiceBody?.visibility = normal; voiceActions?.visibility = if (showHistory) normal else View.GONE', 'preparing', 'required IME action remains visible'),
    ('Primary-started', 'ImeController', 'recording!!.started() && !recording!!.stopped()', '!recording!!.stopped()', 'hardware-start', 'unstarted hardware must not offer STOP'),
    ('Primary-revision', 'AsrImeService', 'expected?.revision() != revision ||', 'false ||', 'stale-stop', 'old STOP callback must not stop newer request'),
    ('Primary-notify', 'ImeController', 'if (control.started()) notifyChanged()', 'if (false) notifyChanged()', 'observer-start', 'actual start observer must publish same primary STOP'),
    ('Primary-stopped', 'ImeController', 'recording!!.started() && !recording!!.stopped()', 'recording!!.started()', 'recording', 'accepted stop waits actual capture release'),
]


def run_suite(out, mutation_names=None):
    require(not out.exists() and not any(p.is_symlink() for p in [out, *out.parents]), 'fresh non-symlink evidence directory required')
    out.mkdir(parents=True)
    start = time.monotonic()
    sources = mixed.prepare(out)
    # Presentation-only facade: production Service/controller/coordinator remain real.
    # The separate NextApp caller requires a production Graph and is not used here.
    graph_source, = [p for p in sources if p.stem == 'AppGraph']
    sources = [p for p in sources if p != graph_source and p.name not in ('NextAppContractTest.java', 'SharedLiveCallersTest.java')]
    graph_fake = out / 'fakes/org/llmasr/minimal/AppGraph.java'
    graph_fake.parent.mkdir(parents=True, exist_ok=True)
    graph_fake.write_text('''package org.llmasr.minimal;
public class AppGraph {
private final org.llmasr.minimal.task.TaskCoordinator owner;
public AppGraph(org.llmasr.minimal.task.TaskCoordinator c){owner=c;}
public static void install(android.content.Context c) throws java.io.IOException{}
public static AppGraph get(){return null;}
public org.llmasr.minimal.task.TaskCoordinator coordinator(){return owner;}
public org.llmasr.minimal.model.ModelAccess modelAccess(){return new org.llmasr.minimal.model.ModelAccess(null,null);}
public org.llmasr.minimal.model.ModelReadiness readiness(){return new org.llmasr.minimal.model.ModelReadiness();}
public org.llmasr.minimal.ime.ImeController.Backend imeBackend(){return null;}
public boolean imeLiveRecordingEnabled(){return false;}
public org.llmasr.minimal.audio.WaveInput.Observer recordingObserver(){return null;}
public org.llmasr.minimal.ime.ImeHistoryStore imeHistory(){return null;}
public org.llmasr.minimal.transcription.AppState appState(){return null;}
public org.llmasr.minimal.transcription.AsrOperation asrOperation(){return null;}
public org.llmasr.minimal.model.ModelRepository modelRepository(){return null;}
public org.llmasr.minimal.platform.OperationContext context(){return null;}
public org.llmasr.minimal.diagnostics.RuntimeLogStore runtimeLogStore(){return null;}
public org.llmasr.minimal.diagnostics.RuntimeLogWorker runtimeLogWorker(){return null;}
public org.llmasr.minimal.diagnostics.LogExportController<android.net.Uri> logExports(){return null;}
public org.llmasr.minimal.transcription.TextExportController<android.net.Uri> textExport(){return null;}
public org.llmasr.minimal.modelmanagement.ModelManagementController modelManagement(){return null;}
}''')
    sources.append(graph_fake)
    fixture = out / 'callers/ImeUiContractTest.java'
    fixture.write_text(HARNESS)
    sources.append(fixture)
    service_fake = out / 'fakes/android/inputmethodservice/InputMethodService.java'
    s = service_fake.read_text().replace('public void startActivity(android.content.Intent intent){activityCalls++;', 'public android.content.Intent lastIntent;public void startActivity(android.content.Intent intent){lastIntent=intent;activityCalls++;')
    service_fake.write_text(s)
    intent = out / 'fakes/android/content/Intent.java'
    s = intent.read_text().replace('public Intent(Context c,Class<?> t){}', 'public Class<?> target;public int flags;public Intent(Context c,Class<?> t){target=t;}').replace('public Intent addFlags(int f){return this;}', 'public Intent addFlags(int f){flags|=f;return this;}')
    intent.write_text(s)
    owned.write_json(out / 'inputs.json', [mixed.identity(p) for p in sources])
    tools = owned.tool_identity(out)
    owned.write_json(out / 'tools.json', tools)
    owned.write_json(out / 'driver-inputs.json', [mixed.identity(p) for p in (Path(__file__), ROOT / 'tests/kotlin_next_migration_test.py', ROOT / 'tests/logs_activity_picker_test.py', ROOT / 'tests/mixed_compiler_lifecycle.py', ROOT / 'tests/fixtures/kotlin-next/NextAppContractTest.java', ROOT / 'scripts/compile-jvm-sources.sh')])
    attempts = []

    def execute(argv, label, seconds):
        require(time.monotonic() - start < 4200, 'IME UI total budget exceeded')
        attempts.append(label)
        owned.write_json(out / 'attempted.json', attempts)
        return lifecycle.run(argv, out, label, seconds)

    def route(label, mode='all', diagnostic=None):
        classes = out / ('classes-' + label)
        result = execute(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, sources)], label + '-compile', 270)
        require(result.returncode == 0, 'compile failure NOT target red ' + label + '\n' + result.stderr.decode(errors='replace'))
        cp = str(classes) + ':' + str(Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar')
        result = execute(['java', '-Xmx256m', '-cp', cp, 'ImeUiContractTest', mode], label + '-jvm', 45)
        expected = ('java.lang.AssertionError: ' + diagnostic).encode() if diagnostic else b'PASS real IME UI'
        require(result.returncode == (1 if diagnostic else 0) and expected in (result.stderr if diagnostic else result.stdout), 'not exact behavioral result ' + label + '\n' + result.stderr.decode(errors='replace'))

    route('green')
    for label, owner, before, after, mode, diagnostic in MUTATIONS:
        if mutation_names is not None and label not in mutation_names:
            continue
        candidates = [p for p in sources if p.stem == owner and p.suffix == '.kt']
        require(len(candidates) == 1, 'unique real mutant owner')
        target = candidates[0]
        original = target.read_bytes()
        require(original.decode().count(before) == 1, 'unique mutant anchor ' + label)
        primary = None
        mutant = original.decode().replace(before, after).encode()
        owned.write_json(out / (label + '-mutation.json'), {'owner': str(target), 'before_sha256': hashlib.sha256(original).hexdigest(), 'mutant_sha256': hashlib.sha256(mutant).hexdigest(), 'before': before, 'after': after, 'mode': mode, 'diagnostic': diagnostic})
        try:
            target.write_bytes(mutant)
            route(label + '-red', mode, diagnostic)
        except BaseException as failure:
            primary = failure
            raise
        finally:
            try:
                lifecycle.guard(out)
                states = [json.loads((out / (a + '.json')).read_text()) for a in attempts]
                require(all(s.get('owned_exited') is True and s.get('root_reaped') is True and type(s.get('exit')) is int and s.get('primary') is None for s in states), 'unknown exit retains input')
                target.write_bytes(original)
            except BaseException as failure:
                if primary is None:
                    raise
                primary.add_note('restoration refused: ' + repr(failure))
        require(target.read_bytes() == original, 'exact original source restoration')
        route(label + '-restored')
    owned.write_json(out / 'result.json', {'elapsed_seconds': time.monotonic() - start, 'attempts': attempts, 'ordinary_or_optimized': __debug__, 'device': 'NOT RUN'})
    print('PASS real IME UI compiling mutants and restorations')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', required=True, type=Path)
    parser.add_argument('--poison-only', action='store_true', help='focused three-route global poison checkpoint; default retains all old regressions')
    parser.add_argument('--history-regression-only', action='store_true', help='focused existing tools/action-visibility/Enter regressions; default still retains all mutants')
    args = parser.parse_args()
    require(not (args.poison_only and args.history_regression_only), 'choose one focused UI checkpoint')
    selected = {'UI-R2-tools', 'UI-R2-action', 'Enter-render-order'} if args.history_regression_only else {'UI-poison'} if args.poison_only else None
    run_suite(args.evidence_dir.absolute(), selected)


if __name__ == '__main__':
    main()
