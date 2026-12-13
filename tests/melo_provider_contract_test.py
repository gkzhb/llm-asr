#!/usr/bin/env python3
"""Real provider request owner on JVM; SDK service tests added through the same driver."""
import argparse
import hashlib
import json
import os
from pathlib import Path
from mixed_compiler_lifecycle import run
ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'android/app/src/org/llmasr/minimal'


def suite(out):
    if not out.is_absolute() or out.exists(): raise ValueError('fresh evidence required')
    out.mkdir(parents=True)
    sources = [BASE / p for p in ('task/TaskCoordinator.kt', 'tts/MeloReadAloud.kt', 'tts/MeloModelStore.kt', 'tts/MeloProviderRequest.kt', 'tts/MeloPauseSettings.kt', 'tts/MeloTextToSpeechService.kt')]
    sources += [ROOT / 'tests/fixtures/melotts' / (name + '.kt') for name in ('MeloProviderRequestTest', 'MeloProviderServiceTest', 'MeloProviderReviewTest', 'MeloTerminalStateTest', 'ProviderSdk', 'ProviderProcess', 'ProviderIntent', 'ProviderAudio', 'ProviderRuntime')]
    (out / 'inputs.json').write_text(json.dumps({str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in sources + [Path(__file__)]}, indent=2) + '\n')
    frozen = {str(p): p.read_bytes() for p in sources + [Path(__file__)]}
    result = run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(out / 'classes'), '', *map(str, sources)], out, 'compile', 270)
    if result.returncode: raise AssertionError('compiler failure NOT red\n' + result.stderr.decode(errors='replace'))
    cp = str(out / 'classes') + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar'
    result = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.MeloProviderRequestTest'], out, 'jvm', 45)
    if result.returncode or b'PASS provider actual worker' not in result.stdout: raise AssertionError(result.stderr.decode(errors='replace'))
    print(result.stdout.decode())
    result = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.MeloProviderServiceTest'], out, 'service', 45)
    if result.returncode or b'PASS actual SDK-shaped service' not in result.stdout: raise AssertionError(result.stderr.decode(errors='replace'))
    print(result.stdout.decode())
    for mode in ('before-current', 'sliders', 'long', 'queue', 'late-stop', 'release-order', 'callback-stop-native', 'done-stopped'):
        result = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.MeloProviderReviewTest', mode], out, 'review-' + mode, 45)
        if result.returncode or ('PASS review repair ' + mode).encode() not in result.stdout: raise AssertionError(result.stderr.decode(errors='replace'))
    for mode in ('known-stop', 'owned-failure', 'success', 'callback-throws', 'revisit-finished', 'opaque-race-residual'):
        result = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.MeloTerminalStateTest', mode], out, 'stateful-' + mode, 45)
        if result.returncode: raise AssertionError(result.stderr.decode(errors='replace'))
    if any(Path(p).read_bytes() != data for p, data in frozen.items()): raise AssertionError('contract source drift during run')
    (out / 'result.json').write_text(json.dumps({'passed': True, 'device': 'NOT RUN'}) + '\n')

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', required=True, type=Path)
    suite(parser.parse_args().evidence_dir.absolute())
