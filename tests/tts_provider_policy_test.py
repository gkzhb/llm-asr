"""Exact source and aapt-shaped metadata negatives; no Android/device acceptance."""
import copy
import json
import tempfile
import zipfile
import sys
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import tts_provider_policy as policy

TREE = '''E: manifest
  E: application
    E: service
      A: android:name="org.llmasr.minimal.AsrImeService"
    E: service
      A: android:name="org.llmasr.minimal.tts.MeloTextToSpeechService"
      A: android:label="MeloTTS · 离线朗读"
      A: android:exported=true
      E: intent-filter
        E: action
          A: android:name="android.intent.action.TTS_SERVICE"
        E: category
          A: android:name="android.intent.category.DEFAULT"
      E: meta-data
        A: android:name="android.speech.tts"
        A: android:resource=@0x7f010001
'''

class ProviderMetadataTests(unittest.TestCase):
    def test_source_and_compiled_negatives(self):
        source = ET.parse(ROOT / 'android/app/AndroidManifest.xml').getroot()
        policy.check_xml(source)
        policy.check_engine_xml((ROOT / 'android/app/res/xml/melo_tts_engine.xml').read_bytes())
        name = policy.ANDROID + 'name'
        for attribute, value in [('permission', 'android.permission.BIND_TEXT_SERVICE'), ('process', ':tts'),
                                 ('exported', 'false'), ('foregroundServiceType', 'mediaPlayback')]:
            bad = copy.deepcopy(source)
            next(n for n in bad.iter('service') if n.get(name) == '.tts.MeloTextToSpeechService').set(policy.ANDROID + attribute, value)
            with self.subTest(attribute=attribute), self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.check_xml(bad)
        policy.check_tree(TREE, '0x7f010001')
        policy.check_tree(TREE.replace('E: manifest', 'E: manifest\n  A: package="org.llmasr.minimal"'), '0x7f010001')
        for before, after in [('TTS_SERVICE', 'RECOGNITION_SERVICE'), ('category.DEFAULT', 'category.BROWSABLE'),
                              ('android.speech.tts"', 'android.speech.tts.wrong"'), ('resource=@0x7f010001', 'resource=@0x7f010002'),
                              ('exported=true', 'exported=false'), ('E: intent-filter', 'E: intent-filter\n        E: data'),
                              ('E: meta-data', 'E: meta-data\n        E: intent-filter'),
                              ('      E: intent-filter', '      A: android:permission="fake.permission"\n      E: intent-filter')]:
            with self.subTest(before=before), self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.check_tree(TREE.replace(before, after), '0x7f010001')
        for bad in [TREE + TREE, TREE.replace('A: android:exported=true', 'A: exported=true'),
                    TREE + '        A: android:value="extra"\n',
                    TREE.replace('A: android:exported=true', 'A: evil-android:exported=true'), TREE.replace('E: service', 'E: receiver', 1)]:
            with self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.check_tree(bad)
        policy.check_compiled_engine('E: tts-engine\n')
        for bad in ['E: tts-engine\n  A: android:settingsActivity="extra"', 'E: wrong', 'E: tts-engine\n  E: extra']:
            with self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.check_compiled_engine(bad)
        for bad in ['<tts-engine settingsActivity="extra"/>', '<tts-engine><extra/></tts-engine>', '<wrong/>']:
            with self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.check_engine_xml(bad)

class CompiledEntryTests(unittest.TestCase):
    def test_exact_entry_report_package_and_negative_shapes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory); apk = root / 'synthetic.ap_'
            def archive(with_engine=True, data=b'synthetic binary xml'):
                with zipfile.ZipFile(apk, 'w') as z:
                    if with_engine: z.writestr('res/xml/melo_tts_engine.xml', data)
            archive()
            (root / 'manifest-tree.txt').write_text(TREE.replace('E: manifest', 'E: manifest\n  A: package="org.llmasr.minimal"'))
            (root / 'resources.txt').write_text('Package name=org.llmasr.minimal id=7f\n  resource 0x7f010001 xml/melo_tts_engine\n    () (file) res/xml/melo_tts_engine.xml type=XML\n')
            (root / 'melo-engine-tree.txt').write_text('E: tts-engine\n')
            policy.bind_entry(apk, root); policy.verify_entry(apk, root)
            for bad in ['Package name=foreign.package id=7f\n  resource 0x7f010001 xml/melo_tts_engine\n',
                        'Package name=org.llmasr.minimal id=7f\n  resource 0x80010001 xml/melo_tts_engine\n',
                        'Package name=org.llmasr.minimal id=7f\n  resource 0x7f010001 foreign.package:xml/melo_tts_engine\n',
                        'resource 0x7f010001 xml/melo_tts_engine\n']:
                with self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.compiled_resource_id(bad)
            archive(False)
            with self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.verify_entry(apk, root)
            archive(data=b'changed binary xml')
            with self.assertRaisesRegex(ValueError, 'Melo TTS'): policy.verify_entry(apk, root)
            archive(); policy.bind_entry(apk, root)
            for name in ('resources.txt','melo-engine-tree.txt','manifest-tree.txt'):
                p=root/name; original=p.read_bytes();p.write_bytes(original+b'\n')
                with self.assertRaisesRegex(ValueError,'Melo TTS'):policy.verify_entry(apk,root)
                p.write_bytes(original)
            policy.verify_entry(apk,root)
            manifest_path = root/'manifest-tree.txt'; original_manifest = manifest_path.read_text()
            manifest_path.write_text(original_manifest.replace('package="org.llmasr.minimal"','package="foreign.package"'))
            with self.assertRaisesRegex(ValueError,'Melo TTS'):policy.bind_entry(apk,root)
            manifest_path.write_text(original_manifest)
            resource_path = root/'resources.txt'; original_resources = resource_path.read_text()
            resource_path.write_text(original_resources.replace('res/xml/melo_tts_engine.xml','res/xml/foreign.xml'))
            with self.assertRaisesRegex(ValueError,'Melo TTS'):policy.bind_entry(apk,root)
            resource_path.write_text(original_resources)
            policy.verify_entry(apk,root)
            default = '    () (file) res/xml/melo_tts_engine.xml type=XML\n'
            for extra in ['    (land) (file) res/xml-land/other.xml type=XML\n',
                          default, '    (en) (file) res/xml-en/other.xml type=XML\n']:
                for text in (original_resources + extra, original_resources.replace(default, extra + default)):
                    resource_path.write_text(text)
                    with self.assertRaisesRegex(ValueError,'Melo TTS'):policy.bind_entry(apk,root)
            for text in [original_resources.replace(default, default + '  () (file) res/xml/other.xml type=XML\n'),
                         original_resources + 'Package name=foreign.package id=80\n',
                         original_resources.replace('xml/melo_tts_engine','foreign.package:xml/melo_tts_engine',1),
                         original_resources + '    unknown-continuation\n']:
                resource_path.write_text(text)
                with self.assertRaisesRegex(ValueError,'Melo TTS'):policy.bind_entry(apk,root)
            resource_path.write_text(original_resources)
            policy.verify_entry(apk,root)

if __name__ == '__main__': unittest.main()
