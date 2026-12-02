#!/usr/bin/env python3
"""Compile the current service with a fixture snapshot sink; genuine Android UI is separate."""
import argparse
import json
import os
from pathlib import Path
import signal
import kotlin_next_migration_test as mixed

ROOT = mixed.ROOT
FIXTURE = ROOT / 'tests/fixtures/kotlin-next'


def suite(out, fault):
    out.mkdir(parents=True, exist_ok=False)
    sources = mixed.prepare_current(out)
    sources.append(FIXTURE / 'ImeComposeServiceTest.java')
    service, = [p for p in sources if p.name == 'AsrImeService.kt']
    window, = [p for p in sources if p.name == 'ImePanelWindow.kt']
    originals = {p: p.read_bytes() for p in (service, window)}
    index = []
    (out / 'inputs.json').write_text(json.dumps([mixed.identity(p) for p in sources], indent=2) + '\n')

    def run(label, mode=None, expected=None):
        dest = out / ('classes-' + label)
        stage = label + '-compile'
        index.append(out / (stage + '.json'))
        result = mixed.owned.execute(['bash', str(ROOT/'scripts/compile-jvm-sources.sh'), str(dest), '', *map(str, sources)], out, stage, 270)
        mixed.require(result.returncode == 0, 'not a valid behavior check: ' + result.stderr.decode())
        stdlib = Path(os.environ['KOTLIN_HOME'])/'lib/kotlin-stdlib.jar'
        stage = label + '-jvm'
        index.append(out / (stage + '.json'))
        result = mixed.owned.execute(['java', '-cp', f'{dest}:{stdlib}', 'ImeComposeServiceTest',
                                      *([mode] if mode else [])], out, stage, 45)
        if expected:
            mixed.require(result.returncode == 1 and ('java.lang.AssertionError: ' + expected).encode() in result.stderr,
                          'not the expected runtime red: ' + result.stderr.decode())
        else:
            mixed.require(result.returncode == 0 and b'PASS current IME service snapshot callbacks' in result.stdout,
                          'current service contract failed: ' + result.stderr.decode())
        print(label, 'exit', result.returncode, flush=True)

    def reaped():
        return all(p.is_file() and (lambda row: row.get('owned_exited') is True and row.get('root_reaped') is True)(json.loads(p.read_text()))
                   for p in index)

    run('green')
    if fault:
        mutants = [(service, '                    inputViewGeneration++\n                    closeHistory()',
                    '                    closeHistory()', 'detach-red', 'voice', 'pre-detach key stays stale after reattachment'),
                   (window, '        if (changedVisibility && show) changed.run()',
                    '        if (false && changedVisibility && show) changed.run()', 'float-red', 'float',
                    'floating placement republishes Enter without a separate event')]
        for path, old, new, label, mode, diagnostic in mutants:
            text = originals[path].decode()
            mixed.require(text.count(old) == 1, 'one exact mutation anchor ' + label)
            path.write_text(text.replace(old, new, 1))
            try:
                run(label, mode, diagnostic)
            finally:
                mixed.require(reaped(), 'cannot restore while compiler/worker terminal is unknown')
                path.write_bytes(originals[path])
        run('restored')
    mixed.require(reaped() and all(p.read_bytes() == b for p,b in originals.items()), 'terminal/restoration evidence incomplete')
    (out / 'result.json').write_text(json.dumps({'passed': True, 'fault': fault, 'android_runner': 'NOT RUN',
                                                'receipts': [p.name for p in index]}) + '\n')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--fault', action='store_true')
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, mixed.owned.interrupted_by_signal)
    suite(args.evidence_dir.resolve(), args.fault)
