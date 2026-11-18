#!/usr/bin/env python3
"""Actual floating IME Service/adapter and compiling behavioral mutants; no Android runtime."""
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


mixed = load('_floating_mixed', ROOT / 'tests/kotlin_next_migration_test.py')
lifecycle = load('_floating_lifecycle', ROOT / 'tests/mixed_compiler_lifecycle.py')
owned = mixed.owned


def require(value, message):
    if not value:
        raise AssertionError(message)


HARNESS = r'''import android.view.*;import android.widget.*;import android.inputmethodservice.InputMethodService;import org.llmasr.minimal.*;import org.llmasr.minimal.ime.*;import org.llmasr.minimal.platform.*;
public class ImeFloatingContractTest {
static void check(boolean v,String s){if(!v)throw new AssertionError(s);}
static Object field(Object x,String n)throws Exception{return NextAppContractTest.field(x,n);}
static void render(AsrImeService s)throws Exception{NextAppContractTest.renderIme(s);}
static View find(View v,String d){if(d.equals(String.valueOf(v.getContentDescription())))return v;if(v instanceof ViewGroup)for(View c:((ViewGroup)v).children){View r=find(c,d);if(r!=null)return r;}return null;}
static MotionEvent event(int a,int id,float x,float y){return new MotionEvent(a,0,new int[]{id},new float[]{x},new float[]{y});}
static void pump(){android.os.Handler.drain();}
static void configure(NextAppContractTest.ImeFixture f,int api)throws Exception{
android.os.Build.VERSION.SDK_INT=api;View stage=f.root;stage.width=800;stage.height=600;stage.windowX=11;stage.windowY=17;
View decor=f.service.getWindow().getWindow().decor;decor.width=900;decor.height=700;
((Button)find(stage,"悬浮输入法")).performClick();pump();stage.dispatchLayout();
stage.measure(View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(700,View.MeasureSpec.AT_MOST));
check(stage.height==700,"floating stage must measure current bounded parent height");stage.height=600;actualLayout(f.root);
}
static void actualLayout(ViewGroup stage){stage.dispatchLayout();stage.dispatchLayout();}
static void regionMatchesVisible(NextAppContractTest.ImeFixture f,String diagnostic)throws Exception{
View stage=f.root,panel=f.root.getChildAt(0),decor=f.service.getWindow().getWindow().decor;
int[] hostAt=new int[2],panelAt=new int[2];stage.getLocationInWindow(hostAt);panel.getLocationInWindow(panelAt);
int l=Math.max(0,Math.max(hostAt[0],panelAt[0])),t=Math.max(0,Math.max(hostAt[1],panelAt[1]));
int r=Math.min(decor.width,Math.min(hostAt[0]+stage.width,panelAt[0]+panel.width)),b=Math.min(decor.height,Math.min(hostAt[1]+stage.height,panelAt[1]+panel.height));
InputMethodService.Insets in=new InputMethodService.Insets();f.service.onComputeInsets(in);android.graphics.Rect actual=in.touchableRegion.rect;
check(r>l&&b>t&&actual!=null&&actual.left==l&&actual.top==t&&actual.right==r&&actual.bottom==b,diagnostic);
}
static void rtlOrigin()throws Exception{
// Independent platform fixture check: START really has a nonzero laid-out origin in RTL.
FrameLayout probe=new FrameLayout(new android.content.Context());probe.width=800;probe.height=600;probe.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
View child=new View();probe.addView(child,new FrameLayout.LayoutParams(360,200));probe.dispatchLayout();check(child.left==440,"fake START must expose RTL physical origin");
for(int direction:new int[]{View.LAYOUT_DIRECTION_RTL,View.LAYOUT_DIRECTION_LTR})try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
f.root.setLayoutDirection(direction);int reads=f.service.connectionReads,captures=f.captures,writes=f.writes;
for(int cycle=0;cycle<2;cycle++){configure(f,35);actualLayout(f.root);regionMatchesVisible(f,"R1 RTL visible panel must equal touchable region");
View p=f.root.getChildAt(0);check(p.left==0&&p.top==0,"R1 panel must use physical top-left origin after every transition");
((Button)find(f.root,"停靠输入法")).performClick();actualLayout(f.root);check(f.service.getWindow().getWindow().height==-2,"RTL dock restores window");}
check(f.service.connectionReads==reads&&f.captures==captures&&f.writes==writes,"RTL layout never invokes voice or connection");
}}
static void collapsedStage(boolean width)throws Exception{try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
configure(f,35);actualLayout(f.root);regionMatchesVisible(f,"initial positive stage has visible region");
View panel=f.root.getChildAt(0);int oldWidth=panel.width,oldHeight=panel.height;int[] at=new int[2];panel.getLocationInWindow(at);
if(width)f.root.width=0;else f.root.height=0;f.root.dispatchLayout();
check(panel.width==oldWidth&&panel.height==oldHeight&&oldWidth>0&&oldHeight>0,"collapsed parent keeps old positive child measurement");
InputMethodService.Insets in=new InputMethodService.Insets();f.service.onComputeInsets(in);
check(in.touchableRegion.rect==null&&!in.touchableRegion.contains(at[0]+1,at[1]+1),width?"R2 zero-width stage must have empty region":"R2 zero-height stage must have empty region");
f.root.width=800;f.root.height=600;actualLayout(f.root);regionMatchesVisible(f,"reexpanded stage restores current visible region");
f.root.width=450;f.root.height=450;actualLayout(f.root);regionMatchesVisible(f,"region clips panel to current stage and decor");
View handle=find(f.root,"拖动悬浮输入法，可使用无障碍移动操作");handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020002,null);handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020004,null);actualLayout(f.root);
f.root.width=420;f.root.height=410;f.service.onComputeInsets(in);regionMatchesVisible(f,"transient region is actual panel intersection with stage");
panel.setVisibility(View.GONE);f.service.onComputeInsets(in);check(in.touchableRegion.rect==null,"non-visible panel region empty");panel.setVisibility(View.VISIBLE);
}}
static void contract()throws Exception{
for(int api:new int[]{29,35})try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
ViewGroup stage=f.root;View panel=stage.getChildAt(0);View handle=find(stage,"拖动悬浮输入法，可使用无障碍移动操作");
android.view.Window w=f.service.getWindow().getWindow();Object background=w.background;ImeSession session=(ImeSession)field(f.service,"session");
int reads=f.service.connectionReads,captures=f.captures,writes=f.writes;check(!stage.clickable&&!stage.focusable,"transparent stage must not intercept focus or outside clicks");
configure(f,api);check(w.height==-1&&w.background!=background,"floating stage requests full height and transparent background");
InputMethodService.Insets in=new InputMethodService.Insets();f.service.onComputeInsets(in);
check(in.contentTopInsets==700&&in.visibleTopInsets==700,"float must report zero bottom occlusion");
check(in.touchableInsets==3&&in.touchableRegion.contains((int)panel.translationX+12,(int)panel.translationY+18)&&!in.touchableRegion.contains(1,1),"outside panel must not be touchable");
check(api<30?w.decor.rootInsets.requested==0:w.decor.rootInsets.requested==(1|2|8),"must use system bars cutout gestures not own IME inset");
check(handle.minimumHeight>=48&&find(stage,"停靠输入法")!=null,"handle and dock remain reachable");
ViewGroup actualPanel=(ViewGroup)panel;check(actualPanel.getChildAt(0).layoutParams.height==48&&actualPanel.getChildAt(2).layoutParams.height==64,"header and primary row retain fixed reachable targets");
ViewGroup footer=(ViewGroup)actualPanel.getChildAt(actualPanel.getChildCount()-1);
check(footer.layoutParams.height==48&&footer.getChildAt(0)==handle&&((LinearLayout)footer).getGravity()==android.view.Gravity.CENTER,"fixed footer is whole-panel bottom center outside scroll");
check(((ViewGroup)actualPanel.getChildAt(0)).getChildCount()==1,"old top drag zone removed; independent toggle retained");
check(((android.widget.LinearLayout.LayoutParams)actualPanel.getChildAt(1).layoutParams).weight==1f,"body scroll yields height to fixed actions");
handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020001,null);
handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020005,null);
check(handle.touch.onTouch(handle,event(0,7,100,100)),"dedicated handle starts drag");
handle.touch.onTouch(handle,event(2,7,-10000,-10000));
check(panel.translationX==38&&panel.translationY==13,"drag must clamp to actual inset viewport");
actualLayout(f.root);f.service.onComputeInsets(in);int x=(int)panel.translationX+11,y=(int)panel.translationY+17;
check(in.touchableRegion.contains(x,y)&&!in.touchableRegion.contains(850,650),"region follows actual dragged panel");
int measured=panel.width;panel.width=100;f.service.onComputeInsets(in);check(!in.touchableRegion.contains(x+101,y),"region never exceeds actual measured panel");panel.width=measured;
handle.touch.onTouch(handle,event(3,7,0,0));float old=panel.translationX;handle.touch.onTouch(handle,event(2,7,10000,10000));check(panel.translationX==old,"cancelled gesture cannot continue");
handle.touch.onTouch(handle,event(0,7,10,10));stage.width=600;stage.dispatchLayout();old=panel.translationX;handle.touch.onTouch(handle,event(2,7,10000,10000));check(panel.translationX==old,"viewport resize cancels pointer");
check(find(stage,"输入预览文本")!=null&&find(stage,"重新录音")!=null&&find(stage,"返回上一输入法")!=null,"primary preview and external actions retained");
((Button)find(stage,"停靠输入法")).performClick();check(w.height==-2&&w.background==background,"dock must restore ordinary window");
f.service.onComputeInsets(in);check(f.service.defaultInsets>0&&in.contentTopInsets==123,"dock restores default framework insets");
check(session==(ImeSession)field(f.service,"session")&&session.valid()&&session.preview().equals("synthetic preview"),"presentation must preserve live preview session");
check(f.service.connectionReads==reads&&f.captures==captures&&f.writes==writes,"presentation cannot read connection record or commit");
View.OnTouchListener detached=handle.touch;stage.attached=false;for(View.OnAttachStateChangeListener l:stage.attachListeners.toArray(new View.OnAttachStateChangeListener[0]))l.onViewDetachedFromWindow(stage);
check(!detached.onTouch(handle,event(0,4,100,100)),"detached view cannot drag");stage.attached=true;
for(View.OnAttachStateChangeListener l:stage.attachListeners.toArray(new View.OnAttachStateChangeListener[0]))l.onViewAttachedToWindow(stage);pump();
// Confirm resolves the current, not an old connection; only the explicit action writes once.
final int[] currentWrites={0};f.service.connection=(text,n)->{currentWrites[0]++;return true;};((Button)find(stage,"输入预览文本")).performClick();((Button)find(stage,"输入预览文本")).performClick();check(currentWrites[0]==1&&f.service.connectionReads==reads+1,"explicit confirm current connection once");
}
}
static void stale()throws Exception{try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
configure(f,35);View handle=find(f.root,"拖动悬浮输入法，可使用无障碍移动操作");View.OnTouchListener old=handle.touch;
ViewGroup next=(ViewGroup)f.service.onCreateInputView();pump();actualLayout(next);View panel=next.getChildAt(0);float before=panel.translationX;
old.onTouch(handle,event(0,3,100,100));old.onTouch(handle,event(2,3,-10000,100));
check(panel.translationX==before,"stale view generation cannot move replacement");
check(handle.touch==null&&handle.accessibilityDelegate==null,"old view listeners removed");
f.service.onConfigurationChanged(new android.content.res.Configuration());check(!f.original.valid()&&f.original.preview().isEmpty(),"configuration invalidates old session before replacement");
InputMethodService.Insets i=new InputMethodService.Insets();f.service.onComputeInsets(i);check(i.touchableRegion.rect==null,"detached floating region empty");
}}
static void busyLayout()throws Exception{try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
final java.util.List<Runnable> jobs=new java.util.ArrayList<>();final org.llmasr.minimal.task.TaskCoordinator owner=new org.llmasr.minimal.task.TaskCoordinator(jobs::add);
final java.util.concurrent.CountDownLatch nativeEntered=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);final java.util.concurrent.atomic.AtomicReference<Throwable> failure=new java.util.concurrent.atomic.AtomicReference<>();final java.util.concurrent.atomic.AtomicIntegerArray calls=new java.util.concurrent.atomic.AtomicIntegerArray(3);
ImeController c=new ImeController(owner,new ImeController.Backend(){public void requireModelReady(){}public byte[] capture(org.llmasr.minimal.audio.RecordingControl control,ImeController.Progress progress){throw new AssertionError("gated capture required");}public byte[] captureWithStart(org.llmasr.minimal.audio.RecordingControl control,ImeController.Progress progress,org.llmasr.minimal.audio.RecordingControl.StartGate gate){try{check(gate.start(()->{}),"synthetic gated start");calls.incrementAndGet(0);return new byte[]{1};}finally{control.captureReleased();}}public String transcribe(org.llmasr.minimal.task.RequestContext r,byte[] b,String l){calls.incrementAndGet(1);nativeEntered.countDown();try{check(release.await(5,java.util.concurrent.TimeUnit.SECONDS),"busy release bounded");}catch(InterruptedException e){throw new AssertionError(e);}return "late never published";}public void cleanup(org.llmasr.minimal.task.RequestContext r){calls.incrementAndGet(2);}},()->{});
NextAppContractTest.set(f.service,"controller",c);f.service.onStartInputView(f.service.info,false);ImeSession old=(ImeSession)field(f.service,"session");check(c.start(old,"Chinese"),"busy controller admitted");
Thread worker=new Thread(()->{try{jobs.remove(0).run();}catch(Throwable t){failure.set(t);}},"floating-synthetic-native");worker.start();
try{check(nativeEntered.await(5,java.util.concurrent.TimeUnit.SECONDS),"actual worker entered synthetic native");int reads=f.service.connectionReads;
configure(f,35);View h=find(f.root,"拖动悬浮输入法，可使用无障碍移动操作");h.touch.onTouch(h,event(0,1,100,100));h.touch.onTouch(h,event(2,1,150,150));((Button)find(f.root,"停靠输入法")).performClick();
check(owner.isBusy()&&c.ownsTask()&&calls.get(0)==1&&calls.get(1)==1&&calls.get(2)==0&&f.service.connectionReads==reads,"busy layout cannot start stop commit or release owner");
f.service.onConfigurationChanged(new android.content.res.Configuration());f.service.onStartInputView(f.service.info,false);ImeSession next=(ImeSession)field(f.service,"session");
check(!old.valid()&&owner.isBusy()&&!c.start(next,"Chinese"),"configuration invalidates but retains real native owner");
release.countDown();worker.join(5000);check(!worker.isAlive()&&failure.get()==null&&calls.get(2)==1&&!owner.isBusy()&&next.preview().isEmpty()&&old.preview().isEmpty(),"late native after configuration cannot revive preview");
}finally{release.countDown();worker.join(5000);check(!worker.isAlive(),"actual worker exited before fixture cleanup");}
}}
static void smallWindow()throws Exception{try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
configure(f,35);f.root.width=200;f.root.height=180;f.root.dispatchLayout();
check(f.service.getWindow().getWindow().height==-2&&find(f.root,"悬浮输入法")!=null,"too-small viewport safely restores dock");
check(android.widget.Toast.text.equals("窗口不足以双向移动，已恢复停靠输入法。"),"small viewport explains fallback");
}}
static void twoAxis()throws Exception{
for(int[] size:new int[][]{{360,700},{800,360}})try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
configure(f,35);View decor=f.service.getWindow().getWindow().decor;
// size is the intended safe viewport; this fixture has fixed41/43/22/24 system
// insets and stage origin11/17. Supply their enclosing window, not safe==total.
f.root.width=size[0]+84;f.root.height=size[1]+46;
decor.width=f.root.width+11;decor.height=f.root.height+17;actualLayout(f.root);
View panel=f.root.getChildAt(0),handle=find(f.root,"拖动悬浮输入法，可使用无障碍移动操作");
handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020001,null);handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020003,null);
float x=panel.translationX,y=panel.translationY;
check(handle.touch.onTouch(handle,event(0,4,100,100)),"compact current footer drag starts");
handle.touch.onTouch(handle,event(2,4,112,112));
check(panel.translationX>x&&panel.translationY>y,"compact phone and tablet permit continuous diagonal movement");
regionMatchesVisible(f,"compact actual region includes translated footer");
}}
static void hiddenAndSensitive()throws Exception{try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
configure(f,35);f.service.onWindowHidden();InputMethodService.Insets i=new InputMethodService.Insets();f.service.onComputeInsets(i);check(i.touchableRegion.rect==null&&!f.original.valid(),"hidden region empty and old preview invalid");
f.service.info.inputType=129;f.service.onStartInputView(f.service.info,false);render(f.service);check(!((Button)find(f.root,"开始录音")).isEnabled()&&!((Button)find(f.root,"输入预览文本")).isEnabled(),"sensitive field remains protected");
}}
// Bounded HOST measurement/layout model. This is not an Android/OEM traversal oracle.
static void measuredLayout(NextAppContractTest.ImeFixture f,int width,int parentHeight,int mode,int decorHeight,int x,int y)throws Exception{
View stage=f.root,decor=f.service.getWindow().getWindow().decor;
stage.measurementModel=true;stage.windowX=x;stage.windowY=y;
stage.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(parentHeight,mode));
check(stage.getMeasuredWidth()==width&&stage.getMeasuredHeight()<=parentHeight,"FLOAT_PARENT_MEASURE_CONSTRAINT_REQUIRED");
decor.width=width+x;decor.height=decorHeight;
stage.width=stage.getMeasuredWidth();stage.height=stage.getMeasuredHeight();
decor.dispatchLayout();pump();actualLayout(f.root);
}
static void dragExtreme(View handle,float x,float y){
check(handle.touch.onTouch(handle,event(0,7,100,100)),"measured current footer starts drag");
handle.touch.onTouch(handle,event(2,7,x,y));handle.touch.onTouch(handle,event(3,7,x,y));
}
static void measuredBottom(NextAppContractTest.ImeFixture f,int expected,boolean lowerHalf)throws Exception{
View panel=f.root.getChildAt(0),h=find(f.root,"拖动悬浮输入法，可使用无障碍移动操作");
dragExtreme(h,10000,10000);actualLayout(f.root);int[] at=new int[2];panel.getLocationInWindow(at);
check(at[1]+panel.height==expected&&(!lowerHalf||at[1]>=600),"LOWER_HALF_BOTTOM_SAFE_REACHABILITY");
regionMatchesVisible(f,"measured actual panel region must match clipped visible panel");
InputMethodService.Insets in=new InputMethodService.Insets();f.service.onComputeInsets(in);
check(in.contentTopInsets==f.service.getWindow().getWindow().decor.height&&in.visibleTopInsets==in.contentTopInsets,"measured float does not resize editor");
check(!in.touchableRegion.contains(1,1),"measured transparent outside never intercepts editor");
}
static void measurement()throws Exception{
for(int measureMode:new int[]{View.MeasureSpec.AT_MOST,View.MeasureSpec.EXACTLY})
for(int direction:new int[]{View.LAYOUT_DIRECTION_LTR,View.LAYOUT_DIRECTION_RTL})try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
View stage=f.root,decor=f.service.getWindow().getWindow().decor;
stage.setLayoutDirection(direction);decor.width=800;decor.height=600;stage.width=800;stage.height=600;
int reads=f.service.connectionReads,captures=f.captures,writes=f.writes;ImeSession session=(ImeSession)field(f.service,"session");
((Button)find(stage,"悬浮输入法")).performClick();f.service.onConfigureWindow(f.service.getWindow().getWindow(),false,false);
measuredLayout(f,800,1200,measureMode,1200,0,0);
measuredBottom(f,1168,true);
View panel=f.root.getChildAt(0),h=find(stage,"拖动悬浮输入法，可使用无障碍移动操作");
check(panel.width==360&&panel.height==360&&panel.left==0&&panel.top==0,"measured full controls and physical RTL origin preserved");
ViewGroup root=(ViewGroup)panel,footer=(ViewGroup)root.getChildAt(root.getChildCount()-1);
check(footer.layoutParams.height==48&&footer.getChildAt(0)==h,"measured footer remains fixed48 outside scroll");
int requests=stage.layoutRequests;float beforeX=panel.translationX,beforeY=panel.translationY;
measuredLayout(f,800,1200,measureMode,1200,0,0);
check(panel.translationX==beforeX&&panel.translationY==beforeY&&stage.layoutRequests==requests,"followup measurement stable without layout loop");
// Origin and system-safe edge arithmetic must stay in actual window coordinates.
measuredLayout(f,800,1200,measureMode,1200,11,17);measuredBottom(f,1168,true);
dragExtreme(h,-10000,-10000);actualLayout(f.root);int[] at=new int[2];panel.getLocationInWindow(at);
check(at[0]==49&&at[1]==30,"measured origin/insets/cutout/gesture upper edges preserved");
float left=panel.translationX,top=panel.translationY;
check(h.touch.onTouch(h,event(0,5,100,100)),"measured diagonal pointer admitted");h.touch.onTouch(h,event(2,5,112,112));
check(panel.translationX==left+12&&panel.translationY==top+12,"measured raw continuous diagonal movement");
// Current parent shrinks while previous decor is large: never use physical screen height.
measuredLayout(f,800,600,measureMode,600,0,0);beforeY=panel.translationY;
h.touch.onTouch(h,event(2,5,10000,10000));check(panel.translationY==beforeY,"measurement resize cancels active pointer");
check(stage.height==600,"compact parent bounds honored despite previous full decor");measuredBottom(f,568,false);
// Same compact parent but larger decor remains a compact stage (split-screen/inputArea).
measuredLayout(f,800,600,measureMode,1200,0,0);check(stage.height==600,"parenthalf never expands to larger decor");measuredBottom(f,592,false);
((Button)find(stage,"停靠输入法")).performClick();check(f.service.getWindow().getWindow().height==-2,"measured dock restores WRAP_CONTENT");
((Button)find(stage,"悬浮输入法")).performClick();measuredLayout(f,800,1200,measureMode,1200,0,0);measuredBottom(f,1168,true);
check(session==(ImeSession)field(f.service,"session")&&session.valid()&&session.preview().equals("synthetic preview"),"measurement retains preview identity");
check(f.service.connectionReads==reads&&f.captures==captures&&f.writes==writes,"measurement never reads editor captures or commits");
f.service.onWindowHidden();InputMethodService.Insets in=new InputMethodService.Insets();f.service.onComputeInsets(in);check(in.touchableRegion.rect==null,"measured hidden zero region");
}
// Zero/UNSPECIFIED/unattached constraints are deferred, never replaced with stale decor.
for(int mode:new int[]{View.MeasureSpec.UNSPECIFIED,View.MeasureSpec.EXACTLY,View.MeasureSpec.AT_MOST})try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
View stage=f.root,decor=f.service.getWindow().getWindow().decor;stage.measurementModel=true;decor.height=1200;
((Button)find(stage,"悬浮输入法")).performClick();
stage.measure(View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,mode));
check(stage.getMeasuredHeight()==0&&View.MeasureSpec.getMode(stage.lastHeightSpec)==mode,"empty/unbounded measurement delegates without guessing decor");
stage.height=0;stage.dispatchLayout();InputMethodService.Insets in=new InputMethodService.Insets();f.service.onComputeInsets(in);check(in.touchableRegion.rect==null,"measured zero stage empty region");
}
try(NextAppContractTest.ImeFixture f=new NextAppContractTest.ImeFixture()){
View stage=f.root;stage.measurementModel=true;((Button)find(stage,"悬浮输入法")).performClick();stage.attached=false;
stage.measure(View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(500,View.MeasureSpec.AT_MOST));
check(stage.getMeasuredHeight()==500&&View.MeasureSpec.getMode(stage.lastHeightSpec)==View.MeasureSpec.AT_MOST,"unattached measurement defers to superclass");
InputMethodService.Insets in=new InputMethodService.Insets();f.service.onComputeInsets(in);check(in.touchableRegion.rect==null,"measured detached zero region");
}
}
public static void main(String[] args)throws Exception{
if(args[0].equals("measurement")){measurement();}else if(args[0].equals("geometry")){ImeSessionTest.main(new String[]{"two-axis"});}else if(args[0].equals("rtl")){rtlOrigin();}else if(args[0].equals("zero-width")){collapsedStage(true);}else if(args[0].equals("zero-height")){collapsedStage(false);}else if(args[0].equals("stale")){stale();}else{contract();stale();smallWindow();hiddenAndSensitive();busyLayout();rtlOrigin();collapsedStage(true);collapsedStage(false);twoAxis();measurement();ImeSessionTest.main(new String[0]);}
android.os.Handler.drain();check(android.os.Handler.pending.isEmpty(),"all owned UI callbacks removed");System.out.println("PASS floating production contracts");
}}
'''
MUTANTS = (
    ('stale-measurement', 'ImePanelWindow', 'View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.EXACTLY) else heightSpec',
     'View.MeasureSpec.makeMeasureSpec(window.decorView.height, View.MeasureSpec.EXACTLY) else heightSpec',
     'measurement', 'LOWER_HALF_BOTTOM_SAFE_REACHABILITY'),
    ('parent-measurement', 'ImePanelWindow', 'View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.EXACTLY) else heightSpec',
     'View.MeasureSpec.makeMeasureSpec(available + 1, View.MeasureSpec.EXACTLY) else heightSpec',
     'measurement', 'FLOAT_PARENT_MEASURE_CONSTRAINT_REQUIRED'),
    ('phone-travel', 'ImePanelGeometry', 'val width = minOf(dp(360), area.width - dp(TRAVEL_DP))',
     'val width = minOf(dp(360), area.width)', 'geometry', 'FLOAT_PHONE_HORIZONTAL_TRAVEL_REQUIRED'),
    ('tablet-travel', 'ImePanelGeometry', 'val height = minOf(dp(360), area.height - dp(TRAVEL_DP))',
     'val height = minOf(dp(360), area.height)', 'geometry', 'FLOAT_TABLET_VERTICAL_TRAVEL_REQUIRED'),
    ('footer', 'AsrImeService', 'footer.gravity = android.view.Gravity.CENTER',
     'footer.gravity = android.view.Gravity.LEFT', 'all', 'fixed footer is whole-panel bottom center outside scroll'),
    ('clamp', 'ImePanelGeometry', 'val x = left.coerceIn(area.left.toLong(), maxX.toLong()).toInt()',
     'val x = left.toInt()', 'all', 'drag must clamp to actual inset viewport'),
    ('region', 'ImePanelWindow', 'out.touchableRegion.set(region)',
     'out.touchableRegion.set(Rect(0, 0, window.decorView.width, window.decorView.height))', 'all', 'outside panel must not be touchable'),
    ('occlusion', 'ImePanelWindow', 'out.contentTopInsets = window.decorView.height',
     'out.contentTopInsets = geometry.placement.top', 'all', 'float must report zero bottom occlusion'),
    ('dock', 'ImePanelWindow', 'window.setLayout(-1, if (requestedFloat) -1 else -2)',
     'window.setLayout(-1, -1)', 'all', 'dock must restore ordinary window'),
    ('generation', 'ImePanelWindow', 'active && token == generation && host?.isAttachedToWindow == true',
     'active && host?.isAttachedToWindow == true', 'stale', 'stale view generation cannot move replacement'),
    ('rtl-origin', 'ImePanelWindow', 'private val panelGravity = android.view.Gravity.TOP or android.view.Gravity.LEFT',
     'private val panelGravity = android.view.Gravity.TOP or android.view.Gravity.START', 'rtl', 'R1 panel must use physical top-left origin after every transition'),
    ('stage-clip', 'ImePanelWindow', 'region.intersect(at[0], at[1], at[0] + stage.width, at[1] + stage.height) &&',
     'true &&', 'zero-width', 'transient region is actual panel intersection with stage'),
)


def run_suite(out):
    require(not out.exists() and not any(p.is_symlink() for p in [out, *out.parents]), 'fresh non-symlink evidence directory required')
    out.mkdir(parents=True)
    start = time.monotonic()
    sources = mixed.prepare(out)
    caller = out / 'callers/ImeFloatingContractTest.java'
    caller.write_text(HARNESS)
    sources.append(caller)
    owned.write_json(out / 'inputs.json', [mixed.identity(p) for p in sources])
    owned.write_json(out / 'tools.json', owned.tool_identity(out))
    owned.write_json(out / 'driver-inputs.json', [mixed.identity(ROOT / p) for p in (
        'tests/ime_floating_contract_test.py', 'tests/kotlin_next_migration_test.py',
        'tests/fixtures/kotlin-next/NextAppContractTest.java', 'scripts/compile-jvm-sources.sh',
        'tests/mixed_compiler_lifecycle.py', 'tests/logs_activity_picker_test.py')])
    attempts = []
    tmp = out / 'tmp'
    tmp.mkdir()

    def execute(argv, label, seconds):
        require(time.monotonic() - start < 4200, 'floating suite total budget exceeded')
        attempts.append(label)
        owned.write_json(out / 'attempted.json', attempts)
        return lifecycle.run(argv, out, label, seconds)

    def route(label, mode='all', diagnostic=None):
        classes = out / ('classes-' + label)
        result = execute(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, sources)], label + '-compile', 270)
        require(result.returncode == 0, 'compile error NOT target red ' + label + '\n' + result.stderr.decode(errors='replace'))
        cp = str(classes) + ':' + str(Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar')
        result = execute(['java', '-Xmx256m', '-Djava.io.tmpdir=' + str(tmp), '-cp', cp, 'ImeFloatingContractTest', mode], label + '-jvm', 45)
        expected = ('java.lang.AssertionError: ' + diagnostic).encode() if diagnostic else b'PASS floating production contracts'
        require(result.returncode == (1 if diagnostic else 0) and expected in (result.stderr if diagnostic else result.stdout),
                'not exact behavior result ' + label + '\n' + result.stderr.decode(errors='replace'))

    route('green')
    for label, owner, before, after, mode, diagnostic in MUTANTS:
        matches = [p for p in sources if p.stem == owner and p.suffix == '.kt']
        require(len(matches) == 1, 'unique actual production mutant owner')
        target = matches[0]
        original = target.read_bytes()
        require(original.decode().count(before) == 1, 'unique actual mutation anchor ' + label)
        mutant = original.decode().replace(before, after).encode()
        owned.write_json(out / (label + '-mutation.json'), {'source': str(target), 'before_sha256': hashlib.sha256(original).hexdigest(),
                         'mutant_sha256': hashlib.sha256(mutant).hexdigest(), 'before': before, 'after': after, 'diagnostic': diagnostic})
        primary = None
        try:
            target.write_bytes(mutant)
            route(label + '-red', mode, diagnostic)
        except BaseException as failure:
            primary = failure
            raise
        finally:
            try:
                lifecycle.guard(out)
                for attempt in attempts:
                    state = json.loads((out / (attempt + '.json')).read_text())
                    require(state.get('owned_exited') is True and state.get('root_reaped') is True
                            and type(state.get('exit')) is int and state.get('primary') is None, 'unknown exit retains mutant/input tree')
                target.write_bytes(original)
            except BaseException as failure:
                if primary is None:
                    raise
                primary.add_note('restoration refused: ' + repr(failure))
        require(target.read_bytes() == original, 'original production source restored exactly')
        route(label + '-restored')
    owned.write_json(out / 'result.json', {'attempts': attempts, 'elapsed_seconds': time.monotonic() - start,
                                         'ordinary_or_optimized': __debug__, 'android_runtime': 'NOT RUN'})
    print('PASS actual floating IME ' + str(len(MUTANTS)) + ' compiled mutants and restorations')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', required=True, type=Path)
    args = parser.parse_args()
    run_suite(args.evidence_dir.absolute())
