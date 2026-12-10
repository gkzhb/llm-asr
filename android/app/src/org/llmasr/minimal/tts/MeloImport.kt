package org.llmasr.minimal.tts

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.function.BooleanSupplier

/** Owns external provider I/O separately from the native inference owner. */
internal class MeloImport(
    private val store: MeloModelStore,
    private val worker: Executor,
    private val changed: Runnable,
) {
    private class Attempt(var cancelled: Boolean = false, var publishing: Boolean = false)
    private val admission = Any()
    private var active: Attempt? = null
    @Volatile private var present = false
    @Volatile private var message = "正在检查 MeloTTS 模型…"

    init { worker.execute(::inspect) }

    private fun inspect() {
        present = try { store.present() } catch (_: IOException) { false } catch (_: RuntimeException) { false }
        synchronized(admission) {
            if (active == null) message = if (present) "已找到 MeloTTS 模型；朗读时复核。" else "请先安装 MeloTTS 模型包。"
        }
        changed.run()
    }

    fun present(): Boolean = present
    fun message(): String = message
    fun busy(): Boolean = synchronized(admission) { active != null }

    // visible is a nonblocking token read; environment may call system services.
    fun install(source: MeloModelStore.Open, visible: BooleanSupplier, environment: BooleanSupplier): Boolean {
        val owner = Attempt()
        synchronized(admission) {
            if (active != null || present || !visible.asBoolean) return false
            active = owner
            message = "正在校验并安装 MeloTTS 模型…"
        }
        changed.run()
        return try {
            worker.execute { importModel(owner, source, visible, environment) }
            true
        } catch (_: RejectedExecutionException) {
            finish(owner, "无法开始安装 MeloTTS 模型。")
            false
        }
    }

    fun cancel() {
        val cancelled = synchronized(admission) {
            val owner = active
            if (owner != null && !owner.cancelled && !owner.publishing) {
                owner.cancelled = true
                message = "已取消安装，等待文件读取结束。转写仍可用。"
                true
            } else false
        }
        if (cancelled) changed.run()
    }

    private fun checkpoint(owner: Attempt, visible: BooleanSupplier, environment: BooleanSupplier, publish: Boolean) {
        if (!visible.asBoolean || !environment.asBoolean) throw CancellationException()
        synchronized(admission) {
            if (active !== owner || owner.cancelled || !visible.asBoolean) throw CancellationException()
            if (publish) owner.publishing = true
        }
    }

    private fun importModel(owner: Attempt, source: MeloModelStore.Open, visible: BooleanSupplier, environment: BooleanSupplier) {
        var result = "MeloTTS 未安装：请检查存储和所选模型包。"
        try {
            store.install(source, { checkpoint(owner, visible, environment, false) },
                { checkpoint(owner, visible, environment, true) })
            present = true
            result = "MeloTTS 模型已安装。"
        } catch (_: CancellationException) {
            result = "已取消安装 MeloTTS。"
        } catch (failure: MeloModelStore.Failure) {
            result = failure.kind.status
        } catch (_: IOException) {
            // Provider/OS information remains private.
        } catch (_: RuntimeException) {
            // Provider/OS information remains private.
        } catch (_: LinkageError) {
            // Provider/OS information remains private.
        } finally {
            finish(owner, result)
        }
    }

    private fun finish(owner: Attempt, result: String) {
        synchronized(admission) {
            if (active !== owner) return
            active = null
            message = if (!owner.publishing && owner.cancelled) "已取消安装 MeloTTS。" else result
        }
        changed.run()
    }
}
