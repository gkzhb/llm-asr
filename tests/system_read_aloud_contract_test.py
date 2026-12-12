#!/usr/bin/env python3
"""Actual Kotlin owner contracts with controllable client; model/service/device-free.

Compile errors/timeouts are not behavioral red. All children use existing owned
supervision and fixed budgets; original host/full entries remain unchanged.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
from mixed_compiler_lifecycle import run

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'android/app/src/org/llmasr/minimal'


def require(ok, message):
    if not ok:
        raise AssertionError(message)


def suite(out):
    require(out.is_absolute() and not out.exists() and not any(p.is_symlink() for p in (out, *out.parents)), 'fresh evidence required')
    out.mkdir(parents=True)
    originals = [BASE / p for p in ('task/TaskCoordinator.kt', 'tts/MeloModelStore.kt', 'tts/MeloReadAloud.kt', 'tts/SystemReadAloud.kt')]
    originals += [ROOT / 'tests/fixtures/melotts/SystemReadAloudTest.kt']
    sources = []
    for p in originals:
        dest = out / 'source' / p.name
        dest.parent.mkdir(exist_ok=True)
        dest.write_bytes(p.read_bytes())
        sources.append(dest)
    inputs = originals + [Path(__file__), ROOT / 'scripts/compile-jvm-sources.sh', ROOT / 'tests/mixed_compiler_lifecycle.py', ROOT / 'tests/logs_activity_picker_test.py']
    (out / 'inputs.json').write_text(json.dumps({str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs}, indent=2) + '\n')
    def route(label, diagnostic=None):
        classes = out / ('classes-' + label)
        result = run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, sources)], out, label + '-compile', 270)
        require(result.returncode == 0, 'compile/tool failure NOT behavioral red\n' + result.stderr.decode(errors='replace'))
        cp = str(classes) + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar'
        result = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.SystemReadAloudTest'], out, label + '-jvm', 45)
        require(result.returncode == (1 if diagnostic else 0), label + ' wrong exit\n' + result.stderr.decode(errors='replace'))
        if diagnostic:
            require(('java.lang.AssertionError: ' + diagnostic).encode() in result.stderr, 'wrong target red')
        else:
            require(b'PASS system read-aloud generation parameters cancellation ownership contracts' in result.stdout, 'missing lifecycle witness')
    route('green')
    owner = out / 'source/SystemReadAloud.kt'
    original = owner.read_bytes()
    for label, before, after, diagnostic in (
            ('pitch', 'owned.configure(rate, pitch)', 'owned.configure(rate, rate)', 'both system parameters passed exactly'),
            ('callback', 'utterance == id', 'utterance.isNotEmpty()', 'wrong utterance callback cannot release'),
            ('visibility', 'gate.cancelled() || !gate.allowed()', 'gate.cancelled()', 'background revokes current speech')):
        require(original.decode().count(before) == 1, 'unique compiling owner mutant')
        try:
            owner.write_text(original.decode().replace(before, after))
            route(label, diagnostic)
        finally:
            owner.write_bytes(original)
        route(label + '-restored')
    (out / 'result.json').write_text(json.dumps({'passed': True, 'device': 'NOT RUN', 'android_sdk_adapter': 'separate suite'}, indent=2) + '\n')
    print('PASS system read-aloud actual owner compiling mutants/restored contracts')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    suite(parser.parse_args().evidence_dir.absolute())
