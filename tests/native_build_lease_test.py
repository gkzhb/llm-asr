#!/usr/bin/env python3
"""Real header Kotlin replay/ancestor-death and native verifier lease competition.

No model, vendor WAV, signer or complete native build. SIGSTOP controls a real
Kotlin JVM after it starts; its validated inherited FD must keep the generation
safe even after the header CLI dies. Bounded waits are test synchronization.
"""
import argparse
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT/'scripts'))
import native_build_lease as L
import melo_kotlin_compilation as M


def need(ok, message):
    if not ok: raise AssertionError(message)


def children(pid):
    try: return [int(p) for p in Path('/proc/'+str(pid)+'/task/'+str(pid)+'/children').read_text().split()]
    except FileNotFoundError: return []


def compiler_child(pid):
    pending = children(pid)
    for child in pending:
        try: cmd = Path('/proc/'+str(child)+'/cmdline').read_bytes()
        except FileNotFoundError: continue
        if b'org.jetbrains.kotlin' in cmd and b'java' in cmd: return child
        pending.extend(children(child))
    return None


def suite(out):
    out.mkdir(parents=True)
    build = out/'native'
    build.mkdir()
    lock = build/'.artifact-build.lock'
    inputs = [ROOT/'scripts'/p for p in ('native_build_lease.py','melo_kotlin_compilation.py',
        'generate-melo-jni-header.py','verify-native-artifact.py','verify-gradle-apk.py','build-native-artifact.sh')]
    (out/'inputs.json').write_text(json.dumps({str(p):M.sha(p) for p in inputs+[Path(__file__).resolve(),M.SOURCE]},indent=2)+'\n')
    flags = ['-O'] if not __debug__ else []
    with L.lease(build) as fd:
        M.prepare_build(build, fd); M.produce(build, fd)
        # Passing another unowned FD for the same inode is not lock authority.
        fake = os.open(lock, os.O_RDWR)
        try:
            try: L.require(build, fake)
            except ValueError as error: need('actual original exclusive' in str(error),'fake FD wrong diagnostic')
            else: raise AssertionError('fake unowned same-inode FD accepted')
        finally: os.close(fake)
        # Actual standalone CLI must wait, not read a disappearing generation.
        verifier = subprocess.Popen([sys.executable,*flags,'-B',str(ROOT/'scripts/verify-native-artifact.py'),
            '--build',str(build),'--sources',str(out/'absent-sources')], stdout=subprocess.PIPE,stderr=subprocess.PIPE)
        try:
            deadline=time.monotonic()+5
            waiting=False
            while time.monotonic()<deadline:
                if verifier.poll() is not None: break
                try: waiting='locks_lock_inode_wait' in Path('/proc/'+str(verifier.pid)+'/wchan').read_text()
                except FileNotFoundError: break
                if waiting: break
                time.sleep(.01)
            need(waiting,'actual standalone verifier did not block on original generation lease')
            need((build/'melo-kotlin-compilation/compilation.json').exists(),'standalone reader altered generation')
        except BaseException:
            verifier.kill();verifier.wait();raise
    # Once the original writer releases, CLI reaches its unchanged source gate.
    stdout,stderr=verifier.communicate(timeout=20)
    need(verifier.returncode==1 and b'absent-sources' in stderr,'standalone verifier did not resume into source gate')
    (out/'standalone.stderr').write_bytes(stderr)

    header=build/'jni-check/headers/org_llmasr_minimal_tts_JniMeloSynthesis.h'
    header.parent.mkdir(parents=True,exist_ok=True)
    argv=[sys.executable,*flags,'-B',str(ROOT/'scripts/generate-melo-jni-header.py'),
        '--classes',str(build/'jni-check/classes'),'--source',str(M.SOURCE),'--header',str(header),
        '--compilation',str(build/'melo-kotlin-compilation/compilation.json')]
    # Normal standalone header uses the same lease/replay, then releases it.
    normal=subprocess.run(argv,capture_output=True,timeout=150)
    need(normal.returncode==0,'normal real header replay failed: '+normal.stderr.decode())
    expected=hashlib.sha256(header.read_bytes()).hexdigest()
    replay=subprocess.Popen(argv,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
    compiler=None
    try:
        deadline=time.monotonic()+20
        while time.monotonic()<deadline and replay.poll() is None:
            compiler=compiler_child(replay.pid)
            if compiler: break
            time.sleep(.005)
        need(compiler is not None,'real header replay Kotlin JVM not observed')
        os.kill(compiler,signal.SIGSTOP)
        # The actual Java compiler inherited the verified same-inode lock.
        info=[p.read_text() for p in Path('/proc/'+str(compiler)+'/fdinfo').iterdir()]
        need(any('FLOCK' in x and 'WRITE' in x for x in info),'real Kotlin compiler did not inherit original lease')
        generation=(build/'melo-kotlin-compilation/compilation.json').read_bytes()
        replay.kill(); replay.wait(timeout=10)
        contender=os.open(lock,os.O_RDWR)
        try:
            try: fcntl.flock(contender,fcntl.LOCK_EX|fcntl.LOCK_NB)
            except BlockingIOError: pass
            else: raise AssertionError('ancestor exit released live header compiler generation')
            denied=subprocess.run([sys.executable,*flags,'-B',str(ROOT/'scripts/melo_kotlin_compilation.py'),
                '--build',str(build),'--lock-fd',str(contender),'--prepare-only'],pass_fds=(contender,),capture_output=True,timeout=15)
            need(denied.returncode==1 and b'actual original exclusive native build lock required' in denied.stderr,
                 'live header compiler inputs were eligible for archive')
            need((build/'melo-kotlin-compilation/compilation.json').read_bytes()==generation,'old generation changed under live compiler')
            (out/'live-compiler-denied.stderr').write_bytes(denied.stderr)
        finally: os.close(contender)
        os.kill(compiler,signal.SIGCONT)
        deadline=time.monotonic()+150
        while time.monotonic()<deadline:
            check=os.open(lock,os.O_RDWR)
            try:
                try:fcntl.flock(check,fcntl.LOCK_EX|fcntl.LOCK_NB)
                except BlockingIOError: time.sleep(.02);continue
                else:break
            finally:os.close(check)
        else:raise AssertionError('real compiler lease did not release after completion')
        with L.lease(build) as fd:
            archive=M.prepare_build(build,fd)
            need(archive is not None,'old completed evidence not archived')
            M.produce(build,fd)
        restored=subprocess.run(argv,capture_output=True,timeout=150)
        need(restored.returncode==0 and hashlib.sha256(header.read_bytes()).hexdigest()==expected,
             'second generation actual header replay not restored')
    finally:
        if replay.poll() is None:replay.kill();replay.wait()
        if compiler:
            try:os.kill(compiler,signal.SIGCONT)
            except ProcessLookupError:pass
    (out/'result.json').write_text(json.dumps({'schema':1,'ordinary':__debug__,
        'standalone_verifier_actual_lock_wait':True,'real_header_replay_compiler':compiler,
        'ancestor_exit_reader_retains_generation':True,'normal_second_compile_and_header':True,
        'header_sha256':expected},indent=2)+'\n')
    print('PASS actual standalone verifier serialized; real header Kotlin JVM inherited lease across ancestor exit; archive denied then second generation restored')


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--evidence-dir',type=Path,required=True)
    suite(p.parse_args().evidence_dir.absolute())
