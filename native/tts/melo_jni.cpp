#include "melo_synthesis.h"

#include <jni.h>
#include <new>
#include <stdexcept>
#include <string>
#include <type_traits>

namespace {

struct JavaError {};

void report(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass(type);
    if (cls) {
        env->ThrowNew(cls, message);
        env->DeleteLocalRef(cls);
    }
}

std::string bytes(JNIEnv* env, jbyteArray value, std::size_t limit) {
    if (!value) throw std::invalid_argument("missing MeloTTS input");
    const auto size = env->GetArrayLength(value);
    if (size < 1 || std::size_t(size) > limit) throw std::invalid_argument("MeloTTS input size");
    std::string result(size, '\0');
    env->GetByteArrayRegion(value, 0, size, reinterpret_cast<jbyte*>(result.data()));
    if (env->ExceptionCheck()) throw JavaError{};
    return result;
}

} // namespace

extern "C" JNIEXPORT jshortArray JNICALL
Java_org_llmasr_minimal_tts_JniMeloSynthesis_generateNative(JNIEnv* env, jclass, jbyteArray root_bytes,
                                                           jbyteArray text_bytes, jint pause_ms, jboolean provider, jobject control) {
    try {
        const auto root = bytes(env, root_bytes, 4096);
        const auto text = bytes(env, text_bytes, provider == JNI_TRUE ? 3072 : 576);
        static constexpr char suffix[] = "/melo-zh-en-mnn-fp16-v1";
        if (root.find('\0') != std::string::npos || root.size() <= sizeof(suffix) - 1 ||
            root.compare(root.size() - (sizeof(suffix) - 1), sizeof(suffix) - 1, suffix) != 0 || !control)
            throw std::invalid_argument("MeloTTS source contract");
        jclass cls = env->GetObjectClass(control);
        if (!cls) throw JavaError{};
        auto cancelled = env->GetMethodID(cls, "getAsBoolean", "()Z");
        env->DeleteLocalRef(cls);
        if (!cancelled || env->ExceptionCheck()) throw JavaError{};
        auto pcm = llmasr::tts::synthesize_melo(root, text, [&] {
            jboolean result = env->CallBooleanMethodA(control, cancelled, nullptr);
            if (env->ExceptionCheck()) throw JavaError{};
            return result == JNI_TRUE;
        }, pause_ms, provider == JNI_TRUE);
        static_assert(std::is_same_v<int16_t, jshort>);
        if (pcm.empty() || pcm.size() > 44100u * (provider == JNI_TRUE ? 120u : 30u)) throw std::invalid_argument("MeloTTS output size");
        auto out = env->NewShortArray(static_cast<jsize>(pcm.size()));
        if (!out) return nullptr; // Java request owner handles the bounded output allocation failure.
        env->SetShortArrayRegion(out, 0, static_cast<jsize>(pcm.size()), pcm.data());
        return env->ExceptionCheck() ? nullptr : out;
    } catch (const llmasr::tts::MeloCancelled&) {
        report(env, "java/util/concurrent/CancellationException", "MeloTTS stopped");
    } catch (const std::bad_alloc&) {
        report(env, "java/io/IOException", "MeloTTS memory allocation failed");
    } catch (...) {
        // Third-party error strings can contain private paths or transcript text.
        report(env, "java/io/IOException", "MeloTTS synthesis failed");
    }
    return nullptr;
}
