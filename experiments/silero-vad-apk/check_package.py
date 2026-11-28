"""Static APK/DEX/manifest/ELF checks; never loads APK code."""
import hashlib
from pathlib import Path
import re
import struct
import xml.etree.ElementTree as ET
import zipfile

PACKAGE='org.llmasr.vadexperiment'
JNI='libsilero_vad_probe_jni.so'
NATIVE_SYMBOL='Java_org_llmasr_vadexperiment_ProbeActivity_evaluateFixed'
CALL='vad_experiment_evaluate_v1'
APK_NAME='silero-vad-experiment-0.1-arm64.apk'
ANDROID='http://schemas.android.com/apk/res/android:'
AX='{'+ANDROID[:-1]+'}'
TREE=[(0,'manifest'),(1,'uses-sdk'),(1,'application'),(2,'activity'),
      (3,'intent-filter'),(4,'action'),(4,'category')]


def manifest_nodes(text):
    rows=[]
    depths=[]
    for line in text.splitlines():
        match=re.fullmatch(r'(\s*)E: ([\w-]+)(?: \(line=\d+\))?',line)
        if match:
            spaces=len(match[1])
            while depths and depths[-1]>=spaces: depths.pop()
            rows.append((len(depths),match[2],{}))
            depths.append(spaces)
        elif re.match(r'\s*A:',line):
            m=re.fullmatch(r'\s*A: ([^ (=]+)(?:\(0x[0-9a-f]+\))?=(.*?)(?: \(Raw: .*\))?',line)
            i.check(bool(m) and bool(rows),'unrecognized manifest attribute '+line)
            key,value=m[1],m[2]
            i.check(key not in rows[-1][2],'duplicate manifest attribute')
            rows[-1][2][key]=value.strip('"')
    i.check([(d,n) for d,n,_ in rows]==TREE,'signed manifest tree has unexpected nodes')
    return [a for _,_,a in rows]


def check_source_manifest(xml_bytes):
    root=ET.fromstring(xml_bytes)
    rows=[]
    def walk(e,depth):
        rows.append((depth,e.tag))
        for child in e: walk(child,depth+1)
    walk(root,0)
    i.check(rows==TREE and root.attrib=={'package':PACKAGE,AX+'versionCode':'1',AX+'versionName':'0.1-experiment'},
            'source manifest identity/closure drift')
    i.check(root[0].attrib=={AX+'minSdkVersion':'29',AX+'targetSdkVersion':'35'},'source SDK drift')
    app=root[1]
    expected={AX+'allowBackup':'false',AX+'debuggable':'false',AX+'extractNativeLibs':'false',
              AX+'label':'Silero VAD 实验',AX+'theme':'@android:style/Theme.Material.Light.NoActionBar',
              AX+'usesCleartextTraffic':'false'}
    i.check(app.attrib==expected and app[0].attrib=={AX+'name':'.ProbeActivity',AX+'exported':'true'} and
            not app[0][0].attrib and app[0][0][0].attrib=={AX+'name':'android.intent.action.MAIN'} and
            app[0][0][1].attrib=={AX+'name':'android.intent.category.LAUNCHER'},'source launcher/policy drift')


def signed_manifest(tree,badging,permissions):
    attrs=manifest_nodes(tree)
    i.check({k:attrs[0].get(k) for k in ('package',ANDROID+'versionCode',ANDROID+'versionName')}==
            {'package':PACKAGE,ANDROID+'versionCode':'1',ANDROID+'versionName':'0.1-experiment'},'signed package/version mismatch')
    allowed={'package','platformBuildVersionCode','platformBuildVersionName',ANDROID+'versionCode',
             ANDROID+'versionName',ANDROID+'compileSdkVersion',ANDROID+'compileSdkVersionCodename'}
    i.check(set(attrs[0])<=allowed and attrs[1]=={ANDROID+'minSdkVersion':'29',ANDROID+'targetSdkVersion':'35'},'manifest root/SDK attributes mismatch')
    app=attrs[2]
    p={ANDROID+n:'false' for n in ('allowBackup','debuggable','extractNativeLibs','usesCleartextTraffic')}
    i.check(set(app)==set(p)|{ANDROID+'theme',ANDROID+'label'} and all(app[k]==v for k,v in p.items())
            and app[ANDROID+'label']=='Silero VAD 实验','signed application policy mismatch')
    i.check(attrs[3] in ({ANDROID+'name':n,ANDROID+'exported':'true'} for n in ('.ProbeActivity',PACKAGE+'.ProbeActivity')) and
            not attrs[4] and attrs[5]=={ANDROID+'name':'android.intent.action.MAIN'} and
            attrs[6]=={ANDROID+'name':'android.intent.category.LAUNCHER'},'signed launcher shape mismatch')
    i.check(permissions.splitlines()==[f'package: {PACKAGE}'],'unexpected permission/declaration dump')
    for s in (f"package: name='{PACKAGE}' versionCode='1' versionName='0.1-experiment'",
              "minSdkVersion:'29'","targetSdkVersion:'35'","native-code: 'arm64-v8a'",
              f"launchable-activity: name='{PACKAGE}.ProbeActivity'"):
        i.check(s in badging,'missing aapt2 badging: '+s)


def apk_entries(apk,dex_path,so_path,notice_pins):
    libs={'lib/arm64-v8a/'+n for n in (JNI,i.ELF.name)}
    i.check(set(notice_pins)=={'assets/'+n for n in i.NOTICE_FILES},'unexpected notice contract')
    allowed={'AndroidManifest.xml','classes.dex','resources.arsc','assets/silero-direct.mnn'} | libs | set(notice_pins)
    i.verify(so_path,i.JNI_SHA)
    pins={'assets/silero-direct.mnn':{'sha256':i.MODEL_SHA,'bytes':1255144},
          'lib/arm64-v8a/'+i.ELF.name:{'sha256':i.ELF_SHA,'bytes':49754432},
          'lib/arm64-v8a/'+JNI:{'sha256':i.JNI_SHA,'bytes':5016},
          'classes.dex':{'sha256':i.sha(dex_path),'bytes':dex_path.stat().st_size},**notice_pins}
    with zipfile.ZipFile(apk) as z, apk.open('rb') as fp:
        names=z.namelist()
        i.check(len(names)==len(allowed) and set(names)==allowed and not z.testzip(),'signed ZIP entry/CRC mismatch '+repr(names))
        for n,d in pins.items():
            i.check(z.getinfo(n).file_size==d['bytes'],'ZIP size mismatch '+n)
            with z.open(n) as f: i.check(hashlib.file_digest(f,'sha256').hexdigest()==d['sha256'],'ZIP bytes mismatch '+n)
        for n in libs:
            info=z.getinfo(n)
            fp.seek(info.header_offset)
            hdr=fp.read(30)
            a,b=struct.unpack_from('<HH',hdr,26)
            i.check(info.compress_type==0 and (info.header_offset+30+a+b)%16384==0,'compressed/misaligned DSO '+n)
    return sorted(allowed)


def dex_contract(raw):
    names=re.findall(r"Class descriptor\s*:\s*'(L[^']+;)'",raw)
    p='L'+PACKAGE.replace('.','/')+'/'
    expected={p+n.removesuffix('.java')+';' for n in i.APP_JAVA}
    expected.update(x for x in names if re.fullmatch(re.escape(p)+r'ProbeActivity\$\$ExternalSyntheticLambda\d+;',x))
    i.check(len(set(names))==len(names) and set(names)==expected,'unexpected DEX classes '+repr(names))
    check=[r"name\s*:\s*'evaluateFixed'\s*\n\s*type\s*:\s*'\(II\)I'\s*\n\s*access\s*:[^\n]*PRIVATE[^\n]*STATIC[^\n]*NATIVE",
           r'ProbeActivity;\.evaluateFixed:\(II\)I', r'FixedModel;\.verifyAndCopy:',
           r'ProbeResult;\.isDecision:\(I\)Z', r'ProbeResult;\.bothRan:\(IIJ\)Ljava/lang/String;']
    for expr in check: i.check(re.search(expr,raw),'DEX behavior/descriptor missing '+expr)
    for bad in ('getIntent','onNewIntent','getExternalFilesDir','content://','Landroid/media/AudioRecord;',
                'Landroid/content/ContentResolver;','Ljava/net/','Landroid/app/Service;','Lorg/llmasr/minimal/'):
        i.check(bad not in raw,'unexpected DEX external/product behavior '+bad)
    return sorted(names)


def inspect_native(session,ns,label,path,wanted,needs):
    read=session.sandbox(label+'-elf',ns,[i.BIN/'llvm-readelf','-h','-l','-d','-n','--wide',path])
    exports=session.sandbox(label+'-exports',ns,[i.BIN/'llvm-nm','-D','--defined-only','--format=posix',path])
    i.check([x.split()[:2] for x in exports.splitlines() if x.strip()]==[[wanted,'T']],'unexpected '+label+' exports')
    i.check(re.findall(r'\(NEEDED\).*?\[(.*?)\]',read)==needs,'unexpected '+label+' DT_NEEDED')
    i.check(re.findall(r'\(SONAME\).*?\[(.*?)\]',read)==[Path(path).name] and
            'ELF64' in read and 'AArch64' in read and re.search(r'Type:\s+DYN',read) and
            'NT_ANDROID_TYPE_IDENT' in read and 'description data: 1d 00 00 00 72 32 38 63' in read and
            not re.search(r'\bINTERP\b|\((RPATH|RUNPATH|TEXTREL)\)',read),'unexpected '+label+' ELF identity')
    loads=[x.split() for x in read.splitlines() if x.strip().startswith('LOAD ')]
    i.check(bool(loads) and all(int(x[-1],16)>=16384 and int(x[1],16)%16384==int(x[2],16)%16384
            and not ('W' in ''.join(x[6:-1]) and 'E' in ''.join(x[6:-1])) for x in loads) and
            'GNU_RELRO' in read and any('E' not in ''.join(x.split()[6:-1])
            for x in read.splitlines() if x.strip().startswith('GNU_STACK ')),'ELF 16KiB/RELRO/stack policy')
    return {'soname':Path(path).name,'export':wanted,'needed':needs,'load_segments':len(loads),
            'build_ids':re.findall(r'Build ID: ([0-9a-f]+)',read)}


def sealed_native_contract(session,ns,label='sealed'):
    info=inspect_native(session,ns,label,'/sealed/'+i.ELF.name,CALL,list(i.ELF_NEEDED))
    i.check(info['build_ids']==[i.ELF_BUILD_ID] and info['load_segments']==4,'CPU ELF build ID/load count mismatch')
    return info


def native_contract(session,ns,label_prefix=''):
    # Expected JNI dependencies, pending a separately authorized real JNI link.
    jni=inspect_native(session,ns,label_prefix+'jni','/out/'+JNI,NATIVE_SYMBOL,[i.ELF.name,'libdl.so','libc.so'])
    sealed=sealed_native_contract(session,ns,label_prefix+'package-sealed')
    imp=session.sandbox(label_prefix+'jni-imports',ns,[i.BIN/'llvm-nm','-D','--undefined-only','--format=posix','/out/'+JNI])
    i.check(sum(x.split()[:2]==[CALL,'U'] for x in imp.splitlines())==1 and
            not any(x in imp for x in ('MNN','c++','dlopen','dlsym','JNI_OnLoad','Java_')),
            'JNI must import exactly the pinned evaluator (no dynamic lookup)')
    return [jni,sealed]


def verify(session,ns,notice_pins):
    out=session.out
    apk=out/APK_NAME
    tool=i.JDK/'bin/java'
    dst='/out/'+APK_NAME
    sign=session.sandbox('signature',ns,[tool,'-jar', i.SDK/'lib/apksigner.jar','verify','--min-sdk-version','29',
                                        '--verbose','--print-certs',dst])
    # On API29+ apksigner verifies v3 and does not report v2 as used. Probe
    # v2 separately on its verifier range; this does not alter APK minSdk.
    v2=session.sandbox('signature-v2-block',ns,[tool,'-jar',i.SDK/'lib/apksigner.jar','verify',
                       '--min-sdk-version','24','--max-sdk-version','27','--verbose','--print-certs',dst])
    cert=re.findall(r'certificate SHA-256 digest: ([0-9a-f]{64})',sign)
    i.check(len(cert)==1 and cert[0]!=i.prod_cert and
            re.findall(r'certificate SHA-256 digest: ([0-9a-f]{64})',v2)==cert and
            'Verified using v2 scheme (APK Signature Scheme v2): true' in v2 and
            'Verified using v3 scheme (APK Signature Scheme v3): true' in sign and
            all('Number of signers: 1' in report for report in (sign,v2)),'experimental signing identity/schemes mismatch')
    session.sandbox('alignment',ns,[i.SDK/'zipalign','-c','-P','16','-v','4',dst])
    aapt=i.SDK/'aapt2'
    tree=session.sandbox('manifest',ns,[aapt,'dump','xmltree',dst,'--file','AndroidManifest.xml'])
    badging=session.sandbox('badging',ns,[aapt,'dump','badging',dst])
    permissions=session.sandbox('permissions',ns,[aapt,'dump','permissions',dst])
    signed_manifest(tree,badging,permissions)
    entries=apk_entries(apk,out/'dex/classes.dex',out/JNI,notice_pins)
    dex=session.sandbox('dexdump',ns,[i.SDK/'dexdump','-d','/out/dex/classes.dex'])
    classes=dex_contract(dex)
    native=native_contract(session,ns)
    return {'path':str(apk),'bytes':apk.stat().st_size,'sha256':i.sha(apk),'signer_cert_sha256':cert[0],
            'package':PACKAGE,'version_code':1,'version':'0.1-experiment','min_sdk':29,'target_sdk':35,
            'abi':['arm64-v8a'],'permissions':[],'exports':['ProbeActivity: exported; declares MAIN/LAUNCHER filter'], 'zip_entries':entries,
            'dex_classes':classes,'native':native,'model_sha256':i.MODEL_SHA,'notice_asset_pins':notice_pins}
