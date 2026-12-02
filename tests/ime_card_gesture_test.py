#!/usr/bin/env python3
"""Compile the production classifier and check green, threshold mutant and restored code."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
IMPLEMENTATION = ROOT / 'android/app/src/org/llmasr/minimal/ImeCardGesture.kt'
FIXTURE = ROOT / 'tests/fixtures/kotlin-next/ImeCardGestureTest.java'


def run(*args):
    return subprocess.run(args, timeout=35, capture_output=True)


def expect(ok, message):
    if not ok:
        raise AssertionError(message)


def main():
    kotlin = Path(os.environ['KOTLIN_HOME'])
    stdlib = kotlin / 'lib/kotlin-stdlib.jar'
    expect(stdlib.is_file(), 'pinned Kotlin stdlib is required')
    original = IMPLEMENTATION.read_text()
    target = 'distance >= deleteDistance'
    expect(original.count(target) == 1, 'one exact threshold mutant anchor')
    mutant = original.replace(target, 'distance > deleteDistance')
    cancel_target = 'if (count != 1 || !originalOnly) cancelled = true'
    expect(original.count(cancel_target) == 1, 'one exact multi-touch mutant anchor')
    cancel_mutant = original.replace(cancel_target, 'if (!originalOnly && count == 1) cancelled = true')
    with tempfile.TemporaryDirectory(prefix='ime-card-gesture-') as tmp:
        root = Path(tmp)
        source = root / IMPLEMENTATION.name
        for label, code in [('green', original), ('threshold-red', mutant), ('multitouch-red', cancel_mutant), ('restored', original)]:
            source.write_text(code)
            classes = root / label
            classes.mkdir()
            cp = f'{classes}:{stdlib}'
            for command in [(str(kotlin/'bin/kotlinc'), str(source), '-Werror', '-d', str(classes)),
                            ('javac', '--release', '8', '-cp', cp, '-d', str(classes), str(FIXTURE))]:
                output = run(*command)
                expect(output.returncode == 0, 'compile is not a behavioral red: ' + output.stderr.decode())
            output = run('java','-cp',cp,'ImeCardGestureTest')
            diagnostics = {'threshold-red': b'exact delete threshold with horizontal lead',
                           'multitouch-red': b'multi-touch must revoke this gesture until all fingers are up'}
            if label in diagnostics:
                expect(output.returncode == 1 and b'AssertionError: ' + diagnostics[label] in output.stderr,
                       label + ' did not hit required JVM assertion')
            else:
                expect(output.returncode == 0 and b'PASS IME gesture classification' in output.stdout,
                       'production classifier failed: ' + output.stderr.decode())
            print(label, output.returncode, flush=True)


if __name__ == '__main__':
    main()
