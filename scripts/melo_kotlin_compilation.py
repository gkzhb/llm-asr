"""Controlled current Kotlin JNI compilation and independent replay verification.

A class hash receipt is not proof of source origin. Verification recompiles the
current canonical source with controlled current tools into a fresh empty tree
and compares the exact two class bytes, never the producer's claimed source SHA.
No Java mirror, model, Gradle dependency resolution or network is involved.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import tempfile
import time
import uuid
from native_build_lease import require as require_build_lock

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'android/app/src/org/llmasr/minimal/tts/JniMeloSynthesis.kt'
NAMES = {'org/llmasr/minimal/tts/JniMeloSynthesis.class',
         'org/llmasr/minimal/tts/JniMeloSynthesis$Companion.class'}


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def tools():
    home = Path(os.environ['KOTLIN_HOME'])
    java = Path(os.environ['JAVA_HOME'])
    if (not str(home).startswith('/nix/store/') or home.name.split('-', 1)[-1] != 'kotlin-2.0.21' or
            not str(java).startswith('/nix/store/') or 'openjdk-17.' not in java.name):
        raise ValueError('controlled Kotlin2.0.21/JDK17 Nix tools required')
    paths = [home / 'bin/kotlinc', home / 'bin/.kotlinc-wrapped', home / 'lib/kotlin-compiler.jar', home / 'lib/kotlin-stdlib.jar',
             home / 'lib/annotations-13.0.jar', java / 'bin/java']
    for name in ('bash', 'dirname', 'readlink', 'uname'):
        tool = Path(shutil.which(name) or '').resolve()
        if not str(tool).startswith('/nix/store/') or not tool.is_file():
            raise ValueError('controlled Nix compiler shell utility required: ' + name)
        paths.append(tool)
    return home, {str(p): sha(p) for p in paths}


def compile_current(output, lock_fd=None):
    if output.exists() or any(p.is_symlink() for p in (output, *output.parents)):
        raise ValueError('fresh Kotlin JNI compile output required')
    home, identities = tools()
    coreutils = Path(shutil.which('dirname') or '').resolve()
    if not str(coreutils).startswith('/nix/store/'):
        raise ValueError('controlled Nix coreutils required')
    tool_path = str(Path(os.environ['JAVA_HOME']) / 'bin') + ':' + str(home / 'bin') + ':' + str(coreutils.parent) + ':' + str(Path(shutil.which('bash')).resolve().parent)
    output.mkdir(parents=True)
    # Copy only the current canonical source into a fresh compile closure.
    source = output / 'source/JniMeloSynthesis.kt'
    source.parent.mkdir()
    source.write_bytes(SOURCE.read_bytes())
    classes = output / 'classes'
    argv = [str(home / 'bin/kotlinc'), '-jvm-target', '1.8', '-Xjvm-default=all', '-no-stdlib', '-no-reflect',
            '-classpath', str(home / 'lib/kotlin-stdlib.jar') + ':' + str(home / 'lib/annotations-13.0.jar'),
            '-d', str(classes), str(source)]
    started = time.monotonic()
    # Invoke the compiler script with a minimal fixed environment; JAVA_OPTS,
    # KOTLIN_OPTS, CLASSPATH and wrapper injection cannot affect compilation.
    result = subprocess.run(argv, capture_output=True, timeout=120,
                            pass_fds=() if lock_fd is None else (lock_fd,),
                            env={'JAVA_HOME': os.environ['JAVA_HOME'], 'KOTLIN_HOME': str(home),
                                 'PATH': tool_path, 'HOME': str(output), 'LANG': 'C.UTF-8'})
    (output / 'compile.stdout').write_bytes(result.stdout)
    (output / 'compile.stderr').write_bytes(result.stderr)
    if result.returncode != 0:
        raise ValueError('controlled Kotlin JNI compiler failed: ' + result.stderr.decode(errors='replace'))
    files = {str(p.relative_to(classes)): sha(p) for p in classes.rglob('*.class')}
    if set(files) != NAMES or source.read_bytes() != SOURCE.read_bytes():
        raise ValueError('controlled Kotlin JNI output/source inventory differs')
    record = {'schema': 1, 'argv': argv, 'exit': result.returncode, 'elapsed_seconds': time.monotonic() - started,
              'source_sha256': sha(SOURCE), 'tools': identities, 'classes': files,
              'stdout_sha256': sha(output / 'compile.stdout'), 'stderr_sha256': sha(output / 'compile.stderr'),
              'driver_sha256': sha(Path(__file__))}
    (output / 'compilation.json').write_text(json.dumps(record, indent=2) + '\n')
    return classes, record


def verify_current(classes, compilation, evidence, lock_fd=None):
    # Receipts are checked, but independent replay is the authority for source→class.
    record = json.loads(compilation.read_text())
    _, identities = tools()
    if record.get('exit') != 0 or record.get('source_sha256') != sha(SOURCE) or record.get('tools') != identities:
        raise ValueError('Kotlin JNI controlled compiler input/terminal differs')
    replay, actual = compile_current(evidence, lock_fd)
    for name in NAMES:
        path = classes / name
        if not path.is_file() or path.is_symlink() or path.read_bytes() != (replay / name).read_bytes():
            raise ValueError('Kotlin JNI current compiler replay differs: ' + name)
    if record.get('classes') != actual['classes'] or record.get('driver_sha256') != sha(Path(__file__)):
        raise ValueError('Kotlin JNI compilation receipt differs from independent replay')
    return actual



def regular_tree(path):
    """lstat recursion: no link traversal, special files, or best-effort cleanup."""
    attrs = path.lstat()
    if stat.S_ISDIR(attrs.st_mode):
        for child in sorted(path.iterdir()):
            regular_tree(child)
    elif not stat.S_ISREG(attrs.st_mode):
        raise ValueError('native Kotlin evidence must be regular, not symlink/special: ' + str(path))


def prepare_build(build, lock_fd):
    require_build_lock(build, lock_fd)
    # Precisely owned outputs only. Validate the entire set before any rename;
    # arbitrary native objects, artifacts, history and unrelated paths are untouched.
    paths = [build / name for name in ('melo-kotlin-compilation', 'jni-check')]
    present = [path for path in paths if os.path.lexists(path)]
    for path in present:
        if not path.is_dir() or path.is_symlink():
            raise ValueError('native Kotlin managed output must be regular directory: ' + str(path))
        regular_tree(path)
    if not present:
        return None
    history = build / '.melo-kotlin-history'
    if os.path.lexists(history) and (history.is_symlink() or not history.is_dir()):
        raise ValueError('native Kotlin history must be regular directory')
    history.mkdir(exist_ok=True)
    # Exclusive mkdir reserves a never-overwritten archive. No deletion and no
    # merging with an old success/failure receipt, including interrupted attempts.
    archive = history / uuid.uuid4().hex
    archive.mkdir()
    rows = {str(p.relative_to(build)): sha(p) for path in present for p in sorted(path.rglob('*')) if p.is_file()}
    record = {'schema': 1, 'paths': [p.name for p in present], 'files': rows}
    with (archive / 'retirement-start.json').open('x') as receipt:
        receipt.write(json.dumps({**record, 'state': 'retiring'}, indent=2) + '\n')
    for path in present:
        path.rename(archive / path.name)
    with (archive / 'retirement.json').open('x') as receipt:
        receipt.write(json.dumps({**record, 'state': 'retired'}, indent=2) + '\n')
    return archive


def produce(build, lock_fd):
    require_build_lock(build, lock_fd)
    # compile-only may follow a prepare + ASR phase, but never a linked or
    # special JNI output. Check before even starting the current compiler.
    jni = build / 'jni-check'
    if os.path.lexists(jni):
        if jni.is_symlink() or not jni.is_dir():
            raise ValueError('native Kotlin managed JNI output must be regular directory')
        regular_tree(jni)
    # Fresh even after a previous compiler or later native stage failed.
    classes, _ = compile_current(build / 'melo-kotlin-compilation', lock_fd)
    target = jni / 'classes'
    for name in NAMES:
        dest = target / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        if os.path.lexists(dest): raise ValueError('old Melo JNI class in current build')
        shutil.copyfile(classes / name, dest)


if __name__ == '__main__':
    import argparse
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--build', type=Path, required=True)
    p.add_argument('--lock-fd', type=int, required=True)
    modes = p.add_mutually_exclusive_group()
    modes.add_argument('--prepare-only', action='store_true')
    modes.add_argument('--compile-only', action='store_true')
    a = p.parse_args()
    # Do not resolve away a symlink before the ownership/path checks.
    build = a.build.absolute()
    if not a.compile_only:
        prepare_build(build, a.lock_fd)
    if not a.prepare_only:
        produce(build, a.lock_fd)
