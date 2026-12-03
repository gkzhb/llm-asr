#!/usr/bin/env python3
"""Actual bridge compiled with real JNI/Llm headers; controlled port only."""
from pathlib import Path
import argparse,os,subprocess,sys,json
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT/'tests'))
from mixed_compiler_lifecycle import run
p=argparse.ArgumentParser();p.add_argument('--evidence',type=Path,required=True);p.add_argument('--mutants',action='store_true');args=p.parse_args();out=args.evidence.resolve();out.mkdir(parents=True,exist_ok=False)
source=Path(os.environ.get('JNI_MNN_SOURCE',ROOT/'.work/lz8-native/sources/mnn')).resolve()
frozen=Path(os.environ.get('MNN_CLEANUP_HOST_BUILD',ROOT/'.work/lz8-native/host-build')).resolve()
# Bind every consumed bridge/header/library input, not only a controller summary.
import hashlib
input_paths=[ROOT/'native/apk/asr_jni.cpp',ROOT/'native/apk/model_graph_policy.h',ROOT/'native/apk/silero_observation.h',ROOT/'tests/native_residency_bridge_probe.cpp',Path(__file__),source/'transformers/llm/engine/include/llm/llm.hpp',source/'transformers/llm/engine/src/llmconfig.hpp',frozen/'mnn/libllm.so',frozen/'mnn/libMNN.so',frozen/'mnn/express/libMNN_Express.so']
input_paths+=sorted((source/'schema/current').glob('*.h'))+sorted((source/'3rd_party/flatbuffers/include/flatbuffers').glob('*.h'))
(out/'inputs.json').write_text(json.dumps({str(x.relative_to(ROOT)):hashlib.sha256(x.read_bytes()).hexdigest()for x in input_paths},indent=2)+'\n')
require=lambda v,m:None if v else (_ for _ in ()).throw(RuntimeError(m))
require(source.is_dir() and (frozen/'mnn/libllm.so').is_file(),'prepared audited host libs unavailable; not permission to rebuild/download')
require('completeAsrRequest' in (source/'transformers/llm/engine/include/llm/llm.hpp').read_text(),
        'fresh resident ABI source required; do not pair old14 libraries with new headers')
# A matching header alone is insufficient: require actual new symbol in this host lib.
abi=run(['nm','-D','-C',str(frozen/'mnn/libllm.so')],out,'host-abi-symbols',30)
require(abi.returncode==0 and b'MNN::Transformer::Llm::completeAsrRequest()' in abi.stdout,
        'matching rebuilt resident host library required; no stale ABI substitution')
java=Path(os.environ['JAVA_HOME'])
cmd=['c++','-std=c++17','-fno-rtti','-O1',str(ROOT/'tests/native_residency_bridge_probe.cpp'),'-o',str(out/'probe')]
for inc in [java/'include',java/'include/linux',source/'include',source/'transformers/llm/engine/include',source/'transformers/llm/engine/src',source/'3rd_party',source/'schema/current',source/'3rd_party/flatbuffers/include']:cmd+=['-I'+str(inc)]
for d in [frozen/'mnn',frozen/'mnn/express',frozen/'mnn/tools/audio',frozen/'mnn/tools/cv']:cmd+=['-L'+str(d),'-Wl,-rpath,'+str(d)]
cmd+=['-lllm','-lMNN_Express','-lMNN','-pthread','-ldl']
r=run(cmd,out,'compile',900);require(r.returncode==0,'actual bridge compile/link failed: '+r.stderr.decode())
cases=['normal','unprepared','loadfail','allocation','copy','utf','pending','response','cleanup','cleanupthrow','callback',
       'reentry-1-release','reentry-2-prepare','reentry-2-request','reentry-3-release','reentry-4-prepare','reentry-4-request','legacy','thread-serial',
       'gpu-normal','gpu-unconfirmed','gpu-terminal-failure','gpu-allocation','gpu-copy',
       'gpu-foreign-worker','gpu-report-allocation','gpu-report-copy',
       'gpu-report-allocation-terminal','gpu-report-copy-terminal',
       'context','context-reject','context-audio-failure','gpu-context','gpu-context-unconfirmed']
require(len(cases)==34 and len(set(cases))==34,'exact bridge inventory: existing 29 + five contextual cases')
for c in cases:
 r=run([str(out/'probe'),c],out,c,60);require(r.returncode==0,'bridge control failed '+c+': '+r.stderr.decode());print(r.stdout.decode(),end='')
mutant_results=[]
if args.mutants:
 bridge=(ROOT/'native/apk/asr_jni.cpp').read_text()
 # Actual production copy only; no product edit. Restore recompiles each domain.
 report_start=bridge.index('Java_org_llmasr_minimal_asr_JniNativeTranscription_executionReportNative(')
 report_end=bridge.index('Java_org_llmasr_minimal_asr_JniNativeTranscription_releaseNative(',report_start)
 original_guard='if (gpu_resident && gpu_resident->worker != std::this_thread::get_id())'
 report_guard='        EvictUnlessCommitted guard;'
 variants=[('worker',bridge.replace(original_guard,'if (false && gpu_resident && gpu_resident->worker != std::this_thread::get_id())'),['gpu-foreign-worker'],'GPU_FOREIGN_WORKER_MUST_REJECT')]
 section=bridge[report_start:report_end]
 require(section.count(report_guard)==1,'unique actual report guard anchor')
 early=section.replace(report_guard,report_guard+' guard.committed=true; // test mutant commits before report allocation/copy')
 mutated=bridge[:report_start]+early+bridge[report_end:]
 variants += [('report-allocation',mutated,['gpu-report-allocation','gpu-report-allocation-terminal'],'GPU_REPORT_FAILURE_CHECKED_EVICTION_REQUIRED'),
              ('report-copy',mutated,['gpu-report-copy','gpu-report-copy-terminal'],'GPU_REPORT_FAILURE_CHECKED_EVICTION_REQUIRED')]
 for label,body,selected,diagnostic in variants:
  require(body!=bridge,'mutant actual source delta missing')
  copy=out/(label+'-asr_jni.cpp');copy.write_text(body)
  binary=out/(label+'-probe');mutcmd=list(cmd);mutcmd[mutcmd.index('-o')+1]=str(binary)
  mutcmd+=['-I'+str(ROOT/'native/apk'),'-DLLM_ASR_BRIDGE_SOURCE='+json.dumps(str(copy))]
  r=run(mutcmd,out,label+'-compile',900);require(r.returncode==0,'mutant compile not a behavior red: '+r.stderr.decode())
  # First selected ordinary reportfault gives precise outer failure before any
  # quarantine-specific assertion. Terminal variants are covered by green matrix.
  r=run([str(binary),selected[0]],out,label+'-red',60)
  require(r.returncode==1 and ('ASSERTION: '+diagnostic) in r.stderr.decode(),'missing precise compiled mutation failure '+label+': '+r.stderr.decode())
  restored=out/(label+'-restored');restore=list(cmd);restore[restore.index('-o')+1]=str(restored)
  r=run(restore,out,label+'-restore-compile',900);require(r.returncode==0,'restore compile failed '+r.stderr.decode())
  for case in selected:
   r=run([str(restored),case],out,label+'-restore-'+case,60);require(r.returncode==0,'restore runtime failed '+r.stderr.decode())
  mutant_results.append({'domain':label,'cases':selected,'compile_exit':0,'precise_runtime_exit':1,'diagnostic':diagnostic,'restored_compile_exit':0,'restored_runtime_exit':0,'production_copy_sha256':hashlib.sha256(copy.read_bytes()).hexdigest()})
(out/'verification.json').write_text(json.dumps({'cases':cases,'mutants':mutant_results,'actual_bridge':True,'real_JNI_and_patched_Llm_header':True,'controlled_engine_port_only':True,'actual_ASR_Android':False},indent=2)+'\n')
print('PASS actual JNI bridge controlled fail-closed matrix; not Android/Llm inference')
