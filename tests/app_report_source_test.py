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
# Independently approved canonical current source identity, NOT computed from the
# input at runtime. Historical fixture remains a separate provenance identity.
CURRENT_JNI = '5a10f51f2656cdcaf65b440217a0f72ea673ad76c7f4e9c8377ba719b58efc01'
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
    gpu = body(source, 'explicit GpuCall(')
    prepare = body(source, 'double prepare(')
    _, end = block_span(prepare, 'if (backend==1)')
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


def check_jni_semantics(source):
    code = executable(source)
    exports = re.findall(r'JNIEXPORT\s+\w+\s+JNICALL\s+' + PREFIX + r'(\w+)\s*\([^;{}]*\)\s*\{', code)
    expected = {'prepareNative', 'prepareBackendNative', 'enginePoisonedNative', 'executionReportNative',
                'releaseNative', 'transcribe', 'transcribeWithListener'}
    require(len(exports) == 7 and set(exports) == expected, 'JNI seven actual method definitions')
    transcribe = body(source, PREFIX + 'transcribeWithListener(JNIEnv* env')
    local = executable(transcribe)
    gpu = executable(body(transcribe, 'if (gpu) {\n            const auto loadBegin'))
    require(local.count('double load=0;') == 1, 'JNI resident load starts at zero')
    require(gpu.count('load=std::chrono::duration<double>(Clock::now()-loadBegin).count();') == 1,
            'JNI GPU measured request load')
    require(len(re.findall(r'\bload\s*=(?!=)', local)) == 2, 'JNI only default and GPU load assignments')
    require(local.count('result<<load<<') == 1, 'JNI serializes actual load')
    prepare = executable(body(source, 'double prepare('))
    require(prepare.count('EvictUnlessCommitted guard;') == 1 and local.count('EvictUnlessCommitted guard;') == 1,
            'JNI prepare/request eviction safeguards')
    require(local.count('resident->clearRequestState()') == 1, 'JNI resident request cleanup safeguard')
    release = executable(body(source, PREFIX + 'releaseNative('))
    require('healthy(); evict();' in release, 'JNI release eviction safeguard')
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
                                                METADATA + '            report.put("success", true);')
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
    cases = [('load-default', 'double load=0;', 'double load=1;', 'JNI resident load starts at zero'),
             ('load-measured', 'load=std::chrono::duration<double>(Clock::now()-loadBegin).count();',
              'load=0;', 'JNI GPU measured request load'),
             ('load-result', 'result<<load<<', 'result<<0.0<<', 'JNI serializes actual load'),
             ('cleanup', 'resident->clearRequestState()', 'resident->ignoredCleanup()', 'JNI resident request cleanup safeguard'),
             ('eviction', 'EvictUnlessCommitted guard;', '/*EvictUnlessCommitted guard;*/', 'JNI prepare/request eviction safeguards'),
             ('release', 'healthy(); evict();', 'healthy(); /*evict();*/', 'JNI release eviction safeguard'),
             ('prepare', 'return prepare(env,config,cache,0,listener);', 'return 0;', 'JNI prepare delegation: prepareNative')]
    for label, old, new, diagnostic in cases:
        require(old in cpp, 'JNI semantic mutation anchor: ' + label)
        rejected('semantics-' + label, check_jni_semantics, cpp.replace(old, new), diagnostic)
    signature = PREFIX + 'enginePoisonedNative(JNIEnv*,jclass)'
    rejected('semantics-export-missing', check_jni_semantics, cpp.replace(signature, signature.replace('enginePoisonedNative', 'wrongNative')),
             'JNI seven actual method definitions')
    forward = 'extern "C" JNIEXPORT jbyteArray JNICALL\n' + PREFIX + 'transcribeWithListener(JNIEnv*,jclass,jstring,jstring,jstring,jstring,jobject);'
    require(forward in cpp, 'JNI forward declaration fixture')
    check_jni_semantics(cpp + '\n' + forward)  # Another declaration is NOT an eighth definition.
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
