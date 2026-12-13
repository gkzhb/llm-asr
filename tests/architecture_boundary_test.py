"""Lexical dependency guards (not a Java AST or Android runtime test)."""
from pathlib import Path
import re

# R6: every production class lives under a subpackage of org.llmasr.minimal.
# Resolve ROOT dynamically from the package map below.
ROOT_BASE = Path(__file__).resolve().parents[1] / 'android/app/src/org/llmasr/minimal'
# Consume literals and comments together, so // or /* inside a literal cannot
# hide a forbidden reference later in the file.
IGNORED = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*.*?\*/', re.S)

def require_architecture(condition, diagnostic):
    if not condition:
        raise AssertionError(diagnostic)


PACKAGE_MAP = {
    'AppGraph': '', 'MainActivity': '', 'ReadAloudUi': '', 'MeloUi': '', 'ActivityRefresh': '', 'AsrImeService': '', 'ImePanelUi': '', 'ImePanelContent': '', 'ImeCardGesture': '',
    'ModelManagementActivity': '', 'LogsActivity': '', 'ImeTextEditActivity': '', 'ImeTextEditDraft': 'platform', 'AppScreen': '',
    'TaskKind': 'task', 'RequestContext': 'task', 'TaskCoordinator': 'task', 'RequestRunner': 'task',
    'WaveInput': 'audio', 'PcmWave': 'audio', 'AsrText': 'audio', 'SpeechSegmenter': 'audio',
    'RecordingControl': 'audio', 'ForegroundRecorder': 'audio',
    'ModelEntry': 'model', 'ModelManifest': 'model', 'ModelReports': 'model',
    'ModelSource': 'model', 'ModelRepository': 'model', 'ModelReadiness': 'model',
    'InferenceBackend': 'model', 'ModelAccess': 'model', 'ModelResidency': 'model', 'ModelVerification': 'model', 'AndroidModelVerificationIo': 'model',
    'ModelProviderBoundary': 'model', 'SafModelSource': 'model',
    'FixedModelPackage': 'model', 'ModelZipArchive': 'model', 'ModelZipSource': 'model', 'SafModelZipSource': 'model',
    'ModelPackagePolicy': 'model', 'ModelDeployment': 'model', 'ModelCatalog': 'model',
    'FileSafety': 'model',
    'NativeResponse': 'asr', 'NativeTranscription': 'asr', 'JniNativeTranscription': 'asr',
    'InferenceAdapter': 'asr', 'InferencePhase': 'asr', 'InferencePhaseListener': 'asr',
    'LoggingInferencePhaseListener': 'asr', 'TranscriptOptions': 'asr',
    'AppState': 'transcription', 'ResultState': 'transcription',
    'TextExportController': 'transcription', 'TextExportPage': 'transcription',
    'AsrOperation': 'transcription', 'AppRequestPolicy': 'transcription', 'LiveRecording': 'transcription',
    'LiveRecordingEvents': 'transcription', 'LiveRecordingSession': 'transcription', 'LiveParagraph': 'transcription',
    'AppReportWriter': 'transcription', 'ResultFiles': 'transcription',
    'ImeSession': 'ime', 'ImeFieldPolicy': 'ime', 'ImeController': 'ime', 'ImeBackend': 'ime',
    'ImeCapture': 'ime', 'ImeHistory': 'ime', 'ImeHistoryStore': 'ime',
    'ImePanelGeometry': 'ime', 'ImePanelWindow': 'platform',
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
    'MeloApp': 'tts', 'MeloImport': 'tts', 'MeloModelStore': 'tts', 'MeloPlayback': 'tts',
    'MeloReadAloud': 'tts', 'JniMeloSynthesis': 'tts', 'SystemReadAloud': 'tts', 'AndroidSpeechClient': 'tts',
    'MeloPauseSettings': 'tts', 'MeloRuntime': 'tts', 'MeloProviderRequest': 'tts', 'MeloTextToSpeechService': 'tts',
}
# Reverse map for "package for class X" queries.
def pkg_of(name):
    if name not in PACKAGE_MAP:
        raise KeyError(name)
    return PACKAGE_MAP[name] or 'root'

def path_of(name, package_map=None):
    sub = (PACKAGE_MAP if package_map is None else package_map)[name]
    base = ROOT_BASE / sub / name
    matches = [p for p in (base.with_suffix('.java'), base.with_suffix('.kt')) if p.is_file()]
    require_architecture(len(matches) == 1, f'missing/duplicate JVM source for {name}')
    return matches[0]

def references(source):
    return set(re.findall(r'[A-Za-z_$][A-Za-z0-9_$]*', IGNORED.sub(' ', source)))

def check_model(source):
    forbidden = references(source) & {'ModelManagementState', 'ModelManagementActivity', 'ModelManagementController', 'AppGraph'}
    require_architecture(not forbidden, 'model core references presentation/wiring: ' + str(forbidden))
for name in ['InferenceBackend', 'ModelReports', 'ModelRepository', 'ModelReadiness', 'ModelAccess', 'ModelResidency', 'ModelVerification', 'ModelManifest', 'ModelEntry', 'ModelSource', 'FixedModelPackage', 'ModelPackagePolicy', 'ModelDeployment', 'ModelCatalog', 'ModelZipArchive', 'ModelZipSource']:
    check_model(path_of(name).read_text())
check_model('/* ModelManagementState */ String text="https://x/ModelManagementState";')
for bad in ['ModelManagementState state;', 'org.llmasr.minimal.ModelManagementState.Snapshot s;',
            'String x="https://a"; ModelManagementState bad;', 'ModelManagementController controller;']:
    try: check_model(bad)
    except AssertionError: pass
    else: raise AssertionError('dependency guard accepted forbidden fixture')
print('PASS model dependency boundaries and forbidden-reference negative fixtures (lexical, not AST)')

# R2: runner is mechanism only; feature pages may not observe App text for busy.
def check_task(source):
    forbidden = references(source) & {'AppState', 'AppRequestPolicy', 'Reports', 'State',
        'setLastText', 'setLastStatus', 'lastText', 'lastStatus', 'verified', 'setVerified',
        'MAINTENANCE', 'INFERENCE', 'MODEL_OPERATION', 'inferenceReported', 'writePending', 'writeFailure'}
    require_architecture(not forbidden, 'generic task mechanism references App policy: ' + str(forbidden))
def check_private_feature(source):
    forbidden = references(source) & {'AppState', 'AppRequestPolicy', 'appState', 'NO_REPORTS', 'PrivateState'}
    require_architecture(not forbidden, 'private feature references App state/report policy: ' + str(forbidden))
for name in ['RequestRunner', 'TaskCoordinator']:
    check_task(path_of(name).read_text())
for name in ['ImeController', 'ModelManagementController', 'AsrImeService', 'ModelManagementActivity']:
    check_private_feature(path_of(name).read_text())
for guard, fixture in [(check_task, 'state.setLastText("");'),
                       (check_task, 'ctx.kind != TaskKind.MAINTENANCE;'),
                       (check_task, 'AppRequestPolicy policy;'),
                       (check_private_feature, 'graph.appState().addListener(refresh);'),
                       (check_private_feature, 'AppRequestPolicy.Reports reports;')]:
    try: guard(fixture)
    except AssertionError: pass
    else: raise AssertionError('R2 dependency guard accepted forbidden fixture')
graph = path_of('AppGraph').read_text()
require_architecture('state::notifyChange' not in graph, 'architecture contract assertion')
for name in ['MainActivity', 'AsrImeService', 'ModelManagementActivity']:
    source = path_of(name).read_text()
    listener_receiver = 'coordinator()!!.' if path_of(name).suffix == '.kt' else 'coordinator().'
    require_architecture(listener_receiver + 'addListener(' in source and listener_receiver + 'removeListener(' in source, 'architecture contract assertion')
    refresh_source = source
    if name == 'MainActivity':
        require_architecture('ActivityRefresh(this, { it.foreground }, MainActivity::refresh)' in source,
                             'MainActivity Kotlin refresh adapter must be wired')
        refresh_source = path_of('ActivityRefresh').read_text()
    require_architecture(('WeakReference<' in refresh_source or 'WeakReference(' in refresh_source) and
                         re.search(r'main\.post(?:Delayed)?\(this', refresh_source), 'architecture contract assertion')
require_architecture('TaskKind.INFERENCE' in path_of('ImeController').read_text(), 'architecture contract assertion')
require_architecture('TaskKind.MAINTENANCE' not in path_of('ImeController').read_text(), 'architecture contract assertion')
require_architecture(not (references(path_of('AppState').read_text()) & {'ModelReadiness', 'verified', 'setVerified'}), 'architecture contract assertion')
print('PASS R2 mechanism/policy/private-feature boundaries, direct lifecycle wiring and negative fixtures (lexical, not Android runtime)')

# R3: feature orchestration must not own JNI, JSON or graph assembly.
def require_adapter_contract(condition, diagnostic):
    if not condition:
        raise AssertionError(diagnostic)

def check_inference_caller(source):
    forbidden = references(source) & {'MainActivity', 'JniNativeTranscription', 'System', 'loadLibrary',
        'JSONObject', 'JSONArray', 'MessageDigest', 'ReportWriterImpl', 'AppGraph'}
    require_architecture(not forbidden, 'inference caller owns infrastructure: ' + str(forbidden))
    require_adapter_contract(adapter_constructions(source) == 0, 'inference caller must not construct adapter')

def adapter_constructions(source):
    # Narrow Java/Kotlin construction spelling; literals/comments cannot add or hide a call.
    code = IGNORED.sub(' ', source)
    return len(re.findall(r'\b(?:new\s+)?InferenceAdapter\s*\(', code))
for name in ['AsrOperation', 'ImeBackend', 'LiveRecordingSession']:
    check_inference_caller(path_of(name).read_text())
for fixture in ['MainActivity.invokeTranscribe();', 'AppGraph graph;', 'JSONObject r;',
                'MessageDigest digest;', 'System.loadLibrary("x");']:
    try: check_inference_caller(fixture)
    except AssertionError: pass
    else: raise AssertionError('R3 guard accepted forbidden fixture: ' + fixture)
for fixture in ['new InferenceAdapter(a,b,c,d);', 'val copy = InferenceAdapter(null, a, b, c)']:
    try: check_inference_caller(fixture)
    except AssertionError as failure:
        require_adapter_contract(str(failure) == 'inference caller must not construct adapter', 'wrong caller rejection')
    else: raise AssertionError('caller adapter construction accepted')
check_inference_caller('val injected: InferenceAdapter? = null // InferenceAdapter(a,b,c,d)\n')
graph_kotlin = path_of('AppGraph').suffix == '.kt'
ASSEMBLY = [
    ('new InferenceAdapter(logStore, access::requireResidentReady,', 'InferenceAdapter(logStore, access::requireResidentReady,'),
    ('null, bridge, new InferenceAdapter.Session()', 'null, checkedBridge, object : InferenceAdapter.Session'),
    ('inference, new AppReportWriter(opCtx)', 'inference, AppReportWriter(opCtx)'),
    ('logStore, logWorker, inference)', 'logStore, logWorker, imeBackend, liveSession, transcriptSettings)'),
    ('new ImeBackend(context, modelRepository, inference, modelAccess)', 'ImeBackend(opCtx, repository, inference, access, liveSession, transcriptOptions)'),
]
def check_assembly(source, kotlin):
    require_adapter_contract(adapter_constructions(source) == 1, 'graph must construct exactly one inference adapter')
    # Strip comments but preserve string arguments needed for the library wiring contract.
    code = IGNORED.sub(lambda match: ' ' if match.group().startswith(('//', '/*')) else match.group(), source)
    for java_form, kotlin_form in ASSEMBLY:
        required = kotlin_form if kotlin else java_form
        require_adapter_contract(code.count(required) == 1, 'graph assembly contract: ' + required)
check_assembly(graph, graph_kotlin)
for required in [pair[1 if graph_kotlin else 0] for pair in ASSEMBLY]:
    try: check_assembly(graph.replace(required, 'removedAssembly'), graph_kotlin)
    except AssertionError as failure:
        require_adapter_contract(str(failure).startswith(('graph assembly contract:', 'graph must construct exactly one')), 'wrong missing assembly rejection')
    else: raise AssertionError('assembly missing fixture accepted by actual checker')
for kotlin in [False, True]:
    valid = '\n'.join(pair[1 if kotlin else 0] for pair in ASSEMBLY)
    check_assembly(valid, kotlin)
    for bad in [valid.replace('InferenceAdapter(', 'RemovedAdapter(', 1),
                valid + ('\nval copy = InferenceAdapter(null, a, b, c)' if kotlin else '\nnew InferenceAdapter(null,a,b,c);')]:
        try: check_assembly(bad, kotlin)
        except AssertionError as failure:
            require_adapter_contract(str(failure) == 'graph must construct exactly one inference adapter', 'wrong duplicate/missing constructor rejection')
        else: raise AssertionError('assembly constructor missing/duplicate accepted')
    check_assembly(valid + '\n// InferenceAdapter(null,a,b,c)\nString note = "InferenceAdapter(a,b,c,d)";', kotlin)
require_architecture(('graph!!.imeBackend()' if path_of('AsrImeService').suffix == '.kt' else 'graph.imeBackend()') in path_of('AsrImeService').read_text(), 'architecture contract assertion')
main = references(path_of('MainActivity').read_text())
require_architecture(not main & {'native', 'transcribe', 'transcribeWithListener', 'invokeTranscribe', 'invokeTranscribeWithListener'}, 'architecture contract assertion')
jni = path_of('JniNativeTranscription').read_text()
require_architecture('implements NativeTranscription' in jni and 'loadLibrary' not in references(jni), 'architecture contract assertion')
require_architecture('if (listener == null) return transcribe(config, wav, language, cache);' in jni, 'architecture contract assertion')
require_architecture('return transcribeWithListener(config, wav, language, cache, listener);' in jni, 'architecture contract assertion')
operation = path_of('AsrOperation').read_text()
operation_kotlin = path_of('AsrOperation').suffix == '.kt'
require_architecture(operation.count('class AsrOperation @JvmOverloads constructor(' if operation_kotlin else 'public AsrOperation(') == 1, 'architecture contract assertion')
require_architecture(('AppRequestPolicy(reports, StateImpl())' if operation_kotlin else 'new AppRequestPolicy(reports, new StateImpl())') in operation, 'architecture contract assertion')
ordered_parts = (['reports!!.writeSuccess(ctx, r, wav, seconds, language, source)', 'ctx.inferenceReported = true', 'appState.setLastText(r.display)']
                 if operation_kotlin else ['reports.writeSuccess(ctx, r, wav, seconds, language, source);', 'ctx.inferenceReported = true;', 'appState.setLastText(r.display);'])
def check_report_order(text):
    # The App live branch has its own count-only terminal report, not the whole-WAV result.
    start = text.index('private fun runInference(' if operation_kotlin else 'private void runInference(')
    positions = [text.index(part, start) for part in ordered_parts]
    require_architecture(positions == sorted(positions), 'report before inferenceReported before text')
check_report_order(operation)
try:
    check_report_order(operation.replace(ordered_parts[0], ordered_parts[2], 1))
except (AssertionError, ValueError):
    pass
else:
    raise AssertionError('report order guard accepted missing writeSuccess')
print('PASS R3 graph/shared-adapter/JNI/report boundaries and negative fixtures (lexical, not runtime)')

# R6 allowed dependencies. Same checker is exercised against real source and
# negative fixtures; destination sets never compare a string against a tuple.
ALLOWED = {
    'task': set(), 'audio': set(), 'model': set(), 'platform': set(),
    'diagnostics': set(),
    'asr': {'audio', 'diagnostics'},
    'ime': {'asr', 'audio', 'diagnostics', 'model', 'platform', 'task'},
    'transcription': {'asr', 'audio', 'diagnostics', 'model', 'platform', 'task'},
    'modelmanagement': {'diagnostics', 'model', 'task'},
    'tts': {'model', 'task'},
    'root': {'asr', 'audio', 'diagnostics', 'ime', 'model', 'modelmanagement',
             'platform', 'task', 'transcription'},
}

def check_package(package, text, owner=None):
    if owner is not None:
        require_architecture(owner in PACKAGE_MAP and (PACKAGE_MAP[owner] or 'root') == package,
                             'trusted source owner/package mismatch')
    refs = references(text)
    # The sole new cross-edge is the pure finite backend/report value owner;
    # ASR must still not acquire catalog/repository/deployment authority.
    checked_refs = refs - {'InferenceBackend'} if package == 'asr' else refs
    # Only the trusted source-loop owner can use the pure IME geometry type.
    # Never grant the platform package access to other IME authority owners.
    if owner == 'ImePanelWindow' and package == 'platform':
        checked_refs = checked_refs - {'ImePanelGeometry'}
    # IME consumes only recording-local contracts, not App text/report/presentation authority.
    if owner == 'ImeController' and package == 'ime':
        checked_refs = checked_refs - {'LiveRecordingEvents', 'LiveParagraph'}
    if owner == 'ImeBackend' and package == 'ime':
        checked_refs = checked_refs - {'LiveRecordingEvents', 'LiveRecordingSession'}
    if package == 'root' and owner in {'MeloUi', 'AppGraph', 'ReadAloudUi', 'ModelManagementActivity'}:
        checked_refs = checked_refs - {'MeloApp', 'MeloReadAloud', 'SystemReadAloud', 'AndroidSpeechClient'}
        if owner == 'AppGraph': checked_refs = checked_refs - {'MeloRuntime'}
    destinations = {pkg_of(name) for name in checked_refs & PACKAGE_MAP.keys()}
    forbidden = destinations - {package} - ALLOWED[package]
    require_architecture(not forbidden, f'{package} forbidden dependencies: {sorted(forbidden)}')
    # Wildcard local imports hide class names from lexical edge analysis.
    require_architecture(not re.search(r'import\s+org\.llmasr\.minimal[\w.]*\.\*', text), 'architecture contract assertion')

def check_inventory(package_map):
    actual = list(ROOT_BASE.rglob('*.java')) + list(ROOT_BASE.rglob('*.kt'))
    require_architecture(len(actual) == len(package_map), 'architecture source inventory count mismatch')
    require_architecture({p.resolve() for p in actual} == {path_of(n, package_map).resolve() for n in package_map},
                         'architecture source inventory paths mismatch')

check_inventory(PACKAGE_MAP)
for name in PACKAGE_MAP:
    text = path_of(name).read_text()
    expected = 'org.llmasr.minimal' + ('.' + PACKAGE_MAP[name] if PACKAGE_MAP[name] else '')
    require_architecture(re.search(r'^package\s+' + re.escape(expected) + r'(?:;|\s*$)', text, re.M), 'architecture contract assertion')
    check_package(pkg_of(name), text, owner=name)

# Exercise the actual completeness guard with independent omitted map entries.
for omitted in ('ImePanelGeometry', 'ImePanelWindow'):
    missing = dict(PACKAGE_MAP)
    del missing[omitted]
    try:
        check_inventory(missing)
    except AssertionError as error:
        require_architecture(str(error) == 'architecture source inventory count mismatch',
                             'wrong omitted floating owner diagnostic')
    else:
        raise AssertionError('architecture inventory accepted omitted owner: ' + omitted)
    check_inventory(PACKAGE_MAP)
    print('PASS exact floating owner omission rejected/restored: ' + omitted)

require_architecture(PACKAGE_MAP['ImePanelGeometry'] == 'ime' and PACKAGE_MAP['ImePanelWindow'] == 'platform',
                     'floating owner package mapping mismatch')
require_architecture(ALLOWED['platform'] == set(), 'platform package exemption must remain empty')
check_package('platform', 'ImePanelGeometry geometry;', owner='ImePanelWindow')
check_package('platform', '/* ImeController */ String text="ImeBackend // ImeHistory"; ImePanelGeometry geometry;',
              owner='ImePanelWindow')
check_package('platform', '/* ImePanelWindow ImePanelGeometry */ String text="ImePanelWindow";', owner='ActivityWindow')
edge_negatives = [('platform', 'ImePanelGeometry geometry; ' + name + ' authority;', 'ImePanelWindow',
                   "platform forbidden dependencies: ['ime']") for name in ('ImeController', 'ImeBackend', 'ImeHistory')]
edge_negatives += [('platform', 'ImePanelGeometry geometry;', owner, "platform forbidden dependencies: ['ime']")
                   for owner in ('ActivityWindow', 'OperationContext', None)]
edge_negatives += [('platform', 'ImePanelGeometry geometry;', 'UnknownOwner', 'trusted source owner/package mismatch'),
                   ('ime', 'ImePanelGeometry geometry;', 'ImePanelWindow', 'trusted source owner/package mismatch'),
                   ('platform', 'ImePanelGeometry geometry;', 'ImeController', 'trusted source owner/package mismatch'),
                   ('platform', 'import org.llmasr.minimal.ime.*;', 'ImePanelWindow', 'architecture contract assertion'),
                   ('platform', '/* class ImePanelWindow */ ImePanelGeometry geometry;', None,
                    "platform forbidden dependencies: ['ime']"),
                   ('platform', 'String text="class ImePanelWindow //"; ImePanelGeometry geometry;', 'ActivityWindow',
                    "platform forbidden dependencies: ['ime']"),
                   ('platform', 'String text="http://safe"; ImeController authority;', 'ImePanelWindow',
                    "platform forbidden dependencies: ['ime']"),
                   ('ime', 'AppState state;', 'ImePanelGeometry', "ime forbidden dependencies: ['transcription']"),
                   ('ime', 'AppState state;', 'ImeController', "ime forbidden dependencies: ['transcription']"),
                   ('ime', 'AppReportWriter reports;', 'ImeBackend', "ime forbidden dependencies: ['transcription']"),
                   ('ime', 'AppGraph graph;', 'ImePanelGeometry', "ime forbidden dependencies: ['root']")]
for package, text, owner, diagnostic in edge_negatives:
    try:
        check_package(package, text, owner=owner)
    except AssertionError as error:
        require_architecture(str(error) == diagnostic, 'wrong exact floating edge rejection')
    else:
        raise AssertionError('architecture checker accepted forbidden floating edge: ' + repr((package, owner, text)))
    check_package('platform', 'ImePanelGeometry geometry;', owner='ImePanelWindow')
    print('PASS exact floating edge rejection/restored: ' + repr((package, owner, text)))
print('PASS floating adapter exact owner/type edge, package inventory and comment/literal spoof guards')

negatives = [('model', 'ModelManagementState'), ('ime', 'AppState'),
             ('task', 'ModelRepository'), ('task', 'InferenceAdapter'),
             ('platform', 'AppRequestPolicy'), ('diagnostics', 'ImeController')]
negatives += [(package, 'AppGraph') for package in ALLOWED if package != 'root']
negatives += [('ime', 'MeloApp'), ('asr', 'JniMeloSynthesis'), ('root', 'MeloApp'), ('tts', 'ImeController')]
# Newly registered model owners are subject to the same existing package edge policy.
negatives += [(package, name) for package in ('task', 'audio', 'platform', 'diagnostics', 'asr')
              for name in ('ModelPackagePolicy', 'ModelDeployment', 'ModelCatalog')]
for package, name in negatives:
    try:
        check_package(package, 'class Fixture { ' + name + ' forbidden; }')
    except AssertionError:
        pass
    else:
        raise AssertionError(f'actual package checker accepted {package} -> {name}')
check_package('model', '/* AppGraph */ String x="AppState"; ModelReports value;')
print(f'PASS R6 complete recursive package map, allowed edges and {len(negatives)} actual-checker negative fixtures (lexical)')
