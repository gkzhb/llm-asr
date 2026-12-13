"""Exact new TTS exported surface. Existing IME/permission/private-page gates remain separate."""
import hashlib
import json
import re
import xml.etree.ElementTree as ET
import zipfile

ANDROID = '{http://schemas.android.com/apk/res/android}'
SERVICE = 'org.llmasr.minimal.tts.MeloTextToSpeechService'
ACTION = 'android.intent.action.TTS_SERVICE'
CATEGORY = 'android.intent.category.DEFAULT'
LABEL = 'MeloTTS · 离线朗读'


def require(ok):
    if not ok:
        raise ValueError('Melo TTS provider metadata/surface mismatch')


def check_xml(root, source=True):
    services = list(root.iter('service'))
    names = [n.get(ANDROID + 'name') for n in services]
    expected = '.tts.MeloTextToSpeechService' if source else SERVICE
    ime = '.AsrImeService' if source else 'org.llmasr.minimal.AsrImeService'
    require(len(services) == 2 and set(names) == {expected, ime})
    service = services[names.index(expected)]
    require(service in list(root.find('application')) and not (service.text or '').strip())
    require(service.attrib == {ANDROID+'name': expected, ANDROID+'label': LABEL, ANDROID+'exported': 'true'})
    require([n.tag for n in service] == ['intent-filter', 'meta-data'])
    intent, meta = service
    require(not intent.attrib and not (intent.text or '').strip() and [n.tag for n in intent] == ['action', 'category'])
    require(intent[0].attrib == {ANDROID+'name': ACTION} and intent[1].attrib == {ANDROID+'name': CATEGORY})
    require(all(not len(n) and not (n.text or '').strip() for n in intent))
    require(meta.attrib == {ANDROID+'name': 'android.speech.tts', ANDROID+'resource': '@xml/melo_tts_engine'} and not len(meta) and not (meta.text or '').strip())


def check_engine_xml(data):
    root = ET.fromstring(data)
    require(root.tag == 'tts-engine' and not root.attrib and not len(root) and not (root.text or '').strip())


def nodes(tree):
    stack, result = [], []
    for line in tree.splitlines():
        match = re.fullmatch(r'(\s*)E: ([\w-]+)(?:\s.*)?', line)
        if match:
            depth, tag = len(match[1]), match[2]
            while stack and stack[-1][0] >= depth:
                stack.pop()
            node = (depth, tag, {}, stack[-1] if stack else None)
            stack.append(node); result.append(node)
        elif line.lstrip().startswith('A:') and stack:
            match = re.fullmatch(r'\s*A: ([\w:/.-]+)(?:\(0x[0-9a-fA-F]+\))?=(.*)', line)
            require(match is not None)
            name = match[1]
            if name.startswith('android:'): name = name.removeprefix('android:')
            elif name.startswith('http://schemas.android.com/apk/res/android:'): name = name.removeprefix('http://schemas.android.com/apk/res/android:')
            else: name = 'unqualified-or-foreign:' + name
            require(name not in stack[-1][2])
            value = match[2]
            quoted = re.fullmatch(r'"([^"]*)"(?: \(Raw: "\1"\))?', value)
            stack[-1][2][name] = quoted[1] if quoted else value
    return result


def check_tree(tree, resource_id=None):
    all_nodes = nodes(tree)
    services = [n for n in all_nodes if n[1] == 'service']
    require(len(services) == 2 and {n[2].get('name') for n in services} == {SERVICE, 'org.llmasr.minimal.AsrImeService'})
    service = next(n for n in services if n[2].get('name') == SERVICE)
    attrs = service[2]
    require(service[3] is not None and service[3][1] == 'application')
    require(set(attrs) == {'name', 'label', 'exported'} and attrs['label'] == LABEL and attrs['exported'] in {'true', '1', '0xffffffff'})
    children = [n for n in all_nodes if n[3] is service]
    require([n[1] for n in children] == ['intent-filter', 'meta-data'])
    intent, meta = children
    require(not intent[2])
    filters = [n for n in all_nodes if n[3] is intent]
    require([n[1] for n in filters] == ['action', 'category'] and filters[0][2] == {'name': ACTION} and filters[1][2] == {'name': CATEGORY})
    require(not any(n[3] is meta or any(n[3] is f for f in filters) for n in all_nodes))
    require(set(meta[2]) == {'name', 'resource'} and meta[2]['name'] == 'android.speech.tts')
    reference = meta[2]['resource']
    require(reference == '@xml/melo_tts_engine' or re.fullmatch(r'@0x[0-9a-fA-F]{8}', reference) is not None)
    if resource_id is not None:
        require(reference.lower() == '@' + resource_id.lower())


def compiled_resource_id(resources):
    # aapt2 emits local names under exactly one owning package header; reject a
    # foreign package, wrong package-ID byte or headerless old report shape.
    packages = re.findall(r'^Package name=([^\s]+) id=((?:0x)?[0-9a-fA-F]+)\s*$', resources, re.M)
    require(len(packages) == 1 and packages[0][0] == 'org.llmasr.minimal')
    ids = re.findall(r'^\s*resource (0x[0-9a-fA-F]{8}) (?:org\.llmasr\.minimal:)?xml/melo_tts_engine(?:\s|$)', resources, re.M)
    # aapt2 emits unqualified resource names beneath the one package header.
    require(len(ids) == 1 and int(ids[0][2:4], 16) == int(packages[0][1], 16))
    require(all(package == 'org.llmasr.minimal' for package in re.findall(r'([\w.]+):xml/melo_tts_engine\b', resources)))
    # Consume the complete target block, not just the first default line. Its
    # boundary is a shallower peer resource/type/package (or EOF). A qualified,
    # duplicate, misplaced or unknown continuation cannot hide behind default.
    lines = resources.splitlines()
    headers = [(i, re.fullmatch(r'( *)resource (0x[0-9a-fA-F]{8}) ([\w.:/]+)', line))
               for i, line in enumerate(lines)]
    targets = [(i, match) for i, match in headers if match and match[2].lower() == ids[0].lower()]
    require(len(targets) == 1)
    start, header = targets[0]
    require(header[3] in {'xml/melo_tts_engine', 'org.llmasr.minimal:xml/melo_tts_engine'})
    depth = len(header[1])
    body = []
    for line in lines[start + 1:]:
        if not line.strip(): continue
        indent = len(line) - len(line.lstrip(' '))
        if indent <= depth:
            require(re.fullmatch(r' *(?:resource |type |Package name=).*', line) is not None)
            break
        body.append(line)
    require(len(body) == 1 and re.fullmatch(r' +\(\) \(file\) res/xml/melo_tts_engine\.xml type=XML', body[0]) is not None)
    # Qualifier/default records at peer indentation are malformed, not a new
    # block. Require all target entry mentions to belong to this exact default.
    mentions = [line for line in lines if 'melo_tts_engine' in line]
    require(mentions == [lines[start], body[0]])
    return ids[0]


def entry_payload(apk, report):
    resources = (report / 'resources.txt').read_bytes()
    engine = (report / 'melo-engine-tree.txt').read_bytes()
    resource_id = compiled_resource_id(resources.decode('utf-8'))
    manifest = (report / 'manifest-tree.txt').read_text()
    roots = [n for n in nodes(manifest) if n[3] is None]
    require(len(roots) == 1 and roots[0][1] == 'manifest' and roots[0][2].get('unqualified-or-foreign:package') == 'org.llmasr.minimal')
    check_tree(manifest, resource_id)
    check_compiled_engine(engine.decode('utf-8'))
    with zipfile.ZipFile(apk) as archive:
        matches = [i for i in archive.infolist() if i.filename == 'res/xml/melo_tts_engine.xml']
        require(len(matches) == 1 and 0 < matches[0].file_size <= 65536)
        data = archive.read(matches[0])
    sha = lambda b: hashlib.sha256(b).hexdigest()
    from apk_report_binding import sha as sha_file
    return {'schema': 1, 'apk_sha256': sha_file(apk), 'entry': 'res/xml/melo_tts_engine.xml',
            'entry_bytes': len(data), 'entry_sha256': sha(data), 'resource_id': resource_id,
            'resources_sha256': sha(resources), 'engine_tree_sha256': sha(engine),
            'manifest_tree_sha256': sha((report / 'manifest-tree.txt').read_bytes())}


def bind_entry(apk, report):
    payload = entry_payload(apk, report)
    (report / 'melo-entry-binding.json').write_text(json.dumps(payload, indent=2) + '\n')
    return payload


def verify_entry(apk, report):
    require(json.loads((report / 'melo-entry-binding.json').read_text()) == entry_payload(apk, report))


def check_compiled_engine(tree):
    parsed = nodes(tree)
    require(len(parsed) == 1 and parsed[0][1] == 'tts-engine' and not parsed[0][2])
