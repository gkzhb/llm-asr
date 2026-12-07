"""Bind the explicitly configured MeloTTS objects separately from MNN's adopted closure."""
import importlib.util
import json
from native_build_lease import lease
from pathlib import Path
import re
import shlex
import subprocess

ROOT = Path(__file__).resolve().parents[1]
SOURCE_NAMES = (
    'melo_synthesis.cpp', 'melo_jni.cpp',
    'melo-tts-lexicon.cc', 'file-utils.cc', 'lexicon.cc', 'symbol-table.cc', 'text-utils.cc',
    'text-normalizer.cc', 'compat.cc', 'flags.cc', 'fst.cc', 'properties.cc',
    'symbol-table.cc', 'util.cc', 'symbol-table-ops.cc', 'mapped-file.cc', 'weight.cc',
)
spec = importlib.util.spec_from_file_location('melo_sources', ROOT / 'scripts/prepare-melo-sources.py')
sources = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sources)
s = sources.source_gate


def expected_sources(vendor):
    fst = vendor / sources.FST / 'src/lib'
    sherpa = vendor / 'sherpa-mnn/csrc'
    kaldi = vendor / sources.KALDI / 'kaldifst/csrc'
    owners = [ROOT / 'native/tts'] * 2 + [sherpa] * 5 + [kaldi] + [fst] * 9
    return [directory / name for directory, name in zip(owners, SOURCE_NAMES, strict=True)]


EXACT_FLAGS = ('-g -DANDROID -fdata-sections -ffunction-sections -funwind-tables -fstack-protector-strong '
               '-no-canonical-prefixes -D_FORTIFY_SOURCE=2 -Wformat -Werror=format-security -O3 -DNDEBUG '
               '-std=c++17 -fPIC -ffunction-sections -fdata-sections -fexceptions -fvisibility=hidden '
               '-fvisibility-inlines-hidden').split()


def compile_arguments(compiler, mnn, vendor, src, header, output):
    j = vendor / sources.JIEBA
    includes = (mnn / 'include', vendor, vendor / sources.FST / 'src/include', vendor / sources.KALDI,
                j / 'include', j / 'deps/limonp/include')
    forced_header = ['-include', str(header)] if src.name == 'melo_jni.cpp' else []
    return [str(compiler.with_name('clang++')), '--target=aarch64-none-linux-android29',
            '--sysroot=' + str(compiler.parent.parent / 'sysroot'), *('-I' + str(p) for p in includes),
            *EXACT_FLAGS, *forced_header, '-o', output, '-c', str(src)]


def bind(build, compiler, mnn, lock_fd=None):
    with lease(build, lock_fd) as fd:
        return _bind_locked(build, compiler, mnn, fd)


def _bind_locked(build, compiler, mnn, lock_fd):
    """Only accept this module's exact sources and outputs in its own build tree."""
    build = build.resolve()
    vendor = ROOT / '.work/melo-sources-v2'
    header = build / 'jni-check/headers/org_llmasr_minimal_tts_JniMeloSynthesis.h'
    artifact_dir = build / 'melo-native'
    commands_path = artifact_dir / 'compile_commands.json'
    ledger = artifact_dir / 'melo-objects.txt'
    cache_path = artifact_dir / 'CMakeCache.txt'
    nm = compiler.with_name('llvm-nm')
    for p in (vendor, mnn, header, commands_path, ledger, cache_path, nm):
        s.safe_path(p)
    tree = sources.validate(vendor)
    config = dict(re.findall(r'^([^#/\n:]+):[^=\n]+=(.*)$', cache_path.read_text(), re.M))
    expected_config = {'ANDROID_ABI': 'arm64-v8a', 'ANDROID_PLATFORM': 'android-29', 'ANDROID_STL': 'c++_static',
                       'CMAKE_BUILD_TYPE': 'Release', 'QWEN_MELO_SOURCES': str(vendor),
                       'QWEN_MELO_MNN': str(mnn), 'QWEN_MELO_JNI_HEADER': str(header)}
    if any(config.get(k) != v for k, v in expected_config.items()):
        raise ValueError('MeloTTS build configuration mismatch')
    commands = json.loads(commands_path.read_text())
    compiled = {}
    expected = expected_sources(vendor)
    for entry in commands:
        src = Path(entry['file'])
        argv = shlex.split(entry['command'])
        if (src in compiled or src not in expected or Path(entry['directory']) != artifact_dir or
                argv.count('-o') != 1):
            raise ValueError('Unexpected MeloTTS compile source/output')
        output = argv[argv.index('-o') + 1]
        if argv != compile_arguments(compiler, mnn, vendor, src, header, output):
            raise ValueError('MeloTTS compile target/sysroot/include/option mismatch')
        obj = artifact_dir / argv[argv.index('-o') + 1]
        s.safe_path(obj)
        if not obj.is_file() or not obj.is_relative_to(artifact_dir / 'CMakeFiles/qwen_melo_tts.dir'):
            raise ValueError('MeloTTS object is outside the expected target')
        compiled[src] = obj
    if compiled.keys() != set(expected):
        raise ValueError('MeloTTS compile source inventory mismatch')
    actual = [compiled[src] for src in expected]
    if len(set(actual)) != len(actual) or actual != [Path(line) for line in ledger.read_text().splitlines()]:
        raise ValueError('MeloTTS ordered object inventory mismatch')
    undefined = subprocess.check_output([str(nm), '--undefined-only', *map(str, actual)], text=True, timeout=30, pass_fds=(lock_fd,))
    if set(re.findall(r'\bU\s+(\w+)\s*$', undefined, re.M)) & {
        'exit', '_exit', '_Exit', 'abort', '__assert_fail', '__assert2', 'popen', 'system', 'execve',
        'fork', 'vfork', 'socket', 'connect', 'dlopen', '__android_log_print', '__android_log_write',
    }:
        raise ValueError('MeloTTS unexpected native dependency')
    compile_spec = importlib.util.spec_from_file_location('melo_current_compiler', ROOT / 'scripts/melo_kotlin_compilation.py')
    compile_module = importlib.util.module_from_spec(compile_spec)
    compile_spec.loader.exec_module(compile_module)
    import tempfile
    compilation = build / 'melo-kotlin-compilation/compilation.json'
    with tempfile.TemporaryDirectory(prefix='melo-link-current-replay-', dir=build) as replay:
        compile_module.verify_current(build / 'jni-check/classes', compilation, Path(replay) / 'fresh', lock_fd)
    header_receipt = header.with_suffix('.json')
    receipt = json.loads(header_receipt.read_text())
    if (receipt['source_sha256'] != s.sha(compile_module.SOURCE) or
            receipt['header_sha256'] != s.sha(header) or
            receipt['generator_sha256'] != s.sha(ROOT / 'scripts/generate-melo-jni-header.py') or
            receipt['descriptor_policy_sha256'] != s.sha(ROOT / 'scripts/check-jni-symbols.py') or
            receipt['classes'] != json.loads(compilation.read_text())['classes']):
        raise ValueError('MeloTTS current Kotlin header/compiler binding differs')
    provenance = {'schema': 1,
                  'kotlin_compilation_sha256': s.sha(compilation),
                  'kotlin_header_receipt_sha256': s.sha(header_receipt), 'source_tree_sha256': tree['tree_sha256'], 'source_lock_sha256': s.sha(sources.LOCK),
                  'generated_header_sha256': s.sha(header), 'compiler_sha256': s.sha(compiler),
                  'compile_commands_sha256': s.sha(commands_path), 'ordered_ledger_sha256': s.sha(ledger),
                  'objects': {str(obj.relative_to(build)): s.sha(obj) for obj in actual},
                  'sources': {str(src.relative_to(ROOT)): s.sha(src) for src in expected}}
    return actual, provenance
