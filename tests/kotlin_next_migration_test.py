#!/usr/bin/env python3
"""Six-owner migration contracts on real production implementations; host fakes, not Android.

Reuse the reviewed picker owned-session/Workspace mechanism unchanged. Every compile
has fresh outputs and exact source identities; compiler/tool/timeouts are never red.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import signal
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


owned = load('_next_owned', ROOT / 'tests/logs_activity_picker_test.py')
window = load('_next_window_fixtures', ROOT / 'tests/activity_window_test.py')
SELECTED = ('modelmanagement/ModelManagementController', 'AppGraph', 'transcription/AsrOperation',
            'transcription/LiveRecording', 'transcription/LiveRecordingSession', 'audio/SpeechSegmenter',
            'AsrImeService', 'LogsActivity', 'ImeTextEditActivity', 'platform/ImeTextEditDraft', 'platform/ActivityWindow', 'platform/ImePanelWindow')
APP_BASE = ROOT / 'android/app/src/org/llmasr/minimal'
STUBS = {
    'android/system/ErrnoException.java': 'package android.system; public class ErrnoException extends Exception {public final int errno;public ErrnoException(String name,int code){super(name);errno=code;}}',
    'android/system/StructTimespec.java': 'package android.system; public class StructTimespec {public long tv_sec,tv_nsec;public StructTimespec(long s,long n){tv_sec=s;tv_nsec=n;}}',
    'android/system/StructStat.java': 'package android.system; public class StructStat {public long st_dev,st_ino,st_size,st_nlink;public int st_mode;public StructTimespec st_mtim,st_ctim;}',
    'android/system/OsConstants.java': 'package android.system; public class OsConstants {public static final int ENOENT=2,O_RDONLY=0,O_WRONLY=1,O_CREAT=64,O_EXCL=128,O_NOFOLLOW=131072,O_DIRECTORY=65536;public static boolean S_ISDIR(int m){return (m&0170000)==0040000;}public static boolean S_ISREG(int m){return (m&0170000)==0100000;}}',
    'android/system/Os.java': '''package android.system; public class Os {
private static final java.util.Map<java.io.FileDescriptor,java.io.Closeable> handles=new java.util.IdentityHashMap<>();
private static final java.util.Map<java.io.FileDescriptor,String> paths=new java.util.IdentityHashMap<>();
public static StructStat fstat(java.io.FileDescriptor fd)throws ErrnoException{return lstat(paths.get(fd));}
public static StructStat lstat(String path)throws ErrnoException {
 try {java.util.Map<String,Object>a=java.nio.file.Files.readAttributes(java.nio.file.Paths.get(path),"unix:dev,ino,mode,nlink,size,lastModifiedTime,ctime",java.nio.file.LinkOption.NOFOLLOW_LINKS);StructStat s=new StructStat();s.st_dev=((Number)a.get("dev")).longValue();s.st_ino=((Number)a.get("ino")).longValue();s.st_mode=((Number)a.get("mode")).intValue();s.st_size=((Number)a.get("size")).longValue();s.st_nlink=((Number)a.get("nlink")).longValue();s.st_mtim=time((java.nio.file.attribute.FileTime)a.get("lastModifiedTime"));s.st_ctim=time((java.nio.file.attribute.FileTime)a.get("ctime"));return s;}
 catch(java.nio.file.NoSuchFileException e){throw new ErrnoException("lstat",2);}catch(java.io.IOException e){throw new ErrnoException("lstat",5);}}
private static StructTimespec time(java.nio.file.attribute.FileTime f){java.time.Instant i=f.toInstant();return new StructTimespec(i.getEpochSecond(),i.getNano());}
public static java.io.FileDescriptor open(String path,int flags,int mode)throws ErrnoException {
 try {if(java.nio.file.Files.isDirectory(java.nio.file.Paths.get(path))){java.io.FileDescriptor fd=new java.io.FileDescriptor();handles.put(fd,java.nio.channels.FileChannel.open(java.nio.file.Paths.get(path),java.nio.file.StandardOpenOption.READ));paths.put(fd,path);return fd;}
 if((flags&OsConstants.O_WRONLY)!=0){if((flags&OsConstants.O_EXCL)!=0)java.nio.file.Files.createFile(java.nio.file.Paths.get(path));java.io.FileOutputStream o=new java.io.FileOutputStream(path);handles.put(o.getFD(),o);return o.getFD();}
 java.io.FileInputStream i=new java.io.FileInputStream(path);handles.put(i.getFD(),i);return i.getFD();}catch(java.io.IOException e){throw new ErrnoException("open",5);}}
public static void fsync(java.io.FileDescriptor fd)throws ErrnoException {try{java.io.Closeable c=handles.get(fd);if(c instanceof java.nio.channels.FileChannel)((java.nio.channels.FileChannel)c).force(true);else fd.sync();}catch(java.io.IOException e){throw new ErrnoException("fsync",5);}}
public static int read(java.io.FileDescriptor fd,byte[] b,int off,int len)throws ErrnoException {try{int n=((java.io.FileInputStream)handles.get(fd)).read(b,off,len);return n<0?0:n;}catch(java.io.IOException e){throw new ErrnoException("read",5);}}
public static int write(java.io.FileDescriptor fd,byte[] b,int off,int len)throws ErrnoException {try{((java.io.FileOutputStream)handles.get(fd)).write(b,off,len);return len;}catch(java.io.IOException e){throw new ErrnoException("write",5);}}
public static void close(java.io.FileDescriptor fd)throws ErrnoException {try{handles.remove(fd).close();paths.remove(fd);}catch(java.io.IOException e){throw new ErrnoException("close",5);}}
public static void rename(String a,String b)throws ErrnoException {try{java.nio.file.Files.move(java.nio.file.Paths.get(a),java.nio.file.Paths.get(b),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);}catch(java.io.IOException e){throw new ErrnoException("rename",5);}}
public static void remove(String p)throws ErrnoException {try{java.nio.file.Files.delete(java.nio.file.Paths.get(p));}catch(java.io.IOException e){throw new ErrnoException("unlink",5);}}
}''',
    'android/Manifest.java': 'package android; public final class Manifest { public static class permission {public static final String RECORD_AUDIO="mic";} }',
    'android/R.java': 'package android; public final class R {public static class attr {public static final int state_enabled=1;} public static class style {public static final int Theme_Material_Light_NoActionBar=1;} public static class layout {public static final int simple_spinner_dropdown_item=1;} }',
    'android/content/pm/PackageManager.java': 'package android.content.pm; public class PackageManager {public static final int PERMISSION_GRANTED=0;}',
    'android/content/res/AssetManager.java': '''package android.content.res; public class AssetManager {
public static java.io.InputStream stream;
public java.io.InputStream open(String name)throws java.io.IOException{return stream!=null?stream:new java.io.ByteArrayInputStream("{fixture}".getBytes("UTF-8"));}}
''',
    'android/content/ContentResolver.java': '''package android.content; public class ContentResolver {
public static int calls;public static android.net.Uri seen;public static String order="";public static boolean fail;
public static java.io.InputStream stream;public static final RuntimeException SENTINEL=new RuntimeException("provider-sentinel");
public java.io.OutputStream openOutputStream(@org.jetbrains.annotations.NotNull android.net.Uri u,String mode)throws java.io.IOException{
calls++;seen=u;order+="open;";if(fail)throw SENTINEL;return new java.io.ByteArrayOutputStream();}
public java.io.InputStream openInputStream(@org.jetbrains.annotations.NotNull android.net.Uri u)throws java.io.IOException{
calls++;seen=u;order+="open;";if(fail)throw SENTINEL;return stream!=null?stream:new java.io.ByteArrayInputStream(new byte[0]);}}
''',
    'android/net/Uri.java': 'package android.net;public final class Uri {public static Uri parse(String s){return new Uri();}public String getScheme(){return "content";}}',
    'android/content/ComponentCallbacks2.java': 'package android.content; public interface ComponentCallbacks2 {void onConfigurationChanged(android.content.res.Configuration c);void onLowMemory();void onTrimMemory(int level);}',
    'android/content/SharedPreferences.java': '''package android.content;
// Host-only named in-memory store, not Android durability or filesystem evidence.
public final class SharedPreferences {
public final java.util.Map<String,String> values=new java.util.HashMap<>(), durable=new java.util.HashMap<>();
public int writes;public boolean failWrite,failRead,failCommit,wrongType;public Runnable beforeCommit=()->{};
public synchronized String getString(String key,String fallback){if(wrongType)throw new ClassCastException("synthetic pref type");if(failRead)throw new IllegalStateException("synthetic read");return values.containsKey(key)?values.get(key):fallback;}
public Editor edit(){return new Editor();}
public final class Editor {
private final java.util.Map<String,String> staged=new java.util.HashMap<>();
public Editor putString(String key,String value){staged.put(key,value);return this;}
public void apply(){if(failWrite)throw new IllegalStateException("synthetic write");commit();}
public boolean commit(){beforeCommit.run();synchronized(SharedPreferences.this){writes++;values.putAll(staged);if(!failCommit)durable.putAll(staged);staged.clear();return !failCommit;}}
}}
''',
    'android/content/Context.java': '''package android.content; public class Context {
public static final int MODE_PRIVATE=0;
private final java.util.Map<String,SharedPreferences> preferences=new java.util.HashMap<>();
public synchronized SharedPreferences getSharedPreferences(String name,int mode){
SharedPreferences store=preferences.get(name);if(store==null){store=new SharedPreferences();preferences.put(name,store);}return store;}
private java.io.File dir; public Context(){this(new java.io.File("unused-next-context"));} public Context(java.io.File f){dir=f;}
public void registerComponentCallbacks(ComponentCallbacks2 c){} public Context getApplicationContext(){return this;} public java.io.File getFilesDir(){return dir;}
public java.io.File getNoBackupFilesDir(){return dir;}
public java.io.File getCacheDir(){return dir;} public ContentResolver getContentResolver(){ContentResolver.order+="receiver;";return new ContentResolver();}
public android.content.res.AssetManager getAssets(){return new android.content.res.AssetManager();}
public android.content.res.Resources getResources(){return new android.content.res.Resources();}
public static final String INPUT_METHOD_SERVICE="ime"; public Object getSystemService(String n){return new android.view.inputmethod.InputMethodManager();}
public int permission; public int checkSelfPermission(String name){return permission;} public void startActivity(Intent intent){} }
''',
    'android/view/ContextThemeWrapper.java': 'package android.view; public class ContextThemeWrapper extends android.content.Context {public ContextThemeWrapper(android.content.Context c,int t){}}',
    'android/view/inputmethod/EditorInfo.java': 'package android.view.inputmethod; public class EditorInfo {public String packageName="fixture",fieldName="field";public int fieldId=1,inputType=1,imeOptions=0;}',
    'android/view/inputmethod/InputConnection.java': 'package android.view.inputmethod; public interface InputConnection {boolean commitText(CharSequence text,int n);}',
    'android/view/inputmethod/InputMethodManager.java': '''package android.view.inputmethod; public class InputMethodManager {
public int calls,restarts,shows;public static final int SHOW_IMPLICIT=1;public android.view.View restarted,shown;
public RuntimeException failure;public Runnable event=()->{};
public java.util.List<InputMethodInfo> enabled=new java.util.ArrayList<>();
public java.util.List<InputMethodInfo> getEnabledInputMethodList(){return enabled;}
public java.util.List<InputMethodSubtype> getEnabledInputMethodSubtypeList(InputMethodInfo info,boolean implicit){return info.subtypes;}
public void restartInput(android.view.View v){restarts++;restarted=v;}
public boolean showSoftInput(android.view.View v,int flag){shows++;shown=v;return true;}
public void showInputMethodPicker(){calls++;event.run();if(failure!=null)throw failure;}}
''',
    'android/view/inputmethod/InputMethodInfo.java': '''package android.view.inputmethod; public class InputMethodInfo {
public final java.util.List<InputMethodSubtype> subtypes; private final String id,pkg; private final android.content.pm.ServiceInfo service=new android.content.pm.ServiceInfo();
public InputMethodInfo(String id,String pkg,int flags,InputMethodSubtype... subtypes){this.id=id;this.pkg=pkg;this.subtypes=java.util.Arrays.asList(subtypes);service.applicationInfo.flags=flags;}
public String getId(){return id;}public String getPackageName(){return pkg;}public android.content.pm.ServiceInfo getServiceInfo(){return service;}}''',
    'android/view/inputmethod/InputMethodSubtype.java': '''package android.view.inputmethod;public class InputMethodSubtype {private final String mode;private final boolean auxiliary;public InputMethodSubtype(String m,boolean a){mode=m;auxiliary=a;}public String getMode(){return mode;}public boolean isAuxiliary(){return auxiliary;}}''',
    'android/content/pm/ServiceInfo.java': 'package android.content.pm;public class ServiceInfo {public ApplicationInfo applicationInfo=new ApplicationInfo();}',
    'android/content/pm/ApplicationInfo.java': 'package android.content.pm;public class ApplicationInfo {public static final int FLAG_SYSTEM=1;public int flags;}',
    'android/widget/Toast.java': '''package android.widget; public class Toast {
public static final int LENGTH_SHORT=0;public static String text="";public static int shows;
public static RuntimeException failure;public static Error fatal;
public static Toast makeText(android.content.Context c,CharSequence t,int duration){if(fatal!=null)throw fatal;if(failure!=null)throw failure;text=t.toString();return new Toast();}
public void show(){shows++;}}
''',
    'android/inputmethodservice/InputMethodService.java': '''package android.inputmethodservice;
public class InputMethodService extends android.content.Context {
public void onCreate(){} public boolean onEvaluateFullscreenMode(){return false;}
public android.view.View onCreateInputView(){return null;} public void onStartInput(android.view.inputmethod.EditorInfo i,boolean r){}
public void onStartInputView(android.view.inputmethod.EditorInfo i,boolean r){} public void onWindowShown(){}
public void onFinishInputView(boolean f){} public void onFinishInput(){} public void onWindowHidden(){}
public void onUnbindInput(){} public void onDestroy(){}
// Opt-in host model, not an Android framework implementation: hide clears show intent;
// an accepted previous request changes selection but does not create a new show request.
public boolean visibilityModel,showRequested=true,previousVisible;public String selectedIme="asr";
public int acceptedRequests,activityCalls;public final java.util.List<String> modelEvents=new java.util.ArrayList<>();
public void startActivity(android.content.Intent intent){activityCalls++;modelEvents.add("activity");}
public int hides,previousCalls;public boolean previousResult=true,shown=true,hideChangesShown;
public Error previousFatal,hideFatal;
public RuntimeException hideFailure,previousFailure,serviceFailure;public boolean noManager;
public Runnable event=()->{};public final android.view.inputmethod.InputMethodManager manager=new android.view.inputmethod.InputMethodManager();
public android.view.inputmethod.EditorInfo info=new android.view.inputmethod.EditorInfo();public android.view.inputmethod.InputConnection connection;
public void requestHideSelf(int f){hides++;event.run();if(hideFatal!=null)throw hideFatal;if(hideFailure!=null)throw hideFailure;if(hideChangesShown)shown=false;if(visibilityModel){showRequested=false;shown=false;previousVisible=false;modelEvents.add("hide:clear-show-intent");}}
public int keyboardSwitches;public String keyboardId;public android.view.inputmethod.InputMethodSubtype keyboardSubtype;
public final void switchInputMethod(String id,android.view.inputmethod.InputMethodSubtype subtype){keyboardSwitches++;keyboardId=id;keyboardSubtype=subtype;}
public final boolean switchToPreviousInputMethod(){previousCalls++;event.run();if(previousFatal!=null)throw previousFatal;if(previousFailure!=null)throw previousFailure;if(visibilityModel){modelEvents.add("previous:"+previousResult);if(previousResult){acceptedRequests++;selectedIme="previous";previousVisible=showRequested;shown=false;}}return previousResult;}
public Object getSystemService(String n){if(serviceFailure!=null)throw serviceFailure;if(n.equals(KEYGUARD_SERVICE))return new android.app.KeyguardManager();if(n.equals(CLIPBOARD_SERVICE))return new android.content.ClipboardManager();return noManager?null:manager;}
public android.view.inputmethod.EditorInfo getCurrentInputEditorInfo(){return info;}
public android.view.inputmethod.InputConnection getCurrentInputConnection(){return connection;} public boolean isInputViewShown(){return shown;}}
''',
    'android/widget/ArrayAdapter.java': 'package android.widget; public class ArrayAdapter<T> {public ArrayAdapter(android.content.Context c,int id,T[] values){}}',
    'android/widget/Spinner.java': 'package android.widget; public class Spinner extends android.view.View {public Spinner(android.content.Context c){} public void setAdapter(ArrayAdapter<?> a){} public Object getSelectedItem(){return "Chinese";}public int getSelectedItemPosition(){return 0;}public void setEnabled(boolean b){}}',
    'org/json/JSONException.java': 'package org.json; public class JSONException extends Exception {public JSONException(String s){super(s);}}',
    'org/json/JSONObject.java': '''package org.json; public class JSONObject {
private int index;public JSONObject(String s)throws JSONException{}public JSONObject(int i){index=i;}public JSONArray getJSONArray(String n)throws JSONException{return new JSONArray();}
public String getString(String n)throws JSONException{String[][] rows={
{"audio.mnn","cd6237e0c02003345ba035e0fa6e67fe8658f270978ca8fbd4a60bf27ad5e825"},
{"audio.mnn.weight","1456a76d7039681fbfdd94ffdac486545da62859f80a58b43a6f527f42a72382"},
{"llm.mnn","3ce4f4d93e0fc1d2adb10d834421ae98f421913d85f5238abb6929d7a65ebb5b"},
{"llm.mnn.weight","001a7838a2420182f0c6855657920d5a45c7b8b0999a7e045ef7ef0955a22ab4"},
{"tokenizer.txt","70e5e435679b6520af2b8f5fd400e30023600321b09ab6153f7215b659b68c07"},
{"llm_config.json","8e548c5393334616cffb6e8a751603ad8314d01293aa29765f1f507f0b412b85"},
{"config.json","fd4127baf9ff5c45aaa2224f65db36e9110088d2aa7223e4853238d31be84e9d"}};return rows[index][n.equals("file")?0:1];}
public long getLong(String n)throws JSONException{return new long[]{2989192,373185600,1628400,1192493056,3194212,1104,617}[index];}}
''',
    'org/json/JSONArray.java': 'package org.json; public class JSONArray {public int length(){return 7;}public JSONObject getJSONObject(int n)throws JSONException{return new JSONObject(n);}}',
    'org/llmasr/minimal/MainActivity.java': 'package org.llmasr.minimal; public class MainActivity {static final String ACTION_IME_SETTINGS="org.llmasr.minimal.action.IME_SETTINGS";}',
    'org/llmasr/minimal/ModelManagementActivity.java': 'package org.llmasr.minimal; public class ModelManagementActivity {}',
    'org/llmasr/minimal/audio/ForegroundRecorder.java': '''package org.llmasr.minimal.audio; public class ForegroundRecorder {
public static Runnable beforeStart=()->{},afterStart=()->{};public static int starts;public static int calls;
public static boolean cap;public static byte[] lastWav;public static java.util.function.Consumer<RecordingControl> stopping=RecordingControl::stop;
public interface Progress{void update(double s);} public interface PcmSink{void accept(int offset,short[] pcm,int count)throws java.io.IOException;}
public interface LiveCapture{int run(RecordingControl c,RecordingControl.StartGate gate,PcmSink sink)throws java.io.IOException;}
public static LiveCapture live=(c,g,sink)->{throw new AssertionError("live capture fixture not installed");};
public static int captureLive(RecordingControl c,Progress p,RecordingControl.StartGate g,PcmSink sink)throws java.io.IOException{return live.run(c,g,sink);}
public static byte[] capture(RecordingControl c,Progress p)throws java.io.IOException {
return capture(c,p,null);}
public static byte[] capture(RecordingControl c,Progress p,RecordingControl.StartGate gate)throws java.io.IOException {
calls++;try{beforeStart.run();boolean started=gate==null?c.start(()->{starts++;}):gate.start(()->{starts++;});if(!started)throw new java.util.concurrent.CancellationException();afterStart.run();stopping.accept(c);c.captureEnded(cap);PcmWave wave=new PcmWave();wave.append(new short[PcmWave.MIN_SAMPLES],PcmWave.MIN_SAMPLES);lastWav=wave.finish();return lastWav;}finally{c.captureReleased();}}}
''',
    'org/llmasr/minimal/transcription/AppReportWriter.java': '''package org.llmasr.minimal.transcription;
import org.llmasr.minimal.task.RequestContext; import org.llmasr.minimal.asr.NativeResponse;
public final class AppReportWriter implements AppRequestPolicy.Reports {
public Throwable cause;public boolean failSuccess,reportedAtSuccess;public int successes,failures;public RequestContext lastContext;
public java.util.function.Consumer<Throwable> failed=t->{};
public AppReportWriter(org.llmasr.minimal.platform.OperationContext c){}
public interface LiveReport{void run(RequestContext c,int count)throws java.io.IOException;}
public LiveReport live=(c,n)->{throw new AssertionError("live report fixture not installed");};
public int cancels;
public void writePending(RequestContext c){} public void writeTerminal(RequestContext c){}public void writeCancel(RequestContext c){cancels++;lastContext=c;}
public void writeLiveComplete(RequestContext c,int segments)throws java.io.IOException{lastContext=c;live.run(c,segments);}
public void writeFailure(RequestContext c,Throwable t){cause=t;failures++;lastContext=c;failed.accept(t);}
public void writeSuccess(RequestContext c,NativeResponse r,java.io.File f,double s,String l,String source)throws java.io.IOException {
successes++;reportedAtSuccess=c.inferenceReported;lastContext=c;if(failSuccess)throw new java.io.IOException("synthetic report failure");}}
''',
}


def source(name):
    paths = [APP_BASE / (name + suffix) for suffix in ('.java', '.kt') if (APP_BASE / (name + suffix)).is_file()]
    require(len(paths) == 1, 'missing/duplicate source ' + name)
    return paths[0]


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def stubs():
    result = dict(owned.STUBS)
    result.update(window.STUBS)
    result.pop('WindowContractTest.java')
    result.pop('org/llmasr/minimal/AppGraph.java')
    result.pop('org/llmasr/minimal/platform/ActivityWindow.java')
    result.update(STUBS)
    result['android/content/res/Resources.java'] = result['android/content/res/Resources.java'].replace(
        'public class Resources {', 'public class Resources {public android.util.DisplayMetrics getDisplayMetrics(){return new android.util.DisplayMetrics();}')
    result['android/os/Looper.java'] = '''package android.os;
public class Looper {private static final Looper MAIN=new Looper();private static final Thread main=Thread.currentThread();
public static Looper getMainLooper(){return MAIN;}public static Looper myLooper(){return Thread.currentThread()==main?MAIN:null;}}
'''
    result['android/os/Handler.java'] = '''package android.os;
public class Handler {
public static final java.util.List<Runnable> pending=new java.util.concurrent.CopyOnWriteArrayList<>();
public static final java.util.concurrent.Semaphore posted=new java.util.concurrent.Semaphore(0);
public static long delay;public static int delayed;public Handler(Looper l){}
public boolean post(Runnable r){pending.add(r);posted.release();return true;}
public boolean postDelayed(Runnable r,long ms){delay=ms;delayed++;return post(r);}
public void removeCallbacks(Runnable r){pending.removeIf(x->x==r);}
public static void tick(){if(pending.size()!=1)throw new AssertionError("one pending refresh");pending.remove(0).run();}
public static void drain(){for(Runnable r:pending.toArray(new Runnable[0]))if(pending.remove(r))r.run();}}
'''
    result['android/app/Activity.java'] = '''package android.app; public class Activity extends android.content.Context {
private final android.view.Window window=new android.view.Window();public android.view.Window getWindow(){return window;}
public final android.view.inputmethod.InputMethodManager keyboardManager=new android.view.inputmethod.InputMethodManager();
@Override public Object getSystemService(String n){return INPUT_METHOD_SERVICE.equals(n)?keyboardManager:super.getSystemService(n);}
public android.window.OnBackInvokedDispatcher getOnBackInvokedDispatcher(){return new android.window.OnBackInvokedDispatcher();}
public boolean isTaskRoot(){return false;}public android.view.View content;public void setContentView(android.view.View v){content=v;}
public boolean finishing,finishOnTouchOutside=true;public void finish(){finishing=true;}public boolean isFinishing(){return finishing;}public boolean isDestroyed(){return false;}
public void setFinishOnTouchOutside(boolean enable){finishOnTouchOutside=enable;}
protected void onCreate(android.os.Bundle b){} protected void onResume(){}protected void onPause(){}protected void onDestroy(){}
protected void onActivityResult(int a,int b,android.content.Intent i){} public void onBackPressed(){} public static final int RESULT_OK=-1;
public void startActivityForResult(android.content.Intent i,int c){} }
'''
    result['android/window/OnBackInvokedDispatcher.java'] = '''package android.window; public class OnBackInvokedDispatcher {
public static final int PRIORITY_DEFAULT=0;public static int calls;public static OnBackInvokedCallback seen;
public static final RuntimeException SENTINEL=new RuntimeException("back-sentinel");
public void registerOnBackInvokedCallback(int n,OnBackInvokedCallback c){}
public void unregisterOnBackInvokedCallback(@org.jetbrains.annotations.NotNull OnBackInvokedCallback c){calls++;seen=c;throw SENTINEL;}}
'''
    result['android/content/Intent.java'] = '''package android.content; public class Intent {
public static final String ACTION_CREATE_DOCUMENT="create",CATEGORY_OPENABLE="open",EXTRA_TITLE="title";public static final int FLAG_ACTIVITY_NEW_TASK=1,FLAG_ACTIVITY_CLEAR_TOP=2,FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS=4;
private String action;public Intent(String a){action=a;}public Intent(Context c,Class<?> t){}public Intent addFlags(int f){return this;}
public Intent setAction(String a){action=a;return this;}public String getAction(){return action;}
public Intent setType(String t){return this;}public Intent addCategory(String c){return this;}public Intent putExtra(String k,String v){return this;}
public android.net.Uri getData(){return null;}}
'''
    result['android/graphics/Color.java'] = 'package android.graphics; public class Color {public static final int TRANSPARENT=0,WHITE=-1;public static int rgb(int a,int b,int c){return 0;}}'
    result['android/view/View.java'] = result['android/view/View.java'].replace('public class View {', '''public class View {
public static final int FOCUS_DOWN=130,VISIBLE=0,INVISIBLE=4,GONE=8;private int visibility;
public android.view.View parent;
public int getVisibility(){return visibility;}public void setVisibility(int n){visibility=n;}
public boolean isVisibleForHost(){return visibility==VISIBLE&&(parent==null||parent.isVisibleForHost());}
public interface OnClickListener{void onClick(View v);}
public android.content.Context getContext(){return new android.content.Context();}public void setBackgroundColor(int c){}
public boolean post(Runnable r){return true;}
private CharSequence description="",tooltip="";public int minimumWidth,minimumHeight;
public void setContentDescription(CharSequence s){description=s;}public CharSequence getContentDescription(){return description;}
public void setTooltipText(CharSequence s){tooltip=s;}public CharSequence getTooltipText(){return tooltip;}
public void setMinimumWidth(int n){minimumWidth=n;}public void setMinimumHeight(int n){minimumHeight=n;}
''')
    result['android/widget/TextView.java'] = '''package android.widget; public class TextView extends android.view.View {
private String text="";public TextView(android.content.Context c){}public void setText(CharSequence s){text=s.toString();}public CharSequence getText(){return text;}public void setTextSize(float n){}public void setTextColor(int n){}public void setTextIsSelectable(boolean v){} }
'''
    result['android/widget/Button.java'] = '''package android.widget; public class Button extends TextView {
public android.graphics.drawable.Drawable icon;
public Button(android.content.Context c){super(c);}public void setAllCaps(boolean v){}public void setMinHeight(int v){minimumHeight=v;}
public void setCompoundDrawables(android.graphics.drawable.Drawable l,android.graphics.drawable.Drawable t,android.graphics.drawable.Drawable r,android.graphics.drawable.Drawable b){icon=t;}
private android.view.View.OnClickListener listener;private boolean enabled=true;
public void setMinWidth(int v){minimumWidth=v;}public void setMinimumWidth(int v){minimumWidth=v;}public void setOnClickListener(android.view.View.OnClickListener l){listener=l;}public void setEnabled(boolean b){enabled=b;}
public boolean isEnabled(){return enabled;}public boolean performClick(){if(!enabled||!isVisibleForHost())return false;listener.onClick(this);return true;} }
'''
    result['android/widget/LinearLayout.java'] = '''package android.widget; public class LinearLayout extends android.view.View {
public static final int VERTICAL=1;public final java.util.List<android.view.View> children=new java.util.ArrayList<>();
public LinearLayout(android.content.Context c){}public void setOrientation(int n){}public void removeAllViews(){children.clear();}
public void addView(android.view.View v){v.parent=this;children.add(v);}public void addView(android.view.View v,LayoutParams p){v.parent=this;children.add(v);}
public static class LayoutParams {public LayoutParams(int w,int h){}public LayoutParams(int w,int h,float f){}} }
'''
    result['android/widget/ScrollView.java'] = '''package android.widget;public class ScrollView extends android.view.View {
public ScrollView(android.content.Context c){}public void addView(android.view.View v){v.parent=this;}public void setFillViewport(boolean b){}public boolean fullScroll(int n){return true;}}
'''
    result.update({
        'android/graphics/Rect.java': 'package android.graphics;public class Rect {public int left,top,right,bottom;public int width(){return right-left;}public int height(){return bottom-top;}}',
        'android/graphics/ColorFilter.java': 'package android.graphics;public class ColorFilter {}',
        'android/graphics/PixelFormat.java': 'package android.graphics;public class PixelFormat {public static final int TRANSLUCENT=-3;}',
        'android/graphics/Paint.java': 'package android.graphics;public class Paint {public static final int ANTI_ALIAS_FLAG=1;public enum Style {STROKE}private int color,alpha;private float width;private Style style;private ColorFilter filter;public Paint(int n){}public void setColor(int n){color=n;}public int getColor(){return color;}public void setStrokeWidth(float n){width=n;}public float getStrokeWidth(){return width;}public void setStyle(Style s){style=s;}public Style getStyle(){return style;}public void setAlpha(int n){alpha=n;}public int getAlpha(){return alpha;}public void setColorFilter(ColorFilter c){filter=c;}public ColorFilter getColorFilter(){return filter;}}',
        'android/graphics/Path.java': 'package android.graphics;public class Path {public void moveTo(float x,float y){}public void lineTo(float x,float y){}}',
        'android/graphics/Canvas.java': 'package android.graphics;public class Canvas {public int commands;public int save(){return 1;}public void restoreToCount(int n){}public void translate(float x,float y){}public void scale(float x,float y){}public void drawRoundRect(float a,float b,float c,float d,float e,float f,Paint p){commands++;}public void drawArc(float a,float b,float c,float d,float e,float f,boolean b1,Paint p){commands++;}public void drawLine(float a,float b,float c,float d,Paint p){commands++;}public void drawRect(float a,float b,float c,float d,Paint p){commands++;}public void drawPoint(float a,float b,Paint p){commands++;}public void drawPath(Path path,Paint p){commands++;}}',
        'android/graphics/drawable/Drawable.java': 'package android.graphics.drawable;public abstract class Drawable {private final android.graphics.Rect bounds=new android.graphics.Rect();public android.graphics.Rect getBounds(){return bounds;}public void setBounds(int a,int b,int c,int d){bounds.left=a;bounds.top=b;bounds.right=c;bounds.bottom=d;}public void invalidateSelf(){}public boolean isStateful(){return false;}protected boolean onStateChange(int[] s){return false;}public boolean setState(int[] s){return onStateChange(s);}public abstract void draw(android.graphics.Canvas c);public abstract void setAlpha(int a);public abstract void setColorFilter(android.graphics.ColorFilter c);public abstract int getOpacity();}',
    })
    # Minimal observable IME window/layout API surface; not Android measurement/routing.
    result['android/view/View.java'] = result['android/view/View.java'].replace('public boolean post(Runnable r){return true;}', '''
public boolean post(Runnable r){android.os.Handler.pending.add(r);return true;}
public boolean removeCallbacks(Runnable r){return android.os.Handler.pending.remove(r);}
public View(){}public View(android.content.Context c){}
public static final int LAYOUT_DIRECTION_LTR=0,LAYOUT_DIRECTION_RTL=1;public int layoutDirection;
public int width=800,height=600,windowX,windowY,left,top;public boolean attached=true,clickable,focusable;
public int getLeft(){return left;}public int getTop(){return top;}public int getRight(){return left+width;}public int getBottom(){return top+height;}
public void setLayoutDirection(int d){layoutDirection=d;}public int getLayoutDirection(){return layoutDirection;}
public boolean isShown(){return attached&&isVisibleForHost();}
public float translationX,translationY;public android.graphics.drawable.Drawable background;
public android.view.ViewGroup.LayoutParams layoutParams=new android.view.ViewGroup.LayoutParams(-1,-2);
public final java.util.List<OnLayoutChangeListener> layoutListeners=new java.util.ArrayList<>();
public interface OnLayoutChangeListener{void onLayoutChange(View v,int a,int b,int c,int d,int e,int f,int g,int h);}
public void addOnLayoutChangeListener(OnLayoutChangeListener l){layoutListeners.add(l);}
public void removeOnLayoutChangeListener(OnLayoutChangeListener l){layoutListeners.remove(l);}
public void dispatchLayout(){for(OnLayoutChangeListener l:layoutListeners.toArray(new OnLayoutChangeListener[0]))l.onLayoutChange(this,0,0,width,height,0,0,0,0);}
public interface OnAttachStateChangeListener{void onViewAttachedToWindow(View v);void onViewDetachedFromWindow(View v);}
public final java.util.List<OnAttachStateChangeListener> attachListeners=new java.util.ArrayList<>();
public void addOnAttachStateChangeListener(OnAttachStateChangeListener l){attachListeners.add(l);}public void removeOnAttachStateChangeListener(OnAttachStateChangeListener l){attachListeners.remove(l);}
// Opt-in attachment ordering only, not a complete Android View framework.
// Attach: self/listeners before children. Detach: children before self/listeners.
public void dispatchAttached(boolean value){if(value){attached=true;for(OnAttachStateChangeListener l:attachListeners.toArray(new OnAttachStateChangeListener[0]))l.onViewAttachedToWindow(this);if(this instanceof ViewGroup)for(View child:((ViewGroup)this).children)child.dispatchAttached(true);}else{if(this instanceof ViewGroup)for(View child:((ViewGroup)this).children)child.dispatchAttached(false);attached=false;for(OnAttachStateChangeListener l:attachListeners.toArray(new OnAttachStateChangeListener[0]))l.onViewDetachedFromWindow(this);}}
public interface OnTouchListener{boolean onTouch(View v,MotionEvent e);}public OnTouchListener touch;
public void setOnTouchListener(OnTouchListener l){touch=l;}
public static class AccessibilityDelegate {public void onInitializeAccessibilityNodeInfo(View v,android.view.accessibility.AccessibilityNodeInfo i){}public boolean performAccessibilityAction(View v,int a,android.os.Bundle b){return false;}}
public AccessibilityDelegate accessibilityDelegate;public void setAccessibilityDelegate(AccessibilityDelegate d){accessibilityDelegate=d;}public AccessibilityDelegate getAccessibilityDelegate(){return accessibilityDelegate;}
public void setClickable(boolean b){clickable=b;}public boolean isClickable(){return clickable;}public void setFocusable(boolean b){focusable=b;}public boolean isFocusable(){return focusable;}
public int getWidth(){return width;}public int getHeight(){return height;}public boolean isAttachedToWindow(){return attached;}
public void getLocationInWindow(int[] a){if(parent!=null){parent.getLocationInWindow(a);a[0]+=left+Math.round(translationX);a[1]+=top+Math.round(translationY);}else{a[0]=windowX;a[1]=windowY;}}
public android.content.res.Resources getResources(){return new android.content.res.Resources();}
public android.graphics.drawable.Drawable getBackground(){return background;}public void setBackground(android.graphics.drawable.Drawable d){background=d;}
public boolean accessibilityHeading;public void setAccessibilityHeading(boolean value){accessibilityHeading=value;}public boolean isAccessibilityHeading(){return accessibilityHeading;}
public WindowInsets rootInsets=new WindowInsets();public WindowInsets getRootWindowInsets(){return rootInsets;}
public void setLayoutParams(android.view.ViewGroup.LayoutParams p){layoutParams=p;}public android.view.ViewGroup.LayoutParams getLayoutParams(){return layoutParams;}
public void setTranslationX(float f){translationX=f;}public float getTranslationX(){return translationX;}public void setTranslationY(float f){translationY=f;}public float getTranslationY(){return translationY;}
private ViewPropertyAnimator animator;public ViewPropertyAnimator animate(){if(animator==null)animator=new ViewPropertyAnimator(this);return animator;}
public int layoutRequests;public void requestLayout(){layoutRequests++;}
public static class MeasureSpec{public static final int UNSPECIFIED=0,EXACTLY=1073741824,AT_MOST=-2147483648;public static int makeMeasureSpec(int s,int m){return s|m;}public static int getSize(int s){return s&1073741823;}public static int getMode(int s){return s&-1073741824;}}
// Opt-in measurement/layout ordering only, NOT an Android traversal implementation.
// Other fixture users retain the original measure-mutates-layout behavior.
public boolean measurementModel;private int measuredWidth,measuredHeight;public int lastWidthSpec,lastHeightSpec;
public int getMeasuredWidth(){return measurementModel?measuredWidth:width;}public int getMeasuredHeight(){return measurementModel?measuredHeight:height;}
protected void onLayout(boolean changed,int l,int t,int r,int b){}
protected void onMeasure(int w,int h){lastWidthSpec=w;lastHeightSpec=h;if(measurementModel){measuredWidth=MeasureSpec.getSize(w);measuredHeight=MeasureSpec.getSize(h);}else{width=MeasureSpec.getSize(w);height=MeasureSpec.getSize(h);}}public final void measure(int w,int h){onMeasure(w,h);}
''')
    result['android/view/ViewPropertyAnimator.java'] = '''package android.view;public class ViewPropertyAnimator {
private final View view; public float targetX; public long duration; public boolean running;
ViewPropertyAnimator(View view){this.view=view;}public ViewPropertyAnimator translationX(float x){targetX=x;return this;}
public ViewPropertyAnimator setDuration(long ms){duration=ms;return this;}public void start(){running=true;}
public void cancel(){running=false;}public void finishForHost(){if(running){view.setTranslationX(targetX);running=false;}}
}'''
    result['android/view/ViewGroup.java'] = '''package android.view;public class ViewGroup extends View {
public ViewGroup(){}public ViewGroup(android.content.Context c){super(c);}public final java.util.List<View> children=new java.util.ArrayList<>();
private boolean clipChildren=true;public boolean getClipChildren(){return clipChildren;}public void setClipChildren(boolean value){clipChildren=value;}
public void addView(View v){v.parent=this;children.add(v);}public void addView(View v,LayoutParams p){v.layoutParams=p;addView(v);}
public void removeAllViews(){children.clear();}public int getChildCount(){return children.size();}public View getChildAt(int i){return children.get(i);}
public static class LayoutParams {public int width,height;public LayoutParams(int w,int h){width=w;height=h;}}
}'''
    result['android/widget/LinearLayout.java'] = '''package android.widget;public class LinearLayout extends android.view.ViewGroup {
public static boolean measureContentForHost;public static final int VERTICAL=1;public int orientation,gravity;
protected void onMeasure(int w,int h){if(!measureContentForHost||android.view.View.MeasureSpec.getMode(h)==1073741824){super.onMeasure(w,h);return;}int desired=0;for(android.view.View v:children)if(v.getVisibility()!=8)desired+=v.layoutParams.height>=0?v.layoutParams.height:v.height;int mode=android.view.View.MeasureSpec.getMode(h);int size=android.view.View.MeasureSpec.getSize(h);super.onMeasure(w,android.view.View.MeasureSpec.makeMeasureSpec(mode==0?desired:Math.min(desired,size),1073741824));}
public void setGravity(int n){gravity=n;}public int getGravity(){return gravity;}public LinearLayout(android.content.Context c){super(c);}public void setOrientation(int n){orientation=n;}public int getOrientation(){return orientation;}
public static class LayoutParams extends android.view.ViewGroup.LayoutParams {public float weight;public LayoutParams(int w,int h){super(w,h);}public LayoutParams(int w,int h,float f){super(w,h);weight=f;}}}'''
    result['android/widget/ScrollView.java'] = '''package android.widget;public class ScrollView extends android.view.ViewGroup {
public boolean fill;public ScrollView(android.content.Context c){super(c);}public void setFillViewport(boolean b){fill=b;}public boolean isFillViewport(){return fill;}public boolean fullScroll(int n){return true;}}'''
    result['android/widget/FrameLayout.java'] = '''package android.widget;public class FrameLayout extends android.view.ViewGroup {
public FrameLayout(android.content.Context c){super(c);}
public boolean suppressLayoutChange;private int oldWidth,oldHeight;
public void dispatchLayout(){boolean changed=oldWidth!=width||oldHeight!=height;oldWidth=width;oldHeight=height;onLayout(changed,0,0,width,height);if(!suppressLayoutChange)super.dispatchLayout();for(android.view.View child:children)child.dispatchLayout();}
protected void onLayout(boolean changed,int l,int t,int r,int b){if(width<=0||height<=0)return;for(android.view.View child:children){LayoutParams p=(LayoutParams)child.layoutParams;
child.width=p.width>=0?p.width:width;child.height=p.height>=0?p.height:Math.min(child.height,height);
int g=p.gravity==-1?(android.view.Gravity.TOP|android.view.Gravity.START):p.gravity;
boolean relative=(g&0x00800000)!=0;int horizontal=g&7;boolean right=relative?(layoutDirection==LAYOUT_DIRECTION_RTL?horizontal==3:horizontal==5):horizontal==5;
child.left=right?width-child.width:0;child.top=(g&112)==80?height-child.height:0;}
}
public static class LayoutParams extends android.view.ViewGroup.LayoutParams {public int gravity=-1;public LayoutParams(int w,int h){super(w,h);}public LayoutParams(int w,int h,int g){super(w,h);gravity=g;}}}'''
    result['android/widget/TextView.java'] = result['android/widget/TextView.java'].replace('public void setTextIsSelectable', 'public int gravity;public void setGravity(int n){gravity=n;}public int getGravity(){return gravity;}public void setTextIsSelectable')
    result['android/widget/PopupWindow.java'] = '''package android.widget; public class PopupWindow {
public static final int INPUT_METHOD_NOT_NEEDED=2;private final android.view.View content;public final boolean focusable;
private boolean showing;private OnDismissListener listener;public android.view.View anchor;public boolean outsideTouchable;public int inputMethodMode;public float elevation;public static boolean failShow;
public PopupWindow(android.view.View v,int width,int height,boolean focusable){content=v;this.focusable=focusable;}
public android.view.View getContentView(){return content;}public boolean isShowing(){return showing;}
public void setBackgroundDrawable(android.graphics.drawable.Drawable d){}public void setOutsideTouchable(boolean b){outsideTouchable=b;}public boolean isOutsideTouchable(){return outsideTouchable;}
public void setInputMethodMode(int m){inputMethodMode=m;}public int getInputMethodMode(){return inputMethodMode;}public void setElevation(float v){elevation=v;}public float getElevation(){return elevation;}
public void showAsDropDown(android.view.View v,int x,int y,int gravity){if(failShow)throw new IllegalStateException("host invalid token");anchor=v;showing=true;}
public interface OnDismissListener{void onDismiss();}public void setOnDismissListener(OnDismissListener l){listener=l;}public OnDismissListener dismissListenerForHost(){return listener;}
public void dismiss(){if(showing){showing=false;if(listener!=null)listener.onDismiss();}}
}'''
    # Native history cards: observable touch/menu/clipboard APIs only, never system routing.
    result['android/view/View.java'] = result['android/view/View.java'].replace('public interface OnTouchListener', '''
public boolean pressed;public void setPressed(boolean b){pressed=b;}public boolean isPressed(){return pressed;}
public void cancelLongPress(){}public interface OnLongClickListener{boolean onLongClick(View v);}
public OnLongClickListener longListener;public void setOnLongClickListener(OnLongClickListener l){longListener=l;}
public boolean performLongClick(){return longListener!=null&&longListener.onLongClick(this);}
public void requestDisallowInterceptTouchEvent(boolean value){disallow=value;}public boolean disallow;
public interface OnTouchListener''')
    result['android/view/ViewGroup.java'] = result['android/view/ViewGroup.java'].replace('public void removeAllViews()', 'public void removeView(View v){children.remove(v);v.parent=null;}public void addView(View v,int index){v.parent=this;children.add(index,v);}public void removeAllViews()')
    result['android/widget/TextView.java'] = result['android/widget/TextView.java'].replace('public void setTextSize(float n){}', 'public float textSize;public void setTextSize(float n){textSize=n;}')
    result['android/view/ViewConfiguration.java'] = 'package android.view;public class ViewConfiguration {public static ViewConfiguration get(android.content.Context c){return new ViewConfiguration();}public int getScaledTouchSlop(){return 8;}}'
    result['android/view/KeyEvent.java'] = 'package android.view;public class KeyEvent {public static final int KEYCODE_BACK=4;}'
    result['android/os/PersistableBundle.java'] = 'package android.os;public class PersistableBundle {public boolean sensitive;public void putBoolean(String k,boolean v){if(!k.equals("android.content.extra.IS_SENSITIVE"))throw new AssertionError("sensitive clipboard key");sensitive=v;}}'
    result['android/content/ClipDescription.java'] = 'package android.content;public class ClipDescription {public android.os.PersistableBundle extras;public void setExtras(android.os.PersistableBundle b){extras=b;}public android.os.PersistableBundle getExtras(){return extras;}}'
    result['android/content/ClipData.java'] = 'package android.content;public class ClipData {public CharSequence label,text;public final ClipDescription description=new ClipDescription();public ClipDescription getDescription(){return description;}public static ClipData newPlainText(CharSequence l,CharSequence t){ClipData c=new ClipData();c.label=l;c.text=t;return c;}}'
    result['android/content/ClipboardManager.java'] = 'package android.content;public class ClipboardManager {public static int writes;public static ClipData last;public static boolean fail;public void setPrimaryClip(ClipData c){if(fail)throw new SecurityException();last=c;writes++;}}'
    result['android/content/Context.java'] = result['android/content/Context.java'].replace('public static final String INPUT_METHOD_SERVICE', 'public static final String KEYGUARD_SERVICE="keyguard";public static final String CLIPBOARD_SERVICE="clipboard";public static final String INPUT_METHOD_SERVICE').replace('return new android.view.inputmethod.InputMethodManager();', 'return n.equals(KEYGUARD_SERVICE)?new android.app.KeyguardManager():n.equals(CLIPBOARD_SERVICE)?new android.content.ClipboardManager():new android.view.inputmethod.InputMethodManager();')
    result['android/graphics/Rect.java'] = '''package android.graphics;public class Rect {public int left,top,right,bottom;public Rect(){}public Rect(int l,int t,int r,int b){left=l;top=t;right=r;bottom=b;}public int width(){return right-left;}public int height(){return bottom-top;}public boolean intersect(int l,int t,int r,int b){left=Math.max(left,l);top=Math.max(top,t);right=Math.min(right,r);bottom=Math.min(bottom,b);return right>left&&bottom>top;}}'''
    result['android/graphics/Region.java'] = '''package android.graphics;public class Region {public Rect rect;public void setEmpty(){rect=null;}public boolean set(Rect r){rect=new Rect(r.left,r.top,r.right,r.bottom);return true;}public boolean contains(int x,int y){return rect!=null&&x>=rect.left&&x<rect.right&&y>=rect.top&&y<rect.bottom;}}'''
    result['android/graphics/drawable/ColorDrawable.java'] = '''package android.graphics.drawable;public class ColorDrawable extends Drawable {public final int color;public ColorDrawable(int c){color=c;}public void draw(android.graphics.Canvas c){}public void setAlpha(int a){}public void setColorFilter(android.graphics.ColorFilter f){}public int getOpacity(){return -3;}}'''
    result['android/content/res/ColorStateList.java'] = 'package android.content.res;public class ColorStateList {public static ColorStateList valueOf(int color){return new ColorStateList();}}'
    result['android/graphics/drawable/GradientDrawable.java'] = '''package android.graphics.drawable;public class GradientDrawable extends ColorDrawable {
public static final int OVAL=1;private int shape;public int color,width;public GradientDrawable(){super(0);}public void setColor(int c){color=c;}public void setSize(int w,int h){width=w;}
public void setShape(int s){shape=s;}public int getShape(){return shape;}}'''
    result['android/graphics/drawable/RippleDrawable.java'] = '''package android.graphics.drawable;public class RippleDrawable extends ColorDrawable {
public final Drawable content;public RippleDrawable(android.content.res.ColorStateList color,Drawable content,Drawable mask){super(0);this.content=content;}}'''
    result['android/view/Gravity.java'] = 'package android.view;public class Gravity {public static final int CENTER=17,CENTER_VERTICAL=16,TOP=48,LEFT=3,RIGHT=5,START=0x00800003;}'
    result['android/view/accessibility/AccessibilityNodeInfo.java'] = '''package android.view.accessibility;public class AccessibilityNodeInfo {public final java.util.List<AccessibilityAction> actions=new java.util.ArrayList<>();public void addAction(AccessibilityAction a){actions.add(a);}public static class AccessibilityAction {public final int id;public final CharSequence label;public AccessibilityAction(int id,CharSequence label){this.id=id;this.label=label;}}}'''
    result['android/view/MotionEvent.java'] = '''package android.view;public class MotionEvent {
public static final int ACTION_DOWN=0,ACTION_UP=1,ACTION_MOVE=2,ACTION_CANCEL=3,ACTION_POINTER_DOWN=5,ACTION_POINTER_UP=6;
public int action,index;public int[] ids;public float[] xs,ys;public float rawOffsetX;
public MotionEvent(int a,int i,int[] p,float[] x,float[] y){action=a;index=i;ids=p;xs=x;ys=y;}
public float getX(){return xs[0];}public float getY(){return ys[0];}public int getPointerCount(){return ids.length;}public int getActionMasked(){return action;}public int getActionIndex(){return index;}public int getPointerId(int i){return ids[i];}public int findPointerIndex(int id){for(int i=0;i<ids.length;i++)if(ids[i]==id)return i;return -1;}public float getRawX(){return getRawX(0);}public float getRawY(){return getRawY(0);}public float getRawX(int i){return xs[i]+rawOffsetX;}public float getRawY(int i){return ys[i];}}'''
    result['android/view/Window.java'] = result['android/view/Window.java'].replace('public View decor=new View();', '''public int width=-1,height=-2;public android.graphics.drawable.Drawable background=new android.graphics.drawable.ColorDrawable(0);
public void setLayout(int w,int h){width=w;height=h;}public void setBackgroundDrawable(android.graphics.drawable.Drawable d){background=d;}
public View decor=new View();''')
    result['android/view/WindowInsets.java'] = result['android/view/WindowInsets.java'].replace('public static int ime(){return 4;}', 'public static int ime(){return 4;}public static int systemGestures(){return 8;}').replace('public int requested;', 'public android.graphics.Insets getSystemGestureInsets(){return new android.graphics.Insets(0,0,0,0);}public int requested;')
    result['android/app/Dialog.java'] = 'package android.app;public class Dialog {public final android.view.Window window=new android.view.Window();public android.view.Window getWindow(){return window;}}'
    result['android/inputmethodservice/InputMethodService.java'] = result['android/inputmethodservice/InputMethodService.java'].replace('public void onCreate(){}', '''public final android.app.Dialog dialog=new android.app.Dialog();public int defaultInsets,connectionReads;
public RuntimeException connectionFailure,editorFailure;public Runnable connectionEvent=()->{};
public android.app.Dialog getWindow(){return dialog;}public void onConfigureWindow(android.view.Window w,boolean f,boolean c){w.setLayout(-1,-2);}public void onConfigurationChanged(android.content.res.Configuration c){}
public static class Insets {public static final int TOUCHABLE_INSETS_REGION=3;public int contentTopInsets,visibleTopInsets,touchableInsets;public final android.graphics.Region touchableRegion=new android.graphics.Region();}
public void onComputeInsets(Insets i){defaultInsets++;i.contentTopInsets=123;i.visibleTopInsets=123;}
public boolean onKeyDown(int c,android.view.KeyEvent e){return false;}public boolean onKeyUp(int c,android.view.KeyEvent e){return false;}public void onCreate(){}''').replace('getCurrentInputConnection(){return connection;}', 'getCurrentInputConnection(){connectionReads++;connectionEvent.run();if(connectionFailure!=null)throw connectionFailure;return connection;}').replace('getCurrentInputEditorInfo(){return info;}', 'getCurrentInputEditorInfo(){if(editorFailure!=null)throw editorFailure;return info;}')
    result['android/content/BroadcastReceiver.java'] = 'package android.content;public abstract class BroadcastReceiver {public abstract void onReceive(Context c,Intent i);}'
    result['android/content/IntentFilter.java'] = 'package android.content;public class IntentFilter {public IntentFilter(String action){}}'
    result['android/content/Context.java'] = result['android/content/Context.java'].replace('public static final int MODE_PRIVATE=0;', 'public static final int RECEIVER_NOT_EXPORTED=4;public static BroadcastReceiver receiver;public Intent registerReceiver(BroadcastReceiver r,IntentFilter f){receiver=r;return null;}public Intent registerReceiver(BroadcastReceiver r,IntentFilter f,int flags){receiver=r;return null;}public void unregisterReceiver(BroadcastReceiver r){if(receiver==r)receiver=null;}public static final int MODE_PRIVATE=0;')
    result['android/content/Intent.java'] = result['android/content/Intent.java'].replace('public static final String ACTION_CREATE_DOCUMENT', 'public static final String ACTION_SCREEN_OFF="screen-off";public static final String ACTION_CREATE_DOCUMENT')
    result['android/os/IBinder.java'] = 'package android.os;public interface IBinder {}'
    result['android/os/Binder.java'] = 'package android.os;public class Binder implements IBinder {}'
    result['android/os/Bundle.java'] = 'package android.os;public class Bundle {private final java.util.Map<String,IBinder> binders=new java.util.HashMap<>();public void putBinder(String k,IBinder v){binders.put(k,v);}public IBinder getBinder(String k){return binders.get(k);}}'
    result['android/view/inputmethod/EditorInfo.java'] = result['android/view/inputmethod/EditorInfo.java'].replace('public String packageName', 'public android.os.Bundle extras;public String packageName')
    result['android/view/View.java'] = result['android/view/View.java'].replace('public boolean pressed;', 'public boolean focused=true,windowFocused=true;public int focusRequests;public boolean requestFocus(){focusRequests++;focused=true;return true;}public boolean isFocused(){return focused;}public boolean hasWindowFocus(){return windowFocused;}public boolean pressed;')
    result['android/content/Context.java'] = result['android/content/Context.java'].replace('public static final int MODE_PRIVATE=0;', 'public String getPackageName(){return "org.llmasr.minimal";}public static final int MODE_PRIVATE=0;')
    result['android/app/Activity.java'] = result['android/app/Activity.java'].replace('protected void onPause(){}', 'public void onWindowFocusChanged(boolean f){}protected void onStop(){}protected void onPause(){}')
    result['android/app/KeyguardManager.java'] = 'package android.app;public class KeyguardManager {public static boolean locked;public boolean isDeviceLocked(){return locked;}}'
    result['android/os/SystemClock.java'] = 'package android.os;public class SystemClock {public static long elapsedRealtime(){return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}}'
    result['android/widget/EditText.java'] = 'package android.widget;public class EditText extends TextView {public EditText(android.content.Context c){super(c);}public void setFreezesText(boolean b){}public void setInputType(int n){}public int options,selection=-1;public int length(){return getText().length();}public void setSelection(int n){selection=n;}public void setImeOptions(int n){options=n;}public android.view.inputmethod.InputConnection onCreateInputConnection(android.view.inputmethod.EditorInfo info){info.imeOptions=options;info.inputType=1;info.packageName="org.llmasr.minimal";return(t,n)->true;}public int textColor,hintColor,highlightColor;public android.graphics.drawable.GradientDrawable caret; public void setTextColor(int c){textColor=c;}public void setHintTextColor(int c){hintColor=c;}public void setHighlightColor(int c){highlightColor=c;}public void setTextCursorDrawable(android.graphics.drawable.Drawable cursor){caret=(android.graphics.drawable.GradientDrawable)cursor;}public void setImportantForAutofill(int n){}public void setMinLines(int n){}public void setEnabled(boolean b){}}'
    result['android/text/InputType.java'] = 'package android.text;public class InputType {public static final int TYPE_CLASS_TEXT=1,TYPE_TEXT_FLAG_MULTI_LINE=131072,TYPE_TEXT_FLAG_NO_SUGGESTIONS=524288;}'
    result['android/view/inputmethod/EditorInfo.java'] = result['android/view/inputmethod/EditorInfo.java'].replace('public String packageName', 'public static final int IME_FLAG_NO_PERSONALIZED_LEARNING=16777216,IME_FLAG_NO_EXTRACT_UI=268435456;public String packageName')
    result['android/view/View.java'] = result['android/view/View.java'].replace('public boolean pressed;', 'public static final int IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS=8;public void setSaveEnabled(boolean b){}public boolean pressed;')
    result['android/app/Activity.java'] = result['android/app/Activity.java'].replace('protected void onCreate(android.os.Bundle b){}', 'protected void onSaveInstanceState(android.os.Bundle b){}protected void onCreate(android.os.Bundle b){}')
    result['android/view/Window.java'] = result['android/view/Window.java'].replace('public int width=-1', 'public int addedFlags,clearedFlags;public void addFlags(int f){addedFlags|=f;}public void clearFlags(int f){clearedFlags|=f;}public int width=-1')
    result['android/view/WindowManager.java'] = result['android/view/WindowManager.java'].replace('public static final int', 'public static final int FLAG_SECURE=8192,FLAG_DIM_BEHIND=2;public static final int', 1)
    # Real graph, deliberately unavailable TTS in ASR/IME host fixtures.
    # Keep generated bytes in the same inventory used by the marker verifier.
    result['org/llmasr/minimal/tts/MeloApp.kt'] = (ROOT / 'tests/fixtures/melotts/MeloUnavailableHost.kt').read_text()
    result['org/llmasr/minimal/tts/MeloRuntime.kt'] = (ROOT / 'tests/fixtures/melotts/MeloRuntimeHost.kt').read_text()
    return result


def prepare(directory):
    sources = []
    # The canonical host list is owned by the existing shell entry, not duplicated.
    import re
    body, = re.findall(r'^host_classes=\(\n(.*?)^\)', (ROOT / 'scripts/test-minimal-apk.sh').read_text(), re.M | re.S)
    production = [source(name.replace('.', '/')) for name in body.split()]
    production += [source(name) for name in SELECTED if source(name) not in production]
    production += [source('platform/OperationContext'), source('ime/ImeBackend'), source('model/AndroidModelVerificationIo'), source('model/SafModelZipSource')]
    for path in production:
        target = directory / 'production' / path.relative_to(ROOT)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)
        sources.append(target)
    migrated = ('MinimalApkTest', 'ResultFilesTest', 'NativeResponseTest', 'ModelOperationControlTest',
                'ModelRepositoryDeleteTest', 'ModelPrivateRootTest', 'TextExportFatalTest', 'TextExportSafetyTest',
                'AdmissionBoundaryTest', 'ImeSessionTest', 'InferenceAdapterTest', 'LogExportTest', 'ModelAndroidHelpersTest', 'ModelManagementControllerTest', 'ModelNotificationTest', 'ModelProviderBoundaryTest', 'ModelReadinessTest', 'ModelRepositoryCancelTest', 'ModelRepositoryTest', 'ModelZipImportTest', 'ModelReviewFixTest', 'RecordingRaceTest', 'RequestRunnerTest', 'RuntimeLogCoreTest', 'RuntimeLogStoreErrorTest', 'RuntimeLogWorkerErrorTest', 'TaskCoordinatorTest', 'TextExportTest')
    callers = sorted((ROOT / 'tests').glob('*.java'))
    for name in migrated:
        matches = [ROOT / 'tests' / (name + suffix) for suffix in ('.java', '.kt')
                   if (ROOT / 'tests' / (name + suffix)).is_file()]
        require(len(matches) == 1 and matches[0].suffix == '.kt', 'missing/duplicate migrated caller ' + name)
        callers.append(matches[0])
    for path in callers:
        target = directory / 'callers' / path.name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)
        sources.append(target)
    for fixture_name in ('NextAppContractTest.java', 'SharedLiveCallersTest.java'):
        fixture = ROOT / 'tests/fixtures/kotlin-next' / fixture_name
        target = directory / 'callers' / fixture.name
        shutil.copyfile(fixture, target)
        sources.append(target)
    for name, text in stubs().items():
        target = directory / 'fakes' / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text + '\n')
        sources.append(target)
    return sources


PANEL_UI = APP_BASE / 'ImePanelUi.kt'
PANEL_SINK = ROOT / 'tests/fixtures/kotlin-next/ImePanelUiHost.kt.in'
PANEL_FAKE_PATH = Path('org/llmasr/minimal/ImePanelUi.kt')
VIEW_HOST_BASE = '2ea2216e391386c2b750274044bacc884105473a'


def panel_sink_text():
    declarations, boundary, _ = PANEL_UI.read_text().partition('    private val owner = PanelOwner()')
    require(boundary and '    data class ImeHistoryUi' in declarations, 'cannot extract production IME snapshot declarations')
    declarations = '\n'.join(line for line in declarations.splitlines()
                             if not line.startswith(('import androidx.', 'import kotlinx.')))
    return declarations + '\n' + PANEL_SINK.read_text()


def panel_sink(directory):
    target = directory / 'fakes' / PANEL_FAKE_PATH
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(panel_sink_text())
    return target


def prepare_current(directory):
    return [*prepare(directory), panel_sink(directory)]


def frozen_view_callers(directory, sources):
    """Use the original View assertions only for explicitly historical source replays."""
    names = {'NextAppContractTest.java', 'SharedLiveCallersTest.java', 'ImeHistoryContractTest.java'}
    frozen = []
    for path in sources:
        if path.name not in names:
            frozen.append(path)
            continue
        target = directory / 'view-callers' / path.name
        target.parent.mkdir(parents=True, exist_ok=True)
        ref = f'{VIEW_HOST_BASE}:tests/fixtures/kotlin-next/{path.name}'
        target.write_bytes(subprocess.check_output(['git', 'show', ref], cwd=ROOT))
        frozen.append(target)
    return frozen


def identity(path):
    data = path.read_bytes()
    return {'path': str(path), 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()}


def suite(directory, green_only):
    directory.mkdir(parents=True, exist_ok=False)
    sources = prepare_current(directory)
    (directory / 'inputs.json').write_text(json.dumps([identity(p) for p in sources], indent=2) + '\n')
    stdlib = Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar'
    require(stdlib.is_file(), 'fixed stdlib missing')

    def compile_run(label, mode='all', diagnostic=None):
        classes = directory / ('classes-' + label)
        require(not classes.exists(), 'fresh class output required')
        result = owned.execute(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '',
                                *map(str, sources)], directory, label + '-compile', 270)
        require(result.returncode == 0, 'compilation failure NOT target red ' + label + '\n' + result.stderr.decode())
        result = owned.execute(['java', '-cp', str(classes) + ':' + str(stdlib), 'NextAppContractTest', mode],
                               directory, label + '-run', 45)
        if diagnostic is None:
            require(result.returncode == 0 and b'PASS next real app/controller host contracts' in result.stdout,
                    'contract green failed ' + label + '\n' + result.stderr.decode())
        else:
            require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic).encode() in result.stderr,
                    'not exact behavioral red ' + label + '\n' + result.stderr.decode())
        return classes

    baseline_classes = compile_run('green')
    shared = owned.execute(['java', '-cp', str(baseline_classes) + ':' + str(stdlib), 'SharedLiveCallersTest'],
                           directory, 'shared-live-callers', 65)
    require(shared.returncode == 0 and b'PASS shared live App and IME callers' in shared.stdout,
            'shared live real caller contract failed\n' + shared.stderr.decode())
    abi = owned.execute(['java', '-cp', str(baseline_classes) + ':' + str(stdlib), 'KotlinMigrationTest'],
                        directory, 'controller-java-abi', 45)
    require(abi.returncode == 0 and b'PASS next Controller Java ABI/nullable wiring' in abi.stdout,
            'Controller Java ABI failed\n' + abi.stderr.decode())
    if not green_only:
        mutations = [
            ('modelmanagement/ModelManagementController', 'fallback', 'if (fallbackKind != null) safeLog(fallbackKind, op.id, "failed")', 'if (false && fallbackKind != null) safeLog(fallbackKind, op.id, "failed")', 'maintenance rejection terminal missing: IMPORT'),
            ('modelmanagement/ModelManagementController', 'notification', 'state.notifyListeners()', 'synchronized(this) { state.notifyListeners() }', 'INSPECT listeners must be outside controller monitor'),
            ('AppGraph', 'graph', 'if (appContext == null) throw IllegalArgumentException("appContext required")', 'if (INSTANCE != null) return\n            if (appContext == null) throw IllegalArgumentException("appContext required")', 'installed Graph must still reject null context before fast return'),
            ('transcription/AsrOperation', 'operation', 'reports!!.writeSuccess(ctx, r, wav, seconds, language, source)', 'ctx.inferenceReported = true\n        reports!!.writeSuccess(ctx, r, wav, seconds, language, source)', 'success report must precede inferenceReported'),
            ('AsrImeService', 'service', 'visible = false; invalidate(); render(); super.onFinishInputView(finishingInput)', 'visible = false; render(); super.onFinishInputView(finishingInput)', 'Service finishView must invalidate old session'),
        ]
        for owner, mode, before, after, diagnostic in mutations:
            candidates = [p for p in sources if p.stem == Path(owner).name and p.suffix == '.kt']
            require(len(candidates) == 1, 'mutant requires Kotlin production ' + owner)
            target = candidates[0]
            original = target.read_bytes()
            text = original.decode()
            if mode == 'notification':
                # pending INSPECT's notification only, not arbitrary all callbacks.
                marker = 'if (startKind != null) safeLog(startKind, op.id, "ok")\n        state.notifyListeners()'
                before, after = marker, marker.replace('state.notifyListeners()', 'synchronized(this) { state.notifyListeners() }')
            require(text.count(before) == 1, 'mutant anchor not unique ' + mode)
            try:
                target.write_text(text.replace(before, after, 1))
                compile_run(mode + '-red', mode, diagnostic)
            finally:
                # execute raises on unconfirmed teardown: preserve the exact input tree.
                record = directory / (mode + '-red-compile.json')
                state = json.loads(record.read_text()) if record.exists() else {}
                run_record = directory / (mode + '-red-run.json')
                run_state = json.loads(run_record.read_text()) if run_record.exists() else state
                if state.get('owned_exited') and run_state.get('owned_exited'):
                    target.write_bytes(original)
            require(target.read_bytes() == original, 'restoration refused or failed ' + mode)
            compile_run(mode + '-restored', mode)
            print('PASS next production mutant compile0/exact assertion1/restored0 ' + mode, flush=True)
    (directory / 'result.json').write_text(json.dumps({'pass': True, 'green_only': green_only,
        'driver': identity(Path(__file__)), 'caller': identity(ROOT / 'tests/fixtures/kotlin-next/NextAppContractTest.java'),
        'not_android': True}, indent=2) + '\n')
    print('PASS next real production migration evidence ' + str(directory), flush=True)


def compat_suite(directory):
    """Maintained compatibility route; 3 compiles + 6 runs, independent of default five mutants."""
    directory.mkdir(parents=True, exist_ok=False)
    sources = prepare_current(directory)
    (directory / 'inputs.json').write_text(json.dumps([identity(p) for p in sources], indent=2) + '\n')
    stdlib = Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar'

    def compile_current(label):
        classes = directory / ('classes-' + label)
        result = owned.execute(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '',
                                *map(str, sources)], directory, label + '-compile', 270)
        require(result.returncode == 0, 'compat compilation failure NOT target red ' + label + '\n' + result.stderr.decode())
        return classes

    def run(classes, label, mode, diagnostic=None):
        result = owned.execute(['java', '-cp', str(classes) + ':' + str(stdlib), 'NextAppContractTest', mode],
                               directory, label + '-run', 45)
        if diagnostic is None:
            require(result.returncode == 0 and b'PASS next real app/controller host contracts' in result.stdout,
                    'compat green failed ' + label + '\n' + result.stderr.decode())
        else:
            require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic).encode() in result.stderr,
                    'compat not exact external red ' + label + '\n' + result.stderr.decode())

    run(compile_current('compat-green'), 'compat-green', 'compat-all')
    mutations = {
        'AppGraph': [('unchanged<android.net.Uri>(target)', 'target!!', 2)],
        'AsrOperation': [('unchanged<Uri>(uri)', 'uri!!', 1)],
        'ActivityWindow': [('unchanged<android.window.OnBackInvokedCallback>(callback as android.window.OnBackInvokedCallback?)',
                            'callback as android.window.OnBackInvokedCallback', 1)],
    }
    originals = {}
    for name, replacements in mutations.items():
        targets = [p for p in sources if p.stem == name and p.suffix == '.kt']
        require(len(targets) == 1, 'compat Kotlin owner missing/duplicate ' + name)
        target = targets[0]
        originals[target] = target.read_bytes()
        text = originals[target].decode()
        for before, after, count in replacements:
            require(text.count(before) == count, 'compat unique target count ' + name)
            text = text.replace(before, after)
        target.write_text(text)
    try:
        classes = compile_current('earlycheck')
        for mode, diagnostic in [('graph-log', 'Graph log null must reach receiver'),
                                  ('graph-text', 'Graph text null must reach receiver'),
                                  ('wave-null', 'Wave null must reach receiver'),
                                  ('window-null', 'Window null must reach receiver')]:
            run(classes, 'earlycheck-' + mode, 'compat-' + mode, diagnostic)
            print('PASS compat production earlycheck compile0/exact external assertion1 ' + mode, flush=True)
    finally:
        # Unconfirmed owned exit preserves the exact mutant inputs for diagnosis.
        records = [json.loads(p.read_text()) for p in directory.glob('earlycheck*.json')]
        if records and all(record.get('owned_exited') for record in records):
            for target, original in originals.items():
                target.write_bytes(original)
    require(all(p.read_bytes() == original for p, original in originals.items()), 'compat restoration refused or mismatched')
    run(compile_current('compat-restored'), 'compat-restored', 'compat-all')
    (directory / 'result.json').write_text(json.dumps({'pass': True, 'compat_only': True,
        'driver': identity(Path(__file__)), 'caller': identity(ROOT / 'tests/fixtures/kotlin-next/NextAppContractTest.java'),
        'compiles': 3, 'runs': 6, 'compile_timeout': 270, 'run_timeout': 45,
        'not_android': True}, indent=2) + '\n')
    print('PASS maintained production self/distinct/close compatibility and four nullable SDK receivers ' + str(directory), flush=True)


def ime_return_suite(directory):
    """Independent bounded IME slice: green + four exact reds/restores = 9 compiles/runs."""
    directory.mkdir(parents=True, exist_ok=False)
    sources = prepare_current(directory)
    (directory / 'inputs.json').write_text(json.dumps([identity(p) for p in sources], indent=2) + '\n')
    stdlib = Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar'
    require(stdlib.is_file(), 'fixed stdlib missing')
    attempted = []
    java_tmp = directory / 'java-tmp'
    java_tmp.mkdir()

    def execute(argv, label, timeout):
        # Register before invoking the runner, including launch/observer failures.
        attempted.append(directory / (label + '.json'))
        (directory / 'attempted.json').write_text(json.dumps([str(p) for p in attempted], indent=2) + '\n')
        return owned.execute(argv, directory, label, timeout)

    def quiescent():
        for path in attempted:
            try:
                record = json.loads(path.read_text())
            except (OSError, ValueError):
                return False
            if record.get('owned_exited') is not True or record.get('root_reaped') is not True:
                return False
        return True

    def compile_run(label, mode='ime-return', diagnostic=None):
        classes = directory / ('classes-' + label)
        require(not classes.exists(), 'fresh IME class output required')
        compiled = execute(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '',
                            *map(str, sources)], label + '-compile', 270)
        require(compiled.returncode == 0, 'IME compilation failure NOT target red ' + label + '\n' + compiled.stderr.decode())
        result = execute(['java', '-Djava.io.tmpdir=' + str(java_tmp), '-cp', str(classes) + ':' + str(stdlib), 'NextAppContractTest', mode],
                         label + '-run', 45)
        if diagnostic is None:
            require(result.returncode == 0 and b'PASS next real app/controller host contracts' in result.stdout,
                    'IME green failed ' + label + '\n' + result.stderr.decode())
        else:
            require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic).encode() in result.stderr,
                    'IME not exact behavioral red ' + label + '\n' + result.stderr.decode())

    mutations = [
        ('AsrImeService', 'ime-fallback', 'if (!accepted) showKeyboardPicker()', 'if (false && !accepted) showKeyboardPicker()',
         'previous failure must launch picker once'),
        ('AsrImeService', 'ime-invalidation', 'visible = false; invalidate() // Return invalidates without clearing platform show intent.',
         'visible = false // MUTANT: old return transaction left live.', 'external switch must invalidate before platform request'),
        ('ImeController', 'ime-hide',
         'try { hide!!.run() } catch (ignored: RuntimeException) { /* Best-effort hide must not suppress the explicit action. */ }',
         'hide!!.run()', 'hide failure must not suppress external attempt'),
        ('AsrImeService', 'ime-restart', 'val canRecover = !poisoned && settingsUncertain.isEmpty() && recoverable()', 'val canRecover = false',
         'visible failed switch must allow manual fresh restart'),
    ]
    primary = None
    try:
        compile_run('ime-green')
        for name, mode, before, after, diagnostic in mutations:
            targets = [p for p in sources if p.stem == name and p.suffix == '.kt']
            require(len(targets) == 1, 'IME unique production owner ' + name)
            target = targets[0]; original = target.read_bytes(); text = original.decode()
            require(text.count(before) == 1, 'IME mutant unique anchor ' + mode)
            try:
                target.write_text(text.replace(before, after, 1))
                compile_run(mode + '-red', mode, diagnostic)
            finally:
                # Missing/corrupt/unknown records are never evidence of exited readers.
                if quiescent():
                    target.write_bytes(original)
            require(target.read_bytes() == original, 'IME restoration refused or failed ' + mode)
            compile_run(mode + '-restored', mode)
            print('PASS IME production mutant compile0/exact assertion1/restored0 ' + mode, flush=True)
        require(quiescent(), 'IME owned exit unconfirmed; retain exact inputs')
        (directory / 'result.json').write_text(json.dumps({'pass': True, 'ime_return_only': True,
            'driver': identity(Path(__file__)), 'caller': identity(ROOT / 'tests/fixtures/kotlin-next/NextAppContractTest.java'),
            'compiles': 9, 'runs': 9, 'compile_timeout': 270, 'run_timeout': 45, 'not_android': True}, indent=2) + '\n')
        print('PASS independent IME return production evidence ' + str(directory), flush=True)
    except BaseException as failure:
        primary = failure
        raise
    finally:
        # Keep raw evidence and preserve the primary failure even if its ledger is unknown.
        try:
            owned.cleanup_workspace(directory, probe=quiescent, remove=False)
        except BaseException as cleanup_failure:
            if primary is None:
                raise
            primary.add_note('cleanup refused; retained ' + str(directory) + ': ' + repr(cleanup_failure))


def ime_model_ready_suite(directory, service_source=None, expect_red=False, mutation_names=None, transaction_mutants=False):
    """Independent seven-compile/JVM slice; old-source replay is one exact red only."""
    directory.mkdir(parents=True, exist_ok=False)
    sources = prepare_current(directory) if service_source is None else frozen_view_callers(directory, prepare(directory))
    targets = [p for p in sources if p.stem == 'AsrImeService' and p.suffix == '.kt']
    require(len(targets) == 1, 'readiness unique real Service source')
    target = targets[0]
    if service_source is not None:
        shutil.copyfile(service_source, target)
    (directory / 'inputs.json').write_text(json.dumps([identity(p) for p in sources], indent=2) + '\n')
    stdlib = Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar'
    require(stdlib.is_file(), 'fixed stdlib missing')
    attempted = []
    java_tmp = directory / 'java-tmp'
    java_tmp.mkdir()

    def execute(argv, label, timeout):
        attempted.append(directory / (label + '.json'))
        (directory / 'attempted.json').write_text(json.dumps([str(p) for p in attempted], indent=2) + '\n')
        return owned.execute(argv, directory, label, timeout)

    def quiescent():
        for path in attempted:
            try:
                record = json.loads(path.read_text())
            except (OSError, ValueError):
                return False
            if (not isinstance(record, dict)
                    or record.get('owned_exited') is not True or record.get('root_reaped') is not True
                    or record.get('runner') != 'owned-linux-session-v1'
                    or type(record.get('exit')) is not int
                    or 'primary' not in record
                    or (record['primary'] is not None and not isinstance(record['primary'], str))):
                return False
        return True

    def compile_run(label, diagnostic=None):
        classes = directory / ('classes-' + label)
        require(not classes.exists(), 'fresh readiness class output required')
        compiled = execute(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '',
                            *map(str, sources)], label + '-compile', 270)
        require(compiled.returncode == 0, 'readiness compilation failure NOT target red ' + label + '\n' + compiled.stderr.decode())
        result = execute(['java', '-Djava.io.tmpdir=' + str(java_tmp), '-cp', str(classes) + ':' + str(stdlib),
                          'NextAppContractTest', 'ime-model-ready'], label + '-run', 45)
        if diagnostic is None:
            require(result.returncode == 0 and b'PASS next real app/controller host contracts ime-model-ready' in result.stdout,
                    'readiness green failed ' + label + '\n' + result.stderr.decode())
        else:
            require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic).encode() in result.stderr,
                    'readiness not exact behavioral red ' + label + '\n' + result.stderr.decode())

    mutations = [
        ('proof-only-render', ' && !busy && wired\n', ' && !busy && wired && graph?.readiness()?.snapshot()?.ready() == true\n',
         'first-use record must be enabled without proof or resident'),
        # Mutate only permission at result publication. Leave hardware start,
        # allowed(), the main-thread dispatch, visibility and editor policy intact.
        ('stale-click-admission', 'override fun publish(result: Runnable) { dispatch(result, true) }',
         'override fun publish(result: Runnable) { dispatch(result, false) }',
         'permission change during prepare must prevent publication'),
        ('own-busy-priority', 'stage + (if (allowed && presentation.detail.isNotEmpty()) "\\n" + presentation.detail else "")',
         '"模型未准备，请返回首页→模型。"',
         'owned IME task must retain session progress while resident active'),
    ]
    if transaction_mutants:
        mutations = [
            ('omit-preparation', 'backend!!.prepare(control) { stage -> status(session, rev, stage) }',
             'backend!! // MUTANT: no explicit prepare', 'automatic SHA durable proof then capture with native prepare'),
            ('repeat-restore', 'val current = try { requireReady(); true } catch (unverified: IOException) { false }',
             'val current = false', 'valid current proof reuses resident without restore or SHA'),
            ('premature-capturing', 'phase = Phase.PREPARING', 'phase = Phase.CAPTURING', 'preparing is not capturing'),
        ]
    primary = None
    try:
        if expect_red:
            compile_run('old-source-red', 'first-use record must be enabled without proof or resident')
        else:
            compile_run('ready-green')
            for mode, before, after, diagnostic in mutations:
                if mutation_names is not None and mode not in mutation_names:
                    continue
                edits = ((before, after),) if isinstance(before, str) else before
                candidates = [p for p in sources if p.suffix == '.kt' and all(a in p.read_text() for a, _ in edits)]
                require(len(candidates) == 1, 'unique production mutation owner ' + mode)
                target = candidates[0]
                original = target.read_bytes(); text = original.decode()
                for anchor, replacement in edits:
                    require(text.count(anchor) == 1, 'readiness mutant unique anchor ' + mode)
                    text = text.replace(anchor, replacement, 1)
                mutant_primary = None
                try:
                    target.write_text(text)
                    compile_run(mode + '-red', diagnostic)
                except BaseException as failure:
                    mutant_primary = failure
                    raise
                finally:
                    try:
                        if quiescent():
                            target.write_bytes(original)
                    except BaseException as restore_failure:
                        if mutant_primary is None:
                            raise
                        mutant_primary.add_note('restoration refused; retained ' + str(target) + ': ' + repr(restore_failure))
                require(target.read_bytes() == original, 'readiness restoration refused or failed ' + mode)
                compile_run(mode + '-restored')
                print('PASS readiness production mutant compile0/exact assertion1/restored0 ' + mode, flush=True)
        require(quiescent(), 'readiness owned exit unconfirmed; retain exact inputs')
        (directory / 'result.json').write_text(json.dumps({'pass': True, 'ime_model_ready_only': True,
            'expected_old_source_red': expect_red, 'source': identity(target),
            'source_override': identity(service_source) if service_source is not None else None,
            'driver': identity(Path(__file__)), 'caller': identity(ROOT / 'tests/fixtures/kotlin-next/NextAppContractTest.java'),
            'tools': {name: identity(Path(shutil.which(name)).resolve()) for name in ('java', 'javac', 'kotlinc')},
            'stdlib': identity(stdlib), 'compiles': 1 if expect_red else 1 + 2 * (3 if mutation_names is None else len(mutation_names)),
            'runs': 1 if expect_red else 1 + 2 * (3 if mutation_names is None else len(mutation_names)),
            'mutation_names': mutation_names, 'transaction_mutants': transaction_mutants,
            'compile_timeout': 270, 'run_timeout': 45, 'not_android': True}, indent=2) + '\n')
        print('PASS independent IME readiness ' + ('old-source exact RED' if expect_red else 'green/mutants/restores') + ' evidence ' + str(directory), flush=True)
    except BaseException as failure:
        primary = failure
        raise
    finally:
        try:
            owned.cleanup_workspace(directory, probe=quiescent, remove=False)
        except BaseException as cleanup_failure:
            if primary is None:
                raise
            primary.add_note('cleanup refused; retained ' + str(directory) + ': ' + repr(cleanup_failure))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--green-only', action='store_true')
    modes.add_argument('--compat-only', action='store_true')
    modes.add_argument('--ime-return-only', action='store_true')
    modes.add_argument('--ime-model-ready-only', action='store_true')
    modes.add_argument('--ime-first-use-only', action='store_true')
    parser.add_argument('--evidence-dir', type=Path)
    parser.add_argument('--ime-service-source', type=Path)
    parser.add_argument('--expect-ime-model-ready-red', action='store_true')
    args = parser.parse_args()
    if not (args.ime_model_ready_only or args.ime_first_use_only) and (args.evidence_dir is not None or args.ime_service_source is not None or args.expect_ime_model_ready_red):
        parser.error('readiness evidence/source/red options require --ime-model-ready-only')
    if args.expect_ime_model_ready_red and args.ime_service_source is None:
        parser.error('--expect-ime-model-ready-red requires explicit --ime-service-source')
    if args.ime_first_use_only and (args.ime_service_source is not None or args.expect_ime_model_ready_red):
        parser.error('first-use transaction mode does not accept Service overrides')
    if args.ime_model_ready_only or args.ime_first_use_only:
        if args.evidence_dir is None:
            parser.error('--ime-model-ready-only requires exclusive --evidence-dir')
        ime_model_ready_suite(args.evidence_dir.resolve(),
                              args.ime_service_source.resolve() if args.ime_service_source is not None else None,
                              args.expect_ime_model_ready_red, transaction_mutants=args.ime_first_use_only)
        return
    parent = ROOT / ('.work/ime-build/contracts' if args.ime_return_only else '.work/ap5next-r1-fix/contracts')
    parent.mkdir(parents=True, exist_ok=True)
    directory = Path(tempfile.mkdtemp(prefix='run-', dir=parent)) / 'evidence'
    if args.ime_return_only:
        ime_return_suite(directory)
    elif args.compat_only:
        compat_suite(directory)
    else:
        suite(directory, args.green_only)


if __name__ == '__main__':
    signal.signal(signal.SIGTERM, owned.interrupted_by_signal)
    main()
