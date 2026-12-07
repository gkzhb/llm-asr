#!/usr/bin/env bash
# Offline compilation only: run prepare-native-sources.py separately first.
set -euo pipefail
: "${ANDROID_NDK_ROOT:?Use Nix apk shell}"
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
sources=${1:?Usage: build-native-artifact.sh PREPARED_SOURCES BUILD_DIR}
build=${2:?Usage: build-native-artifact.sh PREPARED_SOURCES BUILD_DIR}
# Reject symlinks/traversal before realpath or creating/deleting output files.
python3 - "$sources" "$build" <<'PY'
import importlib.util,sys
from pathlib import Path
s=importlib.util.spec_from_file_location('sources','scripts/prepare-native-sources.py');m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
m.validate(Path(sys.argv[1]));build=Path(sys.argv[2]);m.safe_path(build)
if build.exists() and any(p.is_symlink() for p in build.rglob('*')):
    raise SystemExit('Native build descendants must not be symlinks')
PY
sources=$(realpath "$sources")
mkdir -p "$build"
build=$(realpath "$build")
exec 9>"$build/.artifact-build.lock"
flock -x 9
# Nested Python/CMake/link readers validate and borrow this exact inherited lease.
export LLM_ASR_NATIVE_BUILD_LOCK_FD=9
# Retire only owned Kotlin/JNI evidence under the inherited actual build lease,
# before compile-jni-object.sh recreates its exact temporary class/header tree.
python3 -B scripts/melo_kotlin_compilation.py --build "$build" --lock-fd 9 --prepare-only
python3 scripts/prepare-native-sources.py --check --output "$sources"
export JNI_MNN_SOURCE="$sources/mnn" JNI_CHECK_OUT="$build/jni-check"
bash scripts/compile-jni-object.sh
melo_sources="$root/.work/melo-sources-v2"
python3 -B - "$melo_sources" <<'PY'
import importlib.util, sys
from pathlib import Path
spec = importlib.util.spec_from_file_location('melo_sources', 'scripts/prepare-melo-sources.py')
module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
module.validate(Path(sys.argv[1]))
PY
python3 -B scripts/melo_kotlin_compilation.py --build "$build" --lock-fd 9 --compile-only
python3 -B scripts/generate-melo-jni-header.py --classes "$build/jni-check/classes" \
    --source android/app/src/org/llmasr/minimal/tts/JniMeloSynthesis.kt \
    --header "$build/jni-check/headers/org_llmasr_minimal_tts_JniMeloSynthesis.h" \
    --compilation "$build/melo-kotlin-compilation/compilation.json" --lock-fd 9
cmake -S "$root/native/tts" -B "$build/melo-native" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_EXPORT_COMPILE_COMMANDS=ON \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static \
    -DQWEN_MELO_MNN="$sources/mnn" -DQWEN_MELO_SOURCES="$melo_sources" \
    -DQWEN_MELO_JNI_HEADER="$build/jni-check/headers/org_llmasr_minimal_tts_JniMeloSynthesis.h"
cmake --build "$build/melo-native" --parallel 2 --target qwen_melo_tts
mkdir -p "$build/.cmake/api/v1/query"
touch "$build/.cmake/api/v1/query/codemodel-v2"
cmake -S "$sources/mnn" -B "$build" -G Ninja \
  -DCMAKE_POLICY_VERSION_MINIMUM=3.5 -DCMAKE_BUILD_TYPE=Release -DCMAKE_EXPORT_COMPILE_COMMANDS=ON \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static \
  -DMNN_BUILD_LLM=ON -DMNN_BUILD_LLM_OMNI=ON -DMNN_BUILD_AUDIO=ON \
  -DMNN_BUILD_OPENCV=OFF -DMNN_BUILD_TOOLS=OFF -DMNN_BUILD_TEST=OFF \
  -DMNN_LLM_BUILD_DEMO=OFF -DMNN_LLM_BUILD_TEST=OFF -DBUILD_MLS=OFF \
  -DMNN_LOW_MEMORY=ON -DMNN_SUPPORT_TRANSFORMER_FUSE=ON \
  -DMNN_OPENCL=ON -DMNN_OPENCL_SIZE_CUT=OFF -DMNN_VULKAN=OFF \
  -DMNN_ASR_CHECKED_TERMINAL_EXCEPTIONS=ON -DMNN_BUILD_DEMO=OFF -DMNN_BUILD_SHARED_LIBS=ON \
  -DLLM_SUPPORT_HTTP_RESOURCE=OFF -DMNN_SEP_BUILD=OFF \
  -DMNN_BUILD_FOR_ANDROID_COMMAND=ON -DMNN_BUILD_CONVERTER=OFF \
  -DMNN_KLEIDIAI=ON -DKLEIDIAI_SRC_DIR="$sources/kleidiai" \
  -DCMAKE_PROJECT_MNN_INCLUDE="$root/native/cmake/mnn-artifact.cmake" \
  -DQWEN_ARTIFACT_FINALIZER="$root/native/cmake/finalize-mnn.cmake" \
  -DQWEN_LINK_SCRIPT="$root/scripts/link-native-artifact.py" \
  -DQWEN_JNI_SOURCE="$root/native/apk/asr_jni.cpp" \
  -DQWEN_JNI_HEADER="$build/jni-check/headers/org_llmasr_minimal_asr_JniNativeTranscription.h" \
  -DQWEN_COMPILER="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang++"
cmake --build "$build" --parallel 2 --target qwen_asr_artifact
# Independent native byte/config/ELF/provenance gate; no expected hash rewrite.
python3 scripts/verify-native-artifact.py --build "$build" --sources "$sources" --lock-fd 9
