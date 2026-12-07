"""Record/check the complete dynamic ABI: existing v32 plus one exact JNI symbol."""
from pathlib import Path
import hashlib
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
LIST = ROOT / 'native/tts/dynamic-exports.txt'
EXPECTED_DIGEST = 'c457e4da5ed9d774b0639cfd9ff3fb65160230ec396771e647ba382fd2c9824d'
MELO = 'Java_org_llmasr_minimal_tts_JniMeloSynthesis_generateNative'
ENTRY = re.compile(r'[A-Za-z0-9_.$]+ [BDRTVW]')


def canonical(rows):
    if any(not ENTRY.fullmatch(row) for row in rows):
        raise ValueError('Unexpected dynamic ABI symbol format')
    if len(rows) != len({row.split(' ', 1)[0] for row in rows}):
        raise ValueError('Duplicate dynamic ABI symbol')
    return ''.join(row + '\n' for row in sorted(rows)).encode('ascii')


def expected():
    if LIST.is_symlink() or not LIST.is_file():
        raise ValueError('Missing reviewed dynamic ABI list')
    rows = [line for line in LIST.read_text(encoding='ascii').splitlines() if not line.startswith('#')]
    if MELO + ' T' not in rows or hashlib.sha256(canonical(rows)).hexdigest() != EXPECTED_DIGEST:
        raise ValueError('Reviewed dynamic ABI list drift')
    return rows


def version_script():
    # CMake's compiler visibility only hides unannotated symbols. Localize the
    # rest at final link, including OpenFST FLAGS_* declared as default-visible.
    return '{\n  global:\n' + ''.join('    ' + row.split()[0] + ';\n' for row in expected()) + '  local: *;\n};\n'


def check(path, nm):
    rows = set()
    raw = subprocess.check_output([str(nm), '--dynamic', '--extern-only', '--defined-only', '--format=posix', str(path)],
                                  text=True, timeout=30)
    records = [' '.join(line.split()[:2]) for line in raw.splitlines()]
    content = canonical(records)
    rows.update(records)
    permitted = set(expected())
    if rows != permitted:
        raise ValueError(f'MeloTTS dynamic ABI delta: missing={sorted(permitted - rows)[:12]}, unexpected={sorted(rows - permitted)[:12]}')
    return {'count': len(rows), 'sha256': hashlib.sha256(content).hexdigest()}
