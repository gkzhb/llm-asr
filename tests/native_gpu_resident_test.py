#!/usr/bin/env python3
"""Bounded control-port production-routine probe; never links stale MNN libraries."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tests'))
from mixed_compiler_lifecycle import run, guard


def require(value, message):
    if not value:
        raise AssertionError(message)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--evidence-dir', required=True, type=Path)
    p.add_argument('--expect-old-worker-red', action='store_true')
    p.add_argument('--bounded-source', required=True, type=Path,
                   help='explicit reviewed scratch member root, not full source preparation')
    args = p.parse_args()
    out = args.evidence_dir.absolute()
    require(not out.exists(), 'fresh evidence directory required')
    out.mkdir(parents=True)
    root = args.bounded_source.absolute()
    names = ['source/backend/opencl/core/runtime/OpenCLRuntime.cpp',
             'source/backend/opencl/execution/buffer/AttentionBufExecution.hpp']
    copies = []
    inputs = {}
    for name in names:
        source = root / name
        require(source.is_file() and not source.is_symlink(), 'bounded source missing/linked')
        data = source.read_bytes()
        target = out / Path(name).name
        target.write_bytes(data)
        copies.append(target)
        inputs[str(source)] = hashlib.sha256(data).hexdigest()
    probe = ROOT / 'tests/native_gpu_resident_probe.cpp'
    compiler = shutil.which('c++')
    require(compiler, 'cached host compiler required')
    compiler = str(Path(compiler).resolve())
    inputs[str(probe)] = hashlib.sha256(probe.read_bytes()).hexdigest()
    inputs[compiler] = hashlib.sha256(Path(compiler).read_bytes()).hexdigest()
    (out / 'inputs.json').write_text(json.dumps(inputs, indent=2) + '\n')
    runtime, kv = copies

    def route(label, diagnostic=None, worker=False):
        # Compile the exact production definition, not a rewritten port algorithm.
        text = runtime.read_text()
        start = text.index('void OpenCLRuntime::prebuildWorker() {')
        end = text.index('\n#endif // LLM_ASR_TERMINAL_DRAIN_PROBE', start)
        body = out / 'prebuild-body.inc'
        body.write_text(text[start:end])
        binary = out / label
        r = run([compiler, '-std=c++17', '-O1', '-pthread',
                 '-DLLM_ASR_OPENCL_DRAIN_SOURCE="' + str(runtime) + '"',
                 '-DLLM_ASR_KV_SOURCE="' + str(kv) + '"', '-DLLM_ASR_PREBUILD_BODY="' + str(body) + '"', str(probe), '-o', str(binary)], out, label + '-compile', 180)
        require(r.returncode == 0, 'compile failure NOT behavior red: ' + r.stderr.decode())
        r = run([str(binary)] + (['worker'] if worker else []), out, label + '-run', 30)
        if diagnostic:
            require(r.returncode == 1 and r.stderr == ('ASSERTION: ' + diagnostic + '\n').encode(), 'not exact mutant red: ' + r.stderr.decode())
        else:
            require(r.returncode == 0 and (b'PASS actual prebuild' if worker else b'PASS actual nonterminal') in r.stdout, 'production routine failure: ' + r.stderr.decode())

    if args.expect_old_worker_red:
        route('old-worker-red', 'actual prebuild exception must not publish healthy completion', True)
        print('TARGET RED actual old prebuild worker body compile0/runtime1 unwind completion race')
        return
    route('worker-green', worker=True)
    route('green')
    mutations = [
        (runtime, 'if (duplicate) continue;', 'if (duplicate || i == 3) continue;', 'request checks all distinct owned queues each time'),
        (runtime, 'if (queue->finish() != CL_SUCCESS) mAsrDrainFailed = true;', 'if (queue->finish() != CL_SUCCESS) {}', 'queue error must reject reusable completion'),
        (runtime, 'mGemmAdmissionClosed = false;', 'mGemmAdmissionClosed = true;', 'successful completion reopens admission'),
        (kv, 'previous - remove, previous + seqlen - remove + reserve', 'previous, previous + seqlen + reserve', 'new request KV must not copy old prefix'),
    ]
    for i, (target, old, new, diagnostic) in enumerate(mutations):
        original = target.read_bytes()
        require(original.decode().count(old) == 1, 'unique mutation anchor')
        try:
            target.write_text(original.decode().replace(old, new))
            route('mutant-' + str(i), diagnostic)
        finally:
            guard(out)
            target.write_bytes(original)
        route('restored-' + str(i))
    original = runtime.read_bytes()
    anchor = '            mPrebuildInFlight = true; // before dequeue/key construction can throw'
    require(original.decode().count(anchor) == 1, 'unique guarded prebuild ownership anchor')
    try:
        runtime.write_text(original.decode().replace(anchor, '            // MUTANT: inflight not established before dequeue'))
        route('worker-missing-owner', 'actual prebuild exception must not publish healthy completion', True)
    finally:
        guard(out)
        runtime.write_bytes(original)
    route('worker-restored', worker=True)
    for path in out.glob('*.json'):
        if path.name == 'inputs.json':
            continue
        state = json.loads(path.read_text())
        require(state.get('owned_exited') is True and state.get('root_reaped') is True, 'unconfirmed owned child')
    (out / 'verification.json').write_text(json.dumps({'control_ports': True, 'actual_production_routine': True,
        'real_MNN_ABI': 'PENDING fresh prepared source and matching libraries', 'driver_kernel_ASR': 'NOT RUN',
        'mutants': len(mutations), 'restored': True}, indent=2) + '\n')
    print('PASS controlled production request/terminal completion and KV mutants/restores; real ABI pending')


if __name__ == '__main__':
    main()
