#!/usr/bin/env python3
"""Production native gates: actual ELF mutations and explicit-object boundary negatives."""
import argparse
import importlib.util
import os
from pathlib import Path
import struct
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / filename)
    module = importlib.util.module_from_spec(spec)
    # Match the CLI's sibling imports when loading the script by file for tests.
    original_path = sys.path[:]
    try:
        sys.path.insert(0, str(ROOT / 'scripts'))
        spec.loader.exec_module(module)
    finally:
        sys.path[:] = original_path
    return module

v = load('native_verify', 'verify-native-artifact.py')
l = load('native_link', 'link-native-artifact.py')

class NativeTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_native_provenance_inputs_exist_and_include_build_definition(self):
        inputs = v.input_hashes()
        self.assertIn('native/source-lock.json', inputs)
        self.assertIn('native/cmake/finalize-mnn.cmake', inputs)
        self.assertIn('scripts/verify-native-artifact.py', inputs)
        self.assertIn('native/apk/model_graph_policy.h', inputs)
        self.assertIn('scripts/generate-melo-jni-header.py', inputs)
        self.assertIn('android/app/src/org/llmasr/minimal/tts/JniMeloSynthesis.kt', inputs)
        self.assertNotIn('android/app/src/org/llmasr/minimal/tts/JniMeloSynthesis.java', inputs)
        self.assertTrue(all(len(value) == 64 for value in inputs.values()))

    def test_real_elf_and_alignment_stack_relro_mutants(self):
        baseline = __import__('json').loads((ROOT / 'gradle/baseline-inputs.json').read_text())
        data = Path(os.environ.get('NATIVE_TEST_ARTIFACT', ROOT / baseline['native']['path'])).read_bytes()
        file = self.root / 'native.so'
        file.write_bytes(data)
        self.assertGreaterEqual(len(v.elf_check(file)), 2)
        offset = struct.unpack_from('<Q', data, 32)[0]
        size, count = struct.unpack_from('<HH', data, 54)
        cases = {}
        for i in range(count):
            p = offset + size * i
            kind = struct.unpack_from('<I', data, p)[0]
            mutant = bytearray(data)
            if kind == 1 and 'LOAD' not in cases:
                struct.pack_into('<Q', mutant, p + 48, 4096)
                cases['LOAD'] = mutant
            elif kind == 0x6474e551:
                struct.pack_into('<I', mutant, p + 4, 7)
                cases['stack'] = mutant
            elif kind == 0x6474e552:
                struct.pack_into('<I', mutant, p, 0)
                cases['RELRO'] = mutant
        self.assertEqual(len(cases), 3)
        for name, mutant in cases.items():
            with self.subTest(name=name):
                file.write_bytes(mutant)
                with self.assertRaises(ValueError):
                    v.elf_check(file)

    def args(self, objects):
        profile = __import__('json').loads((ROOT / 'native/object-inventory.json').read_text())
        self.assertEqual(profile['schema'], 2)
        self.assertEqual(profile['status'], 'ADOPTED')
        expected = profile['expected_config']
        self.assertTrue(expected)
        cache_text = ''.join(key + ':STRING=' + value + '\n' for key, value in sorted(expected.items()))
        cache = self.root / 'CMakeCache.txt'
        cache.write_text(cache_text)
        self.assertTrue(cache.is_file())
        self.assertEqual(cache.read_text(), cache_text)
        inventory = self.root / 'objects.txt'
        inventory.write_text('\n'.join(str(p) for p in objects) + '\n')
        return argparse.Namespace(objects=inventory, output=self.root / 'out/native.so',
                                  header=self.root / 'missing.h', source=self.root / 'jni.cpp',
                                  mnn_source=self.root / 'src', compiler=self.root / 'compiler')

    def rejected_before_compiler(self, label, objects, diagnostic):
        from unittest.mock import patch
        args = self.args(objects)
        with patch.object(l.subprocess, 'run', side_effect=AssertionError('Compiler must not run')) as compiler:
            with self.assertRaises(ValueError) as rejected:
                l.link(args)
            self.assertEqual(str(rejected.exception), diagnostic)
            compiler.assert_not_called()
        outputs = [args.output.parent, args.output, args.output.parent / 'asr_jni.o',
                   args.output.parent / 'native-link.rsp', args.output.parent / 'native-link-provenance.json']
        for path in outputs:
            self.assertFalse(path.exists(), 'Rejected fixture emitted output: ' + str(path))
        print('NATIVE_BOUNDARY_CASE ' + __import__('json').dumps({
            'case': label, 'diagnostic': diagnostic, 'compiler_calls': compiler.call_count,
            'outputs_absent': True, 'config_prerequisite': True}, sort_keys=True), flush=True)

    def test_empty_duplicate_closure_fails_before_compiler(self):
        regular = self.root / 'object.o'
        regular.write_bytes(b'fixture')
        self.assertTrue(regular.is_file() and not regular.is_symlink())
        for label, items, diagnostic in [
            ('empty', [], 'Approved ordered linked object subset mismatch'),
            ('duplicate', [regular, regular], 'Duplicate normalized native object'),
        ]:
            with self.subTest(case=label):
                self.rejected_before_compiler(label, items, diagnostic)
        self.assertFalse((self.root / 'out').exists())

    def test_outside_or_symlink_object_fails_before_compiler(self):
        items = []
        for i in range(2):
            path = self.root / ('object%d.o' % i)
            path.write_bytes(b'fixture')
            items.append(path)
        outside = self.root.parent / (self.root.name + '-outside.o')
        outside.write_bytes(b'fixture')
        self.addCleanup(outside.unlink)
        self.assertTrue(outside.is_file() and not outside.is_symlink())
        self.rejected_before_compiler('outside', [outside] + items[1:],
                                      'Object outside current build/missing/unsafe')
        items[0].unlink()
        items[0].symlink_to(outside)
        self.assertTrue(items[0].is_symlink())
        self.rejected_before_compiler('symlink', items, 'Unsafe native inventory path')
        self.assertFalse((self.root / 'out').exists())

if __name__ == '__main__':
    unittest.main()
