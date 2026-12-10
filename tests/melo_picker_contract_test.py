#!/usr/bin/env python3
"""Narrow real Activity Melo picker positive/negative/lifecycle route on host fakes.

No Android Binder/grant/device claim. No model, audio, key or native input.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path

import app_navigation_contract_test as nav

ROOT = Path(__file__).resolve().parents[1]


def suite(out):
    nav.require(out.is_absolute() and not out.exists() and not any(p.is_symlink() for p in (out, *out.parents)),
                'fresh non-symlink output required')
    out.mkdir(parents=True)
    sources = nav.prepare(out)
    drivers = [Path(__file__).resolve(), ROOT / 'tests/app_navigation_contract_test.py',
               ROOT / 'tests/model_zip_picker_test.py', ROOT / 'tests/logs_activity_picker_test.py',
               ROOT / 'tests/mixed_compiler_lifecycle.py', ROOT / 'scripts/compile-jvm-sources.sh']
    (out / 'inputs.json').write_text(json.dumps({str(p): hashlib.sha256(p.read_bytes()).hexdigest()
                                               for p in sources + drivers}, indent=2) + '\n')
    compiled = nav.lifecycle.run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(out / 'classes'), '',
                                  *map(str, sources)], out, 'compile', 270)
    nav.require(compiled.returncode == 0, 'compiler/tool failure is NOT behavioral red\n' + compiled.stderr.decode())
    cp = str(out / 'classes') + ':' + str(Path(os.environ['KOTLIN_HOME']) / 'lib/kotlin-stdlib.jar')
    result = nav.lifecycle.run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.MeloPickerHost'], out, 'picker', 45)
    nav.require(result.returncode == 0 and b'PASS real Activity Melo picker shape/rejection/lifecycle/refresh contracts' in result.stdout,
                'actual picker contract failed\n' + result.stderr.decode())
    (out / 'result.json').write_text(json.dumps({'compile_exit': compiled.returncode, 'jvm_exit': result.returncode,
                                                'device': 'NOT RUN', 'binder_grant': 'NOT RUN'}) + '\n')
    print('PASS actual Activity Melo single-content selection, fixed rejection, stale/duplicate/recreate/new-intent and refresh')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    suite(parser.parse_args().evidence_dir.absolute())
