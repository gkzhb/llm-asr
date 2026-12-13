#!/usr/bin/env python3
"""Exact source/merged XML recording contract, not signed APK or runtime permission acceptance."""
import copy
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
ANDROID = '{http://schemas.android.com/apk/res/android}'
PERMISSION = {ANDROID + 'name': 'android.permission.RECORD_AUDIO'}
TOOLS = '{http://schemas.android.com/tools}'
REMOVAL = {ANDROID + 'name': 'org.llmasr.minimal.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION', TOOLS + 'node': 'remove'}
FEATURE = {ANDROID + 'name': 'android.hardware.microphone', ANDROID + 'required': 'false'}
PROFILE_RECEIVER = {ANDROID + 'name': 'androidx.profileinstaller.ProfileInstallReceiver',
                    TOOLS + 'node': 'remove', TOOLS + 'ignore': 'MissingClass'}
STARTUP_PROVIDER = {ANDROID + 'name': 'androidx.startup.InitializationProvider',
                    ANDROID + 'authorities': 'org.llmasr.minimal.androidx-startup', ANDROID + 'exported': 'false'}
STARTUP_MERGE = {**STARTUP_PROVIDER, TOOLS + 'node': 'merge', TOOLS + 'ignore': 'MissingClass'}
PROFILE_INITIALIZER = {ANDROID + 'name': 'androidx.profileinstaller.ProfileInstallerInitializer', TOOLS + 'node': 'remove'}
STARTUP_INITIALIZERS = {'androidx.emoji2.text.EmojiCompatInitializer', 'androidx.lifecycle.ProcessLifecycleInitializer'}


def check_app_startup(manifest, source):
    application = manifest.find('application')
    # No other node may opt out of MissingClass, even if it is a non-component.
    ignored = [n for n in manifest.iter() if TOOLS + 'ignore' in n.attrib]
    receivers, providers = list(manifest.iter('receiver')), list(manifest.iter('provider'))
    if len(providers) != 1 or application.find('provider') is not providers[0]:
        raise ValueError('Expected one direct private Startup provider')
    provider = providers[0]
    if source:
        if (len(receivers) != 1 or application.find('receiver') is not receivers[0]
                or receivers[0].attrib != PROFILE_RECEIVER or len(receivers[0]) or (receivers[0].text or '').strip()
                or provider.attrib != STARTUP_MERGE or set(ignored) != {receivers[0], provider}
                or len(provider) != 1 or provider[0].tag != 'meta-data' or provider[0].attrib != PROFILE_INITIALIZER
                or len(provider[0]) or (provider[0].text or '').strip()):
            raise ValueError('Unexpected Startup source merger or Lint directive')
    elif (receivers or provider.attrib != STARTUP_PROVIDER or ignored or len(provider) != 2
          or any(n.tag != 'meta-data' or set(n.attrib) != {ANDROID+'name', ANDROID+'value'}
                 or n.get(ANDROID+'value') != 'androidx.startup' or len(n) for n in provider)
          or {n.get(ANDROID+'name') for n in provider} != STARTUP_INITIALIZERS):
        raise ValueError('Unexpected merged Startup/receiver/initializer policy')


def check_manifest(manifest, kind):
    """Shared narrow assertion used by source, real stage and actual merge checks."""
    scope = kind in ('app-source', 'app-staged')
    removals = {tag: 0 for tag in ('permission', 'uses-permission')}
    permissions = []
    for node in manifest:
        if not isinstance(node.tag, str) or not node.tag.startswith(('uses-permission', 'permission')):
            continue
        if scope and node.tag in removals and node.attrib == REMOVAL and not len(node) and not (node.text or '').strip():
            removals[node.tag] += 1
            continue
        permissions.append(node)
    if (any(count > 1 for count in removals.values()) or len(permissions) != 1 or permissions[0].tag != 'uses-permission'
            or permissions[0].attrib != PERMISSION or len(permissions[0]) or (permissions[0].text or '').strip()):
        raise ValueError('Expected exactly RECORD_AUDIO-only, without permission attributes/variants')
    features = manifest.findall('uses-feature')
    application = manifest.find('application')
    if kind == 'runtime-source':
        if manifest.attrib or len(manifest) != 1:
            raise ValueError('Runtime source must contribute only the recording permission')
    elif kind == 'runtime-merged':
        if features or application is not None:
            raise ValueError('Runtime must not contribute microphone/debug policy')
    elif kind in ('app-source', 'app-staged', 'app-merged'):
        if len(features) != 1 or features[0].attrib != FEATURE:
            raise ValueError('Expected optional microphone feature exactly')
        expected = None if kind == 'app-staged' else 'true'
        if application is None or application.get(ANDROID + 'debuggable') != expected:
            raise ValueError('Unexpected App debug policy')
        check_app_startup(manifest, source=scope)
        import sys
        sys.path.insert(0, str(ROOT / 'scripts'))
        from tts_provider_policy import check_xml
        check_xml(manifest, source=scope)
    else:
        raise ValueError('Unknown manifest check kind')


class PermissionTests(unittest.TestCase):
    def test_runtime_source_contract(self):
        check_manifest(ET.parse(ROOT / 'android/asr-runtime/src/main/AndroidManifest.xml').getroot(),
                       'runtime-source')

    def test_app_source_contract(self):
        check_manifest(ET.parse(ROOT / 'android/app/AndroidManifest.xml').getroot(), 'app-source')

    def test_permission_weakenings_rejected(self):
        good = ET.Element('manifest')
        ET.SubElement(good, 'uses-permission', PERMISSION)
        check_manifest(good, 'runtime-source')
        variants = [ET.Element('manifest')]
        extra = copy.deepcopy(good)
        ET.SubElement(extra, 'uses-permission', {ANDROID + 'name': 'android.permission.INTERNET'})
        variants.append(extra)
        duplicate = copy.deepcopy(good)
        duplicate.append(copy.deepcopy(duplicate[0]))
        variants.append(duplicate)
        for attribute, value in [('maxSdkVersion', '32'), ('usesPermissionFlags', 'neverForLocation')]:
            changed = copy.deepcopy(good)
            changed[0].set(ANDROID + attribute, value)
            variants.append(changed)
        for tag in ('uses-permission-sdk-23', 'uses-permission-sdk-m'):
            changed = copy.deepcopy(good)
            changed[0].tag = tag
            variants.append(changed)
            extra_variant = copy.deepcopy(good)
            ET.SubElement(extra_variant, tag, PERMISSION)
            variants.append(extra_variant)
        wrong = copy.deepcopy(good)
        wrong[0].set(ANDROID + 'name', 'android.permission.CAMERA')
        variants.append(wrong)
        for number, variant in enumerate(variants):
            with self.subTest(variant=number):
                for kind in ('runtime-source', 'runtime-merged', 'app-source', 'app-staged', 'app-merged'):
                    with self.assertRaisesRegex(ValueError, 'RECORD_AUDIO-only'):
                        check_manifest(variant, kind)

    def test_exact_optional_source_and_stage_removal(self):
        source = ET.parse(ROOT / 'android/app/AndroidManifest.xml').getroot()
        for kind in ('app-source', 'app-staged'):
            app = copy.deepcopy(source)
            if kind == 'app-staged': del app.find('application').attrib[ANDROID + 'debuggable']
            check_manifest(app, kind)
            removal = next(n for n in app if n.tag == 'uses-permission' and n.attrib == REMOVAL)
            for attr, value in [(ANDROID+'name','android.permission.INTERNET'), (TOOLS+'node','merge'), (TOOLS+'selector','androidx.core'),
                                (ANDROID+'maxSdkVersion','32')]:
                bad = copy.deepcopy(app); bad[list(app).index(removal)].set(attr, value)
                with self.assertRaisesRegex(ValueError, 'RECORD_AUDIO-only'): check_manifest(bad, kind)
            for mutation in ('duplicate','sdk','child','text','declared'):
                bad = copy.deepcopy(app); node = bad[list(app).index(removal)]
                if mutation == 'duplicate': bad.append(copy.deepcopy(node))
                if mutation == 'sdk': node.tag = 'uses-permission-sdk-23'
                if mutation == 'child': ET.SubElement(node,'annotation')
                if mutation == 'text': node.text = 'not empty'
                if mutation == 'declared': del node.attrib[TOOLS+'node']
                with self.assertRaisesRegex(ValueError, 'RECORD_AUDIO-only'): check_manifest(bad, kind)
            without = copy.deepcopy(app)
            for n in list(without):
                if n.attrib == REMOVAL: without.remove(n)
            check_manifest(without, kind)
        with self.assertRaisesRegex(ValueError, 'RECORD_AUDIO-only'): check_manifest(source, 'app-merged')

    def test_startup_lint_exceptions_are_exact_and_source_only(self):
        source = ET.parse(ROOT / 'android/app/AndroidManifest.xml').getroot()
        for kind in ('app-source', 'app-staged', 'app-merged'):
            app = copy.deepcopy(source)
            a = app.find('application')
            p = a.find('provider')
            if kind == 'app-staged':
                del a.attrib[ANDROID+'debuggable']
            if kind == 'app-merged':
                for n in list(app):
                    if n.attrib == REMOVAL: app.remove(n)
                a.remove(a.find('receiver'))
                p.clear(); p.attrib.update(STARTUP_PROVIDER)
                for service in a.findall('service'):
                    service.set(ANDROID+'name', 'org.llmasr.minimal' + service.get(ANDROID+'name'))
                for name in sorted(STARTUP_INITIALIZERS):
                    ET.SubElement(p, 'meta-data', {ANDROID+'name': name, ANDROID+'value': 'androidx.startup'})
            check_manifest(app, kind)
            variants = [('application', TOOLS+'ignore', 'MissingClass'),
                        ('provider', TOOLS+'ignore', 'MissingClass,ExportedContentProvider'),
                        ('provider', TOOLS+'node', 'replace'), ('provider', ANDROID+'exported', 'true'),
                        ('meta-data', TOOLS+'ignore', 'MissingClass')]
            if kind == 'app-merged':
                variants.append(('provider', TOOLS+'ignore', 'MissingClass'))
            else:
                variants += [('receiver', TOOLS+'node', 'merge'), ('receiver', ANDROID+'exported', 'true'),
                             ('receiver', ANDROID+'name', 'wrong.Receiver'), ('receiver', TOOLS+'ignore', 'all')]
            for target, attr, value in variants:
                bad = copy.deepcopy(app)
                next(bad.iter(target)).set(attr, value)
                with self.subTest(kind=kind, target=target, attr=attr), self.assertRaisesRegex(ValueError, 'Startup'):
                    check_manifest(bad, kind)

    def test_feature_and_debug_weakenings_rejected(self):
        app = ET.parse(ROOT / 'android/app/AndroidManifest.xml').getroot()
        for mode in ('app-source', 'app-merged'):
            for change in ('required', 'missing-feature', 'debug'):
                bad = copy.deepcopy(app)
                if mode == 'app-merged':
                    for n in list(bad):
                        if n.attrib == REMOVAL: bad.remove(n)
                if change == 'required':
                    bad.find('uses-feature').set(ANDROID + 'required', 'true')
                elif change == 'missing-feature':
                    bad.remove(bad.find('uses-feature'))
                else:
                    bad.find('application').set(ANDROID + 'debuggable', 'false')
                with self.subTest(mode=mode, change=change), self.assertRaises(ValueError):
                    check_manifest(bad, mode)
        with self.assertRaisesRegex(ValueError, 'debug policy'):
            check_manifest(app, 'app-staged')


if __name__ == '__main__':
    unittest.main()
