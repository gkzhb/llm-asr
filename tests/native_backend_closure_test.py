#!/usr/bin/env python3
"""Production configured-vs-linked policy corruption matrix; synthetic, no native build."""
import argparse
import copy
import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import shlex
spec = importlib.util.spec_from_file_location('closure', Path(__file__).resolve().parents[1] / 'scripts/native_object_inventory.py')
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


def require(ok, text):
    if not ok:
        raise AssertionError(text)


def required_on_policy(out):
    """Configure exact policy extracted from authored patch, never vendor tree."""
    root = Path(__file__).resolve().parents[1]
    life_spec = importlib.util.spec_from_file_location('_policy_lifecycle', root / 'tests/mixed_compiler_lifecycle.py')
    life = importlib.util.module_from_spec(life_spec)
    life_spec.loader.exec_module(life)
    policy_patch = root / 'patches/mnn-asr-opencl-isolation.patch'
    text = policy_patch.read_text()
    marker = 'diff --git a/CMakeLists.txt b/CMakeLists.txt\n'
    require(text.count(marker) == 1, 'unique actual CMake policy member')
    member = text.split(marker, 1)[1].split('diff --git ', 1)[0]
    added = '\n'.join(line[1:] for line in member.splitlines() if line.startswith('+') and not line.startswith('+++')) + '\n'
    begin = added.index('option(MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS')
    end = added.index('endif()\n', added.index('add_compile_options(', begin)) + len('endif()\n')
    clause = added[begin:end]
    diagnostic = 'Patched ASR MNN requires MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=ON'
    require(diagnostic in clause, 'required ON source diagnostic missing')
    source = out / 'policy-source'; source.mkdir()
    (source / 'probe.cpp').write_text('int checked_policy(){try{return 0;}catch(...){return 1;}}\n')
    (source / 'CMakeLists.txt').write_text('cmake_minimum_required(VERSION 3.20)\nproject(ASRPolicyProbe LANGUAGES CXX)\n' +
        'set(CMAKE_EXPORT_COMPILE_COMMANDS ON)\nset(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -fno-exceptions")\n' + clause +
        'add_library(policy_probe OBJECT probe.cpp)\n')
    compiler = Path(shutil.which('c++')).resolve()
    tools = {}
    for name in ('cmake', 'c++'):
        binary = Path(shutil.which(name)).resolve()
        result = life.run([str(binary), '--version'], out, 'policy-tool-' + name.replace('+', 'x'), 20)
        require(result.returncode == 0, 'policy compiler/tool identity failed')
        tools[name] = {'path': str(binary), 'sha256': m.sha(binary), 'version': (result.stdout + result.stderr).decode()}
    routes = []
    for mode, options in [('omitted', []), ('off', ['-DMNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=OFF']),
                          ('on', ['-DMNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=ON'])]:
        build = out / ('policy-' + mode)
        argv = ['cmake', '-S', str(source), '-B', str(build), '-G', 'Ninja', '-DCMAKE_CXX_COMPILER=' + str(compiler)] + options
        result = life.run(argv, out, 'policy-configure-' + mode, 120)
        if mode != 'on':
            require(result.returncode != 0 and diagnostic.encode() in result.stdout + result.stderr,
                    'actual configure must reject exact required-ON policy: ' + mode)
        else:
            require(result.returncode == 0, 'required-ON standalone configure failed: ' + result.stderr.decode())
            commands = json.loads((build / 'compile_commands.json').read_text())
            require(len(commands) == 1, 'minimal policy compile inventory')
            argv_compile = commands[0].get('arguments') or shlex.split(commands[0]['command'])
            exception_flags = [flag for flag in argv_compile if flag in ('-fno-exceptions', '-fexceptions')]
            require(exception_flags == ['-fno-exceptions', '-fexceptions'], 'effective exception flag ordering')
            compiled = life.run(['cmake', '--build', str(build), '--parallel', '1', '--target', 'policy_probe'], out, 'policy-minimal-object', 120)
            require(compiled.returncode == 0, 'minimal own CXX policy object compile failed')
        routes.append({'mode': mode, 'argv': argv, 'exit': result.returncode})
    (out / 'required-on-policy.json').write_text(json.dumps({'patch_sha256': m.sha(policy_patch),
        'clause_sha256': hashlib.sha256(clause.encode()).hexdigest(), 'tools': tools, 'routes': routes,
        'full_vendor_configure': False, 'minimal_owned_object_only': True}, indent=2) + '\n')


def compiler_alias_policy(out):
    root = out / 'compiler-toolchain'; root.mkdir()
    binary = root / 'clang-19'; binary.write_bytes(b'non-executable compiler identity fixture')
    clang = root / 'clang'; clang.symlink_to('clang-19')
    alias = root / 'clang++'; alias.symlink_to('clang')
    identity = {'literal': str(alias), 'toolchain_root': str(root),
                'hops': [{'path': str(alias), 'target': 'clang'}, {'path': str(clang), 'target': 'clang-19'}],
                'resolved': str(binary), 'sha256': m.sha(binary)}
    m.compiler_identity(str(alias), identity)
    direct = {**identity, 'literal': str(binary), 'hops': []}
    m.compiler_identity(str(binary), direct)
    failures = []

    def reject(label, value, literal=None):
        try:
            m.compiler_identity(str(alias) if literal is None else literal, value)
        except (ValueError, OSError):
            failures.append(label)
        else:
            raise AssertionError('compiler identity accepted ' + label)
        m.compiler_identity(str(alias), identity)

    reject('missing-identity', None)
    for label, change in [
        ('missing-field', lambda d: d.pop('sha256')),
        ('extraneous-field', lambda d: d.update(trust=True)),
        ('wrong-literal', lambda d: d.update(literal=str(clang))),
        ('wrong-hop-path', lambda d: d['hops'][0].update(path=str(clang))),
        ('wrong-hop-target', lambda d: d['hops'][0].update(target='clang-19')),
        ('missing-hop', lambda d: d['hops'].pop()),
        ('extra-hop', lambda d: d['hops'].append({'path': str(binary), 'target': 'x'})),
        ('wrong-terminal', lambda d: d.update(resolved=str(root / 'wrong'))),
        ('wrong-hash', lambda d: d.update(sha256='0' * 64)),
        ('malformed-hash', lambda d: d.update(sha256='bad')),
        ('traversal-hop', lambda d: d['hops'][0].update(target='../clang')),
        ('traversal-root', lambda d: d.update(toolchain_root=str(root) + '/../compiler-toolchain')),
        ('unapproved-root', lambda d: d.update(toolchain_root=str(out / 'absent'))),
        ('malformed-chain', lambda d: d.update(hops='clang')),
        ('malformed-hop', lambda d: d['hops'][0].update(extra=1)),
    ]:
        changed = copy.deepcopy(identity); change(changed); reject(label, changed)
    traversal = str(root) + '/../compiler-toolchain/clang++'
    reject('traversal-literal', {**identity, 'literal': traversal}, traversal)
    reject('direct-missing-policy', None, str(binary))
    outside = out / 'outside-compiler'; outside.write_bytes(binary.read_bytes())
    alias.unlink(); alias.symlink_to(outside)
    escaped = {**identity, 'hops': [{'path': str(alias), 'target': str(outside)}], 'resolved': str(outside)}
    try:
        try: m.compiler_identity(str(alias), escaped)
        except ValueError: failures.append('toolchain-escape')
        else: raise AssertionError('compiler escape accepted')
    finally: alias.unlink(); alias.symlink_to('clang')
    clang.unlink(); clang.symlink_to('clang++')
    cycle = {**identity, 'hops': [{'path': str(alias), 'target': 'clang'}, {'path': str(clang), 'target': 'clang++'}]}
    try:
        try: m.compiler_identity(str(alias), cycle)
        except ValueError: failures.append('cycle')
        else: raise AssertionError('compiler cycle accepted')
    finally: clang.unlink(); clang.symlink_to('clang-19')
    ancestor = root / 'ancestor'; ancestor.symlink_to(root, target_is_directory=True)
    literal = str(ancestor / 'clang-19')
    try:
        try: m.compiler_identity(literal, {**direct, 'literal': literal, 'resolved': literal})
        except ValueError: failures.append('ancestor-link')
        else: raise AssertionError('compiler ancestor link accepted')
    finally: ancestor.unlink()
    root_alias = out / 'root-alias'; root_alias.symlink_to(root, target_is_directory=True)
    reject('root-symlink', {**identity, 'toolchain_root': str(root_alias)})
    missing = str(root / 'missing')
    reject('missing-terminal', {**direct, 'literal': missing, 'resolved': missing}, missing)
    require(len(failures) == 23, 'complete compiler identity negative inventory')
    m.compiler_identity(str(alias), identity)
    (out / 'compiler-alias-policy.json').write_text(json.dumps({'positive_alias': identity,
        'positive_direct': direct, 'negative_cases': failures, 'fixture_compiler_executed': False}, indent=2) + '\n')
    return alias, identity


def production_mnn_configure(script):
    # Parse logical configure commands, not the first cmake clause: Melo has a
    # separate preceding target. Both source and build endpoint identify MNN.
    commands = []
    for line in script.replace('\\\n', ' ').splitlines():
        if not line.lstrip().startswith('cmake '):
            continue
        tokens = shlex.split(line)
        if '-S' not in tokens:
            continue
        require(tokens.count('-S') == tokens.count('-B') == 1 and
                tokens.index('-S') + 1 < len(tokens) and tokens.index('-B') + 1 < len(tokens),
                'production configure endpoints malformed/ambiguous')
        commands.append(tokens)
    selected = [tokens for tokens in commands if tokens[tokens.index('-S') + 1] == '$sources/mnn' and
                tokens[tokens.index('-B') + 1] == '$build']
    require(len(selected) == 1, 'production MNN configure must be uniquely identified by source/build')
    return selected[0]


def production_configure_policy(out):
    root = Path(__file__).resolve().parents[1]
    script = (root / 'scripts/build-native-artifact.sh').read_text()
    tokens = production_mnn_configure(script)
    clause = shlex.join(tokens)
    required = ['-DMNN_LLM_BUILD_DEMO=OFF', '-DMNN_LLM_BUILD_TEST=OFF', '-DBUILD_MLS=OFF']

    def check(text):
        tokens = shlex.split(text.replace('\\\n', ' '))
        for expected in required:
            name = expected.split('=')[0]
            require([token for token in tokens if token.split('=')[0] == name] == [expected],
                    'production configure missing/wrong/duplicate ' + name)
    check(clause)
    failures = []
    for expected in required:
        for label, changed in [('absent', clause.replace(expected, '')),
                               ('wrong', clause.replace(expected, expected.replace('=OFF', '=ON'))),
                               ('duplicate', clause + ' ' + expected)]:
            try: check(changed)
            except AssertionError as error:
                require(str(error) == 'production configure missing/wrong/duplicate ' + expected.split('=')[0],
                        'wrong required flag rejection diagnostic')
                failures.append(expected + ':' + label)
            else: raise AssertionError('accepted incorrect production LLM flags')
        check(clause)
    # Synthetic two-configure inputs exercise the actual selector, including a
    # convincing TTS clause carrying all MNN flags: flags alone never choose it.
    tts = 'cmake -S "$root/native/tts" -B "$build/melo-native" ' + ' '.join(required)
    pair = tts + '\n' + clause + '\n'
    require(production_mnn_configure(pair) == tokens and production_mnn_configure(clause + '\n' + tts) == tokens,
            'two configure order must not select TTS as MNN')
    selector_failures = []
    for label, changed, diagnostic in [
        ('TTS-only-with-MNN-flags', tts, 'production MNN configure must be uniquely identified'),
        ('missing-MNN', '', 'production MNN configure must be uniquely identified'),
        ('duplicate-MNN', pair + clause, 'production MNN configure must be uniquely identified'),
        ('wrong-MNN-build', pair.replace("-B '$build'", "-B '$build/melo-native'"), 'production MNN configure must be uniquely identified'),
        ('duplicate-source', pair + '\ncmake -S x -S y -B z', 'production configure endpoints malformed/ambiguous'),
        ('missing-build', pair + '\ncmake -S x', 'production configure endpoints malformed/ambiguous'),
    ]:
        try: production_mnn_configure(changed)
        except AssertionError as error:
            require(str(error).startswith(diagnostic), 'wrong configure selector rejection diagnostic')
            selector_failures.append({'case': label, 'diagnostic': str(error)})
        else: raise AssertionError('accepted ambiguous or wrong production configure: ' + label)
        require(production_mnn_configure(script) == tokens, 'actual MNN configure not restored')
    (out / 'production-configure-policy.json').write_text(json.dumps({'required': required,
        'negative_cases': failures, 'selector_negative_cases': selector_failures,
        'selected_source': '$sources/mnn', 'selected_build': '$build',
        'script_sha256': m.sha(root / 'scripts/build-native-artifact.sh'),
        'configure_clause_sha256': hashlib.sha256(clause.encode()).hexdigest()}, indent=2) + '\n')


def suite(out):
    out.mkdir(parents=True, exist_ok=False)
    required_on_policy(out)
    production_configure_policy(out)
    build = out / 'build'; source = out / 'source'
    build.mkdir(); source.mkdir()
    compiler, identity = compiler_alias_policy(out)
    profile = out / 'profile.json'
    config = {'MNN_OPENCL': 'ON', 'MNN_OPENCL_SIZE_CUT': 'OFF', 'MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS': 'ON'}
    cache = build / 'CMakeCache.txt'; cache.write_text(''.join(k + ':BOOL=' + v + '\n' for k, v in config.items()))
    header = source / 'include/policy.hpp'; header.parent.mkdir(); header.write_text('// exact fixture header\n')
    reply = build / '.cmake/api/v1/reply'; reply.mkdir(parents=True)
    objects = []; commands = []; units = {}; targets = {}
    for target, kind, reason in [('MNN_CL', 'OBJECT_LIBRARY', None), ('MNNCore', 'OBJECT_LIBRARY', None),
                                  ('MNN', 'SHARED_LIBRARY', 'configured upstream library dummy; not linked into product')]:
        unit = source / (target + '.cpp'); unit.write_text('// source ' + target + '\n')
        key = 'CMakeFiles/' + target + '.dir/' + target + '.cpp.o'
        obj = build / key; obj.parent.mkdir(parents=True); obj.write_bytes(b'fixture object')
        argv = [str(compiler), '-fno-exceptions', '-fexceptions', '-DMNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=1',
                '-I' + str(header.parent), '-std=c++17', '-c', str(unit), '-o', str(obj)]
        if target == 'MNN_CL':
            argv[1:1] = ['-DMNN_USE_LIB_WRAPPER', '-DMNN_OPENCL_SVM_ENABLE', '-DCL_HPP_TARGET_OPENCL_VERSION=110']
        commands.append({'directory': str(build), 'file': str(unit), 'arguments': argv})
        groups = [{'language': 'CXX', 'defines': [{'define': 'MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=1'}],
                   'includes': [{'path': '${SOURCE}/include'}], 'compileCommandFragments': [{'fragment': '-fno-exceptions -fexceptions -std=c++17'}]}]
        targets[target] = {'type': kind, 'sources': [{'path': '${SOURCE}/' + unit.name, 'group': 0}], 'compile_groups': groups}
        units[key] = {'source': '${SOURCE}/' + unit.name, 'target': target, 'target_type': kind, 'language': 'CXX',
                      'argv': [m.normalized(t, {'SOURCE': source, 'BUILD': build}) for t in argv],
                      'compiler_sha256': m.sha(compiler), 'nonlinked_reason': reason}
        raw_groups = json.loads(json.dumps(groups).replace('${SOURCE}', str(source)))
        (reply / (target + '.json')).write_text(json.dumps({'name': target, 'type': kind,
            'sources': [{'path': str(unit), 'compileGroupIndex': 0}], 'compileGroups': raw_groups}))
        if kind == 'OBJECT_LIBRARY':
            objects.append(obj)
    linked = [str(p.relative_to(build)) for p in objects]
    data = {'schema': 2, 'status': 'ADOPTED', 'source_root': str(source), 'expected_config': config,
            'configured_units': units, 'configured_targets': targets, 'linked_objects': linked,
            'compiler_identities': {str(compiler): identity},
            'input_directories': ['${SOURCE}/include'], 'input_files': [],
            'inputs': {'${SOURCE}/include/policy.hpp': m.sha(header)}}
    commands_file = build / 'compile_commands.json'; commands_file.write_text(json.dumps(commands))
    (build / 'qwen-target-object-paths.txt').write_text(''.join(units[k]['target'] + '\t' + str(build / k) + '\n' for k in linked))
    (reply / 'index-fixture.json').write_text(json.dumps({'reply': {'codemodel-v2': {'jsonFile': 'codemodel.json'}}}))
    (reply / 'codemodel.json').write_text(json.dumps({'paths': {'source': str(source), 'build': str(build)}, 'configurations': [{'targets': [{'jsonFile': k + '.json'} for k in targets]}]}))
    profile.write_text(json.dumps(data)); m.validate(build, objects, profile)
    failures = []

    def rejected(label, action, restore):
        action()
        try:
            try:
                m.validate(build, objects, profile)
            except (ValueError, KeyError, IndexError):
                failures.append(label)
            else:
                raise AssertionError('accepted corruption: ' + label)
        finally:
            restore()
        m.validate(build, objects, profile)

    for label, mutate in [
        ('draft', lambda d: d.update(status='DRAFT')),
        ('link-order', lambda d: d['linked_objects'].reverse()),
        ('unclassified-nonlinked', lambda d: d['configured_units'].pop(next(k for k in units if 'MNN.dir/' in k))),
        ('nonlinked-reason', lambda d: d['configured_units'][next(k for k in units if 'MNN.dir/' in k)].update(nonlinked_reason=None)),
        ('manifest-language', lambda d: d['configured_units'][linked[0]].update(language='C')),
        ('manifest-size-cut', lambda d: d['expected_config'].update(MNN_OPENCL_SIZE_CUT='ON')),
    ]:
        changed = copy.deepcopy(data); mutate(changed)
        rejected(label, lambda c=changed: profile.write_text(json.dumps(c)), lambda: profile.write_text(json.dumps(data)))
    for label, token in [('compile-options', '-ffast-math'), ('compile-defines', '-DEVIL=1'), ('compile-includes', '-I/private'), ('exception-override', '-fno-exceptions')]:
        changed = copy.deepcopy(commands); changed[0]['arguments'].insert(-4, token)
        rejected(label, lambda c=changed: commands_file.write_text(json.dumps(c)), lambda: commands_file.write_text(json.dumps(commands)))
    target_file = reply / 'MNN_CL.json'; original = target_file.read_text()
    for label, changed in [('group-language', original.replace('CXX', 'C')), ('group-define', original.replace('TERMINAL_EXCEPTIONS=1', 'TERMINAL_EXCEPTIONS=0')),
                           ('group-include', original.replace('/include', '/other')), ('group-options', original.replace('-std=c++17', '-ffast-math'))]:
        rejected(label, lambda c=changed: target_file.write_text(c), lambda: target_file.write_text(original))
    oldcache = cache.read_text()
    rejected('effective-size-cut', lambda: cache.write_text(oldcache.replace('MNN_OPENCL_SIZE_CUT:BOOL=OFF', 'MNN_OPENCL_SIZE_CUT:BOOL=ON')), lambda: cache.write_text(oldcache))
    oldheader = header.read_bytes()
    rejected('header-sha', lambda: header.write_bytes(b'drift'), lambda: header.write_bytes(oldheader))
    extra = header.parent / 'unknown.hpp'
    rejected('include-closure-extra', lambda: extra.write_text('// extra'), lambda: extra.unlink())
    oldobj = objects[0].read_bytes()
    def link():
        objects[0].unlink(); objects[0].symlink_to(header)
    def unlink():
        objects[0].unlink(); objects[0].write_bytes(oldobj)
    rejected('symlink-object', link, unlink)
    require(len(failures) == 18, 'complete corruption matrix')
    # Identity policy must also be enforced through the full production gate.
    changed = copy.deepcopy(data); changed.pop('compiler_identities')
    rejected('missing-compiler-inventory', lambda: profile.write_text(json.dumps(changed)), lambda: profile.write_text(json.dumps(data)))
    changed = copy.deepcopy(data); changed['compiler_identities']['unknown'] = identity
    rejected('extraneous-compiler-inventory', lambda: profile.write_text(json.dumps(changed)), lambda: profile.write_text(json.dumps(data)))
    for label, path in [('symlink-include', header), ('symlink-source', source / 'MNN_CL.cpp')]:
        content = path.read_bytes(); saved = out / (label + '-target'); saved.write_bytes(content)
        def install(p=path, target=saved):
            p.unlink(); p.symlink_to(target)
        def restore(p=path, value=content):
            p.unlink(); p.write_bytes(value)
        rejected(label, install, restore)
    (out / 'result.json').write_text(json.dumps({'cases': failures, 'profile_sha256': m.sha(profile), 'driver_sha256': m.sha(Path(__file__)), 'validator_sha256': m.sha(Path(m.__file__))}, indent=2) + '\n')
    print('PASS production complete configured inventory + ordered linked subset and 18 policy corruptions/restored; synthetic only')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    suite(parser.parse_args().evidence_dir.resolve())
