#!/usr/bin/env python3
"""Fail-closed post-signing archive/manifest/ABI evidence check (not device test)."""
import hashlib
import json
import re
from pathlib import Path
import zipfile
import argparse
from app_package_assets import check_silero_archive

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1],
                    help='artifact root (offline fixture support; all security checks remain enabled)')
ROOT=parser.parse_args().root.resolve()
def require_contract(condition, diagnostic):
    if not condition:
        raise AssertionError(diagnostic)

report=ROOT/'reports/apk'
apk=ROOT/'dist/qwen-asr-minimal-debug.apk'
from apk_report_binding import payload
recorded=json.loads((report/'apk-report-binding.json').read_text())
current=payload(apk, report)
# Keep the detached report guard in the standalone checker's explicit
# contract; the legacy verify() assertion helper is elided by python -O.
require_contract(recorded.get('schema')==1, 'Unknown APK report binding schema')
require_contract(recorded.get('apk_sha256')==current['apk_sha256'], 'APK report binding mismatch')
require_contract(recorded.get('reports')==current['reports'], 'APK report hash mismatch')
with zipfile.ZipFile(apk) as z:
    names=z.namelist()
    require_contract(len(names)==len(set(names)), 'Duplicate ZIP entries')
    libs=[n for n in names if n.startswith('lib/') and not n.endswith('/')]
    require_contract(libs==['lib/arm64-v8a/libqwen_asr_jni.so'], libs)
    require_contract('classes.dex' in names and 'AndroidManifest.xml' in names, 'manifest/package contract assertion')
    # Check actual class_def ownership; a dangling string/type reference is insufficient.
    from dex_class_inventory import defined_classes
    dex_names = [name for name in names if re.fullmatch(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex', name)]
    dex = set()
    for name in dex_names:
        definitions = defined_classes(z.read(name))
        require_contract(not dex.intersection(definitions), 'Duplicate class_def across DEX files')
        dex.update(definitions)
    for descriptor in (b'Lkotlin/jvm/internal/Intrinsics;',
                       b'Lorg/llmasr/minimal/audio/AsrText;',
                       b'Lorg/llmasr/minimal/audio/PcmWave;',
                       b'Lorg/llmasr/minimal/audio/RecordingControl;',
                       b'Lorg/llmasr/minimal/asr/NativeResponse;'):
        require_contract(descriptor in dex, 'Kotlin runtime/owner missing from DEX: ' + str(descriptor))
    require_contract(not any(n.endswith('.jar') for n in names), 'Build/runtime jars must not be bundled as raw ZIP entries')
    for asset in ('KOTLIN-LICENSE.txt', 'KOTLIN-NOTICES.txt', 'COMPOSE-NOTICES.txt'):
        require_contract(z.read('assets/' + asset) == (ROOT/'android/app/assets'/asset).read_bytes(), 'manifest/package contract assertion')
    check_silero_archive(z)
    require_contract(not any(n.lower().rstrip('/').endswith(('.weight','.o','.rsp')) for n in names), 'manifest/package contract assertion')
    require_contract(z.read('assets/model-manifest.json')==(ROOT/'reports/p0/mnn-model-manifest.json').read_bytes(), 'manifest/package contract assertion')
    require_contract(hashlib.sha256(z.read(libs[0])).hexdigest()==json.loads((report/'native-link-provenance.json').read_text())['output_sha256'], 'manifest/package contract assertion')
    require_contract(z.testzip() is None, 'manifest/package contract assertion')
    # Phase 13: res/xml/method.xml for the IME subtype must be present.
    require_contract('res/xml/method.xml' in names, 'IME method metadata resource missing')
    require_contract('res/xml/melo_tts_engine.xml' in names, 'Melo TTS engine metadata resource missing')
permissions=(report/'permissions.txt').read_text()
require_contract(re.findall(r"uses-permission[^\n]*name='([^']+)'",permissions)==['android.permission.RECORD_AUDIO'], permissions)
badging=(report/'badging.txt').read_text()
for text in ["package: name='org.llmasr.minimal'", "versionCode='36'", "versionName='0.36-debug'", "minSdkVersion:'29'", "targetSdkVersion:'35'", "native-code: 'arm64-v8a'"]:
    require_contract(text in badging, text)
# IME service must show up as a 'provides-component: ime' entry in badging,
# and the manifest tree must contain the AsrImeService node with the
# BIND_INPUT_METHOD permission and android.view.InputMethod intent filter.
require_contract("provides-component:'ime'" in badging, badging)
require_contract('Verifies' in (report/'signature.txt').read_text(), 'manifest/package contract assertion')
tree = (report/'manifest-tree.txt').read_text()
# AAPT2 indentation reflects tree depth; extract exactly one service subtree.
lines = tree.splitlines()
from importlib.util import spec_from_file_location, module_from_spec
_policy_spec = spec_from_file_location('gradle_apk_policy', Path(__file__).with_name('verify-gradle-apk.py'))
_policy = module_from_spec(_policy_spec)
_policy_spec.loader.exec_module(_policy)
_policy.check_optional_opencl(tree)
_policy.check_tts_queries(tree)
service_nodes = []
for i, line in enumerate(lines):
    if re.match(r'^\s+E: service(?:\s|$)', line):
        depth = len(line) - len(line.lstrip())
        end = i + 1
        while end < len(lines) and (not lines[end].strip() or len(lines[end])-len(lines[end].lstrip()) > depth):
            end += 1
        service_nodes.append('\n'.join(lines[i:end]))
from tts_provider_policy import verify_entry
verify_entry(apk, report)
require_contract(len(service_nodes) == 2, service_nodes)
service, = [node for node in service_nodes if 'AsrImeService' in node]
for text in ['AsrImeService', 'android.permission.BIND_INPUT_METHOD', 'android.view.InputMethod', 'android.view.im']:
    require_contract(text in service, text)
require_contract(re.search(r'android:exported[^\n]*=true(?:\s|$)', service), 'IME must be exported for system binding')
require_contract('android:process' not in tree, 'App and IME must share one process')
# Require exactly one internal model page, no filters or independent process.
activity_nodes = []
for i, line in enumerate(lines):
    if re.match(r'^\s+E: activity(?:\s|$)', line):
        depth = len(line) - len(line.lstrip())
        end = i + 1
        while end < len(lines) and (not lines[end].strip() or len(lines[end])-len(lines[end].lstrip()) > depth):
            end += 1
        activity_nodes.append('\n'.join(lines[i:end]))
require_contract(len(activity_nodes) == 4, activity_nodes)
_policy.check_private_editor(tree)
pages = [node for node in activity_nodes if re.search(r'android:name[^\n]*[".]ModelManagementActivity["\s]', node)]
logs = [node for node in activity_nodes if re.search(r'android:name[^\n]*[".]LogsActivity["\s]', node)]
require_contract(len(pages) == 1, activity_nodes)
require_contract(len(logs) == 1, activity_nodes)
page = pages[0]
log_page = logs[0]
require_contract(re.search(r'android:exported[^\n]*=false(?:\s|$)', page), 'Model page must be nonexported')
require_contract(re.search(r'android:exported[^\n]*=false(?:\s|$)', log_page), 'Logs page must be nonexported')
require_contract('E: intent-filter' not in page and 'android:process' not in page, 'manifest/package contract assertion')
require_contract('E: intent-filter' not in log_page and 'android:process' not in log_page, 'manifest/package contract assertion')
method = (report/'ime-method-tree.txt').read_text()
require_contract('E: input-method' in method and 'E: subtype' in method and 'voice' in method, 'manifest/package contract assertion')
print('PASS signed APK archive, one combined arm64 DSO, exact assets, RECORD_AUDIO-only permission, API29/35, IME and exact Melo TTS services declared (0.36-debug)')
