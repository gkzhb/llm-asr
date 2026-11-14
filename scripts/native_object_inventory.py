#!/usr/bin/env python3
"""Reviewed complete configured compile policy + exact ordered linked OBJECT subset.

ADOPTED data is produced only by the separate configure/audit grant. This gate
never records current metadata as expectations and never ignores unknown targets.
"""
import hashlib
import json
import os
import stat
import re
import shlex
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def require(ok, diagnostic):
    if not ok:
        raise ValueError(diagnostic)


def safe(path):
    path = Path(path)
    require('..' not in path.parts and not any(p.is_symlink() for p in [path, *path.parents]), 'Unsafe native inventory path')
    return path


def normalized(text, roots):
    # Exact root prefixes, longest first. Not an arbitrary token/flag filter.
    for name, root in sorted(roots.items(), key=lambda item: -len(str(item[1]))):
        text = text.replace(str(root), '${' + name + '}')
    return text


def rooted(name, roots):
    for key, root in roots.items():
        prefix = '${' + key + '}/'
        if name.startswith(prefix):
            return safe(root / name[len(prefix):])
    raise ValueError('Unclassified source/include/input root')


def compiler_path(value):
    require(isinstance(value, str) and bool(value), 'Malformed compiler identity path')
    path = Path(value)
    require(path.is_absolute() and '..' not in path.parts and str(path) == value,
            'Unsafe compiler identity path')
    return path


def compiler_identity(literal, identity):
    """Only profile-approved compiler aliases; never execute metadata binaries.

    Root/path approval and immutable Nix ownership are external audit assumptions,
    not protection against a concurrent writer controlling that toolchain root.
    General source/build/object/include/input safe() remains unchanged.
    """
    fields = {'literal', 'toolchain_root', 'hops', 'resolved', 'sha256'}
    require(isinstance(identity, dict) and set(identity) == fields, 'Missing/malformed compiler identity')
    require(identity['literal'] == literal, 'Compiler literal identity mismatch')
    root = safe(compiler_path(identity['toolchain_root']))
    require(root.is_dir(), 'Compiler toolchain root missing')
    current = compiler_path(literal)
    terminal = compiler_path(identity['resolved'])
    digest = identity['sha256']
    require(isinstance(digest, str) and re.fullmatch('[0-9a-f]{64}', digest), 'Malformed compiler binary SHA')
    hops = identity['hops']
    require(isinstance(hops, list) and len(hops) <= 16, 'Malformed compiler alias chain')
    visited = set()
    for hop in hops:
        require(isinstance(hop, dict) and set(hop) == {'path', 'target'}, 'Malformed compiler alias hop')
        require(current.is_relative_to(root) and current not in visited, 'Compiler alias cycle/escape')
        safe(current.parent)
        visited.add(current)
        require(hop['path'] == str(current) and current.is_symlink(), 'Compiler alias hop mismatch')
        target = hop['target']
        require(isinstance(target, str) and bool(target) and '..' not in Path(target).parts
                and str(Path(target)) == target, 'Unsafe compiler alias target')
        require(os.readlink(current) == target, 'Compiler alias readlink mismatch')
        current = Path(target) if Path(target).is_absolute() else current.parent / target
    require(current.is_relative_to(root) and current not in visited, 'Compiler alias cycle/escape')
    safe(current)
    require(current == terminal and current.is_file() and stat.S_ISREG(current.lstat().st_mode),
            'Compiler terminal regular identity mismatch')
    require(sha(current) == digest, 'Compiler binary identity mismatch')
    return digest


def command_inventory(build, roots, units, identities):
    commands = json.loads(safe(build / 'compile_commands.json').read_text())
    compiled = {}
    literals = {(item.get('arguments') or shlex.split(item['command']))[0] for item in commands}
    require(isinstance(identities, dict) and set(identities) == literals, 'Complete compiler identity inventory mismatch')
    compiler_hashes = {literal: compiler_identity(literal, identities[literal]) for literal in literals}
    for item in commands:
        argv = item.get('arguments') or shlex.split(item['command'])
        require(argv and argv.count('-o') == 1, 'Compile command output missing/ambiguous')
        directory = safe(Path(item['directory']))
        output = safe(directory / argv[argv.index('-o') + 1]).resolve()
        require(output.is_relative_to(build), 'Compile output outside build')
        key = str(output.relative_to(build))
        require(key not in compiled, 'Duplicate compile object output')
        policy = units.get(key)
        require(isinstance(policy, dict), 'Unclassified configured compile unit')
        source = safe(directory / item['file']).resolve()
        require(normalized(str(source), roots) == policy.get('source'), 'Native compile source mismatch')
        actual_argv = [normalized(token, roots) for token in argv]
        require(actual_argv == policy.get('argv'), 'Approved compile options/defines/includes/order mismatch')
        require(compiler_hashes[argv[0]] == policy.get('compiler_sha256'), 'Native compiler identity mismatch')
        language = policy.get('language')
        require(language in ('C', 'CXX', 'ASM'), 'Unapproved compile language')
        if policy.get('target') == 'MNN_CL':
            required_defines = {'-DMNN_USE_LIB_WRAPPER', '-DMNN_OPENCL_SVM_ENABLE', '-DCL_HPP_TARGET_OPENCL_VERSION=110'}
            require(required_defines <= set(argv) and '-DMNN_OPENCL_BUFFER_CLOSED' not in argv,
                    'Required OpenCL buffer/wrapper/SVM compile profile missing')
        if language == 'CXX':
            exceptions = [token for token in argv if token in ('-fexceptions', '-fno-exceptions')]
            require(exceptions and exceptions[-1] == '-fexceptions', 'ASR CXX exception profile missing/overridden')
        compiled[key] = policy
    require(set(compiled) == set(units), 'Complete configured compile inventory mismatch')
    return compiled


def codemodel_inventory(build, roots, expected):
    reply = safe(build / '.cmake/api/v1/reply')
    indexes = sorted(reply.glob('index-*.json'))
    require(len(indexes) == 1, 'Fresh unique CMake File API reply required')
    index = json.loads(indexes[0].read_text())
    def read_reply(filename):
        require(isinstance(filename, str) and Path(filename).name == filename, 'CMake reply reference invalid')
        return json.loads(safe(reply / filename).read_text())
    model = read_reply(index.get('reply', {}).get('codemodel-v2', {}).get('jsonFile'))
    configurations = model.get('configurations', [])
    require(len(configurations) == 1, 'Single native configuration required')
    actual = {}
    for target in configurations[0].get('targets', []):
        detail = read_reply(target['jsonFile'])
        name = detail['name']
        require(name not in actual, 'Duplicate configured target')
        # All targets, including nonlinked regular libraries/demos/custom targets,
        # get an explicit audited identity. Compile groups retain exact defines,
        # language, ordered fragments and include closure rather than hash-only.
        source_root = Path(model.get('paths', {}).get('source', str(roots['SOURCE'])))
        build_root = Path(model.get('paths', {}).get('build', str(build)))
        sources = []
        for unit in detail.get('sources', []):
            if 'compileGroupIndex' in unit:
                path = safe((build_root if unit.get('isGenerated') else source_root) / unit['path']).resolve()
                sources.append({'path': normalized(str(path), roots), 'group': unit['compileGroupIndex']})
        groups = detail.get('compileGroups', [])
        # Root normalization also applies within fragments/includes, no dropping.
        groups = json.loads(normalized(json.dumps(groups, sort_keys=True), roots))
        actual[name] = {'type': detail['type'], 'sources': sources, 'compile_groups': groups}
    require(actual == expected, 'Approved configured target/source/language/compile-group closure mismatch')
    return actual


def input_closure(roots, manifest):
    expected = manifest.get('inputs')
    require(isinstance(expected, dict) and expected, 'Reviewed native input closure missing')
    actual_paths = set()
    for directory in manifest.get('input_directories', []):
        root = rooted(directory, roots)
        require(root.is_dir(), 'Native include/kernel directory missing')
        for path in root.rglob('*'):
            safe(path)
            if path.is_file():
                actual_paths.add(normalized(str(path.resolve()), roots))
    actual_paths.update(manifest.get('input_files', []))
    require(actual_paths == set(expected), 'Native generated/kernel/header input inventory mismatch')
    for name, digest in expected.items():
        path = rooted(name, roots)
        require(path.is_file() and sha(path) == digest, 'Native generated/kernel/header input drift')


def validate(build, objects, profile=None):
    build = safe(Path(build)).resolve()
    profile = ROOT / 'native/object-inventory.json' if profile is None else safe(profile)
    manifest = json.loads(profile.read_text())
    require(manifest.get('schema') == 2 and manifest.get('status') == 'ADOPTED', 'Native object inventory not adopted; configure audit required')
    roots = {'SOURCE': safe(Path(manifest['source_root'])).resolve(), 'BUILD': build}
    units = manifest.get('configured_units')
    ordered = manifest.get('linked_objects')
    require(isinstance(units, dict) and units and isinstance(ordered, list) and ordered, 'Empty/malformed native compile/link closure')
    require(len(ordered) == len(set(ordered)) and set(ordered) <= set(units), 'Invalid adopted linked subset')
    config = dict(re.findall(r'^([^#/:\n]+):[^=\n]+=(.*)$', safe(build / 'CMakeCache.txt').read_text(), re.M))
    expected_config = manifest.get('expected_config')
    require(isinstance(expected_config, dict) and expected_config, 'Reviewed effective configuration missing')
    require(all(config.get(k) == v for k, v in expected_config.items()), 'Approved effective native configuration mismatch')
    require(expected_config.get('MNN_OPENCL') == 'ON' and expected_config.get('MNN_OPENCL_SIZE_CUT') == 'OFF'
            and expected_config.get('MNN_ASR_CHECKED_TERMINAL_EXCEPTIONS') == 'ON', 'Required OpenCL/exception profile absent')
    actual = {}
    actual_order = []
    for item in objects:
        path = safe(Path(item))
        require(path.is_file() and path.resolve().is_relative_to(build), 'Object outside current build/missing/unsafe')
        key = str(path.resolve().relative_to(build))
        require(key not in actual, 'Duplicate normalized native object')
        actual_order.append(key); actual[key] = sha(path)
    require(actual_order == ordered, 'Approved ordered linked object subset mismatch')
    compiled = command_inventory(build, roots, units, manifest.get('compiler_identities'))
    targets = codemodel_inventory(build, roots, manifest.get('configured_targets'))
    for key, unit in compiled.items():
        target = targets.get(unit.get('target'))
        require(target and target['type'] == unit.get('target_type'), 'Configured compile target ownership mismatch')
        require(any(s['path'] == unit['source'] and target['compile_groups'][s['group']].get('language') == unit['language']
                    for s in target['sources']), 'Configured source/group language mismatch')
        if key in ordered:
            require(unit['target_type'] == 'OBJECT_LIBRARY' and unit.get('nonlinked_reason') is None, 'Linked unit must be owned OBJECT target')
        else:
            require(isinstance(unit.get('nonlinked_reason'), str) and bool(unit['nonlinked_reason'].strip()), 'Nonlinked configured unit needs explicit audited reason')
    ledger = []
    for line in safe(build / 'qwen-target-object-paths.txt').read_text().splitlines():
        parts = line.split('\t')
        require(len(parts) == 2, 'Malformed native target ledger')
        target, output = parts
        path = safe(Path(output)).resolve()
        require(path.is_relative_to(build), 'Target object outside build')
        key = str(path.relative_to(build))
        require(key in units and units[key]['target'] == target, 'Linked target ownership mismatch')
        ledger.append(key)
    require(ledger == ordered, 'Approved ordered target/link ledger mismatch')
    for name, target in targets.items():
        expected_sources = sorted(unit['source'] for unit in units.values() if unit['target'] == name)
        require(sorted(s['path'] for s in target['sources']) == expected_sources,
                'Configured target has unclassified compile sources')
    input_closure(roots, manifest)
    return {'profile_sha256': sha(profile), 'objects': actual, 'linked_order': actual_order,
            'compile_commands_sha256': sha(build / 'compile_commands.json'),
            'target_objects_sha256': sha(build / 'qwen-target-object-paths.txt')}
