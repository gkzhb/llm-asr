#!/usr/bin/env python3
"""Bounded actual terminal-policy host probe, not MNN/driver or full JNI evidence."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('_backend_lifecycle', ROOT / 'tests/mixed_compiler_lifecycle.py')
life = importlib.util.module_from_spec(spec)
spec.loader.exec_module(life)


def require(value, message):
    if not value:
        raise AssertionError(message)


def approved_members(bounded_source=None):
    if bounded_source is not None:
        source = Path(bounded_source).absolute()
        members = {}
        for relative in ('source/backend/opencl/core/runtime/OpenCLRuntime.cpp', 'express/Executor.cpp'):
            path = source / relative
            require(path.is_file() and not path.is_symlink(), 'bounded inspected source required')
            members[relative] = path.read_bytes()
        return source, members, {'source_mode': 'explicit bounded implementation source, NOT approved tree/ABI',
            'members': {name: hashlib.sha256(data).hexdigest() for name, data in members.items()}}

    spec = importlib.util.spec_from_file_location('backend_approved_sources', ROOT / 'scripts/prepare-native-sources.py')
    preparer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(preparer)
    prepared = preparer.approved_source_root()
    source = prepared / 'mnn'
    report = preparer.strict_json(prepared / 'sources.json')
    members = {}
    external = {}
    for relative in ('source/backend/opencl/core/runtime/OpenCLRuntime.cpp', 'express/Executor.cpp'):
        path = source / relative
        preparer.safe_path(path)
        if not path.is_file():
            raise ValueError('Required backend source missing or non-regular: ' + relative)
        data = path.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        if report['trees']['mnn'].get(relative) != digest:
            raise ValueError('Approved backend source identity mismatch: ' + relative)
        members[relative] = data
        external[str(path)] = digest
    paths = [ROOT / 'native/apk/asr_jni.cpp', ROOT / 'tests/native_backend_isolation_probe.cpp',
             Path(__file__), ROOT / 'scripts/prepare-native-sources.py', ROOT / 'gradle/baseline-inputs.json',
             ROOT / 'native/object-inventory.json', ROOT / 'native/source-lock.json',
             ROOT / 'tests/mixed_compiler_lifecycle.py', ROOT / 'tests/logs_activity_picker_test.py']
    paths += [ROOT / 'patches' / name for name in preparer.PATCHES]
    require(b'bool OpenCLRuntime::asrRequestComplete()' in members['source/backend/opencl/core/runtime/OpenCLRuntime.cpp'],
            'resident probe needs freshly adopted request-completion source; old14 native root is not this ABI')
    return source, members, {'schema': 1, 'maintained': {str(p.relative_to(ROOT)): preparer.sha(p) for p in paths},
                             'external': {'prepared_root': str(prepared), 'mnn_root': str(source),
                                          'source_report_sha256': preparer.sha(prepared / 'sources.json'),
                                          'final_patched_members': external},
                             'source_mode': 'approved final patched bytes; no hunk reapplication'}


def suite(evidence, bounded_source=None):
    evidence.mkdir(parents=True, exist_ok=False)
    compiler = shutil.which('c++')
    require(compiler, 'fixed cached compiler required')
    compiler = str(Path(compiler).resolve())
    with life.owned.Workspace(parent=evidence) as tree:
        bridge = tree / 'native/apk/asr_jni.cpp'
        probe = tree / 'tests/native_backend_isolation_probe.cpp'
        for source, target in [(ROOT / 'native/apk/asr_jni.cpp', bridge), (ROOT / 'tests/native_backend_isolation_probe.cpp', probe)]:
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
        original = bridge.read_bytes()
        tool = life.run([compiler, '--version'], evidence, 'compiler-identity', 15)
        require(tool.returncode == 0, 'compiler identity failure')
        (evidence / 'compiler.json').write_text(json.dumps({'path': compiler, 'sha256': hashlib.sha256(Path(compiler).read_bytes()).hexdigest(), 'version': (tool.stdout + tool.stderr).decode()}, indent=2) + '\n')
        # The approved SOURCE already contains the reviewed patches. Admit BOTH
        # final members before copying; native preparation retains its patch gates.
        source_root, members, inputs = approved_members(bounded_source)
        relative = Path('source/backend/opencl/core/runtime/OpenCLRuntime.cpp')
        cache_relative = Path('express/Executor.cpp')
        runtime = tree / 'runtime' / relative
        cache_source = tree / 'runtime' / cache_relative
        for name, data in members.items():
            target = tree / 'runtime' / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        inputs['compiler'] = json.loads((evidence / 'compiler.json').read_text())
        (evidence / 'inputs.json').write_text(json.dumps(inputs, indent=2) + '\n')
        attempts = []

        def run(argv, label, budget):
            record = tree / (label + '.json')
            attempts.append(record)
            result = life.run(argv, tree, label, budget)
            state = json.loads(record.read_text())
            require(state['owned_exited'] and state['root_reaped'], 'owned exit unconfirmed')
            return result

        def route(name, red=False):
            binary = tree / name
            result = run([compiler, '-std=c++17', '-O1', '-pthread', '-fno-exceptions', '-fexceptions', '-Wall', '-Wextra',
                          '-DLLM_ASR_OPENCL_DRAIN_SOURCE="' + str(runtime) + '"', '-DLLM_ASR_CACHE_SOURCE="' + str(cache_source) + '"', str(probe), '-o', str(binary)], name + '-compile', 180)
            require(result.returncode == 0, 'compile failure NOT target red: ' + result.stderr.decode())
            result = run([str(binary)], name + '-run', 30)
            if red:
                require(result.returncode == 1 and result.stderr == b'ASSERTION: unconfirmed completion must retain complete graph without disposal\n', 'not exact runtime mutant red')
            else:
                require(result.returncode == 0 and b'PASS production terminal policy' in result.stdout, 'production terminal green failed')
        # Explicit contrast to pinned -fno-exceptions policy: compile failure is
        # policy-necessity evidence only, NEVER a behavioral mutant red.
        result = run([compiler, '-std=c++17', '-O1', '-pthread', '-fno-exceptions',
                      '-DLLM_ASR_CACHE_SOURCE="' + str(cache_source) + '"', str(probe), '-o', str(tree / 'exceptions-disabled')], 'exceptions-disabled-compile', 180)
        require(result.returncode != 0 and (b'exception' in result.stderr or b'Exception' in result.stderr),
                'expected disabled-exceptions policy compile diagnostic missing')
        try:
            route('green')
            anchor = b'if (!graph.drain()) { graph.quarantine(); return false; }'
            require(original.count(anchor) == 1, 'unique production mutant anchor')
            bridge.write_bytes(original.replace(anchor, b'if (!graph.drain()) { graph.dispose(); graph.quarantine(); return false; }'))
            route('mutant', True)
        finally:
            life.guard(tree)
            for path in attempts:
                state = json.loads(path.read_text())
                require(state.get('owned_exited') is True and state.get('root_reaped') is True, 'refuse restoration without terminal')
            bridge.write_bytes(original)
        route('restored')
        runtime_original = runtime.read_bytes()
        queue_anchor = b'        if (duplicate) continue;'
        require(runtime_original.count(queue_anchor) == 1, 'exact production queue mutant anchor')
        runtime.write_bytes(runtime_original.replace(queue_anchor, b'        if (duplicate || i == 3) continue;'))
        try:
            # Runtime mutant leaves terminal decision intact, but omits private queue.
            binary = tree / 'queue-mutant'
            result = run([compiler, '-std=c++17', '-O1', '-pthread', '-fno-exceptions', '-fexceptions', '-DLLM_ASR_OPENCL_DRAIN_SOURCE="' + str(runtime) + '"', '-DLLM_ASR_CACHE_SOURCE="' + str(cache_source) + '"', str(probe), '-o', str(binary)], 'queue-mutant-compile', 180)
            require(result.returncode == 0, 'queue mutant compile failure NOT target red')
            result = run([str(binary)], 'queue-mutant-run', 30)
            require(result.returncode == 1 and result.stderr == b'ASSERTION: all distinct queue handles must be finished\n', 'not exact private queue runtime red')
        finally:
            life.guard(tree)
            for path in attempts:
                state = json.loads(path.read_text())
                require(state.get('owned_exited') is True and state.get('root_reaped') is True, 'refuse queue mutant restoration')
            runtime.write_bytes(runtime_original)
        route('queue-restored')
        cache_original = cache_source.read_bytes()
        cache_anchor = b'    if (!handled) exportCache();'
        require(cache_original.count(cache_anchor) == 1, 'exact terminal cache suppression mutant')
        cache_source.write_bytes(cache_original.replace(cache_anchor, b'    if (true) exportCache();'))
        try:
            binary = tree / 'cache-mutant'
            result = run([compiler, '-std=c++17', '-O1', '-pthread', '-fno-exceptions', '-fexceptions',
                          '-DLLM_ASR_OPENCL_DRAIN_SOURCE="' + str(runtime) + '"', '-DLLM_ASR_CACHE_SOURCE="' + str(cache_source) + '"', str(probe), '-o', str(binary)], 'cache-mutant-compile', 180)
            require(result.returncode == 0, 'cache mutant compile error not behavioral red')
            result = run([str(binary)], 'cache-mutant-run', 30)
            require(result.returncode == 1 and result.stderr == b'ASSERTION: terminal destructor must not repeat fallible cache export\n', 'not exact fallible-destructor cache runtime red')
        finally:
            life.guard(tree)
            for path in attempts:
                state = json.loads(path.read_text())
                require(state.get('owned_exited') is True and state.get('root_reaped') is True, 'refuse cache mutant restoration')
            cache_source.write_bytes(cache_original)
        route('cache-restored')
        closed = evidence / 'closed'
        closed.mkdir()
        for p in tree.glob('*'):
            if p.is_file():
                shutil.copyfile(p, closed / p.name)
        require(bridge.read_bytes() == original and original == (ROOT / 'native/apk/asr_jni.cpp').read_bytes(),
                'restored bridge bytes mismatch')
        for name, data in members.items():
            require((tree / 'runtime' / name).read_bytes() == data and (source_root / name).read_bytes() == data,
                    'restored/current approved backend source mismatch: ' + name)
        (evidence / 'restored-sources.json').write_text(json.dumps({
            'bridge_sha256': hashlib.sha256(original).hexdigest(),
            'final_patched_members': {name: hashlib.sha256(data).hexdigest() for name, data in members.items()},
            'owned_copies_restored': True, 'canonical_sources_unchanged': True}, indent=2) + '\n')
    print('PASS actual terminal/drain routines compile0/green0/three exact mutant red1/restored0; no OpenCL driver evidence')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', required=True, type=Path)
    parser.add_argument('--bounded-source', type=Path)
    args = parser.parse_args()
    suite(args.evidence_dir.resolve(), args.bounded_source)
