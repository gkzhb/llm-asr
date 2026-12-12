#!/usr/bin/env python3
"""Compile the real Android SDK adapter against controlled Kotlin fakes, no real services."""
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
    sources = [BASE / p for p in ('task/TaskCoordinator.kt', 'tts/MeloModelStore.kt', 'tts/MeloReadAloud.kt', 'tts/SystemReadAloud.kt', 'tts/AndroidSpeechClient.kt')]
    fixtures = ('SpeechContext', 'SpeechPackage', 'SpeechSettings', 'SpeechPower', 'SpeechKeyguard', 'SpeechAudio', 'SpeechSdk', 'AndroidSpeechClientTest', 'SpeechRaceTest', 'SubmissionRaceTest', 'SpeechFailureTest')
    sources += [ROOT / 'tests/fixtures/melotts' / (name + '.kt') for name in fixtures]
    (out / 'inputs.json').write_text(json.dumps({str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in sources + [Path(__file__)]}, indent=2) + '\n')
    result = run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(out / 'classes'), '', *map(str, sources)], out, 'compile', 270)
    require(result.returncode == 0, 'SDK-fake compile/tool failure NOT red\n' + result.stderr.decode(errors='replace'))
    cp = str(out / 'classes') + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar'
    result = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.AndroidSpeechClientTest'], out, 'jvm', 45)
    require(result.returncode == 0 and b'PASS actual Android speech adapter' in result.stdout, result.stderr.decode(errors='replace'))
    print(result.stdout.decode())
    for owner, modes in (('SpeechRaceTest', ('focus-gap', 'focus-thread', 'other-local', 'admitted')),
                         ('SubmissionRaceTest', ('before', 'after')),
                         ('SpeechFailureTest', ('error', 'done-first'))):
        for mode in modes:
            result = run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.tts.' + owner, mode], out, owner + '-' + mode, 45)
            require(result.returncode == 0 and b'PASS ' in result.stdout, result.stderr.decode(errors='replace'))
    (out / 'result.json').write_text(json.dumps({'passed': True, 'platform': 'Kotlin SDK-shaped fakes', 'device': 'NOT RUN'}) + '\n')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--evidence-dir', required=True, type=Path)
    suite(p.parse_args().evidence_dir.absolute())
