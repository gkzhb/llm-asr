#!/usr/bin/env python3
"""Shadow plan only. No worktree content reads, command execution from a diff, or result reuse."""
import argparse
import hashlib
import json
import os
import re
import stat
import subprocess
import sys

APP = 'android/app/src/org/llmasr/minimal/'
NIX = ['bash', 'scripts/nix-env.sh', 'apk', '--cache-only']
CHECKS = {
    'activity': {'argv': NIX + ['timeout', '15', 'python3', 'tests/activity_window_source_test.py']},
    'gesture': {'argv': NIX + ['timeout', '330', 'python3', '-B', 'tests/ime_card_gesture_test.py']},
    'compose': {'argv': NIX + ['timeout', '15', 'python3', '-B', 'tests/ime_compose_contract_test.py']},
    'graph': {'argv': NIX + ['timeout', '1200', 'python3', '-B', 'tests/backend_settings_activity_test.py',
                            '--switches-only', '--evidence-dir', '<NEW_DIR>']},
    'verifyBuildInputs': {'requires': 'full: current :app:buildNativeArtifact and staged inputs'},
    'verifyApkChecker': {'requires': 'full: current :app:assembleDebug, signed APK and bound reports'},
}
PACKAGE = ('verifyBuildInputs', 'verifyApkChecker')
# An additive shortlist, NOT authority to omit any test. Only the existing gesture leaf is local.
TRIGGERS = {
    APP + 'ImeCardGesture.kt': ('gesture', 'compose'),
    APP + 'ImePanelContent.kt': ('gesture', 'compose'),
    APP + 'AsrImeService.kt': ('compose', 'activity'),
    APP + 'ImePanelUi.kt': ('compose',),
    APP + 'AppGraph.kt': ('graph',),
    APP + 'tts/MeloRuntime.kt': ('graph',),
    'tests/fixtures/melotts/MeloRuntimeHost.kt': ('graph',),
    'tests/backend_settings_activity_test.py': ('graph',),
    'tests/host_kotlin.py': ('graph',),
    'tests/kotlin_next_migration_test.py': ('graph',),
    'scripts/compile-jvm-sources.sh': ('graph',),
    'tests/activity_window_source_test.py': ('activity',),
    'tests/ime_card_gesture_test.py': ('gesture',),
    'tests/fixtures/kotlin-next/ImeCardGestureTest.java': ('gesture',),
    'tests/ime_compose_contract_test.py': ('compose',),
    'android/app/AndroidManifest.xml': ('activity', *PACKAGE),
    'android/asr-runtime/src/main/AndroidManifest.xml': PACKAGE,
    'android/app/build.gradle.kts': PACKAGE,
    'gradle/baseline-inputs.json': PACKAGE,
    'scripts/prepare-gradle-inputs.py': PACKAGE,
    'scripts/verify-gradle-apk.py': PACKAGE,
    'scripts/verify-android-test-apk.py': PACKAGE,
    'scripts/check-minimal-apk.py': PACKAGE,
    'scripts/app_package_assets.py': PACKAGE,
    'tests/apk_report_binding_test.py': PACKAGE,
    'scripts/apk_report_binding.py': PACKAGE,
    'scripts/tts_provider_policy.py': PACKAGE,
    'tests/gradle_apk_identity_test.py': PACKAGE,
    'tests/gradle_inputs_test.py': PACKAGE,
}
for page in ('MainActivity', 'ModelManagementActivity', 'LogsActivity', 'platform/ActivityWindow'):
    for suffix in ('.kt', '.java'):
        TRIGGERS[APP + page + suffix] = ('activity', 'graph') if page == 'MainActivity' else ('activity',)

# Ignored build products outside these input roots are not claims about build identity.
INPUT_ROOTS = ('android/app/src', 'android/app/res', 'android/app/assets', 'android/asr-runtime/src',
               'android/test-host/src', 'android/test-host/fixtures', 'core/src', 'gradle', 'native',
               'patches', 'scripts', 'tests', 'android/app/AndroidManifest.xml',
               'android/app/build.gradle.kts', 'android/test-host/build.gradle.kts',
               'android/asr-runtime/build.gradle.kts', 'core/build.gradle.kts', 'build.gradle.kts',
               'settings.gradle.kts', 'gradle.properties', 'flake.nix', 'flake.lock')
REGULAR = {'100644', '100755'}
OID = re.compile(r'(?:[0-9a-f]{40}|[0-9a-f]{64})')


def git(*args):
    # Avoid worktree diff drivers, filters, optional index refresh, hooks and lazy network fetches.
    env = {'PATH': os.environ['PATH'], 'LC_ALL': 'C', 'GIT_CONFIG_NOSYSTEM': '1',
           'GIT_CONFIG_GLOBAL': os.devnull, 'GIT_ALLOW_PROTOCOL': '', 'GIT_NO_REPLACE_OBJECTS': '1'}
    result = subprocess.run(['git', '--no-optional-locks', '--no-lazy-fetch', '-c', 'core.fsmonitor=false',
                             '-c', 'core.hooksPath=/dev/null', '-c', 'core.untrackedCache=false', *args],
                            env=env, stdin=subprocess.DEVNULL, capture_output=True, check=True, timeout=10)
    if result.stderr:
        raise ValueError('Git warned about potentially incomplete metadata')
    return result.stdout


def resolve(value):
    if not OID.fullmatch(value) or len(value) != len(git('rev-parse', '--verify', 'HEAD').strip()):
        raise ValueError('explicit full object ID required')
    kind = git('cat-file', '-t', value).strip()
    if kind not in (b'commit', b'tree'):
        raise ValueError('commit or tree required')
    tree = git('rev-parse', '--verify', value + '^{tree}').decode().strip()
    if not OID.fullmatch(tree) or len(tree) != len(value):
        raise ValueError('ambiguous object ID')
    return tree


def records(raw):
    if raw and not raw.endswith(b'\0'):
        raise ValueError('truncated path list')
    return raw.split(b'\0')[:-1]


def tree_entries(tree):
    entries = {}
    for item in records(git('ls-tree', '--full-tree', '-r', '-z', tree)):
        meta, path = item.split(b'\t', 1)
        mode, _, oid = meta.decode().split()
        if not path or path in entries or not OID.fullmatch(oid):
            raise ValueError('ambiguous tree entry')
        entries[path] = (mode, oid)
    return entries


# Git marks --debug as unstable. Require its exact Linux format and fail closed on changes.
# Using index stat data instead of diff-files avoids reading or filtering arbitrary payloads.
INDEX = re.compile(rb'([A-Za-z]) ([0-7]{6}) ([a-f0-9]+) ([0-3])\t([^\0]+)\0'
                   rb'  ctime: (\d+):(\d+)\n  mtime: (\d+):(\d+)\n'
                   rb'  dev: (\d+)\tino: (\d+)\n  uid: \d+\tgid: \d+\n'
                   rb'  size: (\d+)\tflags: ([a-f0-9]+)\n')


def index_entries(raw):
    entries, stats, uncertain = {}, {}, set()
    pos = 0
    while pos < len(raw):
        match = INDEX.match(raw, pos)
        if not match:
            raise ValueError('unsupported index metadata')
        pos = match.end()
        tag, mode, oid, stage, path, *fields, flags = match.groups()
        if not OID.fullmatch(oid.decode()):
            raise ValueError('invalid index object')
        if stage != b'0' or tag != b'H' or flags != b'0' or path in entries:
            uncertain.add(path)
        entries[path] = (mode.decode(), oid.decode())
        stats[path] = tuple(map(int, fields))
    return entries, stats, uncertain


def work_stat(path, root):
    # Never follow an intermediate symlink, including when a tracked directory was replaced.
    parts = path.split(b'/')
    if any(p in (b'', b'.', b'..') for p in parts):
        return ('special', ())
    fd = os.dup(root)
    try:
        for part in parts[:-1]:
            child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
            os.close(fd)
            fd = child
        st = os.stat(parts[-1], dir_fd=fd, follow_symlinks=False)
    except FileNotFoundError:
        return ('absent', ())
    except NotADirectoryError:
        return ('special', ())
    finally:
        os.close(fd)
    mode = ('100755' if st.st_mode & stat.S_IXUSR else '100644') if stat.S_ISREG(st.st_mode) else 'special'
    fields = (*divmod(st.st_ctime_ns, 10**9), *divmod(st.st_mtime_ns, 10**9), st.st_dev, st.st_ino, st.st_size)
    return mode, tuple(x & 0xffffffff for x in fields)


def snapshot(base, head, committed):
    if git('rev-parse', '--verify', 'HEAD').decode().strip() != head:
        raise ValueError('HEAD changed')
    raw = git('ls-files', '--stage', '-v', '--debug', '-z')
    index, stats, uncertain = index_entries(raw)
    others = set(records(git('ls-files', '--others', '--exclude-standard', '-z')))
    ignored = set(records(git('ls-files', '--others', '--ignored', '--exclude-standard', '-z', '--', *INPUT_ROOTS)))
    ignored = {p for p in ignored if not (b'/__pycache__/' in p and p.endswith(b'.pyc'))}
    rows = []
    root = os.open('.', os.O_RDONLY | os.O_DIRECTORY)
    try:
        for path in sorted(base.keys() | committed.keys() | index.keys() | others | ignored):
            old, new, staged = base.get(path), committed.get(path), index.get(path)
            mode, meta = work_stat(path, root)
            origin = []
            if old != new:
                origin.append('committed')
            if new != staged:
                origin.append('index')
            if staged and (mode != staged[0] or meta != stats[path]):
                origin.append('worktree')
            if mode == 'special':
                origin.append('unsupported-type')
            if path in others or (not staged and mode != 'absent'):
                origin.append('ignored-input' if path in ignored else 'untracked')
            if path in uncertain:
                origin.append('uncertain-index')
            if origin:
                rows.append((path, origin, [x[0] if x else 'absent' for x in (old, new, staged)] + [mode], meta))
    finally:
        os.close(root)
    return head, hashlib.sha256(raw).hexdigest(), rows


def decide(rows):
    reasons = {name: [] for name in CHECKS}
    changes, risks = [], set()
    for path, origin, modes, _ in rows:
        name = os.fsdecode(path)
        checks = TRIGGERS.get(name, ())
        if not checks and (name.startswith('android/app/res/') or name.endswith('/AndroidManifest.xml')):
            checks = PACKAGE
        # Never echo arbitrary filenames, including control bytes, secrets or user documents.
        label = name if name in TRIGGERS else 'path-sha256:' + hashlib.sha256(path).hexdigest()
        changes.append({'path': label, 'layers': origin, 'modes': modes})
        for key in checks:
            reasons[key].append(label)
        if not checks:
            risks.add('unmapped-or-shared')
        if name in ('scripts/plan-local-verification.py', 'tests/verification_plan_test.py'):
            risks.add('planner-policy-change')
        if 'verifyApkChecker' in checks:
            risks.add('package-policy')
        if name != APP + 'ImeCardGesture.kt':
            risks.add('outside-reviewed-leaf')
        if len(set(modes)) != 1 or not set(modes) <= REGULAR:
            risks.add('membership-mode-or-type')
        if 'uncertain-index' in origin or 'ignored-input' in origin or not name.isprintable():
            risks.add('uncertain-input')
    selected = [dict(id=k, because=v, **CHECKS[k]) for k, v in reasons.items() if v]
    status = 'NO_DELTA' if not rows else 'WIDE' if risks else 'LEAF_HINT'
    return dict(scope=status, risks=sorted(risks), changes=changes, selected=selected,
                selected_count=len(selected), change_count=len(rows))


def plan(base):
    if git('rev-parse', '--show-prefix') != b'\n' or git('rev-parse', '--is-inside-work-tree') != b'true\n':
        raise ValueError('worktree root required')
    tree = resolve(base)
    # Tree objects are immutable. Read each once but recheck the live HEAD and both mutable layers.
    head = git('rev-parse', '--verify', 'HEAD').decode().strip()
    entries = tree_entries(tree)
    committed = entries if base == head else tree_entries(head)
    first = snapshot(entries, head, committed)
    if first != snapshot(entries, head, committed) or git('rev-parse', '--verify', 'HEAD').decode().strip() != head:
        raise ValueError('snapshot changed')
    head, index, rows = first
    fingerprint = hashlib.sha256(repr(first).encode()).hexdigest()
    return dict(base=base, base_tree=tree, head=head, index_metadata_sha256=index,
                snapshot_metadata_sha256=fingerprint, **decide(rows))


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('--base', required=True, help='trusted full commit or tree object ID')
    args = parser.parse_args()
    report = dict(schema=1, policy='initial-four-contracts-v1', kind='SHADOW_ONLY', validation='NOT_RUN', reuse=False,
                  coverage='limited path hints; ABI, transitive inputs and external assets not verified',
                  prerequisite='review impact and inputs; fresh evidence directory and heavy lease for compilation',
                  release='full required; no gate waived',
                  escalation='WIDE/UNKNOWN: review and full; LEAF_HINT: confirm interface, owners and consumers first')
    try:
        report.update(plan(args.base))
    except (OSError, ValueError, subprocess.SubprocessError):
        report.update(scope='UNKNOWN', risks=['invalid-base-or-unstable-git-metadata'], selected=[],
                      selected_count=0, change_count=None, changes=[])
    print(json.dumps(report, sort_keys=True, indent=2))
    return 2 if report['scope'] == 'UNKNOWN' else 0


if __name__ == '__main__':
    sys.exit(main())
