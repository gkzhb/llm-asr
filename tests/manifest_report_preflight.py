#!/usr/bin/env python3
"""Manual, synthetic check of the real Gradle identity test mutations, NOT APK evidence."""
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gradle_apk_identity_test as identity
from tts_provider_policy import bind_entry
from tts_provider_policy_test import TREE


def manifest_report():
    activities = ''.join(
        f'    E: activity\n      A: android:name="org.llmasr.minimal.{name}"\n'
        '      A: android:enableOnBackInvokedCallback=true\n'
        for name in ('MainActivity', 'ModelManagementActivity', 'LogsActivity', 'ImeTextEditActivity'))
    return '''E: manifest
  A: package="org.llmasr.minimal"
  E: queries
    E: intent
      E: action
        A: android:name="android.intent.action.TTS_SERVICE"
  E: uses-permission
    A: android:name="android.permission.RECORD_AUDIO"
  E: application
    A: android:debuggable=true
    A: android:allowBackup=false
    A: android:extractNativeLibs=true
    E: uses-native-library
      A: android:name="libOpenCL.so"
      A: android:required=false
    E: provider
      A: android:name="androidx.startup.InitializationProvider"
      A: android:authorities="org.llmasr.minimal.androidx-startup"
      A: android:exported=false
      E: meta-data
        A: android:name="androidx.emoji2.text.EmojiCompatInitializer"
        A: android:value="androidx.startup"
      E: meta-data
        A: android:name="androidx.lifecycle.ProcessLifecycleInitializer"
        A: android:value="androidx.startup"
''' + activities + '''      A: android:theme=@0x0103023d
      A: android:taskAffinity=""
      A: android:exported=false
      A: android:excludeFromRecents=true
      A: android:windowSoftInputMode="adjustResize"
''' + TREE[TREE.index('    E: service\n'):]


def dex_tables():
    # Only the string/type/class tables consumed by defined_classes; not executable code.
    data = bytearray(192)
    data[:8] = b'dex\n035\0'
    struct.pack_into('<I', data, 40, 0x12345678)
    for header, offset in ((56, 112), (64, 120), (96, 128)):
        struct.pack_into('<II', data, header, 2, offset)
    for i, name in enumerate((b'Lkotlin/jvm/internal/Intrinsics;', b'Lfixture/Owner;')):
        struct.pack_into('<I', data, 112 + 4 * i, len(data))
        struct.pack_into('<I', data, 120 + 4 * i, i)
        struct.pack_into('<I', data, 128 + 32 * i, i)
        data.extend(bytes([len(name)]) + name + b'\0')
    return data


class ManifestReportPreflight(unittest.TestCase):
    # Reuse the late test bodies directly, never their real-package setUp or dist fallback.
    test_positive_existing_apk = identity.IdentityTests.test_positive_existing_apk
    test_activity_back_opt_in_rejected = identity.IdentityTests.test_activity_back_opt_in_rejected
    test_backup_policy_rejected = identity.IdentityTests.test_backup_policy_rejected
    test_stale_manifest_report_binding_rejected = identity.IdentityTests.test_stale_manifest_report_binding_rejected

    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix='manifest-preflight-')
        self.addCleanup(directory.cleanup)
        self.report = Path(directory.name)
        self.apk = self.report / 'synthetic.zip'
        assets = identity.module.package_assets
        opaque = b'not a model'
        notice = b'X' * 1075
        native = b'not an ELF'
        digest = assets.sha
        # Fixture-only expected bytes. No verifier, parser, binding or policy function is replaced.
        self.enterContext(patch.multiple(assets, MODEL_BYTES=len(opaque), MODEL_SHA256=digest(opaque),
                                         MIT_SHA256=digest(notice)))
        self.baseline = {'signing_certificate_sha256': 'a' * 64, 'native': {'sha256': digest(native)},
                         'files': {'android/app/src/fixture/Owner.kt': '0' * 64,
                                   'android/app/assets/' + assets.MIT: digest(notice),
                                   'reports/p0/mnn-model-manifest.json': digest(b'{}')}}
        with zipfile.ZipFile(self.apk, 'x') as archive:
            archive.writestr('classes.dex', dex_tables())
            archive.writestr('lib/arm64-v8a/libqwen_asr_jni.so', native)
            archive.writestr('assets/model-manifest.json', b'{}')
            archive.writestr('assets/' + assets.MODEL, opaque)
            archive.writestr('assets/' + assets.MIT, notice)
            archive.writestr('res/xml/melo_tts_engine.xml', b'synthetic binary xml')
        (self.report / 'signature.txt').write_text('Signer #1 certificate SHA-256 digest: ' + 'a' * 64 + '\n')
        (self.report / 'manifest-tree.txt').write_text(manifest_report())
        (self.report / 'melo-engine-tree.txt').write_text('E: tts-engine\n')
        (self.report / 'resources.txt').write_text('Package name=org.llmasr.minimal id=7f\n'
                                                  '  resource 0x7f010001 xml/melo_tts_engine\n'
                                                  '    () (file) res/xml/melo_tts_engine.xml type=XML\n')
        bind_entry(self.apk, self.report)


if __name__ == '__main__':
    if len(sys.argv) != 1:
        raise SystemExit('usage: manifest_report_preflight.py (synthetic only; no overrides)')
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(ManifestReportPreflight)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    if not result.wasSuccessful() or result.testsRun != 4 or result.skipped or result.expectedFailures:
        raise SystemExit(1)
    print('Synthetic Manifest fixtures only; no APK, signing or device acceptance.')
