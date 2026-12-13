#!/usr/bin/env python3
"""Shadow selector contracts on isolated, synthetic Git repositories; no selected checks run."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / 'scripts/plan-local-verification.py'
SPEC = importlib.util.spec_from_file_location('planner', SCRIPT)
planner = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(planner)
APP = 'android/app/src/org/llmasr/minimal/'
GESTURE = APP + 'ImeCardGesture.kt'
ACTIVITY = APP + 'ModelManagementActivity'
GRAPH = APP + 'AppGraph.kt'
MANIFEST = 'android/app/AndroidManifest.xml'
ENV = {'PATH': os.environ['PATH'], 'GIT_CONFIG_GLOBAL': os.devnull, 'GIT_CONFIG_NOSYSTEM': '1',
       'LC_ALL': 'C', 'GIT_ALLOW_PROTOCOL': ''}


class Repository(unittest.TestCase):
    def git(self, *args):
        return subprocess.check_output(['git', '-c', 'core.hooksPath=/dev/null', '-c', 'user.name=fixture',
                                        '-c', 'user.email=fixture@example.invalid', *args],
                                       cwd=self.root, env=ENV, timeout=5).decode().strip()

    def put(self, path, text='fixture'):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)
        return file

    def commit(self):
        self.git('add', '--all')
        self.git('commit', '-qm', 'synthetic fixture')
        return self.git('rev-parse', 'HEAD')

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix='verification-plan-')
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.git('init', '--quiet', '--template=')
        self.put('.gitignore', '.work/\n*.ignored\n')
        for path in (GESTURE, ACTIVITY + '.java', GRAPH, MANIFEST, 'scripts/verify-gradle-apk.py'):
            self.put(path)
        self.base = self.commit()

    def invoke(self, base=None, code=0):
        index = self.root / '.git/index'
        before = index.read_bytes(), index.stat().st_mtime_ns
        flags = ['-I', '-B', '-S'] + ['-O'] * sys.flags.optimize
        result = subprocess.run([sys.executable, *flags, str(SCRIPT), '--base', base or self.base],
                                cwd=self.root, env=ENV, capture_output=True, timeout=10)
        self.assertEqual(result.args.count('-O'), sys.flags.optimize)
        self.assertEqual(result.returncode, code, result.stderr)
        self.assertEqual(before, (index.read_bytes(), index.stat().st_mtime_ns))
        data = json.loads(result.stdout)
        self.assertEqual(data['kind'], 'SHADOW_ONLY')
        self.assertEqual(data['validation'], 'NOT_RUN')
        self.assertIs(data['reuse'], False)
        self.assertEqual(data['selected_count'], len(data['selected']))
        self.assertNotIn('PASS', result.stdout.decode())
        return data

    def selected(self, data):
        return {item['id'] for item in data['selected']}

    def test_history_v35_activity_rename_both_owners(self):
        # v35 R2: Java -> Kotlin changed the callback spelling; do not depend on the fixed test diff.
        (self.root / (ACTIVITY + '.java')).rename(self.root / (ACTIVITY + '.kt'))
        self.git('add', '--all')
        d = self.invoke()
        self.assertEqual({c['path'] for c in d['changes']}, {ACTIVITY + ext for ext in ('.kt', '.java')})
        self.assertEqual(d['scope'], 'WIDE')
        self.assertEqual(self.selected(d), {'activity'})
        self.assertIn('tests/activity_window_source_test.py', d['selected'][0]['argv'])

    def test_history_v36_r5_unseen_runtime_requires_real_graph(self):
        self.put(GRAPH, 'MeloRuntime.get(appContext)')
        self.put(APP + 'tts/MeloRuntime.kt')
        d = self.invoke()
        self.assertEqual(d['scope'], 'WIDE')
        self.assertEqual(self.selected(d), {'graph'})
        self.assertEqual(len(d['selected'][0]['because']), 2)
        self.assertIn('--switches-only', d['selected'][0]['argv'])
        self.assertIn('tests/backend_settings_activity_test.py', d['selected'][0]['argv'])

    def test_history_v36_r6_binding_needs_current_apk(self):
        self.put('scripts/verify-gradle-apk.py', 'raise Exception("must not execute")')
        self.put('scripts/tts_provider_policy.py')
        self.put('android/app/res/xml/melo_tts_engine.xml')
        d = self.invoke()
        self.assertEqual(self.selected(d), {'verifyBuildInputs', 'verifyApkChecker'})
        self.assertIn('package-policy', d['risks'])
        self.assertTrue(all('requires' in c and 'argv' not in c for c in d['selected']))
        self.put(MANIFEST, 'changed')
        self.assertEqual(self.selected(self.invoke()), {'activity', 'verifyBuildInputs', 'verifyApkChecker'})

    def test_commit_tree_index_and_worktree_are_not_collapsed(self):
        tree = self.git('rev-parse', 'HEAD^{tree}')
        self.put(GESTURE, 'committed')
        head = self.commit()
        self.put(GESTURE, 'staged')
        self.git('add', '--', GESTURE)
        self.put(GESTURE)  # Net diff against the original baseline is empty.
        d = self.invoke()
        self.assertEqual(d['base_tree'], tree)
        self.assertEqual(d['head'], head)
        self.assertEqual(d['changes'][0]['layers'], ['committed', 'index', 'worktree'])
        self.assertEqual(d['scope'], 'LEAF_HINT')
        self.assertEqual(self.selected(d), {'gesture', 'compose'})
        self.assertEqual(d, self.invoke())
        self.assertEqual(self.invoke(tree)['changes'], d['changes'])

    def test_untracked_nul_names_are_opaque_and_not_executable(self):
        self.put(GESTURE, 'changed')
        self.put('secret\n\t$(touch MARKER)')
        self.put('tests/unknown.py', 'open("MARKER", "w").close()')
        self.put('tests/NewCaller.java')
        self.put('scripts/plan-local-verification.py')
        d = self.invoke()
        self.assertEqual(d['change_count'], 5)
        self.assertEqual(d['scope'], 'WIDE')
        self.assertIn('planner-policy-change', d['risks'])
        self.assertIn('uncertain-input', d['risks'])
        self.assertNotIn('secret', json.dumps(d))
        self.assertFalse((self.root / 'MARKER').exists())

    def test_delete_rename_unstaged_mode_and_type(self):
        file = self.root / GESTURE
        file.chmod(0o755)
        self.assertEqual(self.invoke()['changes'][0]['modes'][-1], '100755')
        self.assertEqual(self.invoke()['scope'], 'WIDE')
        file.rename(self.root / 'new.kt')
        d = self.invoke()
        self.assertEqual(d['change_count'], 2)
        self.assertEqual(self.selected(d), {'gesture', 'compose'})
        file.symlink_to(self.root / 'new.kt')
        self.assertIn('special', next(row for row in self.invoke()['changes'] if row['path'] == GESTURE)['modes'])

    def test_no_delta_ignored_cache_and_hidden_source(self):
        self.put('.work/old-receipt.json', '{"validation":"PASS"}')
        self.assertEqual(self.invoke()['scope'], 'NO_DELTA')
        self.put('tests/member.ignored')
        d = self.invoke()
        self.assertEqual(d['scope'], 'WIDE')
        self.assertEqual(d['changes'][0]['layers'], ['ignored-input'])

    def test_untrusted_index_and_shared_inputs(self):
        self.git('update-index', '--assume-unchanged', GESTURE)
        self.assertIn('uncertain-index', self.invoke()['changes'][0]['layers'])
        self.git('update-index', '--no-assume-unchanged', GESTURE)
        for path in ('tests/fixtures/new.kt', 'tests/host_kotlin.py', 'scripts/compile-jvm-sources.sh',
                     APP + 'task/TaskCoordinator.kt', 'tests/verification_plan_test.py'):
            self.put(path)
            d = self.invoke()
            self.assertEqual(d['scope'], 'WIDE')
            (self.root / path).unlink()

    def test_modified_same_size_restored_mtime_and_intermediate_symlink(self):
        gesture = self.root / GESTURE
        original = gesture.stat()
        self.put(GESTURE, 'changed')
        os.utime(gesture, ns=(original.st_atime_ns, original.st_mtime_ns))
        self.assertEqual(self.selected(self.invoke()), {'gesture', 'compose'})
        parent = self.root / 'android/app/src'
        parent.rename(self.root / '.work-src')
        parent.symlink_to(self.root / '.work-src')
        d = self.invoke()
        self.assertEqual(d['scope'], 'WIDE')
        self.assertEqual(next(c for c in d['changes'] if c['path'] == GESTURE)['modes'][-1], 'special')

    def test_lookup_reopens_replaced_parent_and_keeps_snapshot_root(self):
        root = os.open(self.root, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, root)
        path = os.fsencode(GESTURE)
        original = planner.work_stat(path, root)
        parent = (self.root / GESTURE).parent
        parent.rename(self.root / 'old-parent')
        self.assertEqual(planner.work_stat(path, root)[0], 'absent')
        self.put(GESTURE)
        self.assertNotEqual(planner.work_stat(path, root), original)
        parent.rename(self.root / 'new-parent')
        parent.symlink_to(self.root / 'old-parent')
        self.assertEqual(planner.work_stat(path, root)[0], 'special')
        self.assertEqual(planner.work_stat(b'.gitignore', root)[0], '100644')
        self.assertTrue(os.path.samestat(os.fstat(root), self.root.stat()))

    def test_staged_delete_then_recreate_is_not_clean(self):
        self.git('rm', '-q', '--', GESTURE)
        self.put(GESTURE)
        d = self.invoke()
        self.assertEqual(d['scope'], 'WIDE')
        self.assertEqual(d['changes'][0]['layers'], ['index', 'untracked'])
        self.assertEqual(self.selected(d), {'gesture', 'compose'})

    def test_no_diff_filter_or_fsmonitor(self):
        self.put('.gitattributes', '*.kt filter=mine\n')
        self.git('config', 'filter.mine.clean', 'touch MARKER; cat')
        self.git('config', 'core.fsmonitor', str(self.put('monitor', '#!/bin/sh\ntouch MARKER\n')))
        (self.root / 'monitor').chmod(0o755)
        self.put(GESTURE, 'new')
        self.assertEqual(self.selected(self.invoke()), {'gesture', 'compose'})
        self.assertFalse((self.root / 'MARKER').exists())

    def test_reject_invalid_baseline_and_unstable_metadata(self):
        for value in ('HEAD', self.base[:10], 'f' * len(self.base), self.git('rev-parse', 'HEAD:' + GRAPH)):
            self.assertEqual(self.invoke(value, 2)['scope'], 'UNKNOWN')
        with patch.object(planner, 'git', side_effect=[b'\n', b'true\n', b'head\n']), \
                patch.object(planner, 'resolve', return_value='tree'), patch.object(planner, 'tree_entries'), \
                patch.object(planner, 'snapshot', side_effect=[('a', 'x', []), ('a', 'y', [])]):
            with self.assertRaisesRegex(ValueError, 'snapshot changed'):
                planner.plan(self.base)
        for broken in (b'not NUL terminated', b'\0'):
            with self.assertRaises(ValueError):
                planner.index_entries(broken)


if __name__ == '__main__':
    unittest.main(verbosity=2)
