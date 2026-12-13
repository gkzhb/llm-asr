"""Source wiring/package-input checks, never claimed compiled APK/device verification."""
from pathlib import Path
import ast
import re
import xml.etree.ElementTree as ET
root = Path(__file__).resolve().parents[1]
android = root / 'android/app'
SRC_ROOT = android / 'src/org/llmasr/minimal'
ns = '{http://schemas.android.com/apk/res/android}'
manifest = ET.parse(android / 'AndroidManifest.xml').getroot()
def require_contract(condition, diagnostic):
    if not condition:
        raise AssertionError(diagnostic)

require_contract(manifest.get(ns+'versionName') == '0.36-debug', 'manifest/package contract assertion')
require_contract(manifest.get(ns+'versionCode') == '36', 'manifest/package contract assertion')
def check_version_declarations(source, xml):
    # AGP owns final package version after staging removes the source attributes.
    code = re.findall(r'^\s*versionCode\s*=\s*(\d+)\s*$', source, re.M)
    name = re.findall(r'^\s*versionName\s*=\s*"([^"]+)"\s*$', source, re.M)
    if code != ['36'] or name != ['0.36-debug'] or code != [xml.get(ns+'versionCode')] or name != [xml.get(ns+'versionName')]:
        raise AssertionError('App version declarations must agree at 36 / 0.36-debug')
dsl = (android / 'build.gradle.kts').read_text()
check_version_declarations(dsl, manifest)
for before, after in [('versionCode = 36', 'versionCode = 32'), ('versionName = "0.36-debug"', 'versionName = "0.32-debug"')]:
    require_contract(dsl.count(before) == 1, 'unique version declaration fixture')
    try:
        check_version_declarations(dsl.replace(before, after), manifest)
    except AssertionError as failure:
        require_contract(str(failure) == 'App version declarations must agree at 36 / 0.36-debug', 'manifest/package contract assertion')
    else:
        raise AssertionError('version declaration guard accepted independent stale field')
merge_remove = '{http://schemas.android.com/tools}node'
queries = manifest.findall('queries')
require_contract(len(queries) == 1 and len(list(queries[0])) == 1 and queries[0][0].tag == 'intent' and
                 len(list(queries[0][0])) == 1 and queries[0][0][0].tag == 'action' and
                 queries[0][0][0].attrib == {ns+'name':'android.intent.action.TTS_SERVICE'}, 'exact system TTS query only')
require_contract([p.get(ns+'name') for p in manifest.findall('uses-permission') if p.get(merge_remove) != 'remove'] == ['android.permission.RECORD_AUDIO'], 'manifest/package contract assertion')
for kind in ('permission','uses-permission'):
    removal, = [p for p in manifest.findall(kind) if p.get(ns+'name') == 'org.llmasr.minimal.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION']
    require_contract(removal.get(merge_remove)=='remove', 'forbid transitive custom receiver permission')
app = manifest.find('application')
library, = app.findall('uses-native-library')
if library.attrib != {ns+'name': 'libOpenCL.so', ns+'required': 'false'}:
    raise AssertionError('exact optional OpenCL library required')
require_contract(len(app.findall('activity')) == 4, 'manifest/package contract assertion')
page, = [a for a in app.findall('activity') if a.get(ns+'name') == '.ModelManagementActivity']
require_contract(page.get(ns+'exported') == 'false' and not page.findall('intent-filter'), 'manifest/package contract assertion')
logs, = [a for a in app.findall('activity') if a.get(ns+'name') == '.LogsActivity']
require_contract(logs.get(ns+'exported') == 'false' and not logs.findall('intent-filter'), 'manifest/package contract assertion')
editor, = [a for a in app.findall('activity') if a.get(ns+'name') == '.ImeTextEditActivity']
require_contract(editor.attrib == {ns+'name': '.ImeTextEditActivity', ns+'theme': '@android:style/Theme.Material.Light.Dialog.NoActionBar.MinWidth', ns+'taskAffinity': '', ns+'exported': 'false', ns+'excludeFromRecents': 'true', ns+'windowSoftInputMode': 'adjustResize', ns+'enableOnBackInvokedCallback': 'true'} and not list(editor), 'exact private editor declaration')
require_contract(all(e.get(ns+'process') is None for e in manifest.iter()), 'manifest/package contract assertion')
import sys
sys.path.insert(0, str(root / 'scripts'))
from tts_provider_policy import check_xml, check_engine_xml
check_xml(manifest)
check_engine_xml((android / 'res/xml/melo_tts_engine.xml').read_bytes())
service, = [s for s in app.findall('service') if s.get(ns+'name') == '.AsrImeService']
require_contract(service.get(ns+'name') == '.AsrImeService', 'manifest/package contract assertion')
require_contract(service.get(ns+'permission') == 'android.permission.BIND_INPUT_METHOD', 'manifest/package contract assertion')
require_contract(service.get(ns+'exported') == 'true', 'manifest/package contract assertion')
# R6 package map: simple class name -> subpackage under org.llmasr.minimal.
# Keep this map in lockstep with the migration in scripts/compile-android-java.sh.
PACKAGE_MAP = {
    'AppGraph': '', 'AppScreen': '', 'MainActivity': '', 'AsrImeService': '',
    'ModelManagementActivity': '', 'LogsActivity': '', 'ImeTextEditActivity': '', 'ImeTextEditDraft': 'platform',
    'TaskKind': 'task', 'RequestContext': 'task', 'TaskCoordinator': 'task', 'RequestRunner': 'task',
    'WaveInput': 'audio', 'PcmWave': 'audio', 'AsrText': 'audio',
    'RecordingControl': 'audio', 'ForegroundRecorder': 'audio',
    'ModelEntry': 'model', 'ModelManifest': 'model', 'ModelReports': 'model',
    'ModelSource': 'model', 'ModelRepository': 'model', 'ModelReadiness': 'model',
    'InferenceBackend': 'model', 'ModelAccess': 'model', 'ModelResidency': 'model', 'ModelVerification': 'model', 'AndroidModelVerificationIo': 'model',
    'ModelProviderBoundary': 'model', 'SafModelSource': 'model',
    'ModelPackagePolicy': 'model', 'ModelDeployment': 'model', 'ModelCatalog': 'model',
    'FixedModelPackage': 'model', 'ModelZipArchive': 'model', 'ModelZipSource': 'model', 'SafModelZipSource': 'model',
    'FileSafety': 'model',
    'NativeResponse': 'asr', 'NativeTranscription': 'asr', 'JniNativeTranscription': 'asr',
    'InferenceAdapter': 'asr', 'InferencePhase': 'asr', 'InferencePhaseListener': 'asr',
    'LoggingInferencePhaseListener': 'asr',
    'AppState': 'transcription', 'ResultState': 'transcription',
    'TextExportController': 'transcription', 'TextExportPage': 'transcription',
    'AsrOperation': 'transcription', 'AppRequestPolicy': 'transcription',
    'AppReportWriter': 'transcription', 'ResultFiles': 'transcription', 'LiveRecordingSession': 'transcription',
    'ImeSession': 'ime', 'ImeFieldPolicy': 'ime', 'ImeController': 'ime', 'ImeBackend': 'ime',
    'ModelOperationControl': 'modelmanagement', 'ModelManagementState': 'modelmanagement',
    'ModelManagementController': 'modelmanagement', 'ModelPageSession': 'modelmanagement',
    'ModelPickerTickets': 'modelmanagement', 'ModelUiText': 'modelmanagement',
    'RuntimeLogEventKind': 'diagnostics', 'RuntimeLogSource': 'diagnostics',
    'RuntimeLogEvent': 'diagnostics', 'RuntimeLogClock': 'diagnostics',
    'RuntimeLogSink': 'diagnostics', 'RuntimeLogStore': 'diagnostics',
    'RuntimeLogPersistence': 'diagnostics', 'RuntimeLogCodec': 'diagnostics',
    'RuntimeLogWorker': 'diagnostics', 'LogExportController': 'diagnostics',
    'LogExportPage': 'diagnostics', 'RuntimeLogText': 'diagnostics',
    'OperationContext': 'platform', 'ActivityWindow': 'platform',
}
def java(name):
    if name not in PACKAGE_MAP:
        raise AssertionError('R6 unknown class ' + name)
    sub = PACKAGE_MAP[name]
    base = SRC_ROOT / sub / name
    matches = [p for p in (base.with_suffix('.java'), base.with_suffix('.kt')) if p.is_file()]
    require_contract(len(matches) == 1, 'missing/duplicate JVM source ' + name)
    return matches[0].read_text()
graph = java('AppGraph')
graph_kotlin = (SRC_ROOT / 'AppGraph.kt').is_file()
require_contract(('AppState()' if graph_kotlin else 'new AppState()') in graph, 'manifest/package contract assertion')
require_contract('state::notifyChange' not in graph, 'manifest/package contract assertion')
require_contract('ModelAccess.forCatalog(catalog, resident)' in graph, 'manifest/package contract assertion')
if 'access.bindSettings(InferenceBackend.Settings' not in graph or 'access.executionBackend()' not in graph:
    raise AssertionError('shared typed backend settings/pinned report binding missing')
require_contract(('ModelManagementController(coordinator, modelRepository, readiness, modelControl, modelState, runtimeLogStore)' if graph_kotlin else 'new ModelManagementController(coordinator, modelRepository, readiness, modelControl, modelState, runtimeLogStore)') in graph, 'manifest/package contract assertion')
require_contract('RuntimeLogStore' in graph, 'manifest/package contract assertion')
require_contract('runtimeLogStore' in graph, 'manifest/package contract assertion')
require_contract('RuntimeLogPersistence' in graph, 'manifest/package contract assertion')
require_contract('RuntimeLogWorker' in graph, 'manifest/package contract assertion')
require_contract('ModelCatalog(FixedModelPackage.mnn(manifest)' in graph, 'manifest/package contract assertion')
require_contract('AndroidModelVerificationIo.Catalog { app.noBackupFilesDir }' in graph, 'manifest/package contract assertion')
require_contract('ModelRepository.forAppFiles(policy.manifest, files, space, verification)' in java('ModelCatalog'), 'manifest/package contract assertion')
require_contract('ModelVerification(policy.manifest, ready, io.proof(key), resident, domain)' in java('ModelCatalog'), 'manifest/package contract assertion')
require_contract('modelAccess.pin()' in java('AsrOperation') and 'modelAccess.pin()' in java('ImeBackend'), 'manifest/package contract assertion')
require_contract('modelAccess.configPath(' in java('AsrOperation') and 'modelAccess.configPath(' in java('ImeBackend'), 'manifest/package contract assertion')
require_contract('startRestore()' in java('ModelManagementController'), 'manifest/package contract assertion')
require_contract('恢复证明不重新计算 SHA' in java('ModelManagementActivity'), 'manifest/package contract assertion')
APP_ENTRIES = (
    ('open fun startSample(', ('requestModel = modelAccess.pin()', 'modelAccess.requireResidentReady()', 'context!!.openAsset("sample.wav")')),
    ('open fun startWave(', ('requestModel = modelAccess.pin()', 'modelAccess.requireResidentReady()', 'context!!.contentResolver()', 'cr!!.openInputStream(')),
    ('fun startRecording(language: String?, selectObserver:', ('requestModel = modelAccess.pin()', 'modelAccess.requireResidentReady()', 'ForegroundRecorder.capture(')),
)

def check_app_resident_entries(source):
    for marker, actions in APP_ENTRIES:
        require_contract(source.count(marker) == 1, 'missing or duplicate App entry: ' + marker)
        start = source.index(marker)
        boundary = re.search(r'^    (?:@|(?:(?:private|internal|open) )?fun\s+)', source[start + 4:], re.M)
        block = source[start:start + 4 + boundary.start()] if boundary else source[start:]
        for action in actions:
            require_contract(block.count(action) == 1, 'missing or duplicate App resident/input clause: ' + marker)
        positions = [block.index(action) for action in actions]
        require_contract(positions == sorted(positions), 'App resident gate must precede request inputs: ' + marker)
        gate = actions[1]
        require_contract(re.search(r'^ +'+re.escape(gate)+r' *$', block, re.M), 'App resident gate must execute directly: ' + marker)
        indent = re.search(r'^( +)'+re.escape(gate)+r' *$', block,re.M).group(1)
        require_contract(re.search(r'^'+indent+re.escape(actions[0])+r' *$', block, re.M), 'App resident gate must share the pin scope: ' + marker)

def check_live_entries(app_source, shared):
    live = app_source[app_source.index('internal fun startLiveRecording('):app_source.index('private fun clearRecording(')]
    pin, entry = 'requestModel = modelAccess.pin()', 'session.run(ctx, RuntimeLogSource.APP'
    require_contract(live.count(pin) == live.count(entry) == 1 and live.index(pin) < live.index(entry),
                     'App live pin must precede shared session')
    steps = ('val generation = access.requireLiveResidentReady()', 'val backend = access.executionBackend()',
             'val (config, cache) = paths()', 'val stream = open.open(', 'ForegroundRecorder.captureLive(',
             'events.start { access.startCapture(generation) { gate.start(start) } }')
    require_contract(all(shared.count(s) == 1 for s in steps) and
                     [shared.index(s) for s in steps] == sorted(shared.index(s) for s in steps),
                     'live resident/backend admission must precede scorer and actual start')

operation_source = java('AsrOperation')
check_app_resident_entries(operation_source)
for marker, actions in APP_ENTRIES:
    start = operation_source.index(marker)
    gate = actions[1]
    at = operation_source.index(gate,start)
    for moved in (False, True):
        mutated = operation_source[:at]+operation_source[at:].replace(gate, 'Unit', 1)
        action = actions[-1]
        if moved:
            point = mutated.index(action,at)
            line = mutated.index('\n',point)+1
            indent = re.match(r' +', operation_source[operation_source.rfind('\n',0,at)+1:at]).group()
            mutated = mutated[:line]+indent+gate+'\n'+mutated[line:]
        try:
            check_app_resident_entries(mutated)
        except AssertionError as bad:
            why = 'App resident gate must precede request inputs: ' if moved else 'missing or duplicate App resident/input clause: '
            require_contract(str(bad)==why+marker, 'wrong App resident/input mutation diagnostic: '+str(bad))
        else:
            raise AssertionError('App resident gate mutation accepted: '+marker)
shared_source = java('LiveRecordingSession')
check_live_entries(operation_source, shared_source)
for anchor, diagnostic in [('val generation = access.requireLiveResidentReady()', 'live resident/backend admission must precede scorer and actual start'),
                           ('events.start { access.startCapture(generation) { gate.start(start) } }', 'live resident/backend admission must precede scorer and actual start')]:
    try:
        check_live_entries(operation_source, shared_source.replace(anchor, 'removedLiveGuard'))
    except AssertionError as bad:
        require_contract(str(bad) == diagnostic, 'wrong shared live mutation diagnostic')
    else:
        raise AssertionError('shared live entry accepted omission')
print('PASS App resident/input entries and shared live pin/generation gates, omission and wrong-order negatives')
require_contract('modelAccess.requireResidentReady()' in java('ImeBackend'), 'manifest/package contract assertion')
# Only the explicit user-intent preparation helper may hash; ordinary adapter gates remain light.
access = java('ModelAccess')
prepare = access.index('fun prepareForCapture(')
release = access.index('    fun requestRelease()', prepare)
require_contract('repo.verifyAll' in access[prepare:release], 'manifest/package contract assertion')
require_contract('repo.verifyAll' not in access[:prepare] + access[release:], 'manifest/package contract assertion')
require_contract('modelAccess.qualifyCapture' in java('ImeBackend') and 'modelAccess.loadForCapture' in java('ImeBackend'), 'manifest/package contract assertion')
require_contract('modelAccess.startEarlyCapture' in java('ImeBackend'), 'manifest/package contract assertion')
require_contract('backend!!.qualify(control)' in java('ImeController'), 'manifest/package contract assertion')
require_contract(java('ImeController').index('capture.start()') < java('ImeController').index('backend!!.prepare(control)'), 'manifest/package contract assertion')
require_contract('backend!!.prepare(control)' in java('ImeController'), 'manifest/package contract assertion')
require_contract('access::requireResidentReady' in graph, 'manifest/package contract assertion')
require_contract('object : InferenceAdapter.Session' in graph, 'manifest/package contract assertion')
require_contract('registerComponentCallbacks' in graph and 'level == 20' not in graph, 'manifest/package contract assertion')
require_contract('startPrepare()' in java('ModelManagementActivity') and 'startRelease()' in java('ModelManagementActivity'), 'manifest/package contract assertion')
require_contract(('JniNativeTranscription()' if graph_kotlin else 'new JniNativeTranscription()') in graph, 'manifest/package contract assertion')
require_contract('TaskKind.MODEL_OPERATION' not in java('AsrOperation'), 'manifest/package contract assertion')
require_contract('MODEL_TREE' not in java('MainActivity'), 'manifest/package contract assertion')
require_contract('setVerified(true)' not in '\n'.join(p.read_text() for p in (android/'src').rglob('*') if p.suffix in {'.java', '.kt'}), 'manifest/package contract assertion')
ime = java('AsrImeService')
ime_kotlin = (SRC_ROOT / 'AsrImeService.kt').is_file()
require_contract('ModelManagementActivity' not in ime, 'IME App entry must not bypass HOME')
require_contract('MainActivity::class.java' in ime and 'Intent.FLAG_ACTIVITY_CLEAR_TOP' in ime, 'manifest/package contract assertion')
require_contract('leaveForExternalUi' in ime, 'manifest/package contract assertion')
activity = java('ModelManagementActivity')
require_contract('takePersistableUriPermission' not in activity, 'manifest/package contract assertion')
require_contract('Intent.EXTRA_ALLOW_MULTIPLE, false' in activity and 'Intent.ACTION_OPEN_DOCUMENT)' in activity, 'manifest/package contract assertion')
require_contract('g.modelZipSource(selection.value)' in activity and 'session.consumeTyped' in activity, 'manifest/package contract assertion')
require_contract('FixedModelPackage.mnn(modelRepository!!.manifest())' in graph, 'manifest/package contract assertion')
require_contract('page?.stopped(isChangingConfigurations)' in activity, 'manifest/package contract assertion')
require_contract('ActivityWindow.configure(this, screen.view)' in activity, 'manifest/package contract assertion')
require_contract('applicationContext.contentResolver' in activity, 'manifest/package contract assertion')
for name in ['check-minimal-apk.py']:
    ast.parse((root/'scripts'/name).read_text())
# Exercise the real checker's new tree clause with a synthetic aapt-format fixture.
# This verifies checker logic only, NOT a compiled resource/manifest claim.
checker = (root/'scripts/check-minimal-apk.py').read_text()
clause = checker[checker.index('# Require exactly one internal model page'):checker.index("method = (report/")]
fixture = '''  E: application
    E: activity
      A: android:name="org.llmasr.minimal.MainActivity"
      A: android:exported=true
    E: activity
      A: android:name="org.llmasr.minimal.ModelManagementActivity"
      A: android:exported=false
    E: activity
      A: android:name="org.llmasr.minimal.LogsActivity"
      A: android:exported=false
    E: activity
      A: android:name="org.llmasr.minimal.ImeTextEditActivity"
      A: android:theme(0x01010000)=@0x0103023d
      A: android:taskAffinity(0x01010012)=""
      A: android:exported=false
      A: android:excludeFromRecents=true
      A: android:windowSoftInputMode="adjustResize"
      A: android:enableOnBackInvokedCallback=true
'''
import importlib.util
policy_spec = importlib.util.spec_from_file_location('editor_package_policy', root/'scripts/verify-gradle-apk.py')
policy = importlib.util.module_from_spec(policy_spec)
import sys
sys.path.insert(0, str(root/'scripts'))
policy_spec.loader.exec_module(policy)
def check_tree(text):
    exec(clause, {'re': re, 'lines': text.splitlines(), 'require_contract': require_contract, '_policy': policy, 'tree': text})
check_tree(fixture)
for bad in [fixture.replace('=false', '=true'), fixture.replace('=false', '=false\n      E: intent-filter'), fixture.replace('=false', '=false\n      A: android:process="other"'), fixture.replace('ModelManagementActivity', 'WrongActivity'), fixture.replace('LogsActivity', 'WrongActivity'), fixture.replace('LogsActivity', 'ModelManagementActivity')]:
    try:
        check_tree(bad)
    except (AssertionError, ValueError):
        pass
    else:
        raise AssertionError('checker accepted a weakened manifest')
print('PASS Android source wiring/manifest policy and checker clause mutation fixtures (not compiled APK)')

# Log page integration guards, not Android lifecycle/runtime simulation.
log_page = java('LogsActivity')
require_contract('graph.appState()' not in log_page and 'new Thread' not in log_page, 'manifest/package contract assertion')
require_contract('exportSnapshot' not in log_page and 'takePersistableUriPermission' not in log_page, 'manifest/package contract assertion')
log_kotlin = (SRC_ROOT / 'LogsActivity.kt').is_file()
page_receiver = 'page!!.' if log_kotlin else 'page.'
require_contract(page_receiver + 'foreground(true)' in log_page and page_receiver + 'foreground(false)' in log_page, 'manifest/package contract assertion')
require_contract(page_receiver + 'destroy()' in log_page and page_receiver + 'result(request,' in log_page, 'manifest/package contract assertion')
log_kotlin = (SRC_ROOT / 'LogsActivity.kt').is_file()
require_contract(('LogExportPage(graph!!.logExports())' if log_kotlin else 'new LogExportPage<>(graph.logExports())') in log_page, 'manifest/package contract assertion')
require_contract(('LogExportController { target ->' if graph_kotlin else 'new LogExportController<>(target ->') in graph, 'manifest/package contract assertion')
require_contract(('context!!.contentResolver()!!.openOutputStream(unchanged<android.net.Uri>(target), "wt")' if graph_kotlin else 'context.contentResolver().openOutputStream(target, "wt")') in graph, 'manifest/package contract assertion')
def check_log_export_lane(source, kotlin):
    # Ignore comments: a removed call cannot survive as an explanatory comment.
    code = re.sub(r'/\*.*?\*/|//[^\n]*', '', source, flags=re.S)
    required = ('RuntimeLogCodec.writeSnapshot(ticket.snapshot, out)',
                ('ArrayBlockingQueue<Runnable>(1)' if kotlin else 'new ArrayBlockingQueue<Runnable>(1)'))
    if any(value not in code for value in required):
        raise AssertionError('log export codec/bounded queue source contract')

log_export_source = java('LogExportController')
log_export_kotlin = (SRC_ROOT / 'diagnostics/LogExportController.kt').is_file()
check_log_export_lane(log_export_source, log_export_kotlin)
queue = 'ArrayBlockingQueue<Runnable>(1)' if log_export_kotlin else 'new ArrayBlockingQueue<Runnable>(1)'
codec = 'RuntimeLogCodec.writeSnapshot(ticket.snapshot, out)'
for old, replacement in [(queue, queue.replace('(1)', '(2)')), (codec, 'bytesWithoutCodec()'),
                         (codec, '/* ' + codec + ' */')]:
    if log_export_source.count(old) != 1:
        raise AssertionError('log export negative anchor ambiguous')
    try:
        check_log_export_lane(log_export_source.replace(old, replacement), log_export_kotlin)
    except AssertionError:
        pass
    else:
        raise AssertionError('log export guard accepted target mutation')
require_contract(('runtimeLogStore()!!.snapshot()' if log_kotlin else 'runtimeLogStore().snapshot()') in log_page and 'RuntimeLogText.export(state)' in log_page, 'manifest/package contract assertion')
require_contract('refresh.stop()' in log_page and ('WeakReference(a)' if log_kotlin else 'WeakReference<LogsActivity>') in log_page, 'manifest/package contract assertion')
require_contract('if (foreground && page == Page.HOME) guardCapture { startActivity(Intent(this, LogsActivity::class.java)) }' in java('MainActivity'), 'manifest/package contract assertion')
require_contract('reportCancellation(r.cancel()); action.run()' in java('MainActivity'), 'manifest/package contract assertion')
require_contract('LogsActivity' not in activity and 'session.cancelOwn(); returnHome()' in activity, 'manifest/package contract assertion')
# Isolate weakening of just the LogsActivity node, leaving the model page intact.
log_start = fixture.index('    E: activity\n      A: android:name="org.llmasr.minimal.LogsActivity"')
log_end = fixture.index('    E: activity\n      A: android:name="org.llmasr.minimal.ImeTextEditActivity"')
log_node = fixture[log_start:log_end]
for bad_node in [log_node.replace('=false', '=true'),
                 log_node+'      E: intent-filter\n',
                 log_node+'      A: android:process="other"\n', '', log_node+log_node]:
    try:
        check_tree(fixture.replace(log_node,bad_node))
    except (AssertionError, ValueError):
        pass
    else:
        raise AssertionError('checker accepted unsafe/missing/duplicate log page')
print('PASS log page source wiring and isolated log component negative fixtures (not Android runtime)')
