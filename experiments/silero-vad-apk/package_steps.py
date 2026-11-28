"""APK construction steps adopted from sealed MR2; loaded only after custody gates."""
import re
import shutil
import stat
import zipfile


def app_class_paths(out):
    paths=sorted(p.relative_to(out/'classes').as_posix() for p in (out/'classes').rglob('*.class'))
    expected=sorted(c.PACKAGE.replace('.','/')+'/'+n.removesuffix('.java')+'.class' for n in i.APP_JAVA)
    i.check(paths==expected,'unexpected javac inventory '+repr(paths))
    return ['/out/classes/'+p for p in paths]


def verify_host_java(session,ns):
    (session.out/'host-classes').mkdir()
    jvm=['-J-Xmx512m','-J-XX:ActiveProcessorCount=1']
    javac=i.JDK/'bin/javac'
    java=i.JDK/'bin/java'
    session.sandbox('host-model-compile',ns,[javac,*jvm,'--release','11','-encoding','UTF-8','-Xlint:all',
                    '-Werror','-d','/out/host-classes',*('/src/'+n for n in i.HOST_JAVA)])
    for label,test,extra in [('host-model-verify','FixedModelTest',['/sealed/silero-direct.mnn']),
                             ('host-result-verify','ProbeResultTest',[])]:
        session.sandbox(label,ns,[java,'-Xmx256m','-XX:ActiveProcessorCount=1','-cp','/out/host-classes',
                        c.PACKAGE+'.'+test,*extra])


def native_commands():
    cc=i.BIN/'aarch64-linux-android29-clang'
    return ([i.JDK/'bin/javac','-J-Xmx512m','-J-XX:ActiveProcessorCount=1','--release','11','-encoding','UTF-8',
             '-Xlint:all','-Werror','-classpath',i.JAR,'-h','/out/headers','-d','/out/classes',*('/src/'+n for n in i.APP_JAVA)],
            [cc,'-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIC','-fvisibility=hidden','-D_POSIX_C_SOURCE=200809L',
             '-I/out/headers','-MD','-MF','/out/jni.d','-c','/src/probe_jni.c','-o','/out/probe_jni.o'],
            [cc,'-shared','-Wl,--no-undefined','-Wl,-z,max-page-size=16384','-Wl,--threads=1','-Wl,-soname,'+c.JNI,
             '-Wl,--build-id=sha1','-Wl,--gc-sections','-s','-o','/out/'+c.JNI,'/out/probe_jni.o',
             '/sealed/'+i.ELF.name,'-Wl,-Map,/out/jni.link-map'])


def verify_rebuilt(out,reviewed,paths):
    result={}
    for n in paths:
        p=out/n
        i.check(p.is_file() and p.resolve()==p,'missing or unsafe rebuilt output: '+n)
        row={'bytes':p.stat().st_size,'sha256':i.sha(p)}
        i.check(row==reviewed[n],'rebuilt output differs from reviewed bytes: '+n)
        result[n]=row
    return result


def build_reviewed_native(session,ns,reviewed):
    j,c_cmd,link=native_commands()
    i.check([list(map(str,argv)) for argv in (j,c_cmd,link)]==reviewed['reviewed_commands'],
            'Java/JNI command differs from reviewed build')
    out=session.out
    for n in ('classes','headers'):(out/n).mkdir()
    verify_host_java(session,ns)
    session.sandbox('android-javac',ns,j,45)
    classes=app_class_paths(out)
    names={p.name for p in (out/'headers').iterdir()}
    i.check(names=={'org_llmasr_vadexperiment_ProbeActivity.h'},'rebuilt JNI header inventory mismatch')
    paths={p.removeprefix('/out/') for p in classes}|{'headers/'+n for n in names}
    expected=reviewed['expected_outputs']
    native={c.JNI,'probe_jni.o','jni.d','jni.link-map'}
    i.check(set(expected)==paths|native,'reviewed build output inventory mismatch')
    records=verify_rebuilt(out,expected,sorted(paths))
    session.sandbox('jni-compile',ns,c_cmd,30)
    session.sandbox('jni-link',ns,link,30)
    records.update(verify_rebuilt(out,expected,sorted(native)))
    return records,classes


def build_dex(session,ns,classes):
    (session.out/'dex').mkdir()
    d8=session.sandbox('android-d8',ns,[i.JDK/'bin/java','-Xmx700m','-XX:ActiveProcessorCount=1','-cp',i.SDK/'lib/d8.jar',
                       'com.android.tools.r8.D8','--release','--min-api','29','--lib',i.JAR,
                       '--output','/out/dex',*classes],60)
    i.check(not re.search(r'\b(warning|error)\b',d8,re.I),'D8 diagnostic rejected')


def prepare_apk(session,ns,notices,expected_notices):
    i.verified_notice_set(notices,expected_notices)
    out=session.out
    i.verify(out/c.JNI,i.JNI_SHA)
    i.verify(i.assets['elf'],i.ELF_SHA)
    i.verify(i.assets['model'],i.MODEL_SHA)
    assets=out/'assets'
    assets.mkdir()
    shutil.copyfile(i.assets["model"],assets/'silero-direct.mnn')
    i.verify(assets/'silero-direct.mnn',i.MODEL_SHA)
    for name,body in notices.items(): (assets/name).write_bytes(body)
    session.sandbox('aapt2-link',ns,[i.SDK/'aapt2','link','-I',i.JAR,'--manifest','/src/AndroidManifest.xml',
                    '-A','/out/assets','-o','/out/base.apk'])
    # Incremental packing does not emit local paths/mtimes or duplicate ZIP entries.
    with zipfile.ZipFile(out/'base.apk') as base, zipfile.ZipFile(out/'unsigned.apk','x') as z:
        names=base.namelist()
        expected={'AndroidManifest.xml','resources.arsc','assets/silero-direct.mnn'}|{'assets/'+n for n in notices}
        i.check(len(names)==len(expected) and set(names)==expected,'unexpected aapt2 base inventory '+repr(names))
        def put(name, data, compress=zipfile.ZIP_STORED):
            zi=zipfile.ZipInfo(name,date_time=(1980,1,1,0,0,0))
            zi.compress_type=compress
            zi.create_system=3
            zi.external_attr=(stat.S_IFREG|0o644)<<16
            z.writestr(zi,data)
        for n in sorted(names):
            data=base.read(n)
            if n in expected_notices:
                i.check(i.asset_pin(data)==expected_notices[n],'aapt2 changed notice before signing: '+n)
            if n=='assets/silero-direct.mnn':
                i.check(i.sha_bytes(data)==i.MODEL_SHA,'aapt2 changed model before signing')
            put(n,data,zipfile.ZIP_DEFLATED if n.startswith('assets/') else zipfile.ZIP_STORED)
        put('classes.dex',(out/'dex/classes.dex').read_bytes())
        put('lib/arm64-v8a/'+i.ELF.name,i.assets["elf"].read_bytes())
        put('lib/arm64-v8a/'+c.JNI,(out/c.JNI).read_bytes())
    session.sandbox('zipalign',ns,[i.SDK/'zipalign','-P','16','4','/out/unsigned.apk','/out/aligned.apk'])
    c.apk_entries(out/'aligned.apk',out/'dex/classes.dex',out/c.JNI,expected_notices)
    session.sandbox('ephemeral-sign',ns,[i.PY,'-I','-B','-S','/src/sign_ephemeral.py',i.JDK,i.SDK/'lib/apksigner.jar',
                    '/out/aligned.apk','/out/'+c.APK_NAME],60)
