#!/usr/bin/env python3
"""Offline prepared-input entry. Run with pinned Python -I -B -S."""
import argparse
import ast
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import sys
import types

HERE=Path(__file__).absolute().parent
HELPERS=('runner.py','admission.py','check_package.py','package_steps.py')
PAYLOAD=('AndroidManifest.xml','ProbeActivity.java','FixedModel.java','ProbeResult.java',
         'FixedModelTest.java','ProbeResultTest.java','probe_jni.c','NOTICE.txt','TRIAL-REVIEW.md','sign_ephemeral.py')
PINNED=('build.py',*HELPERS,*PAYLOAD,'input-pins.json','license-status.json')
EXTRA=('source-lock.json','README.md','LICENSE-CLOSURE.md','test_preflight.py')
PYTHON='/nix/store/bszqvgwpxb1gq1xpx8s6qv92wgb9dqli-python3-3.12.14/bin/python3.12'


def require(ok, error):
    if not ok:
        raise RuntimeError(error)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def validate_json(raw):
    def unique(rows):
        result={}
        for k,v in rows:
            require(k not in result,'duplicate JSON key '+k)
            result[k]=v
        return result
    return json.loads(raw,object_pairs_hook=unique)


def safe_path(path):
    require(path.is_absolute() and path.resolve()==path,'unsafe/symlink path '+str(path))
    return path


def read_regular(path, limit):
    safe_path(path)
    fd=os.open(path,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK)
    with os.fdopen(fd,'rb') as src:
        meta=os.fstat(src.fileno())
        require(stat.S_ISREG(meta.st_mode) and meta.st_size<=limit,'not bounded regular input '+str(path))
        data=src.read(limit+1)
        require(len(data)==meta.st_size and len(data)<=limit,'input size changed '+str(path))
    return data


def freeze_sources():
    safe_path(HERE)
    require({p.name for p in HERE.iterdir()}==set(PINNED+EXTRA),'unexpected source entries (including bytecode/cache)')
    lock_raw=read_regular(HERE/'source-lock.json',32768)
    expected=validate_json(lock_raw)
    require(set(expected)==set(PINNED),'source lock allowlist mismatch')
    blobs={n:read_regular(HERE/n,262144) for n in PINNED+EXTRA}
    require(blobs['source-lock.json']==lock_raw,'source lock changed during freeze')
    rows={n:digest(b) for n,b in blobs.items()}
    require(all(rows[n]==d for n,d in expected.items()),'owned source SHA mismatch')
    return blobs,rows


def module(name, filename, blobs, bindings):
    # No importlib, no cache lookup. Compile the exact frozen bytes. Helpers
    # may import isolated stdlib only; local binding dependencies are explicit.
    vm=types.ModuleType(name)
    vm.__dict__.update(__file__=str(HERE/filename), **bindings)
    tree=ast.parse(blobs[filename],filename)
    for node in ast.walk(tree):
        if isinstance(node,ast.Import):
            require(all(x.name.partition('.')[0] in sys.stdlib_module_names for x in node.names), 'non-stdlib helper import')
        elif isinstance(node,ast.ImportFrom):
            require(not node.level and node.module.partition('.')[0] in sys.stdlib_module_names,'non-stdlib helper import')
    exec(compile(blobs[filename],str(HERE/filename),'exec',dont_inherit=True),vm.__dict__)
    return vm


SHARED_LEASE=(2052,28855751)


def check_lease(path,fd,identity):
    safe_path(path)
    current=path.lstat()
    opened=os.fstat(fd)
    for meta in (current,opened):
        require(stat.S_ISREG(meta.st_mode) and (meta.st_dev,meta.st_ino)==identity,
                'wrong or replaced lease device/inode')


def lock_open(path,identity):
    import fcntl
    safe_path(path)
    fd=os.open(path,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK)
    try:
        check_lease(path,fd,identity)
        try: fcntl.flock(fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError as e: raise RuntimeError('heavy lease busy (nonpreemptive)') from e
        check_lease(path,fd,identity)
        return fd
    except BaseException:
        os.close(fd)
        raise


def write(path, item):
    with path.open('x',encoding='utf-8') as out:
        json.dump(item,out,indent=2,sort_keys=True,ensure_ascii=False)
        out.write('\n')


def execute(opts,root,blobs,rows,routes,session,result):
    p=module('owned_admission','admission.py',blobs,{'read_regular':read_regular,'sha_bytes':digest,
             'validate_json':validate_json,'require':require,'HERE':HERE,'root':root,'write':write})
    git_pin=validate_json(blobs['input-pins.json'])['git']
    identity=p.source_identity(session,git_pin,rows,'before')
    result['source']=identity
    evidence,ns,(approval,notices,jni)=p.admit(routes,blobs,session)
    result.update(input=evidence,license=approval,reviewed_jni=jni)
    c=module('owned_check','check_package.py',blobs,{'i':p})
    c.check_source_manifest(blobs['AndroidManifest.xml'])
    result['cpu_elf']=c.sealed_native_contract(session,ns)
    if opts.mode=='build':
        steps=module('owned_steps','package_steps.py',blobs,{'i':p,'c':c})
        outputs,classes=steps.build_reviewed_native(session,ns,jni)
        result['rebuilt_outputs']=outputs
        result['rebuilt_native']=c.native_contract(session,ns,label_prefix='rebuilt-')
        require(result['rebuilt_native']==jni['native'],'rebuilt native contract differs from reviewed JNI')
        steps.build_dex(session,ns,classes)
        steps.prepare_apk(session,ns,notices,approval['assets'])
        result['apk']=c.verify(session,ns,approval['assets'])
        require(result['apk']['native']==jni['native'],'signed native contract differs from reviewed JNI')
    else:
        steps=module('owned_steps','package_steps.py',blobs,{'i':p,'c':c})
        steps.verify_host_java(session,ns)
    require(freeze_sources()[1]==rows and p.source_identity(session,git_pin,rows,'after')==identity,
            'source/Git changed during operation')
    session.check()


def main():
    require(sys.flags.isolated and sys.flags.no_site and sys.dont_write_bytecode and sys.executable==PYTHON,
            'use the pinned Python with -I -B -S')
    require(digest(read_regular(Path(PYTHON),64*1024**2))=='685ff4dd9edb367c3308c178af624e7f681604cf0152d5ae424bb4fba07972b6',
            'pinned Python SHA mismatch')
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('mode',choices=['preflight','build'])
    ap.add_argument('--inputs',type=Path,required=True,help='absolute explicit prepared input route JSON')
    ap.add_argument('--lease',type=Path,required=True,help='absolute existing shared heavy lease path (inode28855751)')
    ap.add_argument('--out',type=Path,required=True,help='absolute fresh isolated output below repo .work')
    opts=ap.parse_args()
    root=HERE.parents[1]
    out=safe_path(opts.out)
    work=root/'.work'
    require(out.parent.is_dir() and out.is_relative_to(work) and re.fullmatch(r'[A-Za-z0-9_-]+',out.name),
            'output must be fresh under existing isolated .work parent')
    first=out.relative_to(work).parts[0]
    require(first in ('pa1-vad-apk-adopt','pa1-vad-apk-boundary','pa1-vad-apk-cpu-preflight','pa1-vad-apk-trial-prep') or re.fullmatch(r'silero-vad-apk-[A-Za-z0-9_-]+',first),
            'output is outside the experiment namespace')
    # Route JSON is data only. No local import (even owned helpers) before lease.
    blobs,rows=freeze_sources()
    require(opts.lease==root/'.work/coordination/android-heavy.lock','noncanonical shared lease path')
    route_raw=read_regular(opts.inputs,65536)
    routes=validate_json(route_raw)
    # Block asynchronous unwinding through fd acquisition itself. The runner
    # has a cooperative handler; restore delivery after it takes over.
    import signal
    block={signal.SIGINT,signal.SIGTERM}
    mask=signal.pthread_sigmask(signal.SIG_BLOCK,block)
    fd=None
    session=None
    primary=None
    result={'status':'FAIL','mode':opts.mode,'source_bytes_sha256':rows,'input_route_sha256':digest(route_raw),
            'lease_released':False,'commands':[]}
    created=False
    try:
        fd=lock_open(opts.lease,SHARED_LEASE)
        out.mkdir(mode=0o700)
        created=True
        result['lease']={'path':str(opts.lease),'device':SHARED_LEASE[0],'inode':SHARED_LEASE[1]}
        runner=module('owned_runner','runner.py',blobs,{'check':require,'sha':lambda p:digest(p.read_bytes()),
                     'write':write,'BWRAP':Path(validate_json(blobs['input-pins.json'])['tools']['bwrap']['path'])})
        with runner.Session(out) as session:
            try:
                signal.pthread_sigmask(signal.SIG_SETMASK,mask)
                result['commands']=session.commands
                execute(opts,root,blobs,rows,routes,session,result)
                check_lease(opts.lease,fd,SHARED_LEASE)
                session.check()  # final success decision, including custody
                result['status']='PASS-preflight-only' if opts.mode=='preflight' else 'PASS-static-APK-candidate'
            finally:
                # With handlers still installed, mask the final receipt/lock
                # teardown; no asynchronous unwind between reap and unlock.
                signal.pthread_sigmask(signal.SIG_BLOCK,block)
    except BaseException as e:
        primary=e
        result['failure']=str(e)
        result['failure_notes']=getattr(e,'__notes__',[])
        raise
    finally:
        if fd is not None:
            os.close(fd)
            result['lease_released']=True
        result['owned_groups_terminal']=all(
            row['pid'] is None or (row['reaped'] and row['process_group_gone']) for row in result['commands'])
        try:
            if created:
                result['receipt_kind']='current run only; not license/APK approval or device evidence'
                write(out/'receipt.json',result)
        except Exception as e:
            if primary is None: raise
            primary.add_note('could not write receipt: '+str(e))
        finally:
            signal.pthread_sigmask(signal.SIG_SETMASK,mask)
    print(result['status'],flush=True)


if __name__=='__main__':
    try: main()
    except (Exception,KeyboardInterrupt) as exc:
        print('FAIL',exc,file=sys.stderr)
        sys.exit(2)
