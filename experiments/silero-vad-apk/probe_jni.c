/* Argument ABI is the private Java native; no model path or PCM crosses JNI. */
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>
#include "org_llmasr_vadexperiment_ProbeActivity.h"

#if !defined(__ANDROID__) || !defined(__aarch64__) || __ANDROID_API__ != 29
#error This probe requires Android arm64 API29
#endif

extern int vad_experiment_evaluate_v1(const char *, const uint8_t *, size_t, double);

enum { SAMPLES = 1537, MODEL_BYTES = 1255144 };

JNIEXPORT jint JNICALL Java_org_llmasr_vadexperiment_ProbeActivity_evaluateFixed(
        JNIEnv *env, jclass type, jint fd, jint sample_case) {
    (void)env;
    (void)type;
    if (fd < 0 || (sample_case != 0 && sample_case != 1)) return -1;
    int flags = fcntl(fd, F_GETFL);
    struct stat info;
    if (flags < 0 || (flags & O_ACCMODE) != O_RDONLY || fstat(fd, &info) != 0 ||
        !S_ISREG(info.st_mode) || info.st_nlink != 0 || info.st_size != MODEL_BYTES) return -1;

    /* Java hashed this open, read-only, unlinked inode just before the call.
       Reopen exactly its fd through procfs (never a caller-supplied path).
       Android procfs access is not assumed to have been runtime-verified. */
    char model_path[48];
    int length = snprintf(model_path, sizeof(model_path), "/proc/self/fd/%d", fd);
    if (length < 0 || (size_t)length >= sizeof(model_path)) return -1;
    uint8_t pcm[2 * SAMPLES] = {0};
    if (sample_case == 1) {
        for (unsigned i = 0; i < SAMPLES; ++i) {
            int triangle = (int)(i % 128u);
            if (triangle >= 64) triangle = 127 - triangle;
            uint16_t sample = (uint16_t)((triangle - 32) * 375);
            pcm[2u * i] = (uint8_t)sample;
            pcm[2u * i + 1u] = (uint8_t)(sample >> 8);
        }
    }
    return vad_experiment_evaluate_v1(model_path, pcm, sizeof(pcm), 0.5);
}
