"""Owned narrow runner adapted from sealed t58 build.py (73700d1e...)."""
from contextlib import ExitStack
import os
from pathlib import Path
import resource
import signal
import subprocess
import sys
import time

CPU=min(os.sched_getaffinity(0))
GROUP_GRACE_NS=50_000_000
GROUP_OBSERVE_NS=2_000_000


class GroupStillPresent(RuntimeError):
    def __init__(self,observed_ns):
        super().__init__('owned process group still present after direct child reap')
        self.observed_ns=observed_ns


class Session:
    """Main-thread CLI; keep the lease until owned group has actually gone."""
    cancel = None

    def __init__(self,out):
        self.out=out
        self.commands=[]

    def remember(self,number,_frame):
        if self.cancel is None:
            self.cancel=number

    def check(self):
        if self.cancel is not None:
            raise RuntimeError(f'interrupted by signal {self.cancel}')

    def __enter__(self):
        self.previous={s:signal.signal(s,self.remember) for s in (signal.SIGTERM,signal.SIGINT)}
        return self

    def __exit__(self,*_):
        for s,handler in self.previous.items():
            signal.signal(s,handler)

    @staticmethod
    def children_profile():
        # Python CLI is single-threaded. This callback runs in the forked host
        # child before exec, not inside the Android binary or in the product.
        os.sched_setaffinity(0,{CPU})
        resource.setrlimit(resource.RLIMIT_CORE,(0,0))
        resource.setrlimit(resource.RLIMIT_AS,(3*1024**3,3*1024**3))

    @staticmethod
    def group_present(pgid):
        try:
            os.killpg(pgid,0)
            return True
        except ProcessLookupError:
            return False

    def drain_group(self,child):
        # Do not poll/reap the leader before signaling it on failure.
        if child.returncode is None:
            try:
                os.killpg(child.pid,signal.SIGKILL)
            except ProcessLookupError:
                pass
            child.wait(timeout=0.5)
        # A foreground bwrap supervises its PID namespace. Never signal a
        # potentially reused PGID after reaping the leader; require absence.
        if self.group_present(child.pid):
            raise GroupStillPresent(time.monotonic_ns())

    def observe_success_group(self,pgid,first,row):
        # Reaped PGIDs may be reused. Observe existence only; never signal here.
        deadline=first.observed_ns+GROUP_GRACE_NS
        window={'first_present_ns':first.observed_ns,'deadline_ns':deadline,'checks':0,'outcome':'error'}
        row['post_reap_group_window']=window
        try:
            while True:
                self.check()
                now=time.monotonic_ns()
                if now>=deadline: break
                time.sleep(min(GROUP_OBSERVE_NS,deadline-now)/1_000_000_000)
                self.check()
                if time.monotonic_ns()>=deadline: break
                window['checks']+=1
                present=self.group_present(pgid)
                observed=time.monotonic_ns()
                self.check()
                if not present and observed<deadline:
                    window.update(outcome='absent',absent_ns=observed)
                    return True
            window['outcome']='deadline'
            return False
        finally:
            window['finished_ns']=time.monotonic_ns()

    def retain_until_terminal(self,child,row,allow_window=False):
        first=None
        attempts=0
        allow_window=allow_window and child.returncode==0
        while True:
            try:
                self.drain_group(child)
            except Exception as error:
                if allow_window and self.cancel is None and isinstance(error,GroupStillPresent):
                    try:
                        if self.observe_success_group(child.pid,error,row): break
                    except Exception as observation_error:
                        error=observation_error
                allow_window=False
                attempts+=1
                if first is None:
                    first=error
                    row['first_cleanup_error']=str(error)
                    try:
                        print('retaining lease: could not confirm terminal child',child.pid,file=sys.stderr,flush=True)
                    except OSError:
                        pass  # losing diagnostics must not end ownership
                # Recovery is synchronous, including after repeated SIGTERM.
                # A stuck child keeps this holder alive; never return/exit early.
                time.sleep(min(.05*attempts,.5))
                continue
            break
        row.update(exit=child.returncode,reaped=True,process_group_gone=True,cleanup_retries=attempts,
                   terminal_confirmed_ns=time.monotonic_ns())
        return first

    def run(self,name,argv,timeout=35,argsfile=None,*,env=None,raw=False):
        self.check()
        log=self.out/(name+'.log')
        started=time.monotonic()
        child=None
        primary=None
        row={'argv':list(map(str,argv)), 'pid':None, 'start_ticks':None, 'exit':None,
             'reaped':None, 'process_group_gone':None, 'timeout_seconds':timeout}
        self.commands.append(row)
        try:
            with ExitStack() as stack:
                output=stack.enter_context(log.open('xb'))
                pass_fds=()
                actual=list(map(str,argv))
                if argsfile is not None:
                    args=stack.enter_context(argsfile.open('rb'))
                    pass_fds=(args.fileno(),)
                    actual[2]=str(args.fileno())
                    row.update(argv=actual,argsfile=str(argsfile),argsfile_sha256=sha(argsfile))
                self.check()
                child=subprocess.Popen(actual,cwd=self.out,stdin=subprocess.DEVNULL,stdout=output,
                                       stderr=subprocess.STDOUT,start_new_session=True,pass_fds=pass_fds,
                                       preexec_fn=self.children_profile,
                                       env=env if env is not None else {'PATH':'/nonexistent','LC_ALL':'C','HOME':str(self.out)})
                row.update(pid=child.pid,reaped=False,process_group_gone=False)
                # Inspection failure still enters cleanup; signals only latch.
                row['start_ticks']=Path(f'/proc/{child.pid}/stat').read_text().split(') ',1)[1].split()[19]
                deadline=time.monotonic()+timeout
                while child.returncode is None:
                    self.check()
                    remaining=deadline-time.monotonic()
                    if remaining <= 0:
                        raise subprocess.TimeoutExpired(actual,timeout)
                    try:
                        child.wait(timeout=min(.1,remaining))
                    except subprocess.TimeoutExpired:
                        continue
                row.update(exit=child.returncode,direct_reaped_ns=time.monotonic_ns())
                self.check()
                check(child.returncode==0,f'{name} exited {child.returncode}; see {log.name}')
        except BaseException as error:
            primary=error
            row['failure']=str(error)
            raise
        finally:
            allow_window=(primary is None and self.cancel is None and row['exit']==0)
            cleanup=self.retain_until_terminal(child,row,allow_window) if child is not None else None
            error=primary if primary is not None else cleanup
            if primary is not None and cleanup is not None:
                primary.add_note('recovered cleanup: '+str(cleanup))
            try:
                row.update(seconds=time.monotonic()-started,log_sha256=sha(log) if log.exists() else None)
                write(self.out/(name+'.execution.json'),row)
                print(name,'exit',row['exit'],'log_sha256',row['log_sha256'],flush=True)
            except Exception as evidence_error:
                if error is None: raise
                error.add_note('could not finalize '+name+': '+str(evidence_error))
            if primary is None and cleanup is not None:
                raise RuntimeError('cleanup required recovery: '+str(cleanup)) from cleanup
        self.check()
        return log.read_bytes() if raw else log.read_text(errors='replace')

    def sandbox(self,name,args,command,timeout=35):
        path=self.out/(name+'.bwrap-args')
        # bwrap accepts only options in --args; the command is direct argv.
        path.write_bytes(b'\0'.join(os.fsencode(a) for a in args)+b'\0')
        return self.run(name,[BWRAP,'--args','FD','--',*command],timeout,path)
