#!/usr/bin/env python3
"""Real JVM settings/residency/coordinator contracts; host ports, not Android durability."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
ROOT = Path(__file__).resolve().parents[1]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


life = load('_backend_life', 'tests/mixed_compiler_lifecycle.py')
canonical = load('_backend_canonical', 'tests/runtime_log_enum_mutant_test.py')
CALLER = r'''
import org.llmasr.minimal.model.*
import org.llmasr.minimal.task.*
import java.io.IOException
import java.util.concurrent.Executor
object BackendContracts {
 @JvmStatic fun main(args: Array<String>) {
  fun need(ok:Boolean, why:String) { if(!ok) throw AssertionError(why) }
  class Store : InferenceBackend.Store {
   var saved:String?=null; var good=true; var writes=0
   override fun read():String?=saved
   override fun commit(value:String):Boolean { writes++; saved=value; return good }
  }
  val store=Store(); val settings=InferenceBackend.Settings(store); settings.load()
  need(settings.snapshot().backend==InferenceBackend.CPU,"CPU default")
  var releases=0
  store.good=false
  try { settings.change(InferenceBackend.OPENCL){releases++} } catch(expected:IOException){}
  need(settings.snapshot().backend==InferenceBackend.CPU,"failed persistence must retain selection")
  need(store.saved=="opencl" && releases==1 && settings.snapshot().persistenceUncertain,"failed commit may mutate store and must block execution")
  var uncertainDenied=false
  try {settings.requireConfirmed()}catch(expected:IOException){uncertainDenied=true}
  need(uncertainDenied,"uncertain Settings must gate root execution admission")
  val afterFailedRestart=InferenceBackend.Settings(store);afterFailedRestart.load()
  need(afterFailedRestart.snapshot().backend==InferenceBackend.OPENCL,"restart may observe failed write; no rollback promise")
  store.good=true
  val old=settings.snapshot();val writesBeforeReleaseFailure=store.writes
  try {settings.change(InferenceBackend.OPENCL){throw IOException("release failure")}}catch(expected:IOException){}
  need(settings.snapshot()==old && store.writes==writesBeforeReleaseFailure,"release failure must not persist or publish")
  settings.change(InferenceBackend.OPENCL){releases++}
  need(store.saved=="opencl" && settings.snapshot().revision==1L,"durable change/revision")
  val restart=InferenceBackend.Settings(store); restart.load()
  need(restart.snapshot().backend==InferenceBackend.OPENCL,"restart reload")
  val before=store.writes; settings.change(InferenceBackend.OPENCL){throw AssertionError("same selection release")}
  need(store.writes==before,"same selection no persistence")
  class Queue:Executor { var work:Runnable?=null; override fun execute(r:Runnable){work=r} }
  val queue=Queue(); val coordinator=TaskCoordinator(queue)
  coordinator.submit {}
  val admitted=coordinator.submit { settings.change(InferenceBackend.CPU){releases++} }
  need(!admitted && store.saved=="opencl" && store.writes==before,"busy change must not persist")
  queue.work!!.run()
  var prepares=0; var released=0
  val residency=ModelResidency(object:ModelResidency.Native {
   override fun prepare(c:String,k:String):Double {prepares++;return 0.25}
   override fun prepare(c:String,k:String,b:InferenceBackend):Double {prepares++;return 0.25}
   override fun release(){released++}
  },{true})
  residency.prepare("g","c","k",InferenceBackend.CPU){}
  need(residency.snapshot().state==ModelResidency.State.LOADED,"CPU loaded")
  try { residency.prepare("g","c","k",InferenceBackend.OPENCL){} }
  catch(unexpected:IOException) { throw AssertionError("backend identity must invalidate prepared execution") }
  need(prepares==2 && released==1,"backend identity must invalidate prepared execution")
  need(residency.snapshot().state==ModelResidency.State.PREPARED,"one-shot recipe must not claim resident")
  val token=residency.enter("g"); residency.finish(token,true)
  need(residency.snapshot().state==ModelResidency.State.PREPARED,"one-shot success returns PREPARED")
  val report=InferenceBackend.Report.parse("v1 opencl opencl cpu oneshot 1".toByteArray(),InferenceBackend.OPENCL)
  need(report.disposed && report.actualPrimary==InferenceBackend.OPENCL,"finite actual report")
  for(bad in listOf("v1 opencl cpu cpu oneshot 1","v1 opencl opencl cpu resident 0","private/path")) {
   var rejected=false
   try {InferenceBackend.Report.parse(bad.toByteArray(),InferenceBackend.OPENCL)}catch(expected:IOException){rejected=true}
   need(rejected,"malformed or CPU actual must reject GPU success")
  }
  // Actual root catalog binding, not direct-residency-only identity evidence.
  val root=java.nio.file.Files.createTempDirectory("backend-root-").toFile()
  try {
   val files=java.io.File(root,"files").also{it.mkdir()};val cache=java.io.File(root,"cache").also{it.mkdir()}
   val entries=(0..6).map{ModelEntry("f$it",1,ModelPackagePolicy.sha(byteArrayOf(it.toByte())))}
   val journals=HashMap<String,HashMap<String,ByteArray>>()
   val io=object:ModelCatalog.Io {
    var bytes:ByteArray?=null;var recovery:ByteArray?=null
    override fun readCatalog()=bytes;override fun writeCatalog(b:ByteArray){bytes=b.clone()}
    override fun readRecovery()=recovery;override fun writeRecovery(b:ByteArray){recovery=b.clone()};override fun clearRecovery(){recovery=null};override fun restoreCatalog(b:ByteArray?){bytes=b?.clone()}
    override fun proof(key:String)=object:ModelVerification.Io {
     override fun exists(f:java.io.File)=f.exists()
     override fun identity(f:java.io.File,d:Boolean)=f.absolutePath+":"+f.length()+":"+f.lastModified()
     override fun read(n:String,l:Int)=journals[key]?.get(n)
     override fun write(n:String,b:ByteArray){journals.getOrPut(key){HashMap()}[n]=b.clone()}
    }
   }
   var rootLoads=0;var rootReleases=0;var lastCache="";var lastBackend=InferenceBackend.CPU
   val rootResident=ModelResidency(object:ModelResidency.Native {
    override fun prepare(c:String,k:String):Double=prepare(c,k,InferenceBackend.CPU)
    override fun prepare(c:String,k:String,b:InferenceBackend):Double {rootLoads++;lastCache=k;lastBackend=b;return 0.1}
    override fun release(){rootReleases++}
   },{true})
   val catalog=ModelCatalog(FixedModelPackage(ModelManifest(entries),"backend-fixture","mnn"),files,cache,{Long.MAX_VALUE},rootResident,io,ModelReadiness())
   catalog.load();val model=catalog.legacy();model.repository.modelDir().mkdirs()
   for(i in 0..6)java.io.File(model.repository.modelDir(),"f$i").writeBytes(byteArrayOf(i.toByte()))
   val access=ModelAccess.forCatalog(catalog,rootResident);val rs=Store();val prefs=InferenceBackend.Settings(rs);prefs.load();access.bindSettings(prefs)
   val control=object:ModelAccess.PreparationControl {
    override fun cancelled()=false
    override fun reserve(r:ModelReadiness,t:ModelReadiness.VerifyToken)=r.accepts(t)
    override fun succeed(r:ModelReadiness,t:ModelReadiness.VerifyToken)=r.commitVerified(t)
   }
   var binding=access.pin();access.prepareForCapture(control,"fallback","fallback"){}
   need(lastBackend==InferenceBackend.CPU && lastCache==model.cache.absolutePath,"root CPU cache identity")
   access.unpin(binding);access.changeBackend(InferenceBackend.OPENCL)
   binding=access.pin();access.prepare("fallback","fallback")
   need(lastBackend==InferenceBackend.OPENCL && lastCache==java.io.File(model.cache,"opencl-v1").absolutePath,"root OpenCL backend/cache binding")
   val loadsBefore=rootLoads
   prefs.change(InferenceBackend.CPU){} // test port mutation: root pinned snapshot must not reread
   need(access.executionBackend()==InferenceBackend.OPENCL,"root binding must pin backend snapshot")
   try{access.prepare("fallback","fallback");throw AssertionError("changed selection accepted")}catch(expected:IOException){}
   need(rootLoads==loadsBefore,"root revision mismatch cannot load")
   access.unpin(binding)
  } finally {root.deleteRecursively()}
  residency.poison(); coordinator.poison()
  need(coordinator.isBusy(),"poison resources must remain busy after execution")
  need(!coordinator.submit {throw AssertionError("poison submit")},"poison submit blocked")
  var denied=0
  for(action in listOf<()->Unit>({residency.prepare("g","c","k"){}},{residency.requireReady("g")},
    {residency.startEarlyCapture(residency.captureEpoch()){throw AssertionError("hardware")}},
    {residency.drainRelease()},{residency.acquire()})) {
   try {action()}catch(expected:IOException){denied++}
  }
  need(denied==5 && residency.snapshot().state==ModelResidency.State.POISONED,"poison rejects every residency route")
  try {coordinator.awaitFree();throw AssertionError("poison resources free")}catch(expected:IllegalStateException){}
  class MutatingThrowStore:InferenceBackend.Store {
   var memory="cpu";var pending:String?=null;var throwing=true;var writes=0
   override fun read():String?=memory
   override fun commit(v:String):Boolean {writes++;memory=v;pending=v;if(throwing)throw IOException("opaque");pending=null;return true}
  }
  val uncertainStore=MutatingThrowStore();val uncertainSettings=InferenceBackend.Settings(uncertainStore);uncertainSettings.load()
  try{uncertainSettings.change(InferenceBackend.OPENCL){}}catch(expected:IOException){}
  need(uncertainStore.memory=="opencl"&&uncertainSettings.snapshot().persistenceUncertain,"mutation before throw must remain uncertain")
  val blockedAccess=ModelAccess(null,null);blockedAccess.bindSettings(uncertainSettings)
  var blocked=0
  for(action in listOf<()->Unit>({blockedAccess.pin()},{blockedAccess.executionBackend()},{blockedAccess.prepare("c","k")},
    {blockedAccess.requireResidentReady()},{blockedAccess.startEarlyCapture(0){throw AssertionError("capture")}},
    {blockedAccess.enterRequest()})) {try{action()}catch(expected:IOException){blocked++}}
  need(blocked==6,"uncertain Settings must gate root execution admission")
  uncertainStore.throwing=false
  val writesBefore=uncertainStore.writes
  uncertainSettings.change(InferenceBackend.CPU){} // published backend retry must reconcile
  need(uncertainStore.writes==writesBefore+1 && !uncertainSettings.snapshot().persistenceUncertain && uncertainStore.memory=="cpu","same published backend retry must confirm rewrite")
  need(uncertainStore.pending==null,"confirmed serialized commit resolves pending write style fixture")
  uncertainSettings.requireConfirmed()
  val reconciledReload=InferenceBackend.Settings(uncertainStore);reconciledReload.load()
  need(reconciledReload.snapshot().backend==InferenceBackend.CPU,"confirmed chosen rewrite reload")
  class BrokenStore:InferenceBackend.Store {override fun read():String? {throw IOException("private")} ;override fun commit(v:String):Boolean=throw IOException("private")}
  val broken=InferenceBackend.Settings(BrokenStore());broken.load();need(broken.snapshot().backend==InferenceBackend.CPU&&broken.snapshot().warning,"read failure defaults CPU with warning")
  try {broken.change(InferenceBackend.OPENCL){}}catch(expected:IOException){}
  need(broken.snapshot().backend==InferenceBackend.CPU && broken.snapshot().persistenceUncertain,"throwing persistence blocks without claiming durable rollback")
  println("PASS production backend settings/identity/PREPARED/report/poison")
 }
}
'''


def require(value, message):
    if not value:
        raise AssertionError(message)


def suite(evidence):
    evidence.mkdir(parents=True, exist_ok=False)
    inputs = canonical.host_sources()
    hashes = {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs}
    hashes['driver'] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    hashes['caller'] = hashlib.sha256(CALLER.encode()).hexdigest()
    (evidence / 'inputs.json').write_text(json.dumps(hashes, indent=2) + '\n')
    with life.owned.Workspace(parent=evidence) as tree:
        sources = []
        for p in inputs:
            target = tree / p.relative_to(ROOT)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(p, target)
            sources.append(target)
        caller = tree / 'BackendContracts.kt'
        caller.write_text(CALLER)
        sources.append(caller)
        attempts = []
        tools = {}
        for name in ('java', 'javac', 'kotlinc'):
            binary = shutil.which(name)
            require(binary is not None, 'cached compiler missing')
            version = life.run([binary, '-version'], evidence, 'identity-' + name, 20)
            require(version.returncode == 0, 'compiler identity failed')
            tools[name] = {'path': str(Path(binary).resolve()), 'sha256': hashlib.sha256(Path(binary).resolve().read_bytes()).hexdigest(), 'version': (version.stdout + version.stderr).decode()}
        (evidence / 'tools.json').write_text(json.dumps(tools, indent=2) + '\n')

        def run(argv, label, timeout):
            record = tree / (label + '.json')
            attempts.append(record)
            result = life.run(argv, tree, label, timeout)
            state = json.loads(record.read_text())
            require(state.get('owned_exited') is True and state.get('root_reaped') is True, 'owned exit unconfirmed')
            return result

        def route(label, diagnostic=None):
            classes = evidence / ('classes-' + label)
            result = run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, sources)], label + '-compile', 180)
            require(result.returncode == 0, 'compile failure NOT target red: ' + result.stderr.decode())
            result = run(['java', '-Xmx256m', '-cp', str(classes) + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar', 'BackendContracts'], label + '-run', 30)
            if diagnostic is None:
                require(result.returncode == 0 and b'PASS production backend' in result.stdout, 'backend green failed: ' + result.stderr.decode())
            else:
                require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic + '\n').encode() in result.stderr, 'not exact runtime red: ' + result.stderr.decode())
        route('initial')
        mutations = [
            ('poison', 'TaskCoordinator', 'fun isBusy(): Boolean = running.get() || poisoned.get()', 'fun isBusy(): Boolean = running.get()', 'poison resources must remain busy after execution'),
            ('persist', 'InferenceBackend', 'if (!saved) throw IOException', 'if (false) throw IOException', 'failed persistence must retain selection'),
            ('uncertain', 'InferenceBackend', 'if (current.persistenceUncertain) throw IOException', 'if (false) throw IOException', 'uncertain Settings must gate root execution admission'),
            ('identity', 'ModelResidency', ' && backend == nextBackend', '', 'backend identity must invalidate prepared execution'),
        ]
        for name, stem, before, after, diagnostic in mutations:
            target, = [p for p in sources if p.stem == stem]
            original = target.read_bytes()
            require(original.decode().count(before) == 1, 'unique production mutant anchor')
            target.write_bytes(original.decode().replace(before, after).encode())
            try:
                route(name + '-red', diagnostic)
            finally:
                life.guard(tree)
                for path in attempts:
                    state = json.loads(path.read_text())
                    require(state.get('owned_exited') is True and state.get('root_reaped') is True, 'refuse mutant restoration')
                target.write_bytes(original)
            route(name + '-restored')
        closed = evidence / 'closed'
        closed.mkdir()
        for p in tree.glob('*'):
            if p.is_file():
                shutil.copyfile(p, closed / p.name)
    (evidence / 'inputs.json').write_text(json.dumps(hashes, indent=2) + '\n')
    print('PASS actual backend JVM initial0/four compile0 exact mutant1/restored0; host only')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', required=True, type=Path)
    suite(parser.parse_args().evidence_dir.resolve())
