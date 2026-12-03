"""Historical report-body preservation plus reviewed CPU/OpenCL source guards.
These are lexical source checks/self-mutants, NOT JSON, JNI or Android runtime
proofs. Factory scope/order checks are not runtime control-flow dominance proofs.
"""
from pathlib import Path
import hashlib
import json
import re

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / 'android/app/src/org/llmasr/minimal/transcription/AppReportWriter.java'
IGNORED = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*.*?\*/', re.S)
METADATA = '''            if(r.executionReport!=null) {
                report.put("requested_backend",r.executionReport.requested.id);
                report.put("actual_primary",r.executionReport.actualPrimary.id);
                report.put("audio_backend","cpu");
                report.put("execution_policy",r.executionReport.disposed?"oneshot-disposed":"resident");
            }
'''
FIELDS = (
    ('requested_backend', 'r.executionReport.requested.id'),
    ('actual_primary', 'r.executionReport.actualPrimary.id'),
    ('audio_backend', '"cpu"'),
    ('execution_policy', 'r.executionReport.disposed?"oneshot-disposed":"resident"'),
)
GUARD = 'llm_asr_graph::inspectDeployment(c);'
GPU_FACTORY = 'graph->engine=LLM_ASR_ENGINE_FACTORY(c);'
CPU_FACTORY = 'std::unique_ptr<Llm> fresh(LLM_ASR_ENGINE_FACTORY(c));'
PREFIX = 'Java_org_llmasr_minimal_asr_JniNativeTranscription_'
# Fixed canonical bridge source identity with the contextual request route.
# This lexical source snapshot is separate from native DSO admission.
CURRENT_JNI = 'abfa0dd179157af2dcadb4fe0a02ae553f1444e0775193cfa1d8dccdeb612742'
HISTORICAL_JNI = '707460652058aad84ee47f8f545525664de7987972e4d708780976a4d93da3de'


def require(ok, message):
    if not ok:
        raise AssertionError(message)


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def executable(source):
    """Mask comments AND strings, preserving every offset for literal checks."""
    return IGNORED.sub(lambda match: ' ' * len(match.group()), source)


def block_span(source, marker):
    code = executable(source)
    require(code.count(marker) == 1, 'source scope must be unique: ' + marker)
    start = code.find('{', code.index(marker))
    require(start >= 0, 'missing method body: ' + marker)
    depth = 0
    for at in range(start, len(code)):
        if code[at] == '{':
            depth += 1
        elif code[at] == '}':
            depth -= 1
            if depth == 0:
                return start, at + 1
    raise AssertionError('unclosed method: ' + marker)


def body(source, marker):
    start, end = block_span(source, marker)
    return source[start:end]


def executable_literal(source, literal):
    """An exact raw literal must also occupy executable (not comment) code."""
    return (source.count(literal) == 1 and
            executable(source)[source.index(literal):source.index(literal) + len(literal)] == executable(literal))


def historical_success(source):
    success = body(source, 'public void writeSuccess(')
    require(success.count(METADATA) <= 1, 'report execution metadata must be exact and unique')
    require(executable(success).count('if(r.executionReport!=null)') == 1,
            'report execution metadata guard')
    for key, value in FIELDS:
        literal = 'report.put("' + key + '",' + value + ');'
        require(executable_literal(success, literal), 'report execution metadata field: ' + key)
    require(source.count(METADATA) == 1 and success.count(METADATA) == 1,
            'report execution metadata must be exact and unique')
    require(executable_literal(success, METADATA), 'report execution metadata executable block')
    position = ('            report.put("generated_tokens", r.generatedTokens);\n' + METADATA +
                '            report.put("truncated",')
    require(position in success, 'report execution metadata position')
    return success.replace(METADATA, '', 1)  # ONLY the exact approved block.


def check(source):
    raw = (ROOT / 'tests/fixtures/app-report-pre-r3.json').read_text()
    require(digest(raw) == '82a2c8c1e38f7ca11bb66293a2771a96a7f0a9125dca3adb9693cae8873c099b',
            'historical report fixture identity')
    expected = json.loads(raw)
    require(len(expected) == 10, 'historical report method inventory')
    success = historical_success(source)
    for marker, sha in expected.items():
        actual = success if marker == 'public void writeSuccess(' else body(source, marker)
        require(digest(actual) == sha, 'pre-R3 report body changed: ' + marker)


def factory_scopes(source):
    gpu = body(source, 'void createGpuResident(')
    prepare = body(source, 'double prepare(')
    _, end = block_span(prepare, 'if (backend==1) {')
    # Bind the CPU branch to the actual backend==1 else, not a different scope.
    tail = prepare[end:]
    require(executable(tail).lstrip().startswith('else {'), 'JNI CPU prepare else scope')
    cpu = body(tail, 'else')
    return [('gpu', gpu, GPU_FACTORY), ('cpu', cpu, CPU_FACTORY)]


def check_graph_admission(source):
    # Includes need string spelling, but commented/string-decoy include lines
    # cannot count: '#' must remain executable at the matched source offset.
    code = executable(source)
    includes = [m for m in re.finditer(r'^\s*#include "model_graph_policy.h"\s*$', source, re.M)
                if code[m.start():m.end()].lstrip().startswith('#include')]
    require(len(includes) == 1, 'JNI graph policy include must be unique and present')
    for name, scope, factory in factory_scopes(source):
        local = executable(scope)
        require(local.count(GUARD) == 1, 'JNI ' + name + ' admission guard count')
        require(local.count(factory) == 1, 'JNI ' + name + ' factory count')
        require(local.index(GUARD) < local.index(factory), 'JNI ' + name + ' admission before factory')
    require(code.count(GUARD) == 2, 'JNI total admission guard count')
    calls = re.findall(r'\bLLM_ASR_ENGINE_FACTORY\s*\(\s*c\s*\)', code)
    require(len(calls) == 2, 'JNI total factory call count')


def canonical_jni(source):
    for src, dst in ((PREFIX, 'Java_org_llmasr_minimal_JniNativeTranscription_'),
                     ('Java_org_llmasr_minimal_JniNativeTranscription_', 'Java_org_llmasr_minimal_MainActivity_')):
        source = source.replace(src, dst)
    return source


def check_jni_identity(source):
    raw = (ROOT / 'tests/fixtures/jni-pre-r3.sha256').read_text()
    require(digest(raw) == 'c8fdde2886ffecf85f56a99eb3dcdddfd07746ae00095e756b2fc8e922bd9bc6'
            and raw.strip() == HISTORICAL_JNI, 'historical JNI fixture identity')
    require(digest(canonical_jni(source)) == CURRENT_JNI, 'current explained residency JNI source pin differs')


def ordered(code, parts, diagnostic):
    positions = []
    for part in parts:
        require(code.count(part) == 1, diagnostic)
        positions.append(code.index(part))
    require(positions == sorted(positions), diagnostic)


def check_jni_semantics(source):
    code = executable(source)
    exports = re.findall(r'JNIEXPORT\s+\w+\s+JNICALL\s+' + PREFIX + r'(\w+)\s*\([^;{}]*\)\s*\{', code)
    expected = {'prepareNative', 'prepareBackendNative', 'enginePoisonedNative', 'executionReportNative',
                'releaseNative', 'transcribe', 'transcribeWithListener', 'transcribeWithContext',
                'observeSileroNative', 'openSileroNative', 'stepSileroNative', 'closeSileroNative'}
    require(len(exports) == len(expected) and set(exports) == expected, 'JNI twelve actual method definitions')
    for method, arguments in [('transcribe', 'nullptr,nullptr'), ('transcribeWithListener', 'nullptr,listener'),
                              ('transcribeWithContext', 'hotwordContext,listener')]:
        require('return runTranscription(env,config,wav,language,cache,' + arguments + ');'
                in executable(body(source, PREFIX + method + '(JNIEnv* env')), 'JNI transcription delegation: ' + method)
    transcribe = body(source, 'jbyteArray runTranscription(')
    local = executable(transcribe)
    require(local.count('const double load=0;') == 1, 'JNI resident load starts at zero')
    require(not re.search(r'(?<![\w])load\s*=(?!=)', local.replace('const double load=0;', '')),
            'JNI warm request must not assign measured load')
    require(all(token not in local for token in ('createGpuResident(', 'LLM_ASR_ENGINE_FACTORY(', '->load(',
            'PHASE_MODEL_LOAD_STARTED', 'PHASE_MODEL_LOAD_COMPLETED')), 'JNI warm request must not reload or publish load phases')
    require(local.count('result<<load<<') == 1, 'JNI serializes actual load')
    require(local.count('resident->clearRequestState()') == 1, 'JNI resident request cleanup safeguard')
    completion = body(transcribe, 'if (completion==Llm::AsrCompletion::UNCONFIRMED)')
    ordered(executable(completion), ['gpu_resident->quarantine();', 'throw std::runtime_error(POISON_FAILURE);'],
            'JNI unknown completion must quarantine before failure')
    ordered(local, ['ctx->status!=LlmStatus::NORMAL_FINISHED', 'LLM_ASR_COMPLETE_REQUEST(engine)',
                   'if (completion==Llm::AsrCompletion::UNCONFIRMED)',
                   'if (completion!=Llm::AsrCompletion::COMPLETE)', 'clearGpuEnvelope(*gpu_resident);',
                   'auto out=bytes(env,result.str());', 'if (!out || env->ExceptionCheck()) return nullptr;',
                   'last_report=gpu?GPU_REPORT:CPU_REPORT; guard.committed=true;'],
            'JNI completion and result publication order')
    prepare = body(source, 'double prepare(')
    prep = executable(prepare)
    gpu = executable(body(prepare, 'if (backend==1) {'))
    ordered(gpu, ['createGpuResident(c,tmp);', 'engine->load()', 'freshState(engine); gpuPrimary(engine);',
                  'LLM_ASR_COMPLETE_WORK(engine)', 'last_report=GPU_REPORT;'], 'JNI GPU prepare load and completion order')
    require('std::chrono::duration<double>(Clock::now()-begin).count()' in prep,
            'JNI preparation timing remains measured')
    report = executable(body(source, PREFIX + 'executionReportNative('))
    for name, scope in [('prepare', prep), ('request', local), ('report', report)]:
        require(scope.count('EvictUnlessCommitted guard;') == 1, 'JNI ' + name + ' eviction safeguard')
        ordered(scope, ['healthy(); requireGpuWorker();', 'EvictUnlessCommitted guard;'],
                'JNI ' + name + ' worker guard before eviction scope')
    ordered(report, ['EvictUnlessCommitted guard;', 'if (env->ExceptionCheck()) return nullptr;',
                     'if (!last_report)', 'auto out=bytes(env,last_report);',
                     'if (!out || env->ExceptionCheck()) return nullptr;', 'guard.committed=true;', 'return out;'],
            'JNI report fail-closed publication order')
    release = executable(body(source, PREFIX + 'releaseNative('))
    require('healthy(); requireGpuWorker(); requireNoSilero(); evict(); healthy();' in release, 'JNI release worker and eviction safeguard')
    worker = body(source, 'void requireGpuWorker() {')
    require('gpu_resident && gpu_resident->worker != std::this_thread::get_id()' in executable(worker)
            and executable_literal(worker, 'throw std::runtime_error("OpenCL owner worker mismatch");'),
            'JNI actual worker identity guard')
    quarantine = executable(body(source, 'void RequestGraph::quarantine()'))
    ordered(quarantine, ['engine_poisoned.store(true);', 'last_report=nullptr;', 'gpu_resident=nullptr;',
                         'quarantined_graph=this;'], 'JNI sticky full graph quarantine publication')
    require('if (engine_poisoned.load()) throw std::runtime_error(POISON_FAILURE);' in executable(body(source, 'void healthy()')),
            'JNI poison must reject later admission')
    require('return engine_poisoned.load()?JNI_TRUE:JNI_FALSE;' in executable(body(source, PREFIX + 'enginePoisonedNative(')),
            'JNI poison query is truthful')
    byte_code = executable(body(source, 'jbyteArray bytes('))
    ordered(byte_code, ['env->NewByteArray(', 'if (!out || env->ExceptionCheck()) return nullptr;',
                        'env->SetByteArrayRegion(', 'if (env->ExceptionCheck())', 'env->DeleteLocalRef(out);', 'return out;'],
            'JNI byte allocation and pending exception safeguards')
    for name, literal in [('CPU_REPORT', 'v1 cpu cpu cpu resident 0'), ('GPU_REPORT', 'v1 opencl opencl cpu resident 0')]:
        require(executable_literal(source, 'constexpr const char* ' + name + '="' + literal + '";'),
                'JNI strict resident report metadata: ' + name)
    for method, call in [('prepareNative', 'return prepare(env,config,cache,0,listener);'),
                         ('prepareBackendNative', 'return prepare(env,config,cache,backend,listener);')]:
        require(call in executable(body(source, PREFIX + method + '(')), 'JNI prepare delegation: ' + method)


def rejected(label, predicate, mutant, diagnostic):
    try:
        predicate(mutant)
    except AssertionError as error:
        require(str(error) == diagnostic, 'wrong source rejection ' + label + ': ' + str(error))
    else:
        raise AssertionError('source guard accepted mutation: ' + label)
    print('SOURCE_CASE ' + json.dumps({'case': label, 'diagnostic': diagnostic, 'result': 'REJECTED'}, sort_keys=True))


def report_negatives(report):
    # Preserve the original eight mutations and their exact historical targets.
    cases = [('1024 * 1024', '2 * 1024 * 1024', 'private static byte[] readSmall('),
             ('report.toString(2)', 'report.toString()', 'private void saveReport('),
             ('System.currentTimeMillis()', '0', 'private void saveReport('),
             ('String.valueOf(cause)', 'cause.getMessage()', 'private JSONObject failureReport('),
             ('"truncated", false', '"truncated", true', 'public void writeSuccess('),
             ('"Cannot save result"', '"different error"', 'private void saveReport('),
             ('"last-result-"', '"different-"', 'private void saveReport('),
             ('r.inferenceSeconds / seconds', '0', 'public void writeSuccess(')]
    for index, (old, new, marker) in enumerate(cases):
        require(old in report, 'original report mutation anchor: ' + old)
        diagnostic = 'pre-R3 report body changed: ' + marker
        rejected('report-old-' + str(index), check, report.replace(old, new), diagnostic)
    guard_error = 'report execution metadata guard'
    for label, changed, diagnostic in [
        ('missing', '', guard_error),
        ('duplicate', METADATA + METADATA, 'report execution metadata must be exact and unique'),
        ('comment', '/*' + METADATA + '*/', guard_error),
        ('guard', METADATA.replace('!=null', '==null'), guard_error),
    ]:
        rejected('metadata-' + label, check, report.replace(METADATA, changed), diagnostic)
    moved = report.replace(METADATA, '').replace('            report.put("success", true);',
                                                METADATA + '            report.put("success", true);', 1)
    rejected('metadata-moved', check, moved, 'report execution metadata position')
    for key, value in FIELDS:
        for label, old, new in [('key', '"' + key + '"', '"wrong_' + key + '"'),
                                ('value', value, 'false')]:
            changed = METADATA.replace(old, new)
            require(changed != METADATA, 'metadata mutant anchor')
            rejected('metadata-' + key + '-' + label, check, report.replace(METADATA, changed),
                     'report execution metadata field: ' + key)


def admission_negatives(cpp):
    # Every mutant invokes the targeted route predicate WITHOUT the whole pin.
    for name, scope, factory in factory_scopes(cpp):
        variants = [('missing', scope.replace(GUARD, ''), 'admission guard count'),
                    ('comment', scope.replace(GUARD, '/*' + GUARD + '*/'), 'admission guard count'),
                    ('string', scope.replace(GUARD, json.dumps(GUARD) + ';'), 'admission guard count'),
                    ('duplicate', scope.replace(GUARD, GUARD + GUARD), 'admission guard count'),
                    ('reordered', scope.replace(GUARD, '').replace(factory, factory + GUARD), 'admission before factory'),
                    ('factory-missing', scope.replace(factory, ''), 'factory count'),
                    ('factory-duplicate', scope.replace(factory, factory + factory), 'factory count')]
        for label, changed, reason in variants:
            require(cpp.count(scope) == 1, 'unique route mutation scope')
            rejected('admission-' + name + '-' + label, check_graph_admission, cpp.replace(scope, changed),
                     'JNI ' + name + ' ' + reason)
        # Keep the total guard count at two, but move this path's guard to the
        # other factory scope: global counts alone must not accept this case.
        other = next(s for n, s, _ in factory_scopes(cpp) if n != name)
        crossed = cpp.replace(scope, scope.replace(GUARD, '')).replace(other, other.replace(GUARD, GUARD + GUARD))
        rejected('admission-' + name + '-crossscope', check_graph_admission, crossed,
                 'JNI gpu admission guard count')
    for label, changed, diagnostic in [
        ('include-missing', cpp.replace('#include "model_graph_policy.h"', ''), 'JNI graph policy include must be unique and present'),
        ('include-comment', cpp.replace('#include "model_graph_policy.h"', '// #include "model_graph_policy.h"'), 'JNI graph policy include must be unique and present'),
        ('extra-guard', cpp + '\n' + GUARD, 'JNI total admission guard count'),
        ('extra-factory', cpp + '\nLLM_ASR_ENGINE_FACTORY(c);', 'JNI total factory call count'),
    ]:
        rejected('admission-' + label, check_graph_admission, changed, diagnostic)


def semantic_negatives(cpp):
    # Target predicates run WITHOUT current whole-file identity pin. Mutations
    # are lexical source tests, never represented as compiled runtime behavior.
    cases = [
        ('load-default', 'const double load=0;', 'const double load=1;', 'JNI resident load starts at zero'),
        ('load-measured', 'const double load=0;', 'const double load=0; load=2;', 'JNI warm request must not assign measured load'),
        ('warm-reload', 'const double load=0;', 'const double load=0; createGpuResident(c,tmp);', 'JNI warm request must not reload or publish load phases'),
        ('warm-load-phase', 'const double load=0;', 'const double load=0; notifier.phase(PHASE_MODEL_LOAD_STARTED);', 'JNI warm request must not reload or publish load phases'),
        ('load-result', 'result<<load<<', 'result<<0.0<<', 'JNI serializes actual load'),
        ('cleanup', 'resident->clearRequestState()', 'resident->ignoredCleanup()', 'JNI resident request cleanup safeguard'),
        ('complete-work', 'if (!LLM_ASR_COMPLETE_WORK(engine))', 'if (!wrongWork(engine))', 'JNI GPU prepare load and completion order'),
        ('prepare-primary', 'freshState(engine); gpuPrimary(engine);', 'freshState(engine);', 'JNI GPU prepare load and completion order'),
        ('completion', 'LLM_ASR_COMPLETE_REQUEST(engine)', 'wrongCompletion(engine)', 'JNI completion and result publication order'),
        ('completion-after-clear', 'clearGpuEnvelope(*gpu_resident);', 'clearGpuEnvelope(*gpu_resident); LLM_ASR_COMPLETE_REQUEST(engine);', 'JNI completion and result publication order'),
        ('unknown-quarantine', 'gpu_resident->quarantine(); throw std::runtime_error(POISON_FAILURE);', 'throw std::runtime_error(POISON_FAILURE);', 'JNI unknown completion must quarantine before failure'),
        ('release', 'healthy(); requireGpuWorker(); requireNoSilero(); evict(); healthy();', 'healthy(); requireGpuWorker(); requireNoSilero(); /*evict();*/ healthy();', 'JNI release worker and eviction safeguard'),
        ('worker-identity', 'gpu_resident->worker != std::this_thread::get_id()', 'gpu_resident->worker == std::this_thread::get_id()', 'JNI actual worker identity guard'),
        ('prepare-timing', 'std::chrono::duration<double>(Clock::now()-begin).count()', '0.0', 'JNI preparation timing remains measured'),
        ('later-poison', 'if (engine_poisoned.load()) throw std::runtime_error(POISON_FAILURE);', 'if (false) throw std::runtime_error(POISON_FAILURE);', 'JNI poison must reject later admission'),
        ('poison-query', 'return engine_poisoned.load()?JNI_TRUE:JNI_FALSE;', 'return JNI_FALSE;', 'JNI poison query is truthful'),
        ('quarantine-report', 'last_report=nullptr;\n    gpu_resident=nullptr;', 'gpu_resident=nullptr;', 'JNI sticky full graph quarantine publication'),
        ('byte-pending', 'if (!out || env->ExceptionCheck()) return nullptr;', 'if (!out) return nullptr;', 'JNI completion and result publication order'),
        ('CPU-report', 'v1 cpu cpu cpu resident 0', 'v1 cpu cpu cpu oneshot 1', 'JNI strict resident report metadata: CPU_REPORT'),
        ('GPU-report', 'v1 opencl opencl cpu resident 0', 'v1 opencl opencl cpu oneshot 1', 'JNI strict resident report metadata: GPU_REPORT'),
        ('prepare', 'return prepare(env,config,cache,0,listener);', 'return 0;', 'JNI prepare delegation: prepareNative')]
    for label, old, new, diagnostic in cases:
        require(old in cpp, 'JNI semantic mutation anchor: ' + label)
        rejected('semantics-' + label, check_jni_semantics, cpp.replace(old, new), diagnostic)
    scopes = [('prepare', 'double prepare('), ('request', 'jbyteArray runTranscription('),
              ('report', PREFIX + 'executionReportNative(')]
    for name, marker in scopes:
        scope = body(cpp, marker)
        for label, old, new, diagnostic in [
            ('eviction', 'EvictUnlessCommitted guard;', '/*EvictUnlessCommitted guard;*/', 'JNI ' + name + ' eviction safeguard'),
            ('worker', 'requireGpuWorker();', '/*requireGpuWorker();*/', 'JNI ' + name + ' worker guard before eviction scope')]:
            require(scope.count(old) == 1, 'JNI scoped semantic anchor: ' + name + label)
            rejected('semantics-' + name + '-' + label, check_jni_semantics, cpp.replace(scope, scope.replace(old, new)), diagnostic)
    scope = body(cpp, 'void requireGpuWorker() {')
    throwing = 'throw std::runtime_error("OpenCL owner worker mismatch");'
    require(scope.count(throwing) == 1 and cpp.count(scope) == 1, 'JNI scoped worker throw mutation anchor')
    rejected('semantics-worker-throw-comment', check_jni_semantics,
             cpp.replace(scope, scope.replace(throwing, '/*' + throwing + '*/;')),
             'JNI actual worker identity guard')
    scope = body(cpp, 'jbyteArray bytes(')
    rejected('semantics-byte-pending-scope', check_jni_semantics,
             cpp.replace(scope, scope.replace('if (!out || env->ExceptionCheck()) return nullptr;', 'if (!out) return nullptr;')),
             'JNI byte allocation and pending exception safeguards')
    for name, literal in [('CPU_REPORT', 'v1 cpu cpu cpu resident 0'), ('GPU_REPORT', 'v1 opencl opencl cpu resident 0')]:
        declaration = 'constexpr const char* ' + name + '="' + literal + '";'
        rejected('semantics-' + name + '-comment', check_jni_semantics,
                 cpp.replace(declaration, '/*' + declaration + '*/'), 'JNI strict resident report metadata: ' + name)
    scope = body(cpp, PREFIX + 'executionReportNative(')
    for label, changed in [('early-commit', scope.replace('EvictUnlessCommitted guard;', 'EvictUnlessCommitted guard; guard.committed=true;')),
                            ('allocation-check', scope.replace('if (!out || env->ExceptionCheck()) return nullptr;', 'if (!out) return nullptr;'))]:
        rejected('semantics-report-' + label, check_jni_semantics, cpp.replace(scope, changed), 'JNI report fail-closed publication order')
    signature = PREFIX + 'enginePoisonedNative(JNIEnv*,jclass)'
    rejected('semantics-export-missing', check_jni_semantics, cpp.replace(signature, signature.replace('enginePoisonedNative', 'wrongNative')),
             'JNI twelve actual method definitions')
    legacy = 'return runTranscription(env,config,wav,language,cache,nullptr,listener);'
    rejected('semantics-legacy-wrong-delegation', check_jni_semantics, cpp.replace(legacy, legacy.replace('nullptr,listener', 'nullptr,nullptr')),
             'JNI transcription delegation: transcribeWithListener')
    forward = 'extern "C" JNIEXPORT jbyteArray JNICALL\n' + PREFIX + 'transcribeWithListener(JNIEnv*,jclass,jstring,jstring,jstring,jstring,jobject);'
    check_jni_semantics(cpp + '\n' + forward)
    print('SOURCE_CASE ' + json.dumps({'case': 'semantics-forward-not-definition', 'result': 'ACCEPTED'}))


def main():
    report = JAVA.read_text()
    cpp = (ROOT / 'native/apk/asr_jni.cpp').read_text()
    check(report)
    require('implements AppRequestPolicy.Reports' in executable(report), 'report policy implementation')
    for method, call in [('writePending', 'pendingReport()'), ('writeTerminal', 'modelOperationReport()'),
                         ('writeFailure', 'failureReport(cause)'), ('writeCancel', 'cancelReport()')]:
        require(body(report, 'public void ' + method + '(') == '{ saveReport(ctx, ' + call + '); }',
                'report delegation: ' + method)
    check_graph_admission(cpp)
    check_jni_semantics(cpp)
    check_jni_identity(cpp)
    report_negatives(report)
    admission_negatives(cpp)
    semantic_negatives(cpp)
    rejected('JNI-current-pin', check_jni_identity, cpp + '\n', 'current explained residency JNI source pin differs')
    require(JAVA.read_text() == report and (ROOT / 'native/apk/asr_jni.cpp').read_text() == cpp,
            'source restoration unchanged')
    print('PASS 10 historical report bodies + 8 old negatives + metadata/admission/semantic cases; '
          'reviewed current JNI pin and historical fixture preserved (source only, NOT runtime)')


if __name__ == '__main__':
    main()
