"""Canonical Kotlin JNI header checker negatives; real Kotlin/NDK compile is separate."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('melo_header', ROOT / 'scripts/generate-melo-jni-header.py')
GEN = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GEN)
DECL = ('private static final native short[] generateNative(byte[], byte[], int, boolean, java.util.function.BooleanSupplier) '
        'throws java.io.IOException;\n descriptor: ' + GEN.DESCRIPTOR)


class KotlinJniHeaderTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='melo-kotlin-jni-')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.classes = self.root / 'classes'
        self.owner = self.classes / (GEN.OWNER.replace('.', '/') + '.class')
        self.owner.parent.mkdir(parents=True)
        self.owner.write_bytes(bytes.fromhex('cafebabe00000034'))
        self.source = ROOT / 'android/app/src/org/llmasr/minimal/tts/JniMeloSynthesis.kt'
        self.header = self.root / 'headers/melo.h'

    def invoke(self, dump=DECL):
        def javap(argv, **kwargs):
            self.assertEqual(kwargs.get('timeout'), 30)
            return dump
        with patch.object(GEN.subprocess, 'check_output', side_effect=javap):
            GEN.generate(self.classes, self.source, self.header)

    def test_canonical_source_class_header_binding(self):
        self.invoke()
        self.assertEqual(self.header.read_text(), GEN.HEADER)
        receipt = json.loads(self.header.with_suffix('.json').read_text())
        self.assertEqual(receipt['declarations'], {'generateNative': GEN.DESCRIPTOR})
        self.assertEqual(receipt['owner'], GEN.OWNER)
        self.assertEqual(len(receipt['classes']), 1)

    def test_wrong_static_owner_or_descriptor_never_writes_header(self):
        for dump, diagnostic in [
                (DECL.replace('private static final', 'private final'), 'unexpected native declaration shape'),
                (DECL.replace('private static', 'public static'), 'unexpected native declaration shape'),
                (DECL.replace(')[S', ')[B'), 'native return descriptor differs'),
                (DECL.replace('([B[BIZ', '([B[BZ'), 'Java native ABI differs'),
                (DECL.replace('([B[BIZ', '([B[BI'), 'Java native ABI differs'),
                (DECL.replace('Ljava/util/function/BooleanSupplier;', 'Ljava/lang/Object;'), 'Java native ABI differs'),
                ('public class Plain {}', 'missing Kotlin static JNI declaration')]:
            with self.subTest(dump=dump):
                with self.assertRaisesRegex((AssertionError, ValueError), diagnostic): self.invoke(dump)
                self.assertFalse(self.header.exists())

    def test_companion_cannot_own_a_second_native(self):
        companion = self.owner.with_name('JniMeloSynthesis$Companion.class')
        companion.write_bytes(self.owner.read_bytes())
        with self.assertRaisesRegex(ValueError, 'unexpected Kotlin JNI owner'): self.invoke()
        self.assertFalse(self.header.exists())

    def test_java8_classfile_required(self):
        self.owner.write_bytes(bytes.fromhex('cafebabe0000003d'))
        with self.assertRaisesRegex(ValueError, 'target Java 8'): self.invoke()
        self.assertFalse(self.header.exists())


if __name__ == '__main__':
    unittest.main()
