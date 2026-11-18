#!/usr/bin/env python3
"""Offline native source preparation from pinned archives; never use old objects."""
import argparse
import fcntl
import hashlib
import json
import os
import stat
from pathlib import Path, PurePosixPath
import subprocess
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
ARCHIVES = {
    'mnn': ('mnn.tar.gz', '4bfeaff68193a58f097d1d549a9b31f5ef588ba796c9768990e0afd0b439c59d'),
    'kleidiai': ('kleidiai-v1.16.0.tar.gz', '57b0a95c559ec6a4b1460bc742af600bfb6cdff8dc39154b376c25347d7b0891'),
}
PATCHES = ['mnn-p0.patch', 'mnn-whisper-periodic-hann.patch', 'mnn-asr-boundary-positions.patch',
           'mnn-asr-request-cleanup.patch', 'mnn-asr-primary-runtime.patch',
           'mnn-asr-opencl-isolation.patch']


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def safe_path(path):
    if '..' in path.parts:
        raise ValueError('Parent traversal forbidden')
    for item in [path, *path.parents]:
        if item.is_symlink():
            raise ValueError('Symlink path forbidden: ' + str(item))


def inventory(directory):
    safe_path(directory)
    if not directory.is_dir():
        raise ValueError('Prepared source directory missing')
    result = {}
    for path in sorted(directory.rglob('*')):
        if path.is_symlink():
            raise ValueError('Source symlink forbidden')
        if path.is_file():
            result[str(path.relative_to(directory))] = sha(path)
        elif not path.is_dir():
            raise ValueError('Source special file forbidden')
    return result


def tree_sha(files):
    return hashlib.sha256(json.dumps(files, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def locked_trees(trees):
    lock = json.loads((ROOT / 'native/source-lock.json').read_text())
    if {name: tree_sha(files) for name, files in trees.items()} != lock['tree_sha256']:
        raise ValueError('Prepared tree differs from committed source lock')


def extract(archive, output):
    """Only regular files/directories; irrelevant upstream symlinks omitted."""
    with tarfile.open(archive) as tar:
        seen = set()
        for member in tar:
            parts = PurePosixPath(member.name).parts
            if not parts or member.name.startswith('/') or '..' in parts:
                raise ValueError('Unsafe archive path')
            relative = PurePosixPath(*parts[1:])
            # Respect upstream restrictions; these features are disabled.
            if str(relative).startswith(('schema/private/', 'source/internal/')):
                continue
            if not relative.parts or member.isdir():
                continue
            if member.issym():
                continue
            if not member.isfile() or str(relative) in seen:
                raise ValueError('Unsupported/duplicate archive member')
            seen.add(str(relative))
            destination = output.joinpath(*relative.parts)
            destination.parent.mkdir(parents=True, exist_ok=True)
            with tar.extractfile(member) as source, destination.open('xb') as target:
                while block := source.read(1024 * 1024):
                    target.write(block)


def read_source_lock():
    return json.loads((ROOT / 'native/source-lock.json').read_text())


def validate_patch_lock():
    expected = {p: sha(ROOT / 'patches' / p) for p in PATCHES}
    if read_source_lock()['patches'] != expected:
        raise ValueError('Patch lock mismatch')
    return expected


def validate(output):
    safe_path(output)
    safe_path(output / 'sources.json')
    report = json.loads((output / 'sources.json').read_text())
    if report.get('schema') != 1:
        raise ValueError('Source report schema mismatch')
    locked_trees(report['trees'])
    expected = {name: value[1] for name, value in ARCHIVES.items()}
    if report['archives'] != expected:
        raise ValueError('Archive lock mismatch')
    expected_patches = validate_patch_lock()
    if report['patches'] != expected_patches:
        raise ValueError('Patch lock mismatch')
    for name in ARCHIVES:
        if inventory(output / name) != report['trees'][name]:
            raise ValueError('Prepared source drift: ' + name)
    return report


def strict_json(path):
    """Reject ambiguous policy/report objects before selecting any external root."""
    safe_path(path)
    if not path.is_file():
        raise ValueError('Required native metadata file missing')
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise ValueError('Duplicate native metadata key')
            result[key] = value
        return result
    def constant(value):
        raise ValueError('Invalid native metadata constant')
    result = json.loads(path.read_text(), object_pairs_hook=pairs, parse_constant=constant)
    if not isinstance(result, dict):
        raise ValueError('Native metadata object required')
    return result


def approved_source_root():
    """Metadata admission only; mandatory builder/verifier still hash the live tree."""
    baseline = strict_json(ROOT / 'gradle/baseline-inputs.json')
    if type(baseline.get('schema')) is not int or baseline['schema'] != 1 or not isinstance(baseline.get('files'), dict):
        raise ValueError('Native baseline schema mismatch')
    policies = {}
    for relative in ('native/object-inventory.json', 'native/source-lock.json'):
        path = ROOT / relative
        safe_path(path)
        expected = baseline.get('files', {}).get(relative)
        if not isinstance(expected, str) or not path.is_file() or sha(path) != expected:
            raise ValueError('Approved native policy pin mismatch: ' + relative)
        policies[relative] = strict_json(path)
    profile = policies['native/object-inventory.json']
    lock = policies['native/source-lock.json']
    if (type(profile.get('schema')) is not int or profile['schema'] != 2 or profile.get('status') != 'ADOPTED'
            or type(lock.get('schema')) is not int or lock['schema'] != 1):
        raise ValueError('Approved native policy schema/status mismatch')
    literal = profile.get('source_root')
    if (not isinstance(literal, str) or not literal or any(c.isspace() for c in literal)
            or not Path(literal).is_absolute() or str(Path(literal)) != literal):
        raise ValueError('Approved native source root malformed')
    output = Path(literal)
    safe_path(output)
    for name in ARCHIVES:
        path = output / name
        safe_path(path)
        if not path.is_dir():
            raise ValueError('Approved native source directory missing')
    report = strict_json(output / 'sources.json')
    if type(report.get('schema')) is not int or report['schema'] != 1:
        raise ValueError('Approved source report schema mismatch')
    trees = report.get('trees')
    if not isinstance(trees, dict) or set(trees) != set(ARCHIVES) or any(not isinstance(v, dict) for v in trees.values()):
        raise ValueError('Approved source report trees malformed')
    if {name: tree_sha(files) for name, files in trees.items()} != lock.get('tree_sha256'):
        raise ValueError('Approved source report tree lock mismatch')
    if report.get('archives') != {name: value[1] for name, value in ARCHIVES.items()}:
        raise ValueError('Approved source report archive mismatch')
    for name in PATCHES:
        safe_path(ROOT / 'patches' / name)
    patches = {name: sha(ROOT / 'patches' / name) for name in PATCHES}
    if lock.get('patches') != patches or report.get('patches') != patches:
        raise ValueError('Approved source patch lock mismatch')
    return output


def approved_debug_key_path():
    """Locate one existing key by stat only; AGP alone may read it under its grant."""
    flag = os.environ.get('LLM_ASR_USE_CANONICAL_DEBUG_KEY', '')
    if flag in ('', '0'):
        return ROOT / '.cache/android-signing/debug.p12'  # Preserve old configuration behavior.
    if flag != '1':
        raise ValueError('Canonical debug key flag must be 0 or 1')
    source = approved_source_root()
    if source.parts[-3:] not in (('.work', 'lz8-native', 'sources'),
                                 ('.work', 'clq-native', 'sources')):
        raise ValueError('Approved canonical source layout mismatch')
    key = source.parents[2] / '.cache/android-signing/debug.p12'
    safe_path(key)
    try:
        info = key.lstat()
    except FileNotFoundError as error:
        raise ValueError('Approved canonical debug key missing') from error
    if not stat.S_ISREG(info.st_mode):
        raise ValueError('Approved canonical debug key must be regular')
    return key


def prepare(cache, output):
    safe_path(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    lock = output.parent / ('.' + output.name + '.lock')
    safe_path(lock)
    with lock.open('a') as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        return prepare_locked(cache, output)


def prepare_locked(cache, output):
    safe_path(cache)
    safe_path(output)
    if output.exists():
        return validate(output)
    validate_patch_lock()
    for name, (filename, expected) in ARCHIVES.items():
        path = cache / filename
        safe_path(path)
        if not path.is_file() or sha(path) != expected:
            raise ValueError('Pinned archive missing/hash mismatch: ' + name)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.native-sources-', dir=output.parent) as temporary:
        stage = Path(temporary) / 'prepared'
        stage.mkdir()
        for name, (filename, _) in ARCHIVES.items():
            (stage / name).mkdir()
            extract(cache / filename, stage / name)
        for patch in PATCHES:
            subprocess.run(['patch', '--batch', '--fuzz=0', '-p1', '-i',
                            str(ROOT / 'patches' / patch)], cwd=stage / 'mnn', check=True)
        report = {'schema': 1, 'archives': {k: v[1] for k, v in ARCHIVES.items()},
                  'patches': {p: sha(ROOT / 'patches' / p) for p in PATCHES},
                  'trees': {name: inventory(stage / name) for name in ARCHIVES}}
        locked_trees(report['trees'])
        (stage / 'sources.json').write_text(json.dumps(report, indent=2) + '\n')
        # Atomic publication into a nonexistent destination; never replace a tree.
        if output.exists():
            raise ValueError('Concurrent source destination appeared')
        os.rename(stage, output)
    return validate(output)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    printing = parser.add_mutually_exclusive_group()
    printing.add_argument('--print-approved-root', action='store_true')
    printing.add_argument('--print-debug-key', action='store_true')
    parser.add_argument('--cache', type=Path)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args(argv)
    if args.print_approved_root or args.print_debug_key:
        if args.cache is not None or args.output is not None or args.check:
            parser.error('Print endpoints cannot prepare/check or accept output/cache overrides')
        print(approved_source_root() if args.print_approved_root else approved_debug_key_path())
        return
    if args.output is None:
        parser.error('--output is required for preparation/check')
    if args.check:
        validate(args.output)
    else:
        prepare(ROOT / '.work/sources' if args.cache is None else args.cache, args.output)
    print('PASS pinned offline native sources/patches/tree inventory')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, KeyError, TypeError) as error:
        raise SystemExit('FATAL: ' + str(error))
