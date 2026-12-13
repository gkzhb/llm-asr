#!/usr/bin/env python3
"""Exercise actual module-owner checker using copies of current compiled outputs."""
import hashlib
import shutil
import tempfile
import unittest
from pathlib import Path
from module_owners_test import check, ROOT, source_inventory, REVIEWED_SOURCES

APP = Path('android/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes')
RUNTIME = Path('android/asr-runtime/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes')
CORE = Path('core/build/classes/java/main')
APP_KOTLIN = Path('android/app/build/tmp/kotlin-classes/debug')
RUNTIME_KOTLIN = Path('android/asr-runtime/build/tmp/kotlin-classes/debug')
PREFIX = Path('org/llmasr/minimal')


class OwnersTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix='owners-negative-')
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        for path in [APP, APP_KOTLIN, RUNTIME, RUNTIME_KOTLIN, CORE, Path('core/build/classes/kotlin/main')]:
            if (ROOT / path).is_dir():
                shutil.copytree(ROOT / path, self.root / path)
        baseline = self.root / 'gradle/baseline-inputs.json'
        baseline.parent.mkdir()
        shutil.copyfile(ROOT / 'gradle/baseline-inputs.json', baseline)
        # Validate the exact reviewed set and each regular, no-symlink source/hash
        # before copying; arbitrary baseline paths must never expand fixture access.
        for relative in source_inventory(ROOT):
            destination = self.root / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / relative, destination)
        source_inventory(self.root)

    def test_floating_owner_source_and_classes(self):
        for owner, directory in [('ime/ImePanelGeometry', Path('core/build/classes/kotlin/main')),
                                  ('platform/ImePanelWindow', APP_KOTLIN)]:
            source = self.root / 'android/app/src/org/llmasr/minimal' / (owner + '.kt')
            original = source.read_bytes()
            source.unlink()
            with self.assertRaisesRegex(AssertionError, 'production source input drift'): check(self.root)
            source.write_bytes(original)
            compiled = self.root / directory / PREFIX / (owner + '.class')
            data = compiled.read_bytes(); compiled.unlink()
            try:
                with self.assertRaisesRegex(AssertionError, 'direct production owner missing/extra'): check(self.root)
            finally:
                compiled.write_bytes(data)

    def test_source_omission(self):
        (self.root / 'android/app/src/org/llmasr/minimal/ime/ImeHistory.java').unlink()
        with self.assertRaisesRegex(AssertionError, 'production source input drift: .*ImeHistory.java'):
            check(self.root)

    def test_source_hash_drift(self):
        path = self.root / 'android/app/src/org/llmasr/minimal/ime/ImeHistory.java'
        original = path.read_bytes()
        path.write_bytes(original + b'\n// synthetic source drift\n')
        self.assertNotEqual(hashlib.sha256(original).hexdigest(), hashlib.sha256(path.read_bytes()).hexdigest())
        with self.assertRaisesRegex(AssertionError, 'production source input drift: .*ImeHistory.java'):
            check(self.root)

    def test_current_positive(self):
        check(self.root)

    def test_missing_zip_owners(self):
        for module, suffix, name in [(CORE, ".java", "ModelZipArchive"),
                                     (Path("core/build/classes/kotlin/main"), ".kt", "FixedModelPackage"),
                                     (Path("core/build/classes/kotlin/main"), ".kt", "ModelZipSource"),
                                     (RUNTIME_KOTLIN, ".kt", "SafModelZipSource")]:
            path = self.root / module / PREFIX / ("model/" + name + ".class")
            original = path.read_bytes()
            path.unlink()
            try:
                with self.assertRaisesRegex(AssertionError, "missing"):
                    check(self.root)
            finally:
                path.write_bytes(original)

    def test_zip_platform_pollution(self):
        path = self.root / CORE / PREFIX / "model/ModelZipArchive.class"
        path.write_bytes(path.read_bytes() + b"org/json/JSONObject")
        with self.assertRaisesRegex(AssertionError, "platform reference"):
            check(self.root)

    def test_old_66_inventory_refused(self):
        path = self.root / "gradle/baseline-inputs.json"
        import json
        pins = json.loads(path.read_text())
        for name in ("FixedModelPackage.kt", "ModelPackagePolicy.kt", "ModelDeployment.kt", "ModelCatalog.kt", "ModelZipArchive.java", "ModelZipSource.kt", "SafModelZipSource.kt"):
            pins["files"].pop("android/app/src/org/llmasr/minimal/model/" + name)
        path.write_text(json.dumps(pins))
        with self.assertRaisesRegex(AssertionError, "inventory changed"):
            check(self.root)

    def test_missing_owner(self):
        (self.root / CORE / PREFIX / 'model/ModelRepository.class').unlink()
        with self.assertRaisesRegex(AssertionError, 'missing'):
            check(self.root)

    def test_recompiled_dependency_duplicate(self):
        source = self.root / CORE / PREFIX / 'model/ModelRepository.class'
        destination = self.root / RUNTIME / PREFIX / 'model/ModelRepository.class'
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
        with self.assertRaisesRegex(AssertionError, 'direct production owner missing/extra|owner mismatch|duplicate'):
            check(self.root)

    def test_platform_reference_in_core(self):
        path = self.root / CORE / PREFIX / 'model/ModelRepository.class'
        path.write_bytes(path.read_bytes() + b'android/content/Context')
        with self.assertRaisesRegex(AssertionError, 'platform reference'):
            check(self.root)

    def test_foreign_core_in_app_kotlin(self):
        source = self.root / CORE / PREFIX / 'model/ModelRepository.class'
        path = self.root / APP_KOTLIN / PREFIX / 'model/ModelRepository.class'
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, path)
        with self.assertRaisesRegex(AssertionError, 'owner|duplicate'):
            check(self.root)

    def test_missing_app_kotlin_top_owner(self):
        path = self.root / APP_KOTLIN / PREFIX / 'AppGraph.class'
        if not path.exists():
            self.skipTest('original Java output has no app Kotlin owner')
        path.unlink()
        with self.assertRaisesRegex(AssertionError, 'missing'):
            check(self.root)

    def test_app_java_kotlin_duplicate(self):
        source = self.root / APP_KOTLIN / PREFIX / 'AppGraph.class'
        if not source.exists():
            self.skipTest('original Java output has no app Kotlin owner')
        destination = self.root / APP / PREFIX / 'AppGraph.class'
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
        with self.assertRaisesRegex(AssertionError, 'duplicate'):
            check(self.root)

    def test_runtime_missing_direct_owner(self):
        (self.root / RUNTIME_KOTLIN / PREFIX / 'audio/ForegroundRecorder.class').unlink()
        with self.assertRaisesRegex(AssertionError, 'missing'):
            check(self.root)

    def test_runtime_java_kotlin_duplicate(self):
        source = self.root / RUNTIME_KOTLIN / PREFIX / 'audio/ForegroundRecorder.class'
        destination = self.root / RUNTIME / PREFIX / 'audio/ForegroundRecorder.class'
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
        with self.assertRaisesRegex(AssertionError, 'duplicate'):
            check(self.root)

    def test_foreign_owner_in_runtime_kotlin(self):
        for original in [self.root / CORE / PREFIX / 'model/ModelRepository.class',
                         self.root / APP_KOTLIN / PREFIX / 'AppGraph.class']:
            destination = self.root / RUNTIME_KOTLIN / PREFIX / ('model/ModelRepository.class' if original.stem == 'ModelRepository' else 'AppGraph.class')
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(original, destination)
            try:
                with self.assertRaisesRegex(AssertionError, 'owner|duplicate|extra'):
                    check(self.root)
            finally:
                destination.unlink()

    def test_missing_new_verification_owner(self):
        (self.root / 'core/build/classes/kotlin/main' / PREFIX / 'model/ModelVerification.class').unlink()
        with self.assertRaisesRegex(AssertionError, 'missing'):
            check(self.root)

    def test_android_proof_wrong_core_owner(self):
        original = self.root / RUNTIME_KOTLIN / PREFIX / 'model/AndroidModelVerificationIo.class'
        target = self.root / 'core/build/classes/kotlin/main' / PREFIX / 'model/AndroidModelVerificationIo.class'
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(original, target)
        with self.assertRaisesRegex(AssertionError, 'owner|extra|platform|duplicate'):
            check(self.root)

    def test_missing_android_proof_owner(self):
        (self.root / RUNTIME_KOTLIN / PREFIX / 'model/AndroidModelVerificationIo.class').unlink()
        with self.assertRaisesRegex(AssertionError, 'missing'):
            check(self.root)

    def test_runtime_extra_top_owner(self):
        target = self.root / RUNTIME_KOTLIN / PREFIX / 'Unexpected.class'
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(b'not a declared owner')
        with self.assertRaisesRegex(AssertionError, 'owner|extra'):
            check(self.root)

    def test_extra_app_kotlin_owner(self):
        path = self.root / APP_KOTLIN / PREFIX / 'Unexpected.class'
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b'not a declared production owner')
        with self.assertRaisesRegex(AssertionError, 'extra|owner'):
            check(self.root)


class FloatingOwnerPolicyTests(unittest.TestCase):
    """Synthetic class-name inventories exercise the real checker, NOT compiled bytecode."""
    def setUp(self):
        import json
        import module_owners_test as producer
        self.producer = producer
        self.directory = tempfile.TemporaryDirectory(prefix='floating-owner-policy-')
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        pins = {}
        for relative in REVIEWED_SOURCES:
            p = self.root / relative; p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text('// authored fixture, never compiled\n')
            pins[relative] = hashlib.sha256(p.read_bytes()).hexdigest()
        baseline = self.root / 'gradle/baseline-inputs.json'; baseline.parent.mkdir(parents=True)
        baseline.write_text(json.dumps({'files': pins}))
        for directory in [APP, APP_KOTLIN, RUNTIME, RUNTIME_KOTLIN, CORE, Path('core/build/classes/kotlin/main')]:
            (self.root / directory).mkdir(parents=True, exist_ok=True)
        for relative in REVIEWED_SOURCES:
            source = Path(relative)
            directory = APP_KOTLIN if source.stem in producer.APP else RUNTIME_KOTLIN if source.stem in producer.RUNTIME else Path('core/build/classes/kotlin/main')
            target = self.root / directory / source.relative_to('android/app/src').with_suffix('.class')
            target.parent.mkdir(parents=True, exist_ok=True); target.write_bytes(b'synthetic name-policy fixture, not JVM bytecode')
        self.assertEqual(len(REVIEWED_SOURCES), 106); self.assertEqual(len(producer.APP), 29)
        self.assertIn('JniMeloSynthesis', producer.RUNTIME)
        self.assertTrue({'MeloApp', 'MeloImport', 'MeloPlayback', 'MeloReadAloud', 'MeloModelStore'} <= producer.APP)
        self.assertIn('AppScreen', producer.APP)
        self.assertIn('android/app/src/org/llmasr/minimal/asr/TranscriptOptions.kt', REVIEWED_SOURCES)
        self.assertNotIn('TranscriptOptions', producer.APP | producer.RUNTIME)

    def test_current_reviewed_source_proposal_without_adopting_baseline(self):
        import json
        proposal = json.loads((ROOT / 'gradle/baseline-inputs.json').read_text())
        updates = ['android/app/src/org/llmasr/minimal/AsrImeService.kt',
                   'android/app/src/org/llmasr/minimal/ime/ImePanelGeometry.kt',
                   'android/app/src/org/llmasr/minimal/platform/ImePanelWindow.kt',
                   'android/app/src/org/llmasr/minimal/ImeTextEditActivity.java',
                   'android/app/src/org/llmasr/minimal/platform/ImeTextEditDraft.java',
                   'android/app/src/org/llmasr/minimal/ime/ImeController.kt',
                   'android/app/src/org/llmasr/minimal/ime/ImeHistoryStore.java',
                   'android/app/src/org/llmasr/minimal/AppGraph.kt',
                   'android/app/src/org/llmasr/minimal/MainActivity.kt',
                   'android/app/src/org/llmasr/minimal/ModelManagementActivity.kt',
                   'android/app/src/org/llmasr/minimal/ReadAloudUi.kt',
                   'android/app/src/org/llmasr/minimal/tts/SystemReadAloud.kt',
                   'android/app/src/org/llmasr/minimal/tts/AndroidSpeechClient.kt',
                   'android/app/src/org/llmasr/minimal/task/TaskCoordinator.kt',
                   'android/app/src/org/llmasr/minimal/MeloUi.kt',
                   'android/app/src/org/llmasr/minimal/ActivityRefresh.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloApp.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloImport.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloModelStore.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloPlayback.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloReadAloud.kt',
                   'android/app/src/org/llmasr/minimal/tts/JniMeloSynthesis.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloPauseSettings.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloRuntime.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloProviderRequest.kt',
                   'android/app/src/org/llmasr/minimal/tts/MeloTextToSpeechService.kt']
        original = json.loads(json.dumps(proposal))
        deleted = 'android/app/src/org/llmasr/minimal/ModelManagementActivity.java'
        proposal['files'].pop(deleted, None)
        for relative in updates:
            proposal['files'][relative] = hashlib.sha256((ROOT / relative).read_bytes()).hexdigest()
        inverse = json.loads(json.dumps(proposal))
        for relative in updates:
            if relative in original['files']: inverse['files'][relative] = original['files'][relative]
            else: del inverse['files'][relative]
        if deleted in original['files']: inverse['files'][deleted] = original['files'][deleted]
        self.assertEqual(inverse, original)
        target = self.root / 'reviewed-real-sources'; target.mkdir()
        baseline = target / 'gradle/baseline-inputs.json'; baseline.parent.mkdir()
        baseline.write_text(json.dumps(proposal))
        for relative in REVIEWED_SOURCES:
            destination = target / relative; destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes((ROOT / relative).read_bytes())
        self.assertEqual(len(source_inventory(target)), len(REVIEWED_SOURCES))
        # A stale temporary pre-feature inventory must fail; never modify the maintained baseline.
        for omitted in ('asr/TranscriptOptions.kt', 'tts/JniMeloSynthesis.kt'):
            stale = json.loads(json.dumps(proposal))
            del stale['files']['android/app/src/org/llmasr/minimal/' + omitted]
            baseline.write_text(json.dumps(stale))
            with self.assertRaisesRegex(AssertionError, 'source inventory changed'): source_inventory(target)
        baseline.write_text(json.dumps(proposal))
        self.assertEqual(len(source_inventory(target)), len(REVIEWED_SOURCES))
        self.assertEqual(json.loads((ROOT / 'gradle/baseline-inputs.json').read_text()), original)

    def test_exact_inventory_and_floating_negative_matrix(self):
        import json
        check(self.root)
        for owner, directory in [('ime/ImePanelGeometry', Path('core/build/classes/kotlin/main')), ('platform/ImePanelWindow', APP_KOTLIN),
                                 ('asr/TranscriptOptions', Path('core/build/classes/kotlin/main'))]:
            relative = 'android/app/src/org/llmasr/minimal/' + owner + '.kt'
            source = self.root / relative; old = source.read_bytes()
            for kind in ('missing', 'drift'):
                try:
                    if kind == 'missing': source.unlink()
                    else: source.write_bytes(old + b'// drift')
                    with self.assertRaisesRegex(AssertionError, 'production source input drift'): check(self.root)
                finally: source.write_bytes(old)
            baseline = self.root / 'gradle/baseline-inputs.json'; pins = baseline.read_bytes(); values = json.loads(pins)
            del values['files'][relative]; baseline.write_text(json.dumps(values))
            try:
                with self.assertRaisesRegex(AssertionError, 'source inventory changed'): check(self.root)
            finally: baseline.write_bytes(pins)
            duplicate = dict(json.loads(pins)); duplicate['files'][relative[:-3] + '.java'] = duplicate['files'][relative]
            baseline.write_text(json.dumps(duplicate))
            try:
                with self.assertRaisesRegex(AssertionError, 'source inventory changed'): check(self.root)
            finally: baseline.write_bytes(pins)
            actual = self.root / directory / PREFIX / (owner + '.class'); data = actual.read_bytes()
            actual.unlink()
            try:
                with self.assertRaisesRegex(AssertionError, 'direct production owner missing/extra'): check(self.root)
            finally: actual.write_bytes(data)
            wrong = self.root / RUNTIME_KOTLIN / PREFIX / (owner + '.class'); wrong.parent.mkdir(parents=True, exist_ok=True)
            actual.unlink(); wrong.write_bytes(data)
            try:
                with self.assertRaisesRegex(AssertionError, 'direct production owner missing/extra'): check(self.root)
            finally: wrong.unlink(); actual.write_bytes(data)
            wrong.write_bytes(data)
            try:
                with self.assertRaisesRegex(AssertionError, 'owner|duplicate|extra'): check(self.root)
            finally: wrong.unlink()
            check(self.root)


if __name__ == '__main__':
    unittest.main()
