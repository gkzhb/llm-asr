#!/usr/bin/env python3
"""Fail-closed source preparation tests against the production module."""
import importlib.util
import contextlib
import os
import io
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('native_sources', ROOT / 'scripts/prepare-native-sources.py')
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


class SourcesTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        # Small archive fixtures use their own lock; real committed lock is tested separately.
        self.lock_check = patch.object(m, 'locked_trees')
        self.lock_check.start()
        self.addCleanup(self.lock_check.stop)
        self.patch_check = patch.object(m, 'validate_patch_lock', side_effect=lambda: {p: m.sha(ROOT / 'patches' / p) for p in m.PATCHES})
        self.patch_check.start()
        self.addCleanup(self.patch_check.stop)

    def archive(self, members):
        path = self.root / 'source.tar.gz'
        with tarfile.open(path, 'w:gz') as tar:
            for name, contents, kind in members:
                info = tarfile.TarInfo(name)
                if kind == 'link':
                    info.type = tarfile.SYMTYPE
                    info.linkname = '/outside'
                    tar.addfile(info)
                elif kind == 'fifo':
                    info.type = tarfile.FIFOTYPE
                    tar.addfile(info)
                else:
                    info.size = len(contents)
                    tar.addfile(info, io.BytesIO(contents))
        return path

    def test_extract_regular_without_upstream_links_or_private(self):
        archive = self.archive([('repo/include/file', b'public', 'file'),
                                ('repo/link', b'', 'link'),
                                ('repo/source/internal/private', b'restricted', 'file')])
        output = self.root / 'out'
        m.extract(archive, output)
        self.assertEqual((output / 'include/file').read_bytes(), b'public')
        self.assertFalse((output / 'link').exists())
        self.assertFalse((output / 'source/internal').exists())

    def test_archive_parent_traversal(self):
        archive = self.archive([('repo/../../escape', b'bad', 'file')])
        with self.assertRaisesRegex(ValueError, 'Unsafe archive'):
            m.extract(archive, self.root / 'out')
        self.assertFalse((self.root / 'escape').exists())

    def test_duplicate_and_special_members(self):
        for members in [[('repo/file', b'x', 'file'), ('repo/file', b'y', 'file')],
                        [('repo/fifo', b'', 'fifo')]]:
            with self.subTest(members=members):
                archive = self.archive(members)
                with self.assertRaisesRegex(ValueError, 'Unsupported/duplicate'):
                    m.extract(archive, self.root / ('out' + str(len(members))))

    def test_bad_archive_hash_before_output(self):
        archive = self.archive([('repo/file', b'x', 'file')])
        with patch.dict(m.ARCHIVES, {'mnn': (archive.name, '0' * 64)}, clear=True):
            with self.assertRaisesRegex(ValueError, 'hash mismatch'):
                m.prepare(self.root, self.root / 'out')
        self.assertFalse((self.root / 'out').exists())

    def test_real_prepare_recheck_and_drift(self):
        archive = self.archive([('repo/file', b'x', 'file')])
        with patch.dict(m.ARCHIVES, {'mnn': (archive.name, m.sha(archive))}, clear=True), \
             patch.object(m, 'PATCHES', []):
            output = self.root / 'out'
            m.prepare(self.root, output)
            before = (output / 'mnn/file').stat().st_mtime_ns
            m.prepare(self.root, output)
            self.assertEqual((output / 'mnn/file').stat().st_mtime_ns, before)
            (output / 'mnn/file').write_bytes(b'drift')
            with self.assertRaisesRegex(ValueError, 'source drift'):
                m.prepare(self.root, output)
            self.assertEqual((output / 'mnn/file').read_bytes(), b'drift')

    def test_source_symlink_and_parent_hop(self):
        target = self.root / 'target'
        target.mkdir()
        (self.root / 'link').symlink_to(target)
        for path in [self.root / 'link/out', self.root / 'target/../out']:
            with self.subTest(path=path):
                with self.assertRaises(ValueError):
                    m.prepare(self.root, path)
        self.assertEqual(list(target.iterdir()), [])

    def test_exact_patch_lock_mapping(self):
        self.patch_check.stop()
        lock = json.loads((ROOT / 'native/source-lock.json').read_text())
        # Exact audited six-patch source identity is now admitted; validate the
        # actual lock, not a synthetic replacement. Binary identity stays separate.
        expected = {p: m.sha(ROOT / 'patches' / p) for p in m.PATCHES}
        self.assertEqual(lock['patches'], expected)
        m.validate_patch_lock()
        for modified in [dict(lock, patches={}), dict(lock, patches={**lock['patches'], 'extra.patch': '0'*64}),
                         dict(lock, patches={k:v for k,v in lock['patches'].items() if k != 'mnn-asr-request-cleanup.patch'})]:
            with patch.object(m, 'read_source_lock', return_value=modified):
                with self.assertRaisesRegex(ValueError, 'Patch lock mismatch'): m.validate_patch_lock()

    def test_backend_patch_exact_upstream_scope(self):
        primary = (ROOT / 'patches/mnn-asr-primary-runtime.patch').read_text()
        isolation = (ROOT / 'patches/mnn-asr-opencl-isolation.patch').read_text()
        def members(text):
            return [part.splitlines()[0] for part in text.split('--- a/')[1:]]
        self.assertEqual(set(members(primary)), {'transformers/llm/engine/include/llm/llm.hpp', 'transformers/llm/engine/src/llm.cpp'})
        expected = {'CMakeLists.txt', 'include/MNN/expr/Scope.hpp', 'include/MNN/expr/Executor.hpp', 'express/Executor.cpp', 'source/core/Backend.hpp',
                    'source/backend/opencl/core/OpenCLBackend.hpp', 'source/backend/opencl/core/OpenCLBackend.cpp',
                    'source/backend/opencl/core/runtime/OpenCLRuntime.hpp', 'source/backend/opencl/core/runtime/OpenCLRuntime.cpp',
                    'transformers/llm/engine/include/llm/llm.hpp', 'transformers/llm/engine/src/llm.cpp',
                    'source/backend/cpu/CPUBackend.hpp',
                    'source/backend/opencl/execution/buffer/AttentionBufExecution.hpp',
                    'source/backend/opencl/execution/buffer/AttentionBufExecution.cpp'}
        self.assertEqual(len(expected), 14)
        self.assertEqual(set(members(isolation)), expected)
        self.assertEqual(len(members(isolation)), len(expected))
        self.assertIn('if (!ok) return false;', isolation)
        self.assertIn('LLM_ASR_TERMINAL_DRAIN_PROBE', isolation)
        self.assertIn('MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS', isolation)
        self.assertIn('asrPrepareTerminalCache', isolation)
        self.assertNotIn('const auto runtimes = Executor::getRuntime()', isolation)
        self.assertIn('ExecutorScope::Current() != mExecutor || !supportsRequestCleanup() ||', isolation)
        self.assertIn('primaryBackend() != MNN_FORWARD_OPENCL || processorBackend() != MNN_FORWARD_CPU', isolation)
        self.assertIn('if (!completeAsrWork()) return AsrCompletion::UNCONFIRMED;', isolation)

    def test_request_patch_six_members_normal_module_contract(self):
        text = (ROOT / 'patches/mnn-asr-request-cleanup.patch').read_text()
        members = [part.splitlines()[0] for part in text.split('--- a/')[1:]]
        self.assertEqual(len(members), 6)
        self.assertTrue(all(path.startswith('transformers/llm/engine/') for path in members))
        self.assertEqual(len(set(members)), 6)
        self.assertNotIn('clearRequestInputs', text)
        self.assertNotIn('CPUAttention.hpp', text)
        lock = json.loads((ROOT / 'native/source-lock.json').read_text())
        self.assertEqual(lock['patches']['mnn-asr-request-cleanup.patch'], m.sha(ROOT / 'patches/mnn-asr-request-cleanup.patch'))
        app = (ROOT / 'android/app/build.gradle.kts').read_text()
        root = (ROOT / 'build.gradle.kts').read_text()
        self.assertIn('rootProject.extra["approvedNativeSource"]', app)
        self.assertIn('approvedNativePath("--print-approved-root")', root)
        self.assertIn('approvedNativeSource.get().resolve("mnn")', root)
        for filename in ('android/app/build.gradle.kts', 'android/test-host/build.gradle.kts'):
            self.assertIn('storeFile = approvedDebugKeyFile.get()', (ROOT / filename).read_text())
        # Static wiring only, not actual Gradle provider/configuration execution.

    def test_actual_committed_source_lock(self):
        self.lock_check.stop()
        trees = {name: {} for name in m.ARCHIVES}
        with self.assertRaisesRegex(ValueError, 'committed source lock'):
            m.locked_trees(trees)

    def test_modified_report_cannot_bypass_committed_tree_lock(self):
        archive = self.archive([('repo/file', b'x', 'file')])
        with patch.dict(m.ARCHIVES, {'mnn': (archive.name, m.sha(archive))}, clear=True), \
             patch.object(m, 'PATCHES', []):
            output = self.root / 'out'
            m.prepare(self.root, output)
            (output / 'mnn/file').write_bytes(b'changed')
            report = json.loads((output / 'sources.json').read_text())
            report['trees']['mnn'] = m.inventory(output / 'mnn')
            (output / 'sources.json').write_text(json.dumps(report))
            self.lock_check.stop()
            with self.assertRaisesRegex(ValueError, 'committed source lock'):
                m.validate(output)

    def test_added_source_or_symlink_rejected(self):
        archive = self.archive([('repo/file', b'x', 'file')])
        with patch.dict(m.ARCHIVES, {'mnn': (archive.name, m.sha(archive))}, clear=True), \
             patch.object(m, 'PATCHES', []):
            output = self.root / 'out'
            m.prepare(self.root, output)
            extra = output / 'mnn/extra'
            extra.write_bytes(b'extra')
            with self.assertRaisesRegex(ValueError, 'source drift'):
                m.validate(output)
            extra.unlink()
            extra.symlink_to(archive)
            with self.assertRaisesRegex(ValueError, 'symlink'):
                m.validate(output)


class ApprovedLocationTests(unittest.TestCase):
    """Compact authored policy/report/key-stat fixtures; never access the real key/tree."""
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix='approved-root-')
        self.addCleanup(self.directory.cleanup)
        self.base = Path(self.directory.name)
        self.repo = self.base / 'feature'
        self.source = self.base / 'canonical/.work/lz8-native/sources'
        for name in m.ARCHIVES:
            (self.source / name).mkdir(parents=True)
        (self.repo / 'native').mkdir(parents=True)
        (self.repo / 'gradle').mkdir()
        (self.repo / 'patches').mkdir()
        for name in m.PATCHES:
            (self.repo / 'patches' / name).write_bytes(b'authored patch fixture')
        self.report = {'schema': 1, 'trees': {name: {'fixture': '1' * 64} for name in m.ARCHIVES},
                       'archives': {name: value[1] for name, value in m.ARCHIVES.items()},
                       'patches': {name: m.sha(self.repo / 'patches' / name) for name in m.PATCHES}}
        self.profile = {'schema': 2, 'status': 'ADOPTED', 'source_root': str(self.source)}
        self.lock = {'schema': 1, 'tree_sha256': {name: m.tree_sha(files) for name, files in self.report['trees'].items()},
                     'patches': self.report['patches']}
        self.write_policy()
        self.root_patch = patch.object(m, 'ROOT', self.repo)
        self.root_patch.start(); self.addCleanup(self.root_patch.stop)
        self.env = patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': ''})
        self.env.start(); self.addCleanup(self.env.stop)

    def write_policy(self):
        for name, value in [('native/object-inventory.json', self.profile), ('native/source-lock.json', self.lock)]:
            (self.repo / name).write_text(json.dumps(value))
        self.write_report()
        pins = {name: m.sha(self.repo / name) for name in ('native/object-inventory.json', 'native/source-lock.json')}
        (self.repo / 'gradle/baseline-inputs.json').write_text(json.dumps({'schema': 1, 'files': pins}))

    def write_report(self):
        (self.source / 'sources.json').write_text(json.dumps(self.report))

    def test_source_and_default_key_no_io(self):
        self.assertEqual(m.approved_source_root(), self.source)
        # No source preparation/live tree hashing or missing-local-key check on default configuration.
        with patch.object(m, 'validate', side_effect=AssertionError('no live tree validation in locator')):
            self.assertEqual(m.approved_source_root(), self.source)
        with patch.object(Path, 'open', side_effect=AssertionError('default key locator must not open')):
            self.assertEqual(m.approved_debug_key_path(), self.repo / '.cache/android-signing/debug.p12')
        with patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': '0'}):
            self.assertEqual(m.approved_debug_key_path(), self.repo / '.cache/android-signing/debug.p12')
        with patch.object(m, 'ROOT', self.source.parents[2]):
            # The same layout derives main's original local key (default does not require policy access).
            self.assertEqual(m.approved_debug_key_path(), self.source.parents[2] / '.cache/android-signing/debug.p12')

    def test_pins_before_root_parse(self):
        p = self.repo / 'native/object-inventory.json'
        p.write_text(json.dumps(dict(self.profile, source_root=str(self.base / 'unapproved'))))
        with self.assertRaisesRegex(ValueError, 'policy pin mismatch'):
            m.approved_source_root()
        self.write_policy()
        p = self.repo / 'native/source-lock.json'; p.write_bytes(p.read_bytes() + b' ')
        with self.assertRaisesRegex(ValueError, 'policy pin mismatch'):
            m.approved_source_root()

    def test_policy_status_schema_and_path(self):
        for key, value, diagnostic in [('status', 'DRAFT', 'schema/status'), ('schema', 1, 'schema/status'), ('schema', True, 'schema/status'),
                ('source_root', '', 'root malformed'), ('source_root', 'relative', 'root malformed'),
                ('source_root', str(self.source) + '/..', 'Parent traversal'),
                ('source_root', str(self.source) + '/', 'root malformed'),
                ('source_root', str(self.source) + ' bad', 'root malformed')]:
            with self.subTest(key=key, value=value):
                old = self.profile[key]; self.profile[key] = value; self.write_policy()
                try:
                    with self.assertRaisesRegex(ValueError, diagnostic): m.approved_source_root()
                finally:
                    self.profile[key] = old; self.write_policy()

    def test_duplicate_json_and_unknown_report(self):
        for relative, text, diagnostic in [('gradle/baseline-inputs.json', '{"schema":1,"schema":1}', 'Duplicate'),
                ('native/object-inventory.json', '{"schema":2,"schema":2}', 'Duplicate')]:
            p = self.repo / relative; original = p.read_bytes(); p.write_text(text)
            if relative.startswith('native/'):
                baseline = self.repo / 'gradle/baseline-inputs.json'; data = json.loads(baseline.read_text())
                data['files'][relative] = m.sha(p); baseline.write_text(json.dumps(data))
            try:
                with self.assertRaisesRegex(ValueError, diagnostic): m.approved_source_root()
            finally:
                p.write_bytes(original); self.write_policy()
        for key, value, diagnostic in [('schema', 9, 'report schema'), ('archives', {}, 'archive mismatch'),
                ('trees', {}, 'trees malformed'), ('trees', {name: {} for name in m.ARCHIVES}, 'tree lock mismatch'),
                ('patches', {}, 'patch lock mismatch')]:
            with self.subTest(key=key):
                old = self.report[key]; self.report[key] = value; self.write_report()
                try:
                    with self.assertRaisesRegex(ValueError, diagnostic): m.approved_source_root()
                finally:
                    self.report[key] = old; self.write_report()

    def test_missing_links_and_patch_drift(self):
        report = self.source / 'sources.json'; original = report.read_bytes(); report.unlink()
        with self.assertRaisesRegex(ValueError, 'metadata file missing'): m.approved_source_root()
        report.write_bytes(original)
        for target in [report, self.source / 'mnn', self.source, self.source.parent]:
            saved = target.with_name(target.name + '-saved'); target.rename(saved); target.symlink_to(saved)
            try:
                with self.assertRaisesRegex(ValueError, 'Symlink'): m.approved_source_root()
            finally:
                target.unlink(); saved.rename(target)
        target = self.source / 'kleidiai'; target.rmdir()
        with self.assertRaisesRegex(ValueError, 'directory missing'): m.approved_source_root()
        target.mkdir()
        target = self.repo / 'patches' / m.PATCHES[0]; target.write_bytes(b'drift')
        with self.assertRaisesRegex(ValueError, 'patch lock mismatch'): m.approved_source_root()

    def test_explicit_key_stat_only_and_rejections(self):
        key = self.source.parents[2] / '.cache/android-signing/debug.p12'
        key.parent.mkdir(parents=True); key.write_bytes(b'')
        original_open = Path.open
        def guarded(path, *args, **kwargs):
            if path == key: raise AssertionError('key content must never open')
            return original_open(path, *args, **kwargs)
        with patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': '1'}), patch.object(Path, 'open', guarded):
            self.assertEqual(m.approved_debug_key_path(), key)
            key.unlink()
            with self.assertRaisesRegex(ValueError, 'key missing'): m.approved_debug_key_path()
            key.mkdir()
            with self.assertRaisesRegex(ValueError, 'must be regular'): m.approved_debug_key_path()
            key.rmdir(); key.symlink_to(self.base / 'absent')
            with self.assertRaisesRegex(ValueError, 'Symlink'): m.approved_debug_key_path()
        for flag in ('yes', 'true', '2', ' 1', '1\n'):
            with patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': flag}):
                with self.assertRaisesRegex(ValueError, 'flag must be'): m.approved_debug_key_path()

    def test_key_ancestor_layout_and_report_shapes(self):
        key = self.source.parents[2] / '.cache/android-signing/debug.p12'
        key.parent.mkdir(parents=True); key.write_bytes(b'')
        with patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': '1'}):
            cache = key.parents[1]; saved = cache.with_name('cache-saved'); cache.rename(saved); cache.symlink_to(saved)
            try:
                with self.assertRaisesRegex(ValueError, 'Symlink'): m.approved_debug_key_path()
            finally:
                cache.unlink(); saved.rename(cache)
            old_source = self.source; moved = old_source.with_name('wrong-layout'); old_source.rename(moved)
            self.source = moved; self.profile['source_root'] = str(moved); self.write_policy()
            try:
                with self.assertRaisesRegex(ValueError, 'source layout mismatch'): m.approved_debug_key_path()
            finally:
                moved.rename(old_source); self.source = old_source; self.profile['source_root'] = str(old_source); self.write_policy()
        for raw, diagnostic in [('[]', 'object required'), ('{"schema":1,"schema":1}', 'Duplicate'),
                                ('{"schema":NaN}', 'Invalid native metadata constant')]:
            (self.source / 'sources.json').write_text(raw)
            with self.assertRaisesRegex(ValueError, diagnostic): m.approved_source_root()
            self.write_report()
        for relative in ('native/object-inventory.json', 'native/source-lock.json'):
            path = self.repo / relative; saved = path.with_name(path.name + '-saved'); path.rename(saved); path.symlink_to(saved)
            try:
                with self.assertRaisesRegex(ValueError, 'Symlink'): m.approved_source_root()
            finally:
                path.unlink(); saved.rename(path)

    def test_two_exact_key_layouts_stat_only_and_bad_layouts(self):
        original_source = self.source
        original_open = Path.open
        for namespace in ('lz8-native', 'clq-native'):
            with self.subTest(namespace=namespace):
                self.source = self.base / ('layout-' + namespace) / '.work' / namespace / 'sources'
                for name in m.ARCHIVES: (self.source / name).mkdir(parents=True)
                self.profile['source_root'] = str(self.source); self.write_policy()
                key = self.source.parents[2] / '.cache/android-signing/debug.p12'
                key.parent.mkdir(parents=True); key.write_bytes(b'')
                def guarded(path, *args, **kwargs):
                    if path == key: raise AssertionError('fixture key bytes must not open')
                    return original_open(path, *args, **kwargs)
                with patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': '1'}), patch.object(Path, 'open', guarded):
                    self.assertEqual(m.approved_debug_key_path(), key)
                    parent = key.parent; saved = parent.with_name('signing-saved')
                    parent.rename(saved); parent.symlink_to(saved)
                    try:
                        with self.assertRaisesRegex(ValueError, 'Symlink'): m.approved_debug_key_path()
                    finally:
                        parent.unlink(); saved.rename(parent)
                    key.unlink()
                    with self.assertRaisesRegex(ValueError, 'key missing'): m.approved_debug_key_path()
                for suffix in [('.work', 'wrong-native', 'sources'), ('.work', namespace, 'wrong-suffix'),
                               ('.work', namespace, 'nested', 'sources')]:
                    wrong = self.base / ('bad-' + namespace) / Path(*suffix)
                    for name in m.ARCHIVES: (wrong / name).mkdir(parents=True, exist_ok=True)
                    self.source = wrong; self.profile['source_root'] = str(wrong); self.write_policy()
                    with patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': '1'}):
                        with self.assertRaisesRegex(ValueError, 'source layout mismatch'): m.approved_debug_key_path()
                # Even flag1 must reject a stale pin before parsing malicious root/report.
                policy = self.repo / 'native/object-inventory.json'; policy.write_text('{not valid JSON')
                with patch.dict(os.environ, {'LLM_ASR_USE_CANONICAL_DEBUG_KEY': '1'}):
                    with self.assertRaisesRegex(ValueError, 'policy pin mismatch'): m.approved_debug_key_path()
        self.source = original_source; self.profile['source_root'] = str(original_source); self.write_policy()

    def test_cli_process_root_current_source_and_errors(self):
        # Only this script is copied; ROOT derives from fixture, no real vendor/key access.
        script = self.repo / 'scripts/prepare-native-sources.py'; script.parent.mkdir()
        script.write_bytes((ROOT / 'scripts/prepare-native-sources.py').read_bytes())
        result = subprocess.run([sys.executable, '-B', str(script), '--print-approved-root'],
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, str(self.source) + '\n')
        target = self.repo / 'native/object-inventory.json'; target.write_text('{}')
        result = subprocess.run([sys.executable, '-B', str(script), '--print-approved-root'],
                                capture_output=True, text=True, timeout=15)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, '')
        self.assertIn('policy pin mismatch', result.stderr)

    def test_cli_single_line_and_conflicts(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output): m.main(['--print-approved-root'])
        self.assertEqual(output.getvalue(), str(self.source) + '\n')
        output = io.StringIO()
        with contextlib.redirect_stdout(output): m.main(['--print-debug-key'])
        self.assertEqual(output.getvalue(), str(self.repo / '.cache/android-signing/debug.p12') + '\n')
        for args in [[], ['--print-approved-root', '--check'], ['--print-debug-key', '--output', 'out'],
                     ['--print-approved-root', '--cache', 'cache'], ['--print-approved-root', '--print-debug-key']]:
            with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as failure: m.main(args)
            self.assertEqual(failure.exception.code, 2)


if __name__ == '__main__':
    unittest.main()
