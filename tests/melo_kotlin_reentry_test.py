#!/usr/bin/env python3
"""Actual controlled same-build-root recompile and fail-closed evidence retirement.

No native/vendor/model/key/media required. Each successful generation is a real
Kotlin compiler invocation; safe archive tests never accept stale class reuse.
"""
import argparse
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
SCRIPT = ROOT / 'scripts/melo_kotlin_compilation.py'
SPEC = importlib.util.spec_from_file_location('melo_reentry', SCRIPT)
M = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(M)


def require(ok, message):
    if not ok: raise AssertionError(message)


def suite(out):
    entry = (ROOT / 'scripts/build-native-artifact.sh').read_text()
    ordered = ['flock -x 9', '--lock-fd 9 --prepare-only', 'bash scripts/compile-jni-object.sh',
               '--lock-fd 9 --compile-only', 'scripts/generate-melo-jni-header.py']
    require([entry.index(seam) for seam in ordered] == sorted(entry.index(seam) for seam in ordered),
            'native entry must retire under actual build lock before recreating JNI inputs')
    out.mkdir(parents=True)
    (out/'inputs.json').write_text(json.dumps({str(p): M.sha(p) for p in
        (SCRIPT, ROOT/'scripts/build-native-artifact.sh', Path(__file__).resolve(), M.SOURCE)}, indent=2)+'\n')
    build = out / 'native-build'
    build.mkdir()
    lock = build / '.artifact-build.lock'
    fd = os.open(lock, os.O_CREAT | os.O_RDWR, 0o600)
    attempts = []
    def command(label, flags=(), expected=0, diagnostic=None):
        argv = [sys.executable, *(['-O'] if not __debug__ else []), '-B', str(SCRIPT), '--build', str(build), '--lock-fd', str(fd), *flags]
        result = subprocess.run(argv, pass_fds=(fd,), capture_output=True, timeout=150)
        (out / (label + '.stdout')).write_bytes(result.stdout)
        (out / (label + '.stderr')).write_bytes(result.stderr)
        attempts.append({'label':label,'argv':argv,'exit':result.returncode})
        require(result.returncode == expected, label + ' wrong exit: ' + result.stderr.decode())
        if diagnostic: require(diagnostic.encode() in result.stderr, label + ' wrong diagnostic')
    try:
        command('unowned', expected=1, diagnostic='actual original exclusive native build lock required')
        require(not (build / 'melo-kotlin-compilation').exists(), 'unowned call mutated build')
        fcntl.flock(fd, fcntl.LOCK_EX)
        command('first-prepare', ['--prepare-only'])
        command('first', ['--compile-only'])
        first = build / 'melo-kotlin-compilation'
        original = {str(p.relative_to(first)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in first.rglob('*') if p.is_file()}
        # A stale managed class causes compile-only refusal, never reuse/overwrite.
        command('stale-compile-only', ['--compile-only'], 1, 'fresh Kotlin JNI compile output required')
        header = build / 'jni-check/headers/prior-header.h'
        header.parent.mkdir(parents=True)
        header.write_text('prior JNI header evidence\n')
        command('second-prepare', ['--prepare-only'])
        command('second', ['--compile-only'])
        histories = list((build / '.melo-kotlin-history').iterdir())
        require(len(histories) == 1, 'second build must archive one exact prior generation')
        archived = histories[0] / 'melo-kotlin-compilation'
        require((histories[0]/'jni-check/headers/prior-header.h').read_text() == 'prior JNI header evidence\n',
                'prior JNI evidence must be archived before current class recreation')
        require(not header.exists(), 'previous JNI header remained a current input')
        require(all(hashlib.sha256((archived / p).read_bytes()).hexdigest() == h for p,h in original.items()),
                'old compiler success/failure evidence changed')
        current = json.loads((first / 'compilation.json').read_text())
        previous = json.loads((archived / 'compilation.json').read_text())
        require(current['exit'] == previous['exit'] == 0 and current['argv'] == previous['argv'],
                'same controlled build root must execute compiler twice')
        require((first / 'compilation.json').stat().st_ino != (archived / 'compilation.json').stat().st_ino,
                'receipt was reused instead of freshly generated')
        # Broken/partial generation from an interrupted failed attempt is retained,
        # not trusted as successful classes. No canonical source mutation involved.
        M.prepare_build(build, fd)
        invalid = out / 'Invalid.kt'
        invalid.write_text('package invalid\nfun broken(\n')
        canonical = M.SOURCE
        try:
            M.SOURCE = invalid
            try: M.compile_current(first, fd)
            except ValueError as error:
                require('controlled Kotlin JNI compiler failed' in str(error), 'not actual compiler failure setup')
            else: raise AssertionError('failed compiler fixture unexpectedly succeeded')
        finally: M.SOURCE = canonical
        failed_stderr = (first / 'compile.stderr').read_bytes()
        require(failed_stderr and not (first/'compilation.json').exists(), 'actual failed partial not retained')
        command('failed-partial-prepare', ['--prepare-only'])
        command('failed-partial-recovery', ['--compile-only'])
        require(any((h/'melo-kotlin-compilation/compile.stderr').is_file() and
                    (h/'melo-kotlin-compilation/compile.stderr').read_bytes() == failed_stderr
                    for h in (build/'.melo-kotlin-history').iterdir()), 'failed partial evidence lost')
        # Refuse symlink before any retirement. Exact external marker remains intact.
        marker = out / 'untouched'
        marker.write_text('outside\n')
        link = first / 'unexpected-link'
        link.symlink_to(marker)
        before = len(list((build / '.melo-kotlin-history').iterdir()))
        command('symlink', expected=1, diagnostic='native Kotlin evidence must be regular')
        require(link.is_symlink() and marker.read_text() == 'outside\n' and
                len(list((build/'.melo-kotlin-history').iterdir())) == before, 'symlink refusal changed evidence')
        link.unlink()  # Only this fixture-created link; never cleanup product evidence.
        jni_link = build / 'jni-check/linked-output'
        jni_link.symlink_to(marker)
        command('compile-only-jni-symlink', ['--compile-only'], 1,
                'native Kotlin evidence must be regular')
        require(jni_link.is_symlink() and marker.read_text() == 'outside\n', 'compile-only followed JNI symlink')
        jni_link.unlink()
        # Another reader inheriting the same lease keeps it after caller closes.
        reader = subprocess.Popen([sys.executable, '-c',
            'import os,sys;print("reader-ready",flush=True);sys.stdin.buffer.read(1)', str(fd)],
            pass_fds=(fd,), stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        try:
            require(reader.stdout.readline() == b'reader-ready\n', 'reader not ready')
            os.close(fd); fd = -1
            contender = os.open(lock, os.O_RDWR)
            try:
                try: fcntl.flock(contender, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError: pass
                else: raise AssertionError('active inherited reader lease lost')
                denied = subprocess.run([sys.executable, '-B', str(SCRIPT), '--build', str(build),
                    '--lock-fd', str(contender), '--prepare-only'], pass_fds=(contender,), capture_output=True, timeout=15)
                require(denied.returncode == 1 and b'actual original exclusive native build lock required' in denied.stderr,
                        'active reader allowed unowned evidence retirement')
                (out/'active-reader.stderr').write_bytes(denied.stderr)
            finally: os.close(contender)
        finally:
            reader.stdin.write(b'x'); reader.stdin.flush(); reader.stdin.close()
            require(reader.wait(timeout=10) == 0, 'reader did not terminate')
        fd = os.open(lock, os.O_RDWR)
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        M.verify_current(build/'jni-check/classes', first/'compilation.json', out/'final-replay')
        (out/'result.json').write_text(json.dumps({'schema':1,'attempts':attempts,'ordinary':__debug__,
            'same_build_root':str(build),'archives':len(list((build/'.melo-kotlin-history').iterdir())),
            'stale_symlink_unowned_active_reader_denied':True,'actual_compiler_passes':3},indent=2)+'\n')
        print('PASS actual same-root Kotlin compile twice; stale/symlink/unowned/active-reader denied; failed partial archived/recompiled')
    finally:
        if fd >= 0: os.close(fd)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--evidence-dir',type=Path,required=True)
    suite(p.parse_args().evidence_dir.absolute())
