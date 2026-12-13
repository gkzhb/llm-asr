#!/usr/bin/env python3
"""Production M1 staging checks, using public fixture assets (no keys/weights)."""
import importlib.util
import json
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from manifest_permission_test import check_manifest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import app_package_assets as assets

spec = importlib.util.spec_from_file_location('gradle_inputs', ROOT / 'scripts/prepare-gradle-inputs.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def check_staged_services(manifest):
    """Exact reviewed IME/TTS declarations, not a count-only component budget."""
    ns = '{http://schemas.android.com/apk/res/android}'
    application = manifest.find('application')
    services = list(manifest.iter('service'))
    expected = {
        '.AsrImeService': ({ns+'name': '.AsrImeService', ns+'label': 'Qwen ASR 离线语音',
                           ns+'permission': 'android.permission.BIND_INPUT_METHOD', ns+'exported': 'true'},
                          'android.view.InputMethod', None, 'android.view.im', '@xml/method'),
        '.tts.MeloTextToSpeechService': ({ns+'name': '.tts.MeloTextToSpeechService', ns+'label': 'MeloTTS · 离线朗读',
                                        ns+'exported': 'true'},
                                       'android.intent.action.TTS_SERVICE', 'android.intent.category.DEFAULT',
                                       'android.speech.tts', '@xml/melo_tts_engine'),
    }
    def require(value):
        if not value: raise ValueError('Exact staged IME/TTS service contract mismatch')
    require(application is not None and len(services) == 2 and
            {s.get(ns+'name') for s in services} == set(expected) and
            all(s in list(application) for s in services))
    for service in services:
        attrs, action, category, metadata, resource = expected[service.get(ns+'name')]
        require(service.attrib == attrs and not (service.text or '').strip() and
                [n.tag for n in service] == ['intent-filter', 'meta-data'])
        intent, meta = service
        require(not intent.attrib and not (intent.text or '').strip() and
                [n.tag for n in intent] == (['action'] if category is None else ['action', 'category']))
        require(intent[0].attrib == {ns+'name': action})
        if category is not None: require(intent[1].attrib == {ns+'name': category})
        require(all(not len(n) and not (n.text or '').strip() for n in intent))
        require(meta.attrib == {ns+'name': metadata, ns+'resource': resource} and not len(meta) and
                not (meta.text or '').strip())


class InputTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.baseline = json.loads((ROOT / 'gradle/baseline-inputs.json').read_text())
        files = set(self.baseline['files']) | {assets.MODEL_PATH}
        files.add('gradle/baseline-inputs.json')
        self.native = self.root / 'current-native/libqwen_asr_jni.so'
        self.native.parent.mkdir()
        actual = os.environ.get('NATIVE_TEST_ARTIFACT')
        if actual:
            shutil.copyfile(Path(actual), self.native)
        else:
            # Unit-only staging fixture. Actual Gradle supplies a rebuilt DSO and
            # never exercises this fixture-only ELF identity substitution.
            native = b'authored non-ELF staging fixture'
            self.native.write_bytes(native)
            pin = assets.sha(native)
            self.baseline['native']['sha256'] = pin
            self.baseline['native_notices']['elf_sha256'] = pin
            port = patch.object(assets, 'REVIEWED_PHONE_ELF', pin)
            port.start()
            self.addCleanup(port.stop)
        for relative in files:
            destination = self.root / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / relative, destination)
        if not actual:
            (self.root / 'gradle/baseline-inputs.json').write_text(json.dumps(self.baseline))
        # Separate config verifier already has real filesystem/CLI coverage;
        # here mock only that subprocess, not production baseline/staging logic.
        self.subprocess = patch.object(module.subprocess, 'run')
        self.command = self.subprocess.start()
        self.addCleanup(self.subprocess.stop)

    def test_actual_staging_and_manifest(self):
        output = self.root / 'build'
        # The previous transition path is absent and must not be read.
        self.assertFalse((self.root / self.baseline['native']['path']).exists())
        module.stage(self.root, output, self.native)
        self.assertEqual(module.digest(output / 'jniLibs/arm64-v8a/libqwen_asr_jni.so'),
                         self.baseline['native']['sha256'])
        self.assertEqual((output / 'assets' / assets.MODEL).read_bytes(), assets.read_model(self.root, self.baseline))
        self.assertFalse((output / 'assets/sample.wav').exists())
        manifest = module.ET.parse(output / 'AndroidManifest.xml').getroot()
        self.assertNotIn('package', manifest.attrib)
        self.assertIsNone(manifest.find('uses-sdk'))
        self.assertEqual(len(manifest.find('application').findall('activity')), 4)
        check_staged_services(manifest)
        check_manifest(manifest, 'app-staged')
        self.command.assert_called_once()

    def test_staged_debug_owned_by_dsl_only(self):
        output = self.root / 'build'
        original = (self.root / 'android/app/AndroidManifest.xml').read_bytes()
        module.stage(self.root, output, self.native)
        source = module.ET.fromstring(original)
        staged = module.ET.parse(output / 'AndroidManifest.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual(source.find('application').get(android + 'debuggable'), 'true')
        self.assertNotIn(android + 'debuggable', staged.find('application').attrib)
        # Whole XML tree equality after exactly the existing AGP-owned fields
        # and the newly redundant debug field are removed. Permissions/components
        # and all other policies must remain exact, not just component counts.
        for key in ('package', android + 'versionCode', android + 'versionName'):
            source.attrib.pop(key, None)
        source.remove(source.find('uses-sdk'))
        for key in ('extractNativeLibs', 'debuggable'):
            source.find('application').attrib.pop(android + key, None)
        self.assertEqual(module.ET.tostring(staged), module.ET.tostring(source))
        self.assertEqual((self.root / 'android/app/AndroidManifest.xml').read_bytes(), original)
        self.assertIn('isDebuggable = true', (ROOT / 'android/app/build.gradle.kts').read_text())
        # Hardcoding a different value in the source is product drift, not a
        # reason to accept arbitrary debug/permission/component changes.
        (self.root / 'android/app/AndroidManifest.xml').write_bytes(
            original.replace(b'android:debuggable="true"', b'android:debuggable="false"'))
        with self.assertRaisesRegex(ValueError, 'Frozen product input mismatch'):
            module.stage(self.root, self.root / 'rejected', self.native)
        self.assertFalse((self.root / 'rejected').exists())

    def test_cleanup_patch_identity_consistent(self):
        relative = 'patches/mnn-asr-request-cleanup.patch'
        source_lock = json.loads((ROOT / 'native/source-lock.json').read_text())
        locked = source_lock['patches'][Path(relative).name]
        self.assertEqual(self.baseline['files'][relative], locked,
                         'cleanup patch baseline must match accepted source-lock representation')
        self.assertEqual(module.digest(self.root / relative), locked,
                         'cleanup patch bytes must match accepted source-lock representation')

    def test_cleanup_patch_drift_missing_duplicate_rejected_before_output(self):
        relative = 'patches/mnn-asr-request-cleanup.patch'
        path = self.root / relative
        original = path.read_bytes()
        duplicate = path.with_name('unexpected-cleanup.patch')
        for kind in ('drift', 'missing', 'duplicate'):
            with self.subTest(kind=kind):
                output = self.root / ('cleanup-rejected-' + kind)
                try:
                    if kind == 'drift':
                        path.write_bytes(original + b'\n')
                    elif kind == 'missing':
                        path.unlink()
                    else:
                        duplicate.write_bytes(original)
                    message = ('Frozen product input mismatch: ' + relative
                               if kind == 'drift' else 'Frozen product inventory mismatch: patches')
                    with self.assertRaisesRegex(ValueError, message):
                        module.stage(self.root, output, self.native)
                    self.assertFalse(output.exists())
                    self.command.assert_not_called()
                finally:
                    path.write_bytes(original)
                    if duplicate.exists():
                        duplicate.unlink()

    def test_selected_java_omission_rejected_before_output(self):
        for owner in ('audio/RecordingControl', 'task/RequestContext'):
            path = self.root / ('android/app/src/org/llmasr/minimal/' + owner + '.java')
            original = path.read_bytes()
            path.unlink()
            output = self.root / 'missing-selected-output'
            with self.assertRaisesRegex(ValueError, 'Frozen product inventory mismatch'):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            path.write_bytes(original)

    def test_selected_java_drift_rejected_before_output(self):
        for owner in ('audio/RecordingControl', 'task/RequestContext'):
            path = self.root / ('android/app/src/org/llmasr/minimal/' + owner + '.java')
            original = path.read_bytes()
            path.write_bytes(original + b'// synthetic drift\n')
            output = self.root / 'drift-selected-output'
            with self.assertRaisesRegex(ValueError, 'Frozen product input mismatch'):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            path.write_bytes(original)

    def test_resurrected_kotlin_owner_rejected_before_output(self):
        for owner in ('audio/RecordingControl', 'task/RequestContext'):
            duplicate = self.root / ('android/app/src/org/llmasr/minimal/' + owner + '.kt')
            duplicate.write_text('// synthetic duplicate old owner\n')
            output = self.root / 'duplicate-selected-output'
            with self.assertRaisesRegex(ValueError, 'Frozen product inventory mismatch'):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            duplicate.unlink()

    def test_verification_owners_missing_drift_duplicate(self):
        for owner in ('ModelVerification', 'ModelResidency', 'AndroidModelVerificationIo'):
            path = self.root / ('android/app/src/org/llmasr/minimal/model/' + owner + '.kt')
            original = path.read_bytes()
            output = self.root / ('reject-' + owner)
            path.unlink()
            with self.assertRaisesRegex(ValueError, 'Frozen product inventory mismatch'):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            path.write_bytes(original + b'// synthetic drift\n')
            with self.assertRaisesRegex(ValueError, 'Frozen product input mismatch'):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            path.write_bytes(original)
            duplicate = path.with_suffix('.java')
            duplicate.write_text('// synthetic duplicate owner\n')
            with self.assertRaisesRegex(ValueError, 'Frozen product inventory mismatch'):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            duplicate.unlink()

    def test_zip_sources_missing_drift_duplicate(self):
        for name in ("FixedModelPackage.kt", "ModelPackagePolicy.kt", "ModelDeployment.kt", "ModelCatalog.kt", "ModelZipArchive.java", "ModelZipSource.kt", "SafModelZipSource.kt"):
            path = self.root / "android/app/src/org/llmasr/minimal/model" / name
            original = path.read_bytes()
            output = self.root / ("zip-reject-" + name)
            path.unlink()
            with self.assertRaisesRegex(ValueError, "Frozen product inventory mismatch"):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            path.write_bytes(original + b"// synthetic SHA drift\n")
            with self.assertRaisesRegex(ValueError, "Frozen product input mismatch"):
                module.stage(self.root, output, self.native)
            self.assertFalse(output.exists())
            path.write_bytes(original)
            other = path.with_suffix(".java" if path.suffix == ".kt" else ".kt")
            other.write_text("// duplicate ZIP owner\n")
            try:
                with self.assertRaisesRegex(ValueError, "Frozen product inventory mismatch"):
                    module.stage(self.root, output, self.native)
                self.assertFalse(output.exists())
            finally:
                other.unlink()

    def test_added_asset_rejected(self):
        (self.root / 'android/app/assets/extra.txt').write_text('fixture')
        with self.assertRaisesRegex(ValueError, 'inventory mismatch'):
            module.stage(self.root, self.root / 'output', self.native)
        self.assertFalse((self.root / 'output').exists())

    def test_silero_prepack_rejections(self):
        path = self.root / assets.MODEL_PATH
        fixed = path.read_bytes()
        for kind, changed, diagnostic in (
                ('missing', None, 'Missing or unsafe fixed Silero asset'),
                ('truncated', fixed[:-1], 'Fixed Silero asset size mismatch'),
                ('corrupt', bytes([fixed[0] ^ 1]) + fixed[1:], 'Fixed Silero asset SHA-256 mismatch')):
            with self.subTest(kind=kind):
                if changed is None:
                    path.unlink()
                else:
                    path.write_bytes(changed)
                output = self.root / ('silero-reject-' + kind)
                try:
                    with self.assertRaisesRegex(ValueError, diagnostic):
                        module.stage(self.root, output, self.native)
                    self.assertFalse(output.exists())
                    self.command.assert_not_called()
                finally:
                    path.write_bytes(fixed)
        path.unlink()
        path.symlink_to(ROOT / assets.MODEL_PATH)
        with self.assertRaisesRegex(ValueError, 'Missing or unsafe fixed Silero asset'):
            module.stage(self.root, self.root / 'reject-symlink-model', self.native)
        self.assertFalse((self.root / 'reject-symlink-model').exists())
        self.command.assert_not_called()

    def test_native_notice_missing_or_wrong_elf_blocks_before_output(self):
        pin_path = self.root / 'gradle/baseline-inputs.json'
        for notice, message in ((None, 'not adopted'),
                                (dict(self.baseline['native_notices'], elf_sha256='1' * 64), 'ELF identity mismatch')):
            with self.subTest(notice=message):
                pin_path.write_text(json.dumps(dict(self.baseline, native_notices=notice)))
                output = self.root / 'notice-reject'
                with self.assertRaisesRegex(ValueError, message):
                    module.stage(self.root, output, self.native)
                self.assertFalse(output.exists())
                self.command.assert_not_called()

    def test_missing_or_corrupt_exact_notice_blocks_before_output(self):
        path = self.root / 'android/app/assets/NDK-JNI-HEADER-NOTICE.txt'
        for change in ('missing', 'corrupt'):
            with self.subTest(change=change):
                data = path.read_bytes()
                if change == 'missing':
                    path.unlink()
                else:
                    path.write_bytes(data + b'drift')
                try:
                    with self.assertRaisesRegex(ValueError, 'App native NOTICE bytes mismatch'):
                        module.stage(self.root, self.root / 'reject-notice', self.native)
                    self.assertFalse((self.root / 'reject-notice').exists())
                    self.command.assert_not_called()
                finally:
                    path.write_bytes(data)

    def test_native_drift_rejected_before_output(self):
        self.native.write_bytes(b'wrong')
        with self.assertRaisesRegex(ValueError, 'artifact hash mismatch'):
            module.stage(self.root, self.root / 'output', self.native)
        self.assertFalse((self.root / 'output').exists())

    def test_product_drift_rejected_before_output(self):
        (self.root / 'native/apk/asr_jni.cpp').write_text('changed')
        with self.assertRaisesRegex(ValueError, 'Frozen product input mismatch'):
            module.stage(self.root, self.root / 'output', self.native)
        self.assertFalse((self.root / 'output').exists())

    def test_native_symlink_rejected(self):
        native = self.native
        native.unlink()
        native.symlink_to(ROOT / self.baseline['native']['path'])
        with self.assertRaisesRegex(ValueError, 'artifact hash mismatch'):
            module.stage(self.root, self.root / 'output', self.native)

    def test_stale_asset_rejected(self):
        output = self.root / 'output'
        (output / 'assets').mkdir(parents=True)
        (output / 'assets/sample.wav').write_text('stale sentinel, not audio')
        with self.assertRaisesRegex(ValueError, 'stale generated asset'):
            module.stage(self.root, output, self.native)

    def test_descendant_symlink_rejected(self):
        output = self.root / 'output'
        output.mkdir()
        target = self.root / 'target'
        target.mkdir()
        (output / 'assets').symlink_to(target)
        with self.assertRaisesRegex(ValueError, 'descendants'):
            module.stage(self.root, output, self.native)
        self.assertEqual(list(target.iterdir()), [])

    def test_output_symlink_rejected(self):
        target = self.root / 'target'
        target.mkdir()
        output = self.root / 'output'
        output.symlink_to(target)
        with self.assertRaisesRegex(ValueError, 'symlink'):
            module.stage(self.root, output, self.native)
        self.assertEqual(list(target.iterdir()), [])


class ServiceManifestStageTests(unittest.TestCase):
    """Real stage XML transform with explicit tiny opaque validator outputs; no payload trust claim."""
    def test_real_stage_and_exact_service_negative_matrix(self):
        import copy
        with tempfile.TemporaryDirectory(prefix='service-stage-') as directory:
            root = Path(directory)
            (root / 'android/app/assets').mkdir(parents=True)
            (root / 'android/app/AndroidManifest.xml').write_bytes((ROOT / 'android/app/AndroidManifest.xml').read_bytes())
            (root / 'reports/p0').mkdir(parents=True)
            (root / 'reports/p0/mnn-model-manifest.json').write_text('{}\n')
            native = root / 'opaque.bin'; native.write_bytes(b'authored opaque non-ELF')
            baseline = {'native': {'path': 'never/old.so', 'sha256': module.digest(native)}}
            opaque_model = b'authored opaque non-model'
            case = InputTests('test_actual_staging_and_manifest')
            case.root = root; case.native = native; case.baseline = baseline
            from unittest.mock import Mock
            case.command = Mock()
            def validated(actual_root, actual_native):
                self.assertEqual((actual_root, actual_native), (root, native))
                case.command()
                return baseline, opaque_model
            with patch.object(module, 'validated_inputs', side_effect=validated), patch.object(assets, 'read_model', return_value=opaque_model):
                # Execute the actual maintained test and actual production stage,
                # not a second implementation of parse/strip/rewrite.
                case.test_actual_staging_and_manifest()
            good = module.ET.parse(root / 'build/AndroidManifest.xml').getroot()
            check_staged_services(good)
            ns = '{http://schemas.android.com/apk/res/android}'
            for name in ('.AsrImeService', '.tts.MeloTextToSpeechService'):
                for mutation in ('missing', 'wrong-name', 'permission', 'exported', 'extra-meta', 'wrong-resource', 'extra-action'):
                    bad = copy.deepcopy(good)
                    app = bad.find('application')
                    service = next(s for s in app.findall('service') if s.get(ns+'name') == name)
                    if mutation == 'missing': app.remove(service)
                    elif mutation == 'wrong-name': service.set(ns+'name', '.ForeignService')
                    elif mutation == 'permission': service.set(ns+'permission', 'foreign.permission')
                    elif mutation == 'exported': service.set(ns+'exported', 'false')
                    elif mutation == 'extra-meta': module.ET.SubElement(service, 'meta-data', {ns+'name': 'extra'})
                    elif mutation == 'wrong-resource': service.find('meta-data').set(ns+'resource', '@xml/foreign')
                    else: module.ET.SubElement(service.find('intent-filter'), 'action', {ns+'name': 'foreign.action'})
                    with self.subTest(service=name, mutation=mutation), self.assertRaisesRegex(ValueError, 'Exact staged IME/TTS'):
                        check_staged_services(bad)
            bad = copy.deepcopy(good)
            bad.find('application').append(copy.deepcopy(bad.find('application/service')))
            with self.assertRaisesRegex(ValueError, 'Exact staged IME/TTS'): check_staged_services(bad)


class FloatingOwnerStageTests(unittest.TestCase):
    """Tiny authored staging inputs, no real native/sample/model/key reads."""
    def setUp(self):
        import hashlib
        self.directory = tempfile.TemporaryDirectory(prefix='floating-stage-')
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.native = self.root / 'current-native.so'; self.native.write_bytes(b'synthetic native not executable')
        sample = self.root / 'bench/audio/fixture.wav'; sample.parent.mkdir(parents=True); sample.write_bytes(b'synthetic sample')
        self.paths = ['android/app/src/org/llmasr/minimal/ime/ImePanelGeometry.kt',
                      'android/app/src/org/llmasr/minimal/platform/ImePanelWindow.kt']
        for relative in self.paths:
            p = self.root / relative; p.parent.mkdir(parents=True, exist_ok=True); p.write_text('// authored source fixture\n')
        for folder in ('android/app/assets', 'native/apk', 'patches', 'gradle'):
            (self.root / folder).mkdir(parents=True, exist_ok=True)
        baseline = {'schema': 1, 'files': {p: hashlib.sha256((self.root / p).read_bytes()).hexdigest() for p in self.paths},
                    'native': {'sha256': hashlib.sha256(self.native.read_bytes()).hexdigest()},
                    'sample': {'path': 'bench/audio/fixture.wav', 'sha256': hashlib.sha256(sample.read_bytes()).hexdigest()}}
        (self.root / 'gradle/baseline-inputs.json').write_text(json.dumps(baseline))
        self.call = patch.object(module.subprocess, 'run'); self.command = self.call.start(); self.addCleanup(self.call.stop)
        # This older owner-only fixture proves source inventory, not v23 eligibility.
        for method in ('validate_notice_pins', 'read_model'):
            port = patch.object(assets, method)
            port.start()
            self.addCleanup(port.stop)

    def test_actual_validator_positive_and_new_owner_negatives(self):
        module.validate(self.root, self.native)
        for relative in self.paths:
            p = self.root / relative; original = p.read_bytes()
            for kind in ('missing', 'drift', 'duplicate'):
                with self.subTest(owner=relative, kind=kind):
                    self.command.reset_mock()
                    duplicate = p.with_suffix('.java')
                    try:
                        if kind == 'missing': p.unlink()
                        elif kind == 'drift': p.write_bytes(original + b'// changed\n')
                        else: duplicate.write_bytes(b'// duplicate owner\n')
                        diagnostic = 'Frozen product input mismatch' if kind == 'drift' else 'Frozen product inventory mismatch'
                        with self.assertRaisesRegex(ValueError, diagnostic): module.validate(self.root, self.native)
                        self.command.assert_not_called()
                    finally:
                        p.write_bytes(original)
                        if duplicate.exists(): duplicate.unlink()
                    module.validate(self.root, self.native)


if __name__ == '__main__':
    unittest.main()
