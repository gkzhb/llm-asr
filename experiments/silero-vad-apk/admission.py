"""Input routing is inert JSON; admit pinned bytes and materialize a private snapshot."""
import json
import os
from pathlib import Path
import re
import stat

ELF=Path('libsilero_vad_cpu_experiment_arm64.so')
NDK_ROOT=Path('/nix/store/nvmmpi6zg0qrz6hqxp33prhnbx3pm2jr-android-sdk-ndk-28.2.13676358')
NDK=NDK_ROOT/'libexec/android-sdk/ndk/28.2.13676358'
BIN=NDK/'toolchains/llvm/prebuilt/linux-x86_64/bin'
SDK_ROOT=Path('/nix/store/6i3nv35s75qizrn5cgbfyi0y7z9jzg6g-android-sdk-build-tools-35.0.0')
SDK=SDK_ROOT/'libexec/android-sdk/build-tools/35.0.0'
PLATFORM_ROOT=Path('/nix/store/hac3cfg5nx1hzzfbyln5pi54xv0rk5nf-android-sdk-platforms-35')
JAR=PLATFORM_ROOT/'libexec/android-sdk/platforms/android-35/android.jar'
JDK=Path('/nix/store/4dqvcqjnhj6n29r6sh5wwrz58540gbfn-openjdk-17.0.20.1+1')
PY=Path('/nix/store/bszqvgwpxb1gq1xpx8s6qv92wgb9dqli-python3-3.12.14/bin/python3.12')
COREUTILS=Path('/nix/store/xjl7p8dvyk2j53kqf7f43kdj4ypbxz7g-coreutils-9.11')
MODEL_SHA='a2bb05b566c4a3e1690d0d629b062a4625a0b02e05ad1838e669ef885454d01f'
ELF_SHA='3483667169a68a890ffc2d1b6b4c8bb3860df4f65539c2c0d0a29fee178ad559'
ELF_NEEDED=('liblog.so','libdl.so','libm.so','libc.so')
ELF_BUILD_ID='a04cbfccaeb4d4fefbdbc4b664638b09cf1d87e0'
APP_JAVA=('FixedModel.java','ProbeActivity.java','ProbeResult.java')
HOST_JAVA=('FixedModel.java','FixedModelTest.java','ProbeResult.java','ProbeResultTest.java')
NOTICE_FILES=('FLATBUFFERS-LICENSE.txt','HALF-LICENSE.txt','MNN-LICENSE.txt','NDK-HEADER-SUPPLEMENT.txt',
              'NDK-JNI-HEADER-NOTICE.txt','NDK-SYSROOT-NOTICE.txt','NDK-TOOLCHAIN-NOTICE.txt',
              'NOTICE.txt','SILERO-LICENSE.txt','TENSORFLOW-LICENSE.txt')
TRIAL_APPROVAL_SHA='d82a0c611a5b8a86a5cc18621629ba4d7b1dce784ffa39a6c1bc3be85fe9bdbd'
JNI_SHA='54f4c58bbd3af335ec3d3aa131a4331a689ddbfa3aff717383dfde6ea2f7096d'
REVIEWED_JNI_RECEIPT='ea125558493ebe954a15c4ca37c9517f889bb64e8356212fe83248257ae3d1f8'
TERMINAL_CANDIDATE='76d01a9399ca4409a9656951ce3901482dcf18524d9a5b2a8aaabbf081b4577f'


def check(ok,msg):
    require(ok,msg)


def sha(path):
    return sha_bytes(read_regular(path,64*1024**2))


def verify(path,digest):
    require(sha(path)==digest,'SHA mismatch '+str(path))


def prepared(routes,pins):
    require(set(routes)=={'schema','files'} and routes['schema']==1 and isinstance(routes['files'],dict),
            'unsupported explicit input route schema')
    files=routes['files']
    require(set(files)==set(pins),'prepared input roles missing/extra')
    payload={}
    for name,row in pins.items():
        path=Path(files[name])
        require(path.suffix.lower() not in {'.py','.pyc','.pyo'},'executable cache path refused: '+name)
        try: data=read_regular(path,row['bytes'])
        except FileNotFoundError as e: raise RuntimeError('prepared input missing: '+name) from e
        require(len(data)==row['bytes'] and sha_bytes(data)==row['sha256'],'prepared input SHA/size mismatch: '+name)
        payload[name]=data
    return payload


def tool_inventory(tools):
    result={}
    for n,pin in tools.items():
        p=Path(pin['path'])
        f=p.resolve()
        require(str(f)==pin['resolved'] and f.is_relative_to('/nix/store'), 'tool resolution drift: '+n)
        require(sha_bytes(read_regular(f,512*1024**2))==pin['sha256'],'tool SHA mismatch: '+n)
        result[n]=str(p)
    return result


def check_config(config):
    # The real config is not mounted or passed to Git; reject unknown entries too.
    section=None
    accepted={b'core':{b'repositoryformatversion':b'0',b'filemode':b'true',b'bare':b'false',b'logallrefupdates':b'true'},
              b'submodule':{b'active':b'.'},b'beads':{b'role':b'maintainer'},
              b'remote "origin"':{b'url':None,b'fetch':None},b'branch "main"':{b'remote':b'origin',b'merge':b'refs/heads/main'}}
    seen=set()
    for raw in config.splitlines():
        line=raw.strip()
        if not line or line.startswith((b'#',b';')): continue
        if line.startswith(b'[') and line.endswith(b']'):
            section=line[1:-1].lower()
            require(section in accepted,'unsupported Git config section')
            continue
        key,sep,value=(x.strip() for x in line.partition(b'='))
        key=key.lower()
        require(sep and section in accepted and key in accepted[section] and (section,key) not in seen and
                b'\\' not in value and b'\x00' not in value and
                (accepted[section][key] is None or accepted[section][key]==value),'unsupported Git config key/value')
        seen.add((section,key))


def plain_repo():
    repo=root/'.git'
    require(repo.is_dir() and repo.resolve()==repo,'unsupported repository: plain .git directory required')
    require(not any(os.path.lexists(repo/p) for p in ('commondir','gitdir','config.worktree','shallow',
                'info/grafts','info/attributes','objects/info/alternates','objects/info/http-alternates')),
            'unsupported repository metadata/alternates')
    config=read_regular(repo/'config',65536)
    check_config(config)
    require(read_regular(repo/'HEAD',4096)==b'ref: refs/heads/main\n','unsupported Git HEAD; main required')
    head=read_regular(repo/'refs/heads/main',128).strip()
    require(re.fullmatch(rb'[0-9a-f]{40}',head),'unsupported main ref (loose SHA1 required)')
    objects=repo/'objects'
    require(objects.resolve()==objects and objects.is_dir(),'unsafe Git object root')
    for path in objects.rglob('*'):
        mode=path.lstat().st_mode
        require(stat.S_ISDIR(mode) or stat.S_ISREG(mode),'unsafe Git object store entry')
    return repo,head,config


def git_records(raw,kind):
    rows={}
    require(not raw or raw.endswith(b'\0'),'incomplete Git record list')
    for line in raw.split(b'\0')[:-1]:
        metadata,sep,path=line.partition(b'\t')
        m=re.fullmatch(rb'(100644|100755) '+(rb'blob ([0-9a-f]{40})' if kind=='tree'
                       else rb'([0-9a-f]{40}) 0'),metadata)
        name=Path(os.fsdecode(path))
        require(sep and m and path not in rows and not name.is_absolute() and
                str(name)==os.fsdecode(path) and not ({'..','.git','.gitattributes','.gitmodules'}&set(name.parts)),
                'unsupported Git mode/stage/path (no links/submodules/attributes)')
        rows[path]=(m[1],m[2])
    return rows


def worktree_match(tree):
    import hashlib
    for path,(mode,object_id) in tree.items():
        f=root/os.fsdecode(path)
        require(f.resolve()==f,'tracked path is a link: '+str(f))
        fd=os.open(f,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK)
        with os.fdopen(fd,'rb') as reader:
            before=os.fstat(reader.fileno())
            require(stat.S_ISREG(before.st_mode) and bool(before.st_mode&stat.S_IXUSR)==(mode==b'100755'),
                    'tracked mode drift: '+str(f))
            blob=hashlib.sha1(b'blob '+str(before.st_size).encode()+b'\0')
            while chunk:=reader.read(1024*1024): blob.update(chunk)
            after=os.fstat(reader.fileno())
            require(blob.hexdigest().encode()==object_id and
                    (before.st_size,before.st_mtime_ns,before.st_ctime_ns)==
                    (after.st_size,after.st_mtime_ns,after.st_ctime_ns),'tracked bytes drift: '+str(f))


def source_identity(session,pin,rows,stage_name):
    verified=tool_inventory(pin['files'])
    repo,head,config=plain_repo()
    index=read_regular(repo/'index',64*1024**2)
    require(index[:4]==b'DIRC' and index[4:8] in (b'\0\0\0\x02',b'\0\0\0\x03',b'\0\0\0\x04'),
            'unsupported index format')
    view=session.out/('git-view-'+stage_name)
    view.mkdir(mode=0o700)
    (view/'refs').mkdir()
    (view/'objects').mkdir()
    (view/'index').write_bytes(index)
    (view/'HEAD').write_bytes(head+b'\n')
    (view/'config').write_bytes(b'[core]\nrepositoryformatversion=0\nbare=true\n')
    git_env={'LC_ALL':'C','HOME':'/nonexistent','PATH':'/nonexistent','GIT_EXEC_PATH':'/nonexistent',
             'GIT_CONFIG_NOSYSTEM':'1','GIT_CONFIG_SYSTEM':'/dev/null','GIT_CONFIG_GLOBAL':'/dev/null',
             'GIT_OPTIONAL_LOCKS':'0','GIT_NO_REPLACE_OBJECTS':'1','GIT_TERMINAL_PROMPT':'0',
             'GIT_NO_LAZY_FETCH':'1','GIT_ATTR_NOSYSTEM':'1','GIT_OBJECT_DIRECTORY':str(repo/'objects')}
    prefix=[verified['git'],'--no-pager','--git-dir='+str(view),'-c','core.hooksPath=/dev/null',
            '-c','core.fsmonitor=false','-c','core.attributesFile=/dev/null']
    def run(label,*args):
        return session.run('git-'+stage_name+'-'+label,prefix+list(args),env=git_env,raw=True)
    require(run('version','--version').strip().decode()==pin['version'],'pinned Git version mismatch')
    commit=run('commit','cat-file','commit',head.decode())
    tree_line=re.match(rb'tree ([0-9a-f]{40})\n',commit)
    require(tree_line,'invalid Git commit tree')
    tree_id=tree_line[1].decode()
    tracked=git_records(run('tree','ls-tree','-rz',tree_id),'tree')
    staged=git_records(run('index','ls-files','--stage','-z'),'index')
    require(tracked==staged,'Git index differs from HEAD tree')
    worktree_match(tracked)
    require(read_regular(repo/'index',64*1024**2)==index and plain_repo()==(repo,head,config),
            'Git metadata changed during audit')
    within=HERE.relative_to(root)
    names={str(Path(os.fsdecode(p)).relative_to(within)) for p in tracked
           if Path(os.fsdecode(p)).is_relative_to(within)}
    require(names<=set(rows),'unexpected tracked experiment paths')
    return {'git_head':head.decode(),'git_tree':tree_id,'git_tool':pin,'index_sha256':sha_bytes(index),
            'config_sha256':sha_bytes(config),'tracked_count':len(tracked),'tracked_files':sorted(names),
            'untracked_candidate_files':sorted(set(rows)-names),'source_bytes_sha256':rows}


def terminal_evidence(receipt,count):
    return (receipt['lease']=={'device':2052,'inode':28855751} and receipt['lease_released'] is True and
            receipt['owned_groups_terminal'] is True and len(receipt['commands'])==count and
            all(c['exit']==0 and c['reaped'] is True and c['process_group_gone'] is True for c in receipt['commands']))


def check_cpu_evidence(payload,status):
    native=validate_json(payload['cpu_native_receipt'])
    replay=validate_json(payload['cpu_attribution_receipt'])
    retained=validate_json(payload['cpu_retention'])
    map_sha=sha_bytes(payload['cpu_link_map'])
    native_sha=sha_bytes(payload['cpu_native_receipt'])
    retained_sha=sha_bytes(payload['cpu_retention'])
    require(native['status']=='FAIL' and native['host']=='PASS' and native['android']=='PASS-static-only' and
            native['attribution']=='FAIL' and native['failure']=='compiled CV/OpenCL deps/ARM code' and
            native['protected_equal'] is True and terminal_evidence(native,18),'CPU native receipt status/terminal mismatch')
    require(replay['status']=='BLOCKED-license' and replay['host']=='PASS' and replay['android']=='PASS-static-only' and
            replay['native_protected_equal'] is True and replay['prior_protected_equal'] is True and
            terminal_evidence(replay,6),'CPU replay status/terminal mismatch')
    require(replay['native_receipt_sha256']==native_sha and replay['attribution']['inventory_sha256']==retained_sha and
            replay['attribution']['status']=='BLOCKED' and retained['issues'] and
            replay['attribution']['issues']==retained['issues'] and
            retained['distribution_gate']=='UNCHANGED (independent review required)' and
            retained['blocked_skia_opencl_exclusion'].startswith('PASS '),'CPU replay/retention binding mismatch')
    elf=native['android_elf']
    require(elf==replay['android_elf']==retained['elf'] and Path(elf['path']).name==ELF.name and
            elf['sha256']==sha_bytes(payload['elf'])==ELF_SHA and elf['bytes']==len(payload['elf']) and
            elf['abi']=='arm64-v8a' and elf['android_api']==29 and elf['export']=='vad_experiment_evaluate_v1' and
            tuple(elf['needed'])==ELF_NEEDED and elf['runtime']=='NOT RUN' and elf['link_map_sha256']==map_sha,
            'CPU ELF/link map binding mismatch')
    require(status['elf_sha256']==ELF_SHA and status['link_map_sha256']==map_sha and
            status['retention_sha256']==retained_sha and status['ndk_report_sha256']==sha_bytes(payload['cpu_ndk_notice_report']),
            'scoped decision CPU evidence binding mismatch')
    return {'native_status':native['status'],'android_technical_status':native['android'],
            'replay_status':replay['status'],'retention_status':replay['attribution']['status'],
            'elf_sha256':ELF_SHA,'link_map_sha256':map_sha,'retention_sha256':retained_sha}


def check_history(payload):
    global prod_cert
    production=validate_json(payload['v22_result'])
    require(production['package']=='org.llmasr.minimal' and production['version_code']==22,
            'historical product package binding mismatch')
    prod_cert=production['signing_certificate_sha256']
    require(sha_bytes(payload['model'])==MODEL_SHA,'hard model pin disagrees')


def stage(out,blobs,payload):
    src=out/'source-snapshot'
    data=out/'input-snapshot'
    src.mkdir(mode=0o700)
    data.mkdir(mode=0o700)
    for n in ('AndroidManifest.xml',*dict.fromkeys(APP_JAVA+HOST_JAVA),'probe_jni.c','sign_ephemeral.py'):
        path=src/n
        path.write_bytes(blobs[n])
        path.chmod(0o400)
    result={}
    for role,name in [('elf',ELF.name),('model','silero-direct.mnn')]:
        path=data/name
        path.write_bytes(payload[role])
        path.chmod(0o400)
        verify(path,ELF_SHA if role=='elf' else MODEL_SHA)
        result[role]=path
    return src,result


def sandbox_args(session,tool,pin,src,staged):
    bwrap=Path(tool['bwrap'])
    roots=[NDK_ROOT,SDK_ROOT,PLATFORM_ROOT,JDK,PY.parents[1],bwrap.parents[1],COREUTILS]
    cache=sorted(set(session.run('existing-tool-closure',[tool['nix-store'],'-qR',*roots],20).splitlines()))
    encoded=(json.dumps(cache,indent=2,sort_keys=True)+'\n').encode()
    require(sha_bytes(encoded)==pin and set(map(str,roots))<=set(cache) and
            all(Path(p).is_relative_to('/nix/store') and Path(p).is_dir() for p in cache),
            'registered Nix tool closure identity mismatch')
    write(session.out/'nix-closure.json',cache)
    limits='-Xmx512m -XX:ActiveProcessorCount=1 -XX:+UseSerialGC -XX:ReservedCodeCacheSize=64m -XX:CompressedClassSpaceSize=128m'
    ns=['--unshare-user','--unshare-all','--unshare-net','--unshare-pid','--disable-userns',
        '--die-with-parent','--clearenv','--dir','/nix','--dir','/nix/store','--proc','/proc','--dev','/dev',
        '--tmpfs','/tmp','--dir','/src','--dir','/sealed','--bind',str(session.out),'/out','--chdir','/out',
        '--setenv','LC_ALL','C.UTF-8','--setenv','HOME','/tmp','--setenv','TMPDIR','/tmp',
        '--setenv','JAVA_HOME',str(JDK),'--setenv','JAVA_TOOL_OPTIONS',limits,
        '--setenv','PATH',str(COREUTILS/'bin')+':'+str(JDK/'bin')+':'+str(BIN)]
    for path in cache: ns+=['--ro-bind',path,path]
    # Hide writable /out aliases to the snapshots before mounting them as explicit inputs.
    for path in (src, *staged.values()):
        target='/out/'+str(path.relative_to(session.out))
        ns+=['--ro-bind',str(path),target]
    ns+=['--ro-bind',str(src),'/src','--ro-bind',str(staged['elf']),'/sealed/'+ELF.name,
         '--ro-bind',str(staged['model']),'/sealed/silero-direct.mnn']
    return ns


def prove_namespace(session,ns):
    host=os.readlink('/proc/self/ns/net')
    code=f'''import os
assert os.readlink('/proc/self/ns/net') != {host!r}
assert [x.split(':')[0].strip() for x in open('/proc/net/dev') if ':' in x] == ['lo']
assert len(os.sched_getaffinity(0)) == 1
assert not any(os.path.exists(x) for x in ({str(root)!r},'/home/zhb','/dev/snd','/run/user','/dev/bus/usb'))
assert not os.access('/src/probe_jni.c', os.W_OK)
print('PASS fixed input namespace; no network/device/production tree')
'''
    session.sandbox('isolation',ns,[PY,'-I','-B','-S','-c',code])


def admit(routes,blobs,session):
    global assets
    pin=validate_json(blobs['input-pins.json'])
    require(pin['schema']==1,'unsupported input pin schema')
    payload=prepared(routes,pin['files'])
    status,notices=checked_trial_notices(payload,blobs)
    cpu=check_cpu_evidence(payload,status)
    jni=checked_jni_evidence(payload,blobs,pin,cpu,status)
    check_history(payload)
    tools=tool_inventory(pin['tools'])
    src,assets=stage(session.out,blobs,payload)
    ns=sandbox_args(session,tools,pin['nix_closure_sha256'],src,assets)
    prove_namespace(session,ns)
    return {'prepared_files':pin['files'],'cpu_evidence':cpu,'tool_bytes':pin['tools'],
            'current_routes':routes['files'],'tool_closure_sha256':pin['nix_closure_sha256']},ns,(status,notices,jni)


def asset_pin(data):
    return {'bytes':len(data),'sha256':sha_bytes(data)}


def verified_notice_set(notices,expected):
    require(set(notices)==set(NOTICE_FILES) and
            {'assets/'+n:asset_pin(data) for n,data in notices.items()}==expected,
            'scoped notice asset bytes/inventory mismatch')


def checked_trial_notices(payload,blobs):
    # Only this exact source-owned decision can be used; no caller/route approval.
    raw=blobs['license-status.json']
    require(sha_bytes(raw)==TRIAL_APPROVAL_SHA,'exact source-owned trial decision missing')
    state=validate_json(raw)
    require(state['schema']==2 and state['decision']=='SCOPED_PRIVATE_TRIAL_EXACT_BYTES' and
            state['scope']=='requester-private-phone-self-test-only' and not state['public_redistribution'] and
            (state['package'],state['version_code'],state['version_name'],state['abi'],state['min_sdk'])==
            ('org.llmasr.vadexperiment',1,'0.1-experiment','arm64-v8a',29) and
            state['review_sha256']==sha_bytes(blobs['TRIAL-REVIEW.md']) and
            state['model_sha256']==sha_bytes(payload['model'])==MODEL_SHA and state['jni_sha256']==JNI_SHA,
            'scoped private trial decision binding mismatch')
    notices={n:payload[n] for n in NOTICE_FILES if n!='NOTICE.txt'}
    notices['NOTICE.txt']=blobs['NOTICE.txt']
    verified_notice_set(notices,state['assets'])
    return state,notices


def checked_jni_evidence(payload,blobs,pin,cpu,status):
    raw=payload['jni_build_receipt']
    require(sha_bytes(raw)==REVIEWED_JNI_RECEIPT==status['jni_build_receipt_sha256'] and
            sha_bytes(payload['jni_attribution'])==status['jni_attribution_sha256'] and
            sha_bytes(payload['historical_notice_manifest'])==status['historical_notice_manifest_sha256'],
            'reviewed JNI receipt/attribution pin mismatch')
    r=validate_json(raw)
    old=validate_json(payload['historical_notice_manifest'])
    attrs=validate_json(payload['jni_attribution'])
    require(r['status']=='PASS-jni-static-only' and r['candidate_sha256']==TERMINAL_CANDIDATE and
            terminal_evidence(r,23) and r['input']['cpu_evidence']==cpu and
            r['input']['tool_bytes']==pin['tools'] and r['input']['tool_closure_sha256']==pin['nix_closure_sha256'],
            'reviewed JNI source/tool/terminal evidence mismatch')
    require(old['status']=='BLOCKED_JNI_UAPI_REVIEW' and old['build_receipt_sha256']==REVIEWED_JNI_RECEIPT and
            old['jni_attribution_sha256']==status['jni_attribution_sha256'] and
            old['payload_sha256']=={'cpu_dso':ELF_SHA,'jni_dso':JNI_SHA,'model':MODEL_SHA} and
            attrs['protected_build_receipt_sha256']==REVIEWED_JNI_RECEIPT and
            (attrs['cpu_sha256'],attrs['jni_sha256'])==(ELF_SHA,JNI_SHA),
            'historical JNI notice evidence mismatch')
    require(set(old['assets'])==set(status['assets']) and all(
            status['assets']['assets/'+n]=={k:old['assets']['assets/'+n][k] for k in ('bytes','sha256')}
            for n in NOTICE_FILES if n!='NOTICE.txt') and
            status['assets']['assets/NOTICE.txt']['sha256']!=old['assets']['assets/NOTICE.txt']['sha256'],
            'historical authored NOTICE cannot be used as scoped approval')
    source_pins=r['source']['source_bytes_sha256']
    require(all(source_pins[n]==sha_bytes(blobs[n]) for n in
                (*dict.fromkeys(APP_JAVA+HOST_JAVA),'probe_jni.c','AndroidManifest.xml','sign_ephemeral.py')),
            'frozen Java/JNI/manifest/signing source changed')
    # The frozen JNI receipt predates removal of one trailing LF. Bind both
    # exact runner identities and reconstruct the reviewed bytes, not an AST.
    runner=blobs['runner.py']
    require(sha_bytes(runner)=='d7d0710a7ba2c71dd56393230d888a2033040d06b2d28fa25d0131b9887b145f' and
            sha_bytes(runner+b'\n')==source_pins['runner.py']==
            'fe54819c7e0fd6a952b680d056639d8158b9f531cf9fc1974dc0534781647fd1',
            'frozen runner single-LF historical binding mismatch')
    result=r['outputs']
    require(result['libsilero_vad_probe_jni.so']['sha256']==JNI_SHA and
            attrs['link_map_sha256']==result['jni.link-map']['sha256'] and
            attrs['depfile_sha256']==result['jni.d']['sha256'],'reviewed JNI result binding mismatch')
    commands=[cmd['argv'][4:] for cmd in r['commands'] if cmd.get('argsfile') and
              any(a in cmd['argv'] for a in ('/src/ProbeResult.java','/out/jni.d','-Wl,-Map,/out/jni.link-map'))]
    require(len(commands)==3,'reviewed Java/JNI command inventory mismatch')
    return {'expected_outputs':result,'native':r['native'],'reviewed_commands':commands,
            'build_receipt_sha256':REVIEWED_JNI_RECEIPT}
