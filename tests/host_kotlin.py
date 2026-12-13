"""Opt in one owned host compile to C1, without changing the JNI compiler wrapper."""
import hashlib
import json
import os
from pathlib import Path
import shlex
import shutil

ROOT = Path(__file__).resolve().parents[1]
WRAPPER = ROOT / 'scripts/compile-jvm-sources.sh'


def c1_compiler(directory, tools):
    """Prepare once per fresh suite. Only its compile argv gets the private PATH."""
    compiler = (Path(os.environ['KOTLIN_HOME']) / 'bin/kotlinc').resolve(strict=True)
    recorded = tools['kotlinc']
    if (not compiler.is_relative_to('/nix/store') or str(compiler) != recorded['resolved']
            or Path(shutil.which('kotlinc') or '').resolve() != compiler
            or hashlib.sha256(compiler.read_bytes()).hexdigest() != recorded['sha256']):
        raise ValueError('host kotlinc does not match the recorded Nix tool')
    private = directory.resolve() / 'host-compiler-bin'
    if ':' in str(private):
        raise ValueError('invalid host compiler PATH entry')
    private.mkdir(mode=0o700)
    shim = private / 'kotlinc'
    with shim.open('x') as stream:
        stream.write('#!/bin/sh\nexec ' + shlex.quote(str(compiler)) + ' -J-XX:TieredStopAtLevel=1 "$@"\n')
    shim.chmod(0o500)
    if not os.access(shim, os.X_OK):
        raise ValueError('host compiler shim is not executable')
    with (directory / 'host-compiler.json').open('x') as stream:
        json.dump({str(path): hashlib.sha256(path.read_bytes()).hexdigest()
                   for path in (Path(__file__), WRAPPER, compiler, shim)}, stream, indent=2)
    # Keep the inherited PATH out of the argv ledger. No shell interpolation of user paths.
    return ['bash', '-c', 'export PATH="$1:$PATH"; shift; exec "$@"', 'host-c1',
            str(private), 'bash', str(WRAPPER)]
