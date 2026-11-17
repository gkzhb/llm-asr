#!/usr/bin/env python3
"""Actual production cache-boundary JVM contracts; synthetic files, no Android/native/model IO."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tests'))
from mixed_compiler_lifecycle import run, guard


def require(value, diagnostic):
    if not value:
        raise AssertionError(diagnostic)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def suite(out, expect_red):
    out.mkdir(parents=True, exist_ok=False)
    sources = sorted(p for folder in ('model', 'modelmanagement', 'task', 'diagnostics')
                     for p in (ROOT / 'android/app/src/org/llmasr/minimal' / folder).glob('*')
                     if p.suffix in ('.kt', '.java') and p.stem not in
                     ('AndroidModelVerificationIo', 'SafModelSource', 'SafModelZipSource'))
    sources.append(ROOT / 'tests/CachePathRegression.kt')
    originals = {str(p.relative_to(ROOT)): digest(p) for p in sources}
    originals['tests/cache_path_contract_test.py'] = digest(Path(__file__))
    (out / 'inputs.json').write_text(json.dumps(originals, indent=2) + '\n')
    copied = []
    for source in sources:
        target = out / 'sources' / source.relative_to(ROOT)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        copied.append(target)
    spec = importlib.util.spec_from_file_location('_cache_config_fixture', ROOT / 'scripts/prepare-model-configs.py')
    configs = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(configs)
    config = out / 'approved-config.json'
    config.write_bytes(configs.expected_configs(ROOT)['config.json'])
    records = []
    tools = {}

    def child(argv, label, budget):
        records.append(out / (label + '.json'))
        result = run(argv, out, label, budget)
        state = json.loads(records[-1].read_text())
        require(state.get('owned_exited') is True and state.get('root_reaped') is True,
                'owned closure not confirmed: ' + label)
        return result

    for name in ('java', 'javac', 'kotlinc'):
        binary = shutil.which(name)
        require(binary is not None, 'cached compiler missing: ' + name)
        version = child([binary, '-version'], 'identity-' + name, 20)
        require(version.returncode == 0, 'compiler identity failed')
        tools[name] = {'path': str(Path(binary).resolve()), 'sha256': digest(Path(binary).resolve()),
                       'version': (version.stdout + version.stderr).decode()}
    (out / 'tools.json').write_text(json.dumps(tools, indent=2) + '\n')
    routes = []

    def route(label, diagnostic=None, case=None):
        require(len(routes) < 5, 'bounded five mixed compiles/JVM routes')
        classes = out / ('classes-' + label)
        compiled = child(['bash', str(ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '',
                          *map(str, copied)], label + '-compile', 180)
        require(compiled.returncode == 0, 'compile failure NOT runtime red: ' + compiled.stderr.decode())
        cp = str(classes) + ':' + os.environ['KOTLIN_HOME'] + '/lib/kotlin-stdlib.jar'
        argv = ['java', '-Xmx256m', '-cp', cp, 'CachePathRegression', str(out / ('fixture-' + label)), str(config)]
        if case is not None:
            argv.append(case)
        result = child(argv, label + '-run', 30)
        if diagnostic is None:
            require(result.returncode == 0 and b'PASS actual cache path contracts\n' in result.stdout,
                    'cache contracts green failed: ' + result.stderr.decode())
        else:
            require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic + '\n').encode() in result.stderr,
                    'NOT exact named runtime red: ' + result.stderr.decode())
        routes.append({'label': label, 'compile_exit': compiled.returncode, 'runtime_exit': result.returncode,
                       'diagnostic': diagnostic, 'case': case})
        print('PASS cache production route ' + label + ' compile0/run' + str(result.returncode), flush=True)

    if expect_red:
        route('old-alias-red', 'LEGAL_CONTEXT_CACHE_ALIAS_MUST_PREPARE_OPENCL: 推理缓存目录无效')
    else:
        route('initial-green')
        mutations = [
            ('opencl-child', 'ModelAccess.kt',
             'if (java.nio.file.Files.isSymbolicLink(dir.toPath()) || dir.absoluteFile != dir.canonicalFile || dir.canonicalFile.parentFile != base ||',
             'if (false ||', 'legacy-opencl-inside-false'),
            ('content-child', 'ModelCatalog.kt',
             'ModelManifest.requireSafeRoot(leaf)\n        if (ModelRepository.checkRoot(leaf) != ModelRepository.RootStatus.ROOT_OK) throw IOException("模型cache目录不安全")\n        return leaf',
             'return leaf.canonicalFile // MUTANT canonicalizes away untrusted content link', 'content-inside-false'),
        ]
        for label, name, before, after, case in mutations:
            source, = [p for p in copied if p.name == name]
            original = source.read_bytes()
            require(original.decode().count(before) == 1, 'unique compilable cache mutant anchor: ' + label)
            source.write_text(original.decode().replace(before, after))
            try:
                level, kind, alias = case.rsplit('-', 2)
                route(label + '-red', 'UNSAFE_CACHE_ACCEPTED: ' + level + '/' + kind + '/alias=' + alias, case)
            finally:
                # Never restore/reuse a source while any attempted child may still read it.
                guard(out)
                require(all(json.loads(p.read_text()).get('owned_exited') is True and
                            json.loads(p.read_text()).get('root_reaped') is True for p in records),
                        'refuse restoration: attempted child exit unknown')
                source.write_bytes(original)
            route(label + '-restored')
    require(originals == {str(p.relative_to(ROOT)): digest(p) for p in sources} |
            {'tests/cache_path_contract_test.py': digest(Path(__file__))}, 'maintained source drift during contracts')
    guard(out)
    (out / 'result.json').write_text(json.dumps({'routes': routes, 'all_owned_exited': True,
        'all_root_reaped': True, 'python_optimized': sys.flags.optimize,
        'result': 'EXPECTED_OLD_ALIAS_RED' if expect_red else 'PASS',
        'Android_driver_device_model_inference': 'NOT RUN'}, ensure_ascii=False, indent=2) + '\n')
    print('PASS actual cache contracts; host only' + ('; old exact runtime red retained' if expect_red else ''), flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--expect-alias-red', action='store_true', help='one fresh old production compile0/exact alias AssertionError1; no mutants')
    args = parser.parse_args()
    suite(args.evidence_dir.resolve(), args.expect_alias_red)
