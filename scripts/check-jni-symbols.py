#!/usr/bin/env python3
"""Compare compiled Java native declarations/descriptors with real NDK symbols.
Accepts an object or linked DSO; never loads JNI or writes package reports.
"""
import os
from pathlib import Path
import re
import subprocess
import sys

CLASS = 'org.llmasr.minimal.asr.JniNativeTranscription'
MELO_CLASS = 'org.llmasr.minimal.tts.JniMeloSynthesis'
MELO = {'generateNative': '([B[BIZLjava/util/function/BooleanSupplier;)[S'}
STRING = 'Ljava/lang/String;'
LISTENER = 'Lorg/llmasr/minimal/asr/InferencePhaseListener;'
EXPECTED = {
    'prepareNative': '(' + STRING * 2 + LISTENER + ')D',
    'releaseNative': '()V',
    'prepareBackendNative': '(' + STRING * 2 + 'I' + LISTENER + ')D',
    'executionReportNative': '()[B',
    'enginePoisonedNative': '()Z',
    'transcribe': '(' + STRING * 4 + ')[B',
    'transcribeWithListener': '(' + STRING * 4 + LISTENER + ')[B',
    'transcribeWithContext': '(' + STRING * 5 + LISTENER + ')[B',
    'observeSileroNative': '([B[BLorg/llmasr/minimal/audio/RecordingControl;)I',
    'openSileroNative': '([B' + STRING * 2 + 'I)J',
    'stepSileroNative': '(J[SI)F',
    'closeSileroNative': '(J)V',
}

def declarations(text, expected=EXPECTED):
    result = {}
    returns = {'byte[]': '[B', 'short[]': '[S', 'double': 'D', 'void': 'V', 'boolean': 'Z', 'int': 'I', 'long': 'J', 'float': 'F'}
    # Kotlin @JvmStatic external emits ACC_FINAL in addition to STATIC/NATIVE.
    # Accept only that non-ABI flag, and only for the exact Melo owner policy.
    prefix = r'private static (?:final )?native ' if expected == MELO else r'private static native '
    for returned, method, descriptor in re.findall(
            prefix + r'(byte\[\]|short\[\]|double|void|boolean|int|long|float) (\w+)\([^\n]*\)(?: throws java\.io\.IOException)?;\s+descriptor: (\S+)', text):
        if method in result:
            raise AssertionError('overloaded/duplicate native method')
        if not descriptor.endswith(')' + returns[returned]):
            raise AssertionError('native return descriptor differs')
        result[method] = descriptor
    if text.count(' native ') != len(result):
        raise AssertionError('unexpected native declaration shape')
    if result != expected:
        raise AssertionError('Java native ABI differs: ' + str(result))
    return result

def check_symbols(methods, text, *, owner=CLASS, extra=None):
    actual = {line.split()[-1] for line in text.splitlines() if line.split() and line.split()[-1].startswith('Java_')}
    expected = {'Java_' + owner.replace('.', '_') + '_' + method for method in methods}
    if extra is not None:
        expected.update('Java_' + MELO_CLASS.replace('.', '_') + '_' + method for method in extra)
    if actual != expected:
        raise AssertionError('JNI exported names differ: ' + str(actual ^ expected))


def main():
    args = list(sys.argv[1:])
    mode = args.pop() if len(args) == 3 else '--asr-only'
    if mode not in {'--asr-only', '--melo-only', '--combined'}:
        raise AssertionError('unexpected JNI scope')
    classes, binary = map(Path, args)
    expected_owners = {CLASS: EXPECTED, MELO_CLASS: MELO} if mode == '--combined' else (
        {MELO_CLASS: MELO} if mode == '--melo-only' else {CLASS: EXPECTED})
    # Inspect every compiled production class, not a handwritten Java symbol list.
    native_classes = {}
    for path in sorted(classes.rglob('*.class')):
        name = '.'.join(path.relative_to(classes).with_suffix('').parts)
        text = subprocess.check_output(['javap', '-p', '-s', '-classpath', str(classes), name], text=True, timeout=30)
        if ' native ' in text:
            if name not in expected_owners:
                raise AssertionError('unexpected/missing native owner: ' + name)
            native_classes[name] = declarations(text, expected_owners[name])
            print(text, end='')
    if native_classes.keys() != expected_owners.keys():
        raise AssertionError('unexpected/missing native owner: ' + str(native_classes.keys()))
    nm = Path(os.environ['ANDROID_NDK_ROOT']) / 'toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm'
    args = [str(nm), '--defined-only', '--extern-only']
    if binary.suffix == '.so': args.append('--dynamic')
    text = subprocess.check_output(args + [str(binary)], text=True, timeout=30)
    if mode == '--melo-only':
        check_symbols(native_classes[MELO_CLASS], text, owner=MELO_CLASS)
    else:
        check_symbols(native_classes[CLASS], text, extra=native_classes.get(MELO_CLASS))
    print('\n'.join(line for line in text.splitlines() if 'Java_' in line))
    print('PASS compiled Java native descriptors / actual JNI symbols:', binary)

if __name__ == '__main__':
    main()
