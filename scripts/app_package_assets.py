"""Exact fixed asset and native NOTICE admission; never selects models or builds."""
import hashlib
import json
import os
import re
import stat
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MODEL = 'silero-vad-v63-direct.mnn'
MODEL_PATH = '.work/app-package-inputs/' + MODEL
MODEL_BYTES = 1255144
MODEL_SHA256 = 'a2bb05b566c4a3e1690d0d629b062a4625a0b02e05ad1838e669ef885454d01f'
MIT = 'SILERO-VAD-MIT.txt'
MIT_SHA256 = '2e63e9a38b6e8fc0c7bc37ce174caca1862870856c6daf5697cfb785e925520b'
NOTICE_INDEX = 'THIRD-PARTY-NOTICES.txt'
NATIVE_NOTICE_NAMES = frozenset({NOTICE_INDEX, 'MNN-LICENSE.txt', 'FLATBUFFERS-LICENSE.txt', 'HALF-LICENSE.txt',
                                'KLEIDIAI-LICENSE.txt', 'MELOTTS-FRONTEND-NOTICES.txt', 'NDK-HEADER-SUPPLEMENT.txt', 'NDK-JNI-HEADER-NOTICE.txt',
                                'NDK-SYSROOT-NOTICE.txt', 'NDK-TOOLCHAIN-NOTICE.txt', 'OPENCL-KHRONOS-NOTICES.txt',
                                'SKIA-ATTRIBUTION.txt', 'SKIA-LICENSE.txt', 'STB-NOTICES.txt', 'TENSORFLOW-LICENSE.txt'})
MODEL_PIN = {'path': MODEL_PATH, 'bytes': MODEL_BYTES, 'sha256': MODEL_SHA256}
# The private-phone review admits only the fresh formal-layout ELF, not an ABI match.
REVIEWED_PHONE_ELF = '1f48874528241ff4e4163a12b318a092e1569135f13778c28946c06f95697458'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def load_baseline(root):
    return json.loads((root / 'gradle/baseline-inputs.json').read_text())


def read_model(root, baseline):
    if baseline.get('silero') != MODEL_PIN:
        raise ValueError('Fixed Silero asset pin mismatch')
    path = root / MODEL_PATH
    if any(part.is_symlink() for part in (path, *path.parents)) or not path.is_file():
        raise ValueError('Missing or unsafe fixed Silero asset: ' + MODEL_PATH)
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_size != MODEL_BYTES:
            raise ValueError('Fixed Silero asset size mismatch')
        data = stream.read(MODEL_BYTES + 1)
    if len(data) != MODEL_BYTES or sha(data) != MODEL_SHA256:
        raise ValueError('Fixed Silero asset SHA-256 mismatch')
    return data


def validate_notice_pins(root, baseline):
    assets = root / 'android/app/assets'
    mit = assets / MIT
    prefix = 'android/app/assets/'
    if (baseline['files'].get(prefix + MIT) != MIT_SHA256 or mit.is_symlink() or not mit.is_file()
            or sha(mit.read_bytes()) != MIT_SHA256):
        raise ValueError('Fixed Silero MIT notice missing or changed')
    if 'sample' in baseline or (assets / 'sample.wav').exists() or (assets / 'sample.wav').is_symlink():
        raise ValueError('Bundled sample.wav is forbidden for the private v27 phone trial')
    record = baseline.get('native_notices')
    if not isinstance(record, dict) or set(record) != {'elf_sha256', 'assets'}:
        raise ValueError('App native NOTICE attribution not adopted')
    elf = record['elf_sha256']
    if elf != REVIEWED_PHONE_ELF or elf != baseline['native']['sha256']:
        raise ValueError('App native NOTICE ELF identity mismatch')
    pins = record['assets']
    if (not isinstance(pins, dict) or set(pins) != NATIVE_NOTICE_NAMES or
            any(not isinstance(pin, str) or not re.fullmatch(r'[0-9a-f]{64}', pin) for pin in pins.values())):
        raise ValueError('App native NOTICE asset pins malformed')
    for name, pin in pins.items():
        path = assets / name
        if baseline['files'].get(prefix + name) != pin or path.is_symlink() or not path.is_file() or sha(path.read_bytes()) != pin:
            raise ValueError('App native NOTICE bytes mismatch: ' + name)


def check_silero_archive(archive):
    """Admit exactly the fixed .mnn entry; all other raw weight/build bans remain."""
    infos = archive.infolist()
    if any(i.filename.replace('\\', '/').lower().rstrip('/').rsplit('/', 1)[-1] == 'sample.wav' for i in infos):
        raise ValueError('APK bundled sample.wav is forbidden')
    models = [i for i in infos if i.filename.lower().rstrip('/').endswith('.mnn')]
    if [i.filename for i in models] != ['assets/' + MODEL]:
        raise ValueError('APK Silero model inventory mismatch')
    model = models[0]
    if model.file_size != MODEL_BYTES or sha(archive.read(model)) != MODEL_SHA256:
        raise ValueError('APK Silero model size/SHA-256 mismatch')
    notices = [i for i in infos if i.filename == 'assets/' + MIT]
    if len(notices) != 1 or notices[0].file_size != 1075 or sha(archive.read(notices[0])) != MIT_SHA256:
        raise ValueError('APK Silero MIT notice mismatch')


if __name__ == '__main__':
    import sys
    if len(sys.argv) != 1:
        raise SystemExit('usage: app_package_assets.py (no overrides)')
    try:
        baseline = load_baseline(ROOT)
        validate_notice_pins(ROOT, baseline)
        read_model(ROOT, baseline)
    except (OSError, ValueError, KeyError) as error:
        raise SystemExit('BLOCKED package inputs: ' + str(error)) from error
    print('PASS exact model and ELF-bound App native NOTICE inputs')
