#!/usr/bin/env python3
"""Compile the actual graph guard with pinned cached schema, never run an ASR model."""
import argparse
import hashlib
import importlib.util
import json
import shutil
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tests'))
from mixed_compiler_lifecycle import run


def graph_inputs():
    spec = importlib.util.spec_from_file_location('graph_approved_sources', ROOT / 'scripts/prepare-native-sources.py')
    preparer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(preparer)
    prepared = preparer.approved_source_root()
    source = prepared / 'mnn'
    report = preparer.strict_json(prepared / 'sources.json')
    external = {}
    for directory, required in [('schema/current', 'MNN_generated.h'),
                                ('3rd_party/flatbuffers/include/flatbuffers', 'flatbuffers.h')]:
        folder = source / directory
        preparer.safe_path(folder)
        headers = sorted(folder.glob('*.h'))
        if not headers or folder / required not in headers:
            raise ValueError('Required graph header domain missing: ' + directory)
        for path in headers:
            preparer.safe_path(path)
            if not path.is_file():
                raise ValueError('Graph header must be regular: ' + str(path))
            digest = preparer.sha(path)
            if report['trees']['mnn'].get(str(path.relative_to(source))) != digest:
                raise ValueError('Approved graph header identity mismatch: ' + str(path))
            external[str(path)] = digest
    paths = [ROOT / 'native/apk/model_graph_policy.h', ROOT / 'tests/native_model_graph_policy_probe.cpp',
             Path(__file__), ROOT / 'scripts/prepare-native-sources.py', ROOT / 'gradle/baseline-inputs.json',
             ROOT / 'native/object-inventory.json', ROOT / 'native/source-lock.json']
    paths += [ROOT / 'patches' / name for name in preparer.PATCHES]
    return source, {'schema': 1, 'maintained': {str(p.relative_to(ROOT)): preparer.sha(p) for p in paths},
                    'external': {'prepared_root': str(prepared), 'mnn_root': str(source),
                                 'source_report_sha256': preparer.sha(prepared / 'sources.json'),
                                 'headers': external}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--admit-existing', action='store_true', help='explicit authorized four graphs only; paired weight stat, no inference')
    args = parser.parse_args()
    out = args.evidence_dir.resolve()
    out.mkdir(parents=True, exist_ok=False)
    source, inputs = graph_inputs()
    compiler = shutil.which('c++')
    if compiler is None:
        raise RuntimeError('Fixed cached graph compiler missing')
    inputs['compiler'] = {'path': compiler, 'realpath': str(Path(compiler).resolve()),
                          'sha256': hashlib.sha256(Path(compiler).resolve().read_bytes()).hexdigest()}
    (out / 'inputs.json').write_text(json.dumps(inputs, indent=2) + '\n')
    command = ['c++', '-std=c++17', '-O1', '-Wall', '-Wextra', '-Werror',
               '-I' + str(ROOT / 'native/apk'), '-I' + str(source / 'schema/current'),
               '-I' + str(source / '3rd_party/flatbuffers/include'),
               str(ROOT / 'tests/native_model_graph_policy_probe.cpp'), '-o', str(out / 'probe')]
    (out / 'compile-command.json').write_text(json.dumps(command, indent=2) + '\n')
    result = run(command, out, 'compile', 120)
    if result.returncode:
        raise RuntimeError('guard compiler failure, not behavior red: ' + result.stderr.decode())
    result = run([str(out / 'probe')], out, 'tiny', 30)
    if result.returncode:
        raise RuntimeError('tiny guard probe failed: ' + result.stderr.decode())
    print(result.stdout.decode(), end='')
    cases = [line.split()[1] for line in result.stdout.decode().splitlines() if line.startswith('CASE ')]
    alias_cases = {name + suffix for name in ('dilation2d', 'conv2d-backprop-filter', 'im2col', 'col2im') for suffix in ('-union', '-good')}
    if not cases or len(cases) != len(set(cases)) or not alias_cases.union({'transpose3d-union'}).issubset(cases):
        raise RuntimeError('default guard case inventory missing/duplicate')
    for index, argv in enumerate([['--case', 'unknown-case'], ['--case'], ['--case', 'normal', 'extra'], ['--wrong'], ['normal']]):
        rejected = run([str(out / 'probe'), *argv], out, 'selector-bad-' + str(index), 30)
        diagnostic = rejected.stderr.decode()
        if rejected.returncode != 1 or ('usage:' not in diagnostic and 'unknown --case:' not in diagnostic) or b'PASS ' in rejected.stdout or b'CASE ' in rejected.stdout:
            raise RuntimeError('invalid guard selector must reject before cases: ' + repr(argv))
    selected = run([str(out / 'probe'), '--case', 'normal'], out, 'selector-known', 30)
    if selected.returncode or selected.stdout.decode().splitlines() != ['CASE normal ACCEPT', 'PASS production graph resource guard tiny fixtures; not inference']:
        raise RuntimeError('known guard selector must execute exactly one case')
    if args.admit_existing:
        for folder in ['QwenASR', 'models/mnn-v1v-entry-fp16']:
            for name in ['audio.mnn', 'llm.mnn']:
                result = run([str(out / 'probe'), '--admit', str(ROOT / folder), name], out,
                             folder.replace('/', '-') + '-' + name, 30)
                print(result.stdout.decode(), end='')
                if result.returncode:
                    raise RuntimeError('existing graph not admitted: ' + folder + '/' + name + ': ' + result.stderr.decode())
    (out / 'result.json').write_text(json.dumps({'tiny_production_guard': 'PASS', 'existing_four_graphs': args.admit_existing,
        'paired_weight_contents_read': False, 'ASR_inference': 'NOT RUN'}, indent=2) + '\n')


if __name__ == '__main__':
    main()
