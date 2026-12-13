package org.llmasr.minimal.tts

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.function.BooleanSupplier

/** Same application DSO and worker as ASR; no new third-party library loader. */
class JniMeloSynthesis private constructor() {
    companion object {
        // @JvmStatic keeps the existing jclass JNI entry and exact descriptor.
        @JvmStatic
        @Throws(IOException::class)
        private external fun generateNative(root: ByteArray, text: ByteArray, pauseMs: Int, provider: Boolean, cancelled: BooleanSupplier): ShortArray

        @JvmStatic
        @Throws(IOException::class)
        fun generate(verifiedRoot: Path, text: ByteArray, cancelled: BooleanSupplier): ShortArray {
            return generate(verifiedRoot, text, 0, cancelled)
        }

        @JvmStatic
        @Throws(IOException::class)
        fun generate(verifiedRoot: Path, text: ByteArray, pauseMs: Int, cancelled: BooleanSupplier): ShortArray {
            return generate(verifiedRoot, text, pauseMs, false, cancelled)
        }

        @JvmStatic
        @Throws(IOException::class)
        fun generate(verifiedRoot: Path, text: ByteArray, pauseMs: Int, provider: Boolean, cancelled: BooleanSupplier): ShortArray {
            require(pauseMs in 0..200 && pauseMs % 25 == 0)
            System.loadLibrary("qwen_asr_jni")
            val path = verifiedRoot.toString().toByteArray(StandardCharsets.UTF_8)
            return try {
                generateNative(path, text, pauseMs, provider, cancelled)
            } catch (_: OutOfMemoryError) {
                // Native RAII has unwound before the bounded JVM result allocation.
                throw IOException("朗读所需内存不足。")
            }
        }
    }
}
