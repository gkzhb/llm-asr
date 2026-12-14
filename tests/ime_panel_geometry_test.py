#!/usr/bin/env python3
"""Local two-source JVM probe. Caller holds the shared Android heavy lease."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import time

ROOT = Path(__file__).resolve().parents[1]
GEOMETRY = ROOT / 'android/app/src/org/llmasr/minimal/ime/ImePanelGeometry.kt'
CALLER = ROOT / 'tests/fixtures/kotlin-next/ImePanelGeometryContract.kt'
COMPILER = ROOT / 'scripts/compile-jvm-sources.sh'
SCHEDULER = ROOT / 'scripts/host-suite-scheduler.py'
spec = importlib.util.spec_from_file_location('geometry_scheduler', SCHEDULER)
owned = importlib.util.module_from_spec(spec)
spec.loader.exec_module(owned)


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(out, label, argv, budget, expected, marker):
    directory = out / label
    item = dict(label=label, evidence=str(directory), argv=argv, timeout=budget)
    code = owned.run([item], directory, jobs=1)
    summary = json.loads((directory / 'result.json').read_text())
    record, = summary['stages']
    # The scheduler may observe a nonzero root before or during final tree reap.
    reasons = ('exited', 'first-failure') if expected else ('exited',)
    require(summary['reason'] == ('first-failure' if expected else 'completed')
            and summary['all_owned_exited'] and record['root_reaped'] and record['owned_exited']
            and record['reason'] in reasons and record['exit'] == summary['exit'] == code == expected,
            f'{label}: expected exit {expected}, see {directory}')
    stream = 'stderr' if expected else 'stdout'
    data = (directory / (label + '.' + stream)).read_text().splitlines()
    require(marker in data, f'{label}: missing exact diagnostic, see {directory}')
    if expected:
        require(any(line.startswith('\tat ImePanelGeometryContract.travel(') for line in data),
                'red must originate in the geometry assertion')


def suite(out, green_only):
    require(out == out.resolve() and ':' not in str(out), 'fresh, non-symlink evidence path required')
    out.mkdir(mode=0o700, parents=True, exist_ok=False)
    start = time.monotonic()
    kotlin = Path(os.environ['KOTLIN_HOME'])
    stdlib = kotlin / 'lib/kotlin-stdlib.jar'
    tools = []
    for name in ('bash', 'kotlinc', 'java'):
        path = shutil.which(name)
        require(path is not None, 'missing tool: ' + name)
        tools.append(Path(path).resolve(strict=True))
    require(tools[1] == (kotlin / 'bin/kotlinc').resolve(strict=True), 'kotlinc/KOTLIN_HOME mismatch')
    require(tools[2] == (Path(os.environ['JAVA_HOME']) / 'bin/java').resolve(strict=True), 'java/JAVA_HOME mismatch')
    inputs = (GEOMETRY, CALLER, Path(__file__).resolve(), COMPILER, SCHEDULER, stdlib,
              kotlin / 'lib/annotations-13.0.jar', *tools)
    identities = {str(p): digest(p) for p in inputs}
    owned.write_json(out / 'inputs.json', identities)
    source, caller = out / GEOMETRY.name, out / CALLER.name
    original = GEOMETRY.read_bytes()
    caller.write_bytes(CALLER.read_bytes())
    require(hashlib.sha256(original).hexdigest() == identities[str(GEOMETRY)]
            and digest(caller) == identities[str(CALLER)], 'copy drift')
    attempts = []

    def route(label, body, red=False):
        source.write_bytes(body)
        classes = out / ('classes-' + label)
        require(not classes.exists() and not classes.is_symlink(), 'fresh class directory required')
        attempts.append(dict(label=label, source=digest(source), caller=digest(caller)))
        owned.write_json(out / 'attempted.json', attempts)
        # The scheduler requires nonempty argv; use an explicit, fresh empty classpath directory.
        empty = out / ('empty-' + label)
        empty.mkdir()
        run(out, label + '-compile', ['bash', str(COMPILER), str(classes), str(empty), str(source), str(caller)],
            270, 0, 'PASS mixed JVM compile: 2 Kotlin + 0 Java sources')
        require(not any(empty.iterdir()), 'unexpected classpath contents')
        marker = ('Exception in thread "main" java.lang.AssertionError: FLOAT_PHONE_HORIZONTAL_TRAVEL_REQUIRED'
                  if red else 'PASS IME panel geometry travel, cancellation and restore')
        run(out, label + '-jvm', ['java', '-Xmx256m', '-cp', f'{classes}:{stdlib}', CALLER.stem],
            45, int(red), marker)
        require(source.read_bytes() == body and digest(caller) == identities[str(CALLER)], 'input drift')
        print(label, 'elapsed', round(time.monotonic() - start, 3), flush=True)

    route('green', original)
    if not green_only:
        # Same phone-travel production mutant as ime_floating_contract_test.py.
        before = b'minOf(dp(600), area.width - dp(TRAVEL_DP))'
        require(original.count(before) == 1, 'unique phone-travel mutation required')
        route('phone-travel-red', original.replace(before, b'minOf(dp(600), area.width)'), red=True)
        # Only rewrite the private copy after the previous owned JVM has actually exited.
        route('restored', original)
    require(digest(source) == identities[str(GEOMETRY)] and
            all(digest(path) == identities[str(path)] for path in inputs), 'source or tool drift')
    owned.write_json(out / 'result.json', dict(attempts=attempts, optimized=not __debug__,
                                              green_only=green_only, elapsed_seconds=time.monotonic() - start))
    print('PASS JVM geometry only:', 'green checkpoint' if green_only else 'green / phone-travel red / restored')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--green-only', action='store_true', help='one compile/run; no mutation or restoration')
    args = parser.parse_args()
    suite(args.evidence_dir.absolute(), args.green_only)
