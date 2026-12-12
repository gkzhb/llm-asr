package org.llmasr.minimal.tts

import android.content.Context
import android.speech.tts.TextToSpeech as T
import android.speech.tts.Voice
import org.llmasr.minimal.task.TaskCoordinator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Actual AndroidSpeechClient + owner, deterministic SDK error callback and cleanup gates. */
object SpeechFailureTest {
    @JvmStatic fun main(args: Array<String>) {
        T.reset(); val voice = Voice("fixed-local"); T.offered = setOf(voice); T.preferred = voice
        val atSend = CountDownLatch(1); val atStop = CountDownLatch(1); val release = CountDownLatch(1); val exited = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val tasks = TaskCoordinator { job -> Thread { try { job.run() } catch (t: Throwable) { failure.set(t) } finally { exited.countDown() } }.start() }
        val owner = SystemReadAloud(tasks, { AndroidSpeechClient(Context()) }, Runnable {})
        T.speakHook = { atSend.countDown() }
        T.stopHook = { atStop.countDown(); check(release.await(3, TimeUnit.SECONDS), "unblock actual stop") }
        check(owner.start("固定错误合成文本", 1f, 1f) { true }, "request admitted")
        try {
            check(atSend.await(3, TimeUnit.SECONDS), "real SDK speak called")
            val sdk = T.last!!
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (sdk.utterance.isEmpty() && System.nanoTime() < deadline) Thread.yield()
            check(sdk.utterance.isNotEmpty(), "current utterance installed")
            sdk.listener!!.onError("stale-utterance", T.ERROR)
            check(!atStop.await(100, TimeUnit.MILLISECONDS), "wrong error callback cannot terminate current request")
            if (args.firstOrNull() == "done-first") {
                sdk.listener!!.onDone(sdk.utterance)
                sdk.listener!!.onError(sdk.utterance, T.ERROR)
            } else sdk.listener!!.onError(sdk.utterance, T.ERROR)
            check(atStop.await(3, TimeUnit.SECONDS) && tasks.isBusy(), "SDK error retains lease through actual stop")
            check(!tasks.submit { throw AssertionError("overlap") }, "error cannot release lease before cleanup")
        } finally { release.countDown(); check(exited.await(3, TimeUnit.SECONDS), "error worker exits") }
        failure.get()?.let { throw AssertionError("worker failure", it) }
        val expected = if (args.firstOrNull() == "done-first") SystemReadAloud.State.DONE else SystemReadAloud.State.FAILED
        check(owner.state() == expected, "SDK onError must remain FAILED not user STOPPED")
        val sdk = T.last!!; sdk.listener!!.onDone(sdk.utterance); sdk.listener!!.onError(sdk.utterance, T.ERROR)
        check(owner.state() == expected, "late callback must not overwrite accepted terminal")
        T.stopHook = null; T.speakHook = null
        println("PASS actual SDK error ownership and fixed FAILED terminal")
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
