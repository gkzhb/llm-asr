# Runs in MNN's directory after all of its normal build configuration.
if(NOT ANDROID OR NOT ANDROID_ABI STREQUAL "arm64-v8a" OR
   NOT ANDROID_PLATFORM STREQUAL "android-29" OR NOT ANDROID_STL STREQUAL "c++_static")
    message(FATAL_ERROR "Qwen artifact requires Android29 arm64 with one static C++ runtime")
endif()
if(NOT MNN_KLEIDIAI OR NOT EXISTS "${KLEIDIAI_SRC_DIR}/kai")
    message(FATAL_ERROR "Verified KleidiAI source is required; no download/degradation allowed")
endif()
# Keep MNN_BUILD_SHARED_LIBS=ON so original MNN object compilation is unchanged;
# consume its OBJECT targets, not its DSO or a static build with different defines.
add_library(qwen_mnn_dummy OBJECT "${CMAKE_CURRENT_SOURCE_DIR}/cmake/dummy.cpp")
set(qwen_objects ${MNN_OBJECTS_TO_LINK} $<TARGET_OBJECTS:qwen_mnn_dummy>)
# Candidate target ownership ledger; exact generated closure is reviewed at the
# separately authorized configure gate, never guessed from a historical count.
set(qwen_target_entries "")
foreach(qwen_expr IN LISTS MNN_OBJECTS_TO_LINK)
    if(NOT qwen_expr MATCHES "^\\$<TARGET_OBJECTS:([^>]+)>$")
        message(FATAL_ERROR "Unrecognized MNN object target expression")
    endif()
    set(qwen_target "${CMAKE_MATCH_1}")
    string(APPEND qwen_target_entries "${qwen_target}\t$<JOIN:$<TARGET_OBJECTS:${qwen_target}>,\n${qwen_target}\t>\n")
endforeach()
file(GENERATE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/qwen-target-object-paths.txt"
    CONTENT "${qwen_target_entries}qwen_mnn_dummy\t$<JOIN:$<TARGET_OBJECTS:qwen_mnn_dummy>,\nqwen_mnn_dummy\t>\n")
file(GENERATE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/qwen-objects.txt"
    CONTENT "$<JOIN:${qwen_objects},\n>\n")
find_package(Python3 REQUIRED COMPONENTS Interpreter)
file(STRINGS "${CMAKE_CURRENT_BINARY_DIR}/melo-native/melo-objects.txt" qwen_melo_link_objects)
if(NOT qwen_melo_link_objects)
    message(FATAL_ERROR "Verified MeloTTS native build is required")
endif()
add_custom_command(
    OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/artifact/libqwen_asr_jni.so"
           "${CMAKE_CURRENT_BINARY_DIR}/artifact/native-link-provenance.json"
    BYPRODUCTS "${CMAKE_CURRENT_BINARY_DIR}/artifact/native-link.map"
               "${CMAKE_CURRENT_BINARY_DIR}/artifact/native-link.rsp"
               "${CMAKE_CURRENT_BINARY_DIR}/artifact/native-link-driver.txt"
               "${CMAKE_CURRENT_BINARY_DIR}/artifact/native-dynamic-exports.map"
    COMMAND "${Python3_EXECUTABLE}" "${QWEN_LINK_SCRIPT}"
        --objects "${CMAKE_CURRENT_BINARY_DIR}/qwen-objects.txt"
        --compiler "${QWEN_COMPILER}" --source "${QWEN_JNI_SOURCE}"
        --mnn-source "${CMAKE_CURRENT_SOURCE_DIR}" --header "${QWEN_JNI_HEADER}"
        --output "${CMAKE_CURRENT_BINARY_DIR}/artifact/libqwen_asr_jni.so"
    DEPENDS ${qwen_objects} ${qwen_melo_link_objects} "${QWEN_LINK_SCRIPT}" "${QWEN_JNI_SOURCE}" "${QWEN_JNI_HEADER}"
            "${CMAKE_CURRENT_BINARY_DIR}/melo-native/melo-objects.txt"
            "${CMAKE_CURRENT_BINARY_DIR}/melo-native/CMakeCache.txt"
            "${CMAKE_CURRENT_BINARY_DIR}/melo-native/compile_commands.json"
            "${CMAKE_CURRENT_BINARY_DIR}/jni-check/headers/org_llmasr_minimal_tts_JniMeloSynthesis.h"
            "${CMAKE_CURRENT_LIST_DIR}/../../scripts/melo_object_binding.py"
            "${CMAKE_CURRENT_LIST_DIR}/../../scripts/native_build_lease.py"
            "${CMAKE_CURRENT_LIST_DIR}/../../scripts/prepare-melo-sources.py"
            "${CMAKE_CURRENT_LIST_DIR}/../tts/source-lock.json"
            "${CMAKE_CURRENT_LIST_DIR}/../tts/dynamic-exports.txt"
            "${CMAKE_CURRENT_LIST_DIR}/../../scripts/native_dynamic_abi.py"
            "${CMAKE_CURRENT_LIST_DIR}/../apk/model_graph_policy.h"
            "${CMAKE_CURRENT_LIST_DIR}/../apk/silero_observation.h"
            "${CMAKE_CURRENT_LIST_DIR}/../object-inventory.json"
            "${CMAKE_CURRENT_LIST_DIR}/../../scripts/native_object_inventory.py"
    VERBATIM)
add_custom_target(qwen_asr_artifact DEPENDS
    "${CMAKE_CURRENT_BINARY_DIR}/artifact/libqwen_asr_jni.so"
    "${CMAKE_CURRENT_BINARY_DIR}/artifact/native-link-provenance.json")
