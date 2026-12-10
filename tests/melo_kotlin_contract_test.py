#!/usr/bin/env python3
"""Compile actual Kotlin request/import/store owners and run bounded host contracts.

Default route is model-free. --pack only admits the exact public fixed package;
this is not Android provider/playback or device evidence. Compiler/tool failure
is never a behavioral red. All child processes use the existing owned supervisor.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import sys

from mixed_compiler_lifecycle import run

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'android/app/src/org/llmasr/minimal'
FIXTURES = ROOT / 'tests/fixtures/melotts'
PACK_SHA = 'cb733dce2c54e21de9bb6576c4c8b58a69d28c71a13fee3bab1d54c8aa8d723a'


def require(value, message):
    if not value:
        raise AssertionError(message)


def suite(out, pack=None):
    require(out.is_absolute() and not out.exists() and not any(p.is_symlink() for p in (out, *out.parents)),
            'fresh non-symlink evidence directory required')
    out.mkdir(parents=True)
    production = [BASE / 'task/TaskCoordinator.kt'] + [BASE / ('tts/' + name + '.kt') for name in
                  ('MeloModelStore', 'MeloReadAloud', 'MeloImport', 'JniMeloSynthesis')]
    sources = production + [FIXTURES / (name + '.kt') for name in
                            ('MeloReadAloudTest', 'MeloImportTest', 'MeloModelStoreTest', 'MeloJniFailureTest',
                             'MeloImportStatusTest', 'MeloAndroidStorageTest')]
    driver_inputs = [Path(__file__).resolve(), ROOT / 'scripts/compile-jvm-sources.sh',
                     ROOT / 'tests/mixed_compiler_lifecycle.py', ROOT / 'tests/logs_activity_picker_test.py',
                     ROOT / 'tests/melo_jni_failure_stub.cpp']
    (out / 'inputs.json').write_text(json.dumps({str(p): hashlib.sha256(p.read_bytes()).hexdigest()
                                               for p in sources + driver_inputs}, indent=2) + '\n')
    classes = out / 'classes'
    compiled = run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, sources)],
                   out, 'compile', 270)
    require(compiled.returncode == 0, 'compile/tool failure NOT behavioral red\n' + compiled.stderr.decode(errors='replace'))
    cp = str(classes) + ':' + str(Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar')
    status_root = out / 'status-private'
    status_root.mkdir()
    status = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.MeloImportStatusTest', str(status_root)],
                 out, 'import-status', 45)
    require(status.returncode == 0 and b'PASS Melo import queued start' in status.stdout,
            'import stage/status contract failed\n' + status.stderr.decode(errors='replace'))
    jni_failure(out, cp)
    lifecycle = run(['java', '-Xmx256m', '-cp', cp, 'MeloReadAloudTest'], out, 'request', 45)
    require(lifecycle.returncode == 0 and b'MeloTTS request lifecycle contracts passed' in lifecycle.stdout,
            'request contract failed\n' + lifecycle.stderr.decode(errors='replace'))
    if pack is not None:
        require(pack.is_file() and not pack.is_symlink() and pack.stat().st_size == 104391473,
                'only exact public pack allowed')
        h = hashlib.sha256()
        with pack.open('rb') as stream:
            for block in iter(lambda: stream.read(65536), b''): h.update(block)
        require(h.hexdigest() == PACK_SHA, 'public pack digest differs')
        (out / 'public-pack.json').write_text(json.dumps({'path': str(pack), 'sha256': PACK_SHA}) + '\n')
        for owner, directory, marker in (
                ('MeloModelStoreTest', 'store-private', 'MeloTTS model store fixed-pack'),
                ('org.llmasr.minimal.tts.MeloImportTest', 'import-private', 'MeloTTS provider and publication eligibility'),
                ('org.llmasr.minimal.tts.MeloAndroidStorageTest', 'android-storage-private', 'PASS synthetic Android file-store denial')):
            private = out / directory
            private.mkdir()
            result = run(['java', '-Xmx256m', '-cp', cp, owner, str(pack), str(private)], out, directory, 90)
            require(result.returncode == 0 and marker.encode() in result.stdout,
                    'fixed-pack contract failed\n' + result.stderr.decode(errors='replace'))
    (out / 'result.json').write_text(json.dumps({'schema': 1, 'pack_tested': pack is not None,
                                                'device': 'NOT RUN', 'argv': sys.argv}, indent=2) + '\n')
    print('PASS current Kotlin Melo request' + ('/fixed-pack/store/provider contracts' if pack else ' contracts (model-free)'))


def jni_failure(out, cp):
    stub = ROOT / 'tests/melo_jni_failure_stub.cpp'
    home = Path(os.environ['JAVA_HOME'])
    compiler = os.environ.get('CXX', 'c++')
    for name, flags in (('stub', []), ('wrong-symbol', ['-DMELO_WRONG_SYMBOL'])):
        directory = out / name
        directory.mkdir()
        result = run([compiler, '-std=c++17', '-fPIC', '-shared', '-I' + str(home / 'include'),
                      '-I' + str(home / 'include/linux'), *flags, str(stub), '-o',
                      str(directory / 'libqwen_asr_jni.so')], out, name + '-compile', 60)
        require(result.returncode == 0, 'JNI fixture compile/tool failure NOT behavioral red')
    for name, directory, expected in (('jni-green', out / 'stub', 0),
                                      ('jni-missing', out / 'missing', 1),
                                      ('jni-wrong-symbol', out / 'wrong-symbol', 1)):
        result = run(['java', '-Xmx256m', '-Djava.library.path=' + str(directory), '-cp', cp,
                      'MeloJniFailureTest'], out, name, 45)
        require(result.returncode == expected, 'JNI witness route wrong exit: ' + name)
        if expected:
            require(b'java.lang.AssertionError: real JNI entry was not resolved: jvm-allocation' in result.stderr,
                    'not exact missing/wrong JNI behavioral red')
        else:
            require(all(('PASS JNI witness ' + trigger).encode() in result.stdout
                        for trigger in ('jvm-allocation', 'native-allocation')), 'two real JNI path witnesses required')
    print('PASS exception-only real JNI both paths; missing library/wrong symbol exact behavior red')


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--evidence-dir', required=True, type=Path)
    p.add_argument('--pack', type=Path)
    args = p.parse_args()
    suite(args.evidence_dir.absolute(), args.pack.absolute() if args.pack else None)


if __name__ == '__main__':
    main()
