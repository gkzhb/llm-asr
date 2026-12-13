#!/usr/bin/env python3
"""Fail-closed checks over an existing public development APK; no device/key access."""
import fcntl
import importlib.util
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
spec = importlib.util.spec_from_file_location('gradle_apk_verify', ROOT / 'scripts/verify-gradle-apk.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def assert_native_lease(case, build, lease_fd):
    # Observe the real lease at the actual native verifier call boundary, not a
    # mocked lock or a lock-file-exists proxy for generation ownership.
    lock = build / '.artifact-build.lock'
    held, actual = os.fstat(lease_fd), lock.stat()
    case.assertEqual((held.st_dev, held.st_ino), (actual.st_dev, actual.st_ino))
    info = Path('/proc/self/fdinfo/' + str(lease_fd)).read_text()
    case.assertTrue(any('FLOCK' in line and 'WRITE' in line
                        for line in info.splitlines() if line.startswith('lock:')))
    competing = os.open(lock, os.O_RDWR)
    try:
        with case.assertRaises(BlockingIOError):
            fcntl.flock(competing, fcntl.LOCK_EX | fcntl.LOCK_NB)
    finally:
        os.close(competing)


class ComposeManifestPolicyTests(unittest.TestCase):
    def test_inspection_artifacts_not_runtime(self):
        self.assertFalse(module.has_inspector_jar(['classes.dex','assets/COMPOSE-NOTICES.txt']))
        self.assertTrue(module.has_inspector_jar(['META-INF/embedded/inspector.jar']))
        marker = b'Landroidx/inspection/compose/ui/ProguardDetection;'
        self.assertFalse(module.has_inspection_dex({b'Landroidx/compose/material3/SwitchKt;', marker}))
        for inspector in (b'Landroidx/inspection/Inspector;', b'Landroidx/compose/ui/inspection/ComposeLayoutInspector;',
                          marker[:-1] + b'$Other;'):
            self.assertTrue(module.has_inspection_dex({inspector}))

    def test_private_startup_and_negative_permissions_components(self):
        good = '''E: manifest
  E: queries
    E: intent
      E: action
        A: android:name="android.intent.action.TTS_SERVICE"
  E: uses-permission
    A: android:name="android.permission.RECORD_AUDIO"
  E: application
    E: provider
      A: android:name(0x01010003)="androidx.startup.InitializationProvider" (Raw: "androidx.startup.InitializationProvider")
      A: android:authorities="org.llmasr.minimal.androidx-startup"
      A: android:exported(0x01010010)=0x00000000
      E: meta-data
        A: android:name="androidx.emoji2.text.EmojiCompatInitializer"
        A: android:value="androidx.startup"
      E: meta-data
        A: android:name="androidx.lifecycle.ProcessLifecycleInitializer"
        A: android:value="androidx.startup"
    E: service
      A: android:name="org.llmasr.minimal.AsrImeService"
'''
        from tts_provider_policy_test import TREE
        good += TREE[TREE.index('    E: service\n', TREE.index('    E: service\n') + 1):]
        module.check_compose_manifest_budget(good)
        for damaged in [good.replace('TTS_SERVICE', 'VIEW'), good.replace('  E: queries', '  E: queries\n    E: package'),
                        good.replace('    E: intent', '    E: intent\n      E: data'),
                        good.replace('  E: queries', '  E: queries\n  E: queries'),
                        good.replace('      E: action\n', '      E: action\n        E: category\n'),
                        good.replace('  E: queries\n    E: intent\n      E: action\n        A: android:name="android.intent.action.TTS_SERVICE"\n', '')]:
            with self.assertRaisesRegex(ValueError, 'TTS query budget'):
                module.check_compose_manifest_budget(damaged)
            with self.assertRaisesRegex(ValueError, 'TTS query budget'):
                module.check_tts_queries(damaged)
        for damaged in [good.replace('RECORD_AUDIO', 'INTERNET'), good+'  E: permission\n',
                        good+'    E: receiver\n', good+'    E: provider\n', good+'    E: service\n',
                        good.replace('0x00000000', '0xffffffff'),
                        good.replace('org.llmasr.minimal.androidx-startup','foreign.provider'),
                        good.replace('androidx.lifecycle.ProcessLifecycleInitializer','androidx.profileinstaller.ProfileInstallerInitializer')]:
            with self.assertRaisesRegex(ValueError, 'Compose manifest'):
                module.check_compose_manifest_budget(damaged)


class EditorPolicyTests(unittest.TestCase):
    def test_exact_private_editor_and_negative_policies(self):
        valid = ('  E: application\n'
                 '    E: activity\n      A: android:name="org.llmasr.minimal.MainActivity"\n'
                 '    E: activity\n      A: android:name="org.llmasr.minimal.ModelManagementActivity"\n'
                 '    E: activity\n      A: android:name="org.llmasr.minimal.LogsActivity"\n'
                 '    E: activity\n'
                 '      A: android:name="org.llmasr.minimal.ImeTextEditActivity"\n'
                 '      A: android:theme(0x01010000)=@0x0103023d\n'
                 '      A: android:taskAffinity(0x01010012)=""\n'
                 '      A: android:exported=false\n'
                 '      A: android:excludeFromRecents=true\n      A: android:windowSoftInputMode="adjustResize"\n      A: android:enableOnBackInvokedCallback=true\n')
        module.check_private_editor(valid)
        compiled = valid.replace('A: android:', 'A: http://schemas.android.com/apk/res/android:').replace('windowSoftInputMode="adjustResize"', 'windowSoftInputMode(0x0101022b)=0x00000010')
        module.check_private_editor(compiled)
        numeric = compiled.replace('exported=false', 'exported(0x01010010)=0x0').replace('excludeFromRecents=true', 'excludeFromRecents(0x01010017)=0xffffffff').replace('enableOnBackInvokedCallback=true', 'enableOnBackInvokedCallback(0x0101066c)=1')
        module.check_private_editor(numeric)
        raw = compiled.replace('name="org.llmasr.minimal.ImeTextEditActivity"', 'name(0x01010003)="org.llmasr.minimal.ImeTextEditActivity" (Raw: "org.llmasr.minimal.ImeTextEditActivity")')
        module.check_private_editor(raw)
        for key, good, bad in [('exported', 'false', 'true'), ('excludeFromRecents', 'true', 'false'), ('enableOnBackInvokedCallback', 'true', 'false')]:
            needle = 'A: android:' + key + '=' + good
            for malicious in [valid.replace(needle, 'A: android:' + key + '=' + bad) + '      A: evil-android:' + key + '=' + good + '\n',
                              valid.replace(needle, 'A: evil-android:' + key + '=' + good),
                              valid.replace(needle, 'A: ' + key + '=' + good),
                              valid + '      A: http://schemas.android.com/apk/res/android:' + key + '=' + good + '\n',
                              valid.replace(needle, needle + ' trailing'),
                              valid.replace(needle, needle + ' (Raw: "' + bad + '")')]:
                with self.assertRaisesRegex(ValueError, 'Private editor'):
                    module.check_private_editor(malicious)
        for bad in ['', valid + valid, valid.replace('exported=false', 'exported=true'),
                    valid + '      A: android:noHistory=true\n',
                    valid.replace('@0x0103023d', '@0x01030241'),
                    valid.replace('taskAffinity(0x01010012)=""', 'taskAffinity(0x01010012)="org.llmasr.minimal"'),
                    valid.replace('      A: android:exported', '        A: android:exported'),
                    valid + '      E: intent-filter\n', valid + '      A: android:process=":edit"\n',
                    valid + '      A: android:allowTaskReparenting=true\n', valid + '      A: android:launchMode="singleTask"\n',
                    valid + '    E: activity\n      A: android:name="org.llmasr.minimal.Hidden"\n      A: android:exported=true\n',
                    valid + '    E: activity-alias\n      A: android:name="org.llmasr.minimal.HiddenAlias"\n']:
            with self.assertRaisesRegex(ValueError, 'Private editor'):
                module.check_private_editor(bad)


class NativeBoundaryTests(unittest.TestCase):
    """Root admission and real verifier entry boundary; no APK/native tools required."""
    def test_real_verify_uses_approved_root_and_local_build(self):
        import native_sources_test
        fixture = native_sources_test.ApprovedLocationTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        class StopAfterNativeBoundary(Exception):
            pass
        called = []
        def intercept(build, prepared, lease_fd):
            assert_native_lease(self, build, lease_fd)
            called.append((build, prepared))
            self.assertEqual(prepared, fixture.source)
            raise StopAfterNativeBoundary()
        original_loader = importlib.util.spec_from_file_location
        def loader(name, location, *args, **kwargs):
            spec = original_loader(name, location, *args, **kwargs)
            if name == 'approved_native_sources':
                original_exec = spec.loader.exec_module
                def execute(loaded):
                    original_exec(loaded); loaded.ROOT = fixture.repo
                spec.loader.exec_module = execute
            if name == 'native_verify':
                original_exec = spec.loader.exec_module
                def execute_native(loaded):
                    original_exec(loaded); loaded.verify = intercept
                spec.loader.exec_module = execute_native
            return spec
        build = fixture.repo / 'android/app/build/native-debug'
        build.mkdir(parents=True)
        with patch.object(importlib.util, 'spec_from_file_location', side_effect=loader), patch.object(module.subprocess, 'run') as owners:
            with self.assertRaises(StopAfterNativeBoundary):
                module.verify(fixture.repo / 'apk', fixture.repo / 'report', build)
            owners.assert_called_once_with(['python3', str(ROOT / 'tests/module_owners_test.py')], check=True)
            self.assertEqual(called, [(build.absolute(), fixture.source)])
            # Unreviewed root edit must fail at the real production resolver before native invocation.
            target = fixture.repo / 'native/object-inventory.json'
            target.write_text(json.dumps(dict(fixture.profile, source_root=str(fixture.base / 'wrong'))))
            called.clear()
            with self.assertRaisesRegex(ValueError, 'policy pin mismatch'):
                module.verify(fixture.repo / 'apk', fixture.repo / 'report', build)
            self.assertEqual(called, [])


class IdentityTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.report = Path(self.directory.name)
        self.baseline = json.loads((ROOT / 'gradle/baseline-inputs.json').read_text())
        self.apk = Path(os.environ.get('GRADLE_TEST_APK', ROOT / 'dist/qwen-asr-minimal-debug.apk'))
        # Gradle task tests its fresh AGP package, not a required old dist APK.
        # Standalone fallback still permits checker development before AGP exists.
        if 'GRADLE_TEST_APK' in os.environ:
            tools = Path(os.environ['ANDROID_HOME']) / 'build-tools/35.0.0'
            for name, command in {
                'resources.txt': [str(tools / 'aapt2'), 'dump', 'resources', str(self.apk)],
                'melo-engine-tree.txt': [str(tools / 'aapt2'), 'dump', 'xmltree', str(self.apk), '--file', 'res/xml/melo_tts_engine.xml'],
                'signature.txt': [str(tools / 'apksigner'), 'verify', '--print-certs', str(self.apk)],
                'manifest-tree.txt': [str(tools / 'aapt2'), 'dump', 'xmltree', str(self.apk),
                                      '--file', 'AndroidManifest.xml'],
            }.items():
                (self.report / name).write_text(subprocess.check_output(command, text=True))
            from tts_provider_policy import bind_entry
            bind_entry(self.apk, self.report)
        else:
            for name in ['signature.txt', 'manifest-tree.txt', 'resources.txt', 'melo-engine-tree.txt', 'melo-entry-binding.json']:
                shutil.copyfile(ROOT / 'reports/apk' / name, self.report / name)

    def test_real_verify_uses_only_current_prepared_root(self):
        # Observe the actual verify() native boundary. Stop there deliberately:
        # this fixture is not native execution or a substitute for real ELF gates.
        class StopAfterNativeBoundary(Exception):
            pass
        called = []
        def intercept(build, prepared, lease_fd):
            assert_native_lease(self, build, lease_fd)
            called.append((build, prepared))
            if prepared != module.approved_native_source():
                raise AssertionError('APK verifier selected stale/override prepared root')
            raise StopAfterNativeBoundary()
        original_loader = importlib.util.spec_from_file_location
        def loader(name, location, *args, **kwargs):
            spec = original_loader(name, location, *args, **kwargs)
            if name == 'native_verify':
                original_exec = spec.loader.exec_module
                def execute(loaded):
                    original_exec(loaded)
                    loaded.verify = intercept
                spec.loader.exec_module = execute
            return spec
        build = self.report / 'native-build'
        build.mkdir()
        with patch.object(importlib.util, 'spec_from_file_location', side_effect=loader), \
             patch.object(module.subprocess, 'run') as module_owner:
            with self.assertRaises(StopAfterNativeBoundary):
                module.verify(self.report / 'apk', self.report / 'reports', build)
            module_owner.assert_called_once_with(['python3', str(ROOT / 'tests/module_owners_test.py')], check=True)
        self.assertEqual(called, [(build.absolute(), module.approved_native_source())])

    def test_zip_owner_definitions_required_in_actual_dex(self):
        # Use the actual parser over the current APK, remove one owner definition
        # at the parser seam; no fake ZIP bytes or string grep can satisfy this gate.
        original = module.defined_classes
        model_names = ('FixedModelPackage', 'ModelPackagePolicy', 'ModelDeployment', 'ModelCatalog',
                       'ModelZipArchive', 'ModelZipSource', 'SafModelZipSource')
        for name in (*('model/' + n for n in model_names), 'ImePanelContentKt', 'ImePanelUi', 'ImeCardGesture'):
            descriptor = ('Lorg/llmasr/minimal/' + name + ';').encode()
            def without_owner(data, descriptor=descriptor):
                return original(data) - {descriptor}
            with patch.object(module, 'defined_classes', side_effect=without_owner):
                with self.assertRaisesRegex(ValueError, 'owner definition missing.*' + name):
                    module.check_identity(self.apk, self.baseline, self.report)

    def test_exact_optional_opencl_library_policy(self):
        valid = '  E: application\n    E: uses-native-library\n      A: android:name="libOpenCL.so"\n      A: android:required=false\n'
        module.check_optional_opencl(valid)
        for bad in [valid.replace('=false', '=true'), valid.replace('libOpenCL.so', 'libvulkan.so'), '',
                    valid + valid, valid.replace('      A: android:required', '        A: android:required')]:
            with self.assertRaisesRegex(ValueError, 'Optional OpenCL'):
                module.check_optional_opencl(bad)

    def test_positive_existing_apk(self):
        module.check_identity(self.apk, self.baseline, self.report)

    def test_policy_guard_rejects_borrowed_sibling_and_nested_attributes(self):
        tree = (self.report / 'manifest-tree.txt').read_text()
        module.check_activity_back_policy(tree)
        lines = tree.splitlines()
        # Last Activity must not borrow the following Service's callback flag.
        start = next(i for i, line in enumerate(lines) if '="org.llmasr.minimal.LogsActivity"' in line)
        flag = next(i for i in range(start + 1, len(lines)) if 'android:enableOnBackInvokedCallback' in lines[i])
        callback = lines.pop(flag)
        service = next(i for i in range(start + 1, len(lines)) if 'E: service' in lines[i])
        lines.insert(service + 1, callback)
        with self.assertRaisesRegex(ValueError, 'LogsActivity'):
            module.check_activity_back_policy('\n'.join(lines))
        lines = tree.splitlines()
        flag = next(i for i in range(start + 1, len(lines)) if 'android:enableOnBackInvokedCallback' in lines[i])
        lines[flag] = '    ' + lines[flag]
        with self.assertRaisesRegex(ValueError, 'LogsActivity'):
            module.check_activity_back_policy('\n'.join(lines))

    def test_changed_native_expectation_rejected(self):
        self.baseline['native']['sha256'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'native payload'):
            module.check_identity(self.apk, self.baseline, self.report)

    def test_changed_certificate_rejected(self):
        self.baseline['signing_certificate_sha256'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'Signing identity'):
            module.check_identity(self.apk, self.baseline, self.report)

    def test_missing_kotlin_owner_rejected(self):
        self.baseline['files']['android/app/src/org/llmasr/minimal/Missing.kt'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'owner definition missing'):
            module.check_identity(self.apk, self.baseline, self.report)

    def test_same_name_class_cannot_substitute_for_exact_compose_facade(self):
        original = module.defined_classes
        required = b'Lorg/llmasr/minimal/ImePanelContentKt;'
        def wrong_owner(data):
            owners = original(data)
            if required in owners:
                return owners - {required} | {b'Lorg/llmasr/minimal/ImePanelContent;'}
            return owners
        with patch.object(module, 'defined_classes', side_effect=wrong_owner):
            with self.assertRaisesRegex(ValueError, 'owner definition missing.*ImePanelContentKt'):
                module.check_identity(self.apk, self.baseline, self.report)

    def test_missing_java_owner_rejected(self):
        self.baseline['files']['android/app/src/org/llmasr/minimal/Missing.java'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'owner definition missing'):
            module.check_identity(self.apk, self.baseline, self.report)

    def test_duplicate_across_dex_rejected(self):
        duplicate = self.report / 'duplicate.apk'
        with zipfile.ZipFile(self.apk) as source, zipfile.ZipFile(duplicate, 'w') as target:
            for name in source.namelist():
                target.writestr(name, source.read(name))
            target.writestr('classes99.dex', source.read('classes.dex'))
        with self.assertRaisesRegex(ValueError, 'Duplicate production/runtime owner across DEX'):
            module.check_identity(duplicate, self.baseline, self.report)

    def test_activity_back_opt_in_rejected(self):
        self.baseline['revision_scope'] = 'M6 actual callback policy'
        path = self.report / 'manifest-tree.txt'
        path.write_text(path.read_text().replace('android:enableOnBackInvokedCallback',
                                               'android:incorrectBackCallback'))
        # Authored policy mutant: keep unrelated TTS entry provenance current so
        # the real back-policy oracle, not a stale report digest, rejects it.
        from tts_provider_policy import bind_entry
        bind_entry(self.apk, self.report)
        with self.assertRaisesRegex(ValueError, 'modern back opt-in missing'):
            module.check_identity(self.apk, self.baseline, self.report)

    def test_backup_policy_rejected(self):
        path = self.report / 'manifest-tree.txt'
        path.write_text(path.read_text().replace('android:allowBackup', 'android:incorrectBackup'))
        # Refresh only this intentional fixture mutation; unannounced report
        # drift must still fail independently (see the adjacent negative).
        from tts_provider_policy import bind_entry
        bind_entry(self.apk, self.report)
        with self.assertRaisesRegex(ValueError, 'allowBackup'):
            module.check_identity(self.apk, self.baseline, self.report)

    def test_stale_manifest_report_binding_rejected(self):
        path = self.report / 'manifest-tree.txt'
        binding = (self.report / 'melo-entry-binding.json').read_bytes()
        path.write_text(path.read_text() + '\n')
        with self.assertRaisesRegex(ValueError, 'Melo TTS provider metadata/surface mismatch'):
            module.check_identity(self.apk, self.baseline, self.report)
        self.assertEqual((self.report / 'melo-entry-binding.json').read_bytes(), binding)


if __name__ == '__main__':
    unittest.main()
