package org.llmasr.minimal.tts

import org.llmasr.minimal.task.TaskCoordinator
import java.io.IOException
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier

/** One foreground caller and the shared inference worker. Cancellation never releases the worker. */
class MeloReadAloud(
    private val tasks: TaskCoordinator,
    private val synthesis: Synthesis,
    private val playback: Playback,
    private val changed: Runnable,
) {
    enum class State { IDLE, GENERATING, PLAYING, STOPPING, STOPPED, DONE, FAILED }
    fun interface Synthesis {
        @Throws(Exception::class)
        fun generate(text: ByteArray, cancelled: BooleanSupplier): ShortArray
    }
    fun interface Playback {
        @Throws(IOException::class)
        fun play(samples: ShortArray, check: MeloModelStore.Check)
    }
    private class Request(val text: ByteArray)
    private class View(val owner: Request?, val state: State)
    private val current = AtomicReference(View(null, State.IDLE))

    fun state(): State = current.get().state

    /** Snapshot before starting. No editing, persistence or application log receives the text. */
    fun start(text: String?, allowed: BooleanSupplier): Boolean {
        val bytes = encode(text) ?: return false
        if (!allowed.asBoolean) return false
        val request = Request(bytes)
        return try {
            tasks.submit({ run(request, allowed) }, {
                current.set(View(request, State.GENERATING))
                notifyChanged()
            }, { finish(request, State.FAILED) })
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    fun stop() {
        while (true) {
            val view = current.get()
            if (view.owner == null || view.state == State.STOPPING) return
            if (current.compareAndSet(view, View(view.owner, State.STOPPING))) {
                notifyChanged()
                return
            }
        }
    }

    private fun run(request: Request, allowed: BooleanSupplier) {
        var result = State.FAILED
        try {
            val cancelled = BooleanSupplier {
                val view = current.get()
                view.owner !== request || view.state == State.STOPPING || !allowed.asBoolean
            }
            val gate = MeloModelStore.Check {
                if (cancelled.asBoolean) throw CancellationException()
            }
            gate.run()
            val pcm = synthesis.generate(request.text, cancelled)
            gate.run()
            val before = current.get()
            if (before.owner !== request || before.state != State.GENERATING ||
                !current.compareAndSet(before, View(request, State.PLAYING))) throw CancellationException()
            notifyChanged()
            gate.run()
            playback.play(pcm, gate)
            gate.run()
            result = State.DONE
        } catch (_: CancellationException) {
            result = State.STOPPED
        } catch (_: Exception) {
            // Never surface dependency messages or transcript.
        } catch (_: LinkageError) {
            // The failure belongs to this request, not the shared worker.
        } finally {
            finish(request, result)
        }
    }

    private fun finish(request: Request, terminal: State) {
        while (true) {
            val view = current.get()
            if (view.owner !== request) return
            val result = if (view.state == State.STOPPING) State.STOPPED else terminal
            if (current.compareAndSet(view, View(null, result))) {
                notifyChanged()
                return
            }
        }
    }

    private fun notifyChanged() {
        try {
            changed.run()
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (fatal: ThreadDeath) {
            throw fatal
        } catch (_: Throwable) {
            // UI observation is not the ownership gate.
        }
    }

    companion object {
        private const val MAX_CHARS = 192
        private const val MAX_UTF8 = 576
        @JvmStatic fun mayRead(text: String?): Boolean = encode(text) != null
        internal fun encode(text: String?, maxChars: Int = MAX_CHARS, maxUtf8: Int = MAX_UTF8): ByteArray? {
            if (text == null || text.length > maxChars) return null
            var visible = false
            for (ch in text) {
                if (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') return null
                visible = visible || (!Character.isWhitespace(ch) && !Character.isSpaceChar(ch))
            }
            if (!visible) return null
            return try {
                val data = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
                if (data.remaining() > maxUtf8) null else ByteArray(data.remaining()).also { data.get(it) }
            } catch (_: CharacterCodingException) {
                null
            }
        }
    }
}
