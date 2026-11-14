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


def suite(evidence):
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
        # Reconstruct only the exact patched production runtime file from bounded
        # original source and its reviewed hunk. Never configure/build vendor tree.
        original_root = ROOT / '.work/native-session-reuse/sources/mnn'
        relative = Path('source/backend/opencl/core/runtime/OpenCLRuntime.cpp')
        require((original_root / relative).is_file(), 'original pinned runtime source missing')
        runtime = tree / 'runtime' / relative
        runtime.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(original_root / relative, runtime)
        patch_text = (ROOT / 'patches/mnn-asr-opencl-isolation.patch').read_text()
        marker = 'diff --git a/' + str(relative) + ' b/' + str(relative) + '\n'
        require(patch_text.count(marker) == 1, 'exact runtime patch member')
        member = marker + patch_text.split(marker, 1)[1].split('diff --git ', 1)[0]
        patch_file = tree / 'runtime.patch'
        patch_file.write_text(member)
        cache_relative = Path('express/Executor.cpp')
        cache_source = tree / 'runtime' / cache_relative
        cache_source.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(original_root / cache_relative, cache_source)
        cache_marker = 'diff --git a/' + str(cache_relative) + ' b/' + str(cache_relative) + '\n'
        require(patch_text.count(cache_marker) == 1, 'exact cache policy patch member')
        cache_patch = tree / 'cache.patch'
        cache_patch.write_text(cache_marker + patch_text.split(cache_marker, 1)[1].split('diff --git ', 1)[0])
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
        result = run(['patch', '--batch', '--fuzz=0', '-p1', '-d', str(tree / 'runtime'), '-i', str(patch_file)], 'bounded-runtime-hunk', 15)
        require(result.returncode == 0, 'runtime hunk reconstruction failed: ' + result.stderr.decode())
        result = run(['patch', '--batch', '--fuzz=0', '-p1', '-d', str(tree / 'runtime'), '-i', str(cache_patch)], 'bounded-cache-hunk', 15)
        require(result.returncode == 0, 'cache hunk reconstruction failed')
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
        (evidence / 'inputs.json').write_text(json.dumps({str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in [ROOT / 'native/apk/asr_jni.cpp', ROOT / 'tests/native_backend_isolation_probe.cpp', ROOT / 'patches/mnn-asr-opencl-isolation.patch', original_root / relative, Path(__file__)]}, indent=2) + '\n')
    print('PASS actual terminal/drain routines compile0/green0/three exact mutant red1/restored0; no OpenCL driver evidence')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', required=True, type=Path)
    suite(parser.parse_args().evidence_dir.resolve())
