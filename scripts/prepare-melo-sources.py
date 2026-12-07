#!/usr/bin/env python3
"""Offline preparation for the minimal, quiet MeloTTS text frontend."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / 'native/tts/source-lock.json'
FST = 'openfst-sherpa-onnx-2024-06-19'
KALDI = 'kaldifst-1.7.11'
JIEBA = 'cppjieba-sherpa-onnx-2024-04-19'
PROFILES = {
    FST: (('src/include/fst/', 'src/lib/'), ('COPYING', 'AUTHORS')),
    KALDI: (('kaldifst/csrc/',), ('LICENSE',)),
    JIEBA: (('include/cppjieba/', 'deps/limonp/include/limonp/'), ('LICENSE', 'deps/limonp/LICENSE')),
}
FATAL_COUNTS = {'melo-tts-lexicon.cc': 3, 'symbol-table.cc': 2, 'text-utils.cc': 0, 'file-utils.cc': 2, 'lexicon.cc': 2}
spec = importlib.util.spec_from_file_location('native_sources', ROOT / 'scripts/prepare-native-sources.py')
source_gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(source_gate)


def source_lock():
    lock = json.loads(LOCK.read_text())
    native = json.loads((ROOT / 'native/source-lock.json').read_text())
    if (lock['schema'] != 1 or lock['mnn_revision'] != native['mnn_revision'] or
            len(lock['tree_sha256']) != 64 or lock['archives'].keys() != PROFILES.keys() or
            lock['sherpa_files'].keys() != FATAL_COUNTS.keys()):
        raise ValueError('MeloTTS source lock drift')
    return lock


def extract(cache, out, name, expected):
    path = cache / (name + '.tar.gz')
    source_gate.safe_path(path)
    if not path.is_file() or path.stat().st_size != expected['bytes'] or source_gate.sha(path) != expected['sha256']:
        raise ValueError('MeloTTS source archive mismatch: ' + name)
    prefixes, licenses = PROFILES[name]
    total = 0
    seen = set()
    with tarfile.open(path) as archive:
        for member in archive:
            parts = member.name.split('/')
            if parts[0] != name or any(part in ('', '.', '..') for part in parts):
                raise ValueError('Unexpected MeloTTS archive path')
            relative = '/'.join(parts[1:])
            file = Path(relative)
            allowed = relative in licenses or (relative.startswith(prefixes) and file.suffix in {'.h', '.cc', '.hpp'}
                                                and '-test.' not in relative)
            if not allowed or member.isdir():
                continue
            total += member.size
            if relative in seen or not member.isfile() or not 0 <= member.size <= 2_000_000 or total > 20_000_000:
                raise ValueError('Unsupported MeloTTS source archive member')
            seen.add(relative)
            destination = out / name / file
            destination.parent.mkdir(parents=True, exist_ok=True)
            with archive.extractfile(member) as fi, destination.open('xb') as fo:
                shutil.copyfileobj(fi, fo)
    if set(licenses) - seen:
        raise ValueError('MeloTTS dependency license missing')


def verified(path, digest):
    source_gate.safe_path(path)
    original = path.read_bytes()
    if hashlib.sha256(original).hexdigest() != digest:
        raise ValueError('MeloTTS source drift: ' + path.name)
    return original.decode()


def replace_once(source, old, new):
    if source.count(old) != 1:
        raise ValueError('MeloTTS patch context drift')
    return source.replace(old, new)


def adapt_sherpa(prepared, out, digests):
    base = prepared / 'mnn/apps/frameworks/sherpa-mnn'
    source = base / 'sherpa-mnn/csrc'
    target = out / 'sherpa-mnn/csrc'
    target.mkdir(parents=True)
    for note in ('LICENSE', 'NOTICE'):
        shutil.copyfile(base / note, target.parent / note)
    for path in sorted(source.iterdir()):
        if path.is_file() and path.suffix in {'.h', '.hpp'}:
            source_gate.safe_path(path)
            shutil.copyfile(path, target / path.name)
    for file, count in FATAL_COUNTS.items():
        text = verified(source / file, digests[file])
        if text.count('exit(-1);') != count:
            raise ValueError('MeloTTS fatal path drift: ' + file)
        text = text.replace('exit(-1);', 'throw std::runtime_error("MeloTTS frontend rejected an input");')
        if file == 'melo-tts-lexicon.cc':
            text = replace_once(text, '    if (jieba_) {',
                                '    if (debug_) throw std::logic_error("MeloTTS debugging disabled");\n    if (jieba_) {')
        if file == 'file-utils.cc':
            # Historical AAssetManager overload is compiled on Android but is
            # not used by MeloTTS. Keep its ABI for discarded vendor templates
            # without retaining an Android log or an alternate asset loader.
            start = text.index('std::vector<char> ReadFile(AAssetManager *mgr,')
            end = text.index('\n#endif', start)
            text = text[:start] + ('std::vector<char> ReadFile(AAssetManager *, const std::string &) {\n'
                                   '  throw std::runtime_error("MeloTTS requires verified private files");\n}\n') + text[end:]
        text = text.replace('SHERPA_ONNX_LOGE(', 'MeloDiscard(')
        (target / file).write_text('#include <stdexcept>\n'
                                  'namespace { template<class... T> void MeloDiscard(T&&...) noexcept {} }\n' + text)


def adapt_jieba(out):
    log = out / JIEBA / 'deps/limonp/include/limonp/Logging.hpp'
    text = verified(log, 'ffcd2fba22aeb638ba77ab0c4fd4efa0b1cba33bad3e948edb5c7039f52e983f')
    text = replace_once(text, '#include <sstream>', '#include <sstream>\n#include <stdexcept>')
    text = replace_once(text, '#define XCHECK(exp) if(!(exp)) XLOG(FATAL) << "exp: ["#exp << "] false. "',
                        '''inline bool MeloRequire(bool ok) {
  if (!ok) throw std::runtime_error("MeloTTS dictionary validation failed");
  return false;
}
#define XCHECK(exp) if(MeloRequire(static_cast<bool>(exp))) XLOG(ERROR)''')
    start = text.index('  ~Logger() {')
    end = text.index('\n  std::ostream& Stream()', start)
    log.write_text(text[:start] + '  ~Logger() = default;\n' + text[end:])


def adapt_fst(out):
    lib = out / FST / 'src/lib'
    log = out / FST / 'src/include/fst/log.h'
    text = verified(log, '2a0a311bb519cffca42ecf7e1906652ffd72fb170536d7576ae31ce1b10da06c')
    text = replace_once(text, '#include <string>', '#include <string>\n#include <sstream>\n#include <stdexcept>\n#include <exception>')
    start = text.index('  LogMessage(')
    end = text.index('\n};', start)
    log.write_text(text[:start] + '''  LogMessage(const string &type) : fatal_(type == "FATAL") {
    if (fatal_ && std::uncaught_exceptions() == 0)
      throw std::runtime_error("MeloTTS FST contract failed");
  }
  std::ostream &stream() { return sink_; }

 private:
  bool fatal_;
  std::ostringstream sink_;''' + text[end:])
    for file, digest, count, failure in [
        ('compat.cc', '88f31c5a6c1db3d9340d1dd5196b37a3f375022fbd3e31290274ebbebbf15c73', 1, 'std::bad_alloc()'),
        ('flags.cc', '468f15298fb8264c9d551514c5d93f6bad42b541689b6c9cd6d51b3a354c2818', 2, 'std::logic_error("OpenFST CLI is disabled")'),
    ]:
        path = lib / file
        text = verified(path, digest)
        if text.count('exit(1);') != count:
            raise ValueError('MeloTTS FST CLI exit drift')
        path.write_text('#include <stdexcept>\n#include <new>\n' + text.replace('exit(1);', 'throw ' + failure + ';'))


def prepare(cache, prepared, output):
    for path in (cache, prepared, output):
        source_gate.safe_path(path)
    if output.exists() or not output.parent.is_dir():
        raise ValueError('MeloTTS source output must be fresh')
    lock = source_lock()
    source_gate.validate(prepared)
    with tempfile.TemporaryDirectory(prefix='.melo-prepare-', dir=output.parent) as temp:
        out = Path(temp) / 'sources'
        out.mkdir()
        for name in PROFILES:
            extract(cache, out, name, lock['archives'][name])
        adapt_sherpa(prepared, out, lock['sherpa_files'])
        adapt_jieba(out)
        adapt_fst(out)
        tree = source_gate.inventory(out)
        digest = source_gate.tree_sha(tree)
        if digest != lock['tree_sha256']:
            raise ValueError('MeloTTS prepared tree differs from reviewed source fingerprint')
        report = {'schema': 1, 'lock_sha256': source_gate.sha(LOCK), 'tree_sha256': digest, 'files': tree}
        (out / 'melo-sources.json').write_text(json.dumps(report, indent=2, sort_keys=True) + '\n')
        if output.exists():
            raise ValueError('MeloTTS source output already exists')
        out.rename(output)
    return report


def validate(prepared):
    source_gate.safe_path(prepared)
    source_gate.safe_path(prepared / 'melo-sources.json')
    report = json.loads((prepared / 'melo-sources.json').read_text())
    actual = source_gate.inventory(prepared)
    del actual['melo-sources.json']
    expected_tree = source_lock()['tree_sha256']
    if (report.get('schema') != 1 or report.get('lock_sha256') != source_gate.sha(LOCK) or
            report.get('files') != actual or report.get('tree_sha256') != expected_tree or
            source_gate.tree_sha(actual) != expected_tree):
        raise ValueError('MeloTTS prepared tree drift')
    return report


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--cache', type=Path, default=ROOT / '.work/sources')
    p.add_argument('--mnn-sources', type=Path, required=True)
    p.add_argument('--output', type=Path, required=True)
    args = p.parse_args()
    report = prepare(args.cache, args.mnn_sources, args.output)
    print('MeloTTS prepared tree SHA-256:', report['tree_sha256'])
