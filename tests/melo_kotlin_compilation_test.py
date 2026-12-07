#!/usr/bin/env python3
"""Real same-ABI stale class / refreshed receipt negative; never compiler failure as red."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
SPEC = importlib.util.spec_from_file_location('melo_compile', ROOT / 'scripts/melo_kotlin_compilation.py')
M = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(M)


def suite(out):
    out.mkdir(parents=True)
    classes, record = M.compile_current(out / 'producer')
    receipt = out / 'producer/compilation.json'
    M.verify_current(classes, receipt, out / 'green-replay')
    header = out / 'headers/org_llmasr_minimal_tts_JniMeloSynthesis.h'
    header.parent.mkdir()
    header_args = ['python3', str(ROOT / 'scripts/generate-melo-jni-header.py'), '--classes', str(classes),
                   '--source', str(M.SOURCE), '--header', str(header), '--compilation', str(receipt)]
    generated = subprocess.run(header_args, capture_output=True, timeout=150)
    (out / 'header-green.stdout').write_bytes(generated.stdout)
    (out / 'header-green.stderr').write_bytes(generated.stderr)
    if generated.returncode: raise ValueError('actual current header path failed')
    # Same class, exact native descriptor, but an older body which would return a
    # different diagnostic. Compile succeeds; stale producer rewrites every digest.
    stale = out / 'stale'
    stale.mkdir()
    source = stale / 'JniMeloSynthesis.kt'
    current = M.SOURCE.read_text()
    if current.count('朗读所需内存不足。') != 1: raise ValueError('unique same-ABI old source seam')
    source.write_text(current.replace('朗读所需内存不足。', '旧版内存失败。'))
    argv = record['argv'][:]
    argv[argv.index('-d') + 1] = str(stale / 'classes')
    argv[-1] = str(source)
    result = subprocess.run(argv, capture_output=True, timeout=120)
    (stale / 'compile.stdout').write_bytes(result.stdout)
    (stale / 'compile.stderr').write_bytes(result.stderr)
    if result.returncode: raise ValueError('old class compile failure NOT target red')
    forged = dict(record)
    forged['classes'] = {name: M.sha(stale / 'classes' / name) for name in M.NAMES}
    forged['source_sha256'] = M.sha(M.SOURCE)
    forged['argv'] = record['argv']
    forged['exit'] = 0
    fake_receipt = stale / 'refreshed-receipt.json'
    fake_receipt.write_text(json.dumps(forged, indent=2) + '\n')
    try: M.verify_current(stale / 'classes', fake_receipt, out / 'negative-replay')
    except ValueError as error:
        if 'current compiler replay differs' not in str(error): raise
        (out / 'exact-red.txt').write_text(str(error) + '\n')
    else: raise AssertionError('same-ABI old classes with refreshed current receipt accepted')
    bad_args = header_args[:]
    bad_args[bad_args.index('--classes') + 1] = str(stale / 'classes')
    bad_args[bad_args.index('--compilation') + 1] = str(fake_receipt)
    denied = subprocess.run(bad_args, capture_output=True, timeout=150)
    (out / 'header-old-classes.stderr').write_bytes(denied.stderr)
    if denied.returncode != 1 or b'Kotlin JNI current compiler replay differs' not in denied.stderr:
        raise ValueError('old class/refreshed receipt bypassed actual header CLI')
    # Native ABI equality explicitly checked, not inferred from successful compile.
    def abi(root):
        return subprocess.check_output(['javap', '-p', '-s', '-classpath', str(root),
            'org.llmasr.minimal.tts.JniMeloSynthesis'], text=True, timeout=30)
    if abi(classes) != abi(stale / 'classes'): raise ValueError('negative changed ABI instead of only body')
    header_before = hashlib.sha256(header.read_bytes()).hexdigest()
    if header_before != 'd7e64ce6b2b13c026565470f7827b8c99e156434258a3e621b7ca9e06a4a2a21':
        raise ValueError('canonical ABI header changed')
    M.verify_current(classes, receipt, out / 'restored-replay')
    # Reentry lifecycle is a required adjacent build regression, not an optional
    # clean-before-build convention. It uses no vendor/model/signing inputs.
    import melo_kotlin_reentry_test
    melo_kotlin_reentry_test.suite(out / 'same-root-reentry')
    import native_build_lease_test
    native_build_lease_test.suite(out / 'native-reader-lease')
    import native_lease_boundary_test
    native_lease_boundary_test.suite(out / 'package-link-boundary')
    print('PASS controlled Kotlin compile terminal/current replay; same-ABI old-class refreshed-receipt exact red; restored green')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--evidence-dir', type=Path, required=True)
    suite(p.parse_args().evidence_dir.absolute())
