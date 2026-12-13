#!/usr/bin/env python3
"""Actual Main/UI edited-draft revocation and isolation on controlled platform fakes."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import app_navigation_contract_test as nav

ROOT = Path(__file__).resolve().parents[1]


def suite(out):
    nav.require(out.is_absolute() and not out.exists() and not any(p.is_symlink() for p in (out, *out.parents)), 'fresh draft evidence required')
    out.mkdir(parents=True)
    sources = nav.prepare(out)
    fixture = ROOT / 'tests/fixtures/melotts/ReadAloudDraftTest.kt'
    copied = out / 'src/org/llmasr/minimal/ReadAloudDraftTest.kt'
    copied.write_bytes(fixture.read_bytes())
    sources.append(copied)
    pause_fixture = ROOT / 'tests/fixtures/melotts/MeloPauseUiTest.kt'
    pause_copied = out / 'src/org/llmasr/minimal/MeloPauseUiTest.kt'
    pause_copied.write_bytes(pause_fixture.read_bytes())
    sources.append(pause_copied)
    (out / 'inputs.json').write_text(json.dumps({str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in sources + [Path(__file__), fixture, pause_fixture]}, indent=2) + '\n')
    result = nav.lifecycle.run(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(out / 'classes'), '', *map(str, sources)], out, 'compile', 270)
    nav.require(result.returncode == 0, 'compile/tool NOT behavior red\n' + result.stderr.decode(errors='replace'))
    cp = str(out / 'classes') + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar'
    for mode in ('ready-edit', 'pending-edit', 'clear', 'edit-back', 'switch-edit', 'new-prepare', 'poison'):
        result = nav.lifecycle.run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.ReadAloudDraftTest', mode], out, mode, 45)
        nav.require(result.returncode == 0 and b'PASS actual UI draft/recovery' in result.stdout, result.stderr.decode(errors='replace'))
    result = nav.lifecycle.run(['java', '-Xmx256m', '-cp', cp, 'org.llmasr.minimal.MeloPauseUiTest'], out, 'pause-settings', 45)
    nav.require(result.returncode == 0 and b'PASS actual TTS settings pause' in result.stdout, result.stderr.decode(errors='replace'))
    (out / 'result.json').write_text(json.dumps({'passed': True, 'device': 'NOT RUN', 'private_text': 'fixed synthetic only'}) + '\n')
    print('PASS actual UI draft edits revoke pending/READY/old confirm; explicit fresh current send; poison recovery')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', required=True, type=Path)
    suite(parser.parse_args().evidence_dir.absolute())
