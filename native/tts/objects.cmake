if(NOT ANDROID OR NOT ANDROID_ABI STREQUAL "arm64-v8a" OR
   NOT ANDROID_PLATFORM STREQUAL "android-29" OR NOT ANDROID_STL STREQUAL "c++_static")
    message(FATAL_ERROR "MeloTTS requires Android29 arm64 in the existing single-DSO application")
endif()
# Minimal MeloTTS closure: no upstream build scripts, no fetch and no second DSO.
set(melo_vendor "${QWEN_MELO_SOURCES}")
set(melo_sherpa "${melo_vendor}/sherpa-mnn/csrc")
set(melo_fst "${melo_vendor}/openfst-sherpa-onnx-2024-06-19/src")
set(melo_kaldi "${melo_vendor}/kaldifst-1.7.11")
set(melo_jieba "${melo_vendor}/cppjieba-sherpa-onnx-2024-04-19")
set(melo_local "${CMAKE_CURRENT_LIST_DIR}")
foreach(required QWEN_MELO_MNN QWEN_MELO_SOURCES QWEN_MELO_JNI_HEADER)
    if(NOT IS_ABSOLUTE "${${required}}" OR NOT EXISTS "${${required}}")
        message(FATAL_ERROR "Missing verified MeloTTS build input: ${required}")
    endif()
endforeach()
add_library(qwen_melo_tts OBJECT
    "${melo_local}/melo_synthesis.cpp" "${melo_local}/melo_jni.cpp"
    "${melo_sherpa}/melo-tts-lexicon.cc" "${melo_sherpa}/file-utils.cc" "${melo_sherpa}/lexicon.cc"
    "${melo_sherpa}/symbol-table.cc" "${melo_sherpa}/text-utils.cc"
    "${melo_kaldi}/kaldifst/csrc/text-normalizer.cc"
    "${melo_fst}/lib/compat.cc" "${melo_fst}/lib/flags.cc" "${melo_fst}/lib/fst.cc"
    "${melo_fst}/lib/properties.cc" "${melo_fst}/lib/symbol-table.cc" "${melo_fst}/lib/util.cc"
    "${melo_fst}/lib/symbol-table-ops.cc" "${melo_fst}/lib/mapped-file.cc" "${melo_fst}/lib/weight.cc")
set_target_properties(qwen_melo_tts PROPERTIES POSITION_INDEPENDENT_CODE ON CXX_STANDARD 17 CXX_EXTENSIONS OFF)
target_compile_options(qwen_melo_tts PRIVATE -ffunction-sections -fdata-sections -fexceptions -fvisibility=hidden -fvisibility-inlines-hidden)
target_include_directories(qwen_melo_tts PRIVATE "${QWEN_MELO_MNN}/include" "${melo_vendor}"
    "${melo_fst}/include" "${melo_kaldi}" "${melo_jieba}/include" "${melo_jieba}/deps/limonp/include")
set_source_files_properties("${melo_local}/melo_jni.cpp" PROPERTIES COMPILE_OPTIONS "-include;${QWEN_MELO_JNI_HEADER}")
file(GENERATE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/melo-objects.txt"
    CONTENT "$<JOIN:$<TARGET_OBJECTS:qwen_melo_tts>,\n>\n")
