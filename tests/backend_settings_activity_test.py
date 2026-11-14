#!/usr/bin/env python3
"""Actual MainActivity settings listener on host fakes; not Android durability/device."""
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
 owner.poison();call(a,"refresh");need(((TextView)field(a,"globalTask")).getText().toString().equals(TaskCoordinator.RESTART_REQUIRED),"App global poison label priority");
 need(!((Button)field(a,"cpuBackend")).isEnabled()&&!((Button)field(a,"openclBackend")).isEnabled(),"poison settings controls disabled");
 a.onPause();a.onDestroy();System.out.println("PASS real MainActivity settings admission/global poison host projection");
}}
'''


def require(value, message):
    if not value:
        raise AssertionError(message)


def suite(out):
    out.mkdir(parents=True, exist_ok=False)
    sources = nav.prepare(out)
    nav.owned.write_json(out / 'tools.json', nav.owned.tool_identity(out))
    old, = [p for p in sources if p.name == 'NavigationContractTest.java']
    sources.remove(old)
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
    activity, = [p for p in sources if p.name == 'MainActivity.java']
    original = activity.read_bytes()
    before = b'if(!foreground || page!=Page.INFERENCE_SETTINGS)return;'
    require(original.count(before) == 1, 'exact listener mutant anchor')
    # A busy click must still reach the authoritative rejecting transaction, not
    # fabricate local acceptance/skip the listener with stale presentation state.
    activity.write_bytes(original.replace(before, b'if(!foreground || page!=Page.INFERENCE_SETTINGS || graph.coordinator().isBusy())return;'))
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
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    suite(parser.parse_args().evidence_dir.resolve())
