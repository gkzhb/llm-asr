package org.llmasr.minimal.model

import java.io.IOException
import java.nio.charset.StandardCharsets

/** Closed execution policy. Neither model proof nor device capability. */
enum class InferenceBackend(@JvmField val code: Int, @JvmField val id: String) {
    CPU(0, "cpu"), OPENCL(1, "opencl");
    data class Selection(@JvmField val backend: InferenceBackend, @JvmField val revision: Long,
                         @JvmField val warning: Boolean = false,
                         @JvmField val persistenceUncertain: Boolean = false)
    interface Store {
        @Throws(Exception::class) fun read(): String?
        @Throws(Exception::class) fun commit(value: String): Boolean
    }
    class Settings(private val store: Store) {
        @Volatile private var current = Selection(CPU, 0)
        private var loaded = false // shared worker only
        fun snapshot(): Selection = current
        fun requireConfirmed() { if (current.persistenceUncertain) throw IOException(PERSISTENCE_UNCERTAIN) }
        fun load() {
            if (loaded) return
            val next = try {
                when (store.read()) { null, "cpu" -> Selection(CPU, 0); "opencl" -> Selection(OPENCL, 0); else -> Selection(CPU, 0, true) }
            } catch (failure: Exception) { Selection(CPU, 0, true) }
            current = next; loaded = true
        }
        /** Caller must hold shared worker admission. Allocate publication before durable IO. */
        fun change(next: InferenceBackend, release: () -> Unit): Boolean {
            val old = current
            if (next == old.backend && !old.persistenceUncertain) return false
            if (old.revision == Long.MAX_VALUE) throw IOException("推理设置修订已耗尽，请完整重启进程")
            val publication = Selection(next, old.revision + 1)
            val uncertain = Selection(old.backend, old.revision, true, true)
            release()
            // Failed SharedPreferences writes can already have mutated memory or
            // queued disk IO. A reread never proves rollback or durable recovery.
            current = uncertain
            val saved = try {
                if (old.persistenceUncertain) store.read() // observe; only rewrite confirms recovery
                store.commit(next.id)
            } catch (failure: Exception) { false }
            if (!saved) throw IOException(PERSISTENCE_UNCERTAIN)
            current = publication
            return true
        }
    }
    companion object {
        const val PERSISTENCE_UNCERTAIN = "推理设置持久化状态未确认；已暂停推理。请在推理设置中明确选择并重试保存，确认成功后重新准备；重启后的选择可能变化。"
    }
    /** Strict finite metadata: exact ASCII records, never arbitrary loader/driver text. */
    class Report private constructor(@JvmField val requested: InferenceBackend,
        @JvmField val actualPrimary: InferenceBackend, @JvmField val disposed: Boolean) {
        fun status(): String = if (requested == CPU) "实际主运行时：CPU；驻留复用" else
            "上次主运行时：OpenCL；CPU 音频编码；算子可能回退 CPU；实例已释放"
        companion object {
            @JvmStatic fun parse(bytes: ByteArray?, expected: InferenceBackend): Report {
                val text = when (expected) {
                    CPU -> "v1 cpu cpu cpu resident 0"
                    OPENCL -> "v1 opencl opencl cpu oneshot 1"
                }
                if (bytes == null || !bytes.contentEquals(text.toByteArray(StandardCharsets.US_ASCII)))
                    throw IOException("推理运行时报告无效；OpenCL 不可用或实际主运行时不符，请选择 CPU")
                return Report(expected, expected, expected == OPENCL)
            }
        }
    }
}
