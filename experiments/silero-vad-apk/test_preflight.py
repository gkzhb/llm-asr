"""Targeted regression harness; only writes an explicit isolated .work test directory."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import time

HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[1]
PY='/nix/store/bszqvgwpxb1gq1xpx8s6qv92wgb9dqli-python3-3.12.14/bin/python3.12'


def require(ok,msg):
    if not ok:
        raise RuntimeError(msg)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def contender_busy(lock):
    fd=os.open(lock,os.O_RDONLY|os.O_NOFOLLOW)
    try:
        try: fcntl.flock(fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError: return True
        return False
    finally: os.close(fd)


def owned_entry():
    entry={'__name__':'owned_entry','__file__':str(HERE/'build.py')}
    exec(compile((HERE/'build.py').read_bytes(),str(HERE/'build.py'),'exec'),entry)
    blobs,_=entry['freeze_sources']()
    return entry,blobs


def runner_fixture(out,lock,case):
    entry,blobs=owned_entry()
    runner=entry['module']('owned_runner','runner.py',blobs,{'check':require,'sha':sha,'write':entry['write'],'BWRAP':None})
    out.mkdir()
    meta=lock.stat()
    fd=entry['lock_open'](lock,(meta.st_dev,meta.st_ino))
    duration=0.2 if case in ('timeout','cleanup') else 10
    snippet='import os,time; print(os.getpid(),flush=True); time.sleep(15)'
    if case=='cleanup':
        drain=runner.Session.drain_group
        remember=runner.Session.remember
        delivered=0
        def observed_signal(self,number,frame):
            nonlocal delivered
            remember(self,number,frame)
            delivered+=1
            ack=out/f'signal-{delivered}.json'
            temp=ack.with_suffix('.tmp')
            entry['write'](temp,{'signal':number})
            temp.rename(ack)
        runner.Session.remember=observed_signal
        def injected(self,child):
            if not (out/'permit-recovery').exists():
                p=out/'first-failure'
                if not p.exists():
                    tmp=out/'first-failure.tmp'; tmp.write_text(str(child.pid)); tmp.rename(p)
                raise OSError('synthetic first cleanup failure')
            return drain(self,child)
        runner.Session.drain_group=injected
    try:
        with runner.Session(out) as s:
            s.run('fixture',[PY,'-I','-B','-S','-c',snippet], duration)
    except (RuntimeError,subprocess.TimeoutExpired) as e:
        terminal=json.loads((out/'fixture.execution.json').read_bytes())
        require(terminal['exit']==-signal.SIGKILL and terminal['reaped'] and
                terminal['process_group_gone'] and not runner.Session.group_present(terminal['pid']),
                'cleanup did not finish before unlock')
        require(contender_busy(lock),'lease already unlocked before terminal')
        if case=='cleanup':
            require(terminal['cleanup_retries']>=1 and terminal['first_cleanup_error']=='synthetic first cleanup failure'
                    and any('recovered cleanup:' in note for note in e.__notes__),'lost primary/cleanup evidence')
        print('FAIL '+str(e)+'; owned child reaped before unlock',flush=True)
        return 2
    finally:
        os.close(fd)
    raise RuntimeError('fixture unexpectedly completed')


def lifecycle(out,lease,case):
    dest=out/('owned-'+case)
    log=out/('owned-'+case+'.log')
    argv=[PY,'-I','-B','-S',str(HERE/'test_preflight.py'),'--owned-fixture',str(dest),str(lease),case]
    started=time.monotonic()
    gated_evidence=None
    with log.open('xb') as f, subprocess.Popen(argv,stdout=f,stderr=subprocess.STDOUT) as sub:
        ticks=Path(f'/proc/{sub.pid}/stat').read_text().split(') ',1)[1].split()[19]
        try:
            if case in ('term','cleanup'):
                ready=dest/('first-failure' if case=='cleanup' else 'fixture.log')
                deadline=time.monotonic()+5
                while not (ready.exists() and ready.read_text().strip().isdigit()):
                    require(time.monotonic()<deadline and sub.poll() is None,'missing lifecycle child readiness')
                    time.sleep(.02)
                if case=='term': os.kill(sub.pid,signal.SIGTERM)
                else:
                    pid=int(ready.read_text())
                    child_ticks=Path(f'/proc/{pid}/stat').read_text().split(') ',1)[1].split()[19]
                    for i in (1,2):
                        os.kill(sub.pid,signal.SIGTERM)
                        seen=dest/f'signal-{i}.json'
                        deadline=time.monotonic()+5
                        while not seen.exists():
                            require(time.monotonic()<deadline and sub.poll() is None,'cooperative signal not acknowledged')
                            time.sleep(.01)
                        require(json.loads(seen.read_bytes())['signal']==signal.SIGTERM,'wrong cooperative signal')
                    require(sub.poll() is None and contender_busy(lease),'cleanup released lock or supervisor exited early')
                    require(not (dest/'fixture.execution.json').exists(),'false terminal during cleanup')
                    gated_evidence={'holder':sub.pid,'child':pid,'start_ticks':child_ticks,
                                    'signals_acknowledged':2,'competitor_busy':True}
        finally:
            if case=='cleanup' and dest.exists(): (dest/'permit-recovery').touch()
        code=sub.wait(timeout=12)
    expected='interrupted by signal 15' if case=='term' else 'timed out'
    require(code==2 and expected in log.read_text() and 'reaped before unlock' in log.read_text(),'wrong lifecycle diagnostic')
    terminal=json.loads((dest/'fixture.execution.json').read_bytes())
    require('post_reap_group_window' not in terminal,'primary failure entered success window')
    require(not contender_busy(lease),'lease not released after terminal')
    print(case,'exit',code,'log_sha256',sha(log),flush=True)
    return {'case':case,'argv':argv,'pid':sub.pid,'start_ticks':ticks,'exit':code,
            'seconds':time.monotonic()-started,'log_sha256':sha(log),
            'failure_window':gated_evidence}


def old_cleanup_fixture(old,out,lock):
    out.mkdir()
    entry={'__name__':'old_entry','__file__':str(old/'build.py')}
    exec(compile((old/'build.py').read_bytes(),str(old/'build.py'),'exec'),entry)
    blobs,_=entry['freeze_sources']()
    runner=entry['module']('old_runner','runner.py',blobs,{'check':require,'sha':sha,'write':entry['write'],'BWRAP':None})
    # Fixture lock substitutes only the identity pin, never uses canonical lock.
    fd=entry['lock_open'](lock,lock.stat().st_ino)
    def failing(self,child):
        (out/'live-child.json').write_text(json.dumps({'pid':child.pid,'start_ticks':self.commands[0]['start_ticks']}))
        raise OSError('synthetic first cleanup failure')
    runner.Session.drain_group=failing
    try:
        with runner.Session(out) as s:
            s.run('fixture',[PY,'-I','-B','-S','-c','import time; time.sleep(6)'],0.15)
    except subprocess.TimeoutExpired:
        require(s.unresolved and contender_busy(lock),'old failure setup mismatch')
        print('RED old unresolved CLI exits without explicit close',flush=True)
        return 2  # intentionally leak this fixture FD until kernel closes it
    finally:
        if not s.unresolved: os.close(fd)
    raise RuntimeError('old fixture unexpectedly completed')


def exercise_old_cleanup(old,out,lock):
    dest=out/'old-cleanup'
    argv=[PY,'-I','-B','-S',str(HERE/'test_preflight.py'),'--old-cleanup-fixture',str(old),str(dest),str(lock)]
    log=out/'old-cleanup.log'
    started=time.monotonic()
    with log.open('xb') as f, subprocess.Popen(argv,stdout=f,stderr=subprocess.STDOUT) as sub:
        ticks=Path(f'/proc/{sub.pid}/stat').read_text().split(') ',1)[1].split()[19]
        sub.wait(timeout=8)
    child=json.loads((dest/'live-child.json').read_bytes())
    pid=child['pid']
    # This subreaper owns only the isolated fixture orphan. Check the stable
    # child relationship, and target its pidfd (not a possibly reused PGID).
    found=os.waitid(os.P_PID,pid,os.WEXITED|os.WNOHANG|os.WNOWAIT)
    try:
        require(found is None,'old RED requires still-live exact child')
        meta=Path(f'/proc/{pid}/stat').read_text().split(') ',1)[1].split()
        require(meta[19]==child['start_ticks'] and int(meta[1])==os.getpid() and meta[0]!='Z','old RED child identity drift')
        require(sub.returncode==2 and 'RED old unresolved CLI' in log.read_text() and
                not contender_busy(lock),'old cleanup RED did not expose premature unlock')
    finally:
        if found is None:
            fd=os.pidfd_open(pid)
            try:
                try: signal.pidfd_send_signal(fd,signal.SIGKILL)
                except ProcessLookupError: pass
            finally: os.close(fd)
        _,status=os.waitpid(pid,0)
    require(os.waitstatus_to_exitcode(status)==-signal.SIGKILL,'old live fixture orphan not rescued and reaped')
    print('old-cleanup exit 2; live child at unlocked lock; test reaped it',flush=True)
    return {'case':'old-cleanup','argv':argv,'pid':sub.pid,'start_ticks':ticks,
            'exit':sub.returncode,'seconds':time.monotonic()-started,
            'log_sha256':sha(log),'live_identity_at_unlock':child,'orphan_reaped':True}


def old_config_red(old,out,helper,marker,git,config_repo):
    code="""import sys
from pathlib import Path
old=Path(sys.argv[1]); root=Path(sys.argv[2]); source=old/'build.py'
vm={'__name__':'old_entry','__file__':str(source)}
exec(compile(source.read_bytes(),str(source),'exec'),vm)
vm['git'](root,'diff','--name-only','--ignore-submodules=none')
if not Path(sys.argv[3]).is_file(): raise RuntimeError('missing expected old fsmonitor side effect')
print('RED old Git diff executed injected fsmonitor sentinel')
raise SystemExit(2)
"""
    env={'LC_ALL':'C','HOME':'/nonexistent','PATH':str(git.parent),'GIT_CONFIG_NOSYSTEM':'1',
         'GIT_CONFIG_SYSTEM':'/dev/null','GIT_CONFIG_GLOBAL':'/dev/null','GIT_OPTIONAL_LOCKS':'0',
         'GIT_OBJECT_DIRECTORY':str(ROOT/'.git/objects'),
         'GIT_CONFIG_COUNT':'1','GIT_CONFIG_KEY_0':'core.fsmonitor','GIT_CONFIG_VALUE_0':str(helper)}
    argv=[PY,'-I','-B','-S','-c',code,str(old),str(config_repo),str(marker)]
    log=out/'old-config-red.log'
    started=time.monotonic()
    with log.open('xb') as f:
        done=subprocess.run(argv,stdout=f,stderr=subprocess.STDOUT,env=env,timeout=15)
    require(done.returncode==2 and marker.read_text()=='sentinel\n' and
            'RED old Git diff executed injected fsmonitor sentinel' in log.read_text(),
            'old config RED missing observed helper behavior: '+log.read_text())
    marker.unlink()
    print('old-config-red exit 2 log_sha256',sha(log),flush=True)
    return {'case':'old-config-red','argv':argv,'exit':done.returncode,'seconds':time.monotonic()-started,
            'log_sha256':sha(log)}


def java_inventory_cases(out):
    entry,blobs=owned_entry()
    p=entry['module']('owned_admission','admission.py',blobs,{'require':require})
    c=entry['module']('owned_check','check_package.py',blobs,{'i':p})
    steps=entry['module']('owned_steps','package_steps.py',blobs,{'i':p,'c':c})
    package=c.PACKAGE.replace('.','/')
    names=['FixedModel','ProbeActivity','ProbeResult']
    folder=out/'class-fixture/classes'/package
    folder.mkdir(parents=True)
    for n in names: (folder/(n+'.class')).touch()
    require(steps.app_class_paths(out/'class-fixture')==['/out/classes/'+package+'/'+n+'.class' for n in names],
            'wrong app class split')
    def dex(names):
        return '\n'.join(f"Class descriptor  : 'L{package}/{n};'" for n in names)+"""
name : 'evaluateFixed'
 type : '(II)I'
 access : PRIVATE STATIC NATIVE
ProbeActivity;.evaluateFixed:(II)I
FixedModel;.verifyAndCopy:
ProbeResult;.isDecision:(I)Z
ProbeResult;.bothRan:(IIJ)Ljava/lang/String;
"""
    require(len(c.dex_contract(dex(names+['ProbeActivity$$ExternalSyntheticLambda0'])))==4,'DEX fixture green failed')
    def red(fn,marker):
        try: fn()
        except RuntimeError as e: require(str(e).startswith(marker),str(e))
        else: raise RuntimeError('inventory mutant accepted: '+marker)
    (folder/'ProbeResult.class').unlink()
    red(lambda:steps.app_class_paths(out/'class-fixture'),'unexpected javac inventory')
    (folder/'ProbeResult.class').touch()
    (folder/'ProbeResultTest.class').touch()
    red(lambda:steps.app_class_paths(out/'class-fixture'),'unexpected javac inventory')
    for wrong in (names[:-1],names+['ProbeResultTest'],names+['FixedModelTest'],names+['ProbeResult']):
        red(lambda:c.dex_contract(dex(wrong)),'unexpected DEX classes')
    red(lambda:c.dex_contract(dex(names).replace('ProbeResult;.bothRan:','Other;.bothRan:')),'DEX behavior/descriptor missing')
    print('PASS production class/DEX checker fixtures: missing helper, host test leakage, duplicate, missing call',flush=True)


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--inputs',type=Path,required=True)
    ap.add_argument('--lease',type=Path,required=True)
    ap.add_argument('--out',type=Path,required=True)
    ap.add_argument('--old-text',type=Path,required=True,help='pre-W2 adopted audited sources for historical red fixtures')
    ap.add_argument('--old-inputs',type=Path,required=True,help='historical T58 explicit route for pre-W2 red fixture')
    a=ap.parse_args()
    require(a.out.resolve()==a.out and a.out.is_relative_to(ROOT/'.work'),'isolated test output required')
    a.out.mkdir(mode=0o700)
    rows=[]
    seed=json.loads(a.inputs.read_bytes())
    manifest=ROOT/'.work/pa1-vad-apk-boundary/old-text-manifest.json'
    require(sha(manifest)=='4b0e8b90b34fe3de4284302d49a94fec47350ea11374db5c538fcdc1beaf3924',
            'wrong pre-W2 fixture manifest')
    audited=json.loads(manifest.read_bytes())
    require(a.old_text.resolve()==a.old_text and set(audited)=={p.name for p in a.old_text.iterdir()} and
            all((a.old_text/n).resolve()==a.old_text/n and sha(a.old_text/n)==r['sha256'] and
                (a.old_text/n).stat().st_size==r['bytes'] and oct((a.old_text/n).stat().st_mode&0o777)==r['mode']
                for n,r in audited.items()),'wrong pre-W2 fixture source')

    def altered(name, action):
        obj=json.loads(json.dumps(seed)); action(obj['files'])
        path=a.out/(name+'.json'); path.write_text(json.dumps(obj)+'\n'); return path

    def case(name,mode,route,exit,marker,env=None,entry=HERE,lease_override=None):
        dest=a.out/name if entry==HERE else entry.parents[1]/'.work/pa1-vad-apk-adopt'/name
        if entry!=HERE: dest.parent.mkdir(parents=True,exist_ok=True)
        selected=lease_override or (a.lease if entry==HERE else entry.parents[1]/'.work/coordination/android-heavy.lock')
        argv=[PY,'-I','-B','-S',str(entry/'build.py'),mode,'--inputs',str(route),
              '--lease',str(selected),'--out',str(dest)]
        log=a.out/(name+'.log'); start=time.monotonic()
        with log.open('xb') as f:
            with subprocess.Popen(argv,stdout=f,stderr=subprocess.STDOUT,env=env) as p:
                ticks=Path(f'/proc/{p.pid}/stat').read_text().split(') ',1)[1].split()[19]
                try: p.wait(timeout=65)
                except subprocess.TimeoutExpired:
                    p.terminate()  # cooperative W2 cleanup retains the lease until terminal
                    raise
        row={'case':name,'argv':argv,'pid':p.pid,'start_ticks':ticks,'exit':p.returncode,
             'seconds':time.monotonic()-start,'log_sha256':sha(log)}
        rows.append(row)
        require(p.returncode==exit and marker in log.read_text(),name+' unexpected '+log.read_text())
        if dest.is_dir():
            r=json.loads((dest/'receipt.json').read_bytes())
            require(r['owned_groups_terminal'] and r['lease_released'],name+' terminal evidence')
            executions={p.name.removesuffix('.execution.json') for p in dest.glob('*.execution.json')}
            if name.startswith(('missing-','wrong-','route-','old-elf','approval-route')):
                require('input' not in r and not (dest/'source-snapshot').exists(),name+' did not stop before staging')
            if exit==0:
                require({'host-model-compile','host-model-verify','host-result-verify','sealed-elf','sealed-exports'}<=executions,
                        'missing actual JVM/ELF preflight')
            require(not any(p.suffix in {'.apk','.dex','.so','.p12','.o'} and 'input-snapshot' not in p.parts
                            for p in dest.rglob('*')),name+' unexpected build')
        print(name,'exit',p.returncode,'log_sha256',row['log_sha256'],flush=True)

    case('missing-role','preflight',altered('missing-role',lambda r:r.pop('model')),2,'roles missing/extra')
    case('missing-file','preflight',altered('missing-file',lambda r:r.update(model=str(a.out/'not-present.mnn'))),2,'missing: model')
    bad=a.out/'wrong-model.mnn'
    bad.write_bytes(bytes(1255144)) # no model loading; exact-length wrong bytes
    case('wrong-sha','preflight',altered('wrong-sha',lambda r:r.update(model=str(bad))),2,'SHA/size mismatch: model')
    old_routes=json.loads(a.old_inputs.read_bytes())['files']
    case('old-elf','preflight',altered('old-elf',lambda r:r.update(elf=old_routes['elf'])),2,'SHA/size mismatch: elf')
    wrong_elf=a.out/'wrong-cpu.so'
    with wrong_elf.open('xb') as fp: fp.truncate(Path(seed['files']['elf']).stat().st_size)
    case('wrong-elf-sha','preflight',altered('wrong-elf-sha',lambda r:r.update(elf=str(wrong_elf))),2,'SHA/size mismatch: elf')
    case('wrong-native-receipt','preflight',altered('wrong-native-receipt',lambda r:r.update(cpu_native_receipt=old_routes['t58_receipt'])),
         2,'SHA/size mismatch: cpu_native_receipt')
    replay=Path(seed['files']['cpu_attribution_receipt']).read_bytes()
    wrong_replay=a.out/'wrong-replay-receipt.json'
    wrong_replay.write_bytes(replay.replace(b'BLOCKED-license',b'PASS   -license'))
    require(wrong_replay.stat().st_size==len(replay) and wrong_replay.read_bytes()!=replay,'wrong replay fixture drift')
    case('wrong-replay','preflight',altered('wrong-replay',lambda r:r.update(cpu_attribution_receipt=str(wrong_replay))),
         2,'SHA/size mismatch: cpu_attribution_receipt')
    case('approval-route','preflight',altered('approval-route',lambda r:r.update(approved_for_apk_packaging=True)),
         2,'roles missing/extra')
    poison=a.out/'poison-cache'; poison.mkdir()
    marker=a.out/'must-not-exist'
    poison_entry=poison/'admission.py'
    poison_entry.write_text(f'from pathlib import Path\nPath({str(marker)!r}).touch()\nraise RuntimeError("cache executed")\n')
    pyc=poison/'admission.pyc'
    import py_compile
    py_compile.compile(str(poison_entry),cfile=str(pyc),doraise=True)
    case('route-pyc','preflight',altered('route-pyc',lambda r:r.update(cpu_native_receipt=str(pyc))),2,'executable cache path refused')
    case('route-extra','preflight',altered('route-extra',lambda r:r.update(helper=str(pyc))),2,'roles missing/extra')
    git_marker=a.out/'git-must-not-run'
    helper_marker=a.out/'helper-must-not-run'
    env=dict(os.environ,PYTHONPATH=str(poison),PYTHONPYCACHEPREFIX=str(poison),PATH=str(poison),
             GIT_CONFIG_COUNT='2',GIT_CONFIG_KEY_0='core.fsmonitor',GIT_CONFIG_VALUE_0=str(poison/'helper'),
             GIT_CONFIG_KEY_1='diff.external',GIT_CONFIG_VALUE_1=str(poison/'helper'),
             GIT_DIR=str(poison),GIT_INDEX_FILE=str(poison/'index'),
             LD_LIBRARY_PATH=str(poison))
    for name,target in [('git',git_marker),('helper',helper_marker)]:
        script=poison/name
        script.write_text(f'#!/bin/sh\nprintf "sentinel\\n" > "{target}"\nexit 91\n')
        script.chmod(0o700)
    old=a.out/'old-shadow/experiments/silero-vad-apk';shutil.copytree(a.old_text,old)
    case('old-path-red','preflight',a.old_inputs,2,'returned non-zero exit status 91',env=env,entry=old)
    require(git_marker.read_text()=='sentinel\n' and not helper_marker.exists(),'old PATH RED did not execute precise sentinel')
    git_marker.unlink()
    git_pin=json.loads((HERE/'input-pins.json').read_bytes())['git']['files']['git']
    real_git=Path(git_pin['path'])
    require(str(real_git.resolve())==git_pin['resolved'] and sha(real_git)==git_pin['sha256'],'fixture Git identity mismatch')
    # Disposable repository, never attach a configured sentinel to product Git.
    config_repo=a.out/'config-fixture'; meta=config_repo/'.git'
    (meta/'refs/heads').mkdir(parents=True)
    (meta/'objects').mkdir()
    for n in ('HEAD','index','refs/heads/main'): shutil.copyfile(ROOT/'.git'/n,meta/n)
    (meta/'config').write_text('[core]\nrepositoryformatversion=0\nbare=false\n')
    rows.append(old_config_red(old,a.out,poison/'helper',helper_marker,real_git,config_repo))
    require(not (meta/'index.lock').exists(),'configuration fixture wrote a lock')
    case('noncanonical-lock','preflight',a.inputs,2,'noncanonical shared lease path',
         lease_override=a.out/'isolated.lock')
    case('positive','preflight',a.inputs,0,'PASS-preflight-only',env=env)
    require(not any(x.exists() for x in (marker,git_marker,helper_marker)),'cache or Git helper ran')
    fd=os.open(a.lease,os.O_RDONLY|os.O_NOFOLLOW)
    try:
        fcntl.flock(fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
        case('busy','preflight',a.inputs,2,'heavy lease busy (nonpreemptive)')
        require(not (a.out/'busy').exists(),'busy must not start output or helper')
    finally: os.close(fd)
    case('after-busy','preflight',a.inputs,0,'PASS-preflight-only')
    # The build path for the exact scoped decision is now reachable. Do not
    # invoke build in this test suite; see the trial preparation targeted negatives.
    # A copied checkout layout with an unexpected local cache should be rejected
    # before any Git/lock/stage processing; do not touch the candidate files.
    extra=a.out/'shadow/experiments/silero-vad-apk'; shutil.copytree(HERE,extra)
    shutil.copyfile(pyc,extra/'admission.pyc')
    case('extra-source-cache','preflight',a.inputs,2,'unexpected source entries',entry=extra)
    (extra/'admission.pyc').unlink()
    helper=(extra/'ProbeResult.java').read_bytes()
    (extra/'ProbeResult.java').unlink()
    case('missing-probe-result','preflight',a.inputs,2,'unexpected source entries',entry=extra)
    (extra/'ProbeResult.java').write_bytes(helper+b'\n// wrong frozen UI source\n')
    case('wrong-probe-result','preflight',a.inputs,2,'owned source SHA mismatch',entry=extra)
    (extra/'ProbeResult.java').write_bytes(helper)
    with (extra/'runner.py').open('ab') as src: src.write(b'\n# modified after source freeze\n')
    case('wrong-source-sha','preflight',a.inputs,2,'owned source SHA mismatch',entry=extra)
    isolated=a.out/'isolated.lock'; isolated.touch(mode=0o600)
    import ctypes
    require(ctypes.CDLL(None,use_errno=True).prctl(36,1,0,0,0)==0,'could not establish fixture subreaper')
    rows.append(exercise_old_cleanup(old,a.out,isolated))
    for name in ('timeout','term','cleanup'): rows.append(lifecycle(a.out,isolated,name))
    entry,blobs=owned_entry()
    p=entry['module']('owned_admission','admission.py',blobs,{'require':require})
    try: p.check_config(b'[core]\nfsmonitor = '+os.fsencode(poison/'helper')+b'\n')
    except RuntimeError as error:
        require(str(error)=='unsupported Git config key/value' and not helper_marker.exists(),'unsafe config not refused')
    else: raise RuntimeError('unsafe config accepted')
    temp=isolated.stat()
    for wrong in ((temp.st_dev+1,temp.st_ino),(temp.st_dev,temp.st_ino+1)):
        try: entry['lock_open'](isolated,wrong)
        except RuntimeError as error: require('device/inode' in str(error),'incorrect lock rejection')
        else: raise RuntimeError('mismatched lock accepted')
    require(not contender_busy(isolated),'isolated lock remains held')
    print('PASS config fsmonitor and lock device/inode negative checks',flush=True)
    java_inventory_cases(a.out)
    (a.out/'cases.json').write_text(json.dumps(rows,indent=2)+'\n')
    print('PASS targeted, no model execution/packaging; precise negative exits and working preflight',flush=True)


if __name__=='__main__':
    if len(sys.argv)==5 and sys.argv[1]=='--old-cleanup-fixture':
        old,out,lock=map(Path,sys.argv[2:])
        require(all(p.resolve()==p and p.is_relative_to(ROOT/'.work') for p in (old,out,lock)),
                'unsafe old fixture paths')
        sys.exit(old_cleanup_fixture(old,out,lock))
    if len(sys.argv)==5 and sys.argv[1]=='--owned-fixture':
        out,lease,mode=sys.argv[2:]
        target=Path(out)
        require(target.resolve()==target and target.is_relative_to(ROOT/'.work') and mode in ('timeout','term','cleanup'),
                'invalid owned fixture parameters')
        sys.exit(runner_fixture(target,Path(lease),mode))
    main()
