package org.llmasr.minimal.tts

import org.llmasr.minimal.task.TaskCoordinator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier

/** Native worker ownership and SDK callback lifetime are separate, request-qualified handoffs. */
class MeloProviderRequest(private val tasks: TaskCoordinator, private val synthesis: MeloReadAloud.Synthesis) {
    private class Request {
        val cancelled = AtomicBoolean()
        val generated = CountDownLatch(1)
        val consumed = CountDownLatch(1)
        val released = CountDownLatch(1)
        @Volatile var pcm: ShortArray? = null
        @Volatile var nativeFinished = false
    }
    private val current = AtomicReference<Request?>()
    private val destroyed = AtomicBoolean()
    fun stop() { current.get()?.let { it.cancelled.set(true); it.generated.countDown() } }
    fun destroy() { destroyed.set(true); stop() }

    /** preflight is the same real callback.start, after current publication but before resource admission. */
    fun run(text: ByteArray, deliver: (ShortArray, BooleanSupplier) -> Boolean, finish: (Boolean) -> Unit,
        preflight: () -> Boolean = { true }): Boolean {
        if (destroyed.get()) { finish(false); return false }
        val request = Request()
        if (!current.compareAndSet(null, request)) { finish(false); return false }
        var accepted = false
        var success = false
        val cancelled = BooleanSupplier { request.cancelled.get() || destroyed.get() }
        try {
            if (cancelled.asBoolean || !preflight() || cancelled.asBoolean) return false
            accepted = tasks.submit({
                try {
                    if (!cancelled.asBoolean) request.pcm = synthesis.generate(text, cancelled)
                } catch (_: Exception) {
                    // Includes cancellation and model failures; no dependency text escapes.
                } catch (_: LinkageError) {
                } catch (_: OutOfMemoryError) {
                } finally {
                    request.nativeFinished = true
                    request.generated.countDown()
                }
                var interrupted = false
                while (true) try { request.consumed.await(); break }
                catch (_: InterruptedException) { interrupted = true; request.cancelled.set(true) }
                request.pcm = null
                if (interrupted) Thread.currentThread().interrupt()
            }, {}, { request.generated.countDown() }, { request.released.countDown() })
            if (!accepted) return false // No waiting for another caller's lease, including self routing.
            if (!request.generated.await(120, TimeUnit.SECONDS)) return false
            val pcm = request.pcm ?: return false
            if (cancelled.asBoolean) return false
            success = deliver(pcm, cancelled) && !cancelled.asBoolean
        } catch (_: Exception) {
            return false
        } finally {
            // A failed same-request callback observation revokes only this token.
            if (!success) request.cancelled.set(true)
            // Successful SDK queue return is after *this* owner release, never global awaitFree.
            request.consumed.countDown()
            if (accepted && request.nativeFinished) {
                try { if (!request.released.await(5, TimeUnit.SECONDS)) success = false }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); success = false }
            }
            success = success && !cancelled.asBoolean
            try { finish(success) }
            finally {
                request.cancelled.set(true)
                current.compareAndSet(request, null)
            }
        }
        return success
    }
}
