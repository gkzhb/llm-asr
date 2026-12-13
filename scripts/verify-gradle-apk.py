#!/usr/bin/env python3
"""Independent-output checks for an actual AGP APK (not Android/device acceptance)."""
import argparse
import hashlib
import json
from native_build_lease import lease
import os
import re
import shutil
import subprocess
import tempfile
import uuid
import zipfile
from pathlib import Path

from dex_class_inventory import defined_classes
import app_package_assets as package_assets

ROOT = Path(__file__).resolve().parents[1]


def approved_native_source():
    import importlib.util
    spec = importlib.util.spec_from_file_location('approved_native_sources', ROOT / 'scripts/prepare-native-sources.py')
    preparer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(preparer)
    return preparer.approved_source_root()


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def collect_build_inputs(root):
    """Live build inventory; shared by actual receipts and isolated input-negative tests."""
    baseline = json.loads((root / 'gradle/baseline-inputs.json').read_text())
    inputs = set(baseline['files'])
    for relative in ['settings.gradle.kts', 'build.gradle.kts', 'gradle.properties',
                     'flake.nix', 'flake.lock', 'gradlew', 'gradlew.bat',
                     'buildscript-gradle.lockfile', 'android/app/gradle.lockfile',
                     'core/build.gradle.kts', 'core/gradle.lockfile',
                     'android/asr-runtime/build.gradle.kts', 'android/asr-runtime/gradle.lockfile']:
        inputs.add(relative)
    for folder in ['gradle', 'scripts', 'tests', 'android/app/res', 'native/cmake', 'native/tts',
                   'core/src', 'android/asr-runtime/src']:
        inputs.update(str(p.relative_to(root)) for p in (root / folder).rglob('*')
                      if p.is_file() and '__pycache__' not in p.parts)
    inputs.add('android/app/build.gradle.kts')
    inputs.add('native/source-lock.json')
    import importlib.util
    spec = importlib.util.spec_from_file_location('android_test_inputs', ROOT / 'scripts/verify-android-test-apk.py')
    checker = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(checker)
    inputs.update(checker.module_inputs(root))
    return {relative: sha(root / relative) for relative in sorted(inputs)}


def has_inspector_jar(names):
    return any(Path(name).name.lower() == 'inspector.jar' for name in names)


def has_inspection_dex(classes):
    # The official UI runtime classes.jar contains this one marker. It is not
    # in the embedded inspector's DEX; do not admit its package or subtypes.
    marker = b'Landroidx/inspection/compose/ui/ProguardDetection;'
    return any(name != marker and (name.startswith(b'Landroidx/inspection/') or
                                   (name.startswith(b'Landroidx/compose/') and b'/inspection/' in name))
               for name in classes)


def check_identity(apk, baseline, reports):
    signature = (reports / 'signature.txt').read_text()
    certificates = re.findall(r'Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})', signature)
    if certificates != [baseline['signing_certificate_sha256']]:
        raise ValueError('Signing identity mismatch')
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError("Duplicate ZIP entries")
        if has_inspector_jar(names):
            raise ValueError('Android Studio inspector JAR in product')
        dex_files = [n for n in names if re.fullmatch(r'classes(?:\d+)?\.dex', n)]
        if not dex_files:
            raise ValueError('DEX missing')
        classes = set()
        for name in dex_files:
            definitions = defined_classes(archive.read(name))
            if classes.intersection(definitions):
                raise ValueError('Duplicate production/runtime owner across DEX files')
            classes.update(definitions)
        if has_inspection_dex(classes):
            raise ValueError('Android Studio inspection classes in product DEX')
        # ImePanelContent is a top-level Compose file with no same-name class.
        # Require its exact Kotlin JVM owner, not a generic fallback to any *Kt facade.
        owners = {'org/llmasr/minimal/ImePanelContentKt' if p == 'android/app/src/org/llmasr/minimal/ImePanelContent.kt'
                  else p.removeprefix('android/app/src/').rsplit('.', 1)[0]
                  for p in baseline['files'] if p.endswith(('.kt', '.java'))}
        for name in owners:
            if ('L' + name + ';').encode() not in classes:
                raise ValueError('Production Kotlin/Java owner definition missing: ' + name)
        if b'Lkotlin/jvm/internal/Intrinsics;' not in classes:
            raise ValueError('Kotlin runtime definition missing')
        native = archive.read('lib/arm64-v8a/libqwen_asr_jni.so')
        if hashlib.sha256(native).hexdigest() != baseline['native']['sha256']:
            raise ValueError('AGP changed the frozen native payload')
        expected_assets = {relative.removeprefix('android/app/')
                           for relative in baseline['files'] if relative.startswith('android/app/assets/')}
        package_assets.check_silero_archive(archive)
        expected_assets.update(['assets/model-manifest.json', 'assets/' + package_assets.MODEL])
        actual_assets = {name for name in names if name.startswith('assets/') and not name.endswith('/')}
        if actual_assets != expected_assets:
            raise ValueError('APK asset inventory mismatch')
        for name in expected_assets:
            if name == 'assets/' + package_assets.MODEL:
                expected = package_assets.MODEL_SHA256
            elif name == 'assets/model-manifest.json':
                expected = baseline['files']['reports/p0/mnn-model-manifest.json']
            else:
                expected = baseline['files']['android/app/' + name]
            if hashlib.sha256(archive.read(name)).hexdigest() != expected:
                raise ValueError('APK asset hash mismatch: ' + name)
    tree = (reports / 'manifest-tree.txt').read_text()
    from tts_provider_policy import verify_entry
    verify_entry(apk, reports)
    check_activity_back_policy(tree)
    check_optional_opencl(tree)
    check_private_editor(tree)
    check_compose_manifest_budget(tree)
    for key, value in [('debuggable', 'true'), ('allowBackup', 'false'), ('extractNativeLibs', 'true')]:
        if not re.search(r'android:' + key + r'[^\n]*=' + value + r'(?:\s|$)', tree):
            raise ValueError('Manifest policy mismatch: ' + key)


def check_tts_queries(tree):
    """Fail closed on exact Android 11+ TTS visibility, including nested/extra queries."""
    nodes = []
    for line in tree.splitlines():
        match = re.fullmatch(r'(\s*)E: ([\w-]+)(?:\s.*)?', line)
        if match: nodes.append((len(match[1]), match[2], line))
    roots = [i for i, (_, kind, _) in enumerate(nodes) if kind == 'queries']
    if len(roots) != 1:
        raise ValueError('TTS query budget mismatch')
    start = roots[0]
    depth = nodes[start][0]
    end = next((i for i in range(start + 1, len(nodes)) if nodes[i][0] <= depth), len(nodes))
    block_nodes = nodes[start:end]
    parent = next((nodes[i] for i in range(start - 1, -1, -1) if nodes[i][0] < depth), None)
    if parent is None or parent[1] != 'manifest':
        raise ValueError('TTS query budget mismatch')
    if [n[1] for n in block_nodes] != ['queries', 'intent', 'action'] or not (block_nodes[0][0] < block_nodes[1][0] < block_nodes[2][0]):
        raise ValueError('TTS query budget mismatch')
    lines = tree.splitlines()
    begin = lines.index(nodes[start][2])
    finish = next((i for i in range(begin + 1, len(lines)) if re.match(r'^\s*E:', lines[i]) and len(lines[i]) - len(lines[i].lstrip()) <= depth), len(lines))
    raw_attrs = [line for line in lines[begin:finish] if line.strip().startswith('A:')]
    attrs = [line.strip() for line in raw_attrs]
    if (len(attrs) != 1 or len(raw_attrs[0]) - len(raw_attrs[0].lstrip()) <= block_nodes[2][0] or
            lines.index(raw_attrs[0], begin) <= lines.index(block_nodes[2][2], begin)):
        raise ValueError('TTS query budget mismatch')
    if not re.fullmatch(r'A: (?:android:|http://schemas.android.com/apk/res/android:)name(?:\(0x[0-9a-fA-F]+\))?="android.intent.action.TTS_SERVICE"(?: \(Raw: "android.intent.action.TTS_SERVICE"\))?', attrs[0]):
        raise ValueError('TTS query budget mismatch')


def check_compose_manifest_budget(tree):
    """AndroidX may contribute one private provider, not new permissions or receivers."""
    check_tts_queries(tree)
    stack = []
    nodes = []
    for line in tree.splitlines():
        item = re.fullmatch(r'(\s*)E: ([\w-]+)(?:\s.*)?', line)
        if item:
            depth, kind = len(item[1]), item[2]
            while stack and stack[-1][0] >= depth:
                stack.pop()
            entry = (depth, kind, {}, stack[-1] if stack else None)
            nodes.append(entry)
            stack.append(entry)
        else:
            attr = re.fullmatch(r'\s*A: (?:android:|http://schemas.android.com/apk/res/android:)([\w-]+)(?:\(0x[0-9a-fA-F]+\))?=(.*)', line)
            if attr and stack:
                value = attr[2]
                quoted = re.fullmatch(r'"([^"]*)"(?: \(Raw: "\1"\))?', value)
                attributes = stack[-1][2]
                if attr[1] in attributes:
                    raise ValueError('Compose manifest duplicate Android attribute: ' + attr[1])
                attributes[attr[1]] = quoted[1] if quoted else value
    queries = [n for n in nodes if n[1] == 'queries']
    if len(queries) != 1 or queries[0][2] or queries[0][3] is None or queries[0][3][1] != 'manifest':
        raise ValueError('TTS query budget mismatch')
    descendants = [n for n in nodes if n[3] is queries[0] or (n[3] is not None and n[3][3] is queries[0])]
    if ([n[1] for n in descendants] != ['intent', 'action'] or descendants[0][2] or
            descendants[1][3] is not descendants[0] or descendants[1][2] != {'name': 'android.intent.action.TTS_SERVICE'} or
            any(n[3] is descendants[1] for n in nodes)):
        raise ValueError('TTS query budget mismatch')
    classes = [n for n in nodes if n[1] in {'provider', 'receiver', 'permission', 'permission-tree', 'permission-group',
                                             'uses-permission', 'uses-permission-sdk-23', 'uses-permission-sdk-m', 'service'}]
    permissions = [n[2].get('name') for n in classes if n[1].startswith('uses-permission')]
    if permissions != ['android.permission.RECORD_AUDIO'] or any(n[1].startswith('permission') or n[1]=='receiver' for n in classes):
        raise ValueError('Compose manifest permission/receiver budget mismatch')
    providers = [n for n in classes if n[1]=='provider']
    services = [n for n in classes if n[1]=='service']
    if len(providers)!=1 or len(services)!=2 or {n[2].get('name') for n in services}!={'org.llmasr.minimal.AsrImeService', 'org.llmasr.minimal.tts.MeloTextToSpeechService'}:
        raise ValueError('Compose manifest component budget mismatch')
    from tts_provider_policy import check_tree
    check_tree(tree)
    provider = providers[0]
    attrs = provider[2]
    if (provider[3] is None or provider[3][1]!='application' or set(attrs)!={'name','authorities','exported'}
            or attrs['name']!='androidx.startup.InitializationProvider'
            or attrs['authorities']!='org.llmasr.minimal.androidx-startup'
            or attrs['exported'] not in {'false','0','0x0','0x00000000'}):
        raise ValueError('Compose manifest expected private Startup provider')
    contents = [n for n in nodes if n[3] is provider]
    if (len(contents)!=2 or any(n[1]!='meta-data' or set(n[2])!={'name','value'} or n[2]['value']!='androidx.startup' for n in contents)
            or {n[2]['name'] for n in contents}!={'androidx.emoji2.text.EmojiCompatInitializer','androidx.lifecycle.ProcessLifecycleInitializer'}):
        raise ValueError('Compose manifest unexpected Startup initializer')


def check_optional_opencl(tree):
    lines = tree.splitlines()
    libraries = []
    for index, line in enumerate(lines):
        node = re.fullmatch(r'(\s*)E: uses-native-library(?:\s+.*)?', line)
        if not node:
            continue
        depth = len(node[1])
        attributes = []
        for following in lines[index + 1:]:
            following_depth = len(following) - len(following.lstrip())
            if following.strip() and following_depth <= depth:
                break
            if following_depth == depth + 2 and following.lstrip().startswith('A: '):
                attributes.append(following)
        direct = '\n'.join(attributes)
        names = re.findall(r'android:name[^\n]*?="([^"]+)"', direct)
        optional = re.findall(r'android:required[^\n]*=false(?:\s|$)', direct)
        libraries.append((names, len(optional)))
    if libraries != [(['libOpenCL.so'], 1)]:
        raise ValueError('Optional OpenCL native-library policy mismatch')


def check_private_editor(tree):
    if re.search(r'^\s*E: activity-alias(?:\s|$)', tree, re.M):
        raise ValueError('Private editor unexpected Activity alias component')
    def parse_attribute(line):
        # A complete direct aapt2 attribute, never a substring/value borrowed from another namespace.
        match = re.fullmatch(r'\s*A: (?:android:|http://schemas\.android\.com/apk/res/android:)([A-Za-z][A-Za-z0-9]*)(?:\(0x[0-9a-fA-F]{8}\))?=("[^"\r\n]*"|true|false|@?0x[0-9a-fA-F]+|-?[0-9]+)(?: \(Raw: "([^"\r\n]*)"\))?\s*', line)
        if match is None:
            raise ValueError('Private editor unparsed/foreign attribute')
        key, token, raw = match.groups()
        value = token[1:-1] if token.startswith('"') else token == 'true' if token in ('true', 'false') else int(token.removeprefix('@'), 0) if token.startswith(('0x', '@0x')) else int(token, 10)
        if token.startswith('@') and key != 'theme':
            raise ValueError('Private editor unexpected resource reference')
        if raw is not None:
            if token.startswith('@') and key == 'theme':
                agrees = raw in (token, '@android:style/Theme.Material.Light.Dialog.NoActionBar.MinWidth')
            elif isinstance(value, str):
                agrees = raw == value
            elif type(value) is bool:
                agrees = raw == str(value).lower()
            else:
                try:
                    agrees = int(raw, 0) == value
                except ValueError:
                    agrees = raw == 'adjustResize' and key == 'windowSoftInputMode' and value == 16
            if not agrees:
                raise ValueError('Private editor contradictory raw attribute')
        return key, value

    lines = tree.splitlines()
    found = []
    identities = []
    expected_names = {'org.llmasr.minimal.' + name for name in ('MainActivity', 'ModelManagementActivity', 'LogsActivity', 'ImeTextEditActivity')}
    for index, line in enumerate(lines):
        match = re.fullmatch(r'(\s*)E: activity(?:\s+.*)?', line)
        if not match:
            continue
        depth = len(match[1])
        body = []
        for following in lines[index + 1:]:
            if following.strip() and len(following) - len(following.lstrip()) <= depth:
                break
            body.append(following)
        attributes = {}
        for line in body:
            if len(line) - len(line.lstrip()) != depth + 2 or not line.lstrip().startswith('A:'):
                continue
            key, value = parse_attribute(line)
            if key in attributes:
                raise ValueError('Private editor duplicate logical attribute: ' + key)
            attributes[key] = value
        name = attributes.get('name')
        if not isinstance(name, str) or name in identities:
            raise ValueError('Private editor Activity identity missing/duplicated')
        identities.append(name)
        if name != 'org.llmasr.minimal.ImeTextEditActivity':
            continue
        allowed = {'name', 'exported', 'excludeFromRecents', 'windowSoftInputMode', 'enableOnBackInvokedCallback', 'theme', 'taskAffinity'}
        if set(attributes) != allowed:
            raise ValueError('Private editor exact attributes mismatch')
        # android.R.style.Theme_Material_Light_Dialog_NoActionBar_MinWidth in SDK 35.
        if attributes['theme'] != 0x0103023d:
            raise ValueError('Private editor modal theme mismatch')
        if attributes['taskAffinity'] != '':
            raise ValueError('Private editor task affinity must be empty')
        if attributes['windowSoftInputMode'] not in ('adjustResize', 16):
            raise ValueError('Private editor resize policy mismatch')
        found.append(attributes)
        for key, expected in [('exported', False), ('excludeFromRecents', True), ('enableOnBackInvokedCallback', True)]:
            value = attributes[key]
            # Pinned aapt2 bool renderings: literals or typed integer false0 / true1,0xffffffff.
            valid = value is expected or type(value) is int and value in ((1, 0xffffffff) if expected else (0,))
            if not valid:
                raise ValueError('Private editor policy mismatch: ' + key)
        if any('E: intent-filter' in s or 'android:process' in s or 'android:permission' in s for s in body):
            raise ValueError('Private editor has external/filter/process policy')
    if len(found) != 1 or len(identities) != 4 or set(identities) != expected_names:
        raise ValueError('Private editor exact four Activity identities mismatch')


def check_activity_back_policy(tree):
    # Bound each component by its tree indentation; never borrow an opt-in from
    # a following service/activity or nested child. Only direct attributes count.
    lines = tree.splitlines()
    activities = {}
    for index, line in enumerate(lines):
        node = re.fullmatch(r'(\s*)E: activity(?:\s+.*)?', line)
        if not node:
            continue
        depth = len(node[1])
        attributes = []
        for following in lines[index + 1:]:
            following_depth = len(following) - len(following.lstrip())
            if following.strip() and following_depth <= depth:
                break
            if following_depth == depth + 2 and following.lstrip().startswith('A: '):
                attributes.append(following)
        direct = '\n'.join(attributes)
        names = re.findall(r'android:name[^\n]*?="([^"]+)"', direct)
        if len(names) != 1 or names[0] in activities:
            raise ValueError('Activity identity missing/duplicated')
        activities[names[0]] = direct
    for name in ['MainActivity', 'ModelManagementActivity', 'LogsActivity', 'ImeTextEditActivity']:
        direct = activities.get('org.llmasr.minimal.' + name, '')
        if not re.search(r'android:enableOnBackInvokedCallback[^\n]*=true(?:\s|$)', direct):
            raise ValueError('Activity modern back opt-in missing: ' + name)


def verify_legacy_binding(apk, report, native_build, report_names, baseline, *, source_root=ROOT):
    # Reuse the existing actual-checker contract, with freshly collected reports
    # bound to THIS APK. Never rewrite reports/apk or use a previous package report.
    with tempfile.TemporaryDirectory(prefix='legacy-check-', dir=report) as temporary:
        fixture = Path(temporary)
        (fixture / 'dist').mkdir()
        shutil.copyfile(apk, fixture / 'dist/qwen-asr-minimal-debug.apk')
        destination = fixture / 'reports/apk'
        destination.mkdir(parents=True)
        for name in [*report_names, 'melo-entry-binding.json']:
            if not (destination / name).exists():
                shutil.copyfile(report / name, destination / name)
        shutil.copyfile(native_build / 'artifact/native-link-provenance.json',
                        destination / 'native-link-provenance.json')
        compose_notice = 'android/app/assets/COMPOSE-NOTICES.txt'
        for relative in ['android/app/assets/KOTLIN-LICENSE.txt',
                         'android/app/assets/KOTLIN-NOTICES.txt', compose_notice, 'reports/p0/mnn-model-manifest.json']:
            source = source_root / relative
            path = fixture / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, path)
            if relative == compose_notice and sha(path) != baseline['files'][relative]:
                raise ValueError('Compose notice source pin mismatch')
        from apk_report_binding import payload
        binding = payload(fixture / 'dist/qwen-asr-minimal-debug.apk', destination)
        (destination / 'apk-report-binding.json').write_text(json.dumps(binding) + '\n')
        subprocess.run(['python3', str(ROOT / 'scripts/check-minimal-apk.py'), '--root', str(fixture)], check=True)
        shutil.copyfile(destination / 'apk-report-binding.json', report / 'apk-report-binding.json')
        shutil.copyfile(destination / 'native-link-provenance.json', report / 'native-link-provenance.json')


def verify(apk_dir, report_dir, native_build):
    # One generation from native reads/replay through APK/native report copies.
    with lease(native_build.absolute()) as fd:
        return _verify_locked(apk_dir, report_dir, native_build, fd)


def _verify_locked(apk_dir, report_dir, native_build, lock_fd):
    baseline = json.loads((ROOT / 'gradle/baseline-inputs.json').read_text())
    subprocess.run(['python3', str(ROOT / 'tests/module_owners_test.py')], check=True)
    import importlib.util
    spec = importlib.util.spec_from_file_location('native_verify', ROOT / 'scripts/verify-native-artifact.py')
    native_verify = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(native_verify)
    native_result = native_verify.verify(native_build.absolute(), approved_native_source(), lock_fd)
    package_assets.validate_notice_pins(ROOT, baseline)
    package_assets.read_model(ROOT, baseline)
    apks = sorted(apk_dir.glob('*.apk'))
    if len(apks) != 1:
        raise ValueError('Expected exactly one AGP APK, got ' + str(apks))
    apk = apks[0]
    sdk = Path(os.environ['ANDROID_HOME'])
    tools = sdk / 'build-tools/35.0.0'
    report = report_dir / ('run-' + uuid.uuid4().hex)
    report.mkdir(parents=True, exist_ok=False)
    commands = {
        'signature.txt': [str(tools / 'apksigner'), 'verify', '--verbose', '--print-certs', str(apk)],
        'badging.txt': [str(tools / 'aapt2'), 'dump', 'badging', str(apk)],
        'permissions.txt': [str(tools / 'aapt2'), 'dump', 'permissions', str(apk)],
        'manifest-tree.txt': [str(tools / 'aapt2'), 'dump', 'xmltree', str(apk), '--file', 'AndroidManifest.xml'],
        'ime-method-tree.txt': [str(tools / 'aapt2'), 'dump', 'xmltree', str(apk), '--file', 'res/xml/method.xml'],
        'melo-engine-tree.txt': [str(tools / 'aapt2'), 'dump', 'xmltree', str(apk), '--file', 'res/xml/melo_tts_engine.xml'],
        'resources.txt': [str(tools / 'aapt2'), 'dump', 'resources', str(apk)],
    }
    for name, command in commands.items():
        with (report / name).open('w') as output:
            subprocess.run(command, stdout=output, check=True)
    subprocess.run([str(tools / 'zipalign'), '-c', '-p', '4', str(apk)], check=True)
    from tts_provider_policy import bind_entry
    bind_entry(apk, report)
    check_identity(apk, baseline, report)
    # Inspect AGP's actual compiled classes, not the legacy JNI check's classes.
    with tempfile.TemporaryDirectory(prefix='jni-classes-', dir=report) as temporary:
        classes = Path(temporary)
        class_roots = [ROOT / 'android/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes',
                       ROOT / 'android/app/build/tmp/kotlin-classes/debug',
                       ROOT / 'android/asr-runtime/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes',
                       ROOT / 'android/asr-runtime/build/tmp/kotlin-classes/debug',
                       ROOT / 'core/build/classes/java/main',
                       ROOT / 'core/build/classes/kotlin/main']
        for source in class_roots:
            if not source.is_dir():
                raise ValueError('AGP class output missing: ' + str(source))
            for path in source.rglob('*.class'):
                destination = classes / path.relative_to(source)
                if destination.exists():
                    raise ValueError('Duplicate AGP class owner: ' + str(destination))
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, destination)
        native = Path(temporary) / 'libqwen_asr_jni.so'
        with zipfile.ZipFile(apk) as archive:
            native.write_bytes(archive.read('lib/arm64-v8a/libqwen_asr_jni.so'))
        subprocess.run(['python3', str(ROOT / 'scripts/check-jni-symbols.py'),
                        str(classes), str(native), '--combined'], check=True, pass_fds=(lock_fd,))
    verify_legacy_binding(apk, report, native_build, commands, baseline)
    shutil.copyfile(native_build / 'artifact/verification.json', report / 'native-verification.json')
    for name in ('native-link.rsp', 'native-link.map', 'native-link-driver.txt', 'native-dynamic-exports.map'):
        shutil.copyfile(native_build / 'artifact' / name, report / name)
    fingerprints = collect_build_inputs(ROOT)
    (report / 'build-input-sha256.json').write_text(json.dumps(fingerprints, indent=2) + '\n')
    result = {
        'schema': 1, 'artifact': str(apk.relative_to(ROOT)), 'bytes': apk.stat().st_size,
        'sha256': sha(apk), 'package': 'org.llmasr.minimal', 'version': '0.36-debug', 'version_code': 36,
        'signing_certificate_sha256': baseline['signing_certificate_sha256'],
        'native_sha256': baseline['native']['sha256'], 'product_baseline': baseline['source_commit'],
        'inputs_checked': len(fingerprints), 'device_verified': False,
        'external_inputs': {
            str((native_build / 'artifact/libqwen_asr_jni.so').relative_to(ROOT)): native_result['native_sha256'],
            package_assets.MODEL_PATH: sha(ROOT / package_assets.MODEL_PATH),
            'models/mnn-16/config.json': sha(ROOT / 'models/mnn-16/config.json'),
            'models/mnn-16/llm_config.json': sha(ROOT / 'models/mnn-16/llm_config.json'),
        },
        'toolchain': {'gradle': '8.7', 'agp': '8.6.1', 'kotlin': '2.0.21',
                      'java': subprocess.check_output(['java', '-version'], stderr=subprocess.STDOUT,
                                                      text=True).strip(),
                      'aapt2_sha256': sha(tools / 'aapt2'),
                      'apksigner_jar_sha256': sha(tools / 'lib/apksigner.jar')},
        'limitations': ['Native rebuilt via explicit CMake targets; 4KiB/16KiB runtime not run',
                        'Host/JNI checks are separate verifyDebug prerequisites',
                        'No device/microphone/SAF/IME runtime acceptance'],
    }
    (report / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    print('PASS AGP actual APK signature/identity/assets/DEX/native/report binding')
    print('VERIFIED_REPORT ' + str(report))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk-dir', type=Path, required=True)
    parser.add_argument('--report-dir', type=Path, required=True)
    parser.add_argument('--native-build', type=Path, required=True)
    args = parser.parse_args()
    verify(args.apk_dir, args.report_dir, args.native_build)
