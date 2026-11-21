#!/usr/bin/env python3
"""History-only Service layout/cold-process regression, host fakes are not Android acceptance."""
import argparse
import hashlib
import json
from pathlib import Path
import signal
import struct
import subprocess
import time
import ime_history_contract_test as history
import kotlin_next_migration_test as mixed
import mixed_compiler_lifecycle as lifecycle


def suite(out):
    mixed.require(not out.exists(), 'fresh history panel evidence directory required')
    out.mkdir(parents=True)
    # Synthetic App data includes runtime-logs.json (not a runner evidence JSON document).
    # Keep owned data outside recursive command-ledger parsing; retain it after actual workers exit.
    fixtures = out.with_name(out.name + '-fixtures')
    mixed.require(not fixtures.exists(), 'fresh owned synthetic App directory required')
    fixtures.mkdir()
    started = time.monotonic()
    attempts = []
    compiles = 0
    jvms = 0
    sources = mixed.prepare(out)
    fixture = mixed.ROOT / 'tests/fixtures/kotlin-next/ImeHistoryContractTest.java'
    target = out / 'callers' / fixture.name
    target.write_bytes(fixture.read_bytes())
    sources.append(target)
    mixed.owned.write_json(out / 'inputs.json', [mixed.identity(p) for p in sources])
    mixed.owned.write_json(out / 'driver-inputs.json', [mixed.identity(p) for p in
        [Path(__file__).resolve(), *history.driver_inputs()]])
    mixed.owned.write_json(out / 'tool-inputs.json', history.trusted_tools())

    def execute(argv, label, budget, diagnostic=None):
        nonlocal compiles, jvms
        if argv[0] == 'java':
            jvms += 1
        else:
            compiles += 1
        mixed.require(compiles <= 4 and jvms <= 8 and time.monotonic() - started < 1800,
                      'bounded history panel compile/JVM/total budget')
        attempts.append(label)
        mixed.owned.write_json(out / 'attempted.json', attempts)
        result = lifecycle.run(argv, out, label, budget)
        if diagnostic is None:
            mixed.require(result.returncode == 0, 'tool/compile/runtime failure NOT target red: ' + label + '\n' + result.stderr.decode())
        else:
            mixed.require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic).encode() in result.stderr,
                          'not exact compiled behavioral red: ' + label + '\n' + result.stderr.decode())
        return result

    def quiescent():
        for label in attempts:
            try:
                record = json.loads((out / (label + '.json')).read_text())
            except (OSError, ValueError):
                return False
            if record.get('owned_exited') is not True or record.get('root_reaped') is not True or type(record.get('exit')) is not int:
                return False
        return True

    def compile_sources(label):
        classes = out / ('classes-' + label)
        execute(['bash', str(mixed.ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, sources)], label + '-compile', 270)
        return history.trusted_classpath(classes)

    def run(cp, label, *args, diagnostic=None):
        execute(['java', '-Xmx256m', '-cp', cp, 'ImeHistoryContractTest', *args], label, 45, diagnostic)

    primary = None
    try:
        service, = [p for p in sources if p.name == 'AsrImeService.kt']
        current = service.read_bytes()
        try:
            old = subprocess.check_output(['git', 'show', '87a8a1e2fab8ec48d61609a1843ea86d0545f458:android/app/src/org/llmasr/minimal/AsrImeService.kt'], cwd=mixed.ROOT)
            service.write_bytes(old)
            mixed.owned.write_json(out / 'old-layout-source.json', {'base': '87a8a1e2fab8ec48d61609a1843ea86d0545f458', 'sha256': hashlib.sha256(old).hexdigest()})
            cp = compile_sources('old-layout')
            run(cp, 'old-layout-red', 'layout-target', diagnostic='history viewport must replace root content below toolbar')
        finally:
            lifecycle.guard(out)
            mixed.require(quiescent(), 'unknown process exit retains old source')
            service.write_bytes(current)
        cp = compile_sources('current')
        run(cp, 'current-panel-green', 'panel-restart')
        # Independent JVMs, no existing singleton, snapshot, or store warmup before the first action.
        root = fixtures / 'cold-app'; root.mkdir()
        run(cp, 'cold-service-write', 'restart-write', str(root))
        orphan = root / 'ime-private/ime-history-123456789.tmp'
        orphan.write_bytes(b'owned synthetic interrupted save')
        run(cp, 'cold-process-read', 'restart-read', str(root))
        mixed.require(not orphan.exists(), 'Android graph identity adapter must recover only owned orphan on restart')
        # Independent hand-encoded compatible v1 bytes, not a new writer self-roundtrip.
        compatible = fixtures / 'compatible-app'; (compatible / 'ime-private').mkdir(parents=True)
        text = b'synthetic publication'; uid = b'00000000-0000-0000-0000-000000000001'
        binary = compatible / 'ime-private/ime-history-v1.bin'
        binary.write_bytes(struct.pack('>iiiii', 0x494d4548, 1, 1, 1, len(uid)) + uid + struct.pack('>qi', 1700000000000, len(text)) + text)
        before = hashlib.sha256(binary.read_bytes()).hexdigest()
        run(cp, 'cold-compatible-read', 'restart-read', str(compatible))
        mixed.require(hashlib.sha256(binary.read_bytes()).hexdigest() == before, 'compatible reread must not rewrite authority')
        # One fresh compile carries independent visibility/grip/metadata mutants; separate caller
        # routes must detect each fault, within the existing four-compile/eight-JVM budget.
        window, = [p for p in sources if p.name == 'ImePanelWindow.kt']
        store, = [p for p in sources if p.name == 'ImeHistoryStore.java']
        window_bytes, store_bytes = window.read_bytes(), store.read_bytes()
        grip_anchor = 'grip.isAttachedToWindow && grip.isShown && canManipulate(token)'
        metadata_anchor = 'catch (NoSuchFileException missing) { return false; }\n    }\n    private void load()'
        mixed.require(window_bytes.decode().count(grip_anchor) == 1 and store_bytes.decode().count(metadata_anchor) == 1,
                      'unique compiled grip/metadata mutation anchors')
        anchor = 'voiceBody?.visibility = normal; voiceActions?.visibility = normal'
        mixed.require(current.decode().count(anchor) == 1, 'unique layout visibility mutant')
        try:
            service.write_text(current.decode().replace(anchor, 'voiceBody?.visibility = View.VISIBLE; voiceActions?.visibility = normal', 1))
            window.write_text(window_bytes.decode().replace(grip_anchor, 'canManipulate(token)', 1))
            store.write_text(store_bytes.decode().replace(metadata_anchor, 'catch (IOException missing) { return false; }\n    }\n    private void load()', 1))
            mixed.owned.write_json(out / 'repair-mutations.json', {'grip_before': grip_anchor,
                'metadata_before': metadata_anchor, 'grip_sha256': hashlib.sha256(window_bytes).hexdigest(),
                'store_sha256': hashlib.sha256(store_bytes).hexdigest(), 'visibility_before': anchor})
            mutant = compile_sources('visibility-mutant')
            run(mutant, 'visibility-mutant-red', 'panel-restart', diagnostic='history exclusively replaces voice body and primary actions')
            run(mutant, 'repair-mutants-red', 'repair-mutants', diagnostic='hidden grip and metadata uncertainty mutants rejected by production caller')
        finally:
            lifecycle.guard(out)
            mixed.require(quiescent(), 'unknown process exit retains visibility mutant')
            service.write_bytes(current)
            window.write_bytes(window_bytes)
            store.write_bytes(store_bytes)
        restored = compile_sources('restored')
        run(restored, 'restored-panel-green', 'panel-restart')
    except BaseException as failure:
        primary = failure
        raise
    finally:
        try:
            mixed.owned.cleanup_workspace(out, probe=quiescent, remove=False)
        except BaseException as failure:
            if primary is None:
                raise
            primary.add_note('history panel cleanup refused: ' + repr(failure))
    mixed.owned.write_json(out / 'result.json', {'elapsed_seconds': time.monotonic() - started,
        'attempts': attempts, 'compile_budget': 270, 'run_budget': 45, 'max_compiles': 4, 'max_jvm': 8,
        'optimized': not __debug__, 'device': 'NOT RUN', 'owned_app_fixtures': str(fixtures),
        'provider': 'host Android OS fakes, NOT Android runtime'})
    print('PASS IME history old compile0/red1 -> current green; cold Service publication/new process/compatible bytes; visibility+hidden-grip+metadata compiled mutants/restored green')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, mixed.owned.interrupted_by_signal)
    suite(args.evidence_dir.resolve())
