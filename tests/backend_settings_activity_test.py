#!/usr/bin/env python3
"""Actual MainActivity settings, plus real AppGraph for switches; not Android durability/device."""
import argparse
import importlib.util
import hashlib
import json
import os
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('_settings_navigation', ROOT / 'tests/app_navigation_contract_test.py')
nav = importlib.util.module_from_spec(spec)
spec.loader.exec_module(nav)
next_app = nav.load('_settings_next_app', ROOT / 'tests/kotlin_next_migration_test.py')
HARNESS = r'''package org.llmasr.minimal;
import java.lang.reflect.*;import java.util.*;import java.util.concurrent.Executor;import android.widget.*;
import org.llmasr.minimal.task.*;import org.llmasr.minimal.model.*;import org.llmasr.minimal.modelmanagement.*;
public class SettingsContractTest {
static void need(boolean b,String s){if(!b)throw new AssertionError(s);}
static Object field(Object a,String n)throws Exception{Field f=a.getClass().getDeclaredField(n);f.setAccessible(true);return f.get(a);}
static void call(Object a,String n)throws Exception{Method m=a.getClass().getDeclaredMethod(n);m.setAccessible(true);m.invoke(a);}
public static void main(String[]args)throws Exception{
 List<Runnable> jobs=new ArrayList<>();TaskCoordinator owner=new TaskCoordinator(jobs::add);
 List<ModelEntry> entries=new ArrayList<>();for(int i=0;i<7;i++)entries.add(new ModelEntry("f"+i,0,ModelPackagePolicy.sha(new byte[0])));
 ModelReadiness ready=new ModelReadiness();ModelRepository repo=ModelRepository.forWorker(new ModelManifest(entries),java.nio.file.Paths.get("never-settings-model").toFile(),()->Long.MAX_VALUE);ModelManagementController controller=new ModelManagementController(owner,repo,ready,new ModelOperationControl(),new ModelManagementState(),null);
 AppGraph graph=new AppGraph(controller,repo,ready,owner);AppGraph.current=graph;
 MainActivity a=new MainActivity();a.onCreate(null);a.onResume();
 Method select=MainActivity.class.getDeclaredMethod("selectBackend",InferenceBackend.class);select.setAccessible(true);
 Field page=MainActivity.class.getDeclaredField("page");page.setAccessible(true);
 Object settings=null;for(Object p:page.getType().getEnumConstants())if(p.toString().equals("INFERENCE_SETTINGS"))settings=p;
 need(settings!=null,"settings logical page exists");page.set(a,settings);call(a,"displayPage");call(a,"refresh");
 owner.submit(()->{});select.invoke(a,InferenceBackend.OPENCL);
 need(graph.asr.backendAttempts==1 && graph.asr.backendAccepted==0,"settings listener must reflect admitted durable state");
 jobs.remove(0).run();select.invoke(a,InferenceBackend.OPENCL);
 need(graph.asr.backendAccepted==1,"idle settings listener admits worker transaction");jobs.remove(0).run();
 owner.poison();call(a,"refresh");
 LinearLayout root=(LinearLayout)((ScrollView)a.content).child;
 need(root.children.stream().anyMatch(v->v instanceof TextView&&TaskCoordinator.RESTART_REQUIRED.contentEquals(((TextView)v).getText())),"App global poison label priority");
 for(String label:new String[]{"CPU（默认，驻留复用）","GPU · OpenCL（实验性，每次重新加载）"})
   need(root.children.stream().anyMatch(v->v instanceof Button&&label.contentEquals(((Button)v).getText())&&!((Button)v).isEnabled()),"poison settings controls disabled");
 a.onPause();a.onDestroy();System.out.println("PASS real MainActivity settings admission/global poison host projection");
}}
'''


SWITCH_HARNESS = r'''package org.llmasr.minimal;

import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.view.View;
import android.widget.*;
import org.llmasr.minimal.AppGraph.RecordingChoice;
import org.llmasr.minimal.AppGraph.RecordingChoiceState;
import org.llmasr.minimal.task.TaskCoordinator;

public final class RecordingSwitchContractTest {
    static void need(boolean b, String diagnostic) { if (!b) throw new AssertionError(diagnostic); }
    static List<View> visible(View root) {
        List<View> result = new ArrayList<>();
        if (root.getVisibility() != View.VISIBLE) return result;
        result.add(root);
        if (root instanceof ScrollView && ((ScrollView)root).child != null) result.addAll(visible(((ScrollView)root).child));
        if (root instanceof LinearLayout) for (View child : ((LinearLayout)root).children) result.addAll(visible(child));
        return result;
    }
    static View find(MainActivity activity, String label) {
        for (View v : visible(activity.content)) if (v instanceof TextView && label.contentEquals(((TextView)v).getText())) return v;
        return null;
    }
    static void click(MainActivity activity, String label) {
        View v = find(activity, label);
        need(v instanceof Button && ((Button)v).performClick(), "expected enabled control: " + label);
    }
    static boolean shows(MainActivity activity, String text) {
        return visible(activity.content).stream().filter(v -> v instanceof TextView)
            .anyMatch(v -> ((TextView)v).getText().toString().contains(text));
    }
    static final String[] FILES = {"recording-observation", "app-live-recording", "ime-live-recording"};
    static final RecordingChoice[] CHOICES = RecordingChoice.values();
    static SharedPreferences prefs(Context app, int index) { return app.getSharedPreferences(FILES[index], Context.MODE_PRIVATE); }
    static void idle(AppGraph graph) throws Exception { graph.coordinator().awaitFree(); Handler.drain(); }
    static void projectedAfterIdle(AppGraph graph, MainActivity activity) throws Exception {
        idle(graph);
        // Render on the test UI thread after the worker is known quiescent. A fake
        // Handler drain is not an Android frame and may race a queued invalidation.
        call(activity,"refresh");
    }
    static void call(Object owner,String method) throws Exception {
        java.lang.reflect.Method m=owner.getClass().getDeclaredMethod(method);m.setAccessible(true);m.invoke(owner);
    }
    static MainActivity launch(Context context, Bundle restored) throws Exception {
        MainActivity a = new MainActivity();
        a.appContext = context;
        a.onCreate(restored);
        idle(AppGraph.get());
        a.onResume();
        return a;
    }
    static void close(MainActivity a) { a.onPause(); a.onDestroy(); Handler.drain(); }
    static void page(MainActivity a, RecordingChoice choice) { click(a, choice==RecordingChoice.IME_LIVE ? "输入法" : "推理设置"); }
    static Field field(Class<?> owner, String name) throws Exception {
        Field f=owner.getDeclaredField(name); f.setAccessible(true); return f;
    }
    static void runChoice(MainActivity a, AppGraph graph, Context context, int index) throws Exception {
        RecordingChoice choice = CHOICES[index];
        page(a, choice);
        String label=choice.getLabel(), retryOff="重试"+choice.action(false), retryOn="重试"+choice.action(true);
        Switch control = (Switch)find(a,label);
        SharedPreferences store = prefs(context,index);
        need(control!=null && ((Switch)find(a,label)).isEnabled(),
            "Activity projects label and enabled state (host sink, not actual Compose semantics)");
        need(!((Switch)find(a,label)).isChecked() && find(a,retryOff)==null && find(a,retryOn)==null && store.writes==0,
            "initial render must not write or offer retry");
        need(find(a,choice.action(true))==null && find(a,choice.action(false))==null, "no paired boolean buttons");
        CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1);
        store.beforeCommit=()->{
            entered.countDown();
            try { if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("release synthetic storage"); }
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
        };
        try {
            click(a,label);
            need(entered.await(5,TimeUnit.SECONDS),"real worker entered commit port");
            Handler.drain();
            RecordingChoiceState pending=graph.recordingChoice(choice);
            need(Boolean.TRUE.equals(pending.getPending()) && !pending.getEffective() && !((Switch)find(a,label)).isChecked()
                && !((Switch)find(a,label)).isEnabled() && find(a,retryOn)==null && shows(a,"正在保存"), "pending intent is not checked or actionable");
            need(!((Switch)find(a,label)).performClick(),"pending refuses a second toggle");
        } finally { release.countDown(); projectedAfterIdle(graph,a); store.beforeCommit=()->{}; }
        need(((Switch)find(a,label)).isChecked() && store.writes==1 && "on".equals(store.durable.get("silero")) && shows(a,"下次录音生效"),
            "worker confirmation exclusively checks switch and writes once");
        a.onPause();
        need(!((Switch)find(a,label)).isEnabled(),"paused choice reports unavailable");
        int pausedWrites=store.writes; control.performClick();
        need(store.writes==pausedWrites,"stale paused renderer callback cannot write");
        a.onResume();
        need(((Switch)find(a,label)).isChecked() && store.writes==1, "resume refresh cannot write or flip");
        store.failCommit=true;
        click(a,label); projectedAfterIdle(graph,a);
        RecordingChoiceState failedOff=graph.recordingChoice(choice);
        need(!((Switch)find(a,label)).isChecked() && Boolean.TRUE.equals(failedOff.getConfirmed()) && !failedOff.getEffective()
            && Boolean.FALSE.equals(failedOff.getRetry()) && failedOff.getPersistenceUncertain()
            && "on".equals(store.durable.get("silero")) && "off".equals(store.values.get("silero"))
            && find(a,failedOff.getMessage())!=null && failedOff.getMessage().contains("保存未确认")
            && failedOff.getMessage().contains("重启后以磁盘为准") && !failedOff.getMessage().contains("已保存"),
            "failed OFF is effective OFF, not stored OFF");
        if(choice==RecordingChoice.OBSERVATION) need(graph.recordingObserver()==null,"failed OFF removes observer from next admission");
        if(choice==RecordingChoice.IME_LIVE) need(!graph.imeLiveRecordingEnabled(),"failed OFF removes IME live from next admission");
        need(find(a,retryOn)==null,"failed OFF cannot offer a retry that enables");
        store.failCommit=false;
        click(a,retryOff); projectedAfterIdle(graph,a);
        need(store.writes==3 && "off".equals(store.durable.get("silero")) && !((Switch)find(a,label)).isChecked() && find(a,retryOff)==null,
            "retry failed OFF must commit OFF, never enable");
        need(!graph.retryRecordingChoice(choice,failedOff) && !graph.coordinator().isBusy(), "stale retry cannot claim worker");
        store.failCommit=true;
        click(a,label); projectedAfterIdle(graph,a);
        RecordingChoiceState failedOn=graph.recordingChoice(choice);
        need(!((Switch)find(a,label)).isChecked() && Boolean.FALSE.equals(failedOn.getConfirmed()) && Boolean.TRUE.equals(failedOn.getRetry())
            && find(a,retryOn)!=null && find(a,retryOff)==null && find(a,failedOn.getMessage())!=null
            && !failedOn.getMessage().contains("已保存"), "failed ON retries only exact ON");
        store.failCommit=false;
        click(a,retryOn); projectedAfterIdle(graph,a);
        need(((Switch)find(a,label)).isChecked() && store.writes==5 && "on".equals(store.durable.get("silero")), "retry failed ON commits ON once");
        store.failCommit=true;
        click(a,label); projectedAfterIdle(graph,a);
        need(!((Switch)find(a,label)).isChecked() && find(a,retryOff)!=null, "second OFF failure is visible");
        store.failCommit=false;
        click(a,label); projectedAfterIdle(graph,a);
        need(((Switch)find(a,label)).isChecked() && store.writes==7 && "on".equals(store.durable.get("silero")) && find(a,retryOff)==null,
            "explicit switch ON supersedes failed OFF; retry is a separate action");
        click(a,"返回首页");
        control.performClick();
        need(find(a,label)==null && store.writes==7, "stale off-page switch callback cannot write");
    }
    static void rejected(MainActivity a, AppGraph graph, Context context) throws Exception {
        String label="离线语音观察";
        page(a,RecordingChoice.OBSERVATION);
        Switch control=(Switch)find(a,"离线语音观察");
        SharedPreferences store=prefs(context,0);
        TaskCoordinator owner=graph.coordinator();
        Field executor=field(TaskCoordinator.class,"executor");
        Executor old=(Executor)executor.get(owner);
        executor.set(owner,(Executor) r->{throw new RejectedExecutionException("synthetic refusal");});
        try { click(a,"离线语音观察"); }
        finally { executor.set(owner,old); projectedAfterIdle(graph,a); }
        RecordingChoiceState state=graph.recordingChoice(RecordingChoice.OBSERVATION);
        need(((Switch)find(a,label)).isChecked() && state.getEffective() && !state.getPersistenceUncertain() && state.getPending()==null
            && Boolean.FALSE.equals(state.getRetry()) && store.writes==7 && shows(a,"本次未写入"),
            "rejected submit preserves known state and exact retry without writing");
        click(a,"重试关闭离线语音观察"); projectedAfterIdle(graph,a);
        need(!((Switch)find(a,label)).isChecked() && store.writes==8 && "off".equals(store.durable.get("silero")),"retry rejected OFF submits exact OFF");
        // Force a busy transition without pumping the posted render; stale click must roll back without a write.
        CountDownLatch release=new CountDownLatch(1);
        try {
            need(owner.submit(()->{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("release synthetic busy");}),"fixture owns worker");
            need(((Switch)find(a,label)).performClick() && !((Switch)find(a,label)).isChecked() && !((Switch)find(a,label)).isEnabled() && store.writes==8,
                "busy race restores controlled state without saving");
            need(!((Switch)find(a,"实时分段（主 App）")).isEnabled(),"one busy owner disables the other choice");
        } finally { release.countDown(); projectedAfterIdle(graph,a); }
    }
    static void restore(MainActivity first, AppGraph graph, Context context, Path dir) throws Exception {
        // Fail a real OFF write with ON still durable, then recreate the Activity and simulate a process reload.
        click(first,"实时分段（主 App）");
        projectedAfterIdle(graph,first);
        click(first,"实时分段（主 App）");
        projectedAfterIdle(graph,first);
        SharedPreferences store=prefs(context,1);
        store.failCommit=true;
        click(first,"实时分段（主 App）"); projectedAfterIdle(graph,first);
        int writes=store.writes;
        Bundle saved=new Bundle(); first.onSaveInstanceState(saved); close(first);
        MainActivity recreated=launch(context,saved);
        try {
            need(!((Switch)find(recreated,"实时分段（主 App）")).isChecked() && find(recreated,"重试关闭实时分段（主 App）")!=null
                && store.writes==writes,"Activity restore keeps process failure, cannot revive dirty cache or commit");
        } finally { close(recreated); }
        field(AppGraph.class,"INSTANCE").set(null,null);
        Context restarted=new Context(dir.toFile()) { @Override public java.io.File getNoBackupFilesDir(){return context.getNoBackupFilesDir();} };
        for(int i=0;i<CHOICES.length;i++) prefs(restarted,i).values.putAll(prefs(context,i).durable);
        MainActivity fresh=launch(restarted,saved);
        try {
            need(AppGraph.get().transcriptSettings().getOptions().recognitionContext().equals("这是职务培训会议。 职务 工程")
                && AppGraph.get().transcriptSettings().getOptions().getBackgroundEnabled(),"on-device restart reads the actual no-backup file");
            need(((Switch)find(fresh,"实时分段（主 App）")).isChecked() && find(fresh,"重试关闭实时分段（主 App）")==null
                && prefs(restarted,1).writes==0 && AppGraph.get().imeLiveRecordingEnabled(), "new Graph uses durable values only; no rewrite on restore");
            SharedPreferences rejectedOn=prefs(restarted,0);
            rejectedOn.failCommit=true;
            click(fresh,"离线语音观察"); projectedAfterIdle(AppGraph.get(),fresh);
            need(rejectedOn.writes==1 && !((Switch)find(fresh,"离线语音观察")).isChecked()
                && find(fresh,"重试开启离线语音观察")!=null,"failed ON before process reload remains unchecked and retryable");
        } finally { close(fresh); }
        field(AppGraph.class,"INSTANCE").set(null,null);
        Path noBackupFile=context.getNoBackupFilesDir().toPath().resolve("transcript-options-v1");
        Files.write(noBackupFile,String.join(String.valueOf((char)0),"v1","1","旧热词","1","{{原文}} 秘密模板").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Context upgraded=new Context(dir.toFile()) { @Override public java.io.File getNoBackupFilesDir(){return context.getNoBackupFilesDir();} };
        MainActivity migrated=launch(upgraded,saved);
        try {
            org.llmasr.minimal.asr.TranscriptOptions opts=AppGraph.get().transcriptSettings().getOptions();
            need(opts.recognitionContext().equals("旧热词")&&!opts.getBackgroundEnabled()&&opts.getBackground().isEmpty(),"v1 preserves hotwords but never treats an enabled template as recognition context");
        } finally { close(migrated); }
        field(AppGraph.class,"INSTANCE").set(null,null);
        Context finalContext=new Context(dir.toFile());
        finalContext.getSharedPreferences("transcript-options",Context.MODE_PRIVATE).values.putAll(context.getSharedPreferences("transcript-options",0).durable);
        for(int i=0;i<CHOICES.length;i++) prefs(finalContext,i).values.putAll(prefs(restarted,i).durable);
        MainActivity afterOn=launch(finalContext,saved);
        try {
            need(!AppGraph.get().transcriptSettings().getOptions().getHotwordsEnabled()
                && !AppGraph.get().transcriptSettings().getOptions().getBackgroundEnabled(),"fixture transfer cannot restore absent no-backup settings");
            need(!((Switch)find(afterOn,"离线语音观察")).isChecked() && find(afterOn,"重试开启离线语音观察")==null
                && prefs(finalContext,0).writes==0,"failed ON cache never becomes the next process setting");
        } finally { close(afterOn); }
    }
    static void transcriptChoices(MainActivity a, AppGraph graph, Context app) throws Exception {
        click(a,"推理设置");
        SharedPreferences legacy=app.getSharedPreferences("transcript-options", Context.MODE_PRIVATE);
        Path saved=app.getNoBackupFilesDir().toPath().resolve("transcript-options-v1");
        AppGraph.TranscriptSettingsState initial=graph.transcriptSettings();
        need(!((Switch)find(a,"自定义热词")).isChecked()&&!((Switch)find(a,"识别背景")).isChecked(),"new controls default off");
        click(a,"自定义热词"); projectedAfterIdle(graph,a);
        need(Files.notExists(saved)&&!graph.transcriptSettings().getOptions().getHotwordsEnabled(),"cannot enable empty hotwords or load transferable legacy preferences");
        click(a,"编辑热词");
        ((android.widget.EditText)android.app.AlertDialog.shownView).setText("职务\n工程");
        android.app.AlertDialog.shownDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); projectedAfterIdle(graph,a);
        need(!graph.saveTranscriptSettings(initial,org.llmasr.minimal.asr.TranscriptOptions.OFF),"stale settings cannot replace edited words");
        click(a,"自定义热词"); projectedAfterIdle(graph,a);
        need(((Switch)find(a,"自定义热词")).isChecked()&&!((Switch)find(a,"识别背景")).isChecked(),"hotwords do not opt in background");
        click(a,"编辑识别背景");
        android.widget.EditText field=(android.widget.EditText)android.app.AlertDialog.shownView;
        android.app.AlertDialog dialog=android.app.AlertDialog.shownDialog;
        byte[] before=Files.readAllBytes(saved);
        field.setText("两行\n背景"); dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();
        need(dialog.isShowing()&&Arrays.equals(before,Files.readAllBytes(saved)),"invalid background is not written and remains editable");
        field.setText("这是职务培训会议。"); dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); projectedAfterIdle(graph,a);
        click(a,"识别背景"); projectedAfterIdle(graph,a);
        need(legacy.writes==1&&Files.isRegularFile(saved)&&graph.transcriptSettings().getOptions().getBackgroundEnabled(),"only the no-backup file contains current options");
        Path prior=Files.move(saved,saved.resolveSibling("host-retained-options"));
        Files.createDirectory(saved); Path child=Files.createFile(saved.resolve("block-file-replacement"));
        try {
            click(a,"自定义热词"); projectedAfterIdle(graph,a);
            need(!graph.transcriptSettings().getOptions().getHotwordsEnabled()&&!graph.transcriptSettings().getOptions().getBackgroundEnabled()&&shows(a,"无法确认保存"),
                "failed atomic replace is not a successful toggle or reread");
            try(java.util.stream.Stream<Path> files=Files.list(saved.getParent())) {
                need(files.noneMatch(p->p.getFileName().toString().startsWith(".transcript-options-")),"failed save removes its private temporary file");
            }
        } finally { Files.delete(child);Files.delete(saved);Files.move(prior,saved); }
        click(a,"返回首页");
    }
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Paths.get(args[0]), "fake-app-");
        Path noBackup=Files.createDirectory(dir.resolve("no-backup"));
        Context context=new Context(dir.toFile()) { @Override public java.io.File getNoBackupFilesDir(){return noBackup.toFile();} };
        context.getSharedPreferences("transcript-options",Context.MODE_PRIVATE).edit().putString("hotwords-on","true").putString("hotwords","transfer fixture").commit();
        MainActivity activity=launch(context,null);
        AppGraph graph=AppGraph.get();
        try {
            click(activity, "推理设置");
            need(visible(activity.content).stream().filter(v -> v instanceof Switch).count() == 4,
                "inference settings must project four independent switch rows");
            need(find(activity,"CPU（默认，驻留复用）") instanceof Button
                && find(activity,"GPU · OpenCL（实验性，每次重新加载）") instanceof Button,"CPU and OpenCL remain explicit actions");
            click(activity, "返回首页");
            click(activity, "输入法");
            need(visible(activity.content).stream().filter(v -> v instanceof Switch).count() == 1,
                "IME settings must project one independent switch row");
            click(activity, "返回首页");
            for(int index=0;index<CHOICES.length;index++) {
                runChoice(activity,graph,context,index);
                for(int sibling=0;sibling<CHOICES.length;sibling++)
                    need(prefs(context,sibling).writes==(sibling<=index?7:0),"separate v27 preference files and one write per action");
            }
            transcriptChoices(activity,graph,context);
            rejected(activity,graph,context);
            restore(activity,graph,context,dir);
        } finally {
            if(!activity.isDestroyed())close(activity);
            idle(AppGraph.get());
        }
        System.out.println("PASS real Activity and AppGraph recording switches (host)");
    }
}
'''


BASELINE_HARNESS = r'''package org.llmasr.minimal;
import java.nio.file.*;
import android.view.View;
import android.widget.*;
public final class RecordingSwitchContractTest {
    static long count(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) return 0;
        if (view instanceof ScrollView) return count(((ScrollView)view).child);
        if (view instanceof LinearLayout) return ((LinearLayout)view).children.stream().mapToLong(RecordingSwitchContractTest::count).sum();
        return view instanceof Switch ? 1 : 0;
    }
    public static void main(String[] args) throws Exception {
        MainActivity activity = new MainActivity();
        activity.appContext = new android.content.Context(Files.createTempDirectory(Paths.get(args[0]), "fake-app-").toFile());
        activity.onCreate(null);
        AppGraph.get().coordinator().awaitFree(); activity.onResume();
        try {
            java.lang.reflect.Field field=MainActivity.class.getDeclaredField("home"); field.setAccessible(true);
            for (View view : ((LinearLayout)field.get(activity)).children)
                if (view instanceof Button && "推理设置".contentEquals(((Button)view).getText())) ((Button)view).performClick();
            if (count(activity.content)!=2) throw new AssertionError("inference settings must expose two native single switches");
        } finally { activity.onPause(); activity.onDestroy(); AppGraph.get().coordinator().awaitFree(); }
    }
}
'''


def switch_sources(out, baseline):
    # Platform ports come from the existing navigation/Graph harnesses. Neither
    # the Activity, the Graph, the coordinator nor recording settings are faked.
    generated = {name: source for name, source in nav.stubs().items() if name.startswith('android/')}
    context = generated['android/content/Context.java']
    graph_context = next_app.STUBS['android/content/Context.java']
    graph_ports = graph_context.split('public static final String INPUT_METHOD_SERVICE=', 1)[0].split('public class Context {', 1)[1]
    graph_ports = graph_ports.replace(' public Context getApplicationContext(){return this;}', '').replace(
        'public ContentResolver getContentResolver(){ContentResolver.order+="receiver;";return new ContentResolver();}', '').replace(
        'public android.content.res.Resources getResources(){return new android.content.res.Resources();}', '')
    generated['android/content/Context.java'] = context.replace('public class Context {', 'public class Context {' + graph_ports)
    generated['android/app/Activity.java'] = generated['android/app/Activity.java'].replace(
        'public android.content.Intent intent;',
        'public android.content.Context appContext; public android.content.Context getApplicationContext(){return appContext;} '
        'public android.content.Intent intent;')
    for name in ('org/json/JSONException.java', 'org/json/JSONObject.java', 'org/json/JSONArray.java',
                 'org/llmasr/minimal/transcription/AppReportWriter.java', 'org/llmasr/minimal/audio/ForegroundRecorder.java'):
        generated[name] = next_app.STUBS[name]
    for name in ('LogsActivity', 'ModelManagementActivity'):
        generated[f'org/llmasr/minimal/{name}.java'] = f'package org.llmasr.minimal; public class {name} {{}}'
    for name in ('org/llmasr/minimal/platform/ActivityWindow.java', 'androidx/activity/ComponentActivity.java', 'org/llmasr/minimal/AppScreen.java',
                 'org/llmasr/minimal/tts/MeloApp.kt'):
        generated[name] = nav.stubs()[name]
    # This slice compiles the real Graph, unlike navigation's Java Graph port.
    # Reuse the existing per-context Kotlin runtime assembly; never load TTS here.
    generated['org/llmasr/minimal/tts/MeloRuntime.kt'] = (ROOT / 'tests/fixtures/melotts/MeloRuntimeHost.kt').read_text()
    generated.pop('android/widget/EditText.java', None)
    for name in ('android/widget/SpeechEditPlatform.kt', 'android/text/SpeechTextPlatform.kt'):
        generated[name] = nav.stubs()[name]
    generated['org/llmasr/minimal/tts/AndroidSpeechClient.kt'] = nav.stubs()['org/llmasr/minimal/tts/AndroidSpeechClient.kt']
    generated['org/llmasr/minimal/RecordingSwitchContractTest.java'] = BASELINE_HARNESS if baseline else SWITCH_HARNESS
    names = (ROOT / 'scripts/test-minimal-apk.sh').read_text().split('host_classes=(', 1)[1].split(')', 1)[0].split()
    names += ['MainActivity', 'AppGraph', 'transcription.AsrOperation', 'platform.OperationContext',
              'ime.ImeBackend', 'model.AndroidModelVerificationIo', 'model.SafModelZipSource', 'audio.SpeechSegmenter',
              'transcription.LiveRecording', 'transcription.LiveRecordingEvents', 'transcription.LiveRecordingSession',
              'transcription.LiveParagraph', 'tts.MeloReadAloud', 'tts.MeloModelStore', 'tts.SystemReadAloud', 'ReadAloudUi', 'MeloUi', 'ActivityRefresh']
    for name in dict.fromkeys(names):
        path = next_app.source(name.replace('.', '/'))
        generated['org/llmasr/minimal/' + str(path.relative_to(nav.BASE))] = path.read_text()
    sources = []
    for name, source in generated.items():
        target = out / 'src' / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(source)
        sources.append(target)
    return sources


def switches(out, baseline=False, negative=False):
    out.mkdir(parents=True, exist_ok=False)
    sources = switch_sources(out, baseline)
    tools = nav.owned.tool_identity(out)
    nav.owned.write_json(out / 'tools.json', tools)
    if negative:
        graph, = [p for p in sources if p.name == 'AppGraph.kt']
        original = graph.read_bytes()
        anchor = b'submitRecordingChoice(choice, it, expected)'
        require(original.count(anchor) == 1, 'exact retry mutant anchor')
        # The ignored copied source is intentionally retained, including on failure.
        graph.write_bytes(original.replace(anchor, b'submitRecordingChoice(choice, !it, expected)'))
    nav.owned.write_json(out / 'inputs.json', [next_app.identity(p) for p in sources + [Path(__file__), ROOT / 'tests/fixtures/melotts/MeloAppHost.kt', ROOT / 'tests/fixtures/melotts/MeloNavigationHost.kt', ROOT / 'tests/fixtures/melotts/MeloRuntimeHost.kt']])
    classes = out / 'classes'
    compiler = ['bash', str(ROOT / 'scripts/compile-jvm-sources.sh')]
    if not baseline and not negative:
        host = nav.load('_switches_host_kotlin', ROOT / 'tests/host_kotlin.py')
        compiler = host.c1_compiler(out, tools)
    result = nav.lifecycle.run([*compiler, str(classes), '', *map(str, sources)], out, 'switches-compile', 270)
    require(result.returncode == 0, 'compile failure NOT behavioral red: ' + result.stderr.decode())
    result = nav.lifecycle.run(['java', '-Xmx256m', '-cp', str(classes) + ':' + os.environ['KOTLIN_HOME'] +
                                '/lib/kotlin-stdlib.jar', 'org.llmasr.minimal.RecordingSwitchContractTest', str(out)],
                               out, 'switches-runtime', 45)
    if baseline:
        require(result.returncode == 1 and b'java.lang.AssertionError: inference settings must expose two native single switches\n' in result.stderr,
                'not exact baseline behavior red: ' + result.stderr.decode())
        print('PASS exact pre-implementation switches behavior red')
    elif negative:
        require(result.returncode == 1 and b'java.lang.AssertionError: retry failed OFF must commit OFF, never enable\n' in result.stderr,
                'not exact retry-direction behavior red: ' + result.stderr.decode())
        print('PASS exact copied retry-direction mutation red')
    else:
        require(result.returncode == 0 and b'PASS real Activity and AppGraph recording switches (host)' in result.stdout,
                'switch contract failed: ' + result.stderr.decode())
        print(result.stdout.decode().strip())


def require(value, message):
    if not value:
        raise AssertionError(message)


def suite(out):
    out.mkdir(parents=True, exist_ok=False)
    sources = nav.prepare(out)
    nav.owned.write_json(out / 'tools.json', nav.owned.tool_identity(out))
    old, = [p for p in sources if p.name == 'NavigationContractTest.java']
    sources.remove(old)
    # Navigation-only Kotlin caller targets the old navigation harness; this
    # settings suite deliberately replaces that harness, not the Melo adapter.
    sources = [p for p in sources if p.name not in ('MeloNavigationHost.kt', 'MeloNavigationEntry.kt', 'MeloPickerHost.kt', 'ReadAloudNavigationHost.kt', 'ReadAloudReviewHost.kt')]
    caller = old.with_name('SettingsContractTest.java')
    caller.write_text(HARNESS)
    sources.append(caller)
    graph, = [p for p in sources if p.name == 'AppGraph.java']
    text = graph.read_text()
    before = 'public boolean startBackendChange(InferenceBackend backend){return owner.submit(()->{});}'
    after = 'public int backendAttempts,backendAccepted;public boolean startBackendChange(InferenceBackend backend){backendAttempts++;boolean ok=owner.submit(()->{});if(ok)backendAccepted++;return ok;}'
    require(text.count(before) == 1, 'exact fake graph admission port')
    graph.write_text(text.replace(before, after))
    nav.owned.write_json(out / 'inputs.json', [{'path': str(p), 'sha256': hashlib.sha256(p.read_bytes()).hexdigest()} for p in sources + [Path(__file__)]])
    attempts = []

    def run(argv, label, budget):
        record = out / (label + '.json')
        attempts.append(record)
        return nav.lifecycle.run(argv, out, label, budget)

    def route(label, red=False):
        classes = out / ('classes-' + label)
        result = run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, sources)], label + '-compile', 270)
        require(result.returncode == 0, 'compile failure NOT behavioral red: ' + result.stderr.decode())
        result = run(['java', '-Xmx256m', '-cp', str(classes) + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar', 'org.llmasr.minimal.SettingsContractTest'], label + '-runtime', 45)
        if red:
            require(result.returncode == 1 and b'java.lang.AssertionError: settings listener must reflect admitted durable state\n' in result.stderr, 'not exact settings runtime red: ' + result.stderr.decode())
        else:
            require(result.returncode == 0 and b'PASS real MainActivity settings' in result.stdout, 'actual listener failed: ' + result.stderr.decode())
    route('green')
    activity, = [p for p in sources if p.name == 'MainActivity.kt']
    original = activity.read_bytes()
    before = b'if (!foreground || page != Page.INFERENCE_SETTINGS) return'
    require(original.count(before) == 1, 'exact listener mutant anchor')
    # A busy click must still reach the authoritative rejecting transaction, not
    # fabricate local acceptance/skip the listener with stale presentation state.
    activity.write_bytes(original.replace(before, b'if (!foreground || page != Page.INFERENCE_SETTINGS || graph.coordinator()!!.isBusy()) return'))
    try:
        route('mutant', True)
    finally:
        nav.lifecycle.guard(out)
        for p in attempts:
            state = json.loads(p.read_text())
            require(state.get('owned_exited') is True and state.get('root_reaped') is True, 'refuse settings mutant restoration')
        activity.write_bytes(original)
    route('restored')
    print('PASS actual MainActivity settings compile0/green0/exact mutant1/restored0; host only')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--switches-only', action='store_true')
    modes.add_argument('--switches-baseline-red', action='store_true')
    modes.add_argument('--switches-retry-red', action='store_true')
    args = parser.parse_args()
    out = args.evidence_dir.resolve()
    if args.switches_only or args.switches_baseline_red or args.switches_retry_red:
        switches(out, args.switches_baseline_red, args.switches_retry_red)
    else:
        suite(out)
        switches(out / 'recording-switches')
