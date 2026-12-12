package org.llmasr.minimal.tts

import org.llmasr.minimal.task.TaskCoordinator
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier

/** One shared worker owns SDK calls. Callbacks only revoke/wake; text remains in its closure. */
class SystemReadAloud(private val tasks: TaskCoordinator, private val factory: Factory, private val changed: Runnable) {
    /** CAS is the send admission point. Never held across a Binder call; cancellation is monotonic. */
    class Submission(private val permitted: BooleanSupplier) {
        private val phase = AtomicInteger(OPEN)
        private val wake = Semaphore(0)
        fun cancel() {
            while (true) {
                val before = phase.get()
                if (before >= CANCELLED_BEFORE) break
                if (phase.compareAndSet(before, if (before == OPEN) CANCELLED_BEFORE else CANCELLED_AFTER)) break
            }
            signal()
        }
        fun admit(): Boolean {
            if (!allowed()) { cancel(); return false }
            return phase.compareAndSet(OPEN, ADMITTED)
        }
        fun cancelled(): Boolean = phase.get() >= CANCELLED_BEFORE
        fun wasSubmitted(): Boolean = phase.get() == ADMITTED || phase.get() == CANCELLED_AFTER
        fun allowed(): Boolean = try { permitted.asBoolean } catch (_: RuntimeException) { false }
        fun signal() { wake.release() }
        @Throws(InterruptedException::class)
        fun awaitSignal(milliseconds: Long) { wake.tryAcquire(milliseconds, TimeUnit.MILLISECONDS) }
        companion object { private const val OPEN = 0; private const val ADMITTED = 1; private const val CANCELLED_BEFORE = 2; private const val CANCELLED_AFTER = 3 }
    }
    interface Client {
        fun bindRequest(submission: Submission) = Unit
        fun initialize(ready: (Boolean) -> Unit)
        fun configure(rate: Float, pitch: Float): Boolean
        fun voiceDescription(): String = "系统已配置的本地声线"
        fun speak(text: String, id: String, complete: (String, Boolean) -> Unit): Boolean
        fun submit(text: String, id: String, submission: Submission, complete: (String, Boolean) -> Unit): Boolean =
            submission.admit() && speak(text, id, complete)
        fun stop(): Boolean
        fun shutdown()
    }
    fun interface Factory { fun create(): Client }
    enum class State { IDLE, INITIALIZING, READY, SPEAKING, STOPPING, DONE, STOPPED, FAILED }
    private class Request(val generation: Long, val submission: Submission) { val confirmed = AtomicBoolean() }
    @Volatile private var voice = ""
    fun voiceDescription(): String = voice
    fun confirm() {
        val request = current ?: return
        if (state == State.READY && !request.submission.cancelled()) { request.confirmed.set(true); request.submission.signal() }
    }
    private val generations = AtomicLong()
    @Volatile private var current: Request? = null
    @Volatile private var state = State.IDLE
    fun state(): State = state
    fun active(): Boolean = current != null
    /** Records whether this request passed send admission, never the input or an engine identity. */
    @Volatile private var submitted = false
    fun wasSubmitted(): Boolean = submitted || current?.submission?.wasSubmitted() == true
    fun stop() {
        val stopped = synchronized(this) {
            val request = current
            if (request == null) false else { request.submission.cancel(); state = State.STOPPING; true }
        }
        if (stopped) notifyChanged()
    }
    fun start(text: String, rate: Float, pitch: Float, allowed: BooleanSupplier): Boolean = begin(text, rate, pitch, allowed, false)
    fun prepare(text: String, rate: Float, pitch: Float, allowed: BooleanSupplier): Boolean = begin(text, rate, pitch, allowed, true)
    private fun begin(text: String, rate: Float, pitch: Float, allowed: BooleanSupplier, confirmationRequired: Boolean): Boolean {
        if (!MeloReadAloud.mayRead(text) || !validParameter(rate) || !validParameter(pitch) || !allowed.asBoolean) return false
        val generation = generations.incrementAndGet()
        if (generation <= 0) return false
        val request = Request(generation, Submission(allowed))
        request.confirmed.set(!confirmationRequired)
        return try {
            tasks.submit({ run(request, text, rate, pitch) }, {
                synchronized(this) { current = request; submitted = false; voice = ""; state = State.INITIALIZING }; notifyChanged()
            }, { finish(request, State.FAILED) })
        } catch (_: RuntimeException) { false }
    }
    private fun run(request: Request, text: String, rate: Float, pitch: Float) {
        val gate = request.submission
        var client: Client? = null
        var terminal = State.FAILED
        fun active(): Boolean = current === request && !gate.cancelled() && gate.allowed()
        try {
            if (!active()) { terminal = State.STOPPED; return }
            val owned = factory.create(); client = owned; owned.bindRequest(gate)
            val initialized = AtomicBoolean()
            val ready = AtomicBoolean()
            val initDelivered = AtomicBoolean()
            owned.initialize { success ->
                if (current === request && initDelivered.compareAndSet(false, true)) {
                    ready.set(success); initialized.set(true); gate.signal()
                }
            }
            if (!await(gate, initialized, ::active, 10_000) || !ready.get() || !active()) return
            if (!owned.configure(rate, pitch) || !active()) return
            voice = owned.voiceDescription()
            if (!request.confirmed.get()) {
                synchronized(this) { if (!gate.cancelled()) state = State.READY }
                notifyChanged()
                if (!await(gate, request.confirmed, ::active, 60_000) || !active()) return
            }
            val done = AtomicBoolean()
            val succeeded = AtomicBoolean()
            val delivered = AtomicBoolean()
            val id = "read-${request.generation}"
            synchronized(this) { if (current === request && !gate.cancelled()) state = State.SPEAKING }
            notifyChanged()
            // Client performs its final SDK-local validation before this exact Submission.admit CAS.
            if (!active() || !owned.submit(text, id, gate) { utterance, success ->
                    if (current === request && utterance == id && delivered.compareAndSet(false, true)) {
                        succeeded.set(success); done.set(true); gate.signal()
                    }
                }) return
            if (await(gate, done, ::active, 35_000) && succeeded.get() && active()) terminal = State.DONE
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // SDK/provider messages may contain input. No logs or automatic retry.
        } catch (_: LinkageError) {
            // No App fallback between platform-managed system and Melo.
        } finally {
            if (gate.cancelled() || !gate.allowed()) terminal = State.STOPPED
            submitted = gate.wasSubmitted()
            // Only this worker calls SDK stop/shutdown, even if speak or cleanup blocks.
            try {
                if (client != null && !client.stop()) { terminal = State.FAILED; tasks.poisonExternalPlayback() }
            } catch (_: RuntimeException) { terminal = State.FAILED; tasks.poisonExternalPlayback() }
            catch (_: LinkageError) { terminal = State.FAILED; tasks.poisonExternalPlayback() }
            finally {
                try { client?.shutdown() } catch (_: RuntimeException) { terminal = State.FAILED; tasks.poisonExternalPlayback() }
                catch (_: LinkageError) { terminal = State.FAILED; tasks.poisonExternalPlayback() }
                finally { finish(request, terminal) }
            }
        }
    }
    private fun await(gate: Submission, done: AtomicBoolean, active: () -> Boolean, timeout: Long): Boolean {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
        while (active()) {
            if (done.get()) return true
            val left = end - System.nanoTime()
            if (left <= 0) return false
            gate.awaitSignal(minOf(50L, maxOf(1L, TimeUnit.NANOSECONDS.toMillis(left))))
        }
        return false
    }
    private fun finish(request: Request, terminal: State) {
        synchronized(this) {
            if (current !== request) return
            current = null; state = terminal
        }
        notifyChanged()
    }
    private fun notifyChanged() {
        try { changed.run() }
        catch (fatal: VirtualMachineError) { throw fatal }
        catch (fatal: ThreadDeath) { throw fatal }
        catch (_: Throwable) { /* Observation does not own the request. */ }
    }
    companion object { @JvmStatic fun validParameter(value: Float): Boolean = value.isFinite() && value in 0.5f..2f }
}
