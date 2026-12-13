// Test-only JNI stub: deliberately fail two output allocation contracts.
#include <jni.h>

#ifdef MELO_WRONG_SYMBOL
#define MELO_ENTRY Java_org_llmasr_minimal_tts_JniMeloSynthesis_wrongNative
#else
#define MELO_ENTRY Java_org_llmasr_minimal_tts_JniMeloSynthesis_generateNative
#endif
extern "C" JNIEXPORT jshortArray JNICALL
MELO_ENTRY(JNIEnv* env, jclass, jbyteArray, jbyteArray text, jint, jboolean, jobject cancelled) {
    // Observable only from a real resolved JNI entry, before either exception.
    jclass supplier = env->GetObjectClass(cancelled);
    if (!supplier) return nullptr;
    jmethodID call = env->GetMethodID(supplier, "getAsBoolean", "()Z");
    if (call) env->CallBooleanMethod(cancelled, call);
    env->DeleteLocalRef(supplier);
    if (env->ExceptionCheck()) return nullptr;
    jbyte first = 0;
    env->GetByteArrayRegion(text, 0, 1, &first);
    if (env->ExceptionCheck()) return nullptr;
    const char* type = first == 'j' ? "java/lang/OutOfMemoryError" : "java/io/IOException";
    jclass error = env->FindClass(type);
    if (error) env->ThrowNew(error, first == 'j' ? "JNI-JVM-ALLOCATION" : "JNI-NATIVE-ALLOCATION");
    return nullptr;
}
