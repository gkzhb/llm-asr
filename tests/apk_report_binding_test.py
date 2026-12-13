#!/usr/bin/env python3
"""Run the actual checker on isolated synthetic archive/report fixtures.
Metadata is deliberately fake: tests integrity binding, NOT signing or Android policy.
"""
from pathlib import Path
import hashlib
import json
import subprocess
import tempfile
import zipfile
import struct
import os
import sys

ROOT=Path(__file__).resolve().parents[1]
REPORTS=('permissions.txt','badging.txt','signature.txt','manifest-tree.txt','ime-method-tree.txt',
         'melo-engine-tree.txt','resources.txt','melo-entry-binding.json','native-link-provenance.json')
sys.path.insert(0, str(ROOT / 'scripts'))
import app_package_assets as assets

work=Path(tempfile.mkdtemp(prefix='apk-binding-',dir=os.environ.get('APP_APK_TEST_TMP', ROOT/'.work/model-review-fixes')))
(work/'dist').mkdir();(work/'reports/apk').mkdir(parents=True);(work/'reports/p0').mkdir(parents=True)
# Self-contained checker inputs: the host suite must also work before the first APK build.
# No production runtime/security clause is weakened to accommodate these fake reports.
manifest=(ROOT/'reports/p0/mnn-model-manifest.json').read_bytes()
(work/'reports/p0/mnn-model-manifest.json').write_bytes(manifest)
apk=work/'dist/qwen-asr-minimal-debug.apk'; reports=work/'reports/apk'
native=b'synthetic native fixture; never executed'
(work/'android/app/assets').mkdir(parents=True)
licenses = {name:(ROOT/'android/app/assets'/name).read_bytes() for name in ('KOTLIN-LICENSE.txt', 'KOTLIN-NOTICES.txt', 'COMPOSE-NOTICES.txt', assets.MIT)}
model = assets.read_model(ROOT, assets.load_baseline(ROOT))

for name, data in licenses.items(): (work/'android/app/assets'/name).write_bytes(data)
# Minimal synthetic class/string/type tables exercise ownership, not executable DEX.
def fixture_dex(include_runtime=True, only_runtime=False):
    descriptors = [b'Lkotlin/jvm/internal/Intrinsics;', b'Lorg/llmasr/minimal/audio/AsrText;',
        b'Lorg/llmasr/minimal/audio/PcmWave;', b'Lorg/llmasr/minimal/audio/RecordingControl;',
        b'Lorg/llmasr/minimal/asr/NativeResponse;']
    if only_runtime:
        descriptors = descriptors[:1]
    n = len(descriptors)
    strings_offset, types_offset, classes_offset = 112, 112 + n*4, 112 + n*8
    data = bytearray(classes_offset + n*32)
    data[:8] = b'dex\n035\0'
    struct.pack_into('<I', data, 40, 0x12345678)
    struct.pack_into('<II', data, 56, n, strings_offset)
    struct.pack_into('<II', data, 64, n, types_offset)
    struct.pack_into('<II', data, 96, n if include_runtime else n-1,
                     classes_offset if include_runtime else classes_offset+32)
    for i, descriptor in enumerate(descriptors):
        struct.pack_into('<I', data, strings_offset+i*4, len(data))
        struct.pack_into('<I', data, types_offset+i*4, i)
        struct.pack_into('<I', data, classes_offset+i*32, i)
        data.extend(bytes([len(descriptor)]) + descriptor + b'\0')
    return bytes(data)
dex = fixture_dex()
with zipfile.ZipFile(apk,'w') as z:
    for name,data in {'classes.dex':dex,'AndroidManifest.xml':b'fixture',
        'res/xml/method.xml':b'fixture','res/xml/melo_tts_engine.xml':b'synthetic binary xml','assets/model-manifest.json':manifest,
        'assets/'+assets.MODEL:model,
        'lib/arm64-v8a/libqwen_asr_jni.so':native,
        **{'assets/'+name:data for name,data in licenses.items()}}.items():z.writestr(name,data)
(reports/'native-link-provenance.json').write_text(json.dumps({'output_sha256':hashlib.sha256(native).hexdigest()}))
(reports/'permissions.txt').write_text("uses-permission: name='android.permission.RECORD_AUDIO'\n")
(reports/'badging.txt').write_text("package: name='org.llmasr.minimal' versionCode='36' versionName='0.36-debug'\nminSdkVersion:'29'\ntargetSdkVersion:'35'\nnative-code: 'arm64-v8a'\nprovides-component:'ime'\n")
(reports/'signature.txt').write_text('Verifies (synthetic fixture, not signature evidence)\n')
(reports/'manifest-tree.txt').write_text('''E: manifest
  A: package="org.llmasr.minimal"
  E: queries
    E: intent
      E: action
        A: android:name="android.intent.action.TTS_SERVICE"
  E: application
    E: uses-native-library
      A: android:name="libOpenCL.so"
      A: android:required=false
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
    E: service
      A: android:name="org.llmasr.minimal.AsrImeService"
      A: android:permission="android.permission.BIND_INPUT_METHOD"
      A: android:exported=true
      E: intent-filter
        A: android:name="android.view.InputMethod"
      E: meta-data
        A: android:name="android.view.im"
''')
sys.path.insert(0, str(ROOT / 'tests'))
from tts_provider_policy_test import TREE
with (reports/'manifest-tree.txt').open('a') as f:
    f.write(TREE[TREE.index('    E: service\n', TREE.index('    E: service\n') + 1):])
(reports/'ime-method-tree.txt').write_text('E: input-method\n  E: subtype\n    A: voice\n')
(reports/'melo-engine-tree.txt').write_text('E: tts-engine\n')
(reports/'resources.txt').write_text('Package name=org.llmasr.minimal id=7f\n  resource 0x7f010001 xml/melo_tts_engine\n    () (file) res/xml/melo_tts_engine.xml type=XML\n')
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def require(condition, diagnostic):
    if not condition: raise AssertionError(diagnostic)
# Propagate optimization to the shipped checker; the fixture's own assertions
# must also remain active under -O, independently of the child exit.
python = [sys.executable, '-B'] + ['-O'] * sys.flags.optimize
def bind():
    from tts_provider_policy import bind_entry
    bind_entry(apk,reports)
    result=subprocess.run([*python,str(ROOT/'scripts/apk_report_binding.py'),'--root',str(work)],capture_output=True,text=True,timeout=15)
    require(result.returncode==0,result.stderr)
    require(json.loads((reports/'apk-report-binding.json').read_text())=={'schema':1,'apk_sha256':sha(apk),'reports':{n:sha(reports/n) for n in REPORTS}},'exact synthetic report binding')
def run(name,pass_expected,marker=''):
    r=subprocess.run([*python,str(ROOT/'scripts/check-minimal-apk.py'),'--root',str(work)],capture_output=True,text=True,timeout=15)
    text=r.stdout+r.stderr;(work/(name+'.log')).write_text(text)
    require((r.returncode==0)==pass_expected and (not marker or marker in text),(name,r.returncode,text))
    print('PASS actual checker fixture',name,'exit',r.returncode)
bind();run('bound-fixture',True)

# Exercise the production temporary-root handoff, not only the manually staged
# standalone checker. A real child checker sees the archive and report bytes;
# signatures and other package inputs in this fixture are synthetic.
import importlib.util
spec=importlib.util.spec_from_file_location('agp_package_verifier',ROOT/'scripts/verify-gradle-apk.py')
verifier=importlib.util.module_from_spec(spec);spec.loader.exec_module(verifier)
notice=work/'android/app/assets/COMPOSE-NOTICES.txt'
source_pin=hashlib.sha256(licenses[notice.name]).hexdigest()
source_provenance=work/'native-fixture/artifact/native-link-provenance.json'
source_provenance.parent.mkdir(parents=True)
source_provenance.write_bytes((reports/source_provenance.name).read_bytes())
for label,contents,want in [('original',licenses[notice.name],None),('missing',None,'COMPOSE-NOTICES.txt'),('wrong-bytes',b'synthetic wrong notice','source pin mismatch')]:
    case=work/('prepared-'+label)
    case.mkdir()
    for name in REPORTS:
        if name!=source_provenance.name:
            (case/name).write_bytes((reports/name).read_bytes())
    if contents is None: notice.unlink()
    else: notice.write_bytes(contents)
    try:
        verifier.verify_legacy_binding(apk,case,source_provenance.parent.parent,
            [n for n in REPORTS if n!=source_provenance.name],
            {'files':{'android/app/assets/COMPOSE-NOTICES.txt':source_pin}},source_root=work)
    except (OSError,ValueError) as error:
        require(want is not None and want in str(error),(label,str(error)))
    else:
        require(want is None and (case/'apk-report-binding.json').is_file(),label)
    finally:
        notice.write_bytes(licenses[notice.name])
    print('PASS actual AGP temporary checker handoff',label)
# Keep report binding valid: each stale version field must fail the actual
# version oracle independently, not a detached-report or unrelated ZIP check.
badging=reports/'badging.txt';current_badging=badging.read_text()
for label, current, stale in [('version-code', "versionCode='36'", "versionCode='32'"),
                               ('version-name', "versionName='0.36-debug'", "versionName='0.32-debug'")]:
    require(current_badging.count(current)==1,'unique version fixture')
    badging.write_text(current_badging.replace(current,stale));bind()
    run(label,False,'AssertionError: '+current)
    badging.write_text(current_badging);bind()
run('version-restored',True)
library_tree=reports/'manifest-tree.txt';library_original=library_tree.read_text()
for label,bad in [('library-required',library_original.replace('android:required=false','android:required=true')),
                  ('library-name',library_original.replace('libOpenCL.so','libvulkan.so'))]:
    library_tree.write_text(bad);bind();run(label,False,'Optional OpenCL native-library policy mismatch')
    library_tree.write_text(library_original);bind()
run('library-restored',True)
# Exact editor attributes must not borrow a false/true token from another namespace.
editor_tree = library_tree.read_text()
for key, good, bad in [('exported', 'false', 'true'), ('excludeFromRecents', 'true', 'false'), ('enableOnBackInvokedCallback', 'true', 'false')]:
    start = editor_tree.index('      A: android:name="org.llmasr.minimal.ImeTextEditActivity"')
    prefix, own = editor_tree[:start], editor_tree[start:]
    marker = 'A: android:' + key + '=' + good
    require(own.count(marker) == 1, 'unique private editor attr')
    spoofed = prefix + own.replace(marker, 'A: android:' + key + '=' + bad + '\n      A: evil-android:' + key + '=' + good, 1)
    library_tree.write_text(spoofed);bind();run('editor-namespace-' + key,False,'Private editor')
    library_tree.write_text(editor_tree);bind()
library_tree.write_text(editor_tree.replace('@0x0103023d','@0x01030241'));bind();run('editor-fullscreen-theme',False,'Private editor modal theme mismatch')
library_tree.write_text(editor_tree.replace('android:taskAffinity(0x01010012)=""','android:taskAffinity(0x01010012)="org.llmasr.minimal"'));bind();run('editor-shared-task',False,'Private editor task affinity must be empty')
library_tree.write_text(editor_tree);bind();run('editor-policy-restored',True)
original=apk.read_bytes()
# Missing runtime must fail even when report binding is recomputed for that APK.
with zipfile.ZipFile(apk) as z: entries = {n:z.read(n) for n in z.namelist()}
model_name = 'assets/' + assets.MODEL
mit_name = 'assets/' + assets.MIT
for label, variant, diagnostic in (
    ('silero-missing', {k:v for k,v in entries.items() if k != model_name}, 'APK Silero model inventory mismatch'),
    ('silero-wrong-size', entries | {model_name: model[:-1]}, 'APK Silero model size/SHA-256 mismatch'),
    ('silero-wrong-hash', entries | {model_name: bytes([model[0] ^ 1]) + model[1:]}, 'APK Silero model size/SHA-256 mismatch'),
    ('silero-extra', entries | {'assets/other.mnn': b'fixture'}, 'APK Silero model inventory mismatch'),
    ('silero-mit', entries | {mit_name: licenses[assets.MIT][:-1]}, 'APK Silero MIT notice mismatch'),
    ('raw-weight', entries | {'assets/other.weight': b'fixture'}, 'manifest/package contract assertion'),
    ('old-sample', entries | {'assets/sample.wav': b'non-PCM sentinel'}, 'APK bundled sample.wav is forbidden'),
):
    with zipfile.ZipFile(apk, 'w') as z:
        for name, data in variant.items(): z.writestr(name, data)
    bind(); run(label, False, diagnostic)
apk.write_bytes(original); bind(); run('silero-restored', True)
with zipfile.ZipFile(apk, 'w') as z:
    for name, data in entries.items():
        z.writestr(name, fixture_dex(False) if name == 'classes.dex' else data)
bind();run('missing-kotlin-runtime',False,'Kotlin runtime/owner missing')
apk.write_bytes(original);bind()
# AGP debug splits owners across multiple DEX files. Actual definitions in
# secondary DEX must count; dangling references still never count.
with zipfile.ZipFile(apk, 'w') as z:
    for name, data in entries.items():
        z.writestr(name, fixture_dex(only_runtime=True) if name == 'classes.dex' else data)
    z.writestr('classes2.dex', fixture_dex(False))
bind();run('multidex-definitions',True)
with zipfile.ZipFile(apk, 'w') as z:
    for name, data in entries.items():
        z.writestr(name, fixture_dex(only_runtime=True) if name == 'classes.dex' else data)
bind();run('multidex-missing-owners',False,'Kotlin runtime/owner missing')
with zipfile.ZipFile(apk, 'w') as z:
    for name, data in entries.items(): z.writestr(name, data)
    z.writestr('classes2.dex', fixture_dex())
bind();run('multidex-duplicate-owners',False,'Duplicate class_def')
apk.write_bytes(original);bind()
with zipfile.ZipFile(apk,'a') as z:z.writestr('fixture-marker.txt',b'changed ZIP; metadata detached')
run('stale-apk',False,'APK report binding mismatch');apk.write_bytes(original)
# Entry absence, foreign package/ID and stale parsed XML must fail even if the
# joint report digest is refreshed. Producer semantic rejection is also required.
from tts_provider_policy import bind_entry
engine_original = (reports/'melo-engine-tree.txt').read_bytes()
resources_original = (reports/'resources.txt').read_bytes()
entry_binding_original = (reports/'melo-entry-binding.json').read_bytes()
variants = [
    ('engine-missing-entry', 'archive', None),
    ('engine-foreign-package', 'resources.txt', resources_original.replace(b'org.llmasr.minimal',b'foreign.package')),
    ('engine-wrong-id', 'resources.txt', resources_original.replace(b'0x7f010001',b'0x7f010002')),
    ('engine-wrong-root', 'melo-engine-tree.txt', b'E: input-method\n'),
    ('engine-old-reports', 'resources.txt', b'resource 0x7f010001 xml/melo_tts_engine\n'),
    ('engine-qualified-after', 'resources.txt', resources_original + b'    (land) (file) res/xml-land/other.xml type=XML\n'),
    ('engine-qualified-before', 'resources.txt', resources_original.replace(b'    () (file)', b'    (land) (file) res/xml-land/other.xml type=XML\n    () (file)')),
    ('engine-duplicate-default', 'resources.txt', resources_original + b'    () (file) res/xml/melo_tts_engine.xml type=XML\n'),
    ('engine-foreign-package-after', 'resources.txt', resources_original + b'Package name=foreign.package id=80\n'),
]
for label, kind, bad in variants:
    if kind == 'archive':
        with zipfile.ZipFile(apk,'w') as z:
            for n,data in entries.items():
                if n!='res/xml/melo_tts_engine.xml':z.writestr(n,data)
    else: (reports/kind).write_bytes(bad)
    try: bind_entry(apk,reports)
    except ValueError: pass
    else: raise AssertionError('entry producer admitted '+label)
    # Refresh only the outer hash binding; independent verifier must still fail.
    result=subprocess.run([*python,str(ROOT/'scripts/apk_report_binding.py'),'--root',str(work)],capture_output=True,text=True,timeout=15)
    require(result.returncode==0,result.stderr)
    run(label,False,'Melo TTS engine metadata resource missing' if kind == 'archive' else 'Melo TTS')
    # The real joint temporary checker handoff must reject the same refreshed
    # outer-binding reports; it may not hide qualifier overrides behind hashes.
    case = work / ('joint-' + label); case.mkdir()
    for name in REPORTS:
        if name != source_provenance.name: (case/name).write_bytes((reports/name).read_bytes())
    try:
        verifier.verify_legacy_binding(apk,case,source_provenance.parent.parent,
            [n for n in REPORTS if n!=source_provenance.name],
            {'files':{'android/app/assets/COMPOSE-NOTICES.txt':source_pin}},source_root=work)
    except subprocess.CalledProcessError: pass
    else: raise AssertionError('joint checker admitted '+label)
    apk.write_bytes(original);(reports/'resources.txt').write_bytes(resources_original)
    (reports/'melo-engine-tree.txt').write_bytes(engine_original)
    (reports/'melo-entry-binding.json').write_bytes(entry_binding_original)
    bind()
run('engine-restored',True)
for name in REPORTS:
    path=reports/name;original_report=path.read_bytes();path.write_bytes(original_report+b'\nmodified detached report\n')
    run('modified-'+name,False,'APK report hash mismatch');path.write_bytes(original_report)
binding=reports/'apk-report-binding.json';valid=json.loads(binding.read_text())
binding.write_text(json.dumps({**valid,'schema':0}));run('wrong-binding-schema',False,'Unknown APK report binding schema')
binding.unlink();run('missing-binding',False)
print('PASS archive/report binding rejects stale and every modified report; logs',work)
